package org.vorpal.blade.framework;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.sip.DetachedApplicationSession;
import org.vorpal.blade.framework.sip.DetachedRequest;
import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.v2.config.AttributeSelector;
import org.vorpal.blade.framework.v2.config.SessionParameters;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v2.logging.CapturingLogger;
import org.vorpal.blade.framework.v3.events.AnalyticsEvent;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.CloudEvent;
import org.vorpal.blade.framework.v3.events.EventBus;
import org.vorpal.blade.framework.v3.events.EventPublisher;

/// An application's configuration names the keys a call can be found by
/// (`session.sessionSelectors`): on the initial INVITE each one that matches
/// becomes an index key on the call, a `session.key` event, and an attribute
/// of the call's `callStarted`.
class SessionKeysTest {

	/// Records what would have gone to the topic.
	static final class Capture extends EventPublisher {
		final List<CloudEvent> sent = new ArrayList<>();

		Capture() {
			super(EventBus.CONNECTION_FACTORY_JNDI, EventBus.TOPIC_JNDI);
		}

		@Override
		public void publish(CloudEvent event) {
			sent.add(event);
		}

		@Override
		public void close() {
		}
	}

	private Capture bus;
	private SessionParameters saved;

	@BeforeEach
	void setUp() {
		CapturingLogger log = new CapturingLogger();
		SettingsManager.setSipLogger(log);
		AsyncSipServlet.setSipLogger(log);
		bus = new Capture();
		EventBus.register(bus);
		saved = Callflow.getSessionParameters();
		SessionParameters session = new SessionParameters();
		session.setSessionSelectors(Arrays.asList(
				new AttributeSelector("caller", "From", "^.*sip:(.*)@.*$", "$1"),
				new AttributeSelector("gucid", "Cisco-GUCID", "^(.+)$", "$1")));
		Callflow.setSessionParameters(session);
	}

	@AfterEach
	void tearDown() {
		Callflow.setSessionParameters(saved);
		EventBus.unregisterAll();
		SettingsManager.setSipLogger(null);
		AsyncSipServlet.setSipLogger(null);
	}

	private static DetachedRequest invite(DetachedApplicationSession app) throws Exception {
		app.setAttribute("VORPAL_SESSION", "0000ABCD");
		app.setAttribute("VORPAL_TIMESTAMP", Long.toHexString(1_787_780_167_411L).toUpperCase());
		return new DetachedRequest(app, "INVITE", "sip:+16465550100@carrier.example", "sip:bob@example.com");
	}

	@SuppressWarnings("unchecked")
	private static Map<String, String> keys(DetachedApplicationSession app) {
		return (Map<String, String>) app.getAttribute(Analytics.SESSION_KEYS);
	}

	@Test
	void everyKeyTheSelectorsFindIsOnTheCallAndOnItsCallStarted() throws Exception {
		DetachedApplicationSession app = new DetachedApplicationSession("gateway");
		DetachedRequest invite = invite(app);
		invite.setHeader("Cisco-GUCID", "RIG-T10-1794059238");

		AsyncSipServlet.applyOriginSelectors(invite, app, invite.getSession());

		assertEquals("+16465550100", keys(app).get("caller"));
		assertEquals("RIG-T10-1794059238", keys(app).get("gucid"));
		assertTrue(app.getIndexKeys().containsAll(Arrays.asList("+16465550100", "RIG-T10-1794059238")),
				"the container finds the call by them");
		assertEquals(2, bus.sent.stream().filter(e -> BladeEventTypes.SESSION_KEY.equals(e.getType())).count(),
				"one session.key event each: what the store indexes");

		AnalyticsEvent started = new Analytics().createEvent("callStarted", invite);
		assertEquals("+16465550100", started.getKeys().get("caller"));
		assertEquals("RIG-T10-1794059238", started.getKeys().get("gucid"));
		assertTrue(new Analytics().createEvent("callAnswered", invite).getKeys().isEmpty(),
				"only the call's first event carries them");

		// rig 2026-11-30: the sample analytics config's own callStarted attribute
		// "caller" (the outbound caller id) had shadowed the key of that name
		started.addAttribute("caller", "14153760002");
		CloudEvent wire = started.toCloudEvent("test", "gateway", "ashburn", "engine1", new java.util.Date());
		assertEquals("14153760002", wire.getData().path("caller").asText(), "the event's attribute");
		assertEquals("+16465550100", wire.getData().path("keys").path("caller").asText(), "the key, apart");
		assertEquals("RIG-T10-1794059238", wire.getData().path("keys").path("gucid").asText());
		assertFalse(new Analytics().createEvent("callAnswered", invite)
				.toCloudEvent("test", "gateway", "ashburn", "engine1", new java.util.Date()).getData().has("keys"),
				"no keys object where there are none");
	}

	@Test
	void aSelectorThatDoesNotMatchMakesNoKey() throws Exception {
		DetachedApplicationSession app = new DetachedApplicationSession("gateway");
		DetachedRequest invite = invite(app);

		AsyncSipServlet.applyOriginSelectors(invite, app, invite.getSession());

		assertEquals("+16465550100", keys(app).get("caller"));
		assertFalse(keys(app).containsKey("gucid"), "no Cisco-GUCID header, no gucid key");
		assertFalse(new Analytics().createEvent("callStarted", invite).getKeys().containsKey("gucid"));
	}
}
