package org.vorpal.blade.applications.dashboard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.vorpal.blade.framework.v3.events.Problems;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// The problems this dashboard raises about the platform (events parked on
/// the bus, a server near its metaspace ceiling, a stuck thread), kept on disk
/// so a restart of the dashboard neither raises them again nor forgets them.
///
/// Each check calls [#raise] on every reading while its condition holds and
/// [#clear] while it does not. The `problem.raised` that notifies and is
/// stored goes out only when the problem is new, or when its `restate` token
/// changes (metaspace restates each new whole percent); a restarted dashboard
/// reading the same condition sends nothing. A clear goes out for a problem on
/// record even when it ended while the dashboard was down. The rows Issues
/// shows come from this record ([#open], merged by [OpsServlet]), so they stay
/// on the board across restarts with their first raise as their age.
///
/// Kept in `servers/<this server>/data/blade-dashboard/problems.json` beside
/// [CrashRestarts]' record.
final class RaisedProblems {

	private static final Logger logger = Logger.getLogger(RaisedProblems.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/// How a problem goes out: [Problems], or a test's own.
	interface Publisher {
		void raise(String key, String summary, String open);

		void clear(String key);
	}

	static Publisher publisher = new Publisher() {
		@Override
		public void raise(String key, String summary, String open) {
			Problems.raise(key, summary, open);
		}

		@Override
		public void clear(String key) {
			Problems.clear(key);
		}
	};

	/// `{ key: { "summary", "open", "restate", "firstRaised" } }`; null until loaded.
	private static ObjectNode state;

	/// Package-private for the test: a record other than the file.
	static Path file = Paths.get("servers", System.getProperty("weblogic.Name", "AdminServer"), "data",
			"blade-dashboard", "problems.json");

	private RaisedProblems() {
	}

	/// The condition holds: on record with this summary, published if new or
	/// if `restate` differs from the one last published.
	static synchronized void raise(String key, String summary, String open, String restate, long now) {
		ObjectNode s = load();
		ObjectNode was = (ObjectNode) s.get(key);
		boolean publish = was == null || !Objects.equals(restate, was.path("restate").asText(null));
		ObjectNode one = was != null ? was : s.putObject(key);
		if (was == null) {
			one.put("firstRaised", now);
		}
		boolean changed = publish || !summary.equals(one.path("summary").asText());
		one.put("summary", summary);
		if (open != null) {
			one.put("open", open);
		}
		if (restate != null) {
			one.put("restate", restate);
		}
		if (publish) {
			publisher.raise(key, summary, open);
		}
		if (changed) {
			save(s);
		}
	}

	static void raise(String key, String summary, String open) {
		raise(key, summary, open, null, System.currentTimeMillis());
	}

	/// The condition is gone: cleared if it is on record, else nothing.
	static synchronized void clear(String key) {
		ObjectNode s = load();
		if (s.remove(key) != null) {
			publisher.clear(key);
			save(s);
		}
	}

	/// The keys on record that start with `prefix`.
	static synchronized List<String> keys(String prefix) {
		List<String> out = new ArrayList<>();
		load().fieldNames().forEachRemaining(k -> {
			if (k.startsWith(prefix)) {
				out.add(k);
			}
		});
		return out;
	}

	static synchronized boolean owns(String key) {
		return load().has(key);
	}

	/// Each problem on record, as a `problem.raised` reads: the rows
	/// [OpsServlet] shows live, opened at the first raise.
	static synchronized ArrayNode open() {
		ArrayNode out = MAPPER.createArrayNode();
		String server = System.getProperty("weblogic.Name", "AdminServer");
		for (Iterator<Map.Entry<String, JsonNode>> it = load().fields(); it.hasNext();) {
			Map.Entry<String, JsonNode> e = it.next();
			ObjectNode p = out.addObject();
			p.put("application", "blade-dashboard");
			p.put("appName", "blade-dashboard");
			p.put("key", e.getKey());
			p.put("summary", e.getValue().path("summary").asText());
			if (e.getValue().hasNonNull("open")) {
				p.put("open", e.getValue().path("open").asText());
			}
			p.put("node", server);
			p.put("server", server);
			p.put("time", java.time.Instant.ofEpochMilli(e.getValue().path("firstRaised").asLong()).toString());
		}
		return out;
	}

	/// Package-private for the test: forget what is loaded.
	static synchronized void reset() {
		state = null;
	}

	private static ObjectNode load() {
		if (state != null) {
			return state;
		}
		try {
			if (Files.exists(file)) {
				JsonNode read = MAPPER.readTree(Files.readAllBytes(file));
				if (read instanceof ObjectNode) {
					return state = (ObjectNode) read;
				}
			}
		} catch (Exception e) {
			logger.log(Level.WARNING, "problems.json unreadable, starting a new record: " + e);
		}
		return state = MAPPER.createObjectNode();
	}

	private static void save(ObjectNode s) {
		try {
			Files.createDirectories(file.toAbsolutePath().getParent());
			Path tmp = file.resolveSibling("problems.json.tmp");
			Files.write(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(s));
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (Exception e) {
			logger.log(Level.WARNING, "problems.json not written: " + e);
		}
	}
}
