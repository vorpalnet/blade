package org.vorpal.blade.services.events;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import javax.jms.Connection;
import javax.jms.ConnectionFactory;
import javax.jms.Destination;
import javax.jms.MessageConsumer;
import javax.jms.MessageListener;
import javax.jms.Session;
import javax.naming.InitialContext;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.sse.OutboundSseEvent;
import javax.ws.rs.sse.Sse;
import javax.ws.rs.sse.SseEventSink;

import org.vorpal.blade.framework.v3.events.DistributedMembers;
import org.vorpal.blade.framework.v3.events.EventCatalog;
import org.vorpal.blade.framework.v3.events.EventPublisher;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// The tap as a stream: live events pushed to the browser as server-sent events, one as each
/// is published, for as long as the page stays open (up to [#MAX_MINUTES]).
///
/// The [EventTapResource] collects for a window and returns the lot, which is right for "are events
/// flowing" and wrong for a page that follows a call step by step: a ten-second window shows a
/// step ten seconds late, and the gap between two windows loses whatever was published in it. This
/// keeps non-durable subscribers open instead, one per member of the partitioned topic (a message
/// lives on the member it was published to), with the same selector, the same masking and the
/// same role constraint as the tap (web.xml).
///
/// ## No thread is held
///
/// The resource method returns at once. JMS calls the listener when a message arrives and the
/// listener sends it down the sink; a container-managed scheduler sends a comment every
/// [#HEARTBEAT_SECONDS], which is how a closed page is noticed when nothing is being published,
/// and ends the stream at its time limit. An execute thread parked on a stream for minutes is a
/// thread the SIP container cannot have.
///
/// ## Filters
///
/// `type` matches one event type exactly, `prefix` every type that starts with it
/// (`org.vorpal.blade.call.`), and `subject` one call. All are optional; none is everything,
/// which a follower page filters for itself.
@Path("/stream")
public class EventStreamResource {

	private static final Logger logger = Logger.getLogger(EventStreamResource.class.getName());

	/// How long one stream may run. A page that wants longer reconnects, as `EventSource` does by
	/// itself.
	static final int MAX_MINUTES = 15;

	/// Streams open at once on this server. Each holds a JMS connection; a page left open in many
	/// tabs must not turn into many connections.
	static final int MAX_STREAMS = 20;

	static final int HEARTBEAT_SECONDS = 15;

	private static final AtomicInteger OPEN = new AtomicInteger();

	@Context
	private ServletContext servletContext;

	@Context
	private HttpServletRequest request;

	@GET
	@Produces(MediaType.SERVER_SENT_EVENTS)
	public void stream(@QueryParam("type") String type, @QueryParam("prefix") String prefix,
			@QueryParam("subject") String subject, @Context SseEventSink sink, @Context Sse sse) {
		open(selectorFor(type, prefix, subject), sink, sse);
	}

	/// The demo pages' stream: [#DEMO_STEP] events only, open to any signed-in account (web.xml).
	/// A rep following a demo call needs to see which step it is on, not the rest of the bus, which
	/// carries callers' numbers and transcripts and stays behind the Admin and Operator roles.
	@GET
	@Path("/demo")
	@Produces(MediaType.SERVER_SENT_EVENTS)
	public void demo(@Context SseEventSink sink, @Context Sse sse) {
		open(selectorFor(DEMO_STEP, null, null), sink, sse);
	}

	/// The event a demo callflow publishes at each step. Its data names the demo, the step and the
	/// page's token for the call (`walk`), and nothing about the caller.
	static final String DEMO_STEP = "org.vorpal.blade.demo.step";

	private void open(String selector, SseEventSink sink, Sse sse) {
		EventCatalog catalog = EventTapResource.currentCatalog(servletContext);
		if (catalog == null) {
			refuse(sink, sse, "no event catalog on this node");
			return;
		}
		if (OPEN.incrementAndGet() > MAX_STREAMS) {
			OPEN.decrementAndGet();
			refuse(sink, sse, "too many event streams open on this server; close a page and retry");
			return;
		}
		String user = (request == null || request.getRemoteUser() == null) ? "<unauthenticated>"
				: request.getRemoteUser();
		logger.info("event stream by " + user + " on " + catalog.getDefaultDestinationJndi()
				+ ((selector == null) ? " (everything)" : " selector " + selector));

		Stream stream = new Stream(sink, sse);
		try {
			InitialContext ctx = new InitialContext();
			ConnectionFactory factory = (ConnectionFactory) ctx.lookup(catalog.getConnectionFactoryJndi());
			Destination destination = (Destination) ctx.lookup(catalog.getDefaultDestinationJndi());
			ScheduledExecutorService scheduler = (ScheduledExecutorService) ctx
					.lookup("java:comp/DefaultManagedScheduledExecutorService");

			stream.connection = factory.createConnection();
			stream.connection.setExceptionListener(e -> stream.close("the event bus connection failed: " + e));
			MessageListener deliver = message -> {
				ObjectNode row = EventTapResource.describe(message, catalog);
				if (row != null) {
					stream.send(sse.newEventBuilder().name("event").mediaType(MediaType.APPLICATION_JSON_TYPE)
							.data(String.class, row.toString()).build());
				}
			};
			// Every member: the topic is partitioned, so a message lives on the one member it was
			// published to, and a consumer on the logical name hears one engine's share.
			stream.membership = DistributedMembers.register(catalog.getDefaultDestinationJndi(),
					new DistributedMembers.Listener() {
						@Override
						public void onAvailable(String memberName, Destination member) {
							stream.listen(memberName, member, selector, deliver);
						}

						@Override
						public void onUnavailable(String memberName) {
							stream.forget(memberName);
						}
					});
			if (stream.membership == null) {
				stream.listen("", destination, selector, deliver); // not distributed
			}
			long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(MAX_MINUTES);
			stream.heartbeat = scheduler.scheduleAtFixedRate(() -> {
				if (System.currentTimeMillis() >= deadline) {
					stream.close(null);
				} else {
					stream.send(sse.newEventBuilder().comment("still here").build());
				}
			}, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
			stream.connection.start();
			stream.send(sse.newEventBuilder().name("open").data(String.class,
					"{\"selector\":\"" + ((selector == null) ? "" : selector.replace("\"", "'")) + "\"}").build());
		} catch (Exception e) {
			stream.close("could not open the stream: " + e);
		}
	}

	/// One open stream: its sink, its JMS connection and its heartbeat. Closed once, by whichever
	/// notices first: a failed send (the page went away), the time limit, or a bus failure.
	private static final class Stream {
		private final SseEventSink sink;
		private final Sse sse;
		private final AtomicBoolean closed = new AtomicBoolean();
		volatile Connection connection;
		volatile ScheduledFuture<?> heartbeat;
		volatile Object membership;
		/// One session per member: a session delivers to its listeners on one thread, and
		/// members arrive while others are already delivering.
		private final Map<String, Session> members = new ConcurrentHashMap<>();

		/// Consume one member. Non-durable, by construction: no subscription name, no client id.
		void listen(String name, Destination member, String selector, MessageListener deliver) {
			if (closed.get()) {
				return;
			}
			try {
				Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
				MessageConsumer consumer = (selector == null) ? session.createConsumer(member)
						: session.createConsumer(member, selector);
				consumer.setMessageListener(deliver);
				Session old = members.put(name, session);
				if (old != null) {
					old.close();
				}
			} catch (Exception e) {
				logger.warning("event stream: member " + name + " not consumed: " + e);
			}
		}

		void forget(String name) {
			Session session = members.remove(name);
			if (session != null) {
				try {
					session.close();
				} catch (Exception ignore) {
					// the member is gone already
				}
			}
		}

		Stream(SseEventSink sink, Sse sse) {
			this.sink = sink;
			this.sse = sse;
		}

		void send(OutboundSseEvent event) {
			if (closed.get()) {
				return;
			}
			if (sink.isClosed()) {
				close(null);
				return;
			}
			sink.send(event).whenComplete((ok, failure) -> {
				if (failure != null) {
					close(null);
				}
			});
		}

		void close(String reason) {
			if (!closed.compareAndSet(false, true)) {
				return;
			}
			OPEN.decrementAndGet();
			if (heartbeat != null) {
				heartbeat.cancel(false);
			}
			if (reason != null && !sink.isClosed()) {
				logger.warning("event stream: " + reason);
				try {
					sink.send(sse.newEventBuilder().name("error").data(String.class, reason).build());
				} catch (Exception ignore) {
					// the page is gone; nothing to tell
				}
			}
			if (membership != null) {
				DistributedMembers.unregister(membership);
			}
			EventTapResource.close(connection);
			EventTapResource.close(sink);
		}
	}

	private static void refuse(SseEventSink sink, Sse sse, String reason) {
		try {
			sink.send(sse.newEventBuilder().name("error").data(String.class, reason).build());
		} finally {
			EventTapResource.close(sink);
		}
	}

	/// The tap's selector, plus a type prefix. `LIKE` with the selector's own escape character, so a
	/// prefix holding `_` or `%` matches those characters and nothing wider.
	static String selectorFor(String type, String prefix, String subject) {
		String base = EventTapResource.selectorFor(type, subject);
		if (prefix == null || prefix.isEmpty()) {
			return base;
		}
		String like = EventPublisher.PROP_TYPE + " LIKE '"
				+ prefix.replace("'", "''").replace("!", "!!").replace("%", "!%").replace("_", "!_")
				+ "%' ESCAPE '!'";
		return (base == null) ? like : base + " AND " + like;
	}
}
