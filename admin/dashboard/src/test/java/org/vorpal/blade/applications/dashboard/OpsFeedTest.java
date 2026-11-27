package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.CloudEvent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// What is wrong now follows the latest event per thing per node, and an
/// endpoint or trunk that keeps going down is raised as flapping.
class OpsFeedTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static CloudEvent event(String type, String key, String value, String node) {
		ObjectNode data = MAPPER.createObjectNode();
		data.put(key, value).put("node", node);
		return CloudEvent.create(type, "/blade/test", value, data);
	}

	@Test
	void anEndpointIsDownUntilItComesBackOnThatNode() {
		OpsFeed feed = new OpsFeed();
		feed.apply(event(BladeEventTypes.ENDPOINT_DOWN, "endpoint", "sbc-east", "engine1"));
		feed.apply(event(BladeEventTypes.ENDPOINT_DOWN, "endpoint", "sbc-east", "engine2"));
		assertEquals(2, feed.snapshot().path("endpointsDown").size(), "each node's view is its own");

		feed.apply(event(BladeEventTypes.ENDPOINT_UP, "endpoint", "sbc-east", "engine1"));
		assertEquals(1, feed.snapshot().path("endpointsDown").size());
		assertEquals("engine2", feed.snapshot().path("endpointsDown").get(0).path("node").asText());
	}

	private static CloudEvent at(CloudEvent e, String time) {
		e.setTime(time);
		return e;
	}

	/// The rig on 2026-11-27: engine2's options refused for ten seconds, edge
	/// on engine1 announced the Down and never its answer, edge on engine2
	/// announced both. The Down says engine2 was overloaded, and that it has
	/// been heard answering since.
	@Test
	void aDownSaysWhyItWasRefusedAndThatAnotherNodeHeardItAnswer() {
		OpsFeed feed = new OpsFeed();
		ObjectNode overload = MAPPER.createObjectNode();
		overload.put("key", "overload").put("application", "options").put("node", "engine2")
				.put("summary", "Refusing new calls: SIP messages taking 200 ms or more");
		feed.apply(at(CloudEvent.create(BladeEventTypes.PROBLEM_RAISED, "/blade/options", "overload", overload),
				"2026-11-27T11:10:44.940Z"));
		CloudEvent down = event(BladeEventTypes.ENDPOINT_DOWN, "endpoint", "engine2", "engine1");
		((ObjectNode) down.getData()).put("note", "OPTIONS 503 Server busy");
		feed.apply(at(down, "2026-11-27T11:10:53.732Z"));
		feed.apply(at(event(BladeEventTypes.ENDPOINT_UP, "endpoint", "engine2", "engine2"), "2026-11-27T11:10:55.542Z"));
		ObjectNode cleared = MAPPER.createObjectNode();
		cleared.put("key", "overload").put("application", "options").put("node", "engine2");
		feed.apply(at(CloudEvent.create(BladeEventTypes.PROBLEM_CLEARED, "/blade/options", "overload", cleared),
				"2026-11-27T11:11:24.981Z"));

		com.fasterxml.jackson.databind.JsonNode d = feed.snapshot().path("endpointsDown").get(0);
		assertEquals("engine1", d.path("node").asText(), "engine1's own Down stays until engine1 says otherwise");
		assertEquals("engine2", d.path("answeredSince").path("node").asText());
		assertEquals("Refusing new calls: SIP messages taking 200 ms or more", d.path("refusedBy").path("summary").asText());
		assertEquals("2026-11-27T11:11:24.981Z", d.path("refusedBy").path("clearedAt").asText());
	}

	@Test
	void anOlderAnswerOrAnotherServersOverloadExplainsNothing() {
		OpsFeed feed = new OpsFeed();
		feed.apply(at(event(BladeEventTypes.ENDPOINT_UP, "endpoint", "engine2", "engine2"), "2026-11-27T11:00:00Z"));
		ObjectNode overload = MAPPER.createObjectNode();
		overload.put("key", "overload").put("application", "options").put("node", "engine1");
		feed.apply(at(CloudEvent.create(BladeEventTypes.PROBLEM_RAISED, "/blade/options", "overload", overload),
				"2026-11-27T11:10:44Z"));
		CloudEvent down = event(BladeEventTypes.ENDPOINT_DOWN, "endpoint", "engine2", "engine1");
		((ObjectNode) down.getData()).put("note", "OPTIONS 503 Server busy");
		feed.apply(at(down, "2026-11-27T11:10:53Z"));
		com.fasterxml.jackson.databind.JsonNode d = feed.snapshot().path("endpointsDown").get(0);
		assertTrue(d.path("answeredSince").isMissingNode());
		assertTrue(d.path("refusedBy").isMissingNode());
	}

	@Test
	void aRemoteCutOffIsNotKeptAsState() {
		OpsFeed feed = new OpsFeed();
		ObjectNode down = MAPPER.createObjectNode();
		down.put("kind", "rest").put("remote", "api.example.com").put("application", "irouter").put("node", "engine0")
				.put("reason", "HTTP 503");
		feed.apply(CloudEvent.create(BladeEventTypes.REMOTE_DOWN, "/blade/test", "api.example.com", down));
		assertEquals(true, feed.snapshot().path("remotesDown").isMissingNode(),
				"which breakers are open is read live from the applications, never kept from events");
	}

	@Test
	void aTrunkIsFailingUntilItRegisters() {
		OpsFeed feed = new OpsFeed();
		feed.apply(event(BladeEventTypes.TRUNK_FAILED, "gateway", "carrier-a", "engine0"));
		assertEquals(1, feed.snapshot().path("trunksFailing").size());
		feed.apply(event(BladeEventTypes.TRUNK_REGISTERED, "gateway", "carrier-a", "engine0"));
		assertEquals(0, feed.snapshot().path("trunksFailing").size());
	}

	@Test
	void aProblemAnApplicationRaisedStaysUntilItClearsIt() {
		OpsFeed feed = new OpsFeed();
		ObjectNode raised = MAPPER.createObjectNode();
		raised.put("key", "cert:sip.example.net").put("summary", "certificate expires in 6 days")
				.put("open", "/blade/configurator/configurator.html?schema=gateway").put("application", "gateway")
				.put("node", "engine0");
		feed.apply(CloudEvent.create(BladeEventTypes.PROBLEM_RAISED, "/blade/test", "cert:sip.example.net", raised));
		assertEquals("/blade/configurator/configurator.html?schema=gateway",
				feed.snapshot().path("problems").get(0).path("open").asText(), "the page that fixes it rides along");

		ObjectNode cleared = MAPPER.createObjectNode();
		cleared.put("key", "cert:sip.example.net").put("application", "gateway").put("node", "engine1");
		feed.apply(CloudEvent.create(BladeEventTypes.PROBLEM_CLEARED, "/blade/test", "cert:sip.example.net", cleared));
		assertEquals(1, feed.snapshot().path("problems").size(), "cleared on another node: still a problem here");
		cleared.put("node", "engine0");
		feed.apply(CloudEvent.create(BladeEventTypes.PROBLEM_CLEARED, "/blade/test", "cert:sip.example.net", cleared));
		assertEquals(0, feed.snapshot().path("problems").size());
	}

	@Test
	void aWarningNotifiesAsAWarning() {
		ObjectNode warning = MAPPER.createObjectNode().put("key", "overload.gc").put("kind", "warning");
		ObjectNode problem = MAPPER.createObjectNode().put("key", "overload");
		assertEquals("warning", OpsFeed.notifyKind(warning));
		assertEquals("problem", OpsFeed.notifyKind(problem));
	}

	/// Three new Downs for one endpoint on one server within the hour raise it
	/// as flapping; a Down restating one already open does not count; after an
	/// admin clears the flap, it takes three more before it comes back.
	@Test
	void anEndpointThatKeepsGoingDownIsRaisedAsFlappingUntilClearedByHand() {
		OpsFeed feed = new OpsFeed();
		java.util.List<String> raised = new java.util.ArrayList<>();
		feed.raise = (key, summary, open) -> raised.add(key);
		feed.settings = () -> null;
		long t0 = java.time.Instant.parse("2026-11-20T03:00:00Z").toEpochMilli();
		java.util.function.BiConsumer<String, Long> at = (type, ms) -> {
			CloudEvent e = event(type, "endpoint", "uas1", "engine0");
			e.setTime(java.time.Instant.ofEpochMilli(ms).toString());
			feed.apply(e);
		};
		String key = "flapping:endpoint:uas1:engine0";

		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0);
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 60_000); // the same outage restated
		at.accept(BladeEventTypes.ENDPOINT_UP, t0 + 120_000);
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 600_000);
		at.accept(BladeEventTypes.ENDPOINT_UP, t0 + 660_000);
		assertTrue(raised.isEmpty(), "two downs are not flapping");
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 1_200_000);
		assertEquals(java.util.List.of(key), raised, "the third down within the hour is");
		at.accept(BladeEventTypes.ENDPOINT_UP, t0 + 1_260_000);
		assertEquals(0, feed.snapshot().path("endpointsDown").size(), "up clears the down");

		ObjectNode cleared = MAPPER.createObjectNode();
		cleared.put("key", key).put("application", "blade-dashboard").put("node", "AdminServer");
		feed.apply(CloudEvent.create(BladeEventTypes.PROBLEM_CLEARED, "/blade/test", key, cleared));
		raised.clear();
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 1_300_000);
		at.accept(BladeEventTypes.ENDPOINT_UP, t0 + 1_360_000);
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 1_400_000);
		at.accept(BladeEventTypes.ENDPOINT_UP, t0 + 1_460_000);
		assertTrue(raised.isEmpty(), "a clear starts the count over");
		at.accept(BladeEventTypes.ENDPOINT_DOWN, t0 + 1_500_000);
		assertEquals(java.util.List.of(key), raised, "and three more bring it back");
	}

	/// Overload on engine0 raised and cleared by its application three times in
	/// the hour: gone from Issues between times, so it is raised as flapping,
	/// saying what the problem said. Raised again without a clear (this board
	/// restarted, or the problem restated) is not a cycle.
	@Test
	void aProblemThatKeepsComingAndGoingIsFlapping() {
		OpsFeed feed = new OpsFeed();
		java.util.Map<String, String> raised = new java.util.LinkedHashMap<>();
		feed.raise = (key, summary, open) -> raised.put(key, summary);
		feed.settings = () -> null;
		long t0 = java.time.Instant.parse("2026-11-22T10:53:00Z").toEpochMilli();
		java.util.function.BiConsumer<String, Long> at = (type, ms) -> {
			ObjectNode data = MAPPER.createObjectNode();
			data.put("key", "overload").put("application", "options").put("node", "engine0")
					.put("summary", "Refusing new calls: SIP messages taking 200 ms or more");
			CloudEvent e = CloudEvent.create(type, "/blade/test", "overload", data);
			e.setTime(java.time.Instant.ofEpochMilli(ms).toString());
			feed.apply(e);
		};
		at.accept(BladeEventTypes.PROBLEM_RAISED, t0);
		at.accept(BladeEventTypes.PROBLEM_RAISED, t0 + 10_000); // restated, not a cycle
		at.accept(BladeEventTypes.PROBLEM_CLEARED, t0 + 40_000);
		at.accept(BladeEventTypes.PROBLEM_RAISED, t0 + 120_000);
		at.accept(BladeEventTypes.PROBLEM_CLEARED, t0 + 160_000);
		assertTrue(raised.isEmpty(), "twice is not flapping");
		at.accept(BladeEventTypes.PROBLEM_RAISED, t0 + 600_000);
		at.accept(BladeEventTypes.PROBLEM_CLEARED, t0 + 640_000);
		String summary = raised.get("flapping:problem:options/overload:engine0");
		assertTrue(summary != null && summary.contains("was raised and cleared 3 times")
				&& summary.contains("last: Refusing new calls"), String.valueOf(summary));
		at.accept(BladeEventTypes.PROBLEM_RAISED, t0 + 700_000);
		at.accept(BladeEventTypes.PROBLEM_CLEARED, t0 + 740_000);
		assertTrue(raised.get("flapping:problem:options/overload:engine0").contains("4 times"), "restated as it is now");
	}

	@Test
	void downsSpreadWiderThanTheWindowAreNotFlapping() {
		OpsFeed feed = new OpsFeed();
		java.util.List<String> raised = new java.util.ArrayList<>();
		feed.raise = (key, summary, open) -> raised.add(key);
		feed.settings = () -> null;
		long t0 = java.time.Instant.parse("2026-11-20T03:00:00Z").toEpochMilli();
		for (int i = 0; i < 5; i++) {
			for (String type : new String[] { BladeEventTypes.TRUNK_FAILED, BladeEventTypes.TRUNK_REGISTERED }) {
				CloudEvent e = event(type, "gateway", "carrier-a", "engine0");
				e.setTime(java.time.Instant.ofEpochMilli(t0 + i * 31 * 60_000L).toString());
				feed.apply(e);
			}
		}
		assertTrue(raised.isEmpty(), "a failure every 31 minutes is never three in an hour");
	}
}
