package org.vorpal.blade.services.webrtc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import javax.servlet.sip.SipApplicationSession;
import javax.websocket.CloseReason;
import javax.websocket.OnClose;
import javax.websocket.OnError;
import javax.websocket.OnMessage;
import javax.websocket.OnOpen;
import javax.websocket.Session;
import javax.websocket.server.ServerEndpoint;

import com.fasterxml.jackson.databind.JsonNode;

import org.vorpal.blade.framework.v2.logging.Logger;
import org.vorpal.blade.framework.v3.Callflow;
import org.vorpal.blade.framework.v3.events.CloudEvent;
import org.vorpal.blade.services.webrtc.v3.MessageFromBrowser;
import org.vorpal.blade.services.webrtc.v3.PresenceFromBrowser;

/// The browser's end of the gateway: one WebSocket per browser, carrying
/// [SignalProtocol] events.
///
/// A converged application may declare both an HTTP/WebSocket endpoint and a SIP servlet in one
/// WAR; WebLogic runs both containers over the same classloader. Nothing here is mapped in
/// `web.xml` — the annotation is the declaration.
///
/// ## Threading
///
/// Everything below runs on a container WebSocket thread, never under a SIP application-session
/// lock. Any work that touches replicated call state therefore has to re-enter that lock, which is
/// what [SipApplicationSession] resolution plus the callflow continuation is for. Writing a frame
/// back to a browser needs no lock at all, which is why [BrowserRegistry#deliver] can be called
/// from anywhere.
@ServerEndpoint(value = "/signal", subprotocols = { SignalProtocol.SUBPROTOCOL })
public class SignalEndpoint {

	/// Shared across sockets so the JWKS it caches is fetched once per node
	/// rather than once per browser. The container creates a new endpoint
	/// instance per connection, which is why this is static.
	private static final BrowserAuthenticator AUTHENTICATOR = new BrowserAuthenticator();

	/// The framework logger, installed by [org.vorpal.blade.framework.AsyncSipServlet] at init. The
	/// WebSocket container can start before the SIP servlet does, so this is null for a short
	/// window at deployment.
	private static Logger log() {
		return Callflow.getSipLogger();
	}

	private static void fine(String message) {
		Logger logger = log();
		if (logger != null) {
			logger.fine(message);
		}
	}

	@OnOpen
	public void onOpen(Session session) {
		// Hold the socket open but anonymous until session.connect names an address. Registering
		// on open would mean an unauthenticated socket could receive somebody else's calls.
		session.setMaxIdleTimeout(0);
		fine("webrtc: socket opened, " + session.getId());
	}

	@OnMessage
	public void onMessage(String json, Session session) {
		CloudEvent event;
		try {
			event = CloudEvent.fromJson(json);
		} catch (IOException e) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "malformed event"));
			return;
		}

		String type = event.getType();
		if (type == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "missing event type"));
			return;
		}

		try {
			switch (type) {
			case SignalProtocol.SESSION_CONNECT:
				connect(session, event);
				break;
			case SignalProtocol.CALL_ANSWER:
			case SignalProtocol.CALL_HANGUP:
			case SignalProtocol.CALL_DTMF:
			case SignalProtocol.ICE_CANDIDATE:
				forwardToCall(session, event);
				break;
			case SignalProtocol.CALL_OFFER:
				placeCall(session, event);
				break;
			case SignalProtocol.CALL_REOFFER:
				forwardToCall(session, event);
				break;
			case SignalProtocol.CALL_RESUME:
				CallHandover.resume(session, event);
				break;
			case SignalProtocol.SESSION_PING:
				send(session, SignalProtocol.event(SignalProtocol.SESSION_PONG, null, SignalProtocol.data()));
				break;
			case SignalProtocol.MESSAGE_SEND:
				postMessage(session, event);
				break;
			case SignalProtocol.PRESENCE_PUBLISH:
				publishPresence(session, event);
				break;
			case SignalProtocol.RING_SEND:
				if (refusedCallee(session, event, SignalProtocol.field(event, "to"))) {
					break;
				}
				org.vorpal.blade.services.webrtc.v3.Ring.send(session, event);
				break;
			default:
				if (type.startsWith(FarSideEvents.FAR_SIDE_PREFIX)) {
					forwardToCall(session, event); // a request to the application behind the call
					break;
				}
				send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(),
						"unsupported event type: " + type));
				break;
			}
		} catch (Exception e) {
			Logger logger = log();
			if (logger != null) {
				logger.severe("webrtc: failed handling " + type + ": " + e);
			}
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(), "internal error"));
		}
	}

	@OnClose
	public void onClose(Session session, CloseReason reason) {
		Logger logger = log();
		if (logger != null) {
			String aor = BrowserRegistry.addressOf(session);
			logger.info("webrtc: socket closed, " + session.getId() + (aor != null ? " (" + aor + ")" : "")
					+ " code=" + reason.getCloseCode().getCode() + " reason=" + reason.getReasonPhrase());
		}
		dropSocket(session);
	}

	@OnError
	public void onError(Session session, Throwable t) {
		Logger logger = log();
		if (logger != null) {
			logger.warning("webrtc: socket error on " + session.getId() + ": " + t);
		}
		dropSocket(session);
	}

	/// A socket is gone: hang up the calls it held, and withdraw the address from the location
	/// service if this was its last device.
	///
	/// The hangup is the one the page would have sent. A page that leaves sends it first; a socket
	/// that drops (a proxy's idle timeout, a lost network, a closed laptop) sends nothing, and
	/// without this its calls stay up with no browser behind them. Only this socket's calls: the
	/// same account on another device keeps its own.
	private void dropSocket(Session session) {
		String aor = BrowserRegistry.addressOf(session);
		java.util.List<String> calls = BrowserRegistry.callsOf(session);
		String last = BrowserRegistry.unregister(session);
		PresenceFromBrowser.withdraw(session.getId(), aor);
		for (String callId : calls) {
			SipApplicationSession app = Callflow.getSipUtil().getApplicationSessionById(callId);
			if (app != null && app.isValid()) {
				if (!CallHandover.heldBy(app, session)) {
					continue; // its browser took it to another socket
				}
				if (CallHandover.hold(app, session, callId)) {
					fine("webrtc: socket " + session.getId() + " closed; " + callId + " waits "
							+ WebrtcServlet.resumeSeconds() + " s for its browser");
					continue;
				}
				fine("webrtc: socket " + session.getId() + " closed; hanging up " + callId);
				BrowserSignals.deliver(app, SignalProtocol.event(SignalProtocol.CALL_HANGUP, callId,
						SignalProtocol.data().put("from", aor).put("reason", "socket closed")));
			}
		}
		deregisterQuietly(last);
	}

	// ---- handlers -----------------------------------------------------------------------------

	/// Why a device's ringing stopped: the same account answered on another device.
	static final String ANSWERED_ELSEWHERE = "answered on another device";

	/// WebSocket session property: the roles the browser's token carried ([BrowserAuthenticator.Decision#getRoles]).
	static final String ROLES = "roles";

	/// WebSocket session property: the addresses this browser may call or ring
	/// ([BrowserAuthenticator.Decision#getCallee]); absent when it may call anyone.
	static final String CALLEE = "callee";

	/// True, after telling the browser why, when its token names its callees and `target` is not
	/// one of them, or is null because the request (a room message) has no callee.
	private boolean refusedCallee(Session session, CloudEvent event, String target) {
		String callee = (String) session.getUserProperties().get(CALLEE);
		if (callee == null) {
			return false;
		}
		String aor = BrowserRegistry.addressOf(session);
		if (target != null && aor != null
				&& BrowserAuthenticator.mayReach(callee, OutboundFromBrowser.targetAor(target, aor))) {
			return false;
		}
		Logger logger = log();
		if (logger != null) {
			logger.warning("webrtc: refused " + event.getType() + " from " + aor + " to " + target
					+ ": its token may reach only " + callee);
		}
		send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(),
				"this token may reach only " + callee));
		return true;
	}

	/// Claim an address so calls can be routed to this browser.
	///
	/// This is the gate. Everything else the browser can ask for — placing a
	/// call, answering one, sending DTMF — first checks that the socket is
	/// registered, so refusing here refuses all of it. The address that gets
	/// bound is the one the token grants, never the one the browser typed; see
	/// [BrowserAuthenticator].
	private void connect(Session session, CloudEvent event) {
		String requestedAor = SignalProtocol.field(event, "aor");
		String token = SignalProtocol.field(event, "token");

		BrowserAuthenticator.Decision decision =
				AUTHENTICATOR.authorize(WebrtcServlet.jwtConfig(), WebrtcServlet.browserRoles(), token, requestedAor);

		Logger logger = log();
		if (!decision.isAllowed()) {
			if (logger != null) {
				logger.warning("webrtc: refused " + session.getId()
						+ (requestedAor != null ? " claiming " + requestedAor : "")
						+ ": " + decision.getReason());
			}
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, decision.getReason()));
			// Say why, then hang up. onOpen disables the idle timeout so a
			// registered browser's socket survives a quiet call; without closing
			// here, a socket that was refused would enjoy the same courtesy and
			// sit open indefinitely having proved nothing.
			closeQuietly(session);
			return;
		}

		// One canonical form end-to-end: the location service lowercases its
		// keys (getAccountName), BrowserRegistry compares exactly. Lowercasing
		// once here is what keeps the two stores naming the same browser.
		String aor = decision.getAor().toLowerCase();
		BrowserRegistry.register(aor, session);
		session.getUserProperties().put(ROLES, decision.getRoles());
		if (decision.getCallee() != null) {
			session.getUserProperties().put(CALLEE, decision.getCallee());
		} else {
			session.getUserProperties().remove(CALLEE);
		}
		if (logger != null) {
			logger.info("webrtc: " + aor + " registered on this node"
					+ (decision.isAuthenticated()
							? " as '" + decision.getUser() + "'"
							: " WITHOUT authentication (browser authentication is disabled)"));
		}
		// `authenticated` tells the page whether the address it just claimed was
		// proved or merely accepted, so an open gateway is visible in the UI
		// rather than only in a log nobody is reading.
		send(session, SignalProtocol.event(SignalProtocol.SESSION_READY, null,
				SignalProtocol.data()
						.put("aor", aor)
						.put("authenticated", decision.isAuthenticated())));

		// Announce the browser to the SIP location service — after ready, and
		// best-effort: a browser the registrar cannot reach still relays
		// browser-to-browser, so a failure here degrades to exactly today's
		// behavior and must never cost the socket its session.
		try {
			new BrowserRegistration().register(aor, pushHandle(event));
		} catch (Exception e) {
			if (logger != null) {
				logger.warning("webrtc: could not send REGISTER for " + aor + ": " + e);
			}
		}
	}

	/// The browser's Web Push subscription from `session.connect` (`data.push`, the
	/// `PushSubscription` JSON), base64url-encoded for an RFC 8599 `pn-prid`; null when it sent
	/// none. Only an HTTPS endpoint is taken: it is where the registrar will POST.
	static String pushHandle(CloudEvent event) {
		com.fasterxml.jackson.databind.JsonNode data = event.getData();
		com.fasterxml.jackson.databind.JsonNode push = (data == null) ? null : data.get("push");
		if (push == null || !push.isObject() || !push.path("endpoint").asText("").startsWith("https://")
				|| push.path("keys").path("p256dh").asText("").isEmpty() || push.path("keys").path("auth").asText("").isEmpty()) {
			return null;
		}
		com.fasterxml.jackson.databind.node.ObjectNode sub = SignalProtocol.data();
		sub.put("endpoint", push.path("endpoint").asText());
		sub.putObject("keys").put("p256dh", push.path("keys").path("p256dh").asText())
				.put("auth", push.path("keys").path("auth").asText());
		return java.util.Base64.getUrlEncoder().withoutPadding()
				.encodeToString(sub.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/// Withdraw `aor` from the location service, if it was ours to withdraw.
	/// Null means this socket had no binding or another device still holds the
	/// address — in that case the registration is still theirs, and a
	/// deregister from the dying socket would tear down the live browser's.
	private void deregisterQuietly(String aor) {
		if (aor == null) {
			return;
		}
		try {
			new BrowserRegistration().deregister(aor);
		} catch (Exception e) {
			// Expiry is the backstop: the binding ages out at registerExpiresSeconds.
			fine("webrtc: could not send deregister for " + aor + ": " + e);
		}
	}

	/// Originate a call on the browser's behalf.
	///
	/// Every call goes out as a SIP INVITE — there is no WebSocket-only path, even when the target
	/// is a browser on this same node. Signaling always rides the SIP fabric, where the App Router,
	/// the location service and analytics can see it; what varies per call is only the media, which
	/// [OutboundFromBrowser] resolves via [MediaMode] (a browser-to-browser call still runs its
	/// media peer-to-peer — the SDP passes through the INVITE untouched).
	///
	/// The callflow runs on this WebSocket thread only until the INVITE is sent; everything after
	/// that is a continuation on a SIP thread under the application-session lock.
	private void placeCall(Session session, CloudEvent event) throws Exception {
		String aor = BrowserRegistry.addressOf(session);
		if (aor == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(),
					"session.connect required first"));
			return;
		}
		if (refusedCallee(session, event, SignalProtocol.field(event, "target"))) {
			return;
		}
		@SuppressWarnings("unchecked")
		java.util.List<String> roles = (java.util.List<String>) session.getUserProperties().get(ROLES);
		String callId = new OutboundFromBrowser().start(session, aor, roles, event);
		if (callId != null) {
			fine("webrtc: " + aor + " placed call " + callId);
		}
	}

	/// Post to a messaging room on the browser's behalf, as a SIP MESSAGE ([MessageFromBrowser]).
	/// Needs no call: a room is addressed, not dialled.
	private void postMessage(Session session, CloudEvent event) throws Exception {
		String aor = BrowserRegistry.addressOf(session);
		if (aor == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "session.connect required first"));
			return;
		}
		if (refusedCallee(session, event, null)) {
			return;
		}
		new MessageFromBrowser().send(session, aor, event);
	}

	private void publishPresence(Session session, CloudEvent event) throws Exception {
		String aor = BrowserRegistry.addressOf(session);
		if (aor == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "session.connect required first"));
			return;
		}
		String status = SignalProtocol.field(event, "status");
		if (!"open".equals(status) && !"closed".equals(status)) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "presence.publish needs status open or closed"));
			return;
		}
		List<String> skills = new ArrayList<>();
		JsonNode named = (event.getData() == null) ? null : event.getData().get("skills");
		if (named != null && named.isArray()) {
			for (JsonNode n : named) {
				String skill = n.asText("").trim().toLowerCase();
				if (!skill.matches("[a-z0-9][a-z0-9-]*")) {
					send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "presence.publish: bad skill name " + skill));
					return;
				}
				if (!skills.contains(skill)) {
					skills.add(skill);
				}
			}
		}
		new PresenceFromBrowser().publish(session.getId(), aor, "open".equals(status), skills);
	}

	/// Hand an in-call event to the callflow that owns it.
	///
	/// The CloudEvents `subject` is the call id, which is also the application-session key the
	/// callflow indexed itself under — so a WebSocket thread on any node can find the call, even
	/// when the SIP side of it is being serviced elsewhere in the cluster.
	private void forwardToCall(Session session, CloudEvent event) throws IOException {
		String callId = event.getSubject();
		if (callId == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, null, "event requires a call subject"));
			return;
		}
		if (BrowserRegistry.addressOf(session) == null) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, callId, "session.connect required first"));
			return;
		}

		// By ID, not by key. getApplicationSessionByKey only resolves sessions minted with
		// SipFactory.createApplicationSessionByKey, and addIndexKey's partner is
		// getSipApplicationSessionIds(indexKey) — mixing them silently finds nothing, which the
		// browser then sees as "no such call". The callflows hand the browser the session id itself.
		SipApplicationSession app = Callflow.getSipUtil().getApplicationSessionById(callId);
		if (app == null || !app.isValid()) {
			// The call is already gone. Tell the browser so its UI can settle, rather than leaving
			// it showing a call that no longer exists anywhere.
			send(session, SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, "no such call"));
			return;
		}

		// Only the browser the call belongs to may act on it. The id is all an event names, so
		// without this any signed-in browser that learned another call's id could answer it (and
		// take its audio), hang it up or send it DTMF. A call that is not this browser's reads
		// exactly like one that does not exist.
		String sender = BrowserRegistry.addressOf(session);
		if (!sender.equals(app.getAttribute(BrowserSignals.BROWSER_AOR))) {
			log().warning("webrtc: " + sender + " sent " + event.getType() + " for call " + callId
					+ " owned by " + app.getAttribute(BrowserSignals.BROWSER_AOR) + "; refused");
			send(session, SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, "no such call"));
			return;
		}

		// One account, several devices: a call belongs to the socket holding it. An incoming call
		// rings them all, and the first to answer takes it; the others stop ringing.
		if (SignalProtocol.CALL_ANSWER.equals(event.getType()) && BrowserRegistry.holderOf(callId) == null
				&& BrowserRegistry.bind(callId, session)) {
			BrowserRegistry.deliverToOthers(sender, session,
					SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, ANSWERED_ELSEWHERE));
		}
		Session holder = BrowserRegistry.holderOf(callId);
		if (holder != null && !holder.getId().equals(session.getId())) {
			send(session, SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, ANSWERED_ELSEWHERE));
			return;
		}

		// Stamp the sender, so a continuation never has to trust an event's own claim about who
		// sent it — the socket it arrived on is the authority.
		if (event.getData() != null && event.getData().isObject()) {
			((com.fasterxml.jackson.databind.node.ObjectNode) event.getData())
					.put("from", BrowserRegistry.addressOf(session));
		}
		if (event.getType().startsWith(FarSideEvents.FAR_SIDE_PREFIX)) {
			toApplication(session, app, event);
			return;
		}
		BrowserSignals.deliver(app, event);
	}

	/// A browser's request to the application behind its call, such as a meeting's reaction or a raised
	/// hand: published on the event bus under the call's Vorpal-ID, which the application knows the
	/// participant by. The reverse of [FarSideEvents], with the same checks as any in-call event
	/// already made: the sender holds the call. Its source is [FarSideEvents#BROWSER_SOURCE], which
	/// the gateway never relays back to a browser and an application reads as "from the browser".
	private void toApplication(Session session, SipApplicationSession app, CloudEvent event) {
		String vorpalId = Callflow.getVorpalSessionId(app);
		if (!org.vorpal.blade.framework.v3.events.Events.publish(
				CloudEvent.create(event.getType(), FarSideEvents.BROWSER_SOURCE, vorpalId, event.getData()))) {
			send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(),
					"could not send the request; is the event bus enabled on this gateway (events.enabled)?"));
		}
	}

	private void closeQuietly(Session session) {
		try {
			session.close();
		} catch (IOException e) {
			fine("webrtc: could not close " + session.getId() + ": " + e);
		}
	}

	private void send(Session session, CloudEvent event) {
		try {
			String json = event.toJson();
			synchronized (session) {
				session.getBasicRemote().sendText(json);
			}
		} catch (IOException e) {
			fine("webrtc: could not write to " + session.getId() + ": " + e);
		}
	}
}
