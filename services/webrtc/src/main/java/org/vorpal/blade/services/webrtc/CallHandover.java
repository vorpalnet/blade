package org.vorpal.blade.services.webrtc;

import java.util.List;

import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.servlet.annotation.WebListener;
import javax.servlet.sip.SipApplicationSession;
import javax.websocket.Session;

import org.vorpal.blade.framework.v3.Callflow;
import org.vorpal.blade.framework.v3.events.CloudEvent;
import org.vorpal.blade.framework.v3.events.EventSubscriber;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.events.SubscriptionRegistrar;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// A call outlives its socket: a phone that changes networks takes its calls with it.
///
/// Moving from Wi-Fi to cellular closes the page's socket, and the page reconnects from a new
/// address. Hanging up as the socket closes, as the gateway did, ended every such call. Instead an
/// established call waits [WebrtcServlet#resumeSeconds] for its browser ([#hold]); the page
/// reconnects, sends [SignalProtocol#CALL_RESUME] and the call is its socket's again ([#resume]).
/// The page then re-offers its media from the new network ([SignalProtocol#CALL_REOFFER]). A call
/// nobody comes back for is hung up when the wait runs out, as it would have been at once.
///
/// ## Across nodes
///
/// The load balancer picks the new socket's engine by the phone's new address, so it may not be
/// the engine whose sockets the call's events have gone to. The call's own application session,
/// which the cluster keeps, names the socket that holds it once it has moved ([#SOCKET]), and
/// [BrowserRegistry#deliver] sends a moved call's events on the event bus to the node holding that
/// socket ([#publish]). A socket on the old node that only closes later (a half-open connection
/// found by the ping) is no longer the call's, so its closing leaves the call alone.
///
/// While the call waits, [#SOCKET] names the socket that closed, which no node holds: its events
/// go nowhere rather than to the person's other devices, which have calls of their own.
@WebListener
public class CallHandover implements ServletContextListener, EventSubscriber.Handler {

	/// [SipApplicationSession] attribute (Boolean): the call was answered. Only an answered call
	/// waits for its browser; one still ringing or dialling ends with the socket.
	static final String ESTABLISHED = "org.vorpal.blade.webrtc.established";

	/// [SipApplicationSession] attribute (String): the id of the socket the call belongs to, once
	/// its first socket has closed. Absent while the call is on the socket that started it.
	static final String SOCKET = "org.vorpal.blade.webrtc.socket";

	/// [SipApplicationSession] attribute (String): the timer that hangs the call up if its browser
	/// does not come back.
	static final String WAIT_TIMER = "org.vorpal.blade.webrtc.resumeTimer";

	/// Bus event type: one event for a moved call's browser, between gateway nodes.
	static final String BUS_TYPE = "org.vorpal.blade.webrtc.handover";

	static final String SUBSCRIPTION = "blade-webrtc-handover";

	static final String SOURCE = "/webrtc/handover";

	private SubscriptionRegistrar registrar;

	@Override
	public void contextInitialized(ServletContextEvent event) {
		registrar = SubscriptionRegistrar.named(SUBSCRIPTION).types(BUS_TYPE).live()
				.start(event.getServletContext(), this);
	}

	@Override
	public void contextDestroyed(ServletContextEvent event) {
		if (registrar != null) {
			registrar.stop();
		}
	}

	/// The socket `callId` belongs to once it has moved ([#SOCKET]); null while it is on the socket
	/// that started it, or when there is no such call.
	static String socketOf(String callId) {
		if (callId == null) {
			return null;
		}
		try {
			SipApplicationSession app = Callflow.getSipUtil().getApplicationSessionById(callId);
			return (app == null || !app.isValid()) ? null : (String) app.getAttribute(SOCKET);
		} catch (RuntimeException e) {
			return null; // no container (a unit test), or the session went as we looked
		}
	}

	/// Whether the closing socket `socket` still holds the call: false when the call has moved to
	/// another socket, whose closing it no longer depends on.
	static boolean heldBy(SipApplicationSession app, Session socket) {
		Object moved = app.getAttribute(SOCKET);
		return moved == null || moved.equals(socket.getId());
	}

	/// The socket holding an established call closed: wait for the browser to come back rather than
	/// hang up. False when the call does not wait (not answered yet, or waiting is off), and the
	/// caller hangs it up as before.
	static boolean hold(SipApplicationSession app, Session socket, String callId) {
		int seconds = WebrtcServlet.resumeSeconds();
		if (seconds <= 0 || app.getAttribute(ESTABLISHED) == null) {
			return false;
		}
		BrowserSignals.underLock(app, () -> {
			app.setAttribute(SOCKET, socket.getId());
			app.setAttribute(WAIT_TIMER, Callflow.startTimer(app, seconds * 1000L, false,
					timer -> giveUp(timer.getApplicationSession(), callId)));
		});
		return true;
	}

	/// A new call in `app`: forget the last one's. A call to a browser arrives in the browser's
	/// registration session, so every call to an address shares one application session and one id,
	/// and that session outlives each call. A call whose socket closed left [#SOCKET] naming the dead
	/// socket; kept, it sent every later call's events there, and the browser never rang again.
	static void reset(SipApplicationSession app) {
		String timer = (String) app.getAttribute(WAIT_TIMER);
		if (timer != null) {
			Callflow.stopTimer(app, timer);
		}
		app.removeAttribute(WAIT_TIMER);
		app.removeAttribute(SOCKET);
		app.removeAttribute(ESTABLISHED);
	}

	/// The wait ran out: hang up the way the closing socket would have. On the timer's thread,
	/// which holds the session's lock.
	private static void giveUp(SipApplicationSession app, String callId) {
		if (app.getAttribute(WAIT_TIMER) == null) {
			return; // taken back meanwhile
		}
		app.removeAttribute(WAIT_TIMER);
		BrowserSignals.fireLocked(app, SignalProtocol.event(SignalProtocol.CALL_HANGUP, callId,
				SignalProtocol.data().put("reason", "the browser did not come back")));
	}

	/// [SignalProtocol#CALL_RESUME] from `socket`: the call named by the subject is this socket's
	/// now, if it is still up and belongs to this socket's address.
	static void resume(Session socket, CloudEvent event) {
		String callId = event.getSubject();
		String aor = BrowserRegistry.addressOf(socket);
		SipApplicationSession app = (callId == null) ? null
				: Callflow.getSipUtil().getApplicationSessionById(callId);
		if (aor == null || app == null || !app.isValid() || !aor.equals(app.getAttribute(BrowserSignals.BROWSER_AOR))) {
			BrowserRegistry.send(socket, SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, "no such call"));
			return;
		}
		boolean[] taken = { false };
		BrowserSignals.underLock(app, () -> {
			if (app.getAttribute(ESTABLISHED) == null) {
				return;
			}
			String timer = (String) app.getAttribute(WAIT_TIMER);
			if (timer != null) {
				Callflow.stopTimer(app, timer);
				app.removeAttribute(WAIT_TIMER);
			}
			app.setAttribute(SOCKET, socket.getId());
			taken[0] = true;
		});
		if (!taken[0]) {
			BrowserRegistry.send(socket, SignalProtocol.reason(SignalProtocol.CALL_ENDED, callId, "no such call"));
			return;
		}
		BrowserRegistry.rebind(callId, socket);
		BrowserRegistry.send(socket, SignalProtocol.event(SignalProtocol.CALL_RESUMED, callId, SignalProtocol.data()));
	}

	/// Send `event` for the moved call `callId` to the node holding `socketId`. False when there is
	/// no bus and this node does not hold it.
	static boolean publish(String callId, String socketId, CloudEvent event) {
		ObjectNode data = SignalProtocol.data().put("callId", callId).put("socket", socketId)
				.put("type", event.getType());
		if (event.getData() != null) {
			data.set("data", event.getData());
		}
		return Events.publish(CloudEvent.create(BUS_TYPE, SOURCE, null, data));
	}

	/// A moved call's event from some node: write it if this node holds the call's socket.
	@Override
	public void handle(List<CloudEvent> batch) {
		for (CloudEvent event : batch) {
			JsonNode d = event.getData();
			if (!SOURCE.equals(event.getSource()) || d == null || !d.isObject()) {
				continue;
			}
			String callId = d.path("callId").asText(null);
			Session holder = BrowserRegistry.holderOf(callId);
			if (holder == null || !holder.getId().equals(d.path("socket").asText(null))) {
				continue;
			}
			JsonNode inner = d.get("data");
			BrowserRegistry.send(holder, SignalProtocol.event(d.path("type").asText(), callId,
					(inner != null && inner.isObject()) ? ((ObjectNode) inner).deepCopy() : SignalProtocol.data()));
		}
	}
}
