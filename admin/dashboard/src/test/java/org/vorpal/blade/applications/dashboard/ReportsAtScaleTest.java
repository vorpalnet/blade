package org.vorpal.blade.applications.dashboard;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;

import javax.persistence.EntityManagerFactory;
import javax.persistence.Persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/// Every dashboard report timed against a large call center's volume: 200,000 calls a day
/// through one cluster. Off unless asked, since it loads millions of rows:
///
/// ```
/// ./mvnw -q -pl admin/dashboard test -Dtest=ReportsAtScaleTest -Dscale.days=1 -DargLine=-Xmx20g
/// ```
///
/// `scale.days` is how many days of calls to load, ending at "now", and `scale.perDay` the calls a
/// day (default 200,000). Each report runs over that whole window, as the board's range of the
/// same length asks for it, and prints its time, the memory it allocated, and its rows; the table
/// also lands in `target/scale-report.txt`.
///
/// What it measures: the database runs in a process of its own (an HSQLDB server), so `alloc MB`
/// is the dashboard's own work, reading rows over JDBC and counting them in Java, and `ms` is that
/// plus the database's time. The production views are views over the EVENTS table on Oracle, not
/// tables, so the database's share of the time here is a floor.
/// Server samples, counters, conversation and dispositions are not loaded; their reports run empty.
@EnabledIfSystemProperty(named = "scale.days", matches = "\\d+")
class ReportsAtScaleTest {

	private static final Instant NOW = Instant.parse("2026-10-03T12:00:00Z");
	private static final String[] APPS = { "gateway", "gateway", "irouter", "meetings", "agent", "transfer" };

	@Test
	void everyReportAtCallCenterVolume() throws Exception {
		int days = Integer.getInteger("scale.days");
		int perDay = Integer.getInteger("scale.perDay", 200_000);
		TimeZone saved = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		// The database in a process of its own, so what is measured here is the dashboard's share:
		// reading rows over JDBC and counting them in Java, as against Oracle.
		String jar = Paths.get(org.hsqldb.server.Server.class.getProtectionDomain().getCodeSource().getLocation().toURI())
				.toString();
		Process db = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx20g",
				"-cp", jar, "org.hsqldb.server.Server", "--database.0", "mem:scale", "--dbname.0", "scale", "--port", "9137",
				"--silent", "true", "--trace", "false").redirectErrorStream(true)
				.redirectOutput(new java.io.File("target/scale-db.log")).start();
		String url = "jdbc:hsqldb:hsql://localhost:9137/scale";
		for (int i = 0; ; i++) {
			try (Connection probe = DriverManager.getConnection(url, "sa", "")) {
				break;
			} catch (java.sql.SQLException notYet) {
				if (i > 100) {
					throw notYet;
				}
				Thread.sleep(200);
			}
		}
		try (Connection c = DriverManager.getConnection(url, "sa", "")) {
			schema(c);
			long t0 = System.nanoTime();
			long rows = load(c, days, perDay);
			String loaded = String.format("%,d calls over %d day(s), %,d rows, loaded in %.0f s", (long) days * perDay,
					days, rows, (System.nanoTime() - t0) / 1e9);
			System.out.println(loaded);

			Map<String, Object> props = new HashMap<>();
			props.put("javax.persistence.jdbc.url", url);
			runAll(props, days, loaded, "target/scale-report.txt");
			try (Statement s = c.createStatement()) {
				s.execute("SHUTDOWN");
			}
		} finally {
			db.destroy();
			TimeZone.setDefault(saved);
		}
	}

	/// The same calls written into a real database's raw tables (`applications`, `sessions`,
	/// `session_keys`, `events`, payloads as JSON), so each report runs through that database's own
	/// views, `v_call_ends` among them. Set `BLADE_REPORTS_URL`, `BLADE_REPORTS_USER` and
	/// `BLADE_REPORTS_PASSWORD` to a scratch database with the schema and views applied, as for
	/// [ReportsOnDatabaseTest]. It refuses a database holding any row, and empties the four tables
	/// when it finishes. Output: `target/scale-report-<dialect>.txt`.
	@Test
	@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "BLADE_REPORTS_URL", matches = ".+")
	void everyReportOnARealDatabase() throws Exception {
		int days = Integer.getInteger("scale.days");
		int perDay = Integer.getInteger("scale.perDay", 200_000);
		String url = System.getenv("BLADE_REPORTS_URL");
		TimeZone saved = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		try (Connection c = DriverManager.getConnection(url, System.getenv("BLADE_REPORTS_USER"),
				System.getenv("BLADE_REPORTS_PASSWORD"))) {
			org.vorpal.blade.framework.v3.jdbc.Dialect dialect = org.vorpal.blade.framework.v3.jdbc.Dialect.of(c);
			for (String table : new String[] { "events", "session_keys", "sessions", "applications" }) {
				try (Statement s = c.createStatement(); java.sql.ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
					rs.next();
					if (rs.getLong(1) > 0) {
						throw new IllegalStateException(table + " holds rows: point BLADE_REPORTS_URL at an empty scratch database");
					}
				}
			}
			try {
				long t0 = System.nanoTime();
				long rows = loadRaw(c, days, perDay);
				if (dialect == org.vorpal.blade.framework.v3.jdbc.Dialect.ORACLE) {
					try (Statement s = c.createStatement()) {
						s.execute("BEGIN DBMS_STATS.GATHER_SCHEMA_STATS(USER); END;");
					}
				}
				String loaded = String.format("%s: %,d calls over %d day(s), %,d rows, loaded in %.0f s", dialect,
						(long) days * perDay, days, rows, (System.nanoTime() - t0) / 1e9);
				System.out.println(loaded);
				Map<String, Object> props = new HashMap<>();
				props.put("javax.persistence.jdbc.url", url);
				props.put("javax.persistence.jdbc.user", System.getenv("BLADE_REPORTS_USER"));
				props.put("javax.persistence.jdbc.password", System.getenv("BLADE_REPORTS_PASSWORD"));
				props.put("javax.persistence.jdbc.driver", DriverManager.getDriver(url).getClass().getName());
				runAll(props, days, loaded, "target/scale-report-" + dialect.name().toLowerCase() + ".txt");
			} finally {
				c.setAutoCommit(true);
				// -Dscale.keep=true leaves the rows, to read a query plan by hand; empty the tables after.
				if (Boolean.getBoolean("scale.keep")) {
					return;
				}
				try (Statement s = c.createStatement()) {
					for (String sql : new String[] { "DELETE FROM events", "DELETE FROM session_keys", "DELETE FROM sessions",
							"DELETE FROM applications" }) {
						s.executeUpdate(sql);
					}
				}
			}
		} finally {
			TimeZone.setDefault(saved);
		}
	}

	/// Every report, then the narrowing filters, timed into `file`.
	private static void runAll(Map<String, Object> props, int days, String loaded, String file) throws Exception {
		{
			EntityManagerFactory factory = Persistence.createEntityManagerFactory("BladeDashboardTest", props);
			AnalyticsReports reports = new AnalyticsReports(factory);
			StringBuilder out = new StringBuilder(loaded).append("\n\n");
			out.append(String.format("%-34s %9s %10s %8s  %s%n", "report", "ms", "alloc MB", "rows", "note"));
			for (String name : AnalyticsReports.NAMES) {
				out.append(time(reports, name, filter(days), null));
			}
			// The filters that narrow through every call in the window (narrowed()).
			out.append(time(reports, "calls.list", filter(days).forCalls("failed", null), "outcome=failed"));
			out.append(time(reports, "calls.list", filter(days).forCalls(null, "meetings"), "app=meetings"));
			out.append(time(reports, "calls.list", filter(days).forNumber("2125550123"), "number search"));
			out.append(time(reports, "calls.list", filter(days).forBand("WATCH"), "band=WATCH"));
			out.append(time(reports, "outcomes.ended", filter(days).forCalls(null, "meetings"), "app=meetings"));
			factory.close();
			System.out.println(out);
			Files.write(Paths.get(file), out.toString().getBytes(StandardCharsets.UTF_8));
		}
	}

	/// The board's range of `days`: 1 is its "Last day".
	private static AnalyticsReports.Filter filter(int days) {
		return new AnalyticsReports.Filter(days, false, null, Date.from(NOW), ZoneOffset.UTC);
	}

	private static String time(AnalyticsReports reports, String name, AnalyticsReports.Filter f, String note) {
		com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
		long tid = Thread.currentThread().getId();
		System.gc();
		long a0 = mx.getThreadAllocatedBytes(tid), t0 = System.nanoTime();
		String rows;
		try {
			rows = String.valueOf(reports.run(name, f).rows.size());
		} catch (Exception e) {
			rows = "error";
			note = (note == null ? "" : note + " · ") + e.getClass().getSimpleName() + ": " + e.getMessage();
		}
		long ms = (System.nanoTime() - t0) / 1_000_000, mb = (mx.getThreadAllocatedBytes(tid) - a0) >> 20;
		String line = String.format("%-34s %9d %10d %8s  %s%n", name, ms, mb, rows, note == null ? "" : note);
		System.out.print(line);
		return line;
	}

	/// The tables of hsqldb-views.sql, without its rows, plus the indexes the production tables have
	/// on time and call.
	private static void schema(Connection c) throws Exception {
		try (InputStream in = ReportsAtScaleTest.class.getResourceAsStream("/hsqldb-views.sql");
				Statement s = c.createStatement()) {
			StringBuilder sql = new StringBuilder();
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (!line.trim().startsWith("--")) {
					sql.append(line).append('\n');
				}
			}
			for (String stmt : sql.toString().split(";")) {
				String t = stmt.trim();
				if (t.startsWith("CREATE") || t.startsWith("ALTER")) {
					s.execute(t);
				}
			}
			for (String ix : new String[] { "v_calls(started_at)", "v_calls(vorpal_id)", "v_events(occurred_at)",
					"v_events(call_id)", "v_call_keys(call_id)", "v_call_routing(occurred_at)", "v_call_routing(call_id)",
					"v_call_risk(assessed_at)", "v_call_risk(call_id)", "v_call_risk_summary(last_assessed_at)",
					"v_call_traced(traced_at)" }) {
				s.execute("CREATE INDEX ix_" + ix.replaceAll("[^a-z_]", "_") + " ON " + ix);
			}
		}
	}

	/// One call center's calls, spread evenly over the window: 90% answered and completed, 5%
	/// abandoned, 2% declined, 1% failed (a 503 refusal before the decline), 1% dropped, 1% still up.
	/// Each call carries a caller, a callee and an area key; 30% are risk-scored three times, 2% of those
	/// reaching WATCH and 0.2% SUSPECT; failed and dropped calls have a flight recorder trace.
	private static long load(Connection c, int days, int perDay) throws Exception {
		c.setAutoCommit(false);
		Random rnd = new Random(42);
		long n = (long) days * perDay, spanMs = days * 86_400_000L, start = NOW.toEpochMilli() - spanMs;
		Batch calls = new Batch(c, "INSERT INTO v_calls VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)");
		Batch events = new Batch(c, "INSERT INTO v_events VALUES (?,?,?,?,?,?,?,?,?,?,?)");
		Batch keys = new Batch(c, "INSERT INTO v_call_keys VALUES (?,?,?,?)");
		Batch routing = new Batch(c, "INSERT INTO v_call_routing VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
		Batch risk = new Batch(c, "INSERT INTO v_call_risk VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
		Batch summary = new Batch(c, "INSERT INTO v_call_risk_summary VALUES (?,?,?,?,?,?,?,?,?)");
		Batch traced = new Batch(c, "INSERT INTO v_call_traced VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
		long ev = 0;
		for (long i = 0; i < n; i++) {
			String id = "s" + i, vid = String.format("%08X", i), app = APPS[(int) (i % APPS.length)];
			String server = (i % 2 == 0) ? "engine1" : "engine2";
			long at = start + (i * spanMs) / n;
			int roll = rnd.nextInt(1000);
			boolean up = roll >= 990, answered = roll < 900 || (roll >= 980 && roll < 990);
			long dur = 30 + rnd.nextInt(570);
			long end = at + dur * 1000;
			calls.add(id, "east-1", vid, ts(at), up ? null : ts(end), up ? null : (double) dur, "a" + (i % APPS.length),
					app, "3.1.0", "h" + server, "ashburn", server, null);
			events.add("e" + ev++, "callStarted", ts(at), null, id, "a", app, null, "east-1", vid, null);
			if (answered) {
				events.add("e" + ev++, "callAnswered", ts(at + 3000), null, id, "a", app, null, "east-1", vid, null);
			}
			String ending = up ? null : roll < 900 ? "callCompleted" : roll < 950 ? "callAbandoned"
					: roll < 980 ? "callDeclined" : "callDropped";
			if (ending != null) {
				events.add("e" + ev++, ending, ts(end), null, id, "a", app, null, "east-1", vid, null);
			}
			if (roll >= 970 && roll < 980) {
				routing.add("r" + i, id, ts(at + 1000), "branchFailed", null, null, app, "east-1", vid,
						"sip:+18005550100@carrier", "198.51.100.20:5060", null, 0, 503, "Service Unavailable", "downstream", null);
			}
			if (roll >= 970 && roll < 990) {
				traced.add("t" + i, id, ts(end), app, server, "ashburn", null, null, "east-1", vid, "downstream", "error",
						"INVITE", 503L, "198.51.100.20:5060", roll >= 980 ? "true" : "false");
			}
			keys.add(id, "caller", "sip:+1" + (2_000_000_000L + rnd.nextInt(999_999_999)) + "@carrier", null);
			keys.add(id, "callee", "sip:+18005550" + (100 + i % 900) + "@pbx", null);
			// Where the call came from, as the framework files it (CallOrigin): every call since the key existed.
			keys.add(id, "area", String.valueOf(201 + rnd.nextInt(700)), null);
			if (i % 10 < 3) {
				int r = rnd.nextInt(1000);
				String peak = r < 2 ? "SUSPECT" : r < 22 ? "WATCH" : "CLEAR";
				double top = peak.equals("SUSPECT") ? 0.9 : peak.equals("WATCH") ? 0.6 : 0.1;
				for (int k = 0; k < 3; k++) {
					String band = k == 2 ? peak : "CLEAR";
					double score = k == 2 ? top : 0.05;
					risk.add(id + "-" + k, id, ts(at + 5000L * (k + 1)), "callRiskAssessed", null, app, "east-1", vid,
							score, band, "ACOUSTIC", 0.0, 0.5, 0.5, 0.5, 0.5, k == 2 ? 2.0 : -1.0, 0.2, 0.2, 0.0, null);
				}
				summary.add(id, null, "east-1", ts(at + 5000), ts(at + 15000), 3L, top,
						peak.equals("SUSPECT") ? 2 : peak.equals("WATCH") ? 1 : 0, peak);
			}
		}
		long rows = 0;
		for (Batch b : new Batch[] { calls, events, keys, routing, risk, summary, traced }) {
			rows += b.close();
		}
		c.commit();
		return rows;
	}

	/// [#load]'s calls as the analytics service writes them: one `sessions` row a call, its keys,
	/// and its events with their payloads. Twelve application rows, six applications on two servers.
	private static long loadRaw(Connection c, int days, int perDay) throws Exception {
		c.setAutoCommit(false);
		Random rnd = new Random(42);
		long base = 7_800_000_000_000_000_000L, n = (long) days * perDay, spanMs = days * 86_400_000L;
		long start = NOW.toEpochMilli() - spanMs, made = NOW.toEpochMilli() - spanMs - 86_400_000L;
		Batch apps = new Batch(c, "INSERT INTO applications (id, name, version, host, domain, server, created) VALUES (?,?,?,?,?,?,?)");
		Batch sessions = new Batch(c, "INSERT INTO sessions (id, application_id, cluster_name, vorpal_id, created, destroyed) VALUES (?,?,?,?,?,?)", apps);
		Batch keys = new Batch(c, "INSERT INTO session_keys (session_id, name, value) VALUES (?,?,?)", sessions);
		Batch events = new Batch(c, "INSERT INTO events (id, application_id, session_id, type, event_uid, created, payload) VALUES (?,?,?,?,?,?,?)", sessions);
		for (int a = 0; a < 12; a++) {
			apps.add(base + a, APPS[a % 6] + (a % 6 == 1 ? "2" : ""), "3.1.0", "h" + a / 6, "ashburn", "engine" + (1 + a / 6),
					ts(made));
		}
		long ev = 0;
		for (long i = 0; i < n; i++) {
			long sid = base + 1_000_000 + i, app = base + (i % 6) + (i % 2) * 6;
			long at = start + (i * spanMs) / n;
			int roll = rnd.nextInt(1000);
			boolean up = roll >= 990, answered = roll < 900 || (roll >= 980 && roll < 990);
			long dur = 30 + rnd.nextInt(570), end = at + dur * 1000;
			sessions.add(sid, app, "east-1", i, ts(at), up ? null : ts(end));
			keys.add(sid, "caller", "sip:+1" + (2_000_000_000L + rnd.nextInt(999_999_999)) + "@carrier");
			keys.add(sid, "callee", "sip:+18005550" + (100 + i % 900) + "@pbx");
			keys.add(sid, "area", String.valueOf(201 + rnd.nextInt(700)));
			Object[][] evs = new Object[8][];
			int k = 0;
			evs[k++] = new Object[] { "callStarted", at, null };
			if (answered) {
				evs[k++] = new Object[] { "callAnswered", at + 3000, null };
			}
			if (roll >= 970 && roll < 980) {
				evs[k++] = new Object[] { "branchFailed", at + 1000,
						"{\"status\":503,\"reason\":\"Service Unavailable\",\"responder\":\"downstream\"}" };
			}
			String ending = up ? null : roll < 900 ? "callCompleted" : roll < 950 ? "callAbandoned"
					: roll < 980 ? "callDeclined" : "callDropped";
			if (ending != null) {
				evs[k++] = new Object[] { ending, end, null };
			}
			if (roll >= 970 && roll < 990) {
				evs[k++] = new Object[] { "callTraced", end, "{\"fault\":\"downstream\",\"finding\":\"error\",\"method\":\"INVITE\","
						+ "\"status\":503,\"peer\":\"198.51.100.20:5060\",\"dropped\":\"" + (roll >= 980) + "\"}" };
			}
			if (i % 10 < 3) {
				int r = rnd.nextInt(1000);
				String peak = r < 2 ? "SUSPECT" : r < 22 ? "WATCH" : "CLEAR";
				double top = peak.equals("SUSPECT") ? 0.9 : peak.equals("WATCH") ? 0.6 : 0.1;
				for (int a = 0; a < 3; a++) {
					evs[k++] = new Object[] { "callRiskAssessed", at + 5000L * (a + 1), "{\"riskScore\":" + (a == 2 ? top : 0.05)
							+ ",\"riskBand\":\"" + (a == 2 ? peak : "CLEAR") + "\",\"triggerSignal\":\"ACOUSTIC\",\"suspectStreak\":0,"
							+ "\"signal.acoustic\":0.5,\"signal.signaling\":0.5,\"signal.provenance\":0.5,\"signal.behavior\":0.5,"
							+ "\"contribution.acoustic\":" + (a == 2 ? 2.0 : -1.0) + ",\"contribution.signaling\":0.2,"
							+ "\"contribution.provenance\":0.2,\"contribution.behavior\":0.0}" };
				}
			}
			for (int e = 0; e < k; e++) {
				long id = base + 100_000_000L + ev++;
				events.add(id, app, sid, evs[e][0], String.format("00000000-0000-4000-8000-%012x", id - base),
						ts((Long) evs[e][1]), evs[e][2]);
			}
		}
		long rows = 0;
		for (Batch b : new Batch[] { apps, sessions, keys, events }) {
			rows += b.close();
		}
		c.commit();
		return rows;
	}

	private static Timestamp ts(long ms) {
		return new Timestamp(ms);
	}

	/// A prepared insert flushed every 5,000 rows, its parents' rows first so a foreign key finds them.
	private static final class Batch {
		private final PreparedStatement ps;
		private final Connection c;
		private final Batch[] parents;
		private long rows, pending;

		Batch(Connection c, String sql, Batch... parents) throws Exception {
			this.c = c;
			this.ps = c.prepareStatement(sql);
			this.parents = parents;
		}

		void add(Object... values) throws Exception {
			for (int i = 0; i < values.length; i++) {
				ps.setObject(i + 1, values[i]);
			}
			ps.addBatch();
			rows++;
			if (++pending == 5000) {
				flush();
				c.commit();
			}
		}

		void flush() throws Exception {
			for (Batch p : parents) {
				p.flush();
			}
			if (pending > 0) {
				ps.executeBatch();
				pending = 0;
			}
		}

		long close() throws Exception {
			flush();
			ps.close();
			return rows;
		}
	}
}
