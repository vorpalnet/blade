package org.vorpal.blade.services.webrtc.v3;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.servlet.annotation.WebListener;
import javax.websocket.Session;

import org.vorpal.blade.framework.v3.events.CloudEvent;
import org.vorpal.blade.framework.v3.events.EventSubscriber;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.events.SubscriptionRegistrar;
import org.vorpal.blade.services.webrtc.BrowserRegistry;
import org.vorpal.blade.services.webrtc.SignalProtocol;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// One browser rings another person's browsers into a room: a video call where the media is
/// anchored by the application behind the room (a meeting), not by this gateway.
///
/// The caller's page joins the room and sends [SignalProtocol#RING_SEND] naming the callee; every
/// socket the callee has open, on any node, gets [SignalProtocol#RING_NOTIFY] and shows an incoming
/// call. Answer is the callee's page joining the same room. The ring itself carries no media and no
/// SIP: it is an invitation, and the room's own INVITE is the call.
///
/// ## Why not an INVITE to the callee
///
/// The room's application would have to dial the callee, and that request leaves through the App
/// Router like any other, so ringing would depend on a routing rule from the room's application to
/// the registrar. Carried here it depends on nothing but the gateway's own sockets and the event bus,
/// both of which a browser calling a browser already needs.
///
/// ## What is trusted
///
/// `from` is the sender's socket address, the one its signed token named, written over whatever the
/// page sent. `to` and `room` are checked for shape only: any signed-in browser may ring any address,
/// as any SIP endpoint may send an INVITE. The callee's page decides what to do with it.
///
/// ## Across nodes
///
/// The callee may be on another engine. The ring is published on the event bus, and every gateway
/// node's live subscription delivers it to the sockets that node holds for `to`; a node holding none
/// drops it. With the bus off the ring reaches only this node's sockets, which on a single engine is
/// all of them.
@WebListener
public class Ring implements ServletContextListener, EventSubscriber.Handler {

	/// Bus event type: one ring action, between gateway nodes.
	public static final String BUS_TYPE = "org.vorpal.blade.webrtc.ring";

	/// The bus subscription's name, one per gateway node.
	static final String SUBSCRIPTION = "blade-webrtc-ring";

	/// The CloudEvents source a ring is published under.
	static final String SOURCE = "/webrtc/ring";

	/// What a ring may say. `offer` starts ringing; `cancel` is the caller giving up; `decline` is
	/// the callee refusing, sent back to the caller; `answered` is the callee accepting on one device,
	/// sent to the callee's own address so the other devices stop ringing, and to the caller.
	/// `anchor` moves a call already in progress into the room: the two browsers talk peer to peer,
	/// one of them wants something only a media server can do (record, captions, translation), so it
	/// joins the room and asks the other to join it too. The device in a call with `from` acts on it;
	/// the person's other devices ignore it.
	public static final Set<String> ACTIONS = Set.of("offer", "cancel", "decline", "answered", "anchor");

	/// A room id the page may name: a SIP user part with no escapes, as the room's INVITE will carry it.
	static final Pattern ROOM = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

	/// An address to ring, `user@host`, as the location service keeps it.
	static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9+._-]{1,64}@[A-Za-z0-9.-]{1,253}");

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

	/// A ring from another node, or from this one: write it to the sockets this node holds for its
	/// `to`.
	@Override
	public void handle(List<CloudEvent> batch) {
		for (CloudEvent event : batch) {
			if (SOURCE.equals(event.getSource()) && event.getData() != null && event.getData().isObject()) {
				deliver((ObjectNode) event.getData());
			}
		}
	}

	/// The browser's [SignalProtocol#RING_SEND]. Answers [SignalProtocol#ERROR] on a malformed ring
	/// and otherwise says nothing: whether anyone heard it shows as the callee joining the room or
	/// declining.
	public static void send(Session session, CloudEvent event) {
		String from = BrowserRegistry.addressOf(session);
		String problem = null;
		ObjectNode ring = null;
		if (from == null) {
			problem = "ring.send before session.connect";
		} else {
			ring = shape(from, SignalProtocol.field(event, "to"), SignalProtocol.field(event, "room"),
					SignalProtocol.field(event, "action"));
			if (ring == null) {
				problem = "ring.send needs to (user@host or a user on your own host), room (letters, digits, . _ -) "
						+ "and action (" + String.join(", ", ACTIONS) + ")";
			}
		}
		if (problem != null) {
			BrowserRegistry.send(session, SignalProtocol.reason(SignalProtocol.ERROR, event.getSubject(), problem));
			return;
		}
		if (!Events.publish(CloudEvent.create(BUS_TYPE, SOURCE, null, ring))) {
			// No bus: this node's sockets are the only ones we can reach.
			deliver(ring);
		}
	}

	/// The ring as it travels, or null when it is malformed: `from` as given (the socket's own
	/// address), `to` completed with the caller's host when the page named a bare user, all lower case.
	static ObjectNode shape(String from, String to, String room, String action) {
		if (to == null || room == null || action == null) {
			return null;
		}
		String address = to.trim().toLowerCase();
		if (address.startsWith("sip:")) {
			address = address.substring(4);
		}
		if (address.indexOf('@') < 0) {
			int at = from.indexOf('@');
			if (at < 0) {
				return null;
			}
			address = address + from.substring(at);
		}
		String verb = action.trim().toLowerCase();
		if (!ADDRESS.matcher(address).matches() || !ROOM.matcher(room).matches() || !ACTIONS.contains(verb)) {
			return null;
		}
		return SignalProtocol.data().put("from", from.toLowerCase()).put("to", address).put("room", room)
				.put("action", verb);
	}

	/// Write one ring to the sockets this node holds for its `to`.
	static boolean deliver(ObjectNode ring) {
		String to = ring.path("to").asText(null);
		if (to == null) {
			return false;
		}
		return BrowserRegistry.deliver(to, SignalProtocol.event(SignalProtocol.RING_NOTIFY, null, ring.deepCopy()));
	}
}
