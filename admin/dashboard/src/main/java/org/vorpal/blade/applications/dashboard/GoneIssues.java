package org.vorpal.blade.applications.dashboard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import org.vorpal.blade.framework.v3.events.BladeEventTypes;

import com.fasterxml.jackson.databind.JsonNode;

/// Clears an open issue once what it is about is gone, so nothing stays open
/// forever because the one thing that could clear it no longer exists.
///
/// - Any issue raised on a server an admin shut down ([CrashRestarts]' record
///   says `stopped`): nothing on that server will report again.
/// - An endpoint Down on a server whose balancers no longer name that
///   endpoint: nothing pings it, so no `endpoint.up` will come.
///
/// The rig, 2026-11-28: engine0 was shut down on 11-26, and its call-state
/// warning and edge's "engine0 · OPTIONS 408" on engine2 stayed open in the
/// history ever since. The clear goes out like a clear by hand
/// ([OpsServlet#publishClear]), with `clearedBy` "dashboard" and the reason,
/// so Live and the history close it together. A problem the dashboard raised
/// to stay until someone clears it (a flap) is left to a person.
final class GoneIssues {

	private static final Logger logger = Logger.getLogger(GoneIssues.class.getName());

	/// One clear to publish: the raise's type, subject, server and application,
	/// and why.
	static final class Clear {
		final String type, subject, node, application, why;

		Clear(String type, String subject, String node, String application, String why) {
			this.type = type;
			this.subject = subject;
			this.node = node;
			this.application = application;
			this.why = why;
		}
	}

	/// How long a clear already sent is not sent again while it crosses the bus.
	static final long RESEND_MS = 10 * 60_000L;

	private static final Map<String, Long> sent = new HashMap<>();

	private GoneIssues() {
	}

	/// The clears due. `open` is the live feed's snapshot ([OpsFeed#snapshot]);
	/// `stopped` the servers an admin shut down; `endpoints` each server's
	/// balancer endpoint names, absent for a server whose balancers were not read.
	static List<Clear> find(JsonNode open, Set<String> stopped, Map<String, Set<String>> endpoints) {
		List<Clear> out = new ArrayList<>();
		for (JsonNode d : open.path("endpointsDown")) {
			String node = d.path("node").asText(""), endpoint = d.path("endpoint").asText("");
			String app = d.path("application").asText(null);
			if (stopped.contains(node)) {
				out.add(new Clear(BladeEventTypes.ENDPOINT_DOWN, endpoint, node, app, node + " was shut down"));
			} else if (endpoints.containsKey(node) && !endpoints.get(node).contains(endpoint)) {
				out.add(new Clear(BladeEventTypes.ENDPOINT_DOWN, endpoint, node, app,
						"no balancer on " + node + " names " + endpoint + " any more"));
			}
		}
		for (JsonNode t : open.path("trunksFailing")) {
			String node = t.path("node").asText("");
			if (stopped.contains(node)) {
				out.add(new Clear(BladeEventTypes.TRUNK_FAILED, t.path("gateway").asText(""), node,
						t.path("application").asText(null), node + " was shut down"));
			}
		}
		for (JsonNode p : open.path("problems")) {
			String node = p.path("node").asText(""), key = p.path("key").asText("");
			String why = stopped.contains(node) ? node + " was shut down" : flapGone(key, stopped, endpoints);
			if (why != null) {
				out.add(new Clear(BladeEventTypes.PROBLEM_RAISED, key, node, p.path("application").asText(null), why));
			}
		}
		return out;
	}

	/// Why a flap ([Flapping#problemKey], `flapping:kind:subject:node`) is about
	/// something gone, or null. A flap waits for a person, unless the server it
	/// happened on was shut down or the endpoint that kept going down is no
	/// longer named there: then it can never be seen again.
	static String flapGone(String key, Set<String> stopped, Map<String, Set<String>> endpoints) {
		if (!key.startsWith("flapping:")) {
			return null;
		}
		String rest = key.substring("flapping:".length());
		int k = rest.indexOf(':'), n = rest.lastIndexOf(':');
		if (k < 0 || n <= k) {
			return null;
		}
		String kind = rest.substring(0, k), subject = rest.substring(k + 1, n), node = rest.substring(n + 1);
		if (stopped.contains(node)) {
			return node + " was shut down";
		}
		if ("endpoint".equals(kind) && stopped.contains(subject)) {
			return subject + " was shut down";
		}
		if ("endpoint".equals(kind) && endpoints.containsKey(node) && !endpoints.get(node).contains(subject)) {
			return "no balancer on " + node + " names " + subject + " any more";
		}
		return null;
	}

	/// Each server's balancer endpoint names, from the `EndpointHealth` views:
	/// every endpoint a plan names, and every one with a health record.
	static Map<String, Set<String>> endpointsByServer(List<JsonNode> views) {
		Map<String, Set<String>> out = new HashMap<>();
		for (JsonNode v : views) {
			Set<String> names = out.computeIfAbsent(v.path("server").asText(), k -> new HashSet<>());
			v.path("health").path("plans").forEach(tiers -> tiers.forEach(
					tier -> tier.path("endpoints").forEach(ep -> names.add(ep.path("name").asText()))));
			v.path("health").path("endpointDetails").fieldNames().forEachRemaining(names::add);
		}
		return out;
	}

	/// The servers an admin shut down that have not started again.
	static Set<String> stopped(JsonNode restarts) {
		Set<String> out = new HashSet<>();
		restarts.path("servers").fields().forEachRemaining(e -> {
			if (e.getValue().has("stopped")) {
				out.add(e.getKey());
			}
		});
		return out;
	}

	/// Find and publish, once a minute from [AppSampling].
	static synchronized void check(long now) {
		List<JsonNode> views = NetworkServlet.balancerViewsOrNull();
		List<Clear> due = find(OpsFeed.FEED.snapshot(), stopped(CrashRestarts.snapshot()),
				views == null ? new HashMap<>() : endpointsByServer(views));
		sent.values().removeIf(at -> now - at > RESEND_MS);
		for (Clear c : due) {
			String key = c.type + '|' + c.subject + '|' + c.node + '|' + c.application;
			if (sent.containsKey(key)) {
				continue;
			}
			if (OpsServlet.publishClear(c.type, c.subject, c.node, c.application, "dashboard", "cleared: " + c.why)) {
				sent.put(key, now);
				logger.info("dashboard: cleared " + c.type + " " + c.subject + " on " + c.node + ": " + c.why);
			}
		}
	}
}
