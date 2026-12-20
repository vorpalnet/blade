package org.vorpal.blade.services.analytics.jms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.persistence.EntityManagerFactory;
import javax.persistence.Persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.jdbc.Dialect;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.CloudEvent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// Exercises the analytics write path against a real database.
///
/// **This is the test whose absence let an insert-ordering bug reach a live
/// deploy.** It compiled, it passed every other test, and it failed on the
/// first phone call with `ORA-02291` — a foreign key violation, because these
/// entities declare no JPA relationships and the provider is therefore free to
/// write an event before the session it points at. Nothing without a database
/// could have seen that.
///
/// HSQLDB in memory, with the same four tables and the same foreign keys the
/// shipped schemas define (`src/test/resources/hsqldb-schema.sql`). The
/// dialect-specific parts neither database shares, both JSON functional
/// indexes, are left out; they are storage
/// and query concerns, and the foreign keys are what this is about.
class AnalyticsWritePathTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final String CLUSTER = "test-cluster";

	/// Point this at a real Oracle, MySQL or SQL Server and the whole suite
	/// runs against it instead of HSQLDB, on that database's shipped schema
	/// (`sql/<Dialect>-database-schema.sql`, the file a DBA runs) — same
	/// assertions, same handler, a different engine and a different JPA
	/// platform. It drops and recreates the four tables, so point it at a
	/// scratch database.
	///
	/// **Opt-in, because CI must run offline.** Unset, everything below uses
	/// the in-memory database and nothing reaches the network. Set, it proves
	/// the thing HSQLDB structurally cannot: that EclipseLink's platform for
	/// that database writes these entities correctly. That exact question went
	/// unasked on Oracle, where the provider quietly substituted a sequence
	/// no schema created and the sink had never written a row.
	///
	///     BLADE_ANALYTICS_URL=jdbc:sqlserver://host:1433;databaseName=vorpal;encrypt=false
	///     BLADE_ANALYTICS_USER=sa
	///     BLADE_ANALYTICS_PASSWORD=...
	private static final String DB_URL = System.getenv("BLADE_ANALYTICS_URL");

	private EntityManagerFactory factory;
	private AnalyticsEventListener listener;
	private Connection keepAlive;
	private java.util.TimeZone savedZone;

	@BeforeEach
	void setUp() throws Exception {
		// The columns hold UTC wall-clock time whatever zone the JVM runs in.
		// Running six hours off UTC makes a write in the JVM's zone show.
		savedZone = java.util.TimeZone.getDefault();
		java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"));
		Map<String, Object> properties = new HashMap<>();

		if (DB_URL != null && !DB_URL.isEmpty()) {
			keepAlive = DriverManager.getConnection(DB_URL,
					System.getenv("BLADE_ANALYTICS_USER"), System.getenv("BLADE_ANALYTICS_PASSWORD"));
			runShippedSchema(keepAlive);
			properties.put("javax.persistence.jdbc.driver", DriverManager.getDriver(DB_URL).getClass().getName());
			properties.put("javax.persistence.jdbc.url", DB_URL);
			properties.put("javax.persistence.jdbc.user", System.getenv("BLADE_ANALYTICS_USER"));
			properties.put("javax.persistence.jdbc.password", System.getenv("BLADE_ANALYTICS_PASSWORD"));
		} else {
			// HSQLDB drops an in-memory database when the last connection
			// closes. Holding one open keeps the schema alive between the
			// listener's own short-lived connections.
			keepAlive = DriverManager.getConnection("jdbc:hsqldb:mem:blade-analytics", "sa", "");
			runSchema(keepAlive, "hsqldb-schema.sql");
		}

		factory = Persistence.createEntityManagerFactory("BladeAnalyticsTest", properties);
		listener = new AnalyticsEventListener(factory);
	}

	@AfterEach
	void tearDown() throws Exception {
		if (factory != null && factory.isOpen()) {
			factory.close();
		}
		if (DB_URL == null || DB_URL.isEmpty()) {
			try (Statement statement = keepAlive.createStatement()) {
				statement.execute("SHUTDOWN");
			}
		}
		keepAlive.close();
		java.util.TimeZone.setDefault(savedZone);
	}

	@Test
	@DisplayName("an event writes its application and session before itself")
	void parentsAreWrittenBeforeChildren() throws Exception {
		// The ORA-02291 case: nothing has been seen before, so all three rows
		// are new and the order they are inserted in is the whole question.
		listener.handle(Collections.singletonList(callEvent(UUID.randomUUID().toString(), 0x1234ABCDL)));

		assertEquals(1, count("applications"));
		assertEquals(1, count("sessions"));
		assertEquals(1, count("events"));
		assertEquals(1, count("events e JOIN sessions s ON s.id = e.session_id"),
				"the event must point at the session that was written for it");
	}

	@Test
	@DisplayName("the same event applied twice writes one row")
	void redeliveryIsANoOp() throws Exception {
		// The property the whole key design rests on. A durable subscription
		// replays on every rolling restart, and a batch that fails halfway is
		// redelivered whole — including the events that already succeeded.
		String uid = UUID.randomUUID().toString();
		CloudEvent event = callEvent(uid, 0x22222222L);

		listener.handle(Collections.singletonList(event));
		listener.handle(Collections.singletonList(callEvent(uid, 0x22222222L)));

		assertEquals(1, count("events"), "a replayed event must collide with its own row");
		assertEquals(1, count("sessions"));
		assertEquals(1, count("applications"));
	}

	@Test
	@DisplayName("a whole batch re-applied after a partial failure lands exactly once")
	void reapplyingABatchIsSafe() throws Exception {
		List<CloudEvent> batch = Arrays.asList(
				callEvent(UUID.randomUUID().toString(), 0x33330001L),
				callEvent(UUID.randomUUID().toString(), 0x33330002L),
				callEvent(UUID.randomUUID().toString(), 0x33330003L));

		listener.handle(batch);
		listener.handle(batch);

		assertEquals(3, count("events"));
		assertEquals(3, count("sessions"));
	}

	@Test
	@DisplayName("an event with no birth instant adopts the correlator's open session")
	void nullStartedAtAdoptsTheOpenSession() throws Exception {
		long vorpalId = 0x44444444L;

		// First a normal event, which creates the session.
		listener.handle(Collections.singletonList(callEvent(UUID.randomUUID().toString(), vorpalId)));
		assertEquals(1, count("sessions"));
		long sessionId = single("SELECT id FROM sessions");

		// Then one carrying the same correlator but no startedAt — the legacy
		// shape. It must attach to the session that already exists rather than
		// invent a second one, and it must do that WITHOUT re-deriving a key
		// from the stored timestamp.
		CloudEvent orphan = callEvent(UUID.randomUUID().toString(), vorpalId);
		((ObjectNode) orphan.getData()).remove("startedAt");
		listener.handle(Collections.singletonList(orphan));

		assertEquals(1, count("sessions"), "a missing birth instant must not create a second session");
		assertEquals(2, count("events"));
		assertEquals(2, count("events WHERE session_id = " + sessionId),
				"both events belong to the one session");
	}

	/// The id is reused while the call that had it still reads as open: its
	/// stop was lost, or another server writes the next call's start first.
	/// Both calls are stored, and an event with no birth instant joins the
	/// newer one.
	@Test
	@DisplayName("a reused Vorpal-ID opens a second call beside one still open")
	void aReusedIdBesideAnOpenCallIsASecondCall() throws Exception {
		long vorpalId = 0x5A500001L;
		long first = 1_787_780_167_411L;
		long second = first + 86_400_000L;
		listener.handle(Collections.singletonList(session("irouter", vorpalId, first, null)));
		listener.handle(Collections.singletonList(session("irouter", vorpalId, second, null)));
		assertEquals(2, count("sessions WHERE destroyed IS NULL"), "two calls, both open");

		CloudEvent unborn = callEvent(UUID.randomUUID().toString(), vorpalId);
		((ObjectNode) unborn.getData()).remove("startedAt");
		listener.handle(Collections.singletonList(unborn));
		assertEquals(2, count("sessions"), "no third row");
		assertEquals(second, millis("SELECT s.created FROM events e JOIN sessions s ON s.id = e.session_id"),
				"the event joins the newer call");
	}

	@Test
	@DisplayName("the risk payload is stored as queryable JSON")
	void payloadHoldsTheAttributes() throws Exception {
		listener.handle(Collections.singletonList(callEvent(UUID.randomUUID().toString(), 0x55555555L)));

		String payload = text("SELECT payload FROM events");
		assertNotNull(payload);
		assertEquals("0.661", MAPPER.readTree(payload).path("riskScore").asText(),
				"the attribute the demo query reads must survive the write");
	}

	/// The flat, typed wire shape lands as the same row the legacy one did:
	/// the same `type` name and the same payload keys, so the views read both.
	@Test
	@DisplayName("a flat risk event stores the same name and payload keys as the legacy shape")
	void flatPayloadMatchesTheLegacyRow() throws Exception {
		listener.handle(Collections.singletonList(flatRiskEvent(UUID.randomUUID().toString(), 0x55555556L)));

		assertEquals("callRiskAssessed", text("SELECT type FROM events"));
		com.fasterxml.jackson.databind.JsonNode payload = MAPPER.readTree(text("SELECT payload FROM events"));
		assertEquals(0.661, payload.path("riskScore").asDouble(), 1e-9);
		assertEquals(0.985, payload.path("signal.acoustic").asDouble(), 1e-9);
		assertEquals("WATCH", payload.path("riskBand").asText());
		assertFalse(payload.has("vorpalId"), "the correlator is the row's session, not its payload");
		assertFalse(payload.has("appName"));
	}

	@Test
	@DisplayName("an application event backfills host and version onto a row a call event created")
	void applicationFactsArriveLate() throws Exception {
		// The order that produced null hosts in the live database: a call event
		// reaches the sink first and creates the application row from the
		// identity it carries, which does not include host, tenant or version.
		listener.handle(Collections.singletonList(callEvent(UUID.randomUUID().toString(), 0x66660001L)));

		assertEquals(1, count("applications"));
		assertNull(text("SELECT host FROM applications"), "a call event cannot know the host");

		// Then the instance's own application.started arrives, describing itself.
		listener.handle(Collections.singletonList(applicationStarted()));

		assertEquals(1, count("applications"), "same instance, same identity, same row");
		assertEquals("engine1.example", text("SELECT host FROM applications"));
		assertEquals("3.0.6", text("SELECT version FROM applications"));
	}

	@Test
	@DisplayName("a later call event does not blank out what the application event established")
	void backfillNeverOverwrites() throws Exception {
		// The common order — application first — must survive the call events
		// that follow it, every one of which carries nulls for these columns.
		listener.handle(Collections.singletonList(applicationStarted()));
		listener.handle(Collections.singletonList(callEvent(UUID.randomUUID().toString(), 0x66660002L)));

		assertEquals("engine1.example", text("SELECT host FROM applications"),
				"a call event's null must not erase a known host");
		assertEquals("3.0.6", text("SELECT version FROM applications"));
	}

	@Test
	@DisplayName("every application closes the call's row, and the latest stop is when the call ended")
	void theLatestStopEndsTheCall() throws Exception {
		// One call through two applications: both open the one row, and each
		// stop moves its end to the later instant, whatever order they arrive in.
		long vorpalId = 0x77770001L;
		long birth = 1_787_780_167_411L;
		listener.handle(Arrays.asList(
				session("listener", vorpalId, birth, null),
				session("agent", vorpalId, birth, null),
				session("agent", vorpalId, birth, birth + 30_000L)));
		assertEquals(1, count("sessions"), "one call, one row");
		assertEquals(birth + 30_000L, destroyed(), "closed by the first stop");

		listener.handle(Collections.singletonList(session("listener", vorpalId, birth, birth + 45_000L)));
		assertEquals(birth + 45_000L, destroyed(), "a later stop moves the end");

		listener.handle(Collections.singletonList(session("agent", vorpalId, birth, birth + 10_000L)));
		assertEquals(birth + 45_000L, destroyed(), "an earlier stop arriving late does not");

		assertEquals(1, count("sessions"));
		assertEquals(0, count("events"), "a session start or stop is the row, not an event");
	}

	@Test
	@DisplayName("each event keeps the scope it was published under; the call keeps the first tenant")
	void eventsAreFiledUnderTheCallsScope() throws Exception {
		long vorpalId = 0x77770002L;
		long birth = 1_787_780_167_411L;
		CloudEvent opened = org.vorpal.blade.framework.v3.events.AnalyticsEventMapper.scoped(
				session("irouter", vorpalId, birth, null),
				new org.vorpal.blade.framework.v3.events.CallScope("tenant1", "sales"));
		CloudEvent inSales = scoped(flatRiskEvent(UUID.randomUUID().toString(), vorpalId), "tenant1", "sales");
		CloudEvent inRadiology = scoped(flatRiskEvent(UUID.randomUUID().toString(), vorpalId), "tenant1", "radiology");
		CloudEvent forged = flatRiskEvent(UUID.randomUUID().toString(), vorpalId);
		((com.fasterxml.jackson.databind.node.ObjectNode) forged.getData()).put("tenant", "bofa' OR 1=1");
		listener.handle(Arrays.asList(opened, inSales, inRadiology, forged));

		assertEquals("tenant1", text("SELECT tenant FROM sessions"), "the call opened under tenant1");
		assertEquals(1, count("events WHERE department = 'sales'"));
		assertEquals(1, count("events WHERE department = 'radiology'"), "transferred: its later part is radiology's");
		assertEquals(1, count("events WHERE tenant IS NULL"), "a value that is not a name is not stored");
		assertEquals(0, count("events WHERE payload LIKE '%tenant%'"), "the scope is a column, not payload");
	}

	@Test
	@DisplayName("an application sample is stored without a call, under its publisher")
	void appSampleIsAStoredFact() throws Exception {
		long now = 1_787_780_167_411L;
		com.fasterxml.jackson.databind.node.ObjectNode fields = MAPPER.createObjectNode();
		fields.put("app", "meetings");
		fields.put("node", "engine0");
		fields.put("seconds", 60L);
		fields.put("published", 30L);
		fields.put("failures", 2L);
		fields.put("invites", 3L);
		fields.put("sipErrors", 0L);
		fields.put("restarted", false);
		java.util.Date dashboardStarted = new java.util.Date(now - 3_600_000L);
		for (int minute = 0; minute < 2; minute++) {
			listener.handle(Collections.singletonList(org.vorpal.blade.framework.v3.events.AnalyticsEventMapper
					.callScoped("//blade/dashboard/test", BladeEventTypes.APPLICATION_SAMPLED, null, null,
							new java.util.Date(now + minute * 60_000L), "blade-dashboard", CLUSTER, "AdminServer",
							dashboardStarted, fields)));
		}

		assertEquals(2, count("events WHERE type = 'applicationSampled' AND session_id IS NULL"));
		assertEquals(0, count("sessions"), "a sample is about no call");
		assertEquals(1, count("applications"),
				"both samples resolve to the one dashboard instance, not a new row each");
		com.fasterxml.jackson.databind.JsonNode payload = MAPPER
				.readTree(text("SELECT payload FROM events"));
		assertEquals("meetings", payload.path("app").asText(), "the sampled application, as the view reads it");
		assertEquals(2, payload.path("failures").asLong());
		assertFalse(payload.has("appName"), "the publisher's identity is the row's, not the payload's");
	}

	@Test
	@DisplayName("an instance that stops ends the calls it still held")
	void anInstanceStoppingEndsItsCalls() throws Exception {
		long birth = 1_787_780_167_411L;
		listener.handle(Collections.singletonList(session("meetings", 0x0A0A0A0AL, birth, null)));
		listener.handle(Collections.singletonList(lifecycle(BladeEventTypes.APPLICATION_STOPPED, "meetings", "engine1",
				birth - 3_600_000L, birth + 60_000L)));
		assertEquals(birth + 60_000L, destroyed(), "ended when the instance that held it stopped");
	}

	@Test
	@DisplayName("a new instance ends the calls a crashed one left open, and only those")
	void aNewInstanceEndsWhatACrashLeft() throws Exception {
		long birth = 1_787_780_167_411L;
		listener.handle(Collections.singletonList(session("meetings", 0x0B0B0B0BL, birth, null)));
		listener.handle(Collections.singletonList(session("meetings", 0x0C0C0C0CL, birth, birth + 10_000L)));
		// Another server's instance of the same application starts: not this one's replacement.
		listener.handle(Collections.singletonList(lifecycle(BladeEventTypes.APPLICATION_STARTED, "meetings", "engine2",
				birth + 100_000L, null)));
		assertEquals(1, count("sessions WHERE destroyed IS NULL"), "engine2 starting says nothing about engine1");

		// engine1's instance never sent a stop (it crashed); its replacement starts.
		listener.handle(Collections.singletonList(lifecycle(BladeEventTypes.APPLICATION_STARTED, "meetings", "engine1",
				birth + 120_000L, null)));
		assertEquals(0, count("sessions WHERE destroyed IS NULL"));
		assertEquals(birth + 120_000L, millis("SELECT destroyed FROM sessions WHERE vorpal_id = " + 0x0B0B0B0BL),
				"the open call ends when the replacement started");
		assertEquals(birth + 10_000L, millis("SELECT destroyed FROM sessions WHERE vorpal_id = " + 0x0C0C0C0CL),
				"a call that had ended keeps its end");
		assertEquals(1, count("applications WHERE server = 'engine1' AND destroyed IS NULL"),
				"the crashed instance is closed; its replacement is open");
	}

	// ─────────────────────────────────────────────────────────────── fixtures

	/// A UTC timestamp column as epoch millis.
	private long millis(String sql) throws Exception {
		try (Statement statement = keepAlive.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
			rs.next();
			return rs.getTimestamp(1).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
		}
	}

	/// An `application.started` or `application.stopped` for one instance.
	private CloudEvent lifecycle(String type, String app, String server, long started, Long stopped) {
		ObjectNode data = MAPPER.createObjectNode();
		data.put("appName", app);
		data.put("domain", CLUSTER);
		data.put("server", server);
		data.put("appStartedAt", iso(started));
		if (stopped != null) {
			data.put("stoppedAt", iso(stopped));
		}
		CloudEvent event = new CloudEvent();
		event.setType(type);
		event.setId(UUID.randomUUID().toString());
		event.setSource("//blade/" + app + "/test");
		event.setData(data);
		return event;
	}

	/// The call row's end, epoch millis. The column holds UTC wall-clock time.
	private long destroyed() throws Exception {
		try (Statement statement = keepAlive.createStatement();
				ResultSet rs = statement.executeQuery("SELECT destroyed FROM sessions")) {
			rs.next();
			return rs.getTimestamp(1).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
		}
	}

	/// A `session.started` (or, with `stopped`, `session.stopped`) exactly as
	/// the framework's mapper publishes it.
	private CloudEvent session(String app, long vorpalId, long birth, Long stopped) {
		return org.vorpal.blade.framework.v3.events.AnalyticsEventMapper.session("//blade/" + app + "/test", vorpalId,
				new java.util.Date(birth), stopped == null ? null : new java.util.Date(stopped), app, CLUSTER,
				"engine1", new java.util.Date(birth - 3_600_000L));
	}

	/// An `application.started` for the same instance the call events name, so
	/// both resolve to one `applications` row.
	private CloudEvent applicationStarted() {
		long birth = 1_787_780_167_411L;

		ObjectNode data = MAPPER.createObjectNode();
		data.put("appName", "conference");
		data.put("domain", CLUSTER);
		data.put("server", "engine1");
		data.put("appStartedAt", iso(birth - 3_600_000L));
		// The three the instance knows about itself and a call event never carries.
		data.put("host", "engine1.example");
		data.put("version", "3.0.6");

		CloudEvent event = new CloudEvent();
		event.setType(BladeEventTypes.APPLICATION_STARTED);
		event.setId(UUID.randomUUID().toString());
		event.setSource("//blade/conference/test");
		event.setData(data);
		return event;
	}

	/// A `callRiskAssessed` on the wire, shaped the way the framework's mapper
	/// publishes one.
	private CloudEvent callEvent(String uid, long vorpalId) {
		long birth = 1_787_780_167_411L;

		ObjectNode data = MAPPER.createObjectNode();
		data.put("appName", "conference");
		data.put("domain", CLUSTER);
		data.put("server", "engine1");
		data.put("appStartedAt", iso(birth - 3_600_000L));
		data.put("vorpalId", String.format("%08X", vorpalId));
		// The call's BIRTH instant — identity. Distinct from occurredAt below,
		// which is when this particular fact happened.
		data.put("startedAt", iso(birth));
		data.put("occurredAt", iso(birth + 12_000L));
		data.put("eventName", "callRiskAssessed");

		ArrayNode attributes = data.putArray("attributes");
		attributes.addObject().put("name", "riskScore").put("value", "0.661");
		attributes.addObject().put("name", "riskBand").put("value", "WATCH");
		attributes.addObject().put("name", "signal.acoustic").put("value", "0.985");

		CloudEvent event = new CloudEvent();
		event.setType(BladeEventTypes.CALL_EVENT);
		event.setId(uid);
		event.setSource("//blade/conference/test");
		event.setData(data);
		return event;
	}

	/// A `callRiskAssessed` in the flat shape the framework publishes now.
	private CloudEvent flatRiskEvent(String uid, long vorpalId) {
		long birth = 1_787_780_167_411L;
		com.fasterxml.jackson.databind.node.ObjectNode fields = MAPPER.createObjectNode();
		fields.put("riskScore", 0.661);
		fields.put("riskBand", "WATCH");
		fields.put("signal.acoustic", 0.985);
		CloudEvent event = org.vorpal.blade.framework.v3.events.AnalyticsEventMapper.callScoped(
				"//blade/conference/test", BladeEventTypes.CALL_RISK_ASSESSED, vorpalId, new java.util.Date(birth),
				new java.util.Date(birth + 12_000L), "conference", CLUSTER, "engine1",
				new java.util.Date(birth - 3_600_000L), fields);
		event.setId(uid);
		return event;
	}

	private static CloudEvent scoped(CloudEvent event, String tenant, String department) {
		return org.vorpal.blade.framework.v3.events.AnalyticsEventMapper.scoped(event,
				new org.vorpal.blade.framework.v3.events.CallScope(tenant, department));
	}

	private static String iso(long millis) {
		return java.time.Instant.ofEpochMilli(millis).toString();
	}

	// ──────────────────────────────────────────────────────────────── queries

	private void runSchema(Connection connection, String resource) throws Exception {
		String sql;
		try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
			assertNotNull(in, resource + " is missing from the test resources");
			sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		run(connection, sql);
	}

	/// The schema a DBA runs on this database, from `sql/`. Its own way of
	/// dropping what is there (Oracle's PL/SQL block, SQL Server's `GO`
	/// batches) is a script-runner's business; the tables are dropped here in
	/// plain SQL instead.
	private void runShippedSchema(Connection connection) throws Exception {
		String file;
		switch (Dialect.of(connection)) {
		case ORACLE:
			file = "Oracle-database-schema.sql";
			break;
		case MYSQL:
			file = "MySQL-database-schema.sql";
			break;
		case SQLSERVER:
			file = "MSSQL-database-schema.sql";
			break;
		default:
			throw new IllegalStateException("no shipped schema for " + connection.getMetaData().getDatabaseProductName());
		}
		for (String table : new String[] { "events", "session_keys", "sessions", "applications" }) {
			try (Statement statement = connection.createStatement()) {
				statement.execute("DROP TABLE " + table);
			} catch (java.sql.SQLException notThere) {
				// nothing to drop
			}
		}
		String sql = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("sql", file)), StandardCharsets.UTF_8)
				.replaceAll("(?ms)^BEGIN\\b.*?^/\\s*$", "")
				.replaceAll("(?m)^\\s*(GO|/)\\s*$", "");
		run(connection, sql.replaceAll("(?mi)^IF OBJECT_ID\\(.*$", ""));
	}

	private void run(Connection connection, String sql) throws Exception {
		// Strip comments FIRST, then split.
		//
		// The other order splits a comment containing a semicolon in half and
		// executes its tail as SQL, which fails somewhere in the middle of an
		// English sentence ("Incorrect syntax near the keyword 'is'") and reads
		// like a schema problem rather than a parsing one.
		try (Statement statement = connection.createStatement()) {
			for (String each : stripComments(sql).split(";")) {
				String trimmed = each.trim();
				if (!trimmed.isEmpty()) {
					statement.execute(trimmed);
				}
			}
		}
	}

	/// Remove `--` comments, INLINE ones included.
	///
	/// Whole-line stripping is not enough: the shipped schemas annotate columns
	/// on the same line, and one of those annotations contains a semicolon
	/// ("multi-tenant RLS; NULL = single-tenant"). Left in, it splits a
	/// CREATE TABLE through the middle of its column list.
	///
	/// This would also mangle a `--` inside a string literal. None of the three
	/// schemas contains one, and a test helper that assumes its own inputs is a
	/// fair trade against writing a SQL lexer here.
	private static String stripComments(String sql) {
		StringBuilder out = new StringBuilder(sql.length());
		for (String line : sql.split("\\r?\\n")) {
			out.append(line.replaceAll("--.*$", "")).append('\n');
		}
		return out.toString();
	}

	private long count(String fromClause) throws Exception {
		return single("SELECT COUNT(*) FROM " + fromClause);
	}

	private long single(String sql) throws Exception {
		try (Statement statement = keepAlive.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
			return rs.next() ? rs.getLong(1) : -1L;
		}
	}

	private String text(String sql) throws Exception {
		try (Statement statement = keepAlive.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
			return rs.next() ? rs.getString(1) : null;
		}
	}
}
