package org.vorpal.blade.applications.dashboard;

import java.io.IOException;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// What is wrong now and what just happened, from the operations events
/// ([OpsFeed]), and the calls waiting in a queue now, from the queue
/// application's gauges.
///
/// URL: `/blade/dashboard/ops`. `GET` reads; `POST` clears one issue by hand
/// ([#doPost]).
@WebServlet("/ops")
public class OpsServlet extends HttpServlet {

	private static final long serialVersionUID = 1L;
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(OpsServlet.class.getName());

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if (Access.refusePlatform(req, resp, getServletContext())) {
			return;
		}
		resp.setContentType("application/json");
		resp.setCharacterEncoding("UTF-8");
		resp.setHeader("Cache-Control", "no-store");
		ObjectNode out = OpsFeed.FEED.snapshot();
		// A certificate's warning is read live (Certificates#open), raised on
		// the bus only once a day: the feed's copy of a raise is left out.
		com.fasterxml.jackson.databind.node.ArrayNode problems = MAPPER.createArrayNode();
		out.path("problems").forEach(p -> {
			String key = p.path("key").asText("");
			boolean ours = "blade-dashboard".equals(p.path("application").asText()) && RaisedProblems.owns(key);
			if (!key.startsWith("cert:") && !ours) {
				problems.add(p);
			}
		});
		problems.addAll(Certificates.open());
		// the platform problems this dashboard keeps on record, live across its restarts
		problems.addAll(RaisedProblems.open());
		out.set("problems", problems);
		out.set("queuedNow", queuedNow());
		out.set("remotesDown", remotesDown());
		out.put("mayClear", BusServlet.mayDelete(req));
		resp.getWriter().write(out.toString());
	}

	/// When an issue was last cleared by hand. Until the clear has crossed the
	/// bus and been stored ([#CLEAR_SETTLES_MS]), [AnalyticsServlet] reads the
	/// operations reports afresh rather than from its cache, so every range
	/// shows the clear once it lands.
	static volatile long clearedAt;
	static final long CLEAR_SETTLES_MS = 30_000L;

	/// Clears one issue by hand: publishes the event that would have cleared it
	/// (`problem.cleared`, `endpoint.up`, `trunk.unregistered`), carrying the
	/// raise's subject, server and application so both the live feed and the
	/// stored history pair it with the raise, plus who cleared it. Nothing is
	/// deleted: the raise and the hand clear both stay on record.
	///
	/// A clear says nothing about the cause. Applications report on the
	/// change, so an issue still true shows again only when its application
	/// next reports it. A service cut off by a breaker is not cleared here: it
	/// is read live from the breaker and goes when the breaker closes.
	///
	/// Body: `{"type": <the raise's event type>, "subject", "node",
	/// "application"}`. Needs the `Admin` or `Operator` role and the
	/// `X-Blade-Board` header, as deleting a parked event does.
	@Override
	protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if (Access.refusePlatform(req, resp, getServletContext())) {
			return;
		}
		resp.setContentType("application/json");
		resp.setCharacterEncoding("UTF-8");
		if (!BusServlet.mayDelete(req) || req.getHeader("X-Blade-Board") == null) {
			resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
			resp.getWriter().write("{\"error\":\"clearing an issue needs the Admin or Operator role\"}");
			return;
		}
		JsonNode in = MAPPER.readTree(req.getInputStream());
		String type = in.path("type").asText(""), subject = in.path("subject").asText(""),
				node = in.path("node").asText(""), application = in.path("application").asText(null);
		if (clearOf(type) == null) {
			resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
			resp.getWriter().write("{\"error\":\"only a problem, an endpoint down or a trunk failing clears by hand\"}");
			return;
		}
		if (subject.isEmpty() || node.isEmpty()) {
			resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
			resp.getWriter().write("{\"error\":\"subject and node name the issue\"}");
			return;
		}
		String user = req.getRemoteUser();
		boolean sent = publishClear(type, subject, node, application, user, "cleared by " + user + " on the dashboard");
		if (!sent) {
			resp.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
			resp.getWriter().write("{\"error\":\"the event bus did not take the clear\"}");
			return;
		}
		logger.info("dashboard: " + user + " cleared " + type + " " + subject + " on " + node);
		resp.getWriter().write("{\"cleared\":true}");
	}

	/// The event that clears a raise of `type` and the field naming its
	/// subject, or null for a type that is not cleared this way.
	static String[] clearOf(String type) {
		switch (type) {
		case BladeEventTypes.PROBLEM_RAISED:
			return new String[] { BladeEventTypes.PROBLEM_CLEARED, "key" };
		case BladeEventTypes.ENDPOINT_DOWN:
			return new String[] { BladeEventTypes.ENDPOINT_UP, "endpoint" };
		case BladeEventTypes.TRUNK_FAILED:
			return new String[] { BladeEventTypes.TRUNK_UNREGISTERED, "gateway" };
		default:
			return null;
		}
	}

	/// Publish the clear of one issue, carrying the raise's subject, server and
	/// application so the live feed and the stored history both pair it with the
	/// raise, plus who cleared it and why. By hand here; by [GoneIssues] when what
	/// the issue is about is gone.
	static boolean publishClear(String type, String subject, String node, String application, String by, String note) {
		String[] c = clearOf(type);
		boolean sent = c != null && Events.publish(c[0], subject, data -> data.put(c[1], subject).put("node", node)
				.put("application", application).put("clearedBy", by).put("note", note));
		if (sent) {
			clearedAt = System.currentTimeMillis();
		}
		return sent;
	}

	/// The services an application has cut off right now: every breaker that
	/// is open, read live from each application's `Remotes` MBean. Read live
	/// rather than kept from the `remote.down` events, because an application
	/// redeployed while its breaker was open never publishes the `remote.up`,
	/// and a list kept from events would show it down for good.
	private static com.fasterxml.jackson.databind.node.ArrayNode remotesDown() {
		com.fasterxml.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
		try (HealthServlet.CloseableContext ctx = new HealthServlet.CloseableContext()) {
			MBeanServer dr = (MBeanServer) ctx.lookup("java:comp/env/jmx/domainRuntime");
			for (JsonNode r : NetworkServlet.remotes(dr)) {
				if (r.path("open").asBoolean()) {
					ObjectNode e = out.addObject();
					e.put("kind", r.path("kind").asText());
					e.put("remote", r.path("remote").asText());
					e.put("application", r.path("application").asText());
					e.put("node", r.path("server").asText());
					e.put("reason", r.path("lastFailure").asText(null));
					e.put("time", java.time.Instant.ofEpochMilli(r.path("lastFailureAt").asLong()).toString());
				}
			}
		} catch (Exception e) {
			// a read that fails shows nothing down rather than failing the feed
		}
		return out;
	}

	/// The queue application's metrics MBeans, one per node.
	static final String QUEUE_METRICS = "vorpal.blade:Name=queue,Type=Metrics,*";

	/// Calls waiting in a queue right now, read live from the queue application's
	/// gauges on every node: `calls` summed, `longestMs` the longest wait on any
	/// node, `nodes` how many answered. Null values when no node runs the queue
	/// application, so the board can tell "none waiting" from "nothing to ask".
	///
	/// Live rather than from the `queue.depth` events: those come once a minute
	/// and only while a queue is busy.
	private static ObjectNode queuedNow() {
		ObjectNode out = MAPPER.createObjectNode();
		long calls = 0, longest = 0;
		int nodes = 0;
		try (HealthServlet.CloseableContext ctx = new HealthServlet.CloseableContext()) {
			MBeanServer dr = (MBeanServer) ctx.lookup("java:comp/env/jmx/domainRuntime");
			out.set("names", queueNames(dr));
			for (ObjectName on : dr.queryNames(new ObjectName(QUEUE_METRICS), null)) {
				Object json = HealthServlet.get(dr, on, "ReportJson");
				if (!(json instanceof String)) {
					continue;
				}
				JsonNode gauges = MAPPER.readTree((String) json).path("gauges");
				boolean seen = false;
				for (JsonNode g : gauges) {
					switch (g.path("name").asText()) {
					case "queued":
						calls += g.path("value").asLong();
						seen = true;
						break;
					case "queuedLongestMs":
						longest = Math.max(longest, g.path("value").asLong());
						break;
					default:
						break;
					}
				}
				if (seen) {
					nodes++;
				}
			}
		} catch (Exception e) {
			out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
		}
		if (nodes == 0) {
			out.putNull("calls");
			out.putNull("longestMs");
		} else {
			out.put("calls", calls);
			out.put("longestMs", longest);
		}
		out.put("nodes", nodes);
		return out;
	}

	/// Every queue the queue application runs, by name, from its running
	/// configuration on each server (the `queues` of its Configuration MBean's
	/// `currentJson`), sorted. The Traffic chart draws a line for each, idle
	/// or not, so an empty queue reads as a flat line under its name.
	private static com.fasterxml.jackson.databind.node.ArrayNode queueNames(MBeanServer dr) throws Exception {
		java.util.Set<String> names = new java.util.TreeSet<>();
		for (ObjectName on : dr.queryNames(new ObjectName("vorpal.blade:Type=Configuration,*"), null)) {
			if (!"queue".equals(AppsServlet.unquote(on.getKeyProperty("Name")))) {
				continue;
			}
			Object running = HealthServlet.get(dr, on, "CurrentJson");
			if (running instanceof String) {
				MAPPER.readTree((String) running).path("queues").fieldNames().forEachRemaining(names::add);
			}
		}
		com.fasterxml.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
		names.forEach(out::add);
		return out;
	}
}
