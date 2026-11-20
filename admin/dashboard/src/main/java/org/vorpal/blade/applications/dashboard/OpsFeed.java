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
/// problem is open until it is cleared, and a queue's depth is its last
/// minute's report, per node because every node keeps its own view. A service
/// cut off by a breaker (`remote.down`) only sends a notice: [OpsServlet]
/// reads which breakers are open now from the applications themselves. An
/// endpoint or trunk that keeps going down is raised as flapping ([Flapping]).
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

	/// `queue|node` → the latest `queue.depth`.
	private final Map<String, ObjectNode> queues = new ConcurrentHashMap<>();

	/// How often each endpoint and trunk went down: flapping is raised from it.
	private final Flapping flapping = new Flapping();

	/// How a flap is raised: [Problems#raise], or a test's own.
	interface Raise {
		void raise(String key, String summary, String open);
	}

	Raise raise = Problems::raise;

	/// The flap thresholds: [DashboardSettings#getFlapDowns] Downs within
	/// [DashboardSettings#getFlapWindowMinutes].
	java.util.function.Supplier<DashboardSettings> settings = () -> Notifier.settings == null ? null : Notifier.settings.get();

	/// The events that open, close or measure an issue, and a queue's depth.
	static final List<String> TYPES = java.util.Arrays.asList(BladeEventTypes.QUEUE_DEPTH,
			BladeEventTypes.ENDPOINT_DOWN, BladeEventTypes.ENDPOINT_UP, BladeEventTypes.REMOTE_DOWN,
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
				flapped(event, "endpoint", data.path("endpoint").asText(), node, "/blade/configurator/configurator.html?schema=proxy-balancer");
			}
			break;
		case BladeEventTypes.ENDPOINT_UP:
			if (endpointsDown.remove(data.path("endpoint").asText() + "|" + node) != null) {
				Notifier.notify("endpoint", false, data.path("endpoint").asText(), node, data.path("note").asText(null));
			}
			break;
		case BladeEventTypes.TRUNK_FAILED:
			if (trunksFailing.put(data.path("gateway").asText() + "|" + node, stamped(event, data)) == null) {
				Notifier.notify("trunk", true, data.path("gateway").asText(), node,
						(data.hasNonNull("status") ? data.path("status").asText() + " " : "") + data.path("reason").asText(""));
				flapped(event, "trunk", data.path("gateway").asText(), node, "/blade/configurator/configurator.html?schema=gateway");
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
			if (problems.put(problemKey(data, node), stamped(event, data)) == null) {
				Notifier.notify(notifyKind(data), true, data.path("key").asText(), node, data.path("summary").asText(null));
			}
			break;
		case BladeEventTypes.PROBLEM_CLEARED: {
			ObjectNode was = problems.remove(problemKey(data, node));
			if (data.path("key").asText("").startsWith("flapping:")) {
				flapping.reset(data.path("key").asText());
			}
			if (was != null) {
				Notifier.notify(notifyKind(was), false, data.path("key").asText(), node, null);
			}
			break;
		}
		case BladeEventTypes.QUEUE_DEPTH:
			queues.put(data.path("queue").asText() + "|" + node, stamped(event, data));
			break;
		default:
			break;
		}
	}

	/// A new Down: raise the flap once it is the threshold's within the window,
	/// and restate it on each Down after that.
	private void flapped(CloudEvent event, String kind, String subject, String node, String open) {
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
		if (flapping.down(key, at, downs, minutes * 60_000L)) {
			raise.raise(key, subject + " on " + node + " went down " + downs + " times in " + minutes
					+ " minutes. It stays here until you clear it, and comes back if it keeps going down.", open);
		}
	}

	/// The snapshot `/ops` serves.
	ObjectNode snapshot() {
		ObjectNode out = MAPPER.createObjectNode();
		out.set("endpointsDown", array(endpointsDown));
		out.set("trunksFailing", array(trunksFailing));
		out.set("queues", array(queues));
		out.set("problems", array(problems));
		return out;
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
