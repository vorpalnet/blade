package org.vorpal.blade.services.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.ServletException;
import javax.servlet.sip.ServletParseException;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipURI;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.vorpal.blade.framework.v3.configuration.SettingsManager;

public class GatewaySettingsManager extends SettingsManager<GatewaySettings> {

	public GatewaySettingsManager(SipServletContextEvent event) throws ServletException, IOException {
		super(event);
	}

	@Override
	protected GatewaySettings sample() {
		return new GatewaySettingsSample();
	}

	@Override
	protected void refreshed(GatewaySettings config) throws ServletParseException {

		// Read the container-parsed attribute (JSR-289 §S.1) rather than
		// SipServletContext.getOutboundInterfaces(): OCCAS 8.3's helper re-parses
		// the channel URIs and throws on the IPv6 loopback with a zone id
		// ("sips:[::1%lo]:5062"), killing init before any registration.
		@SuppressWarnings("unchecked")
		List<SipURI> interfaces = (List<SipURI>) GatewaySipServlet.servletCreatedEvent.getServletContext()
				.getAttribute("javax.servlet.sip.outboundInterfaces");
		GatewaySipServlet.outboundInterfaces = (interfaces != null) ? interfaces : new ArrayList<>();

		// Decide what changed (pure, container-free) then act on it. A trunk whose
		// settings did not change keeps its live registration untouched: no de-register,
		// no re-register, no gap. Only removed or changed trunks are de-registered (with
		// their OLD Contact/credentials, which the live registrar still holds), and only
		// new or changed trunks are registered. Shutdown de-registers whatever remains,
		// in GatewaySipServlet.servletDestroyed.
		Plan plan = reconcile(GatewaySipServlet.registrars, config.getGateways(), getMapper());

		for (TrunkRegistrar gone : plan.deregister) {
			sipLogger.info("gateway " + gone.getGateway().getName() + ": de-registering (removed or changed)");
			gone.stop();
		}

		for (VirtualGateway vg : toClear(plan, !started)) {
			sipLogger.info("gateway " + vg.getName() + ": digest, clearing any binding an earlier start left");
			try {
				RegisterCallflow.clear(vg, (DigestStyle) vg.getStyle(), GatewaySipServlet.resolveOutbound(vg));
			} catch (Exception e) {
				sipLogger.warning("gateway " + vg.getName() + ": clearing its binding failed: " + e.getMessage());
			}
		}

		List<TrunkRegistrar> live = new ArrayList<>(plan.keep);
		for (VirtualGateway vg : plan.register) {
			TrunkRegistrar registrar = (vg.getStyle() == null) ? null : vg.getStyle().newRegistrar(vg);
			if (registrar == null) {
				sipLogger.info("gateway " + vg.getName() + ": sends no REGISTER ("
						+ (vg.getStyle() instanceof DigestStyle ? "digest: credentials for outbound calls only"
								: vg.getStyle() == null ? "no style" : "ip-auth") + ")");
				continue;
			}
			// Best-effort outbound-interface pin (multi-homed engines). outboundInterface
			// is optional: unset means originate on the container's single interface,
			// whose public-address stamps the Contact. If it is set but matches no
			// container interface, that's a warning, never a skipped registration.
			InetSocketAddress outbound = GatewaySipServlet.resolveOutbound(vg);
			if (vg.getOutboundInterface() != null && outbound == null) {
				sipLogger.warning("gateway " + vg.getName() + ": outboundInterface " + vg.getOutboundInterface()
						+ " matches no SIP outbound interface — registering on the container default");
			}
			try {
				registrar.start(outbound);
			} catch (Exception e) {
				sipLogger.severe("gateway " + vg.getName() + ": registration failed: " + e.getMessage());
				continue;
			}
			live.add(registrar);
		}

		GatewaySipServlet.registrars.clear();
		GatewaySipServlet.registrars.addAll(live);
		started = true;
	}

	/// The reconcile decision, keyed by trunk name (the trunk's identity: its log name
	/// and the target FSMAR routes to via ;vgw=). Split out from the container work in
	/// [#refreshed] so the classification, the part with the edge cases, is unit-testable
	/// without a SIP container:
	///
	///  - **unchanged** (same name, same settings) → `keep` the live registrar.
	///  - **changed** (same name, different settings) → `deregister` the old, `register` the new.
	///  - **removed** (running, absent from config) → `deregister`.
	///  - **added** (in config, not running) → `register`.
	static Plan reconcile(List<TrunkRegistrar> running, List<VirtualGateway> desired, ObjectMapper mapper) {
		Map<String, TrunkRegistrar> byName = new HashMap<>();
		for (TrunkRegistrar registrar : running) {
			byName.put(registrar.getGateway().getName(), registrar);
		}

		Plan plan = new Plan();
		for (VirtualGateway vg : desired) {
			TrunkRegistrar current = byName.remove(vg.getName());
			if (current != null && sameSettings(mapper, current.getGateway(), vg)) {
				plan.keep.add(current);
			} else {
				if (current != null) {
					plan.deregister.add(current);
				}
				plan.register.add(vg);
			}
		}
		plan.deregister.addAll(byName.values()); // whatever the new config no longer names
		return plan;
	}

	/// True if two trunk configs are identical, so a reload can leave an unchanged
	/// trunk's live registration untouched. Compares the beans by their serialized JSON
	/// (the config ObjectMapper already handles the polymorphic RegistrationStyle), which
	/// avoids hand-writing equals() across the whole style tree. If the compare can't run,
	/// treat the trunk as changed: re-registering is the safe fallback.
	static boolean sameSettings(ObjectMapper mapper, VirtualGateway a, VirtualGateway b) {
		try {
			return mapper.writeValueAsString(a).equals(mapper.writeValueAsString(b));
		} catch (Exception e) {
			return false;
		}
	}

	/// Whether this start's first configuration has been taken on.
	private boolean started;

	/// The `digest` trunks to de-register at a start (`firstLoad`): each one, except a
	/// trunk whose own live registration this reload just de-registered. A later reload
	/// clears nothing; a trunk switched to digest then is de-registered by the change.
	///
	/// A digest trunk must leave no binding at the carrier (each binding gets its own copy
	/// of every inbound call), yet an undeploy cannot remove one: by the time the
	/// application is told, the container has invalidated its sessions and drops a
	/// REGISTER sent on a new one. Proven on the rig 2026-11-28 with a test registrar:
	/// the undeploy's Expires:0 was "sent" and never left the engine. On 2026-11-26
	/// flowroute-east-va registered at 14:03:24 UTC, the gateway was redeployed 24 s later
	/// with east-va set to `digest`, and its binding stayed until it lapsed, with nothing
	/// saying so. The next start is the first moment the gateway can clear it, and with
	/// the account's credentials it can answer the challenge. A registrar holding no
	/// binding answers 200 all the same, so clearing on every start costs one REGISTER.
	static List<VirtualGateway> toClear(Plan plan, boolean firstLoad) {
		List<VirtualGateway> out = new ArrayList<>();
		if (!firstLoad) {
			return out;
		}
		java.util.Set<String> justDeregistered = new java.util.HashSet<>();
		for (TrunkRegistrar gone : plan.deregister) {
			justDeregistered.add(gone.getGateway().getName());
		}
		for (VirtualGateway vg : plan.register) {
			if (vg.getStyle() != null && vg.getStyle().getClass() == DigestStyle.class
					&& !justDeregistered.contains(vg.getName())) {
				out.add(vg);
			}
		}
		return out;
	}

	/// The outcome of [#reconcile]: which live registrars to keep, which to de-register,
	/// and which trunks to (re)register.
	static final class Plan {
		final List<TrunkRegistrar> keep = new ArrayList<>();
		final List<TrunkRegistrar> deregister = new ArrayList<>();
		final List<VirtualGateway> register = new ArrayList<>();
	}

}
