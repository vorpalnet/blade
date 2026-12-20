package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.TimeZone;

import javax.persistence.EntityManagerFactory;
import javax.persistence.Persistence;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/// Every dashboard report, run through EclipseLink against a real database.
///
/// HSQLDB in memory, with the five reporting views stood up as tables
/// (`hsqldb-views.sql`) and a handful of calls chosen to exercise each rule:
/// sample rows dropped, a lifecycle with both answered and connected counted
/// once, a conference application that never answers, a leaked session, two
/// overlapping calls. "Now" is pinned at 2026-10-03 12:00 UTC.
///
/// This is also the portability check that matters most: it proves the JPQL,
/// including EclipseLink's `EXTRACT` grouping, parses and runs on a database
/// that is not Oracle.
class AnalyticsReportsTest {

	private static final Date NOW = Date.from(Instant.parse("2026-10-03T12:00:00Z"));
	private static TimeZone savedZone;
	private static Connection keepAlive;
	private static EntityManagerFactory factory;
	private static AnalyticsReports reports;

	@BeforeAll
	static void setUp() throws Exception {
		// The fixture's timestamps are UTC wall-clock, as the analytics service
		// writes them. The JVM runs six hours off UTC, so a report that reads or
		// binds a time in the JVM's zone instead of UTC lands in the wrong hour.
		savedZone = TimeZone.getDefault();
		TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"));
		// HSQLDB drops an in-memory database when its last connection closes.
		keepAlive = DriverManager.getConnection("jdbc:hsqldb:mem:blade-dashboard", "sa", "");
		try (InputStream in = AnalyticsReportsTest.class.getResourceAsStream("/hsqldb-views.sql");
				Statement s = keepAlive.createStatement()) {
			StringBuilder sql = new StringBuilder();
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (!line.trim().startsWith("--")) {
					sql.append(line).append('\n');
				}
			}
			for (String stmt : sql.toString().split(";")) {
				if (!stmt.trim().isEmpty()) {
					s.execute(stmt);
				}
			}
		}
		factory = Persistence.createEntityManagerFactory("BladeDashboardTest");
		reports = new AnalyticsReports(factory);
	}

	@AfterAll
	static void tearDown() throws Exception {
		factory.close();
		try (Statement s = keepAlive.createStatement()) {
			s.execute("SHUTDOWN");
		}
		keepAlive.close();
		TimeZone.setDefault(savedZone);
	}

	/// A scope viewed from UTC.
	private static AnalyticsReports.Filter filter(int days, boolean sample, String cluster) {
		return new AnalyticsReports.Filter(days, sample, cluster, NOW, ZoneOffset.UTC);
	}

	private static AnalyticsReports.Table run(String name) {
		return reports.run(name, filter(7, false, null));
	}

	private static List<Object> only(AnalyticsReports.Table t) {
		assertEquals(1, t.rows.size(), "one row");
		return t.rows.get(0);
	}

	private static long n(Object o) {
		return ((Number) o).longValue();
	}

	@Test
	void everyReportRunsInEveryScope() {
		for (String name : AnalyticsReports.NAMES) {
			for (boolean sample : new boolean[] { false, true }) {
				reports.run(name, filter(7, sample, null));
				reports.run(name, filter(1, sample, "east-1"));
			}
		}
	}

	@Test
	void unknownReportIsRejected() {
		assertThrows(IllegalArgumentException.class,
				() -> reports.run("calls.everything", filter(7, false, null)));
	}

	@Test
	void sampleRowsAreExcludedUnlessAskedFor() {
		assertEquals(5, n(only(run("calls.summary")).get(0)));
		AnalyticsReports.Table withSample = reports.run("calls.summary",
				filter(7, true, null));
		assertEquals(6, n(only(withSample).get(0)));
	}

	@Test
	void callsSummary() {
		List<Object> r = only(run("calls.summary"));
		assertEquals(Arrays.asList("calls", "today", "open", "leaked", "applications"), run("calls.summary").columns);
		assertEquals(3, n(r.get(1)), "c1, c2, c6 started today");
		assertEquals(1, n(r.get(2)), "c6 is still up");
		assertEquals(1, n(r.get(3)), "c4 never closed");
		assertEquals(4, n(r.get(4)), "conference, agent, meetings, transfer");
		List<Object> strict = only(reports.run("calls.summary", filter(7, false, null).tuned(10 * 60_000L,
				AnalyticsReports.SPLIT_MS, AnalyticsReports.SAMPLE_FRESH_MS)));
		assertEquals(Arrays.asList(0L, 2L), Arrays.asList(n(strict.get(2)), n(strict.get(3))),
				"leakHours from the settings: with a 10-minute limit c6, up 30 minutes, is a leak too");
	}

	@Test
	void callsByOutcomeAreGoodToBad() {
		AnalyticsReports.Table t = run("calls.by-outcome");
		assertEquals(Arrays.asList("hour", "completed", "abandoned", "declined", "failed", "dropped"), t.columns);
		long ended = 0, completed = 0;
		for (List<Object> row : t.rows) {
			for (int i = 1; i < row.size(); i++) {
				ended += n(row.get(i));
			}
			completed += n(row.get(1));
		}
		// c9 has events and no call row, which the tables' foreign key forbids; counted
		// by its end (v_call_outcome), as Outcomes counts it.
		assertEquals(4, ended, "c3 and c9 ended; c1 and c2 ended as the flight recorder judged them; a call with no end is in no part");
		assertEquals(2, completed, "c3, completed (its decline by transfer gives way), and c9");
		assertEquals("day", month("calls.by-outcome").columns.get(0), "past a week, per day");
	}

	@Test
	void callsByAreaPlaceTheCallerWithoutTheNumber() {
		AnalyticsReports.Table t = run("calls.by-area");
		assertEquals(Arrays.asList("area", "completed", "abandoned", "declined", "failed", "dropped"), t.columns);
		assertEquals(Arrays.asList(Arrays.asList(null, 1L, 0L, 0L, 1L, 1L), Arrays.asList("312", 1L, 0L, 0L, 0L, 0L)), t.rows,
				"c3, completed, placed by the area the framework recorded, not by parsing its caller key; c1, c2 and c9"
						+ " (completed, events and no call row) recorded no area");
	}

	@Test
	void originsAreCountedPerAddressWithTheLastCall() {
		AnalyticsReports.Table t = reports.origins(filter(7, false, null), Date.from(Instant.parse("2026-10-03T00:00:00Z")));
		assertEquals(Arrays.asList("origin", "calls", "last call"), t.columns);
		assertEquals(2, t.rows.size(), "c1 and c2 started since the 3rd; c3 on the 2nd is before it");
		for (List<Object> r : t.rows) {
			assertEquals(1L, r.get(1));
			assertTrue(r.get(2) instanceof Date);
		}
	}

	@Test
	void failuresAreTheLegsServersRefusedInTheWindow() {
		AnalyticsReports.Table t = reports.failures(filter(7, false, null), Date.from(Instant.parse("2026-10-03T11:00:00Z")));
		assertEquals(Arrays.asList("destination", "responder", "status", "not sent", "calls", "last", "retry after", "reason"),
				t.columns);
		long refused = 0;
		for (List<Object> r : t.rows) {
			refused += (Long) r.get(4);
			if (Long.valueOf(503).equals(r.get(2))) {
				assertEquals(2L, r.get(4), "two 503s from one server in the window; the 09:00 one is before it");
				assertEquals(60L, r.get(6), "the longest Retry-After asked");
				String reason = (String) r.get(7);
				assertTrue("Service Unavailable, Server Busy".equals(reason) || "Server Busy, Service Unavailable".equals(reason),
						"both phrases the server wrote, kept: " + reason);
			}
			if (Long.valueOf(500).equals(r.get(2))) {
				assertEquals(Boolean.TRUE, r.get(3), "an INVITE the transport refused");
				assertEquals(null, r.get(7), "not sent is not a phrase a server wrote");
			}
		}
		assertEquals(5, refused, "503 twice, 408, 486, the unsent 500: every branch failure, not the call's callDeclined");
	}

	@Test
	void anAreaIsTheAreaCodeOrTheCountryPrefix() {
		assertEquals("646", AnalyticsReports.area("sip:+16465550100@carrier.example"));
		assertEquals("646", AnalyticsReports.area("sip:16465550100@carrier.example"));
		assertEquals("646", AnalyticsReports.area("tel:6465550100"));
		assertEquals("646", AnalyticsReports.area("sips:6465550100;user=phone@x"));
		assertEquals("+442", AnalyticsReports.area("sip:+442071234567@carrier.example"));
		assertNull(AnalyticsReports.area("sip:1234@pbx"), "an extension");
		assertNull(AnalyticsReports.area("sip:anonymous@anonymous.invalid"));
		assertNull(AnalyticsReports.area("sip:0465550100@x"), "no area code starts 0 or 1");
		assertNull(AnalyticsReports.area(null));
	}

	@Test
	void heapIsEachServersPeakPerHour() {
		AnalyticsReports.Table t = run("platform.heap");
		assertEquals(Arrays.asList("hour", "server", "peak heap %"), t.columns);
		assertEquals(Arrays.asList(Arrays.asList("2026-10-03 10:00", "east-1/AdminServer", 40L),
				Arrays.asList("2026-10-03 10:00", "east-1/engine0", 78L),
				Arrays.asList("2026-10-03 11:00", "west-1/engine0", 44L)), t.rows,
				"engine0's 10:00 hour peaks at its 78, not its 61; two domains, so each server is named with its own");
		AnalyticsReports.Table east = reports.run("platform.heap", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("2026-10-03 10:00", "engine0", 78L), east.rows.get(1), "one domain: the server alone");
		AnalyticsReports.Table cpu = reports.run("platform.cpu", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("hour", "server", "peak cpu %"), cpu.columns);
		assertEquals(Arrays.asList("2026-10-03 10:00", "engine0", 82L), cpu.rows.get(1), "the busy minute, 82%, not 35%");
	}

	@Test
	void callsNowCountsWhatIsUpAndNotTheLeak() {
		assertEquals(Arrays.asList("now", "peak last hour", "peak at"), run("calls.now").columns);
		assertEquals(Arrays.asList(1L, 1L, "2026-10-03 11:30:00"), only(run("calls.now")),
				"c6, up since 11:30; c4 has been open since Sep 29, a leak, not a call");
	}

	@Test
	void callsByHourOfDayAndWeekday() {
		AnalyticsReports.Table hours = run("calls.hour-of-day");
		assertEquals(24, hours.rows.size());
		assertEquals(2, n(hours.rows.get(8).get(1)), "c1 and c2 at 08:00");
		AnalyticsReports.Table week = run("calls.weekday");
		assertEquals(Arrays.asList("Sat", 3L), week.rows.get(5), "2026-10-03 is a Saturday: c1, c2, c6");
		assertEquals(168, run("calls.heatmap").rows.size(), "the whole 7 x 24 grid");
	}

	@Test
	void theWindowIsCutInUtcWhateverTheJvmZone() {
		// Since = 2026-10-02 12:00 UTC. c3 began at 09:00 UTC, three hours
		// before: out. Bound in the JVM's zone (Chicago), the edge would read
		// 07:00 and let c3 in.
		assertEquals(3, n(only(reports.run("calls.summary", filter(1, false, null))).get(0)), "c1, c2, c6");
	}

	@Test
	void daysAndHoursAreTheViewersOwn() {
		ZoneId kolkata = ZoneId.of("Asia/Kolkata"); // UTC+5:30, half an hour off any UTC hour
		AnalyticsReports.Table hours = reports.run("calls.hour-of-day",
				new AnalyticsReports.Filter(7, false, null, NOW, kolkata));
		assertEquals(2, n(hours.rows.get(13).get(1)), "c1 and c2: 08:00 UTC is 13:30 in Kolkata");
		assertEquals(1, n(hours.rows.get(23).get(1)), "c4: 18:00 UTC is 23:30");
		assertEquals(0, n(hours.rows.get(8).get(1)));

		// Now is 01:00 on Oct 4 in Auckland (UTC+13): "today" there began at
		// 11:00 UTC, and only c6 (11:30 UTC) started since.
		ZoneId auckland = ZoneId.of("Pacific/Auckland");
		assertEquals(1, n(only(reports.run("calls.summary", new AnalyticsReports.Filter(7, false, null, NOW, auckland)))
				.get(1)));
		AnalyticsReports.Table days = reports.run("calls.daily", new AnalyticsReports.Filter(7, false, null, NOW, auckland));
		assertEquals(Arrays.asList("2026-10-04", 1L), days.rows.get(days.rows.size() - 1), "c6, after midnight there");

		AnalyticsReports.Table open = reports.run("sessions.summary", new AnalyticsReports.Filter(1, false, null, NOW, kolkata));
		assertEquals("2026-09-29 23:30:00", only(open).get(1), "the leak's start, printed in the viewer's zone");
	}

	@Test
	void callsDailyFillsEmptyDays() {
		AnalyticsReports.Table t = run("calls.daily");
		assertEquals(7, t.rows.size(), "seven whole days, Sep 27 .. Oct 3, not a partial Sep 26 before them");
		assertEquals(Arrays.asList("2026-10-03", 3L), t.rows.get(t.rows.size() - 1));
		assertEquals(Arrays.asList("2026-09-30", 0L), t.rows.get(3));
	}

	@Test
	void concurrencyCountsOverlapAndSkipsLeaks() {
		AnalyticsReports.Table t = reports.run("calls.concurrent", filter(1, false, null));
		long at8 = -1, at11 = -1, at10 = -1;
		for (List<Object> row : t.rows) {
			switch ((String) row.get(0)) {
			case "2026-10-03 08:00": at8 = n(row.get(1)); break;
			case "2026-10-03 10:00": at10 = n(row.get(1)); break;
			case "2026-10-03 11:00": at11 = n(row.get(1)); break;
			default: break;
			}
		}
		assertEquals(2, at8, "c1 and c2 overlap");
		assertEquals(0, at10, "the Sep 29 leak does not hold the count up");
		assertEquals(1, at11, "c6 is up");
	}

	@Test
	void durations() {
		assertEquals(Arrays.asList(70.0, 60.0, 120.0), only(run("duration.summary")));
		AnalyticsReports.Table byApp = run("duration.by-application");
		assertEquals(Arrays.asList("agent", 2L, 30.0, 30.0, 30.0), byApp.rows.get(0),
				"agent first by calls (tie broken by name); only the ended call has a duration");
		assertEquals(Arrays.asList("conference", 2L, 90.0, 90.0, 120.0), byApp.rows.get(1));
	}

	@Test
	void outcomesAreHowCallsEndedEachCallOnce() {
		assertEquals(Arrays.asList(Arrays.asList("completed", 2L), Arrays.asList("abandoned", 0L),
				Arrays.asList("declined", 0L), Arrays.asList("failed", 1L), Arrays.asList("dropped", 1L)),
				run("outcomes.ended").rows,
				"c3 and c9 completed; transfer declined c3 before agent took it, and completed wins;"
						+ " c1 and c2 reported no end, so the flight recorder's verdicts are theirs: failed, and dropped");
		AnalyticsReports.Table byApp = run("outcomes.by-application");
		assertEquals(Arrays.asList("application", "completed", "abandoned", "declined", "failed", "dropped"),
				byApp.columns);
		assertEquals(Arrays.asList("transfer", 0L, 0L, 1L, 2L, 0L), byApp.rows.get(0),
				"per application, transfer's refusal of c3 still counts, and the recorder's two failures (c1, c2) are transfer's");
		assertEquals(Arrays.asList("agent", 2L, 0L, 0L, 0L, 0L), byApp.rows.get(1));
		assertEquals(Arrays.asList("listener", 0L, 0L, 0L, 0L, 1L), byApp.rows.get(2), "listener dropped c2");
		assertEquals(2L, run("outcomes.daily").rows.stream().mapToLong(row -> n(row.get(1))).sum());
	}

	@Test
	void everyAnsweredCallWasStarted() {
		for (AnalyticsReports.Filter f : Arrays.asList(filter(7, false, null), filter(7, true, "sample"), filter(30, true, null))) {
			List<Object> row = only(reports.run("outcomes.summary", f));
			assertTrue(n(row.get(0)) >= n(row.get(1)), "started " + row.get(0) + " cannot be fewer than answered " + row.get(1)
					+ ": an application that publishes only connected still started the call");
		}
	}

	@Test
	void aChosenServerNarrowsOutcomesThroughItsCalls() {
		AnalyticsReports.Filter engine0 = filter(7, false, null);
		engine0.server = "engine0";
		assertEquals(Arrays.asList(Arrays.asList("completed", 0L), Arrays.asList("abandoned", 0L),
				Arrays.asList("declined", 0L), Arrays.asList("failed", 1L), Arrays.asList("dropped", 1L)),
				reports.run("outcomes.ended", engine0).rows,
				"engine0 handled c1 (failed) and c2 (dropped); c3 ran on engine1, and c9 names no server");
		AnalyticsReports.Filter engine1 = filter(7, false, null);
		engine1.server = "engine1";
		assertEquals(1L, n(reports.run("outcomes.ended", engine1).rows.get(0).get(1)), "c3 completed on engine1");
		AnalyticsReports.Filter site = filter(7, false, null);
		site.server = "engine0,engine1";
		assertEquals(Arrays.asList(Arrays.asList("completed", 1L), Arrays.asList("abandoned", 0L),
				Arrays.asList("declined", 0L), Arrays.asList("failed", 1L), Arrays.asList("dropped", 1L)),
				reports.run("outcomes.ended", site).rows, "a site's servers together: c1, c2 and c3");
		assertEquals(2, reports.run("calls.by-engine", site).rows.size(), "both servers' calls");
		for (String report : Arrays.asList("highrisk.calls", "highrisk.by-band", "risk.daily")) {
			AnalyticsReports.Filter none = filter(30, true, null);
			none.server = "no-such-server";
			AnalyticsReports.Table t = reports.run(report, none);
			assertTrue(t.rows.isEmpty() || t.rows.stream().allMatch(r -> r.stream().skip(1)
					.allMatch(v -> v == null || !(v instanceof Number) || ((Number) v).doubleValue() == 0)),
					report + " follows a chosen server: a server with no calls has no flagged calls, got " + t.rows);
		}
		AnalyticsReports.Filter admin = filter(7, false, null);
		admin.server = "AdminServer";
		assertTrue(reports.run("outcomes.ended", admin).rows.stream().allMatch(r -> n(r.get(1)) == 0),
				"a server that handled no call has no outcomes");
	}

	@Test
	void anEndIsJudgedByWhatCameBeforeIt() {
		AnalyticsReports.Filter sample = filter(7, true, "sample");
		assertEquals(Arrays.asList(Arrays.asList("completed", 0L), Arrays.asList("abandoned", 1L),
				Arrays.asList("declined", 1L), Arrays.asList("failed", 1L), Arrays.asList("dropped", 2L)),
				reports.run("outcomes.ended", sample).rows,
				"c34 abandoned (its 487 came from the cancel); c31 declined after a callee's 486; c30 failed"
						+ " after a 408 nobody answered; c32 abandoned after its answer and c33 expired out of"
						+ " step, both dropped");
		AnalyticsReports.Table byApp = reports.run("outcomes.by-application", sample);
		assertEquals(Arrays.asList("agent", 0L, 1L, 0L, 0L, 2L), byApp.rows.get(0));
		assertEquals(Arrays.asList("transfer", 0L, 0L, 1L, 1L, 0L), byApp.rows.get(1));
	}

	@Test
	void openSessionsIgnoreTheWindowNewestFirst() {
		AnalyticsReports.Table t = reports.run("sessions.open", filter(1, false, null));
		assertEquals(2, t.rows.size(), "the Sep 29 leak shows even in a one-day window");
		assertEquals("000000C6", t.rows.get(0).get(0));
		assertEquals("000000C4", t.rows.get(1).get(0));
		assertEquals("2026-09-29 18:00:00", t.rows.get(1).get(3));
	}

	@Test
	void platform() {
		assertEquals(Arrays.asList(1L, 1L), only(run("platform.summary")));
		assertTrue(run("platform.versions").rows.stream().noneMatch(r -> "2.9.6".equals(r.get(1))),
				"the sample generator's version stays out");
	}

	@Test
	void risk() {
		List<Object> s = only(run("risk.summary"));
		assertEquals(Arrays.asList(2L, 3L, 1L, 0.55), s);
		AnalyticsReports.Table bands = run("risk.by-band");
		assertEquals(Arrays.asList("SUSPECT", "WATCH", "CLEAR"),
				Arrays.asList(bands.rows.get(0).get(0), bands.rows.get(1).get(0), bands.rows.get(2).get(0)),
				"worst band first, top to bottom");
	}

	@Test
	void highRiskCallsWorstFirstWithoutClear() {
		AnalyticsReports.Table t = run("highrisk.calls");
		assertEquals(2, t.rows.size(), "CLEAR and sample rows are out");
		// A call reads as its X-Vorpal-ID, as Calls shows it, never the database's session number.
		assertEquals(Arrays.asList("SUSPECT", "000000C1"), t.rows.get(0).subList(0, 2));
		assertEquals(Arrays.asList("WATCH", "000000C2"), t.rows.get(1).subList(0, 2));
	}

	@Test
	void watchedIsAShareNotAList() {
		// c1 reached SUSPECT at 08:00 Oct 3, c3 stayed CLEAR; c5 is a sample.
		AnalyticsReports.Table rate = run("highrisk.rate");
		long assessed = 0, suspect = 0;
		for (List<Object> r : rate.rows) {
			assessed += n(r.get(1));
			suspect += n(r.get(3));
			assertNull(r.get(6), "two calls are too few to call a jump: " + r);
		}
		assertEquals(2, assessed, "c1 and c3, each once, in the bucket of its first assessment");
		assertEquals(1, suspect, "c1 by its worst band");
		AnalyticsReports.Table byApp = run("highrisk.by-application");
		assertEquals(Arrays.asList("conference", 1L, 1L, 100.0, "provenance 1 of 1"), byApp.rows.get(0),
				"c1's highest assessment (0.95) owes most to provenance (3.0)");
		assertEquals(Arrays.asList("agent", 1L, 0L, 0.0, null), byApp.rows.get(1));
	}

	@Test
	void aBandNarrowsTheCallList() {
		AnalyticsReports.Filter suspect = filter(7, false, null).forBand("suspect");
		AnalyticsReports.Table t = reports.run("calls.list", suspect);
		assertEquals(1, t.rows.size(), "only c1 reached SUSPECT: " + t.rows);
		assertEquals("000000C1", t.rows.get(0).get(0));
		assertEquals(null, filter(7, false, null).forBand("purple").band, "not a band: no narrowing");
		assertFalse(filter(7, false, null).key("calls.list").equals(suspect.key("calls.list")),
				"a band is part of the cache key, or the list narrowed to it is served the whole list");
	}

	@Test
	void conversationCountsUtterancesOnly() {
		assertEquals(Arrays.asList(3L, 2L), only(run("conversation.summary")), "callStarted rows are not speech");
		AnalyticsReports.Table byIntent = run("conversation.by-intent");
		assertEquals(Arrays.asList("weather", 2L), byIntent.rows.get(0));
		assertFalse(byIntent.rows.isEmpty());
	}

	@Test
	void callsByApplicationCountsEveryApplicationOnACall() {
		AnalyticsReports.Table t = run("calls.by-application");
		assertEquals(Arrays.asList("agent", 2L), t.rows.get(0));
		assertEquals(Arrays.asList("conference", 2L), t.rows.get(1));
		assertEquals(Arrays.asList("meetings", 1L), t.rows.get(2), "a row with no events still counts");
		AnalyticsReports.Table month = month("calls.by-application");
		assertEquals(Arrays.asList("agent", 3L), month.rows.get(0),
				"c7's row names conference, yet agent published about it too");
	}

	@Test
	void healthCoverageNamesWhatEachApplicationNeverSends() {
		AnalyticsReports.Table t = month("health.coverage");
		assertEquals(Arrays.asList("application", "calls", "started", "answered", "ended", "last event", "gaps"),
				t.columns);
		assertEquals(Arrays.asList("agent", 3L, 3L, 3L, 2L, "2026-10-03 11:30:01", "none"), t.rows.get(0));
		assertEquals(Arrays.asList("conference", 3L, 2L, 0L, 0L), t.rows.get(1).subList(0, 5));
		assertEquals("never sends answered; never sends an end", t.rows.get(1).get(6));
		List<Object> irouter = t.rows.stream().filter(row -> "irouter".equals(row.get(0))).findFirst().get();
		assertEquals(Arrays.asList("irouter", 1L, 0L, 0L, 0L), irouter.subList(0, 5));
		assertEquals("none (routes only)", irouter.get(6), "a proxy that routed and left is not a gap");
		List<Object> meetings = t.rows.stream().filter(row -> "meetings".equals(row.get(0))).findFirst().get();
		assertEquals(Arrays.asList("meetings", 1L, 0L, 0L, 0L), meetings.subList(0, 5),
				"a call row naming meetings counts, though meetings sent nothing about it");
		assertEquals("never sends started; never sends answered; never sends an end", meetings.get(6));
		List<Object> transfer = t.rows.stream().filter(row -> "transfer".equals(row.get(0))).findFirst().get();
		assertEquals("none", transfer.get(6), "transfer only declined: it owed no answer");
		List<Object> edge = t.rows.stream().filter(row -> "edge".equals(row.get(0))).findFirst().get();
		assertEquals("none", edge.get(6), "a router that sends an end still owes no start or answer");
	}

	@Test
	void healthChainsAndSplitCalls() {
		AnalyticsReports.Table chains = month("health.chains");
		assertTrue(chains.rows.contains(Arrays.asList("agent \u00b7 conference", 1L)));
		AnalyticsReports.Table split = month("health.split-calls");
		assertEquals(1, split.rows.size());
		assertEquals(Arrays.asList("000000C7", "2026-09-20 10:00:00", "2026-09-20 10:00:03", 3.0, "conference",
				"listener"), split.rows.get(0));
		assertEquals(Arrays.asList(7L, 3L, 1L, 3L, 3L, 4L, 1L), only(month("health.summary")),
				"irouter, edge and transfer are not gaps; c3 reached transfer, c8 irouter, edge and listener; 3 dropped (the Sep 1 sample is outside the window), 4 refused by engine0's container, 1 routed past "
						+ "an undeployed application");
		assertTrue(run("health.split-calls").rows.isEmpty(), "outside the 7-day window");
	}

	@Test
	void publishingSetsDroppedEventsBesideWhatArrived() {
		AnalyticsReports.Table t = run("health.publishing");
		assertEquals(Arrays.asList("application", "invites received", "calls recorded", "events published",
				"publishes failed", "sip errors", "restarts", "sessions held", "last sample", "mean send ms", "usual send ms"), t.columns);
		assertEquals(Arrays.asList("meetings", 6L, 1L, 52L, 3L, 1L, 1L, 2L, "2026-10-03 10:01:00", 0.5), t.rows.get(0).subList(0, 10),
				"most failures first; sessions held as of the latest sample; 20 ms over 40 sends");
		assertEquals(null, t.rows.get(1).get(9), "a framework that does not time its sends");
		assertEquals(Arrays.asList("agent", 2L, 2L, 8L, 0L, 0L, 0L, null), t.rows.get(1).subList(0, 8),
				"no reading, not zero");
		AnalyticsReports.Table daily = run("health.publishing-daily");
		assertEquals(Arrays.asList("2026-10-03", 52L, 3L), daily.rows.get(daily.rows.size() - 1));
		assertTrue(reports.run("health.publishing", filter(7, false, "east-1")).rows
				.size() == 2, "a cluster choice does not break the sample queries, nor filter them");
	}

	@Test
	void serversShowWhatTheContainerRefusedAndWhatIsStillUp() {
		AnalyticsReports.Table t = reports.run("platform.servers", filter(7, false, "east-1"));
		assertEquals(2, t.rows.size(), "east-1's two servers; west-1's engine0 is another domain's");
		assertEquals(Arrays.asList("east-1", "AdminServer", "RUNNING", 0L, 0L, 0L, null, null),
				t.rows.get(0).subList(0, 8), "no SIP container: no session readings, not zeros");
		List<Object> engine = t.rows.get(1);
		assertEquals(Arrays.asList("east-1", "engine0", "RUNNING", 800L, 4L, 11L, 9L, 0L), engine.subList(0, 8),
				"9 application sessions alive with no SIP session under them");
		assertEquals(78L, n(engine.get(9)), "peak heap");
		assertEquals(Arrays.asList(250L, 2L, 1L, 0L), engine.subList(12, 16).stream().map(o -> n(o))
				.collect(java.util.stream.Collectors.toList()), "routed, no rule matched, past undeployed, loops");
		assertEquals(null, t.rows.get(0).get(12), "the AdminServer runs no App Router");
		int last = t.columns.indexOf("last routed past undeployed");
		assertTrue(engine.get(last) != null, "when it last routed past an undeployed application");
		assertEquals(null, engine.get(t.columns.indexOf("last routing loop")), "no loop, no time");
		AnalyticsReports.Table all = run("platform.servers");
		assertEquals(Arrays.asList("west-1", "engine0"), all.rows.get(2).subList(0, 2),
				"two domains' engine0s stay two rows");
		AnalyticsReports.Table hourly = run("platform.servers-hourly");
		assertEquals(Arrays.asList("2026-10-03 10:00", 800L, 4L), hourly.rows.get(0).subList(0, 3));
	}

	@Test
	void changesAreMarkedInOrderOnTheChartsBuckets() {
		AnalyticsReports.Table t = reports.run("changes", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("bucket", "at", "change", "server", "what", "file", "failed on"), t.columns);
		assertEquals(3, t.rows.size(), "east-1's save, push and restart; west-1's push is another domain's");
		assertEquals(Arrays.asList("2026-10-03 09:00", Instant.parse("2026-10-03T09:58:00Z").toEpochMilli(),
				"config saved", "AdminServer", "operator1 · saved", "irouter.json", null), t.rows.get(0));
		assertEquals(Arrays.asList("config pushed", "AdminServer", "irouter", "irouter.json", "[\"engine1\"]"),
				t.rows.get(1).subList(2, 7));
		assertEquals(Arrays.asList("2026-10-03 10:00", "application restarted", "engine0", "meetings"),
				Arrays.asList(t.rows.get(2).get(0), t.rows.get(2).get(2), t.rows.get(2).get(3), t.rows.get(2).get(4)));
		assertEquals("2026-10-03", reports.run("changes", filter(30, false, null)).rows.get(0).get(0),
				"past a week, the day");
	}

	// ── windows, grains and narrowing ─────────────────────────────────────

	@Test
	void liveIsTheLastHourInMinutes() {
		AnalyticsReports.Filter live = filter(0, false, null);
		assertEquals(1, n(only(reports.run("calls.summary", live)).get(0)), "c6, up since 11:30");
		AnalyticsReports.Table t = reports.run("calls.by-outcome", live);
		assertEquals("minute", t.columns.get(0));
		assertEquals(61, t.rows.size(), "11:00 to 12:00, each minute");
		assertEquals("2026-10-03 11:00", t.rows.get(0).get(0));
		assertEquals("hour", reports.run("calls.by-outcome", filter(7, false, null)).columns.get(0));
		assertEquals("day", reports.run("calls.by-outcome", filter(30, false, null)).columns.get(0));
	}

	@Test
	void aChosenWindowLeavesOutWhatCameAfterIt() {
		AnalyticsReports.Filter morning = filter(7, false, null).window(
				Date.from(Instant.parse("2026-10-03T07:30:00Z")), Date.from(Instant.parse("2026-10-03T09:00:00Z")));
		assertEquals(2, n(only(reports.run("calls.summary", morning)).get(0)), "c1 and c2; c6 came later");
		AnalyticsReports.Table t = reports.run("calls.by-outcome", morning);
		assertEquals("minute", t.columns.get(0), "an hour and a half is minutes");
		AnalyticsReports.Filter afternoon = filter(7, false, null).window(
				Date.from(Instant.parse("2026-10-03T00:00:00Z")), Date.from(Instant.parse("2026-10-03T08:00:20Z")));
		assertEquals("quarter", reports.run("calls.by-outcome", afternoon).columns.get(0), "eight hours is quarters");
	}

	@Test
	void oneServersCallsAndSamples() {
		assertEquals(2, n(only(reports.run("calls.summary", filter(7, false, null).onServer("engine1"))).get(0)),
				"c3 and c6");
		assertEquals(3, n(only(reports.run("calls.summary", filter(7, false, null).onServer("engine0"))).get(0)),
				"c1, c2, c4");
		AnalyticsReports.Table heap = reports.run("platform.heap", filter(7, false, null).onServer("engine0"));
		assertFalse(heap.rows.isEmpty());
		assertTrue(heap.rows.stream().allMatch(r -> String.valueOf(r.get(1)).endsWith("engine0")),
				"named with its domain when several domains have an engine0");
	}

	@Test
	void theLowerRowNarrowsToAnOutcomeAndAnApplication() {
		AnalyticsReports.Filter completed = filter(7, false, null).forCalls("completed", null);
		assertEquals(Arrays.asList(Arrays.asList("000000C3", "2026-10-02 09:00:00", 30L, "completed", "agent · transfer",
				"CLEAR")), reports.run("calls.list", completed).rows);
		assertEquals(Arrays.asList(Arrays.asList("agent", 1L), Arrays.asList("transfer", 1L)),
				reports.run("calls.by-application", completed).rows);
		assertEquals(Arrays.asList(Arrays.asList("CLEAR", 1L)), reports.run("highrisk.by-band", completed).rows);
		assertTrue(reports.run("calls.list", filter(7, false, null).forCalls(null, "listener")).rows.isEmpty(),
				"listener's only call is three weeks old");
		assertEquals(5, reports.run("calls.list", filter(7, false, null)).rows.size());
		assertEquals(null, filter(7, false, null).forCalls("lost", null).outcome, "only the five outcomes");
	}

	@Test
	void issuesAreWhatWasOpenInTheWindow() {
		AnalyticsReports.Table week = reports.run("ops.issues", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("type", "subject", "node", "application", "detail", "from", "until", "open", "kind"),
				week.columns);
		assertEquals(Arrays.asList("flowroute", "carrier-a", "prompts"),
				week.rows.stream().map(r -> r.get(1)).collect(java.util.stream.Collectors.toList()),
				"newest first; the problem raised before the week is still open in it");
		assertEquals(Instant.parse("2026-10-03T09:20:00Z").toEpochMilli(), week.rows.get(1).get(6));
		assertEquals(null, week.rows.get(0).get(6), "the trunk never came back");
		assertEquals("/blade/configurator/", week.rows.get(2).get(7));
		assertEquals("Prompt files missing: 3", week.rows.get(2).get(4), "a problem raised again says it as it is now");
		assertEquals(Instant.parse("2026-09-20T08:00:00Z").toEpochMilli(), week.rows.get(2).get(5),
				"and is open since the first raise");
		assertEquals(null, week.rows.get(2).get(8), "a problem, not a warning");
		assertEquals(Arrays.asList("flowroute", "prompts"), reports.run("ops.issues", filter(0, false, "east-1")).rows
				.stream().map(r -> r.get(1)).collect(java.util.stream.Collectors.toList()),
				"in the last hour: carrier-a was back long before");
	}

	@Test
	void aTrunkTakenOutOfRegistrationIsNoLongerFailing() {
		AnalyticsReports.Table week = reports.run("ops.issues", filter(7, false, "north-1"));
		assertEquals(1, week.rows.size());
		assertEquals(Instant.parse("2026-10-03T10:40:00Z").toEpochMilli(), week.rows.get(0).get(6),
				"a trunk cleared by hand on the dashboard closes at its trunkUnregistered");
	}

	@Test
	void badCallsGroupIntoCausesAndACauseNarrowsTheCalls() {
		AnalyticsReports.Table t = reports.run("calls.causes", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("cause", "calls", "fault", "finding", "method", "status", "who", "first", "last"),
				t.columns);
		assertEquals(3, t.rows.size());
		assertEquals(Arrays.asList("downstream|error|INVITE|503|198.51.100.20", 2L, "downstream", "error",
				"INVITE", 503L, "198.51.100.20"), t.rows.get(0).subList(0, 7), "two calls, one server: first");
		assertEquals("listener on engine0", t.rows.stream().filter(r -> "application".equals(r.get(2))).findFirst()
				.get().get(6), "our fault names the application and its server, not the caller");
		assertEquals(Instant.parse("2026-10-03T08:01:00Z").toEpochMilli(), t.rows.get(0).get(7));
		assertEquals(Instant.parse("2026-10-03T08:02:30Z").toEpochMilli(), t.rows.get(0).get(8));

		String refused = (String) t.rows.get(0).get(0);
		assertEquals(Arrays.asList("000000C2", "000000C1"),
				reports.run("calls.list", filter(7, false, "east-1").forCause(refused)).rows.stream()
						.map(r -> r.get(0)).collect(java.util.stream.Collectors.toList()));
		assertEquals(1, reports.run("calls.causes", filter(7, false, "east-1").onServer("engine1")).rows.size(),
				"engine1's one cause");
		assertEquals(t.rows.size(), reports.run("calls.causes", filter(7, false, "east-1").forCause(refused)).rows
				.size(), "the causes never narrow to their own choice");
	}

	/// 11:00 held 3 on engine0 and 2 on engine1, 5 in all; 11:01 held 1. The
	/// bucket holding both reads its busiest minute.
	@Test
	void aQueueIsTheMostWaitingAcrossServersInEachBucket() {
		AnalyticsReports.Filter week = filter(7, false, "east-1");
		assertEquals(Arrays.asList(Arrays.asList(AnalyticsReports.bucket(Instant.parse("2026-10-03T11:00:00Z"), week),
				"sales", 5L)), reports.run("queues.depth", week).rows);
	}

	// ── who sees what ─────────────────────────────────────────────────────

	private static DashboardGrant grant(String platform, String tenants, String departments) {
		DashboardGrant g = new DashboardGrant();
		g.setPlatform(list(platform));
		g.setTenants(list(tenants));
		if (departments != null) {
			g.setDepartments(list(departments));
		}
		return g;
	}

	private static List<String> list(String csv) {
		return csv == null || csv.isEmpty() ? new java.util.ArrayList<>() : Arrays.asList(csv.split(","));
	}

	private static AnalyticsReports.Filter as(DashboardGrant... grants) {
		return filter(7, false, null).limitedTo(Access.of(Arrays.asList(grants)));
	}

	/// The same scope, for a viewer the policy lets read every call they see.
	private static AnalyticsReports.Filter reading(DashboardGrant... grants) {
		org.vorpal.blade.framework.v3.security.AccessPolicy policy = new org.vorpal.blade.framework.v3.security.AccessPolicy();
		policy.getRules().add(new org.vorpal.blade.framework.v3.security.AccessRule("readers", Arrays.asList("readers"),
				null, Arrays.asList("phi:transcript")));
		return filter(7, false, null).limitedTo(Access.of(Arrays.asList(grants)).withContent(
				org.vorpal.blade.framework.v3.security.SubjectAttributes.of("viewer",
						new java.util.HashSet<>(Arrays.asList("readers"))),
				new org.vorpal.blade.framework.v3.security.AccessEvaluator(policy)));
	}

	/// The operator sees the platform, never a tenant's calls.
	@Test
	void theOperatorSeesServersButNoCalls() {
		AnalyticsReports.Filter matellio = as(grant("*", "", null));
		assertEquals(0L, n(only(reports.run("calls.summary", matellio)).get(0)));
		assertEquals(0L, n(only(reports.run("events.summary", matellio)).get(0)));
		assertEquals(3, reports.run("platform.servers", matellio).rows.size(), "every domain's servers");
	}

	/// A tenant sees its own calls, wherever they ran, and not the platform.
	@Test
	void aTenantSeesItsCallsAndNotThePlatform() {
		AnalyticsReports.Filter tenant1 = as(grant("", "tenant1", null));
		assertEquals(2L, n(only(reports.run("calls.summary", tenant1)).get(0)), "c3 and c6, not the conference's");
		assertEquals(6L, n(only(reports.run("events.summary", tenant1)).get(0)), "e2..e7");
		assertEquals(0, reports.run("platform.servers", tenant1).rows.size(), "no other tenant's load");
		assertThrows(SecurityException.class, () -> reports.run("highrisk.calls", tenant1),
				"individual calls need content");
		assertThrows(SecurityException.class, () -> reports.run("calls.by-outcome", tenant1.forNumber("6465550100")),
				"finding a person's calls by number needs content, whatever the report");
	}

	/// A department sees only the calls it took part in, and only its own part:
	/// c6 began in Sales and was answered in Radiology.
	@Test
	void aDepartmentSeesOnlyItsOwnPartOfACall() {
		AnalyticsReports.Filter sales = reading(grant("", "tenant1", "sales"));
		assertEquals(1L, n(only(reports.run("calls.summary", sales)).get(0)), "c6 only: Sales never touched c3");
		assertEquals(1L, n(only(reports.run("events.summary", sales)).get(0)), "c6's start, not Radiology's answer");
		assertEquals(0L, n(only(reports.run("conversation.summary", sales)).get(0)), "c3's words were Radiology's");

		AnalyticsReports.Filter radiology = reading(grant("", "tenant1", "radiology"));
		assertEquals(2L, n(only(reports.run("calls.summary", radiology)).get(0)), "c3, and c6 once transferred");
		assertEquals(5L, n(only(reports.run("events.summary", radiology)).get(0)), "c3's four and c6's answer");
	}

	/// A caller's account is shown only where justified: a department finds a
	/// caller only on the calls it took part in, and searching takes content.
	@Test
	void aDepartmentFindsACallerOnlyOnItsOwnCalls() {
		AnalyticsReports.Filter radiology = reading(grant("", "tenant1", "radiology"));
		assertEquals(2L, n(only(reports.run("calls.summary", radiology.forAccount("jeff"))).get(0)), "c3 and c6");

		AnalyticsReports.Filter sales = reading(grant("", "tenant1", "sales"));
		assertEquals(1L, n(only(reports.run("calls.summary", sales.forAccount("jeff"))).get(0)),
				"c6 only: Sales never learns jeff called Radiology on c3");
		assertEquals(0L, n(only(reports.run("calls.summary", sales.forAccount("pat"))).get(0)),
				"pat called Radiology alone");
		assertEquals(1L, n(only(reports.run("events.summary", sales.forAccount("jeff"))).get(0)),
				"and on c6, only Sales's own part");

		AnalyticsReports.Filter counts = as(grant("", "tenant1", "radiology"));
		assertThrows(SecurityException.class, () -> reports.run("calls.summary", counts.forAccount("jeff")),
				"looking up a caller takes content");
	}

	/// Grants add up: a person in two groups sees what either shows.
	@Test
	void grantsAddUp() {
		AnalyticsReports.Filter both = as(grant("", "tenant1", "sales"), grant("east-1", "", null));
		assertEquals(1L, n(only(reports.run("calls.summary", both)).get(0)));
		assertEquals(2, reports.run("platform.servers", both).rows.size());
		assertEquals(0L, n(only(reports.run("calls.summary", as())).get(0)), "no grant, nothing");
	}

	/// The board's view of a domain it cannot read live: each server's latest
	/// sample, if it is recent. east-1's samples are two hours old by NOW.
	@Test
	void theLatestSampleStandsForAServerItCannotRead() {
		AnalyticsReports.Table t = run("platform.latest");
		assertEquals(1, t.rows.size(), "only west-1's engine0 was sampled in the last three minutes");
		assertEquals(Arrays.asList("west-1", "engine0", "BEA_ENGINE_TIER_CLUST", "RUNNING", 44L),
				t.rows.get(0).subList(0, 5));
		assertEquals(0, reports.run("platform.latest", filter(7, false, "east-1")).rows.size());
	}

	@Test
	void applicationCountersAndTimingsKeepTheirHistory() {
		assertEquals(Arrays.asList(2L, 2L, 2L, 46L), only(run("metrics.summary")), "turn.latency and the sends' timing");
		AnalyticsReports.Table counters = run("metrics.counters");
		assertEquals(Arrays.asList("agent", "sip.requests.INVITE", 1L), counters.rows.get(0).subList(0, 3));
		assertEquals(Arrays.asList("meetings", "sip.requests.INVITE", 5L), counters.rows.get(1).subList(0, 3),
				"most counted first within an application");
		assertEquals(Arrays.asList("meetings", "ears.failures", 3L, "2026-10-03 10:01:00"), counters.rows.get(2));
		AnalyticsReports.Table timings = run("metrics.timings");
		assertEquals(Arrays.asList("meetings", "events.publish.time", 40L, 0.5, "2026-10-03 10:01:00"), timings.rows.get(0));
		assertEquals(Arrays.asList("meetings", "turn.latency", 6L, 1500.0, "2026-10-03 10:01:00"), timings.rows.get(1),
				"(2400 + 6600) / 6");
	}

	@Test
	void eventActivityLeavesTheSamplesOut() {
		assertTrue(run("events.by-type").rows.stream().noneMatch(r -> "serverSampled".equals(r.get(0))),
				"the samples have pages of their own");
	}

	@Test
	void agentVerdictsAgainstTheWorstBandReached() {
		AnalyticsReports.Table verdicts = run("risk.verdicts");
		assertEquals(Arrays.asList("legitimate", "served", 2L, 0L, 1L), verdicts.rows.get(0));
		assertEquals(Arrays.asList("scam", "ended", 2L, 1L, 1L), verdicts.rows.get(1));
		AnalyticsReports.Table grid = run("risk.calibration");
		assertEquals(Arrays.asList("worst band", "legitimate", "scam"), grid.columns);
		assertEquals(Arrays.asList("SUSPECT", 0L, 1L), grid.rows.get(0), "worst band first");
		assertEquals(Arrays.asList("WATCH", 0L, 1L), grid.rows.get(1));
		assertEquals(Arrays.asList("CLEAR", 1L, 0L), grid.rows.get(2));
		assertEquals(Arrays.asList("(none)", 1L, 0L), grid.rows.get(3), "judged, never scored");
	}

	private static AnalyticsReports.Table month(String name) {
		return reports.run(name, filter(30, false, null));
	}

	@Test
	void medianOfEvenAndOdd() {
		assertEquals(2.0, AnalyticsReports.median(Arrays.asList(1.0, 2.0, 3.0)));
		assertEquals(2.5, AnalyticsReports.median(Arrays.asList(1.0, 2.0, 3.0, 4.0)));
	}

	@Test
	void theNewestStoredEventSaysHowFreshTheBoardIs() {
		AnalyticsReports.Table t = reports.run("health.stored", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("newest", "events"), t.columns);
		assertEquals(1, t.rows.size());
		assertTrue(((Number) t.rows.get(0).get(1)).longValue() > 0, "the fixture's events count");
		assertTrue(t.rows.get(0).get(0) instanceof Long, "epoch millis");
	}

	@Test
	void aServersMetaspaceBaselineIsItsFirstSampleSinceItStarted() {
		assertEquals(Long.valueOf(2800), reports.firstMetaspaceMb("engine0", "east-1",
				java.util.Date.from(Instant.parse("2026-10-03T09:00:00Z"))));
		assertEquals(Long.valueOf(3100), reports.firstMetaspaceMb("engine0", "east-1",
				java.util.Date.from(Instant.parse("2026-10-03T10:00:30Z"))), "started between the two samples");
		assertEquals(null, reports.firstMetaspaceMb("engine0", "west-1",
				java.util.Date.from(Instant.parse("2026-10-03T09:00:00Z"))), "no sample with metaspace there");
	}

	@Test
	void eachTrunkSaysItsStateItsFlapsAndItsLastFailure() {
		AnalyticsReports.Table t = reports.run("ops.trunks", filter(7, false, "south-1"));
		assertEquals(Arrays.asList("trunk", "server", "state", "since", "registered", "failed", "last status",
				"last reason", "registrar"), t.columns);
		assertEquals(2, t.rows.size());
		assertEquals(Arrays.asList("trunk_a", "engine0", "failed", Instant.parse("2026-10-03T10:30:00Z").toEpochMilli(),
				1L, 2L, 401L, "Unauthorized", "sip.example.net"), t.rows.get(0), "most failures first; down since its last failure");
		assertEquals("registered", t.rows.get(1).get(2));
		assertEquals(0L, t.rows.get(1).get(5));
	}

	@Test
	void eachDownstreamServerHasARecordAndNarrowsTheCalls() {
		AnalyticsReports.Table t = reports.run("calls.peers", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("peer", "calls", "findings", "statuses", "first", "last"), t.columns);
		assertEquals(Arrays.asList("198.51.100.20", 2L, "error 2", "503"), t.rows.get(0).subList(0, 4),
				"most calls first; the application's own fault is not a server's");
		assertEquals(2, t.rows.size());
		assertEquals(Arrays.asList("10.0.0.9", 1L, "silent 1", null), t.rows.get(1).subList(0, 4),
				"the container's 408 on a silent peer is not the peer's answer");
		assertEquals(Arrays.asList("000000C2", "000000C1"),
				reports.run("calls.list", filter(7, false, "east-1").forPeer("198.51.100.20")).rows.stream()
						.map(r -> r.get(0)).collect(java.util.stream.Collectors.toList()));
		assertEquals(2, reports.run("calls.peers", filter(7, false, "east-1").forPeer("198.51.100.20")).rows.size(),
				"never narrows to its own choice");
	}

	@Test
	void aNumberAsTypedFindsItsCalls() {
		java.util.function.Function<String, List<Object>> find = typed -> reports
				.run("calls.list", filter(7, false, "east-1").forNumber(typed)).rows.stream().map(r -> r.get(0))
				.collect(java.util.stream.Collectors.toList());
		assertEquals(Arrays.asList("000000C3"), find.apply("+1 (646) 555-0100"), "the caller's key, digits only");
		assertEquals(Arrays.asList("000000C3"), find.apply("6465550100"));
		assertTrue(find.apply("2125559999").isEmpty());
		assertEquals(null, filter(7, false, "east-1").forNumber("55").number, "too short to be a search");
		assertEquals(null, filter(7, false, "east-1").forNumber("+1 55").number, "a number needs four digits");
		assertEquals(Arrays.asList("000000C1"), find.apply("000000c1"), "a call's id, as a log line prints it");
		assertEquals(Arrays.asList("000000C1"), find.apply("192.0.2.10"), "the address a call came from");
		assertEquals(Arrays.asList("000000C3"), find.apply("carrier.example"), "any part of a SIP address");
		assertEquals(Arrays.asList("000000C3"), find.apply("sip:+16465550100"), "a SIP address as copied");
	}

	@Test
	void theDatabaseTellsWhatItIsNotWhatItHolds() {
		AnalyticsReports.Table t = reports.run("health.dbinfo", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("detail", "value"), t.columns);
		List<Object> names = t.rows.stream().map(r -> r.get(0)).collect(java.util.stream.Collectors.toList());
		assertTrue(names.containsAll(Arrays.asList("database", "driver", "address", "user", "answers in", "retention")), names.toString());
		assertTrue(String.valueOf(t.rows.get(0).get(1)).contains("HSQL"), t.rows.get(0).toString());
		assertEquals("jdbc:oracle:thin:@db_tp", AnalyticsReports.address("jdbc:oracle:thin:@db_tp?TNS_ADMIN=/opt/wallet"));
		assertEquals("jdbc:mysql://db.example.net:3306/blade", AnalyticsReports.address("jdbc:mysql://blade:secret@db.example.net:3306/blade"));
		assertEquals("jdbc:sqlserver://db;databaseName=blade;password=…", AnalyticsReports.address("jdbc:sqlserver://db;databaseName=blade;password=secret"));
	}

	@Test
	void aCallShowsTheKeysItCanBeFoundBy() {
		AnalyticsReports.Table t = reports.run("call.keys", filter(7, false, "east-1").forCall("000000C3"));
		assertEquals(Arrays.asList("key", "value"), t.columns);
		assertTrue(t.rows.contains(Arrays.asList("caller", "sip:+16465550100@carrier.example")), t.rows.toString());
		assertTrue(t.rows.contains(Arrays.asList("origin", "198.51.100.7")));
		assertEquals(0, reports.run("call.keys", filter(7, false, "east-1")).rows.size(), "no call, no keys");
		assertThrows(SecurityException.class, () -> reports.run("call.keys", as(grant("", "tenant1", null)).forCall("000000C3")),
				"a key can be a caller's number: it needs content");
	}

	@Test
	void headroomIsEachServersBusiestMinute() {
		AnalyticsReports.Table t = reports.run("platform.headroom", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("domain", "server", "peak calls per second", "at", "most sessions", "peak heap %",
				"peak cpu %"), t.columns);
		List<Object> engine = t.rows.stream().filter(r -> "engine0".equals(r.get(1)) && "east-1".equals(r.get(0)))
				.findFirst().get();
		assertEquals(0.1, engine.get(2), "6 sessions created over the 60 s of its busier minute");
		assertEquals(Instant.parse("2026-10-03T10:01:00Z").toEpochMilli(), engine.get(3));
		assertEquals(Arrays.asList(12L, 78L, 82L), engine.subList(4, 7));
	}

	@Test
	void theDatabaseSaysHowFastItFillsAndHowFarBackItSees() {
		AnalyticsReports.Table t = reports.run("health.database", filter(7, false, "east-1"));
		assertEquals(Arrays.asList("event", "rows", "per day", "oldest", "bytes"), t.columns);
		assertEquals("(all)", t.rows.get(0).get(0));
		long total = 0;
		for (List<Object> r : t.rows.subList(1, t.rows.size())) {
			total += n(r.get(1));
		}
		assertEquals(total, n(t.rows.get(0).get(1)), "the total is the kinds' sum");
		assertEquals(null, t.rows.get(0).get(4), "no user_segments outside Oracle");
	}

	@Test
	void usualIsTheSameWindowInTheFourWeeksBefore() {
		AnalyticsReports.Filter weekLater = new AnalyticsReports.Filter(2, false, "east-1",
				new java.util.Date(NOW.getTime() + 7 * 86_400_000L), ZoneOffset.UTC);
		AnalyticsReports.Table t = reports.run("outcomes.usual", weekLater);
		assertEquals(Arrays.asList("outcome", "usual %", "calls"), t.columns);
		long calls = 0;
		double share = 0;
		for (List<Object> r : t.rows) {
			calls += n(r.get(2));
			share += r.get(1) == null ? 0 : ((Number) r.get(1)).doubleValue();
		}
		assertTrue(calls > 0, "the week before holds the fixture's calls");
		assertEquals(100.0, share, 0.5);
		assertTrue(reports.run("outcomes.usual", filter(30, false, "east-1")).rows.isEmpty(),
				"no usual for a window longer than a week");
	}

	@Test
	void aDownstreamPeerIsItsHostWhateverThePort() {
		assertEquals("203.0.113.7", AnalyticsReports.host("203.0.113.7:59641"));
		assertEquals("admin.example.net", AnalyticsReports.host("admin.example.net:5060"));
		assertEquals("[2001:db8::1]", AnalyticsReports.host("[2001:db8::1]:5060"));
		assertEquals("2001:db8::1", AnalyticsReports.host("2001:db8::1"));
		assertEquals("203.0.113.7", AnalyticsReports.host("203.0.113.7"));
		assertNull(AnalyticsReports.host(null));
		Object[] a = { "c1", "downstream", "timeout", "BYE", 408, "203.0.113.7:59641", "honeypot", "engine2", null, false };
		Object[] b = { "c2", "downstream", "timeout", "BYE", 408, "203.0.113.7:63272", "honeypot", "engine2", null, false };
		assertEquals(AnalyticsReports.causeKey(a), AnalyticsReports.causeKey(b), "one cause for one caller");
	}

	/// The rig's test call, 2026-11-28 11:48:02 UTC: WATCH at 0.603, acoustic 0.979
	/// adding 3.828 log-odds, the others 0.24 or less.
	@Test
	void aRiskAssessmentSaysItsBandWhatRaisedItAndWhatTheBandMeans() {
		String d = AnalyticsReports.riskDetail(new Object[] { "e1", "WATCH", 0.603, 0.979, 3.828, 0.574, 0.24, 0.55, 0.24,
				0.5, 0.0 });
		assertEquals("WATCH, score 0.60, raised most by acoustic 0.98 (the synthetic-voice detector)."
				+ " WATCH is worth a look, one band below SUSPECT; only SUSPECT flags and holds a call", d);
		assertEquals("CLEAR, score 0.01, raised most by provenance 0.55", AnalyticsReports.riskDetail(
				new Object[] { "e2", "CLEAR", 0.013, 0.289, -0.902, 0.574, 0.24, 0.55, 0.25, 0.5, 0.0 }));
	}
}
