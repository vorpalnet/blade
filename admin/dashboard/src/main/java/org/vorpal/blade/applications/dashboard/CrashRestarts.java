package org.vorpal.blade.applications.dashboard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// When a server restarted that nobody asked to restart: a crash, which Node
/// Manager restarted on its own.
///
/// WebLogic does not say who restarted a server. `NodeManagerRestartCount` is
/// no help: on the rig (2026-11-25) it rose for an admin's start and stayed put
/// when Node Manager restarted a killed engine1 ("Server failed so attempting
/// to restart"). What does tell them apart is the lifecycle task an admin's
/// start leaves on the server's ServerLifeCycleRuntime, which WebLogic keeps
/// for a while after it ends. So the minute sampling ([AppSampling]) reads
/// each running server's `ActivationTime`: when it changes, the server
/// restarted, and a start task begun since the last reading makes that the
/// admin's choice; no such task makes it a crash, whose time is kept. A
/// restart with no crash beside it was somebody's choice, and the board
/// counts it as working. A start through Node Manager directly, with no
/// AdminServer involved, leaves no task: the server's own log is asked then
/// ([#stoppedInOrder]), since an orderly stop is written there and a crash is
/// not; with nothing readable it is a crash, unless an admin's shutdown of
/// that server is on record. The AdminServer's own restart
/// leaves no task on any server: [#leaving] notes that it left in order, which
/// a crash never does.
///
/// Kept in `servers/<this server>/data/blade-dashboard/restarts.json` beside
/// the domain's other server data, so a redeploy of the dashboard keeps it.
/// Since when it has watched is kept too: a restart before that has no cause
/// on record.
final class CrashRestarts {

	private static final Logger logger = Logger.getLogger(CrashRestarts.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/// How many crash times are kept per server, newest last.
	static final int KEEP = 50;

	/// `{ "since": ms, "checkedAt": ms, "servers": { name: { "activated": ms, "crashes": [ms, ...], "stopped": ms, "leftInOrder": ms } } }`,
	/// `stopped` while a server an admin shut down has not started again,
	/// `leftInOrder` on this server from [#leaving] until its next reading.
	private static volatile ObjectNode state;

	private CrashRestarts() {
	}

	/// The domain's `servers` directory, the working directory's on WebLogic.
	static Path servers = Paths.get("servers");

	static Path file() {
		return servers.resolve(Paths.get(System.getProperty("weblogic.Name", "AdminServer"), "data", "blade-dashboard",
				"restarts.json"));
	}

	/// Read every running server's activation time and note each restart that
	/// no admin's start explains.
	static synchronized void check(MBeanServer dr, long now) {
		ObjectNode s = load();
		long since = s.path("checkedAt").asLong(now - 120_000L);
		try {
			ObjectName service = new ObjectName("com.bea:Name=DomainRuntimeService,"
					+ "Type=weblogic.management.mbeanservers.domainruntime.DomainRuntimeServiceMBean");
			for (ObjectName sr : (ObjectName[]) dr.getAttribute(service, "ServerRuntimes")) {
				Object name = HealthServlet.get(dr, sr, "Name");
				Object at = HealthServlet.get(dr, sr, "ActivationTime");
				if (name == null || !(at instanceof Number)) {
					continue;
				}
				ObjectName lc = new ObjectName("com.bea:Name=" + name + ",Type=ServerLifeCycleRuntime");
				long activated = ((Number) at).longValue();
				boolean chosen = startedByAdmin(dr, lc, since);
				// A restart no lifecycle task explains: its own log says whether it stopped in order.
				long before = s.path("servers").path(String.valueOf(name)).path("activated").asLong(0);
				if (!chosen && before > 0 && before != activated) {
					chosen = stoppedInOrder(dr, String.valueOf(name), Math.max(before, activated - 2 * 3_600_000L), activated);
				}
				observe(s, String.valueOf(name), activated, now, chosen);
			}
			noteAdminStops(dr, s);
			probeRecorded(dr, s);
		} catch (Exception e) {
			logger.log(Level.FINE, "restart counts unreadable", e);
			return;
		}
		// the reading time is kept with the record, so an admin's start is matched after a redeploy too
		s.put("checkedAt", now);
		save(s);
	}

	/// The dashboard is being undeployed, or its server is shutting down in
	/// order: one last reading, while this server still holds the lifecycle
	/// tasks that explain a restart, and a note that this server left in
	/// order. A crash never runs this, so a restart of this server with the
	/// note beside it was somebody's choice ([#observe]).
	///
	/// The rig, 2026-11-27: `systemctl restart weblogic` restarted the
	/// AdminServer half a minute after an admin's WLST restart of engine2. The
	/// AdminServer leaves no lifecycle task for its own restart, and engine2's
	/// start task went with the old AdminServer, so the board said both had
	/// failed and Node Manager restarted them.
	static synchronized void leaving(MBeanServer dr, long now) {
		if (dr != null) {
			check(dr, now);
		}
		ObjectNode s = load();
		s.with("servers").with(System.getProperty("weblogic.Name", "AdminServer")).put("leftInOrder", now);
		save(s);
	}

	private static volatile boolean probed;

	/// DIAGNOSTIC (2026-11-29, remove once Jeff confirms the log check on the
	/// rig): once per start, ask each server's log about every crash on record,
	/// and log the answer. Changes no record.
	private static void probeRecorded(MBeanServer dr, ObjectNode s) {
		if (probed) {
			return;
		}
		probed = true;
		s.path("servers").fields().forEachRemaining(e -> e.getValue().path("crashes").forEach(c -> {
			long at = c.asLong();
			logger.log(Level.INFO, "DIAGNOSTIC crash on record: " + e.getKey() + " at " + java.time.Instant.ofEpochMilli(at)
					+ " · its log says stopped in order: " + stoppedInOrder(dr, e.getKey(), at - 2 * 3_600_000L, at));
		}));
	}

	/// The server log lines an orderly stop writes and a crash never does: the
	/// state change into SHUTTING_DOWN or FORCE_SHUTTING_DOWN, and the JVM's
	/// shutdown hook (BEA-000388, `systemctl stop` or a SIGTERM).
	static final String STOPPED_IN_ORDER = "(MSGID = 'BEA-000365' AND MESSAGE LIKE '%SHUTTING_DOWN%')"
			+ " OR MSGID = 'BEA-000388'";

	/// Whether `server`'s own log records an orderly stop between `from` and
	/// `until`, read through its WLDF ServerLog accessor. A restart with no
	/// admin's start task (`systemctl restart weblogic`, Node Manager on its
	/// host, an admin's start whose task went with an AdminServer restarted
	/// since) is then somebody's choice, not a crash. The rig, 2026-11-29: of
	/// four restarts the board called crashes, three had Node Manager's "Server
	/// was shut down normally" and the server's own FORCE_SHUTTING_DOWN; only
	/// the killed engine1 had neither. WebLogic offers no Node Manager verdict
	/// over JMX (NodeManagerRuntimeMBean has only isReachable). Unreadable is
	/// false: the restart counts as before.
	static boolean stoppedInOrder(MBeanServer dr, String server, long from, long until) {
		try {
			for (ObjectName access : dr.queryNames(new ObjectName("com.bea:ServerRuntime=" + server
					+ ",Type=WLDFAccessRuntime,*"), null)) {
				Object log = dr.invoke(access, "lookupWLDFDataAccessRuntime", new Object[] { "ServerLog" },
						new String[] { String.class.getName() });
				if (log instanceof ObjectName) {
					Object n = dr.invoke((ObjectName) log, "getDataRecordCount", new Object[] { from, until, STOPPED_IN_ORDER },
							new String[] { "long", "long", String.class.getName() });
					logger.log(Level.INFO, "restart of " + server + ": " + n + " orderly-stop line(s) in its log before it");
					return n instanceof Number && ((Number) n).intValue() > 0;
				}
			}
			logger.log(Level.INFO, "restart of " + server + ": no ServerLog accessor to read");
		} catch (Exception unreadable) {
			logger.log(Level.INFO, "restart of " + server + ": its log could not be read", unreadable);
		}
		return false;
	}

	/// Whether an admin's start of this server began since `since` (with a
	/// minute to spare): a lifecycle task whose operation starts the server.
	static boolean startedByAdmin(MBeanServer dr, ObjectName lc, long since) {
		Object tasks = HealthServlet.get(dr, lc, "Tasks");
		if (!(tasks instanceof ObjectName[])) {
			return false;
		}
		for (ObjectName t : (ObjectName[]) tasks) {
			Object op = HealthServlet.get(dr, t, "Operation");
			Object begin = HealthServlet.get(dr, t, "BeginTime");
			if (op != null && String.valueOf(op).toLowerCase(java.util.Locale.ROOT).startsWith("start")
					&& begin instanceof Number && ((Number) begin).longValue() >= since - 60_000L) {
				return true;
			}
		}
		return false;
	}

	/// Note each server an admin shut down: a lifecycle task whose operation
	/// shuts it down (`shutdown`, `forceShutdown`), begun after the server's
	/// last activation. WebLogic forgets a finished task after a while; kept
	/// here, a server shut down on purpose stays on purpose until it starts
	/// again ([#observe] clears it), so the board need not call it down.
	static void noteAdminStops(MBeanServer dr, ObjectNode s) throws Exception {
		for (ObjectName lc : dr.queryNames(new ObjectName("com.bea:Type=ServerLifeCycleRuntime,*"), null)) {
			Object tasks = HealthServlet.get(dr, lc, "Tasks");
			if (!(tasks instanceof ObjectName[])) {
				continue;
			}
			for (ObjectName t : (ObjectName[]) tasks) {
				Object op = HealthServlet.get(dr, t, "Operation");
				Object begin = HealthServlet.get(dr, t, "BeginTime");
				if (op != null && String.valueOf(op).toLowerCase(java.util.Locale.ROOT).contains("shutdown")
						&& begin instanceof Number) {
					stoppedByAdmin(s, lc.getKeyProperty("Name"), ((Number) begin).longValue());
				}
			}
		}
	}

	/// Record an admin's shutdown of `server` begun at `at`, unless the server
	/// has started since. Package-private for the test.
	static void stoppedByAdmin(ObjectNode s, String server, long at) {
		ObjectNode one = s.with("servers").with(server);
		if (at > one.path("activated").asLong(0) && at > one.path("stopped").asLong(0)) {
			one.put("stopped", at);
		}
	}

	/// One reading of a server's activation time: a new one is a restart, a
	/// crash at its activation unless an admin's start (`byAdmin`) explains it.
	/// The first reading of a server only sets where it starts.
	/// Package-private for the test.
	static boolean observe(ObjectNode s, String server, long activated, long now, boolean byAdmin) {
		ObjectNode servers = s.with("servers");
		ObjectNode one = (ObjectNode) servers.get(server);
		if (one == null || !one.has("activated")) {
			if (one == null) {
				one = servers.putObject(server);
			}
			one.remove("count");
			one.put("activated", activated);
			one.withArray("crashes");
			return true;
		}
		if (activated == one.path("activated").asLong()) {
			// still the same run: an orderly exit noted was the dashboard's own redeploy
			one.remove("leftInOrder");
			return false;
		}
		// an admin's shutdown on record, or this server leaving in order ([#leaving]), was a choice
		boolean chosen = byAdmin || one.has("stopped") || one.has("leftInOrder");
		one.put("activated", activated);
		one.remove("stopped"); // it runs again: whatever stopped it is over
		one.remove("leftInOrder");
		if (!chosen) {
			ArrayNode crashes = one.withArray("crashes");
			crashes.add(activated);
			while (crashes.size() > KEEP) {
				crashes.remove(0);
			}
		}
		return true;
	}

	/// What the board reads: since when crashes are on record, and each
	/// server's crash times.
	static JsonNode snapshot() {
		return load();
	}

	/// When this server last wrote the record: a file changed since was
	/// edited by hand (an admin dropping a false crash), so it is read again
	/// rather than overwritten from memory.
	private static volatile long savedAt;

	private static ObjectNode load() {
		ObjectNode s = state;
		Path f = file();
		if (s != null && modified(f) == savedAt) {
			return s;
		}
		try {
			if (Files.exists(f)) {
				JsonNode read = MAPPER.readTree(Files.readAllBytes(f));
				if (read instanceof ObjectNode) {
					savedAt = modified(f);
					return state = (ObjectNode) read;
				}
			}
		} catch (Exception e) {
			logger.log(Level.WARNING, "restarts.json unreadable, starting a new record: " + e);
		}
		s = MAPPER.createObjectNode();
		s.put("since", System.currentTimeMillis());
		s.putObject("servers");
		return state = s;
	}

	private static long modified(Path f) {
		try {
			return Files.getLastModifiedTime(f).toMillis();
		} catch (Exception e) {
			return 0;
		}
	}

	private static void save(ObjectNode s) {
		try {
			Path f = file();
			Files.createDirectories(f.getParent());
			Path tmp = f.resolveSibling("restarts.json.tmp");
			Files.write(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s).getBytes(StandardCharsets.UTF_8));
			Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			savedAt = modified(f);
		} catch (Exception e) {
			logger.log(Level.WARNING, "restarts.json not written: " + e);
		}
	}
}
