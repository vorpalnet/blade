package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.CloudEvent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// An open issue whose subject is gone is cleared; one that can still be
/// cleared by what raised it, or that waits for a person, is not.
class GoneIssuesTest {

	private static final ObjectMapper M = new ObjectMapper();

	/// The rig, 2026-11-28: engine0 shut down by an admin on 11-26; edge on
	/// engine2 still held "engine0 · OPTIONS 408"; options' warning on engine0
	/// and three flaps the dashboard raised on AdminServer stayed open.
	@Test
	void whatIsGoneIsClearedAndAFlapWaitsForAPerson() throws Exception {
		JsonNode open = M.readTree("{\"endpointsDown\":[{\"endpoint\":\"engine0\",\"node\":\"engine2\",\"application\":\"edge\"},"
				+ "{\"endpoint\":\"engine1\",\"node\":\"engine2\",\"application\":\"edge\"}],"
				+ "\"trunksFailing\":[],"
				+ "\"problems\":[{\"key\":\"overload.locks\",\"node\":\"engine0\",\"application\":\"options\"},"
				+ "{\"key\":\"flapping:problem|options/overload|engine2\",\"node\":\"AdminServer\",\"application\":\"blade-dashboard\"}]}");
		Map<String, Set<String>> endpoints = new HashMap<>();
		endpoints.put("engine2", new HashSet<>(Arrays.asList("engine1", "engine2")));
		List<GoneIssues.Clear> due = GoneIssues.find(open, Collections.singleton("engine0"), endpoints);

		assertEquals(2, due.size());
		assertEquals("engine0", due.get(0).subject);
		assertEquals(BladeEventTypes.ENDPOINT_DOWN, due.get(0).type);
		assertTrue(due.get(0).why.contains("no balancer on engine2 names engine0"), due.get(0).why);
		assertEquals("overload.locks", due.get(1).subject);
		assertEquals("engine0", due.get(1).node);
	}

	@Test
	void aServerWhoseBalancersWereNotReadKeepsItsDowns() throws Exception {
		JsonNode open = M.readTree("{\"endpointsDown\":[{\"endpoint\":\"pbx\",\"node\":\"engine1\"}]}");
		assertTrue(GoneIssues.find(open, Collections.emptySet(), new HashMap<>()).isEmpty());
	}

	@Test
	void endpointsAreThoseAPlanNamesOrThatHaveHealth() throws Exception {
		JsonNode view = M.readTree("{\"server\":\"engine1\",\"health\":{\"plans\":{\"*\":[{\"endpoints\":[{\"name\":\"a\"}]}]},"
				+ "\"endpointDetails\":{\"b\":{}}}}");
		assertEquals(new HashSet<>(Arrays.asList("a", "b")),
				GoneIssues.endpointsByServer(Collections.singletonList(view)).get("engine1"));
	}

	/// Live forgot every open issue on a restart while the history kept it:
	/// replayed from the stored events, the down stays down and the cleared
	/// stays cleared, and nothing is notified again.
	@Test
	void theFeedIsRebuiltFromStoredEvents() {
		OpsFeed feed = new OpsFeed();
		java.util.Date t = new java.util.Date(1_795_700_000_000L);
		List<CloudEvent> history = Arrays.asList(
				OpsFeed.fromStored(new Object[] { t, "endpointDown", "engine2", "edge", "engine0", "OPTIONS 408", null, null, null, null }),
				OpsFeed.fromStored(new Object[] { t, "problemRaised", "engine1", "options", "overload", "busy", "warning", null, null, null }),
				OpsFeed.fromStored(new Object[] { new java.util.Date(t.getTime() + 1000), "problemCleared", "engine1", "options", "overload", null, null, null, null, null }));
		feed.replay(history);
		JsonNode snap = feed.snapshot();
		assertEquals(1, snap.path("endpointsDown").size());
		assertEquals("engine0", snap.path("endpointsDown").get(0).path("endpoint").asText());
		assertEquals(0, snap.path("problems").size());
	}

	/// Flaps about engine0 (shut down) or about an endpoint no balancer names any
	/// more can never recur; a flap on a running server waits for a person.
	@Test
	void aFlapAboutSomethingGoneIsCleared() {
		Set<String> stopped = Collections.singleton("engine0");
		Map<String, Set<String>> endpoints = new HashMap<>();
		endpoints.put("engine2", new HashSet<>(Arrays.asList("engine1", "engine2")));
		assertEquals("engine0 was shut down", GoneIssues.flapGone("flapping:problem:options/overload.locks:engine0", stopped, endpoints));
		assertEquals("engine0 was shut down", GoneIssues.flapGone("flapping:endpoint:engine0:engine2", stopped, endpoints));
		assertEquals(null, GoneIssues.flapGone("flapping:problem:options/overload:engine2", stopped, endpoints));
		assertEquals(null, GoneIssues.flapGone("overload", stopped, endpoints));
	}

	/// A restated raise keeps the time it opened, as the history counts it.
	@Test
	void aRepeatedRaiseKeepsItsFirstTime() {
		OpsFeed feed = new OpsFeed();
		feed.replay(Arrays.asList(
				OpsFeed.fromStored(new Object[] { new java.util.Date(1_795_000_000_000L), "problemRaised", "AdminServer", "blade-dashboard", "flapping:x", "3 times", null, null, null, null }),
				OpsFeed.fromStored(new Object[] { new java.util.Date(1_795_100_000_000L), "problemRaised", "AdminServer", "blade-dashboard", "flapping:x", "4 times", null, null, null, null })));
		JsonNode p = feed.snapshot().path("problems").get(0);
		assertEquals(java.time.Instant.ofEpochMilli(1_795_000_000_000L).toString(), p.path("time").asText());
		assertEquals("4 times", p.path("summary").asText());
	}
}
