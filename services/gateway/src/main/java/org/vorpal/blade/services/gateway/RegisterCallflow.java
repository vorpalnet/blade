package org.vorpal.blade.services.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.function.Consumer;

import javax.servlet.ServletException;
import javax.servlet.sip.Address;
import javax.servlet.sip.ServletTimer;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;

import org.vorpal.blade.framework.v2.config.CredentialEncryption;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// The `register-digest` registrar: originates a REGISTER for one {@link VirtualGateway},
/// handles the 401/407 digest challenge (`addAuthHeader`), and keeps the registration alive
/// with a recurring SIP servlet timer (re‑REGISTER before Expires lapses). One live instance
/// per virtual gateway.
///
/// State is minimal and serializable (config refs + the outbound address + ids), so the
/// response/timer continuations ride the (distributable) app session through failover.
public class RegisterCallflow extends TrunkRegistrar {
	private static final long serialVersionUID = 1L;

	/// Re‑REGISTER this many seconds before the lifetime lapses.
	private static final long REFRESH_MARGIN_SECONDS = 30;

	private final RegisterDigestStyle style;
	private InetSocketAddress outboundInterface; // may be null → container default
	private String sasId;
	private String timerId;

	/// Whether the last REGISTER succeeded, so the bus hears the change and not
	/// every refresh. Null before the first answer.
	private Boolean registered;

	public RegisterCallflow(VirtualGateway gateway, RegisterDigestStyle style) {
		super(gateway);
		this.style = style;
	}

	@Override
	public void start(InetSocketAddress outboundInterface) throws ServletException, IOException {
		this.outboundInterface = outboundInterface;
		SipApplicationSession sas = getSipFactory().createApplicationSession();
		// Never expire: this session hosts the recurring re-REGISTER timer
		// (framework convention: setExpires(0) = never). Otherwise OCCAS reaps it
		// on the default SIP app-session timeout, cancelling the timer with it.
		sas.setExpires(0);
		this.sasId = sas.getId();
		sendRegister(sas, style.getExpires());
	}

	/// De-register a `digest` trunk's binding once, with its credentials: REGISTER
	/// Expires:0 on a new session, the challenge answered as any REGISTER's is, and
	/// `trunk.unregistered` published on the 200. No refresh timer: nothing is kept.
	/// See [GatewaySettingsManager#toClear] for why.
	static void clear(VirtualGateway gateway, DigestStyle digest, InetSocketAddress outbound)
			throws ServletException, IOException {
		RegisterDigestStyle once = new RegisterDigestStyle();
		once.setUserId(digest.getUserId());
		once.setAuthName(digest.getAuthName());
		once.setPassword(digest.getPassword());
		RegisterCallflow flow = new RegisterCallflow(gateway, once);
		flow.outboundInterface = outbound;
		SipApplicationSession sas = flow.getSipFactory().createApplicationSession();
		flow.sasId = sas.getId();
		flow.sendRegister(sas, 0);
	}

	@Override
	public void stop() {
		try {
			SipApplicationSession sas = (sasId != null) ? getSipUtil().getApplicationSessionById(sasId) : null;
			if (sas != null) {
				// Send before cancelling the timer. The refresh timer is the only thing
				// keeping this session alive between REGISTERs: once it is cancelled the
				// session is ready to invalidate, the container invalidates it at once,
				// and the de-register fails with "Session has been invalidated already".
				sendRegister(sas, 0); // Expires:0 → de‑register
				if (timerId != null) {
					stopTimer(sas, timerId);
					timerId = null;
				}
			}
		} catch (Exception e) {
			sipLogger.warning("gateway " + name() + ": de‑register failed: " + e.getMessage());
		}
	}

	private void sendRegister(SipApplicationSession sas, int expires) throws ServletException, IOException {
		String aor = "sip:" + style.getUserId() + "@" + gateway.getRegistrarDomain();
		Address address = getSipFactory().createAddress("\"" + name() + "\" <" + aor + ">");
		SipServletRequest register = getSipFactory().createRequest(sas, "REGISTER", address, address);
		register.setRequestURI(getSipFactory().createURI(
				"sip:" + gateway.getRegistrarDomain() + ";transport=" + gateway.getTransport()));
		bindOutbound(register);
		bindContact(register);
		register.setExpires(expires);
		register.setHeader("Allow", style.getAllow());
		register.setHeader("User-Agent", style.getUserAgent());
		sendRequest(register, this::onResponse);
	}

	/// Contact is a system header on most requests, but an application may set it on a
	/// REGISTER: it is the binding being registered. Without this the container sends its
	/// own, `sip:wlssuser@<listen address>`, which behind NAT is an address the carrier
	/// cannot reach.
	private void bindContact(SipServletRequest register) {
		if (style.getContact() != null && !style.getContact().isEmpty()) {
			try {
				register.setAddressHeader("Contact", getSipFactory().createAddress("<" + style.getContact() + ">"));
			} catch (Exception e) {
				sipLogger.warning("gateway " + name() + ": could not set Contact " + style.getContact() + ": "
						+ e.getMessage());
			}
		}
	}

	private void bindOutbound(SipServletRequest register) {
		if (outboundInterface != null) {
			try {
				register.getSession().setOutboundInterface(outboundInterface);
			} catch (Exception e) {
				sipLogger.warning("gateway " + name() + ": setOutboundInterface(" + outboundInterface + ") failed: "
						+ e.getMessage());
			}
		}
	}

	private void onResponse(SipServletResponse response) throws ServletException, IOException {
		if (provisional(response)) {
			return;
		}
		int status = response.getStatus();

		if (status == 401 || status == 407) {
			SipServletRequest challenged = response.getRequest();
			boolean alreadyAuthed = challenged.getHeader("Authorization") != null
					|| challenged.getHeader("Proxy-Authorization") != null;
			if (alreadyAuthed) {
				// A challenge to an already‑authenticated REGISTER means bad creds — don't loop.
				sipLogger.severe("gateway " + name() + ": REGISTER auth rejected (" + status + ")");
				failed(status, "authentication rejected");
				return;
			}
			// Built on the challenged REGISTER's own session, so the registration
			// keeps its dialog and CSeq continuity — and deliberately not cloned
			// from the original request, since the stale Authorization header
			// checked for above must not come along.
			SipServletRequest retry = response.getSession().createRequest("REGISTER");
			retry.setRequestURI(getSipFactory().createURI(
					"sip:" + gateway.getRegistrarDomain() + ";transport=" + gateway.getTransport()));
			bindOutbound(retry);
			bindContact(retry);
			retry.addAuthHeader(response, style.getAuthName(),
					CredentialEncryption.plaintext(style.getPassword()));
			retry.setExpires(challenged.getExpires()); // preserve 0 (de‑register) or the configured value
			retry.setHeader("Allow", style.getAllow());
			retry.setHeader("User-Agent", style.getUserAgent());
			sendRequest(retry, this::onResponse);
			return;
		}

		if (successful(response)) {
			int requested = response.getRequest().getExpires();
			if (requested == 0) {
				sipLogger.info("gateway " + name() + ": de‑registered (" + status + ")");
				registered = null;
				trunkEvent(BladeEventTypes.TRUNK_UNREGISTERED, data -> {
				});
				return;
			}
			// Arm the recurring re-REGISTER here, in the response-callback (a live
			// SIP request-processing context), not in servletCreated: a timer
			// created during servlet init does not fire on this container (proven
			// 2026-07-22), whereas one armed in a request callback does — same
			// context as the working AgentCallflow transfer poller. Resolve the
			// session by the stashed id, NOT response.getApplicationSession(): a
			// REGISTER is a non-dialog transaction and OCCAS returns a null app
			// session on its response, which silently skipped the arm before.
			if (timerId == null) {
				SipApplicationSession sas = getSipUtil().getApplicationSessionById(sasId);
				if (sas != null) {
					long periodMs = Math.max(30, requested - REFRESH_MARGIN_SECONDS) * 1000L;
					timerId = startTimer(sas, periodMs, periodMs, false, false, this::onTimer);
					sipLogger.info("gateway " + name() + ": refresh timer armed, period "
							+ (periodMs / 1000) + "s");
				} else {
					sipLogger.severe("gateway " + name()
							+ ": cannot arm refresh timer — session " + sasId + " not found");
				}
			}
			sipLogger.info("gateway " + name() + ": REGISTER " + status + " (expires " + requested + "s)");
			if (!Boolean.TRUE.equals(registered)) {
				registered = Boolean.TRUE;
				trunkEvent(BladeEventTypes.TRUNK_REGISTERED, data -> data.put("expires", requested));
			}
			return;
		}

		sipLogger.severe("gateway " + name() + ": REGISTER failed " + status + " " + response.getReasonPhrase());
		failed(status, response.getReasonPhrase());
	}

	/// Announce a failure once, not on every refresh that repeats it.
	private void failed(int status, String reason) {
		if (!Boolean.FALSE.equals(registered)) {
			registered = Boolean.FALSE;
			trunkEvent(BladeEventTypes.TRUNK_FAILED, data -> data.put("status", status).put("reason", reason));
		}
	}

	private void trunkEvent(String type, Consumer<ObjectNode> facts) {
		Events.publish(type, name(), data -> {
			data.put("gateway", name()).put("registrar", gateway.getRegistrarDomain())
					.put("node", SettingsManager.getServerName());
			facts.accept(data);
		});
	}

	private void onTimer(ServletTimer timer) throws ServletException, IOException {
		SipApplicationSession sas = timer.getApplicationSession();
		if (sas != null && sas.isValid()) {
			sendRegister(sas, style.getExpires()); // refresh; re‑auths via the 401 path
		}
	}

	private String name() {
		return gateway.getName() != null ? gateway.getName() : gateway.getRegistrarDomain();
	}
}
