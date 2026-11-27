package org.vorpal.blade.applications.dashboard;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Problems;
import org.vorpal.blade.framework.v3.events.CloudEvent;
import org.vorpal.blade.framework.v3.events.EventSubscriber;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// What is wrong on the platform now, as the dashboard's Operations panel
/// shows it live.
///
/// Kept as state, keyed so the latest event wins: an endpoint is down until
/// its `endpoint.up`, a trunk is failing until its `trunk.registered`, a
/// problem is open until it is cleared, per node because every node keeps its
/// own view. A service
/// cut off by a breaker (`remote.down`) only sends a notice: [OpsServlet]
/// reads which breakers are open now from the applications themselves. An
/// endpoint or trunk that keeps going down, or a problem its application keeps
/// raising and clearing, is raised as flapping ([Flapping]).
///
/// Held in memory on this server only, fed by a subscription
/// `DashboardSettingsStartup` opens once the settings exist. Live, not durable:
/// a dashboard opened after an outage shows the outage from its next event, and
/// the history belongs to whatever stores events, not to a screen.
final class OpsFeed implements EventSubscriber.Handler {

	/// This subscriber's name on the broker, and its metric key.
	static final String SUBSCRIPTION = "blade-dashboard-ops";

	/// The one feed this application keeps, read by [OpsServlet].
	static final OpsFeed FEED = new OpsFeed();

	private static final ObjectMapper MAPPER = new ObjectMapper();

	/// `endpoint|node` → the `endpoint.down` still in force.
	private final Map<String, ObjectNode> endpointsDown = new ConcurrentHashMap<>();

	/// `gateway|node` → the `trunk.failed` still in force.
	private final Map<String, ObjectNode> trunksFailing = new ConcurrentHashMap<>();

	/// `application|key|node` → the `problem.raised` still in force: a problem
	/// an application reported with the page that fixes it.
	private final Map<String, ObjectNode> problems = new ConcurrentHashMap<>();

	/// `remote|application|node` for each breaker this feed saw open: only so
	/// a notice goes out on the change. Which are open now, [OpsServlet] reads
	/// from the applications.
	private final java.util.Set<String> remotesCut = ConcurrentHashMap.newKeySet();

	/// How often each endpoint and trunk went down: flapping is raised from it.
	private final Flapping flapping = new Flapping();

	/// `endpoint` → the newest `endpoint.up` for it from any node. A Down is
	/// one node's view; another node that has heard the endpoint answer since
	/// says the Down may be stale (its node never announced the answer).
	private final Map<String, ObjectNode> lastUp = new ConcurrentHashMap<>();

	/// `server` → its newest overload episode (`overload` raised by options),
	/// with `clearedAt` once it ended. An endpoint named for one of these
	/// servers that answered 503 at that moment refused because of it.
	private final Map<String, ObjectNode> overloads = new ConcurrentHashMap<>();

	/// How far before a Down an overload of the endpoint's server may have
	/// started and still be its cause.
	static final long REFUSAL_SLACK_MS = 120_000L;

	/// How a flap is raised: [Problems#raise], or a test's own.
	interface Raise {
		void raise(String key, String summary, String open);
	}

	Raise raise = Problems::raise;

	/// The flap thresholds: [DashboardSettings#getFlapDowns] Downs within
	/// [DashboardSettings#getFlapWindowMinutes].
	java.util.function.Supplier<DashboardSettings> settings = () -> Notifier.settings == null ? null : Notifier.settings.get();

	/// The events that open, close or measure an issue.
	static final List<String> TYPES = java.util.Arrays.asList(BladeEventTypes.ENDPOINT_DOWN, BladeEventTypes.ENDPOINT_UP, BladeEventTypes.REMOTE_DOWN,
			BladeEventTypes.REMOTE_UP, BladeEventTypes.TRUNK_REGISTERED, BladeEventTypes.TRUNK_FAILED,
			BladeEventTypes.TRUNK_UNREGISTERED, BladeEventTypes.PROBLEM_RAISED, BladeEventTypes.PROBLEM_CLEARED);

	@Override
	public void handle(List<CloudEvent> batch) {
		for (CloudEvent event : batch) {
			apply(event);
		}
	}

	/// Fold one event into the state and the feed. Package-private and free of
	/// JMS, so it is tested directly.
	void apply(CloudEvent event) {
		if (event == null || event.getType() == null) {
			return;
		}
		ObjectNode data = event.fields();
		String node = data.path("node").asText("");
		switch (event.getType()) {
		case BladeEventTypes.ENDPOINT_DOWN:
			if (endpointsDown.put(data.path("endpoint").asText() + "|" + node, stamped(event, data)) == null) {
				Notifier.notify("endpoint", true, data.path("endpoint").asText(), node, data.path("note").asText(null));
				flapped(event, "endpoint", data.path("endpoint").asText(), node, "/blade/configurator/configurator.html?schema=proxy-balancer", null);
			}
			break;
		case BladeEventTypes.ENDPOINT_UP:
			lastUp.merge(data.path("endpoint").asText(), stamped(event, data),
					(was, now) -> millis(now) >= millis(was) ? now : was);
			if (endpointsDown.remove(data.path("endpoint").asText() + "|" + node) != null) {
				Notifier.notify("endpoint", false, data.path("endpoint").asText(), node, data.path("note").asText(null));
			}
			break;
		case BladeEventTypes.TRUNK_FAILED:
			if (trunksFailing.put(data.path("gateway").asText() + "|" + node, stamped(event, data)) == null) {
				Notifier.notify("trunk", true, data.path("gateway").asText(), node,
						(data.hasNonNull("status") ? data.path("status").asText() + " " : "") + data.path("reason").asText(""));
				flapped(event, "trunk", data.path("gateway").asText(), node, "/blade/configurator/configurator.html?schema=gateway", null);
			}
			break;
		case BladeEventTypes.TRUNK_REGISTERED:
		case BladeEventTypes.TRUNK_UNREGISTERED:
			if (trunksFailing.remove(data.path("gateway").asText() + "|" + node) != null) {
				Notifier.notify("trunk", false, data.path("gateway").asText(), node, "registered again");
			}
			break;
		case BladeEventTypes.REMOTE_DOWN:
			if (remotesCut.add(data.path("remote").asText() + "|" + data.path("application").asText() + "|" + node)) {
				Notifier.notify("remote", true, data.path("remote").asText(), node, data.path("note").asText(null));
			}
			break;
		case BladeEventTypes.REMOTE_UP:
			if (remotesCut.remove(data.path("remote").asText() + "|" + data.path("application").asText() + "|" + node)) {
				Notifier.notify("remote", false, data.path("remote").asText(), node, null);
			}
			break;
		case BladeEventTypes.PROBLEM_RAISED:
			if (OVERLOAD.equals(data.path("key").asText()) && !node.isEmpty()) {
				overloads.put(node, stamped(event, data));
			}
			if (problems.put(problemKey(data, node), stamped(event, data)) == null) {
				Notifier.notify(notifyKind(data), true, data.path("key").asText(), node, data.path("summary").asText(null));
			}
			break;
		case BladeEventTypes.PROBLEM_CLEARED: {
			ObjectNode was = problems.remove(problemKey(data, node));
			ObjectNode episode = OVERLOAD.equals(data.path("key").asText()) ? overloads.get(node) : null;
			if (episode != null && !episode.has("clearedAt")) {
				episode.put("clearedAt", event.getTime());
			}
			if (data.path("key").asText("").startsWith("flapping:")) {
				flapping.reset(data.path("key").asText());
			}
			if (was != null) {
				Notifier.notify(notifyKind(was), false, data.path("key").asText(), node, null);
				// A problem its application raises and clears by itself
				// (overload) is gone from Issues between times; raised and
				// cleared often, it is flapping. Counted on the clear, so a
				// problem restated after this dashboard restarts is not a
				// cycle, and a flap is never counted as one.
				// The subject is `application/key`: the flap is raised by this
				// dashboard, so the key carries whose problem it is, and the
				// board opens that application's settings and that server's log.
				if (!data.path("key").asText("").startsWith("flapping:")) {
					String app = was.path("application").asText("");
					String open = was.hasNonNull("open") ? was.path("open").asText()
							: app.isEmpty() ? null : "/blade/configurator/configurator.html?schema=" + app;
					flapped(event, "problem", (app.isEmpty() ? "" : app + "/") + data.path("key").asText(), node, open,
							was.path("summary").asText(null));
				}
			}
			break;
		}
		default:
			break;
		}
	}

	/// A new Down, or a new raise of a problem: raise the flap once it is the
	/// threshold's within the window, and restate it on each one after that.
	/// `last` is what the problem said this time, so the flap says what keeps
	/// happening.
	private void flapped(CloudEvent event, String kind, String subject, String node, String open, String last) {
		DashboardSettings s = settings.get();
		int downs = s == null ? 3 : s.getFlapDowns();
		int minutes = s == null ? 60 : s.getFlapWindowMinutes();
		long at;
		try {
			at = java.time.Instant.parse(event.getTime()).toEpochMilli();
		} catch (RuntimeException unstamped) {
			at = System.currentTimeMillis();
		}
		String key = Flapping.problemKey(kind, subject, node);
		int times = flapping.down(key, at, minutes * 60_000L);
		if (times >= downs) {
			boolean problem = "problem".equals(kind);
			int slash = problem ? subject.indexOf('/') : -1;
			String named = slash > 0 ? subject.substring(slash + 1) + " from " + subject.substring(0, slash) : subject;
			raise.raise(key, named + " on " + node + (problem ? " was raised and cleared " : " went down ") + times + " times in "
					+ minutes + " minutes" + (last == null ? "" : ", last: " + last) + ". It stays here until you clear it,"
					+ " and comes back if it" + (problem ? " keeps happening." : " keeps going down."), open);
		}
	}

	/// The snapshot `/ops` serves.
	ObjectNode snapshot() {
		ObjectNode out = MAPPER.createObjectNode();
		ArrayNode downs = MAPPER.createArrayNode();
		endpointsDown.values().forEach(d -> downs.add(explained(d)));
		out.set("endpointsDown", downs);
		out.set("trunksFailing", array(trunksFailing));
		out.set("problems", array(problems));
		return out;
	}

	/// The options application's overload episode key ([Problems] key).
	static final String OVERLOAD = "overload";

	/// A Down with what else the feed knows about it: `answeredSince`, the
	/// newer `endpoint.up` another node published for the same endpoint, and
	/// `refusedBy`, the overload episode of the server the endpoint is named
	/// for, begun shortly before the Down. The board puts both in words, so a
	/// Down that is stale, or a refusal the endpoint's own overload protection
	/// made, reads as what it is.
	private ObjectNode explained(ObjectNode down) {
		ObjectNode out = down.deepCopy();
		long at = millis(down);
		String endpoint = down.path("endpoint").asText();
		ObjectNode up = lastUp.get(endpoint);
		if (up != null && millis(up) > at && !up.path("node").asText().equals(down.path("node").asText())) {
			out.set("answeredSince", up.deepCopy());
		}
		ObjectNode episode = overloads.get(endpoint);
		if (episode != null && down.path("note").asText("").contains("503")) {
			long began = millis(episode);
			if (began <= at && at - began <= REFUSAL_SLACK_MS) {
				out.set("refusedBy", episode.deepCopy());
			}
		}
		return out;
	}

	/// An event's stamped `time` in milliseconds, 0 if it has none.
	private static long millis(ObjectNode stamped) {
		try {
			return java.time.Instant.parse(stamped.path("time").asText()).toEpochMilli();
		} catch (RuntimeException unstamped) {
			return 0L;
		}
	}

	/// `warning` for a problem raised as one ([Problems#warn]), else `problem`:
	/// the kind a notification goes out as, so each can be chosen apart.
	static String notifyKind(ObjectNode data) {
		return Problems.WARNING.equals(data.path("kind").asText(null)) ? "warning" : "problem";
	}

	private static String problemKey(ObjectNode data, String node) {
		return data.path("application").asText("") + "|" + data.path("key").asText() + "|" + node;
	}

	private static ObjectNode stamped(CloudEvent event, ObjectNode data) {
		ObjectNode copy = data.deepCopy();
		copy.put("time", event.getTime());
		return copy;
	}

	private static ArrayNode array(Map<String, ObjectNode> state) {
		ArrayNode out = MAPPER.createArrayNode();
		state.values().forEach(out::add);
		return out;
	}
}
