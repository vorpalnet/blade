package org.vorpal.blade.services.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import javax.servlet.ServletException;
import javax.servlet.sip.Address;
import javax.servlet.sip.AuthInfo;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipURI;
import javax.servlet.sip.URI;
import javax.servlet.sip.annotation.SipApplication;
import javax.servlet.sip.annotation.SipListener;
import javax.servlet.sip.annotation.SipServlet;

import org.vorpal.blade.framework.v2.config.CredentialEncryption;
import org.vorpal.blade.framework.v3.B2buaServlet;
import org.vorpal.blade.framework.v3.CalleeAuthenticator;

/// The gateway SIP servlet: **the outbound face of a SIP trunk**. Two jobs:
///
///  1. **Registration**: at startup, register each {@link VirtualGateway} per its
///     {@link RegistrationStyle}; de-register at shutdown. This keeps the trunk
///     authenticated so the carrier accepts our outbound calls (and, for a registered
///     trunk, so the carrier knows where to send inbound ones).
///  2. **Outbound** (BLADE to carrier): FSMAR routes an outbound INVITE here, naming the
///     trunk in the Route URI (`;vgw=<name>`). As a {@link B2buaServlet} it bridges the
///     call and {@link #callStarted} rewrites the outbound dialog onto that trunk:
///     Request-URI to {@link VirtualGateway#getRegistrarDomain()}, From to the
///     {@link RegistrationStyle}'s outbound identity, and (multi-homed engines only) the
///     source pinned to the trunk's {@link VirtualGateway#getOutboundInterface()}.
///
/// Inbound calls are not handled here. A carrier's INVITE lands on the engine and FSMAR
/// routes it straight to the answering app; the gateway never sees it, so it needs no
/// arrival-interface or source matching. FSMAR owns the policy (which trunk, by
/// dial-plan); this app owns the outbound mechanism FSMAR structurally can't do.
@SipApplication(distributable = true)
@SipServlet(loadOnStartup = 1)
@SipListener
public class GatewaySipServlet extends B2buaServlet implements CalleeAuthenticator {
	private static final long serialVersionUID = 1L;

	/// Route/Request‑URI param FSMAR sets to name the virtual gateway for an
	/// outbound call.
	static final String VGW_PARAM = "vgw";

	/// Outbound SipSession attribute: the name of the trunk the call went out on, so a digest
	/// challenge to it is answered with that trunk's credentials ([#credentials]).
	static final String TRUNK_ATTR = "org.vorpal.blade.gateway.trunk";

	public static GatewaySettingsManager settings;
	static final List<TrunkRegistrar> registrars = new ArrayList<>();
	static volatile List<SipURI> outboundInterfaces;
	public static SipServletContextEvent servletCreatedEvent;

	// ==================================================== registration (phase 1)

	@Override
	protected void servletCreated(SipServletContextEvent event) throws ServletException, IOException {
		try {
			servletCreatedEvent = event;
			settings = new GatewaySettingsManager(event);

		} catch (Exception e) {
			sipLogger.severe("GatewaySipServlet init failed: " + e.getMessage());
		}
	}

	@Override
	protected void servletDestroyed(SipServletContextEvent event) throws ServletException, IOException {
		// On an undeploy this de-register never leaves the engine: the container has
		// invalidated the sessions and drops a new one's REGISTER (rig, 2026-11-28). The
		// binding lapses at its Expires; a digest trunk's is cleared at the next start
		// (GatewaySettingsManager#toClear).
		for (TrunkRegistrar registrar : registrars) {
			try {
				registrar.stop();
			} catch (Exception ignore) {
				// best effort
			}
		}
		registrars.clear();
		if (settings != null) {
			try {
				settings.unregister();
			} catch (Exception ignore) {
			}
		}
	}

	// ============================================================ the bridge, both
	// directions

	/// The B2BUA is creating the second dialog for an outbound trunk call. FSMAR named the
	/// trunk in `;vgw=`, so this is BLADE to carrier: rewrite the outbound dialog onto that
	/// trunk ({@link #bridgeToTrunk}). An INVITE with no `;vgw=` was routed here by mistake
	/// (inbound carrier INVITEs go straight to the answering app, never to the gateway) and
	/// is rejected.
	@Override
	public void callStarted(SipServletRequest outboundRequest) throws ServletException, IOException {
		try {
			SipServletRequest inbound = getIncomingRequest(outboundRequest);
			String vgwName = vgwOf(inbound != null ? inbound : outboundRequest);

			// Outbound trunk calls only: FSMAR names the trunk with ;vgw=. No vgw means
			// this call was routed here by mistake (inbound INVITEs never reach the gateway).
			if (vgwName == null) {
				sipLogger.warning("gateway: INVITE with no vgw param — the gateway routes outbound trunk calls only; rejecting");
				doNotProcess(outboundRequest, 404, "Not a gateway trunk call");
				return;
			}
			VirtualGateway vg = findGateway(vgwName);
			if (vg == null) {
				sipLogger.warning("gateway: outbound INVITE with unknown vgw '" + vgwName + "' — rejecting");
				doNotProcess(outboundRequest, 404, "Unknown virtual gateway");
				return;
			}
			bridgeToTrunk(vg, outboundRequest, routedNumberOf(inbound != null ? inbound : outboundRequest));
		} catch (Exception e) {
			sipLogger.severe("gateway: callStarted failed: " + e.getMessage());
		}
	}

	/// BLADE to carrier. Rewrite the outbound dialog onto `vg`: Request-URI to the carrier
	/// trunk, From to the trunk identity, caller credentials dropped, source pinned to the trunk's outbound interface
	/// when one is configured.
	/// `routedNumber` is the number FSMAR put in the `;vgw=` Route's user part, so a
	/// transition can send a call to a number other than the one dialed
	/// (`sip:18165551234@<engine address>;lr;vgw=...`). Null dials the Request-URI's own user.
	private void bridgeToTrunk(VirtualGateway vg, SipServletRequest outboundRequest, String routedNumber)
			throws ServletException, IOException {

		String number = routedNumber;
		if (number == null && outboundRequest.getRequestURI() instanceof SipURI) {
			number = ((SipURI) outboundRequest.getRequestURI()).getUser();
		}

		// 1) Request-URI -> the carrier trunk.
		outboundRequest.setRequestURI(sipFactory.createURI(vg.trunkRequestUri(number)));
		outboundRequest.getSession().setAttribute(TRUNK_ATTR, vg.getName());

		// 2) From -> the caller ID: the account's number when callerIds lists it, else the trunk
		// identity. From is a system header, so setAddressHeader is
		// refused; the URI of an initial request's From may still be changed in place.
		// P-Asserted-Identity carries the caller's number too, so it follows From.
		// A number the account may present (callerIds) wins over the trunk's own.
		String asserted = null;
		try {
			Address pai = outboundRequest.getAddressHeader("P-Asserted-Identity");
			if (pai != null && pai.getURI() instanceof SipURI paiUri) {
				asserted = vg.presentable(paiUri.getUser());
			}
		} catch (Exception e) {
			sipLogger.fine("gateway " + vg.getName() + ": unreadable P-Asserted-Identity: " + e.getMessage());
		}
		String identity = (asserted != null) ? asserted
				: (vg.getCallerId() != null) ? vg.getCallerId()
				: (vg.getStyle() != null) ? vg.getStyle().outboundIdentity() : null;
		if (identity != null) {
			try {
				URI uri = sipFactory.createURI("sip:" + identity + "@" + vg.getRegistrarDomain());
				outboundRequest.getFrom().setURI(uri);
				outboundRequest.getFrom().setDisplayName(null);
				if (outboundRequest.getHeader("P-Asserted-Identity") != null) {
					outboundRequest.setAddressHeader("P-Asserted-Identity", sipFactory.createAddress(uri));
				}
			} catch (Exception e) {
				sipLogger.warning("gateway " + vg.getName() + ": could not set trunk From: " + e.getMessage());
			}
		}

		// 3) No caller credentials on the trunk leg: they answered some other hop's challenge. The
		// carrier challenges for its own realm, and the gateway answers with the trunk's account.
		outboundRequest.removeHeader("Authorization");
		outboundRequest.removeHeader("Proxy-Authorization");

		// 4) Source -> the trunk's outbound interface (multi-homed engines only; unset
		// means the container's single interface, which its public-address advertises).
		InetSocketAddress outbound = resolveOutbound(vg);
		if (outbound != null) {
			try {
				outboundRequest.getSession().setOutboundInterface(outbound);
			} catch (Exception e) {
				sipLogger.warning("gateway " + vg.getName() + ": setOutboundInterface failed: " + e.getMessage());
			}
		}

		sipLogger.info("gateway " + vg.getName() + ": outbound INVITE -> " + outboundRequest.getRequestURI());
	}

	/// The carrier challenged an outbound INVITE (a digest-authenticated trunk, such as one
	/// that dials without an IP allow-list): answer with the credentials of the trunk the
	/// call went out on: a `digest` trunk's, or a `register-digest` trunk's, which also
	/// signs its REGISTER.
	/// Null, so the challenge is relayed, for a trunk with no credentials.
	@Override
	public AuthInfo credentials(SipServletResponse challenge) {
		Object trunk = challenge.getSession().getAttribute(TRUNK_ATTR);
		VirtualGateway vg = findGateway(trunk == null ? null : trunk.toString());
		if (vg == null || !(vg.getStyle() instanceof DigestStyle)) {
			return null;
		}
		DigestStyle style = (DigestStyle) vg.getStyle();
		AuthInfo authInfo = sipFactory.createAuthInfo();
		String password = CredentialEncryption.plaintext(style.getPassword());
		for (Iterator<String> realms = challenge.getChallengeRealms(); realms.hasNext();) {
			authInfo.addAuthInfo(challenge.getStatus(), realms.next(), style.getAuthName(), password);
		}
		sipLogger.info("gateway " + vg.getName() + ": answering " + challenge.getStatus() + " with trunk credentials");
		return authInfo;
	}

	@Override
	public void callAnswered(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callConnected(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callCompleted(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callDeclined(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callAbandoned(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	// ============================================================ helpers

	/// The virtual-gateway name FSMAR named for this call — the `vgw` param on the
	/// popped Route
	/// (how FSMAR hands it over) or, as a fallback, on the Request-URI.
	static String vgwOf(SipServletRequest request) {
		if (request == null) {
			return null;
		}
		try {
			Address popped = request.getPoppedRoute();
			if (popped != null && popped.getURI() instanceof SipURI) {
				String v = ((SipURI) popped.getURI()).getParameter(VGW_PARAM);
				if (v != null) {
					return v;
				}
			}
		} catch (Exception ignore) {
			// no popped route
		}
		if (request.getRequestURI() instanceof SipURI) {
			return ((SipURI) request.getRequestURI()).getParameter(VGW_PARAM);
		}
		return null;
	}

	/// The user part of the popped `;vgw=` Route, or null when the Route has none
	/// (`sip:<engine address>;lr;vgw=...`).
	static String routedNumberOf(SipServletRequest request) {
		try {
			Address popped = request.getPoppedRoute();
			if (popped != null && popped.getURI() instanceof SipURI) {
				SipURI uri = (SipURI) popped.getURI();
				String user = uri.getUser();
				if (uri.getParameter(VGW_PARAM) != null && user != null && !user.isEmpty()) {
					return user;
				}
			}
		} catch (Exception ignore) {
			// no popped route
		}
		return null;
	}

	private static VirtualGateway findGateway(String name) {
		if (name == null || settings == null) {
			return null;
		}
		for (VirtualGateway vg : settings.getCurrent().getGateways()) {
			if (name.equals(vg.getName())) {
				return vg;
			}
		}
		return null;
	}

	/// Resolve `vg`'s optional {@link VirtualGateway#getOutboundInterface()} to a container
	/// SIP outbound interface (for `SipSession.setOutboundInterface`), so an outbound
	/// REGISTER/INVITE can be pinned to it on a multi-homed engine. Null when no interface
	/// is requested (the common single-homed case) or the requested one isn't among the
	/// container's interfaces; the caller then originates on the container default.
	static InetSocketAddress resolveOutbound(VirtualGateway vg) {
		List<SipURI> interfaces = outboundInterfaces;
		String want = vg.getOutboundInterface();
		if (want == null || interfaces == null) {
			return null; // single-homed / no pin requested: originate on the container default
		}
		for (SipURI uri : interfaces) {
			// Accessors, not just construction, can throw on OCCAS 8.3: the
			// container's SipURI wrappers parse lazily, and the IPv6 loopback
			// channel with a zone id ("sips:[::1%lo]:5062") fails that parse on
			// getHost(). One unusable interface must not kill the whole resolve.
			try {
				if (want.equalsIgnoreCase(uri.getHost())) {
					int port = uri.getPort() > 0 ? uri.getPort() : 5060;
					return new InetSocketAddress(uri.getHost(), port);
				}
			} catch (RuntimeException unparseable) {
				continue;
			}
		}
		return null; // requested interface not present: caller falls back to the default
	}
}
