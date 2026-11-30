package org.vorpal.blade.applications.dashboard;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.TypedQuery;

import org.vorpal.blade.applications.dashboard.model.UtcTimestamp;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.net.CallOrigin;
import org.vorpal.blade.framework.v3.net.Legs;

/// Every chart and table the dashboard draws, as a JPQL query over the
/// reporting views ([org.vorpal.blade.applications.dashboard.model]).
///
/// **Portable JPQL, finished in Java where JPQL stops.** The same queries run
/// on Oracle, MySQL and SQL Server because EclipseLink writes the SQL. JPA 2.2
/// has no portable date bucketing and no median, so:
///
/// - Day and hour buckets are cut in the viewer's time zone ([Filter#zone]),
///   here, from rows the database groups by UTC quarter-hour on EclipseLink's
///   `EXTRACT(part FROM date)` ([#quarters]). The database stores UTC and
///   knows nothing of the viewer; every zone in use is a whole number of
///   quarter-hours from UTC, so each quarter falls inside one local hour and
///   one local day. The weekday is computed here too, because every database
///   numbers weekdays differently.
/// - Medians are taken here from the sorted durations of the window.
/// - Peak concurrency is swept here from start and end times.
///
/// **Sample rows are excluded unless asked for.** The analytics console's
/// sample-data generator writes synthetic calls under `cluster_name = 'sample'`.
/// Left in, they outnumber a lab's real traffic many times over, so every query
/// drops them by default ([Filter#includeSample]).
///
/// **A call is one row, whichever applications it reaches.** Every application
/// on a call reports the same correlator, so the analytics service keeps one
/// `sessions` row per call, named for the application it heard from first and
/// ended by the last to stop. Per-application counts therefore come from
/// `v_events`, which records who published each fact, and never from the
/// application column of `v_calls`.
///
/// **There is no pooled answer rate.** Some applications publish `callStarted`
/// but never `callAnswered` (a conference bridge, for one), so a rate pooled
/// across applications reports their calls as unanswered. Answer rate exists
/// only per application ([#outcomesByApplication]).
///
/// Every report returns a [Table]: column names and rows. The servlet writes it
/// as JSON unchanged.
public class AnalyticsReports {

	/// How finely a window is cut into the chart's buckets: by its span, not
	/// by the button that chose it. An hour is minutes, a working day
	/// quarter-hours, a week hours, a month days.
	public enum Grain {
		MINUTE("minute", 1), QUARTER("quarter", 15), HOUR("hour", 60), DAY("day", 1440);

		/// The name of a bucketed report's first column, so the board knows
		/// what a bucket spans.
		final String column;
		final int minutes;

		Grain(String column, int minutes) {
			this.column = column;
			this.minutes = minutes;
		}

		static Grain of(long spanMs) {
			long h = spanMs / 3_600_000L;
			if (spanMs <= 2 * 3_600_000L) {
				return MINUTE;
			}
			return h <= 12 ? QUARTER : (h <= 8 * 24 ? HOUR : DAY);
		}
	}

	/// The scope every report is asked for.
	public static final class Filter {
		/// How far back the window reaches: 0 is the last hour (the board's
		/// Live), 1 the last 24 hours, more whole days. Ignored when [#from] is set.
		final int days;
		final boolean includeSample;
		final String domain;
		/// The end of the window: now, or the end of a window the viewer chose.
		final Date now;
		/// The viewer's zone: days and hours are cut, and times printed, in it.
		final ZoneId zone;
		/// Thresholds from the dashboard's settings: [#LEAK_MS], [#SPLIT_MS] and
		/// [#SAMPLE_FRESH_MS] unless [#tuned] changes them.
		final long leakMs;
		final long splitMs;
		final long freshMs;
		/// What the viewer may see; null for everything (no grants configured).
		final Access access;
		/// One caller's calls only: their `account` key; null for every caller.
		final String account;
		/// The start of a window the viewer chose ([#window]); null for one
		/// counted back from now by [#days].
		private Date from;
		/// One server's calls and samples only ([#onServer]); null for all.
		String server;
		/// Calls that ended this way only, one of [#ENDINGS]; null for all.
		String outcome;
		/// Calls this application took part in only; null for all.
		String application;
		/// Calls the flight recorder found this cause on only, a key from
		/// [#causeKey]; null for all.
		String cause;
		/// Calls the flight recorder found a downstream server at this address
		/// failing; null for all.
		String peer;
		/// One call, by its id, for the `call.events` report; null for none.
		String call;
		/// Calls of one length, a band of [#LENGTHS] as the `duration.bands`
		/// report names it; null for all.
		String length;
		/// A search, as the operator typed it: a call's id, or text any of the
		/// call's keys holds, a number by its digits ([#searched]); null for
		/// all. Content: it finds a person's calls.
		String number;
		/// Calls whose worst risk band was this one, `CLEAR`, `WATCH` or
		/// `SUSPECT`; null for all. Narrows the call list only.
		String band;
		/// A recurring slice of the window, from the board's weekday-by-hour
		/// grid: Monday is 1. Null for none.
		Integer weekday;
		Integer hourOfDay;

		/// @param days          how far back the window reaches
		/// @param includeSample whether `cluster_name = 'sample'` rows count
		/// @param domain        only this domain (`cluster_name`), or null for all
		/// @param now           the end of the window (a parameter so tests can pin it)
		/// @param zone          the viewer's time zone, or null for UTC
		public Filter(int days, boolean includeSample, String domain, Date now, ZoneId zone) {
			this(days, includeSample, (domain == null || domain.isEmpty()) ? null : domain, now,
					(zone == null) ? ZoneOffset.UTC : zone, LEAK_MS, SPLIT_MS, SAMPLE_FRESH_MS, null, null);
		}

		private Filter(int days, boolean includeSample, String domain, Date now, ZoneId zone, long leakMs,
				long splitMs, long freshMs, Access access, String account) {
			this.days = days;
			this.includeSample = includeSample;
			this.domain = domain;
			this.now = now;
			this.zone = zone;
			this.leakMs = leakMs;
			this.splitMs = splitMs;
			this.freshMs = freshMs;
			this.access = access;
			this.account = account;
		}

		/// A copy with the given finals and every narrowing of this one.
		private Filter with(String domain, Date now, long leakMs, long splitMs, long freshMs, Access access,
				String account) {
			Filter c = new Filter(days, includeSample, domain, now, zone, leakMs, splitMs, freshMs, access, account);
			c.from = from;
			c.server = server;
			c.outcome = outcome;
			c.application = application;
			c.cause = cause;
			c.peer = peer;
			c.number = number;
			c.length = length;
			c.band = band;
			c.call = call;
			c.weekday = weekday;
			c.hourOfDay = hourOfDay;
			return c;
		}

		private Filter copy() {
			return with(domain, now, leakMs, splitMs, freshMs, access, account);
		}

		/// This scope with the settings' thresholds in place of the defaults.
		public Filter tuned(long leakMs, long splitMs, long freshMs) {
			return with(domain, now, leakMs, splitMs, freshMs, access, account);
		}

		/// This scope limited to what `access` lets the viewer see.
		public Filter limitedTo(Access access) {
			return with(domain, now, leakMs, splitMs, freshMs, access, account);
		}

		/// This scope narrowed to one caller: the calls filed under `account`
		/// ([KeyRow]). Seeing it needs phi:transcript in the access policy, and a department
		/// sees the account only on the calls it took part in.
		public Filter forAccount(String account) {
			return with(domain, now, leakMs, splitMs, freshMs, access,
					(account == null || account.isEmpty()) ? null : account);
		}

		/// This scope over a window the viewer chose, `from` to `until`: a
		/// custom range, or a slice of a chart they clicked. Rows after `until`
		/// are left out, as well as rows before `from`.
		public Filter window(Date from, Date until) {
			Filter c = with(domain, until, leakMs, splitMs, freshMs, access, account);
			c.from = from;
			return c;
		}

		/// This scope narrowed to one server: its calls ([CallRow#server], the
		/// server of the first application that reported the call) and its
		/// samples and operations events (`node`).
		public Filter onServer(String server) {
			Filter c = copy();
			c.server = blank(server);
			return c;
		}

		/// This scope narrowed to the calls that ended as `outcome` ([#ENDINGS])
		/// and that `application` took part in; either may be null.
		public Filter forCalls(String outcome, String application) {
			Filter c = copy();
			c.outcome = outcome != null && Arrays.asList(ENDINGS).contains(outcome) ? outcome : null;
			c.application = blank(application);
			return c;
		}

		/// This scope narrowed to the calls with one cause, a key from
		/// [#causeKey] as the `calls.causes` report gives it; null for all.
		public Filter forCause(String cause) {
			Filter c = copy();
			c.cause = blank(cause);
			return c;
		}

		/// This scope narrowed to the calls a search finds: `typed` as the
		/// operator wrote it, trimmed. What it finds is [#searched]'s to say;
		/// fewer than three characters, or a number of fewer than four digits,
		/// is no search.
		public Filter forNumber(String typed) {
			Filter c = copy();
			String s = typed == null ? "" : typed.trim().replace("%", "");
			if (s.length() > 64) {
				s = s.substring(0, 64);
			}
			boolean numeric = s.matches("[-+().\\s0-9]*");
			c.number = s.length() < 3 || (numeric && s.replaceAll("[^0-9]", "").length() < 4) ? null : s;
			return c;
		}

		/// This scope about one call, for the `call.events` report.
		public Filter forCall(String callId) {
			Filter c = copy();
			c.call = blank(callId);
			return c;
		}

		/// This scope narrowed to the calls of one length, a band of [#LENGTHS];
		/// anything else is no narrowing.
		public Filter forLength(String band) {
			Filter c = copy();
			c.length = band != null && Arrays.asList(LENGTHS).contains(band) ? band : null;
			return c;
		}

		/// This scope's call list narrowed to the calls whose worst band was
		/// `band`; anything but a band is no narrowing.
		public Filter forBand(String band) {
			Filter c = copy();
			String b = band == null ? null : band.trim().toUpperCase(Locale.ROOT);
			c.band = BANDS.contains(b) ? b : null;
			return c;
		}

		/// This scope narrowed to the calls a downstream server at `peer` failed,
		/// as the `calls.peers` report names it; null for all.
		public Filter forPeer(String peer) {
			Filter c = copy();
			c.peer = blank(peer);
			return c;
		}

		/// This scope narrowed to one weekday and hour of day, every week of the
		/// window: a cell of the board's weekday-by-hour grid. Applied to the
		/// operations reports, which list events.
		public Filter atHour(Integer weekday, Integer hourOfDay) {
			Filter c = copy();
			boolean ok = weekday != null && hourOfDay != null && weekday >= 1 && weekday <= 7 && hourOfDay >= 0
					&& hourOfDay <= 23;
			c.weekday = ok ? weekday : null;
			c.hourOfDay = ok ? hourOfDay : null;
			return c;
		}

		private static String blank(String s) {
			return (s == null || s.trim().isEmpty()) ? null : s.trim();
		}

		/// This scope without its domain.
		Filter allDomains() {
			return with(null, now, leakMs, splitMs, freshMs, access, account);
		}

		/// Whether the window ends before now, so rows after [#now] are left out.
		boolean bounded() {
			return from != null;
		}

		/// Where the window opens. A chosen window opens where it was chosen.
		/// Live is the last hour; one day the last 24 hours. Longer windows are
		/// whole days in the viewer's zone, today's included: seven days is today
		/// and the six before it. A rolling 168 hours would open part-way through
		/// a day, so the first day's bar would read low and the weekday grid
		/// would add that day's afternoon to today's.
		Date since() {
			if (from != null) {
				return from;
			}
			if (days <= 0) {
				return new Date(now.getTime() - 3_600_000L);
			}
			if (days == 1) {
				return new Date(now.getTime() - 86_400_000L);
			}
			return Date.from(LocalDate.ofInstant(now.toInstant(), zone).minusDays(days - 1L).atStartOfDay(zone)
					.toInstant());
		}

		/// How finely the window is cut into buckets.
		Grain grain() {
			return Grain.of(now.getTime() - since().getTime());
		}

		/// Whether an instant falls in the recurring slice, if there is one.
		boolean inSlice(Instant at) {
			if (weekday == null) {
				return true;
			}
			LocalDateTime t = LocalDateTime.ofInstant(at, zone);
			return t.getDayOfWeek().getValue() == weekday && t.getHour() == hourOfDay;
		}

		/// The cache key for this scope plus a report name.
		String key(String report) {
			return report + '|' + days + '|' + includeSample + '|' + (domain == null ? "" : domain) + '|' + zone + '|'
					+ leakMs + '|' + splitMs + '|' + freshMs + '|' + (access == null ? "" : access.key()) + '|'
					+ (account == null ? "" : account) + '|' + (from == null ? "" : from.getTime() + "-" + now.getTime())
					+ '|' + (server == null ? "" : server) + '|' + (outcome == null ? "" : outcome) + '|'
					+ (application == null ? "" : application) + '|' + (weekday == null ? "" : weekday + "@" + hourOfDay) + '|'
					+ (cause == null ? "" : cause) + '|' + (peer == null ? "" : peer) + '|' + (number == null ? "" : number)
					+ '|' + (length == null ? "" : length) + '|' + (call == null ? "" : call) + '|' + (band == null ? "" : band);
		}
	}

	/// A report's result: named columns and rows of values (strings, numbers, nulls).
	public static final class Table {
		public final List<String> columns;
		public final List<List<Object>> rows = new ArrayList<>();

		Table(String... columns) {
			this.columns = Arrays.asList(columns);
		}

		Table row(Object... values) {
			rows.add(Arrays.asList(values));
			return this;
		}
	}

	/// Reports that show individual calls or what was said in them: only a
	/// grant with `content` sees them (see [Access#seesContent]).
	static final Set<String> CONTENT = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("highrisk.calls",
			"sessions.open", "conversation.intents", "health.split-calls", "risk.verdicts", "calls.list", "call.keys")));

	/// The report names the servlet accepts, in the order a reader meets them.
	public static final List<String> NAMES = Collections.unmodifiableList(Arrays.asList(
			"calls.summary", "calls.daily", "calls.hourly", "calls.hour-of-day", "calls.weekday", "calls.heatmap",
			"calls.by-application", "calls.by-engine", "calls.by-tenant", "calls.concurrent", "calls.now", "calls.by-outcome",
			"calls.by-area",
			"calls.domains",
			"duration.summary", "duration.bands", "duration.daily", "duration.by-application",
			"outcomes.summary", "outcomes.daily", "outcomes.ended", "outcomes.usual", "outcomes.by-application",
			"sessions.summary", "sessions.open", "sessions.by-application",
			"platform.summary", "platform.daily", "platform.by-application", "platform.versions",
			"events.summary", "events.daily", "events.by-type", "events.by-type-application",
			"risk.summary", "risk.daily", "risk.by-band", "risk.by-trigger", "risk.signals",
			"highrisk.by-band", "highrisk.calls", "highrisk.rate", "highrisk.by-application",
			"conversation.summary", "conversation.daily", "conversation.by-intent", "conversation.by-addressed",
			"conversation.intents",
			"health.summary", "health.coverage", "health.chains", "health.split-calls", "health.publishing",
			"health.publishing-daily", "health.stored", "health.database", "health.dbinfo", "platform.headroom", "platform.servers", "platform.latest", "platform.servers-hourly", "platform.heap", "platform.cpu",
			"changes", "ops.issues", "ops.trunks", "queues.depth", "calls.list", "call.events", "call.keys", "calls.causes", "calls.peers", "metrics.summary",
			"metrics.counters", "metrics.timings", "risk.verdicts", "risk.calibration"));

	// Lifecycle names as the views carry them: the short names, plus the camelCase
	// and dotted forms older writers used. Compared lower-cased.
	static final List<String> STARTED = Arrays.asList("callstarted", "call.started", "started");
	/// Connected counts as answered, in every report, so every answer count
	/// agrees.
	static final List<String> ANSWERED = Arrays.asList("callanswered", "call.answered", "answered", "callconnected",
			"call.connected", "connected");
	static final List<String> COMPLETED = Arrays.asList("callcompleted", "call.completed", "completed");
	static final List<String> LOST = Arrays.asList("calldeclined", "call.declined", "declined", "callabandoned",
			"call.abandoned", "abandoned", "calldropped", "call.dropped", "dropped");
	/// The callee refused the call.
	static final List<String> DECLINED = Arrays.asList("calldeclined", "call.declined", "declined");
	/// The caller hung up before anyone answered.
	static final List<String> ABANDONED = Arrays.asList("callabandoned", "call.abandoned", "abandoned");
	/// The call expired with its legs in no state an ordinary ending leaves:
	/// its signaling was dropped (the framework's `DroppedCalls`).
	static final List<String> DROPPED = Arrays.asList("calldropped", "call.dropped", "dropped");
	/// A leg a server refused, with its status and who answered.
	static final String BRANCH_FAILED = "branchFailed";
	/// A proxy's one call event: it chose where the call goes, then left it.
	static final List<String> ROUTED = Arrays.asList("callrouted", "call.routed", "routed");

	/// Band order: worst first, top to bottom, so position carries the ranking as
	/// well as the word and the colour do.
	static final List<String> BANDS = Arrays.asList("SUSPECT", "WATCH", "CLEAR");

	private static final String NONE = "(none)";
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
	private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00");
	private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	/// Two call rows with one Vorpal-ID born this close together are one call
	/// split in two, not the ID reused: see [#healthSplitCalls]. The default;
	/// the settings' `splitCallSeconds` replaces it.
	static final long SPLIT_MS = 60_000L;

	/// A session still open after this long is a leak, not a call: it is listed
	/// by `sessions.open` but kept out of peak concurrency. The default; the
	/// settings' `leakHours` replaces it.
	static final long LEAK_MS = 24 * 3_600_000L;

	private final EntityManagerFactory factory;

	public AnalyticsReports(EntityManagerFactory factory) {
		this.factory = factory;
	}

	/// Runs one named report.
	///
	/// @throws IllegalArgumentException for a name not in [#NAMES]
	/// A server's metaspace in its first minute sample at or after `since`
	/// (when it started), in MiB, or null: the baseline Servers › Apps
	/// measures redeploys' growth against.
	public Long firstMetaspaceMb(String node, String domain, Date since) {
		EntityManager em = factory.createEntityManager();
		try {
			TypedQuery<Long> q = em.createQuery("SELECT s.metaspaceMb FROM ServerSampleRow s WHERE s.node = :node"
					+ (domain == null ? "" : " AND s.domain = :domain")
					+ " AND s.sampledAt >= :since AND s.metaspaceMb IS NOT NULL ORDER BY s.sampledAt", Long.class)
					.setParameter("node", node).setParameter("since", since).setMaxResults(1);
			if (domain != null) {
				q.setParameter("domain", domain);
			}
			List<Long> r = q.getResultList();
			return r.isEmpty() ? null : r.get(0);
		} finally {
			em.close();
		}
	}

	/// Every stored event that opens or closes an issue since `since`, oldest
	/// first, as [OpsFeed#fromStored] reads them: time, type, node, application,
	/// subject, detail, kind, registrar, status, open page. What the live feed
	/// replays at start ([OpsFeed#replay]), so Live and the history agree.
	public List<Object[]> issueEvents(Date since) {
		EntityManager em = factory.createEntityManager();
		try {
			TypedQuery<Object[]> q = em.createQuery("SELECT o.occurredAt, o.eventType, o.node, o.application, o.subject,"
					+ " o.detail, o.remoteKind, o.registrar, o.statusCode, o.openPage FROM OpsEventRow o"
					+ " WHERE o.occurredAt >= :since AND o.eventType IN :types ORDER BY o.occurredAt", Object[].class);
			q.setParameter("since", since);
			q.setParameter("types", Arrays.asList("endpointDown", "endpointUp", "trunkFailed", "trunkRegistered",
					"trunkUnregistered", "problemRaised", "problemCleared"));
			return q.getResultList();
		} finally {
			em.close();
		}
	}

	public Table run(String name, Filter f) {
		if (f.access != null && !f.access.seesContent()
				&& (f.account != null || f.number != null || CONTENT.contains(name))) {
			throw new SecurityException("seeing individual calls and what was said needs phi:transcript in the dashboard's access policy");
		}
		EntityManager em = factory.createEntityManager();
		try {
			switch (name) {
			case "calls.summary": return callsSummary(em, f);
			case "calls.now": return callsNow(em, f);
			case "calls.by-outcome": return callsByOutcome(em, f);
			case "calls.by-area": return callsByArea(em, f);
			case "calls.daily": return callsDaily(em, f);
			case "calls.hourly": return callsHourly(em, f);
			case "calls.hour-of-day": return callsHourOfDay(em, f);
			case "calls.weekday": return callsWeekday(em, f);
			case "calls.heatmap": return callsHeatmap(em, f);
			case "calls.by-application": return callsByApplication(em, f);
			case "calls.by-engine": return countBy(em, f, "c.server", "engine");
			case "calls.by-tenant": return countBy(em, f, "c.tenant", "tenant");
			case "calls.concurrent": return callsConcurrent(em, f);
			case "calls.domains": return callsDomains(em, f);
			case "duration.summary": return durationSummary(em, f);
			case "duration.bands": return durationBands(em, f);
			case "duration.daily": return durationDaily(em, f);
			case "duration.by-application": return durationByApplication(em, f);
			case "outcomes.summary": return outcomesSummary(em, f);
			case "outcomes.daily": return outcomesDaily(em, f);
			case "outcomes.ended": return outcomesEnded(em, f);
			case "outcomes.usual": return outcomesUsual(em, f);
			case "outcomes.by-application": return outcomesByApplication(em, f);
			case "sessions.summary": return sessionsSummary(em, f);
			case "sessions.open": return sessionsOpen(em, f);
			case "sessions.by-application": return sessionsByApplication(em, f);
			case "platform.summary": return platformSummary(em, f);
			case "platform.daily": return platformDaily(em, f);
			case "platform.by-application": return platformByApplication(em, f);
			case "platform.versions": return platformVersions(em, f);
			case "events.summary": return eventsSummary(em, f);
			case "events.daily": return eventsDaily(em, f);
			case "events.by-type": return eventsByType(em, f);
			case "events.by-type-application": return eventsByTypeApplication(em, f);
			case "risk.summary": return riskSummary(em, f);
			case "risk.daily": return riskDaily(em, f);
			case "risk.by-band": return riskByBand(em, f);
			case "risk.by-trigger": return riskByTrigger(em, f);
			case "risk.signals": return riskSignals(em, f);
			case "highrisk.by-band": return highriskByBand(em, f);
			case "highrisk.calls": return highriskCalls(em, f);
			case "highrisk.rate": return highriskRate(em, f);
			case "highrisk.by-application": return highriskByApplication(em, f);
			case "conversation.summary": return conversationSummary(em, f);
			case "conversation.daily": return conversationDaily(em, f);
			case "conversation.by-intent": return conversationBy(em, f, "v.intent", "intent");
			case "conversation.by-addressed": return conversationBy(em, f, "v.addressed", "addressed");
			case "conversation.intents": return conversationIntents(em, f);
			case "health.summary": return healthSummary(em, f);
			case "health.coverage": return healthCoverage(em, f);
			case "health.chains": return healthChains(em, f);
			case "health.split-calls": return healthSplitCalls(em, f);
			case "health.publishing": return healthPublishing(em, f);
			case "health.publishing-daily": return healthPublishingDaily(em, f);
			case "health.stored": return healthStored(em, f);
			case "health.database": return healthDatabase(em, f);
			case "health.dbinfo": return healthDbInfo(em, f);
			case "platform.servers": return platformServers(em, f);
			case "platform.headroom": return platformHeadroom(em, f);
			case "platform.latest": return platformLatest(em, f);
			case "platform.servers-hourly": return platformServersHourly(em, f);
			case "platform.heap": return platformPeak(em, f, "heapUsedPct", "peak heap %");
			case "platform.cpu": return platformPeak(em, f, "cpuPct", "peak cpu %");
			case "changes": return changes(em, f);
			case "ops.issues": return opsIssues(em, f);
			case "ops.trunks": return opsTrunks(em, f);
			case "queues.depth": return queuesDepth(em, f);
			case "calls.list": return callsList(em, f);
			case "call.events": return callEvents(em, f);
			case "call.keys": return callKeys(em, f);
			case "calls.causes": return callsCauses(em, f);
			case "calls.peers": return callsPeers(em, f);
			case "metrics.summary": return metricsSummary(em, f);
			case "metrics.counters": return metricsCounters(em, f);
			case "metrics.timings": return metricsTimings(em, f);
			case "risk.verdicts": return riskVerdicts(em, f);
			case "risk.calibration": return riskCalibration(em, f);
			default: throw new IllegalArgumentException("unknown report '" + name + "'");
			}
		} finally {
			em.close();
		}
	}

	// ── calls ────────────────────────────────────────────────────────────────

	private Table callsSummary(EntityManager em, Filter f) {
		long calls = single(em, "SELECT COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f), f, true);
		long callsToday = singleSince(em, "SELECT COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f), f,
				startOfDay(f));
		// Open is up now: a session open past LEAK_MS is a leak, whenever it
		// started, and is counted apart rather than as a call in progress.
		long unclosed = single(em, "SELECT COUNT(c) FROM CallRow c" + where("c", null, f) + " AND c.endedAt IS NULL",
				f, false);
		long open = singleSince(em, "SELECT COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f)
				+ " AND c.endedAt IS NULL", f, new Date(f.now.getTime() - f.leakMs));
		// Not COUNT(DISTINCT c.application): a call row names only the first
		// application the analytics service heard from (see #callsByApplication).
		long apps = callsPerHandler(em, f).size();
		return new Table("calls", "today", "open", "leaked", "applications").row(calls, callsToday, open,
				unclosed - open, apps);
	}

	private Table callsDaily(EntityManager em, Filter f) {
		Map<String, Long> byDay = dayCounts(em, "c.startedAt", "COUNT(c)", "CallRow c", "c", f, null);
		Table t = new Table("day", "calls");
		for (Map.Entry<String, Long> e : fillDays(byDay, f).entrySet()) {
			t.row(e.getKey(), e.getValue());
		}
		return t;
	}

	private Table callsHourly(EntityManager em, Filter f) {
		Map<LocalDateTime, Long> byHour = hourCounts(em, "c.startedAt", "COUNT(c)", "CallRow c", "c", f);
		Table t = new Table("hour", "calls");
		LocalDateTime h = LocalDateTime.ofInstant(f.since().toInstant(), f.zone).withMinute(0).withSecond(0).withNano(0);
		LocalDateTime end = LocalDateTime.ofInstant(f.now.toInstant(), f.zone);
		for (; !h.isAfter(end); h = h.plusHours(1)) {
			t.row(h.format(HOUR), byHour.getOrDefault(h, 0L));
		}
		return t;
	}

	private Table callsHourOfDay(EntityManager em, Filter f) {
		long[] hours = new long[24];
		for (Map.Entry<LocalDateTime, Long> e : hourCounts(em, "c.startedAt", "COUNT(c)", "CallRow c", "c", f)
				.entrySet()) {
			hours[e.getKey().getHour()] += e.getValue();
		}
		Table t = new Table("hour", "calls");
		for (int h = 0; h < 24; h++) {
			t.row(h, hours[h]);
		}
		return t;
	}

	private Table callsWeekday(EntityManager em, Filter f) {
		long[] week = new long[7];
		for (Map.Entry<String, Long> e : dayCounts(em, "c.startedAt", "COUNT(c)", "CallRow c", "c", f, null)
				.entrySet()) {
			week[LocalDate.parse(e.getKey(), DAY).getDayOfWeek().getValue() - 1] += e.getValue();
		}
		Table t = new Table("weekday", "calls");
		for (DayOfWeek d : DayOfWeek.values()) {
			t.row(weekday(d), week[d.getValue() - 1]);
		}
		return t;
	}

	/// Weekday (Mon = 0) by hour of day, every cell present so the grid is whole.
	private Table callsHeatmap(EntityManager em, Filter f) {
		long[][] grid = new long[7][24];
		for (Map.Entry<LocalDateTime, Long> e : hourCounts(em, "c.startedAt", "COUNT(c)", "CallRow c", "c", f)
				.entrySet()) {
			grid[e.getKey().getDayOfWeek().getValue() - 1][e.getKey().getHour()] += e.getValue();
		}
		Table t = new Table("weekday", "hour", "calls");
		for (int d = 0; d < 7; d++) {
			for (int h = 0; h < 24; h++) {
				t.row(weekday(DayOfWeek.of(d + 1)), h, grid[d][h]);
			}
		}
		return t;
	}

	/// Calls each application took part in ([#callsPerHandler]). The counts can
	/// add up to more than the call total: that is a call reaching two
	/// applications.
	private Table callsByApplication(EntityManager em, Filter f) {
		Set<String> only = narrowed(em, f);
		Map<String, Long> byApp = only == null ? callsPerHandler(em, f) : new HashMap<>();
		if (only != null) {
			participation(em, f).forEach((call, apps) -> {
				if (only.contains(call)) {
					apps.forEach(app -> byApp.merge(app, 1L, Long::sum));
				}
			});
		}
		List<String> apps = new ArrayList<>(byApp.keySet());
		apps.sort(Comparator.comparing((String a) -> -byApp.get(a)).thenComparing(a -> a));
		Table t = new Table("application", "calls");
		for (String app : apps) {
			t.row(app, byApp.get(app));
		}
		return t;
	}

	/// Calls that started in the window, per application that handled them.
	///
	/// **Not from the application column of `v_calls` alone.** A call is one
	/// `sessions` row however many applications it passes through, and that row
	/// names only the application the analytics service heard from first. An
	/// application handled a call if it published any event about it, or if
	/// the row names it.
	///
	/// **Counted in the database, by joins only.** Per application: the calls
	/// it published about, plus the calls its rows name, less those its rows
	/// name that it also published about (counted once already). A correlated
	/// `NOT EXISTS` says the same in one query, and on Oracle ADB it ran past
	/// 90 seconds over a month (rig, 2026-10-08): `v_events` is a view, and the
	/// subquery ran per call row.
	private Map<String, Long> callsPerHandler(EntityManager em, Filter f) {
		Map<String, Long> byApp = new HashMap<>();
		for (Object[] r : list(em, "SELECT e.application, COUNT(DISTINCT e.callId) FROM EventRow e, CallRow c"
				+ where("c", "c.startedAt", f, "e") + EVENTS_FROM + " AND c.callId = e.callId GROUP BY e.application", f, true)) {
			byApp.merge(label(r[0]), num(r[1]), Long::sum);
		}
		for (Object[] r : list(em, "SELECT c.application, COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f)
				+ " GROUP BY c.application", f, true)) {
			byApp.merge(label(r[0]), num(r[1]), Long::sum);
		}
		for (Object[] r : list(em, "SELECT c.application, COUNT(DISTINCT c.callId) FROM CallRow c, EventRow e"
				+ where("c", "c.startedAt", f, "e") + EVENTS_FROM + " AND c.callId = e.callId AND e.application = c.application"
				+ " GROUP BY c.application", f, true)) {
			byApp.merge(label(r[0]), -num(r[1]), Long::sum);
		}
		return byApp;
	}

	/// The applications that handled each call that started in the window, by
	/// call id, as [#callsPerHandler] defines handling. Per call, so for the
	/// detail reports only: the summaries count in the database.
	private Map<String, TreeSet<String>> participation(EntityManager em, Filter f) {
		Map<String, TreeSet<String>> appsByCall = new HashMap<>();
		for (Object[] r : list(em, "SELECT c.callId, c.application FROM CallRow c" + where("c", "c.startedAt", f), f,
				true)) {
			appsByCall.computeIfAbsent((String) r[0], k -> new TreeSet<>()).add(label(r[1]));
		}
		for (Object[] r : list(em, "SELECT DISTINCT e.callId, e.application FROM EventRow e, CallRow c"
				+ where("c", "c.startedAt", f, "e") + EVENTS_FROM + " AND c.callId = e.callId", f, true)) {
			appsByCall.computeIfAbsent((String) r[0], k -> new TreeSet<>()).add(label(r[1]));
		}
		return appsByCall;
	}

	/// Calls that started in the window and reached more than one application:
	/// an application other than the one the row names published about them.
	/// A join, not a correlated subquery, for the reason [#callsPerHandler] gives.
	private long multiApplicationCalls(EntityManager em, Filter f) {
		return single(em, "SELECT COUNT(DISTINCT c.callId) FROM CallRow c, EventRow e" + where("c", "c.startedAt", f, "e")
				+ EVENTS_FROM + " AND c.callId = e.callId AND e.application <> c.application", f, true);
	}

	private Table countBy(EntityManager em, Filter f, String path, String column) {
		List<Object[]> rows = list(em, "SELECT " + path + ", COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f)
				+ " GROUP BY " + path, f, true);
		Table t = new Table(column, "calls");
		rows.sort(byCountDesc(1));
		for (Object[] r : rows) {
			t.row(label(r[0]), num(r[1]));
		}
		return t;
	}

	/// The most calls up at once in each bucket of the window.
	///
	/// A sweep over start and end times: +1 at each start, −1 at each end, the
	/// running sum's peak per hour. Calls already up when the window opens start
	/// the count; sessions open longer than [#LEAK_MS] are leaks, not calls, and
	/// would otherwise hold the count up forever.
	private Table callsConcurrent(EntityManager em, Filter f) {
		Date since = f.since();
		List<long[]> deltas = upDeltas(em, f, since);
		Grain g = f.grain();
		Table t = new Table(g.column, "peak");
		long running = 0;
		int i = 0;
		for (String b : buckets(f)) {
			LocalDateTime start = g == Grain.DAY ? LocalDate.parse(b, DAY).atStartOfDay()
					: LocalDateTime.parse(b, MINUTE);
			long bucketEnd = (g == Grain.DAY ? start.plusDays(1) : start.plusMinutes(g.minutes)).atZone(f.zone)
					.toInstant().toEpochMilli();
			// The bucket starts with whatever was already up, then sees every change in it.
			long peak = running;
			for (; i < deltas.size() && deltas.get(i)[0] < bucketEnd; i++) {
				running += deltas.get(i)[1];
				peak = Math.max(peak, running);
			}
			t.row(b, peak);
		}
		return t;
	}

	/// Calls up right now: Vorpal-IDs some application still holds. A call row
	/// ends only when the last application on it lets go, so a call whose first
	/// application dropped out early (a proxy) still counts while a later one
	/// holds it. With it, the most up at once in the last hour and when.
	///
	/// As current as the analytics sink: a call counts once its session's
	/// start has crossed the bus and been written. The servlet caches this one
	/// for seconds, not minutes ([AnalyticsServlet#LIVE]).
	private Table callsNow(EntityManager em, Filter f) {
		Date since = new Date(f.now.getTime() - 3_600_000L);
		long running = 0, peak = 0, peakAt = since.getTime();
		for (long[] d : upDeltas(em, f, since)) {
			running += d[1];
			if (running > peak) {
				peak = running;
				peakAt = d[0];
			}
		}
		return new Table("now", "peak last hour", "peak at").row(running, peak,
				peak == 0 ? null : stamp(new Date(peakAt), f));
	}

	/// Calls per bucket of the window's [Grain], by how each ended, good to
	/// bad, in [#ENDINGS]' order.
	///
	/// Bucketed by when the call started. A call still up, or one no
	/// application reported an end for, is in no part.
	private Table callsByOutcome(EntityManager em, Filter f) {
		Map<String, long[]> byBucket = outcomeBuckets(em, f, "o.startedAt");
		Table t = new Table(endingColumns(f.grain().column));
		for (String b : buckets(f)) {
			t.row(endingRow(b, byBucket.getOrDefault(b, new long[ENDINGS.length])));
		}
		return t;
	}

	/// Calls by where the caller is, and how each ended, good to bad in
	/// [#ENDINGS]' order. Most calls first.
	///
	/// `area` is what the board's map places: a North American area code, or
	/// `+` and the first three digits of any other number. The framework
	/// records it as the call's `area` key where the call enters BLADE
	/// ([CallOrigin#AREA_KEY]); a call from before that, or one an application
	/// filed under a `caller` key of its own configuration, is placed from that
	/// key. The browser turns an area into a place, and this report never
	/// returns a caller's number, so a grant without content sees it. A call
	/// with neither key, or a caller no map can place, is in the row with no
	/// area. As [#callsByOutcome], calls that started in the window and ended.
	private Table callsByArea(EntityManager em, Filter f) {
		String ended = outcomesWhere(f);
		Map<String, long[]> byArea = new HashMap<>();
		long[] placed = new long[ENDINGS.length];
		// Calls with an area key, counted in the database.
		for (Object[] r : list(em, "SELECT k.keyValue, o.outcome, COUNT(DISTINCT o.callId) FROM KeyRow k, OutcomeRow o"
				+ ended + " AND k.callId = o.callId AND k.keyName = 'area' GROUP BY k.keyValue, o.outcome", f, true)) {
			int at = Arrays.asList(ENDINGS).indexOf(r[1]);
			if (at >= 0) {
				byArea.computeIfAbsent((String) r[0], k -> new long[ENDINGS.length])[at] += num(r[2]);
				placed[at] += num(r[2]);
			}
		}
		// Calls from before the area key, placed from their caller here: the
		// number has to be read, which SQL cannot do the same way on every database.
		Map<String, Object[]> byCaller = new HashMap<>();
		for (Object[] r : list(em, "SELECT DISTINCT o.callId, k.keyValue, o.outcome FROM KeyRow k, OutcomeRow o"
				+ ended + " AND k.callId = o.callId AND k.keyName = 'caller' AND NOT EXISTS (SELECT a FROM KeyRow a"
				+ " WHERE a.callId = o.callId AND a.keyName = 'area')", f, true)) {
			String area = area((String) r[1]);
			if (area != null) {
				byCaller.putIfAbsent((String) r[0], new Object[] { area, r[2] });
			}
		}
		for (Object[] v : byCaller.values()) {
			int at = Arrays.asList(ENDINGS).indexOf(v[1]);
			if (at >= 0) {
				byArea.computeIfAbsent((String) v[0], k -> new long[ENDINGS.length])[at]++;
				placed[at]++;
			}
		}
		// Every other call that ended: the row with no area.
		long[] all = outcomeTotals(em, f);
		long[] none = new long[ENDINGS.length];
		boolean any = false;
		for (int i = 0; i < ENDINGS.length; i++) {
			none[i] = Math.max(0, all[i] - placed[i]);
			any |= none[i] > 0;
		}
		if (any) {
			byArea.put("", none);
		}
		List<Map.Entry<String, long[]>> rows = new ArrayList<>(byArea.entrySet());
		rows.sort(Comparator.comparing((Map.Entry<String, long[]> e) -> -Arrays.stream(e.getValue()).sum())
				.thenComparing(Map.Entry::getKey));
		Table t = new Table(endingColumns("area"));
		for (Map.Entry<String, long[]> e : rows) {
			t.row(endingRow(e.getKey().isEmpty() ? null : e.getKey(), e.getValue()));
		}
		return t;
	}

	/// The number in a `sip:`, `sips:` or `tel:` address: an optional `+`,
	/// then the digits up to the host or a parameter.
	private static final Pattern CALLER = Pattern.compile("^(?:sips?|tel):(\\+?[0-9]+)(?:[@;]|$)",
			Pattern.CASE_INSENSITIVE);

	/// The area of a caller's address, as [CallOrigin#area] finds it in the
	/// address's number; null for an address with none (an extension, an
	/// anonymous caller).
	static String area(String caller) {
		Matcher m = caller == null ? null : CALLER.matcher(caller.trim());
		return m != null && m.find() ? CallOrigin.area(m.group(1)) : null;
	}

	/// Calls per address their first INVITE came from ([CallOrigin#ORIGIN_KEY]),
	/// started at or after `from`: `origin`, `calls`, `last call` (a [Date]).
	/// The network map matches each address to an inbound site and says when
	/// that site last sent a call.
	public Table origins(Filter f, Date from) {
		EntityManager em = factory.createEntityManager();
		try {
			TypedQuery<Object[]> q = em.createQuery("SELECT k.keyValue, COUNT(c.callId), MAX(c.startedAt)"
					+ " FROM KeyRow k, CallRow c" + where("c", null, f) + " AND k.callId = c.callId"
					+ " AND k.keyName = 'origin' AND c.startedAt >= :from GROUP BY k.keyValue", Object[].class);
			bind(q, f, false);
			q.setParameter("from", from);
			Table t = new Table("origin", "calls", "last call");
			for (Object[] r : q.getResultList()) {
				t.row(r[0], ((Number) r[1]).longValue(), instant(r[2]));
			}
			return t;
		} finally {
			em.close();
		}
	}

	/// Legs servers refused at or after `from` (`branchFailed`), by where they
	/// were sent, who answered and how: `destination`, `responder`, `status`,
	/// `not sent` (the INVITE never left: no connection), `calls`, `last` (a
	/// [Date]), `retry after` (the longest asked), `reason` (the reason phrases
	/// the server wrote, most frequent first, or null). Every final response of
	/// 400 or above; [SipStatus] says what each code means, and the reason
	/// phrase what the server said, which for a 503 is often the cause: an
	/// overloaded OCCAS writes a different phrase from a draining BLADE engine.
	public Table failures(Filter f, Date from) {
		EntityManager em = factory.createEntityManager();
		try {
			TypedQuery<Object[]> q = em.createQuery("SELECT r.destination, r.responder, r.status, r.reason,"
					+ " COUNT(r.eventId), MAX(r.occurredAt), MAX(r.retryAfter) FROM RoutingRow r" + where("r", null, f)
					+ " AND r.eventType = 'branchFailed' AND r.status >= 400 AND r.occurredAt >= :from"
					+ " GROUP BY r.destination, r.responder, r.status, r.reason", Object[].class);
			bind(q, f, false);
			q.setParameter("from", from);
			Map<List<Object>, Object[]> merged = new LinkedHashMap<>();
			for (Object[] r : q.getResultList()) {
				boolean notSent = r[3] != null && ((String) r[3]).startsWith(Legs.NOT_SENT);
				List<Object> key = Arrays.asList(r[0], r[1], r[2] == null ? null : ((Number) r[2]).longValue(), notSent);
				Object[] m = merged.computeIfAbsent(key, k -> new Object[] { 0L, null, null, new LinkedHashMap<String, Long>() });
				m[0] = (Long) m[0] + ((Number) r[4]).longValue();
				if (r[3] != null && !notSent && !((String) r[3]).isBlank()) {
					@SuppressWarnings("unchecked")
					Map<String, Long> reasons = (Map<String, Long>) m[3];
					reasons.merge(((String) r[3]).trim(), ((Number) r[4]).longValue(), Long::sum);
				}
				Date last = instant(r[5]);
				if (m[1] == null || last != null && last.after((Date) m[1])) {
					m[1] = last;
				}
				if (r[6] != null && (m[2] == null || ((Number) r[6]).longValue() > (Long) m[2])) {
					m[2] = ((Number) r[6]).longValue();
				}
			}
			Table t = new Table("destination", "responder", "status", "not sent", "calls", "last", "retry after", "reason");
			merged.forEach((k, m) -> {
				@SuppressWarnings("unchecked")
				Map<String, Long> reasons = (Map<String, Long>) m[3];
				String reason = reasons.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
						.map(Map.Entry::getKey).reduce((a, b) -> a + ", " + b).orElse(null);
				t.row(k.get(0), k.get(1), k.get(2), k.get(3), m[0], m[1], m[2], reason);
			});
			return t;
		} finally {
			em.close();
		}
	}

	/// +1 at each call's start and −1 at each end, for every call up at some
	/// point from `since` to now, in time order. A call already up at `since`
	/// starts there; a session open longer than [#LEAK_MS] is a leak, not a
	/// call, and is left out, or it would hold every count up forever.
	private List<long[]> upDeltas(EntityManager em, Filter f, Date since) {
		TypedQuery<Object[]> q = em.createQuery("SELECT c.startedAt, c.endedAt FROM CallRow c" + where("c", null, f)
				+ " AND c.startedAt <= :now AND (c.endedAt IS NULL OR c.endedAt >= :since)", Object[].class);
		bind(q, f, false);
		q.setParameter("since", since);
		q.setParameter("now", f.now);
		List<long[]> deltas = new ArrayList<>();
		for (Object[] r : q.getResultList()) {
			long start = instant(r[0]).getTime();
			Date end = instant(r[1]);
			if (end == null && f.now.getTime() - start > f.leakMs) {
				continue;
			}
			deltas.add(new long[] { Math.max(start, since.getTime()), 1 });
			if (end != null) {
				deltas.add(new long[] { end.getTime(), -1 });
			}
		}
		// Ends before starts at the same instant: a call that ends as another
		// begins was not up alongside it.
		deltas.sort(Comparator.<long[]>comparingLong(d -> d[0]).thenComparingLong(d -> d[1]));
		return deltas;
	}

	/// The domains the data holds, for the domain selectors. Ignores the domain
	/// filter (it would only ever return itself).
	private Table callsDomains(EntityManager em, Filter f) {
		Filter all = f.allDomains();
		List<Object[]> rows = list(em, "SELECT c.clusterName, COUNT(c) FROM CallRow c" + where("c", "c.startedAt", all)
				+ " GROUP BY c.clusterName", all, true);
		rows.sort(byCountDesc(1));
		Table t = new Table("domain", "calls");
		for (Object[] r : rows) {
			t.row(label(r[0]), num(r[1]));
		}
		return t;
	}

	// ── duration ─────────────────────────────────────────────────────────────

	private Table durationSummary(EntityManager em, Filter f) {
		List<Double> all = new ArrayList<>();
		for (Object[] r : durations(em, f)) {
			all.add((Double) r[1]);
		}
		Collections.sort(all);
		Double avg = all.isEmpty() ? null : round(all.stream().mapToDouble(Double::doubleValue).average().getAsDouble());
		Double max = all.isEmpty() ? null : round(all.get(all.size() - 1));
		return new Table("average", "median", "longest").row(avg, median(all), max);
	}

	/// The lengths a call is counted in, shortest first, and the end of each
	/// in seconds: the `duration.bands` report's rows and what [Filter#length]
	/// narrows to.
	static final String[] LENGTHS = { "under 15 s", "15-30 s", "30-60 s", "1-3 min", "3-10 min", "10 min +" };
	private static final double[] LENGTH_ENDS = { 15, 30, 60, 180, 600, Double.MAX_VALUE };

	/// The band of [#LENGTHS] a call of `seconds` falls in.
	static int lengthBand(double seconds) {
		int i = 0;
		while (seconds >= LENGTH_ENDS[i]) {
			i++;
		}
		return i;
	}

	private Table durationBands(EntityManager em, Filter chosen) {
		// follows the board's choices, never its own length
		Filter f = chosen.forLength(null);
		String[] names = LENGTHS;
		long[] counts = new long[names.length];
		Set<String> only = narrowed(em, f);
		for (Object[] r : only == null ? durations(em, f)
				: list(em, "SELECT c.callId, c.durationSeconds FROM CallRow c" + where("c", "c.startedAt", f)
						+ " AND c.durationSeconds IS NOT NULL", f, true)) {
			if (only != null && !only.contains((String) r[0])) {
				continue;
			}
			counts[lengthBand((Double) r[1])]++;
		}
		Table t = new Table("length", "calls");
		for (int i = 0; i < names.length; i++) {
			t.row(names[i], counts[i]);
		}
		return t;
	}

	private Table durationDaily(EntityManager em, Filter f) {
		// Sums and counts, not AVG: an average of quarter-hour averages is not
		// the day's average.
		Map<String, double[]> byDay = new TreeMap<>();
		for (Map.Entry<Instant, Object[]> e : quarters(em, "c.startedAt", "SUM(c.durationSeconds), COUNT(c)",
				"CallRow c", where("c", "c.startedAt", f) + " AND c.durationSeconds IS NOT NULL", f, true).entrySet()) {
			double[] a = byDay.computeIfAbsent(day(e.getKey(), f), k -> new double[2]);
			a[0] += ((Number) e.getValue()[0]).doubleValue();
			a[1] += num(e.getValue()[1]);
		}
		Table t = new Table("day", "average");
		for (String day : fillDays(new TreeMap<String, Long>(), f).keySet()) {
			double[] a = byDay.get(day);
			t.row(day, (a == null || a[1] == 0) ? null : round(a[0] / a[1]));
		}
		return t;
	}

	/// Calls, median, average and longest per application, most calls first.
	/// The median is why this is computed here: JPQL has none.
	private Table durationByApplication(EntityManager em, Filter f) {
		Map<String, Long> calls = new HashMap<>();
		for (Object[] r : list(em, "SELECT c.application, COUNT(c) FROM CallRow c" + where("c", "c.startedAt", f)
				+ " GROUP BY c.application", f, true)) {
			calls.put(label(r[0]), num(r[1]));
		}
		Map<String, List<Double>> byApp = new HashMap<>();
		for (Object[] r : durations(em, f)) {
			byApp.computeIfAbsent(label(r[0]), k -> new ArrayList<>()).add((Double) r[1]);
		}
		List<String> apps = new ArrayList<>(calls.keySet());
		apps.sort(Comparator.comparing((String a) -> -calls.get(a)).thenComparing(a -> a));
		Table t = new Table("application", "calls", "median", "average", "longest");
		for (String app : apps) {
			List<Double> d = byApp.getOrDefault(app, Collections.emptyList());
			Collections.sort(d);
			Double avg = d.isEmpty() ? null : round(d.stream().mapToDouble(Double::doubleValue).average().getAsDouble());
			t.row(app, calls.get(app), median(d), avg, d.isEmpty() ? null : round(d.get(d.size() - 1)));
		}
		return t;
	}

	/// (application, duration) for every ended call in the window, sorted, so a
	/// median is the middle element.
	private List<Object[]> durations(EntityManager em, Filter f) {
		return list(em, "SELECT c.application, c.durationSeconds FROM CallRow c" + where("c", "c.startedAt", f)
				+ " AND c.durationSeconds IS NOT NULL ORDER BY c.durationSeconds", f, true);
	}

	// ── outcomes ─────────────────────────────────────────────────────────────

	/// Over the applications that report answering: a conference bridge's
	/// calls would otherwise count as started and never answered.
	private Table outcomesSummary(EntityManager em, Filter f) {
		Table t = new Table("started", "answered", "completed", "lost");
		List<String> answering = answering(em, f);
		if (answering.isEmpty()) {
			return t.row(0L, 0L, 0L, 0L);
		}
		// A call answered, completed or lost started, whether or not its
		// application published a start: some publish only connected. Without
		// them, answered outran started ("492% of 393 started").
		List<String> started = new ArrayList<>(STARTED);
		started.addAll(ANSWERED);
		started.addAll(COMPLETED);
		started.addAll(LOST);
		return t.row(distinctCalls(em, f, started, answering), distinctCalls(em, f, ANSWERED, answering),
				distinctCalls(em, f, COMPLETED, answering), distinctCalls(em, f, LOST, answering));
	}

	/// The applications that published an answer in the window.
	private List<String> answering(EntityManager em, Filter f) {
		return new ArrayList<>(callsPerApplication(em, f, ANSWERED).keySet());
	}

	/// How calls ended, in [#ENDINGS]' order. Every application counts; each
	/// call once.
	private Table outcomesEnded(EntityManager em, Filter f) {
		long[] n = outcomeTotals(em, f);
		Table t = new Table("outcome", "calls");
		for (int i = 0; i < ENDINGS.length; i++) {
			t.row(ENDINGS[i], n[i]);
		}
		return t;
	}

	/// What is usual for this window: each outcome's share of the calls that
	/// ended in the same window one, two, three and four weeks back (same
	/// weekday, same hours), added up. "Failed 11%" means little without
	/// "usually 2%". Only for a window of a week or less: four weeks of a
	/// month's window would read four months of rows. Null shares when those
	/// weeks had no calls. Raw rows today; the hourly rollups of TODO 14 will
	/// make it cheap at a large call center's volume.
	private Table outcomesUsual(EntityManager em, Filter f) {
		Table t = new Table("outcome", "usual %", "calls");
		long from = f.since().getTime(), until = f.now.getTime();
		if (until - from > 7 * 86_400_000L + 60_000L) {
			return t;
		}
		long[] n = new long[ENDINGS.length];
		long total = 0;
		for (int week = 1; week <= 4; week++) {
			long back = week * 7 * 86_400_000L;
			long[] w = outcomeTotals(em, f.window(new Date(from - back), new Date(until - back)));
			for (int i = 0; i < ENDINGS.length; i++) {
				n[i] += w[i];
				total += w[i];
			}
		}
		for (int i = 0; i < ENDINGS.length; i++) {
			t.row(ENDINGS[i], total == 0 ? null : round(100.0 * n[i] / total), n[i]);
		}
		return t;
	}

	/// Calls per bucket of the window's [Grain] by how each ended, each call
	/// once, in the bucket it ended in.
	private Table outcomesDaily(EntityManager em, Filter f) {
		Map<String, long[]> byBucket = outcomeBuckets(em, f, "o.endedAt");
		Table t = new Table(endingColumns(f.grain().column));
		for (String b : buckets(f)) {
			t.row(endingRow(b, byBucket.getOrDefault(b, new long[ENDINGS.length])));
		}
		return t;
	}

	/// The outcome names, good to bad: the order of every outcome report's
	/// columns.
	///
	/// - `completed`: answered, then hung up.
	/// - `abandoned`: the caller hung up before an answer.
	/// - `declined`: the callee refused: busy, unavailable, not found, no answer.
	/// - `failed`: the call could not be put through: nothing answered the
	///   INVITE (the container's own 408 or 503, an INVITE never sent), a server
	///   error (5xx), or a refusal on credentials (401, 403, 407).
	/// - `dropped`: signaling a bug stopped relaying: the call expired with its
	///   legs out of step, or the caller gave up on an answer that never reached
	///   them.
	static final String[] ENDINGS = { "completed", "abandoned", "declined", "failed", "dropped" };
	static final int COMPLETED_AT = 0, ABANDONED_AT = 1, DECLINED_AT = 2, FAILED_AT = 3, DROPPED_AT = 4;

	/// A first column, then one per outcome.
	private static String[] endingColumns(String first) {
		String[] c = new String[ENDINGS.length + 1];
		c[0] = first;
		System.arraycopy(ENDINGS, 0, c, 1, ENDINGS.length);
		return c;
	}

	private static Object[] endingRow(Object first, long[] n) {
		Object[] r = new Object[n.length + 1];
		r[0] = first;
		for (int i = 0; i < n.length; i++) {
			r[i + 1] = n[i];
		}
		return r;
	}

	/// [#where] over the calls that ended ([OutcomeRow], alias `o`), by when
	/// each started, with a chosen server narrowing through the calls it
	/// handled. The rules that make a call completed, abandoned, declined,
	/// failed or dropped are the `v_call_ends` and `v_call_outcome` views', in
	/// `<Dialect>-analytics-views.sql`: the database judges every call, so a
	/// report reads counts, never calls.
	///
	/// **One outcome per call.** A call through two applications reports its
	/// end from each, and not always the same end: the caller hangs up on a
	/// call one leg had answered. Dropped wins, since any application that lost
	/// a call's signaling broke it for the caller; then completed, so a call
	/// answered somewhere reads as completed; then abandoned, then failed, then
	/// declined.
	///
	/// **By start, not by end.** The view groups each call's ends by the
	/// call's start, so the range filters inside it and the database reads
	/// only the range's calls. A call that started before the range and ended
	/// in it is not counted; one still up has no outcome yet.
	private static String outcomesWhere(Filter f) {
		return where("o", "o.startedAt", f)
				+ (f.server == null ? "" : " AND o.callId IN (SELECT sv.callId FROM CallRow sv WHERE sv.server IN :server)");
	}

	/// Calls by how each ended, in [#ENDINGS]' order, counted in the database.
	private long[] outcomeTotals(EntityManager em, Filter f) {
		long[] n = new long[ENDINGS.length];
		for (Object[] r : list(em, "SELECT o.outcome, COUNT(o) FROM OutcomeRow o" + outcomesWhere(f)
				+ " GROUP BY o.outcome", f, true)) {
			int at = Arrays.asList(ENDINGS).indexOf(r[0]);
			if (at >= 0) {
				n[at] += num(r[1]);
			}
		}
		return n;
	}

	/// Calls by how each ended, per bucket of the window's [Grain], each in the
	/// bucket `timePath` (on `o`) falls in. Grouped by UTC quarter-hour in the
	/// database ([#quarters] says why quarters); a window of two hours or less
	/// is in minutes, so its few calls are read and bucketed here.
	private Map<String, long[]> outcomeBuckets(EntityManager em, Filter f, String timePath) {
		Map<String, long[]> out = new HashMap<>();
		if (f.grain() == Grain.MINUTE) {
			for (Object[] r : list(em, "SELECT " + timePath + ", o.outcome FROM OutcomeRow o" + outcomesWhere(f), f, true)) {
				int at = Arrays.asList(ENDINGS).indexOf(r[1]);
				if (at >= 0) {
					out.computeIfAbsent(bucket(instant(r[0]).toInstant(), f), k -> new long[ENDINGS.length])[at]++;
				}
			}
			return out;
		}
		String parts = "EXTRACT(YEAR FROM " + timePath + "), EXTRACT(MONTH FROM " + timePath + "), EXTRACT(DAY FROM "
				+ timePath + "), EXTRACT(HOUR FROM " + timePath + "), FUNCTION('FLOOR', EXTRACT(MINUTE FROM "
				+ timePath + ") / 15)";
		for (Object[] r : list(em, "SELECT " + parts + ", o.outcome, COUNT(o) FROM OutcomeRow o" + outcomesWhere(f)
				+ " GROUP BY " + parts + ", o.outcome", f, true)) {
			int at = Arrays.asList(ENDINGS).indexOf(r[5]);
			if (at >= 0) {
				Instant start = LocalDateTime.of((int) num(r[0]), (int) num(r[1]), (int) num(r[2]), (int) num(r[3]),
						(int) num(r[4]) * 15).toInstant(ZoneOffset.UTC);
				out.computeIfAbsent(bucket(start, f), k -> new long[ENDINGS.length])[at] += num(r[6]);
			}
		}
		return out;
	}

	/// Calls per application by how each ended, in [#ENDINGS]' order, most
	/// first. A call through two applications counts for each that reported its
	/// end, each by its own end: one application's refusal of a call another
	/// completed still counts as that application's refusal.
	private Table outcomesByApplication(EntityManager em, Filter f) {
		// Each application's own ends: one that refused a call another
		// completed counts here as that application's refusal.
		Map<String, long[]> counts = new HashMap<>();
		for (Object[] r : list(em, "SELECT e.application, e.outcome, COUNT(DISTINCT e.callId) FROM EndRow e"
				+ where("e", "e.startedAt", f)
				+ (f.server == null ? "" : " AND e.callId IN (SELECT sv.callId FROM CallRow sv WHERE sv.server IN :server)")
				+ " GROUP BY e.application, e.outcome", f, true)) {
			int at = Arrays.asList(ENDINGS).indexOf(r[1]);
			if (at >= 0) {
				counts.computeIfAbsent(label(r[0]), k -> new long[ENDINGS.length])[at] += num(r[2]);
			}
		}
		List<String> apps = new ArrayList<>(counts.keySet());
		apps.sort(Comparator.comparing((String a) -> -Arrays.stream(counts.get(a)).sum()).thenComparing(a -> a));
		Table t = new Table(endingColumns("application"));
		for (String app : apps) {
			t.row(endingRow(app, counts.get(app)));
		}
		return t;
	}

	/// Distinct calls with any of `types`, by `applications`.
	private long distinctCalls(EntityManager em, Filter f, List<String> types, List<String> applications) {
		TypedQuery<Long> q = em.createQuery("SELECT COUNT(DISTINCT e.callId) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND LOWER(e.eventType) IN :types AND e.application IN :apps",
				Long.class);
		bind(q, f, true);
		q.setParameter("types", types);
		q.setParameter("apps", applications);
		Long n = q.getSingleResult();
		return n == null ? 0 : n;
	}

	private Map<String, Long> callsPerApplication(EntityManager em, Filter f, List<String> types) {
		TypedQuery<Object[]> q = em.createQuery("SELECT e.application, COUNT(DISTINCT e.callId) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND LOWER(e.eventType) IN :types GROUP BY e.application",
				Object[].class);
		bind(q, f, true);
		q.setParameter("types", types);
		Map<String, Long> m = new HashMap<>();
		for (Object[] r : q.getResultList()) {
			m.merge(label(r[0]), num(r[1]), Long::sum);
		}
		return m;
	}

	/// Calls per day with an event of these types, each counted once, on the
	/// day of its first such event.
	///
	/// **Per call, not per quarter-hour.** A distinct count cannot be summed
	/// from smaller buckets: two applications' events for one call either side
	/// of a quarter-hour would count it twice. So the database returns each
	/// call's first matching instant, and the day is cut here.
	private Map<String, Long> callsPerDay(EntityManager em, Filter f, List<String> types, List<String> applications) {
		Map<String, Long> byDay = new TreeMap<>();
		if (applications.isEmpty()) {
			return byDay;
		}
		TypedQuery<Object[]> q = em.createQuery("SELECT e.callId, MIN(e.occurredAt) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND e.callId IS NOT NULL AND LOWER(e.eventType) IN :types"
				+ " AND e.application IN :apps GROUP BY e.callId", Object[].class);
		bind(q, f, true);
		q.setParameter("types", types);
		q.setParameter("apps", applications);
		for (Object[] r : q.getResultList()) {
			byDay.merge(day(instant(r[1]).toInstant(), f), 1L, Long::sum);
		}
		return byDay;
	}

	// ── sessions ─────────────────────────────────────────────────────────────

	/// Sessions never closed, whenever they started: a leak is a leak however
	/// old, so these ignore the window (the sample and domain filters still apply).
	private Table sessionsSummary(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery(
				"SELECT COUNT(c), MIN(c.startedAt) FROM CallRow c" + where("c", null, f) + " AND c.endedAt IS NULL",
				Object[].class);
		bind(q, f, false);
		Object[] r = q.getSingleResult();
		return new Table("open", "oldest").row(num(r[0]), stamp(r[1], f));
	}

	private Table sessionsOpen(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT c.vorpalId, c.application, c.server, c.startedAt FROM CallRow c"
				+ where("c", null, f) + " AND c.endedAt IS NULL ORDER BY c.startedAt DESC", Object[].class);
		bind(q, f, false);
		q.setMaxResults(500);
		Table t = new Table("vorpal id", "application", "engine", "started");
		for (Object[] r : q.getResultList()) {
			t.row(label(r[0]), label(r[1]), label(r[2]), stamp(r[3], f));
		}
		return t;
	}

	/// Open sessions per application and engine, against the calls each handled
	/// in the window, most open first.
	private Table sessionsByApplication(EntityManager em, Filter f) {
		Map<String, Long> open = new HashMap<>();
		for (Object[] r : list(em, "SELECT c.application, c.server, COUNT(c) FROM CallRow c" + where("c", null, f)
				+ " AND c.endedAt IS NULL GROUP BY c.application, c.server", f, false)) {
			open.put(label(r[0]) + '\u0000' + label(r[1]), num(r[2]));
		}
		Map<String, Long> calls = new HashMap<>();
		for (Object[] r : list(em, "SELECT c.application, c.server, COUNT(c) FROM CallRow c"
				+ where("c", "c.startedAt", f) + " GROUP BY c.application, c.server", f, true)) {
			calls.put(label(r[0]) + '\u0000' + label(r[1]), num(r[2]));
		}
		List<String> keys = new ArrayList<>(open.keySet());
		keys.sort(Comparator.comparing((String k) -> -open.get(k)).thenComparing(k -> k));
		Table t = new Table("application", "engine", "open", "calls in window");
		for (String k : keys) {
			String[] p = k.split("\u0000", 2);
			t.row(p[0], p[1], open.get(k), calls.getOrDefault(k, 0L));
		}
		return t;
	}

	// ── platform ─────────────────────────────────────────────────────────────

	private Table platformSummary(EntityManager em, Filter f) {
		Map<String, Long> n = new HashMap<>();
		for (Object[] r : list(em, "SELECT e.eventType, COUNT(e) FROM EventRow e" + where("e", "e.occurredAt", f)
				+ " AND e.eventType IN ('start', 'stop') GROUP BY e.eventType", f, true)) {
			n.put((String) r[0], num(r[1]));
		}
		return new Table("starts", "stops").row(n.getOrDefault("start", 0L), n.getOrDefault("stop", 0L));
	}

	private Table platformDaily(EntityManager em, Filter f) {
		Map<String, Long> starts = dayCounts(em, "e.occurredAt", "COUNT(e)", "EventRow e", "e", f, null,
				" AND e.eventType = 'start'");
		Table t = new Table("day", "starts");
		for (Map.Entry<String, Long> e : fillDays(starts, f).entrySet()) {
			t.row(e.getKey(), e.getValue());
		}
		return t;
	}

	private Table platformByApplication(EntityManager em, Filter f) {
		Map<String, long[]> byApp = new HashMap<>();
		for (Object[] r : list(em, "SELECT e.application, e.eventType, COUNT(e) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND e.eventType IN ('start', 'stop') GROUP BY e.application, "
				+ "e.eventType", f, true)) {
			long[] ss = byApp.computeIfAbsent(label(r[0]), k -> new long[2]);
			ss["start".equals(r[1]) ? 0 : 1] += num(r[2]);
		}
		List<String> apps = new ArrayList<>(byApp.keySet());
		apps.sort(Comparator.comparing((String a) -> -byApp.get(a)[0]).thenComparing(a -> a));
		Table t = new Table("application", "starts", "stops");
		for (String app : apps) {
			t.row(app, byApp.get(app)[0], byApp.get(app)[1]);
		}
		return t;
	}

	private Table platformVersions(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT c.application, c.applicationVersion, c.server, COUNT(c) FROM CallRow c"
				+ where("c", "c.startedAt", f) + " GROUP BY c.application, c.applicationVersion, c.server", f, true);
		rows.sort(byCountDesc(3));
		Table t = new Table("application", "version", "engine", "calls");
		for (Object[] r : rows) {
			t.row(label(r[0]), label(r[1]), label(r[2]), num(r[3]));
		}
		return t;
	}

	// ── events ───────────────────────────────────────────────────────────────

	/// The per-minute samples are events too, but they have pages of their own
	/// and, at a few a minute from every server, would bury the facts these
	/// reports are about.
	private static final String NOT_SAMPLES = " AND e.eventType NOT IN ('applicationSampled', 'serverSampled')";

	private Table eventsSummary(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT COUNT(e), COUNT(DISTINCT e.eventType) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + NOT_SAMPLES, Object[].class);
		bind(q, f, true);
		Object[] r = q.getSingleResult();
		return new Table("events", "types").row(num(r[0]), num(r[1]));
	}

	private Table eventsDaily(EntityManager em, Filter f) {
		Table t = new Table("day", "events");
		for (Map.Entry<String, Long> e : fillDays(dayCounts(em, "e.occurredAt", "COUNT(e)", "EventRow e", "e", f, null,
				NOT_SAMPLES), f).entrySet()) {
			t.row(e.getKey(), e.getValue());
		}
		return t;
	}

	private Table eventsByType(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT e.eventType, COUNT(e) FROM EventRow e" + where("e", "e.occurredAt", f)
				+ NOT_SAMPLES + " GROUP BY e.eventType", f, true);
		rows.sort(byCountDesc(1));
		Table t = new Table("type", "events");
		for (Object[] r : rows) {
			t.row(label(r[0]), num(r[1]));
		}
		return t;
	}

	private Table eventsByTypeApplication(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT e.eventType, e.application, COUNT(e) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + NOT_SAMPLES + " GROUP BY e.eventType, e.application", f, true);
		rows.sort(byCountDesc(2));
		Table t = new Table("type", "application", "events");
		for (Object[] r : rows) {
			t.row(label(r[0]), label(r[1]), num(r[2]));
		}
		return t;
	}

	// ── risk ─────────────────────────────────────────────────────────────────

	private Table riskSummary(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT COUNT(DISTINCT r.callId), COUNT(r), AVG(r.riskScore) "
				+ "FROM RiskRow r" + where("r", "r.assessedAt", f), Object[].class);
		bind(q, f, true);
		Object[] r = q.getSingleResult();
		long flagged = single(em, "SELECT COUNT(DISTINCT r.callId) FROM RiskRow r" + where("r", "r.assessedAt", f)
				+ " AND r.eventType = 'callRiskFlagged'", f, true);
		return new Table("calls assessed", "assessments", "calls flagged", "average score").row(num(r[0]), num(r[1]),
				flagged, r[2] == null ? null : round(((Number) r[2]).doubleValue()));
	}

	/// Calls assessed and calls flagged per day, each on the day of its first
	/// such assessment. Calls, not assessments: a call is assessed every few
	/// seconds while it lasts, so a count of assessments measures talk time.
	/// Calls assessed and flagged per bucket of the window's [Grain], each on
	/// its first assessment; narrowed to [#narrowed] calls when the viewer
	/// chose an outcome or an application.
	private Table riskDaily(EntityManager em, Filter f) {
		Set<String> calls = narrowed(em, f);
		Map<String, Long> assessed = riskCallsPerBucket(em, f, "", calls);
		Map<String, Long> flagged = riskCallsPerBucket(em, f, " AND r.eventType = 'callRiskFlagged'", calls);
		Table t = new Table(f.grain().column, "calls assessed", "calls flagged");
		for (String b : buckets(f)) {
			t.row(b, assessed.getOrDefault(b, 0L), flagged.getOrDefault(b, 0L));
		}
		return t;
	}

	private Map<String, Long> riskCallsPerBucket(EntityManager em, Filter f, String and, Set<String> calls) {
		Map<String, Long> byBucket = new TreeMap<>();
		for (Object[] r : list(em, "SELECT r.callId, MIN(r.assessedAt) FROM RiskRow r" + where("r", "r.assessedAt", f)
				+ " AND r.callId IS NOT NULL" + and + " GROUP BY r.callId", f, true)) {
			if (calls == null || calls.contains((String) r[0])) {
				byBucket.merge(bucket(instant(r[1]).toInstant(), f), 1L, Long::sum);
			}
		}
		return byBucket;
	}

	private Table riskByBand(EntityManager em, Filter f) {
		Map<String, Long> n = new HashMap<>();
		for (Object[] r : list(em, "SELECT r.riskBand, COUNT(r) FROM RiskRow r" + where("r", "r.assessedAt", f)
				+ " GROUP BY r.riskBand", f, true)) {
			n.merge(label(r[0]), num(r[1]), Long::sum);
		}
		return bandOrdered(n, "band", "assessments");
	}

	private Table riskByTrigger(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT r.triggerSignal, COUNT(r) FROM RiskRow r"
				+ where("r", "r.assessedAt", f) + " GROUP BY r.triggerSignal", f, true);
		rows.sort(byCountDesc(1));
		Table t = new Table("signal", "assessments");
		for (Object[] r : rows) {
			t.row(label(r[0]), num(r[1]));
		}
		return t;
	}

	/// Per band: how many log-odds each signal added on average, then each
	/// signal's raw reading. Worst band first.
	private Table riskSignals(EntityManager em, Filter f) {
		Map<String, Object[]> byBand = new HashMap<>();
		for (Object[] r : list(em, "SELECT r.riskBand, AVG(r.contributionAcoustic), AVG(r.contributionSignaling), "
				+ "AVG(r.contributionProvenance), AVG(r.contributionBehavior), AVG(r.signalAcoustic), "
				+ "AVG(r.signalSignaling), AVG(r.signalProvenance), AVG(r.signalBehavior) FROM RiskRow r"
				+ where("r", "r.assessedAt", f) + " GROUP BY r.riskBand", f, true)) {
			byBand.put(label(r[0]), r);
		}
		Table t = new Table("band", "acoustic contribution", "signaling contribution", "provenance contribution",
				"behavior contribution", "acoustic signal", "signaling signal", "provenance signal", "behavior signal");
		for (String band : bandsIn(byBand.keySet())) {
			Object[] r = byBand.get(band);
			Object[] row = new Object[9];
			row[0] = band;
			for (int i = 1; i < 9; i++) {
				row[i] = r[i] == null ? null : round(((Number) r[i]).doubleValue());
			}
			t.row(row);
		}
		return t;
	}

	private Table highriskByBand(EntityManager em, Filter f) {
		Map<String, Long> n = new HashMap<>();
		Set<String> only = narrowed(em, f);
		if (only == null) {
			for (Object[] r : list(em, "SELECT s.peakRiskBand, COUNT(s) FROM RiskCallRow s"
					+ where("s", "s.lastAssessedAt", f) + " GROUP BY s.peakRiskBand", f, true)) {
				n.merge(label(r[0]), num(r[1]), Long::sum);
			}
		} else {
			for (Object[] r : list(em, "SELECT s.peakRiskBand, s.callId FROM RiskCallRow s"
					+ where("s", "s.lastAssessedAt", f), f, true)) {
				if (only.contains((String) r[1])) {
					n.merge(label(r[0]), 1L, Long::sum);
				}
			}
		}
		return bandOrdered(n, "worst band", "calls");
	}

	/// Calls that reached WATCH or SUSPECT, worst band first, then highest score.
	private Table highriskCalls(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT s.peakRiskBand, s.callId, s.firstAssessedAt, "
				+ "s.peakRiskScore, s.assessments FROM RiskCallRow s" + where("s", "s.lastAssessedAt", f)
				+ " AND s.peakRiskBand IN ('SUSPECT', 'WATCH') ORDER BY s.peakBandRank DESC, s.peakRiskScore DESC",
				Object[].class);
		bind(q, f, true);
		Set<String> only = narrowed(em, f);
		if (only == null) {
			q.setMaxResults(500);
		}
		List<Object[]> kept = new ArrayList<>();
		for (Object[] r : q.getResultList()) {
			if (only != null && (!only.contains((String) r[1]) || kept.size() >= 500)) {
				continue;
			}
			kept.add(r);
		}
		Map<String, String> vorpal = vorpalIds(em, kept.stream().map(r -> (String) r[1]).filter(Objects::nonNull)
				.collect(Collectors.toList()));
		Table t = new Table("worst band", "call", "first assessed", "peak score", "assessments");
		for (Object[] r : kept) {
			t.row(label(r[0]), label(vorpal.get(r[1])), stamp(r[2], f),
					r[3] == null ? null : round(((Number) r[3]).doubleValue()), r[4] == null ? null : num(r[4]));
		}
		return t;
	}

	/// A bucket needs this many assessed calls before its share counts toward
	/// the usual share or can be a jump: three calls in a quiet hour say nothing.
	static final int RATE_MIN_CALLS = 20;

	/// A jump also needs this many watched calls, so one call is never a jump.
	static final int RATE_MIN_WATCHED = 3;

	/// The share of assessed calls that reached WATCH or SUSPECT, per bucket
	/// of the window's [Grain]. At 200,000 calls a day a list of watched calls
	/// runs to thousands of rows; a detector that misreads a voice shows here
	/// as one share rising. A call counts in the bucket of its first
	/// assessment, by the worst band it reached. `usual` is the median share
	/// of the window's buckets with at least [#RATE_MIN_CALLS] calls; `jump`
	/// is `yes` on such a bucket at twice the usual or more, with at least
	/// [#RATE_MIN_WATCHED] calls watched.
	private Table highriskRate(EntityManager em, Filter f) {
		Set<String> only = narrowed(em, f);
		Map<String, String> worst = worstBands(em, f);
		Map<String, long[]> by = new HashMap<>();
		for (Object[] r : list(em, "SELECT r.callId, MIN(r.assessedAt) FROM RiskRow r" + where("r", "r.assessedAt", f)
				+ " AND r.callId IS NOT NULL GROUP BY r.callId", f, true)) {
			String call = (String) r[0];
			if (only != null && !only.contains(call)) {
				continue;
			}
			long[] n = by.computeIfAbsent(bucket(instant(r[1]).toInstant(), f), k -> new long[3]);
			n[0]++;
			String band = worst.get(call);
			if ("WATCH".equals(band)) {
				n[1]++;
			} else if ("SUSPECT".equals(band)) {
				n[2]++;
			}
		}
		List<Double> counted = new ArrayList<>();
		for (long[] n : by.values()) {
			if (n[0] >= RATE_MIN_CALLS) {
				counted.add(share(n));
			}
		}
		Collections.sort(counted);
		Double usual = median(counted);
		Table t = new Table(f.grain().column, "calls assessed", "watch", "suspect", "share %", "usual %", "jump");
		for (String b : buckets(f)) {
			long[] n = by.getOrDefault(b, new long[3]);
			boolean jump = usual != null && n[0] >= RATE_MIN_CALLS && n[1] + n[2] >= RATE_MIN_WATCHED
					&& share(n) >= 2 * usual;
			t.row(b, n[0], n[1], n[2], n[0] == 0 ? null : share(n), usual, jump ? "yes" : null);
		}
		return t;
	}

	/// Per application: the calls assessed, how many reached WATCH or SUSPECT,
	/// their share, and the signal that raised most of them, from each watched
	/// call's highest-scored assessment: the signal that added the most to it.
	/// Most watched first.
	private Table highriskByApplication(EntityManager em, Filter f) {
		Set<String> only = narrowed(em, f);
		Map<String, String> worst = worstBands(em, f);
		Map<String, long[]> by = new TreeMap<>();
		Map<String, Map<String, Long>> raisers = new HashMap<>();
		for (Object[] r : list(em, "SELECT r.application, r.callId FROM RiskRow r" + where("r", "r.assessedAt", f)
				+ " AND r.callId IS NOT NULL GROUP BY r.application, r.callId", f, true)) {
			String call = (String) r[1];
			if (only != null && !only.contains(call)) {
				continue;
			}
			long[] n = by.computeIfAbsent(label(r[0]), k -> new long[3]);
			n[0]++;
			String band = worst.get(call);
			if ("WATCH".equals(band)) {
				n[1]++;
			} else if ("SUSPECT".equals(band)) {
				n[2]++;
			}
		}
		// Each watched call's highest-scored assessment, per application.
		Map<String, Object[]> peak = new HashMap<>();
		for (Object[] r : list(em, "SELECT r.application, r.callId, r.riskScore, r.contributionAcoustic,"
				+ " r.contributionSignaling, r.contributionProvenance, r.contributionBehavior FROM RiskRow r"
				+ where("r", "r.assessedAt", f) + " AND r.riskBand IN ('WATCH', 'SUSPECT')", f, true)) {
			if (only != null && !only.contains((String) r[1])) {
				continue;
			}
			String key = label(r[0]) + "\n" + r[1];
			Object[] was = peak.get(key);
			if (was == null || num2(r[2]) > num2(was[2])) {
				peak.put(key, r);
			}
		}
		String[] signals = { "acoustic", "signaling", "provenance", "behavior" };
		for (Object[] r : peak.values()) {
			int top = -1;
			for (int i = 0; i < 4; i++) {
				if (r[3 + i] != null && (top < 0 || num2(r[3 + i]) > num2(r[3 + top]))) {
					top = i;
				}
			}
			if (top >= 0) {
				raisers.computeIfAbsent(label(r[0]), k -> new HashMap<>()).merge(signals[top], 1L, Long::sum);
			}
		}
		List<Map.Entry<String, long[]>> rows = new ArrayList<>(by.entrySet());
		rows.sort((a, b) -> Long.compare(b.getValue()[1] + b.getValue()[2], a.getValue()[1] + a.getValue()[2]));
		Table t = new Table("application", "calls assessed", "watch or suspect", "share %", "raised most by");
		for (Map.Entry<String, long[]> e : rows) {
			long[] n = e.getValue();
			String most = null;
			Map<String, Long> r = raisers.get(e.getKey());
			if (r != null) {
				Map.Entry<String, Long> m = Collections.max(r.entrySet(), Map.Entry.comparingByValue());
				long of = r.values().stream().mapToLong(Long::longValue).sum();
				most = m.getKey() + " " + m.getValue() + " of " + of;
			}
			t.row(e.getKey(), n[0], n[1] + n[2], n[0] == 0 ? null : share(n), most);
		}
		return t;
	}

	/// Each call's worst band in the window, by its analytics call id.
	private Map<String, String> worstBands(EntityManager em, Filter f) {
		Map<String, String> worst = new HashMap<>();
		for (Object[] r : list(em, "SELECT s.callId, s.peakRiskBand FROM RiskCallRow s"
				+ where("s", "s.lastAssessedAt", f), f, true)) {
			worst.put((String) r[0], r[1] == null ? null : r[1].toString());
		}
		return worst;
	}

	/// WATCH and SUSPECT calls as a percent of those assessed, `n` being
	/// assessed, watch, suspect.
	private static Double share(long[] n) {
		return n[0] == 0 ? 0.0 : Math.round(1000.0 * (n[1] + n[2]) / n[0]) / 10.0;
	}

	private static double num2(Object o) {
		return o == null ? Double.NEGATIVE_INFINITY : ((Number) o).doubleValue();
	}

	/// The X-Vorpal-ID each call is known by, keyed by the analytics call id.
	/// The views' `call_id` is the database's own session number, which no
	/// one reads; the board and Trace name a call by its X-Vorpal-ID, as Calls
	/// shows it.
	private static Map<String, String> vorpalIds(EntityManager em, List<String> callIds) {
		Map<String, String> out = new HashMap<>();
		for (int i = 0; i < callIds.size(); i += 500) {
			em.createQuery("SELECT c.callId, c.vorpalId FROM CallRow c WHERE c.callId IN :ids", Object[].class)
					.setParameter("ids", callIds.subList(i, Math.min(i + 500, callIds.size()))).getResultList()
					.forEach(r -> out.put((String) r[0], (String) r[1]));
		}
		return out;
	}

	// ── conversation ─────────────────────────────────────────────────────────

	private Table conversationSummary(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT COUNT(v), COUNT(DISTINCT v.callId) FROM ConversationRow v"
				+ where("v", "v.occurredAt", f) + " AND v.eventType = 'callerSaid'", Object[].class);
		bind(q, f, true);
		Object[] r = q.getSingleResult();
		return new Table("utterances", "calls with speech").row(num(r[0]), num(r[1]));
	}

	private Table conversationDaily(EntityManager em, Filter f) {
		Table t = new Table("day", "utterances");
		for (Map.Entry<String, Long> e : fillDays(dayCounts(em, "v.occurredAt", "COUNT(v)", "ConversationRow v", "v",
				f, null, " AND v.eventType = 'callerSaid'"), f).entrySet()) {
			t.row(e.getKey(), e.getValue());
		}
		return t;
	}

	private Table conversationBy(EntityManager em, Filter f, String path, String column) {
		List<Object[]> rows = list(em, "SELECT " + path + ", COUNT(v) FROM ConversationRow v"
				+ where("v", "v.occurredAt", f) + " AND v.eventType = 'callerSaid' GROUP BY " + path, f, true);
		rows.sort(byCountDesc(1));
		Table t = new Table(column, "utterances");
		for (Object[] r : rows) {
			t.row(label(r[0]), num(r[1]));
		}
		return t;
	}

	private Table conversationIntents(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT v.intent, v.entity, v.application, COUNT(v) FROM ConversationRow v"
				+ where("v", "v.occurredAt", f) + " AND v.eventType = 'callerSaid' GROUP BY v.intent, v.entity, "
				+ "v.application", f, true);
		rows.sort(byCountDesc(3));
		Table t = new Table("intent", "entity", "application", "utterances");
		for (Object[] r : rows.subList(0, Math.min(rows.size(), 200))) {
			t.row(label(r[0]), label(r[1]), label(r[2]), num(r[3]));
		}
		return t;
	}

	// ── data health ──────────────────────────────────────────────────────────

	private Table healthSummary(EntityManager em, Filter f) {
		Table coverage = healthCoverage(em, f);
		long gaps = coverage.rows.stream().filter(r -> !String.valueOf(r.get(6)).startsWith("none")).count();
		long split = splitCalls(em, f).size();
		long multi = multiApplicationCalls(em, f);
		Long dropped = sampleSum(em, f, "SELECT SUM(s.failures) FROM SampleRow s WHERE " + sampled("s", f));
		Long refused = sampleSum(em, f, "SELECT SUM(s.rejected) FROM ServerSampleRow s WHERE " + sampled("s", f));
		Long bypassed = sampleSum(em, f,
				"SELECT SUM(s.undeployedBypasses) FROM ServerSampleRow s WHERE " + sampled("s", f));
		return new Table("applications", "with gaps", "split calls", "calls in 2+ applications", "dropped events",
				"refused by the container", "routed past undeployed").row((long) coverage.rows.size(), gaps, split,
						multi, dropped, refused, bypassed);
	}

	/// A sum over one of the sample views, or null when that view is not
	/// installed. Views are applied by hand, so a dashboard can be upgraded
	/// before they exist; the tile is then empty, not the whole summary.
	private Long sampleSum(EntityManager em, Filter f, String jpql) {
		try {
			return num(samples(em, jpql, f).get(0));
		} catch (javax.persistence.PersistenceException noView) {
			return null;
		}
	}

	/// What each application reports about the calls it handles, and what it
	/// never reports.
	///
	/// **The check every other report depends on.** A count is only as good as
	/// the events behind it, and an application that never publishes, say,
	/// `callAnswered` does not show as an error anywhere: its calls just read as
	/// unanswered. This lists each application that handled a call in the window
	/// ([#callsPerHandler]), with the lifecycle events it sent for how many of
	/// those calls, and names in words the ones it never sent.
	///
	/// A gap is a fact, not always a fault. An application that only listens to
	/// a call may have nothing to answer; the report says what is missing and
	/// leaves the judgement to whoever owns the application.
	///
	/// "Never sends answered" is claimed only where an answer is owed: the
	/// application completed calls, or sends no end at all. One whose calls in
	/// the window were all declined or abandoned had nothing to answer.
	///
	/// One case is settled here: an application that sent `callRouted` is a
	/// router. It picks the next hop, so it has nothing to start or answer;
	/// with no end either it reads "none (routes only)", and neither is
	/// counted as a gap.
	private Table healthCoverage(EntityManager em, Filter f) {
		Map<String, Long> calls = callsPerHandler(em, f);
		Map<String, Long> started = callsPerApplication(em, f, STARTED);
		Map<String, Long> answered = callsPerApplication(em, f, ANSWERED);
		List<String> ending = new ArrayList<>(COMPLETED);
		ending.addAll(LOST);
		Map<String, Long> ended = callsPerApplication(em, f, ending);
		Map<String, Long> completed = callsPerApplication(em, f, COMPLETED);
		Map<String, Long> routed = callsPerApplication(em, f, ROUTED);
		Map<String, Object> last = new HashMap<>();
		for (Object[] r : list(em, "SELECT e.application, MAX(e.occurredAt) FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND e.callId IS NOT NULL GROUP BY e.application", f, true)) {
			last.put(label(r[0]), r[1]);
		}
		List<String> apps = new ArrayList<>(calls.keySet());
		apps.sort(Comparator.comparing((String a) -> -calls.get(a)).thenComparing(a -> a));
		Table t = new Table("application", "calls", "started", "answered", "ended", "last event", "gaps");
		for (String app : apps) {
			long s = started.getOrDefault(app, 0L);
			long a = answered.getOrDefault(app, 0L);
			long e = ended.getOrDefault(app, 0L);
			// A router picks the next hop: it starts and answers nothing, though it
			// may say how the call ended (the rig's irouter: callRouted, callCompleted).
			boolean routes = routed.getOrDefault(app, 0L) > 0;
			List<String> gaps = new ArrayList<>();
			if (s == 0 && !routes) {
				gaps.add("never sends started");
			}
			// A missing answer shows only where one is owed: calls it completed,
			// which were answered, or no end at all, so nothing can be known. An
			// application whose calls were all refused or abandoned in the window
			// had nothing to answer.
			if (a == 0 && !routes && (completed.getOrDefault(app, 0L) > 0 || e == 0)) {
				gaps.add("never sends answered");
			}
			if (e == 0) {
				gaps.add("never sends an end");
			}
			boolean routesOnly = s == 0 && a == 0 && e == 0 && routes;
			t.row(app, calls.get(app), s, a, e, stamp(last.get(app), f),
					routesOnly ? "none (routes only)" : gaps.isEmpty() ? "none" : String.join("; ", gaps));
		}
		return t;
	}

	/// What each application sent to the bus and what the bus refused, beside
	/// the INVITEs it received and the calls analytics recorded for it, from the
	/// per-minute samples of its metrics ([SampleRow]).
	///
	/// **The check that does not depend on the events being there.** Every
	/// other health report reads what arrived. A refused publish never arrives,
	/// so only the application's own count of it, sampled before a redeploy can
	/// zero it, says it happened. INVITEs received against calls recorded is the
	/// same check from the other side; the two will not match exactly, since an
	/// INVITE also re-negotiates a call that is already up, but a recorded count
	/// far below the INVITEs is calls going unrecorded.
	private Table healthPublishing(EntityManager em, Filter f) {
		Map<String, Long> recorded = callsPerHandler(em, f);
		List<Object[]> rows = samples(em, "SELECT s.application, SUM(s.invites), SUM(s.published), SUM(s.failures), "
				+ "SUM(s.sipErrors), COUNT(s), MAX(s.sampledAt) FROM SampleRow s WHERE " + sampled("s", f) + " "
				+ "GROUP BY s.application", f);
		Map<String, Long> restarts = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.application, COUNT(s) FROM SampleRow s "
				+ "WHERE " + sampled("s", f) + " AND s.restarted = 'true' GROUP BY s.application", f)) {
			restarts.put(label(r[0]), num(r[1]));
		}
		// Sessions held at each application's latest sample, summed over its
		// nodes: a count that stays up through quiet minutes is a leak.
		Map<String, Map<String, Object[]>> latest = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.application, s.node, s.sampledAt, s.activeAppSessions "
				+ "FROM SampleRow s WHERE " + sampled("s", f) + " ORDER BY s.sampledAt", f)) {
			latest.computeIfAbsent(label(r[0]), k -> new HashMap<>()).put(label(r[1]), r);
		}
		rows.sort(Comparator.comparing((Object[] r) -> -num(r[3])).thenComparing(r -> -num(r[2]))
				.thenComparing(r -> label(r[0])));
		// How long a send held the publishing thread, from the framework's
		// `events.publish.time`: near 0 while the broker keeps up. An older
		// framework does not time its sends, so the column is empty for it.
		Map<String, Double> sendMs = meanSendMs(em, f);
		// The same over the week before: a send waits for the JMS store to write
		// the event, so each host has its own steady time (about 2 ms on the rig,
		// 2026-11-28), and slow is slower than that, not slower than a fixed line.
		Map<String, Double> usualMs = meanSendMs(em, f.window(new Date(f.since().getTime() - 7L * 86_400_000L), f.since()));
		Table t = new Table("application", "invites received", "calls recorded", "events published", "publishes failed",
				"sip errors", "restarts", "sessions held", "last sample", "mean send ms", "usual send ms");
		for (Object[] r : rows) {
			String app = label(r[0]);
			Long held = null;
			for (Object[] l : latest.getOrDefault(app, Collections.emptyMap()).values()) {
				if (l[3] != null) {
					held = (held == null ? 0 : held) + num(l[3]);
				}
			}
			t.row(app, num(r[1]), recorded.getOrDefault(app, 0L), num(r[2]), num(r[3]), num(r[4]),
					restarts.getOrDefault(app, 0L), held, stamp(r[6], f), sendMs.get(app), usualMs.get(app));
		}
		return t;
	}

	/// Each application's mean `events.publish.time` in the window, in ms.
	private Map<String, Double> meanSendMs(EntityManager em, Filter f) {
		Map<String, Double> out = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT t.application, SUM(t.recordings), SUM(t.sumMillis) "
				+ "FROM TimingRow t WHERE " + sampled("t", f) + " AND t.timing = 'events.publish.time' "
				+ "GROUP BY t.application", f)) {
			if (num(r[1]) > 0) {
				out.put(label(r[0]), round((double) num(r[2]) / num(r[1])));
			}
		}
		return out;
	}

	/// When analytics last stored an event, and how many it stored in the
	/// window: the board's own freshness. Everything it shows from the database
	/// is at most this old, so a stalled subscription or a full database shows
	/// here before anyone wonders why a panel went quiet. Epoch millis.
	private Table healthStored(EntityManager em, Filter f) {
		Object[] r = list(em, "SELECT MAX(e.occurredAt), COUNT(e) FROM EventRow e"
				+ where("e", "e.occurredAt", f), f, true).get(0);
		Table t = new Table("newest", "events");
		t.row(r[0] == null ? null : instant(r[0]).getTime(), num(r[1]));
		return t;
	}

	/// The database's own growth: per kind of event, how many rows, how many a
	/// day over the last seven, and the oldest, so how far back the reports
	/// can see and how fast it fills. Plus the tables' size where the database
	/// says (Oracle's `user_segments`; null elsewhere). The whole database,
	/// whatever the board is narrowed to.
	private Table healthDatabase(EntityManager em, Filter f) {
		Date week = new Date(f.now.getTime() - 7 * 86_400_000L);
		Map<String, Long> recent = new HashMap<>();
		for (Object[] r : em.createQuery("SELECT e.eventType, COUNT(e) FROM EventRow e WHERE e.occurredAt >= :week"
				+ " GROUP BY e.eventType", Object[].class).setParameter("week", week).getResultList()) {
			recent.put(label(r[0]), num(r[1]));
		}
		List<Object[]> all = em.createQuery("SELECT e.eventType, COUNT(e), MIN(e.occurredAt) FROM EventRow e"
				+ " GROUP BY e.eventType", Object[].class).getResultList();
		all.sort(Comparator.comparing((Object[] r) -> -recent.getOrDefault(label(r[0]), 0L)).thenComparing(r -> label(r[0])));
		Table t = new Table("event", "rows", "per day", "oldest", "bytes");
		long rows = 0, perDay = 0;
		Date oldest = null;
		for (Object[] r : all) {
			rows += num(r[1]);
			perDay += recent.getOrDefault(label(r[0]), 0L);
			Date at = instant(r[2]);
			if (oldest == null || at.before(oldest)) {
				oldest = at;
			}
		}
		t.row("(all)", rows, round(perDay / 7.0), oldest == null ? null : oldest.getTime(), tableBytes(em));
		for (Object[] r : all) {
			t.row(label(r[0]), num(r[1]), round(recent.getOrDefault(label(r[0]), 0L) / 7.0), instant(r[2]).getTime(), null);
		}
		return t;
	}

	/// The analytics database itself, for Status › Database: what it is
	/// (product and version, driver), where the dashboard reaches it (data
	/// source, address, user), the schema BLADE built in it (its newest
	/// migration and views, from `SchemaUpgrade`'s history table), its size,
	/// how fast it answers, and how far back its rows reach (nothing deletes
	/// them yet, TODO 14). Nothing about what the rows say: the Bus and the
	/// reports have that.
	///
	/// Metadata from the JDBC connection the persistence unit holds, read in a
	/// transaction that is rolled back; the address loses its query string
	/// and any credentials before it is shown.
	private Table healthDbInfo(EntityManager em, Filter f) {
		Table t = new Table("detail", "value");
		em.getTransaction().begin();
		try {
			java.sql.Connection c = em.unwrap(java.sql.Connection.class);
			java.sql.DatabaseMetaData md = c.getMetaData();
			String version = String.valueOf(md.getDatabaseProductVersion()).split("\\R")[0];
			// Oracle's version line names the product itself ("Oracle Database 23ai Enterprise Edition …")
			t.row("database", version.startsWith(md.getDatabaseProductName()) ? version : md.getDatabaseProductName() + " " + version);
			t.row("driver", md.getDriverName() + " " + md.getDriverVersion());
			Object ds = factory.getProperties().get("javax.persistence.nonJtaDataSource");
			if (ds instanceof String) {
				t.row("data source", ds);
			}
			t.row("address", address(md.getURL()));
			t.row("user", md.getUserName());
			long start = System.nanoTime();
			boolean ok = c.isValid(5);
			t.row("answers in", ok ? Math.max(1, (System.nanoTime() - start) / 1_000_000) + " ms" : "NOT ANSWERING");
		} catch (Exception e) {
			t.row("database", "unreadable: " + e.getMessage());
		} finally {
			if (em.getTransaction().isActive()) {
				em.getTransaction().rollback();
			}
		}
		for (String[] q : new String[][] { { "schema", " NOT LIKE 'views-%'" }, { "views", " LIKE 'views-%'" } }) {
			try {
				@SuppressWarnings("unchecked")
				List<Object[]> r = em.createNativeQuery("SELECT id, applied_at FROM " + SCHEMA_HISTORY + " WHERE id" + q[1]
						+ " ORDER BY applied_at DESC, id DESC").setMaxResults(1).getResultList();
				if (!r.isEmpty()) {
					String id = String.valueOf(r.get(0)[0]);
					t.row(q[0], ("views".equals(q[0]) ? "applied" : id) + " · " + stamp(r.get(0)[1], f));
				}
			} catch (RuntimeException e) {
				// a database BLADE's upgrade never ran on has no history
			}
		}
		Long bytes = tableBytes(em);
		if (bytes != null) {
			t.row("size", String.format("%.1f GB", bytes / 1073741824.0));
		}
		Date oldest = em.createQuery("SELECT MIN(e.occurredAt) FROM EventRow e", Date.class).getSingleResult();
		t.row("retention", oldest == null ? "nothing stored" : "none · oldest row " + stamp(oldest, f));
		return t;
	}

	/// `SchemaUpgrade`'s history table: one row per migration and views script applied.
	static final String SCHEMA_HISTORY = "blade_schema_migrations";

	/// A JDBC URL as shown: no query string, no `user:password@`, no `;password=`.
	static String address(String url) {
		if (url == null) {
			return null;
		}
		String s = url.replaceAll("(?i)(password|pwd)=[^;&]*", "$1=…").replaceAll("//[^/@]*@", "//");
		int q = s.indexOf('?');
		return q < 0 ? s : s.substring(0, q);
	}

	/// Where each database keeps the analytics tables' size in bytes (tables,
	/// indexes and large values): Oracle's `user_segments`, MySQL's
	/// `information_schema`, SQL Server's allocation units. Each is asked in
	/// turn; the first the database understands answers.
	private static final String[] TABLE_BYTES = {
			"SELECT SUM(bytes) FROM user_segments",
			"SELECT SUM(data_length + index_length) FROM information_schema.tables WHERE table_schema = DATABASE()"
					+ " AND table_name IN ('applications', 'sessions', 'session_keys', 'events')",
			"SELECT SUM(a.total_pages) * 8192 FROM sys.tables t JOIN sys.partitions p ON p.object_id = t.object_id"
					+ " JOIN sys.allocation_units a ON a.container_id = p.partition_id"
					+ " WHERE t.name IN ('applications', 'sessions', 'session_keys', 'events')" };

	/// The analytics tables' size in bytes; null on a database that keeps it
	/// none of the ways [#TABLE_BYTES] asks.
	private static Long tableBytes(EntityManager em) {
		for (String sql : TABLE_BYTES) {
			try {
				Object n = em.createNativeQuery(sql).getSingleResult();
				return n == null ? null : ((Number) n).longValue();
			} catch (RuntimeException notThisDatabase) {
				// the next one
			}
		}
		return null;
	}

	/// Events published and publishes refused, per day, across every application.
	private Table healthPublishingDaily(EntityManager em, Filter f) {
		Map<String, Long> published = sampleDays(em, f, "SUM(s.published)");
		Map<String, Long> failed = sampleDays(em, f, "SUM(s.failures)");
		Table t = new Table("day", "published", "failed");
		for (String day : fillDays(published, f).keySet()) {
			t.row(day, published.getOrDefault(day, 0L), failed.getOrDefault(day, 0L));
		}
		return t;
	}

	/// An aggregate of the samples per calendar day ([#samples], not [#dayCounts]).
	private Map<String, Long> sampleDays(EntityManager em, Filter f, String aggregate) {
		Map<String, Long> byDay = new TreeMap<>();
		for (Map.Entry<Instant, Object[]> e : quarters(em, "s.sampledAt", aggregate, "SampleRow s",
				" WHERE " + sampled("s", f), f, false).entrySet()) {
			byDay.merge(day(e.getKey(), f), num(e.getValue()[0]), Long::sum);
		}
		return byDay;
	}

	/// Each server over the window: SIP messages received and refused,
	/// application sessions created, and the worst readings seen, from the
	/// per-minute server samples ([ServerSampleRow]).
	///
	/// **"refused" is the column nothing else can show:** a message the
	/// container rejected under overload never reached an application. Nor
	/// did one FSMAR routed past an undeployed application: the caller was
	/// handled by whatever came next, and no error was logged. The session
	/// readings are the server's totals; which application holds them is in
	/// `health.publishing`.
	/// How close each server came to its limits in the window: its busiest
	/// minute's new calls per second (application sessions created over the
	/// sample's seconds) and when, its most sessions held at once, and its
	/// highest heap and CPU. The board sets these beside the capacity the
	/// settings record from a load test; without one, beside nothing.
	private Table platformHeadroom(EntityManager em, Filter f) {
		Map<String, Object[]> peak = new TreeMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.domain, s.node, s.sampledAt, s.appSessionsCreated, "
				+ "s.seconds, s.activeAppSessions, s.heapUsedPct, s.cpuPct FROM ServerSampleRow s WHERE "
				+ sampled("s", f) + " ORDER BY s.sampledAt", f)) {
			Object[] p = peak.computeIfAbsent(label(r[0]) + '/' + label(r[1]),
					k -> new Object[] { label(r[0]), label(r[1]), 0.0, null, null, null, null });
			long secs = r[4] == null ? 0 : num(r[4]);
			if (r[3] != null && secs > 0) {
				double cps = (double) num(r[3]) / secs;
				if (cps > (Double) p[2] || p[3] == null) {
					p[2] = cps;
					p[3] = instant(r[2]).getTime();
				}
			}
			p[4] = max(p[4], r[5]);
			p[5] = max(p[5], r[6]);
			p[6] = max(p[6], r[7]);
		}
		Table t = new Table("domain", "server", "peak calls per second", "at", "most sessions", "peak heap %",
				"peak cpu %");
		for (Object[] p : peak.values()) {
			t.row(p[0], p[1], round((Double) p[2]), p[3], p[4], p[5], p[6]);
		}
		return t;
	}

	private static Object max(Object a, Object b) {
		if (b == null) {
			return a;
		}
		return a == null || num(b) > num(a) ? Long.valueOf(num(b)) : a;
	}

	private Table platformServers(EntityManager em, Filter f) {
		// Keyed by domain and server: every domain has its own engine0.
		List<Object[]> rows = samples(em, "SELECT s.domain, s.node, SUM(s.received), SUM(s.rejected), "
				+ "SUM(s.appSessionsCreated), MAX(s.activeAppSessions), MAX(s.heapUsedPct), MAX(s.threadsStuck), "
				+ "MAX(s.threadsHogging), MAX(s.sampledAt), SUM(s.routed), SUM(s.routingFallbacks), "
				+ "SUM(s.undeployedBypasses), SUM(s.routingCycles), MAX(s.cpuPct) FROM ServerSampleRow s WHERE " + sampled("s", f)
				+ " GROUP BY s.domain, s.node", f);
		Map<String, Object[]> latest = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.domain, s.node, s.sampledAt, s.activeAppSessions, "
				+ "s.activeSipSessions, s.state FROM ServerSampleRow s WHERE " + sampled("s", f)
				+ " ORDER BY s.sampledAt", f)) {
			latest.put(label(r[0]) + '/' + label(r[1]), r);
		}
		Map<String, Long> restarts = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.domain, s.node, COUNT(s) FROM ServerSampleRow s "
				+ "WHERE " + sampled("s", f) + " AND s.restarted = 'true' GROUP BY s.domain, s.node", f)) {
			restarts.put(label(r[0]) + '/' + label(r[1]), num(r[2]));
		}
		// When each kind of refusal last happened: a count over a week read as
		// happening now (rig 2026-11-30: 7,116 routed past the honeypot, all of
		// them by 11-25 08:00, under the honeypot's state tonight).
		Map<String, Object[]> lastRefusal = new HashMap<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.domain, s.node, "
				+ "MAX(CASE WHEN s.rejected > 0 THEN s.sampledAt ELSE NULL END), "
				+ "MAX(CASE WHEN s.routingFallbacks > 0 THEN s.sampledAt ELSE NULL END), "
				+ "MAX(CASE WHEN s.undeployedBypasses > 0 THEN s.sampledAt ELSE NULL END), "
				+ "MAX(CASE WHEN s.routingCycles > 0 THEN s.sampledAt ELSE NULL END) FROM ServerSampleRow s WHERE "
				+ sampled("s", f) + " GROUP BY s.domain, s.node", f)) {
			lastRefusal.put(label(r[0]) + '/' + label(r[1]), r);
		}
		rows.sort(Comparator.comparing((Object[] r) -> label(r[0])).thenComparing(r -> label(r[1])));
		Table t = new Table("domain", "server", "state", "messages received", "refused", "app sessions created",
				"app sessions now", "sip sessions now", "most app sessions", "peak heap %", "most stuck threads",
				"most hogging threads", "routed", "no rule matched", "routed past undeployed", "routing loops",
				"restarts", "last sample", "peak cpu %", "last refused", "last no rule matched",
				"last routed past undeployed", "last routing loop");
		for (Object[] r : rows) {
			String key = label(r[0]) + '/' + label(r[1]);
			Object[] now = latest.get(key);
			t.row(label(r[0]), label(r[1]), now == null ? null : now[5], num(r[2]), num(r[3]), num(r[4]),
					now == null ? null : now[3], now == null ? null : now[4], r[5], r[6], r[7], r[8], r[10], r[11],
					r[12], r[13], restarts.getOrDefault(key, 0L), stamp(r[9], f), r[14], lastOf(lastRefusal, key, 2, f),
					lastOf(lastRefusal, key, 3, f), lastOf(lastRefusal, key, 4, f), lastOf(lastRefusal, key, 5, f));
		}
		return t;
	}

	/// What changed, oldest first, for the board's Operations, Changes: a
	/// server restarted, an application restarted (deployed again, or its
	/// server restarted), a configuration file pushed or saved. `bucket` is the
	/// chart bucket the change falls in, as [#callsByOutcome] cuts them; `at`
	/// is the instant, in epoch millis.
	///
	/// Restarts come from the per-minute samples, so they are as late as one
	/// minute; an application restart on a server that restarted in the same
	/// sample is left out, since the server restart says it. A database
	/// without `v_config_changes` yet still has its restarts.
	private Table changes(EntityManager em, Filter f) {
		List<Object[]> out = new ArrayList<>();
		Set<String> serverRestarts = new HashSet<>();
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.sampledAt, s.node FROM ServerSampleRow s WHERE "
				+ sampled("s", f) + " AND s.restarted = 'true'", f)) {
			Instant at = instant(r[0]).toInstant();
			serverRestarts.add(label(r[1]) + '|' + at.getEpochSecond() / 60);
			out.add(new Object[] { at, "server restarted", label(r[1]), label(r[1]), null, null });
		}
		for (Object[] r : this.<Object[]>samples(em, "SELECT s.sampledAt, s.node, s.application FROM SampleRow s "
				+ "WHERE " + sampled("s", f) + " AND s.restarted = 'true'", f)) {
			Instant at = instant(r[0]).toInstant();
			if (!serverRestarts.contains(label(r[1]) + '|' + at.getEpochSecond() / 60)) {
				out.add(new Object[] { at, "application restarted", label(r[1]), label(r[2]), null, null });
			}
		}
		try {
			javax.persistence.Query q = em.createQuery("SELECT c.changedAt, c.changeType, c.node, c.configFile, "
					+ "c.configuredApplication, c.actor, c.changeKind, c.failed FROM ChangeRow c WHERE "
					+ sampled("c", "c.changedAt", "c.node", f));
			bindSampled(q, f);
			for (Object o : q.getResultList()) {
				Object[] r = (Object[]) o;
				boolean pushed = "configPublished".equals(r[1]);
				String what = pushed ? label(r[4]) : label(r[5]) + " · " + label(r[6]);
				out.add(new Object[] { instant(r[0]).toInstant(), pushed ? "config pushed" : "config saved", label(r[2]),
						what, r[3], r[7] });
			}
		} catch (javax.persistence.PersistenceException noViewYet) {
			// v_config_changes is newer than this database's views.
		}
		out.sort(Comparator.comparing((Object[] r) -> (Instant) r[0]));
		Table t = new Table("bucket", "at", "change", "server", "what", "file", "failed on");
		for (Object[] r : out) {
			Instant at = (Instant) r[0];
			if (f.inSlice(at)) {
				t.row(bucket(at, f), at.toEpochMilli(), r[1], r[2], r[3], r[4], r[5]);
			}
		}
		return t;
	}

	/// The calls a search ([Filter#number]) finds, by id:
	///
	/// - a call's own id, the eight hex digits the Calls list shows and every
	///   log line carries as `[vorpalId:dialog]`, so a line from a log finds
	///   its call;
	/// - any key the call carries whose value holds the text: a caller or
	///   callee by number or SIP address, a GUCID, the address a call came
	///   from (`origin`). A number matches on its last ten digits, however it
	///   was typed (`+1 (212) 555-0100`).
	///
	/// Keys are what an application's session selectors record (the
	/// selector's id is the key's name), so a number finds only the calls of
	/// applications that record one. Every key, not only `caller`, `callee`,
	/// `ani` and `dnis`: the rig's applications have recorded no such key
	/// since 2026-09-02, and the box found nothing newer.
	private Set<String> searched(EntityManager em, Filter f) {
		String raw = f.number, digits = raw.replaceAll("[^0-9]", "");
		Set<String> found = new HashSet<>();
		List<String> likes = new ArrayList<>();
		// as typed (an address "192.0.2.10" is all digits and dots), and by its digits
		likes.add("%" + raw.toLowerCase() + "%");
		if (digits.length() >= 4) {
			likes.add("%" + digits.substring(Math.max(0, digits.length() - 10)) + "%");
		}
		for (String like : likes) {
			found.addAll(em.createQuery("SELECT DISTINCT k.callId FROM KeyRow k WHERE LOWER(k.keyValue) LIKE :v",
					String.class).setParameter("v", like).getResultList());
		}
		if (raw.matches("(?i)[0-9a-f]{8}")) {
			TypedQuery<String> q = em.createQuery("SELECT c.callId FROM CallRow c" + where("c", "c.startedAt", f)
					+ " AND c.vorpalId = :vid", String.class);
			bind(q, f, true);
			found.addAll(q.setParameter("vid", raw.toUpperCase()).getResultList());
		}
		return found;
	}

	/// The calls the viewer narrowed the board's lower row to, by id: those
	/// that ended as [Filter#outcome] and that [Filter#application] took part
	/// in. Null when neither is chosen, so a report counts in the database as
	/// before; a set, and the report filters its rows by it here.
	private Set<String> narrowed(EntityManager em, Filter f) {
		if (f.outcome == null && f.application == null && f.cause == null && f.peer == null && f.number == null
				&& f.server == null && f.length == null) {
			return null;
		}
		Set<String> calls = null;
		// A risk row names no server: the chosen ones narrow through the calls they handled.
		if (f.server != null) {
			calls = new HashSet<>(em.createQuery("SELECT DISTINCT c.callId FROM CallRow c WHERE c.server IN :server",
					String.class).setParameter("server", Arrays.asList(f.server.split(","))).getResultList());
		}
		if (f.number != null) {
			Set<String> found = searched(em, f);
			if (calls == null) {
				calls = found;
			} else {
				calls.retainAll(found);
			}
		}
		if (f.length != null) {
			int want = Arrays.asList(LENGTHS).indexOf(f.length);
			Set<String> lasted = new HashSet<>();
			for (Object[] r : list(em, "SELECT c.callId, c.durationSeconds FROM CallRow c" + where("c", "c.startedAt", f)
					+ " AND c.durationSeconds IS NOT NULL", f, true)) {
				if (lengthBand((Double) r[1]) == want) {
					lasted.add((String) r[0]);
				}
			}
			if (calls == null) {
				calls = lasted;
			} else {
				calls.retainAll(lasted);
			}
		}
		if (f.cause != null || f.peer != null) {
			Set<String> found = new HashSet<>();
			for (Object[] r : traced(em, f)) {
				if ((f.cause == null || f.cause.equals(causeKey(r)))
						&& (f.peer == null || ("downstream".equals(r[1]) && f.peer.equals(host(r[5]))))) {
					found.add((String) r[0]);
				}
			}
			if (calls == null) {
				calls = found;
			} else {
				calls.retainAll(found);
			}
		}
		if (f.outcome != null) {
			TypedQuery<String> q = em.createQuery("SELECT o.callId FROM OutcomeRow o" + outcomesWhere(f)
					+ " AND o.outcome = :outcome", String.class);
			bind(q, f, true);
			q.setParameter("outcome", f.outcome);
			Set<String> ended = new HashSet<>(q.getResultList());
			if (calls == null) {
				calls = ended;
			} else {
				calls.retainAll(ended);
			}
		}
		if (f.application != null) {
			// Handled as [#callsPerHandler] defines it: the call row names the
			// application, or the application published about the call.
			Set<String> took = new HashSet<>();
			for (String jpql : new String[] {
					"SELECT c.callId FROM CallRow c" + where("c", "c.startedAt", f) + " AND c.application = :app",
					"SELECT DISTINCT e.callId FROM EventRow e, CallRow c" + where("c", "c.startedAt", f, "e")
							+ EVENTS_FROM + " AND c.callId = e.callId AND e.application = :app" }) {
				TypedQuery<String> q = em.createQuery(jpql, String.class);
				bind(q, f, true);
				q.setParameter("app", f.application);
				took.addAll(q.getResultList());
			}
			if (calls == null) {
				calls = took;
			} else {
				calls.retainAll(took);
			}
		}
		return calls;
	}

	/// The calls themselves, newest first: each call's Vorpal-ID, when it
	/// started, how long it lasted, how it ended, the applications it reached
	/// and the worst risk band it reached. The board's lower right, narrowed
	/// by [#narrowed]; each row opens the call in Trace. At most 500.
	private Table callsList(EntityManager em, Filter f) {
		Set<String> only = narrowed(em, f);
		// A band picked on the board: the calls that reached it, so the 500
		// shown are all of that band.
		if (f.band != null) {
			TypedQuery<String> q = em.createQuery("SELECT s.callId FROM RiskCallRow s" + where("s", "s.lastAssessedAt", f)
					+ " AND s.peakRiskBand = :band", String.class);
			bind(q, f, true);
			q.setParameter("band", f.band);
			Set<String> reached = new HashSet<>(q.getResultList());
			if (only == null) {
				only = reached;
			} else {
				only.retainAll(reached);
			}
		}
		// The page: the newest 500 calls, or the newest 500 of the narrowed
		// ones, read newest first a block at a time until 500 are found. Never
		// `call_id IN` a long list: the views give the id as text, a cast no
		// index serves, so each list scanned the window (Oracle, 2026-11-29:
		// 618 s for one application's calls at 200,000 a day).
		TypedQuery<Object[]> q = em.createQuery("SELECT c.callId, c.vorpalId, c.startedAt, c.durationSeconds, c.endedAt"
				+ " FROM CallRow c" + where("c", "c.startedAt", f) + " ORDER BY c.startedAt DESC", Object[].class);
		bind(q, f, true);
		List<Object[]> page = new ArrayList<>();
		int block = only == null ? 500 : 5000;
		for (int first = 0; page.size() < 500; first += block) {
			List<Object[]> rows = q.setFirstResult(first).setMaxResults(block).getResultList();
			for (Object[] r : rows) {
				if ((only == null || only.contains((String) r[0])) && page.size() < 500) {
					page.add(r);
				}
			}
			if (rows.size() < block) {
				break;
			}
		}
		// What the list says of each call: read by the page's stretch of time,
		// then kept for the page's calls here. No `call_id IN` a list of them:
		// bound, Oracle planned 500 of them past 8 s a lookup against a cast text
		// id, where the time range alone is an index range (2026-11-29).
		Set<String> ids = page.stream().map(r -> (String) r[0]).collect(Collectors.toSet());
		Map<String, String> ends = new HashMap<>();
		Map<String, TreeSet<String>> apps = new HashMap<>();
		Map<String, String> bands = new HashMap<>();
		if (!page.isEmpty()) {
			Date lo = page.stream().map(r -> instant(r[2])).min(Date::compareTo).get();
			Date hi = page.stream().map(r -> instant(r[2])).max(Date::compareTo).get();
			for (Object[] r : pageRows(em, f, "SELECT o.callId, o.outcome FROM OutcomeRow o" + where("o", null, f)
					+ " AND o.startedAt >= :lo AND o.startedAt <= :hi", ids, lo, hi)) {
				ends.put((String) r[0], (String) r[1]);
			}
			// The viewer's access still applies: a department sees the
			// applications of its own part of each call, as Calls by application
			// counts them.
			for (String jpql : new String[] {
					"SELECT c.callId, c.application FROM CallRow c" + where("c", null, f)
							+ " AND c.startedAt >= :lo AND c.startedAt <= :hi",
					"SELECT DISTINCT e.callId, e.application FROM EventRow e" + where("e", null, f)
							+ " AND e.occurredAt >= :lo AND e.occurredAt <= :hi" }) {
				// An application can publish about a call before the call row's
				// start: the row is the first application the analytics service
				// heard from, and servers' clocks differ (the fixture's c3: two
				// seconds). Events are read from ten minutes before.
				boolean events = jpql.contains("EventRow");
				for (Object[] r : pageRows(em, f, jpql, ids, events ? new Date(lo.getTime() - 600_000L) : lo,
						events ? f.now : hi)) {
					apps.computeIfAbsent((String) r[0], k -> new TreeSet<>()).add(label(r[1]));
				}
			}
			for (Object[] r : pageRows(em, f, "SELECT s.callId, s.peakRiskBand FROM RiskCallRow s" + where("s", null, f)
					+ " AND s.lastAssessedAt >= :lo", ids, lo, null)) {
				bands.put((String) r[0], label(r[1]));
			}
		}
		// named for what it is: the X-Vorpal-ID people search by and logs print, never the SIP Call-ID
		Table t = new Table("X-Vorpal-ID", "started", "length", "outcome", "applications", "worst band");
		for (Object[] r : page) {
			String call = (String) r[0];
			// Ended with no ending event: its application published none (on
			// 2026-11-23 meetings refused a join and published nothing). Said, not
			// left blank, so the row does not read as missing data.
			String outcome = ends.containsKey(call) ? ends.get(call) : (r[4] == null ? "still up" : "no outcome");
			TreeSet<String> reached = apps.get(call);
			t.row(r[1], stamp(r[2], f), r[3] == null ? null : Math.round(((Number) r[3]).doubleValue()), outcome,
					reached == null ? null : String.join(CHAIN_SEPARATOR, reached), bands.get(call));
		}
		return t;
	}

	/// `jpql`'s rows between `lo` and `hi` (null for no upper bound) whose
	/// first column is one of `ids`.
	private static List<Object[]> pageRows(EntityManager em, Filter f, String jpql, Set<String> ids, Date lo, Date hi) {
		TypedQuery<Object[]> q = em.createQuery(jpql, Object[].class);
		bind(q, f, false);
		q.setParameter("lo", lo);
		if (hi != null) {
			q.setParameter("hi", hi);
		}
		List<Object[]> out = new ArrayList<>();
		for (Object[] r : q.getResultList()) {
			if (ids.contains((String) r[0])) {
				out.add(r);
			}
		}
		return out;
	}

	/// What the flight recorder found on the window's bad calls, one row per
	/// application that recorded a call: call id, fault, finding, method,
	/// status, peer, application, server, when, dropped.
	private List<Object[]> traced(EntityManager em, Filter f) {
		return list(em, "SELECT t.callId, t.fault, t.finding, t.method, t.statusCode, t.peer, t.application, t.server,"
				+ " t.tracedAt, t.dropped FROM TracedRow t" + where("t", "t.tracedAt", f)
				+ (f.server != null ? " AND t.server IN :server" : ""), f, true);
	}

	/// One call as it happened ([Filter#call]): each event its applications
	/// published, in order, and what the flight recorder found on it, so the
	/// board can show a call that Trace never kept. Within the window and the
	/// viewer's access, as every report.
	/// The index keys one call carries ([Filter#call], its X-Vorpal-ID): what
	/// each application's session selectors found on the initial INVITE, and
	/// the framework's own `origin` and `area`. What the Calls search finds a
	/// call by, shown beside its events. Content: a key can be a caller's number.
	private Table callKeys(EntityManager em, Filter f) {
		// No application: a key row does not say which one recorded it, and the
		// call row names only the first (the rig's gateway key read "tpcc").
		Table t = new Table("key", "value");
		if (f.call == null) {
			return t;
		}
		TypedQuery<Object[]> q = em.createQuery("SELECT k.keyName, k.keyValue FROM KeyRow k, CallRow c"
				+ where("c", "c.startedAt", f) + " AND (c.vorpalId = :call OR c.callId = :call) AND k.callId = c.callId"
				+ " ORDER BY k.keyName, k.keyValue", Object[].class);
		bind(q, f, true);
		q.setParameter("call", f.call);
		for (Object[] r : q.getResultList()) {
			t.row(r[0], r[1]);
		}
		return t;
	}

	private Table callEvents(EntityManager em, Filter f) {
		Table t = new Table("at", "event", "application", "detail");
		if (f.call == null) {
			return t;
		}
		// the board's lists name a call by its X-Vorpal-ID; the events also carry the container's call id
		TypedQuery<Object[]> q = em.createQuery("SELECT e.occurredAt, e.eventType, e.application, e.callId, e.eventId FROM EventRow e"
				+ where("e", "e.occurredAt", f) + " AND (e.callId = :call OR e.vorpalId = :call) ORDER BY e.occurredAt", Object[].class);
		bind(q, f, true);
		q.setParameter("call", f.call);
		// each risk assessment in words: its band, its score and the signal that raised it
		Map<String, String> risk = new HashMap<>();
		TypedQuery<Object[]> rq = em.createQuery("SELECT r.eventId, r.riskBand, r.riskScore, r.signalAcoustic,"
				+ " r.contributionAcoustic, r.signalSignaling, r.contributionSignaling, r.signalProvenance,"
				+ " r.contributionProvenance, r.signalBehavior, r.contributionBehavior FROM RiskRow r"
				+ where("r", "r.assessedAt", f) + " AND (r.callId = :call OR r.vorpalId = :call)", Object[].class);
		bind(rq, f, true);
		rq.setParameter("call", f.call);
		for (Object[] r : rq.getResultList()) {
			risk.put((String) r[0], riskDetail(r));
		}
		List<Object[]> rows = new ArrayList<>();
		Set<String> ids = new HashSet<>(Collections.singleton(f.call));
		for (Object[] r : q.getResultList()) {
			rows.add(new Object[] { r[0], r[1], r[2], risk.get((String) r[4]) });
			if (r[3] != null) {
				ids.add((String) r[3]);
			}
		}
		for (Object[] r : traced(em, f)) {
			if (ids.contains(r[0])) {
				rows.add(new Object[] { r[8], "traced", r[6],
						label(r[1]) + " · " + label(r[2]) + " · " + label(r[3]) + (r[4] == null ? "" : " " + num(r[4])) + " · " + label(r[5]) });
			}
		}
		rows.sort(Comparator.comparing((Object[] r) -> instant(r[0])));
		for (Object[] r : rows) {
			t.row(instant(r[0]).getTime(), r[1], r[2], r[3]);
		}
		return t;
	}

	/// One risk assessment in words: its band and score, the signal that added the
	/// most and its reading, and what the band means. `r` is `eventId, band, score`,
	/// then each signal's reading and contribution: acoustic, signaling, provenance,
	/// behavior.
	///
	/// The rig, 2026-11-28: a test call's worst band read WATCH with nothing to say
	/// why; its third assessment scored 0.60, acoustic 0.98 adding 3.8 of it.
	static String riskDetail(Object[] r) {
		String[] names = { "acoustic", "signaling", "provenance", "behavior" };
		int top = -1;
		double most = 0;
		for (int i = 0; i < 4; i++) {
			Object c = r[4 + 2 * i];
			if (c instanceof Number && ((Number) c).doubleValue() > most) {
				most = ((Number) c).doubleValue();
				top = i;
			}
		}
		String band = label(r[1]);
		StringBuilder b = new StringBuilder(band);
		if (r[2] instanceof Number) {
			b.append(String.format(java.util.Locale.ROOT, ", score %.2f", ((Number) r[2]).doubleValue()));
		}
		if (top >= 0) {
			Object reading = r[3 + 2 * top];
			b.append(", raised most by ").append(names[top]);
			if (reading instanceof Number) {
				b.append(String.format(java.util.Locale.ROOT, " %.2f", ((Number) reading).doubleValue()));
			}
			if (top == 0) {
				b.append(" (the synthetic-voice detector)");
			}
		}
		switch (band) {
		case "WATCH":
			b.append(". WATCH is worth a look, one band below SUSPECT; only SUSPECT flags and holds a call");
			break;
		case "SUSPECT":
			b.append(". SUSPECT flags the call and holds it");
			break;
		default:
			break;
		}
		return b.toString();
	}

	/// The cause a [#traced] row names: whose fault, what was found, about
	/// which message, and who. A downstream fault is the server's host ([#host]); an
	/// application's fault (or a drop with no finding) is that application on
	/// its server, since the peer there is the caller and differs on every call.
	static String causeKey(Object[] r) {
		String fault = r[1] == null ? "dropped" : (String) r[1];
		String who = "downstream".equals(fault) ? label(host(r[5])) : label(r[6]) + " on " + label(r[7]);
		return fault + '|' + label(r[2]) + '|' + label(r[3]) + '|' + (r[4] == null ? "" : num(r[4])) + '|' + who;
	}

	/// A downstream peer without its port. A caller's source port changes on
	/// every call, so `203.0.113.7:59641` and `203.0.113.7:63272` are one
	/// party; kept apart, a scan of the honeypot filled Causes with one row
	/// per port. A bracketed IPv6 address keeps its brackets; a bare one, which
	/// carries no port, is left whole.
	static String host(Object peer) {
		if (peer == null) {
			return null;
		}
		String p = peer.toString();
		if (p.startsWith("[")) {
			int end = p.indexOf(']');
			return end < 0 ? p : p.substring(0, end + 1);
		}
		int colon = p.indexOf(':');
		return colon > 0 && colon == p.lastIndexOf(':') ? p.substring(0, colon) : p;
	}

	/// Why the window's calls went wrong: the flight recorder's findings grouped
	/// into causes, the most calls first. Each row's `cause` is the key
	/// [Filter#forCause] narrows Calls to. Follows the board's outcome and
	/// application, never its own cause.
	private Table callsCauses(EntityManager em, Filter f) {
		Filter all = f.forCause(null).forPeer(null);
		Set<String> only = narrowed(em, all);
		Map<String, Object[]> causes = new LinkedHashMap<>();
		Map<String, Set<String>> calls = new HashMap<>();
		for (Object[] r : traced(em, all)) {
			String call = (String) r[0];
			if (only != null && !only.contains(call)) {
				continue;
			}
			String key = causeKey(r);
			Object[] c = causes.computeIfAbsent(key, k -> new Object[] { r, r[8], r[8] });
			Date at = instant(r[8]);
			if (at.before(instant(c[1]))) {
				c[1] = r[8];
			}
			if (at.after(instant(c[2]))) {
				c[2] = r[8];
			}
			calls.computeIfAbsent(key, k -> new HashSet<>()).add(call);
		}
		List<String> keys = new ArrayList<>(causes.keySet());
		keys.sort(Comparator.comparing((String k) -> -calls.get(k).size()).thenComparing(k -> k));
		Table t = new Table("cause", "calls", "fault", "finding", "method", "status", "who", "first", "last");
		for (String k : keys) {
			Object[] c = causes.get(k);
			Object[] r = (Object[]) c[0];
			t.row(k, (long) calls.get(k).size(), r[1] == null ? "dropped" : r[1], r[2], r[3],
					r[4] == null ? null : num(r[4]), k.substring(k.lastIndexOf('|') + 1), instant(c[1]).getTime(),
					instant(c[2]).getTime());
		}
		return t;
	}

	/// Each downstream server the flight recorder found failing calls, the most
	/// calls first: how many, what went wrong with them (`error 3 · timeout 2`),
	/// the statuses it answered, and when first and last. Its `peer` is what
	/// [Filter#forPeer] narrows Calls to. Follows the board's outcome and
	/// application, never its own choice.
	private Table callsPeers(EntityManager em, Filter f) {
		Filter all = f.forPeer(null).forCause(null);
		Set<String> only = narrowed(em, all);
		Map<String, Set<String>> calls = new TreeMap<>();
		Map<String, Map<String, Integer>> findings = new HashMap<>();
		Map<String, Set<Long>> statuses = new HashMap<>();
		Map<String, long[]> span = new HashMap<>();
		for (Object[] r : traced(em, all)) {
			String call = (String) r[0];
			if (!"downstream".equals(r[1]) || r[5] == null || (only != null && !only.contains(call))) {
				continue;
			}
			String peer = host(r[5]);
			calls.computeIfAbsent(peer, k -> new HashSet<>()).add(call);
			findings.computeIfAbsent(peer, k -> new TreeMap<>()).merge(label(r[2]), 1, Integer::sum);
			// A timeout's 408 is the container's own, not the peer's answer: the
			// rig's scanners read "timeout 55 · answered 408".
			if (r[4] != null && !"timeout".equals(r[2]) && !"silent".equals(r[2])) {
				statuses.computeIfAbsent(peer, k -> new TreeSet<>()).add(num(r[4]));
			}
			long at = instant(r[8]).getTime();
			span.merge(peer, new long[] { at, at }, (a, b) -> new long[] { Math.min(a[0], b[0]), Math.max(a[1], b[1]) });
		}
		List<String> peers = new ArrayList<>(calls.keySet());
		peers.sort(Comparator.comparing((String p) -> -calls.get(p).size()).thenComparing(p -> p));
		Table t = new Table("peer", "calls", "findings", "statuses", "first", "last");
		for (String p : peers) {
			StringBuilder what = new StringBuilder();
			findings.get(p).entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
					.forEach(e -> what.append(what.length() == 0 ? "" : " · ").append(e.getKey()).append(' ').append(e.getValue()));
			StringBuilder codes = new StringBuilder();
			for (Long code : statuses.getOrDefault(p, Collections.emptySet())) {
				codes.append(codes.length() == 0 ? "" : ", ").append(code);
			}
			t.row(p, (long) calls.get(p).size(), what.toString(), codes.length() == 0 ? null : codes.toString(),
					span.get(p)[0], span.get(p)[1]);
		}
		return t;
	}

	/// The operations events a raise opens and its clear closes, by family. A
	/// trunk taken out of registration is no longer failing, as [OpsFeed] has it,
	/// and it is the clear the dashboard publishes for a trunk cleared by hand.
	static final Map<String, String> RAISES = Map.of("endpointDown", "endpoint", "remoteDown", "remote",
			"trunkFailed", "trunk", "problemRaised", "problem");
	static final Map<String, String> CLEARS = Map.of("endpointUp", "endpoint", "remoteUp", "remote",
			"trunkRegistered", "trunk", "trunkUnregistered", "trunk", "problemCleared", "problem");

	/// How far before the window an issue may have been raised and still be
	/// open in it.
	static final long ISSUE_LOOKBACK_MS = 30L * 86_400_000L;

	/// Each trunk a gateway registers, per server, over the window: its state
	/// at the end of it and since when, how many times it registered and
	/// failed, and its last failure's status and reason. Gateways publish on
	/// the change, so each event is a transition; a trunk that registered
	/// more than once in the window came back from something. Events up to
	/// [#ISSUE_LOOKBACK_MS] before the window say the state it started in.
	/// Most failures first.
	private Table opsTrunks(EntityManager em, Filter f) {
		Filter back = f.window(new Date(f.since().getTime() - ISSUE_LOOKBACK_MS), f.now);
		TypedQuery<Object[]> q = em.createQuery("SELECT o.occurredAt, o.eventType, o.node, o.subject, o.detail,"
				+ " o.registrar, o.statusCode FROM OpsEventRow o WHERE " + sampled("o", "o.occurredAt", "o.node", back)
				+ " AND o.eventType IN :types ORDER BY o.occurredAt", Object[].class);
		bindSampled(q, back);
		q.setParameter("types", Arrays.asList("trunkRegistered", "trunkFailed", "trunkUnregistered"));
		long from = f.since().getTime();
		Map<String, Object[]> trunks = new TreeMap<>();
		for (Object[] r : q.getResultList()) {
			long at = instant(r[0]).getTime();
			if (at > f.now.getTime()) {
				continue;
			}
			String type = (String) r[1];
			Object[] t = trunks.computeIfAbsent(label(r[3]) + '|' + label(r[2]),
					k -> new Object[] { label(r[3]), label(r[2]), null, null, 0L, 0L, null, null, null });
			// The state only changes on a transition: a repeat keeps its start.
			String state = "trunkRegistered".equals(type) ? "registered" : "trunkFailed".equals(type) ? "failed" : "unregistered";
			if (!state.equals(t[2])) {
				t[2] = state;
				t[3] = at;
			}
			if (at >= from && f.inSlice(Instant.ofEpochMilli(at))) {
				if ("trunkRegistered".equals(type)) {
					t[4] = (Long) t[4] + 1;
				} else if ("trunkFailed".equals(type)) {
					t[5] = (Long) t[5] + 1;
				}
			}
			if ("trunkFailed".equals(type)) {
				t[6] = r[6] == null ? null : num(r[6]);
				t[7] = r[4];
			}
			if (r[5] != null) {
				t[8] = r[5];
			}
		}
		List<Object[]> rows = new ArrayList<>(trunks.values());
		rows.sort(Comparator.comparing((Object[] t) -> -(Long) t[5]).thenComparing(t -> (String) t[0]));
		Table t = new Table("trunk", "server", "state", "since", "registered", "failed", "last status", "last reason",
				"registrar");
		for (Object[] r : rows) {
			t.row(r);
		}
		return t;
	}

	/// Every issue open at some time in the window, newest first: an
	/// endpoint, remote service or trunk down, or a problem an application
	/// raised, from the event that raised it to the one that cleared it
	/// (`until` null: still open). Raised up to [#ISSUE_LOOKBACK_MS] before the
	/// window and open into it counts. A raise and its clear pair on the
	/// family, the subject, the server and the application; a repeated raise
	/// while open, or a clear with nothing open, is ignored. With a weekday
	/// and hour chosen, the issues raised in that hour.
	private Table opsIssues(EntityManager em, Filter f) {
		Filter back = f.window(new Date(f.since().getTime() - ISSUE_LOOKBACK_MS), f.now);
		List<String> types = new ArrayList<>(RAISES.keySet());
		types.addAll(CLEARS.keySet());
		TypedQuery<Object[]> q = em.createQuery("SELECT o.occurredAt, o.eventType, o.node, o.application, o.subject,"
				+ " o.detail, o.openPage, o.remoteKind FROM OpsEventRow o WHERE " + sampled("o", "o.occurredAt", "o.node", back)
				+ " AND o.eventType IN :types ORDER BY o.occurredAt", Object[].class);
		bindSampled(q, back);
		q.setParameter("types", types);
		Map<String, Object[]> open = new HashMap<>();
		List<Object[]> issues = new ArrayList<>();
		for (Object[] r : q.getResultList()) {
			String type = (String) r[1];
			String family = RAISES.containsKey(type) ? RAISES.get(type) : CLEARS.get(type);
			String key = family + '|' + label(r[4]) + '|' + label(r[2]) + '|' + label(r[3]);
			long at = instant(r[0]).getTime();
			if (RAISES.containsKey(type)) {
				Object[] issue = open.get(key);
				if (issue == null) {
					issue = new Object[] { BladeEventTypes.forEventName(type), r[4], r[2], r[3], r[5], at, null, r[6], r[7] };
					issues.add(issue);
					open.put(key, issue);
				} else if (r[5] != null) {
					// Raised again while open: the same issue, said as it is now
					// ("1 event parked", not the "2" of the first raise). It stays
					// open from the first.
					issue[4] = r[5];
				}
			} else {
				Object[] issue = open.remove(key);
				if (issue != null) {
					issue[6] = at;
				}
			}
		}
		long since = f.since().getTime(), until = f.now.getTime();
		Table t = new Table("type", "subject", "node", "application", "detail", "from", "until", "open", "kind");
		for (int i = issues.size() - 1; i >= 0; i--) {
			Object[] issue = issues.get(i);
			long from = (Long) issue[5];
			if (from <= until && (issue[6] == null || (Long) issue[6] >= since) && f.inSlice(Instant.ofEpochMilli(from))) {
				t.row(issue);
			}
		}
		return t;
	}

	/// The most callers each queue held waiting, per bucket of the window,
	/// across every server: the Traffic panel's Queues chart. The queue app
	/// publishes `queueDepth` for each minute a queue held somebody, per
	/// server, carrying that minute's `high`; the servers' highs in one minute
	/// add up to the queue's, an upper bound when they peaked at different
	/// seconds of it. A bucket's value is its busiest minute; a minute nothing
	/// was published held nobody.
	private Table queuesDepth(EntityManager em, Filter f) {
		TypedQuery<Object[]> q = em.createQuery("SELECT o.occurredAt, o.subject, o.highWaiting FROM OpsEventRow o WHERE "
				+ sampled("o", "o.occurredAt", "o.node", f) + " AND o.eventType = 'queueDepth'", Object[].class);
		bindSampled(q, f);
		Map<String, Map<Instant, Long>> perMinute = new TreeMap<>();
		for (Object[] r : q.getResultList()) {
			Instant minute = instant(r[0]).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
			perMinute.computeIfAbsent(label(r[1]), k -> new HashMap<>()).merge(minute, num(r[2]), Long::sum);
		}
		Table t = new Table(f.grain().column, "queue", "most waiting");
		perMinute.forEach((queue, minutes) -> {
			Map<String, Long> byBucket = new TreeMap<>();
			minutes.forEach((minute, waiting) -> byBucket.merge(bucket(minute, f), waiting, Math::max));
			byBucket.forEach((bucket, waiting) -> t.row(bucket, queue, waiting));
		});
		return t;
	}

	/// How long a server's last sample stands for it now: three missed
	/// minutes, and the board says it has gone quiet rather than show it as
	/// it last was. The default; the settings' `sampleFreshMinutes` replaces it.
	static final long SAMPLE_FRESH_MS = 3 * 60_000L;

	/// Each server's latest sample, in every domain (or the chosen one): how
	/// the board shows a domain whose runtime MBeans it cannot read, a minute
	/// behind. A server not sampled within [#SAMPLE_FRESH_MS] is left out; the
	/// window and the sample filter do not apply.
	private Table platformLatest(EntityManager em, Filter f) {
		javax.persistence.Query q = em.createQuery("SELECT s.domain, s.node, s.weblogicCluster, s.state, "
				+ "s.heapUsedPct, s.activeAppSessions, s.activeSipSessions, s.threadsStuck, s.threadsHogging, "
				+ "s.sampledAt, s.cpuPct FROM ServerSampleRow s WHERE s.sampledAt >= :fresh"
				+ (f.domain == null ? "" : " AND s.domain = :domain")
				+ (f.access == null ? "" : f.access.samplePredicate("s")) + " ORDER BY s.sampledAt");
		q.setParameter("fresh", new Date(f.now.getTime() - f.freshMs));
		if (f.domain != null) {
			q.setParameter("domain", f.domain);
		}
		if (f.access != null) {
			f.access.bind(q);
		}
		Map<String, Object[]> latest = new TreeMap<>();
		for (Object r : q.getResultList()) {
			Object[] row = (Object[]) r;
			latest.put(label(row[0]) + '/' + label(row[1]), row);
		}
		Table t = new Table("domain", "server", "weblogic cluster", "state", "heap %", "app sessions",
				"sip sessions", "stuck threads", "hogging threads", "sampled", "cpu %");
		for (Object[] r : latest.values()) {
			t.row(label(r[0]), label(r[1]), r[2], r[3], r[4], r[5], r[6], r[7], r[8], instant(r[9]).getTime(), r[10]);
		}
		return t;
	}

	/// Per hour across every server: messages received and refused, the most
	/// application sessions alive on any one server, the highest heap reading.
	private Table platformServersHourly(EntityManager em, Filter f) {
		// Sums add across a local hour's quarters; the readings take the highest.
		Map<LocalDateTime, Object[]> byHour = new TreeMap<>();
		for (Map.Entry<Instant, Object[]> e : quarters(em, "s.sampledAt",
				"SUM(s.received), SUM(s.rejected), MAX(s.activeAppSessions), MAX(s.heapUsedPct)", "ServerSampleRow s",
				" WHERE " + sampled("s", f), f, false).entrySet()) {
			Object[] q = e.getValue();
			Object[] a = byHour.computeIfAbsent(hour(e.getKey(), f), k -> new Object[] { 0L, 0L, null, null });
			a[0] = num(a[0]) + num(q[0]);
			a[1] = num(a[1]) + num(q[1]);
			a[2] = higher(a[2], q[2]);
			a[3] = higher(a[3], q[3]);
		}
		Table t = new Table("hour", "received", "refused", "most app sessions", "peak heap %");
		for (Map.Entry<LocalDateTime, Object[]> e : byHour.entrySet()) {
			Object[] r = e.getValue();
			t.row(e.getKey().format(HOUR), r[0], r[1], r[2], r[3]);
		}
		return t;
	}

	/// Each server's highest reading of one per-minute sample field (heap in
	/// use, CPU used) per bucket of the window's [Grain], so it reads over
	/// the same range as the call charts beside it. One row per server and
	/// hour or day that has a sample; a server named with its domain when the
	/// scope holds several.
	///
	/// Grouped by the UTC quarter-hour in the database, as [#quarters] does
	/// and for its reason, then folded into the viewer's hours or days here.
	///
	/// @param field  a [ServerSampleRow] reading, e.g. `heapUsedPct`
	/// @param column the result's value column
	private Table platformPeak(EntityManager em, Filter f, String field, String column) {
		// Minutes for a window of minutes: every zone is a whole number of
		// minutes from UTC, so a UTC minute is a local minute.
		boolean minutes = f.grain() == Grain.MINUTE;
		String parts = "EXTRACT(YEAR FROM s.sampledAt), EXTRACT(MONTH FROM s.sampledAt), EXTRACT(DAY FROM s.sampledAt),"
				+ " EXTRACT(HOUR FROM s.sampledAt), " + (minutes ? "EXTRACT(MINUTE FROM s.sampledAt)"
						: "FUNCTION('FLOOR', EXTRACT(MINUTE FROM s.sampledAt) / 15)");
		List<Object[]> rows;
		try {
			TypedQuery<Object[]> q = em.createQuery("SELECT s.domain, s.node, " + parts + ", MAX(s." + field + ")"
					+ " FROM ServerSampleRow s WHERE " + sampled("s", f) + " GROUP BY s.domain, s.node, " + parts,
					Object[].class);
			bindSampled(q, f);
			rows = q.getResultList();
		} catch (javax.persistence.PersistenceException noView) {
			rows = Collections.emptyList();
		}
		boolean domains = rows.stream().map(r -> label(r[0])).distinct().count() > 1;
		Map<String, Map<String, Long>> byServer = new TreeMap<>();
		for (Object[] r : rows) {
			if (r[7] == null) {
				continue;
			}
			Instant start = LocalDateTime.of((int) num(r[2]), (int) num(r[3]), (int) num(r[4]), (int) num(r[5]),
					(int) num(r[6]) * (minutes ? 1 : 15)).toInstant(ZoneOffset.UTC);
			String bucket = bucket(start, f);
			String server = domains ? label(r[0]) + "/" + label(r[1]) : label(r[1]);
			byServer.computeIfAbsent(server, k -> new TreeMap<>()).merge(bucket, Math.round(((Number) r[7]).doubleValue()),
					Math::max);
		}
		Table t = new Table(f.grain().column, "server", column);
		byServer.forEach((server, buckets) -> buckets.forEach((bucket, pct) -> t.row(bucket, server, pct)));
		return t;
	}

	// ── agent verdicts ───────────────────────────────────────────────────────

	/// What agents decided about the calls they handled: each outcome and
	/// treatment, how many, and how many numbers were blocked.
	private Table riskVerdicts(EntityManager em, Filter f) {
		List<Object[]> rows = list(em, "SELECT d.outcome, d.treatment, COUNT(d), COUNT(DISTINCT d.agent) "
				+ "FROM DispositionRow d" + where("d", "d.dispositionedAt", f) + " GROUP BY d.outcome, d.treatment",
				f, true);
		Map<String, Long> blocked = new HashMap<>();
		for (Object[] r : list(em, "SELECT d.outcome, d.treatment, COUNT(d) FROM DispositionRow d"
				+ where("d", "d.dispositionedAt", f) + " AND d.blocked = 'true' GROUP BY d.outcome, d.treatment", f,
				true)) {
			blocked.put(label(r[0]) + '\u0000' + label(r[1]), num(r[2]));
		}
		rows.sort(byCountDesc(2));
		Table t = new Table("outcome", "treatment", "calls", "blocked", "agents");
		for (Object[] r : rows) {
			t.row(label(r[0]), label(r[1]), num(r[2]), blocked.getOrDefault(label(r[0]) + '\u0000' + label(r[1]), 0L),
					num(r[3]));
		}
		return t;
	}

	/// The worst band each dispositioned call's risk reached, against the
	/// agent's verdict: whether the score was right.
	///
	/// **The check the risk score has never had.** A band means something only
	/// if SUSPECT calls turn out to be scams more often than CLEAR ones do. The
	/// agent's verdict is the ground truth; a call the agent judged and the
	/// risk tap never scored is counted under `(none)`. One column per outcome
	/// seen, bands worst first.
	private Table riskCalibration(EntityManager em, Filter f) {
		Map<String, Map<String, Long>> grid = new HashMap<>();
		TreeSet<String> outcomes = new TreeSet<>();
		for (Object[] r : list(em, "SELECT r.peakRiskBand, d.outcome, COUNT(d) FROM DispositionRow d, RiskCallRow r"
				+ where("d", "d.dispositionedAt", f) + " AND r.callId = d.callId GROUP BY r.peakRiskBand, d.outcome", f,
				true)) {
			outcomes.add(label(r[1]));
			grid.computeIfAbsent(label(r[0]), k -> new HashMap<>()).merge(label(r[1]), num(r[2]), Long::sum);
		}
		for (Object[] r : list(em, "SELECT d.outcome, COUNT(d) FROM DispositionRow d" + where("d", "d.dispositionedAt", f)
				+ " AND (d.callId IS NULL OR NOT EXISTS (SELECT r FROM RiskCallRow r WHERE r.callId = d.callId))"
				+ " GROUP BY d.outcome", f, true)) {
			outcomes.add(label(r[0]));
			grid.computeIfAbsent(NONE, k -> new HashMap<>()).merge(label(r[0]), num(r[1]), Long::sum);
		}
		List<String> columns = new ArrayList<>();
		columns.add("worst band");
		columns.addAll(outcomes);
		Table t = new Table(columns.toArray(new String[0]));
		List<String> bands = bandsIn(grid.keySet());
		for (String band : bands) {
			List<Object> row = new ArrayList<>();
			row.add(band);
			for (String outcome : outcomes) {
				row.add(grid.get(band).getOrDefault(outcome, 0L));
			}
			t.rows.add(row);
		}
		return t;
	}

	// ── application metrics ─────────────────────────────────────────────────

	/// Empty tiles, not an error, while the views are not installed (see
	/// [#sampleSum]): this one is on the overview.
	private Table metricsSummary(EntityManager em, Filter f) {
		Table t = new Table("applications counting", "counters that moved", "timings", "recordings");
		try {
			Object[] c = this.<Object[]>samples(em, "SELECT COUNT(DISTINCT c.application), COUNT(DISTINCT c.counter) "
					+ "FROM CounterRow c WHERE " + sampled("c", f), f).get(0);
			Object[] m = this.<Object[]>samples(em, "SELECT COUNT(DISTINCT t.timing), SUM(t.recordings) "
					+ "FROM TimingRow t WHERE " + sampled("t", f), f).get(0);
			return t.row(num(c[0]), num(c[1]), num(m[0]), num(m[1]));
		} catch (javax.persistence.PersistenceException noView) {
			return t.row(null, null, null, null);
		}
	}

	/// Every counter an application declares that moved in the window, with
	/// its total and when it last moved: the history of what each application
	/// counts about itself. Ordered by application, then most counted first.
	private Table metricsCounters(EntityManager em, Filter f) {
		List<Object[]> rows = samples(em, "SELECT c.application, c.counter, SUM(c.delta), MAX(c.sampledAt) "
				+ "FROM CounterRow c WHERE " + sampled("c", f) + " GROUP BY c.application, c.counter", f);
		rows.sort(Comparator.comparing((Object[] r) -> label(r[0])).thenComparing(r -> -num(r[2]))
				.thenComparing(r -> label(r[1])));
		Table t = new Table("application", "counter", "total", "last moved");
		for (Object[] r : rows) {
			t.row(label(r[0]), label(r[1]), num(r[2]), stamp(r[3], f));
		}
		return t;
	}

	/// Every timing an application recorded in the window: how many, and their
	/// mean. A mean over the window is exact from the per-sample sums; a
	/// percentile is not, which is why none is shown.
	private Table metricsTimings(EntityManager em, Filter f) {
		List<Object[]> rows = samples(em, "SELECT t.application, t.timing, SUM(t.recordings), SUM(t.sumMillis), "
				+ "MAX(t.sampledAt) FROM TimingRow t WHERE " + sampled("t", f) + " GROUP BY t.application, t.timing", f);
		rows.sort(Comparator.comparing((Object[] r) -> label(r[0])).thenComparing(r -> label(r[1])));
		Table t = new Table("application", "timing", "recordings", "mean ms", "last recorded");
		for (Object[] r : rows) {
			long n = num(r[2]);
			t.row(label(r[0]), label(r[1]), n, n == 0 ? null : round((double) num(r[3]) / n), stamp(r[4], f));
		}
		return t;
	}

	/// Runs a query over the samples, bound to the window alone: they carry no
	/// analytics `cluster_name`, so the sample and domain scopes do not apply.
	@SuppressWarnings("unchecked")
	private <T> List<T> samples(EntityManager em, String jpql, Filter f) {
		javax.persistence.Query q = em.createQuery(jpql);
		bindSampled(q, f);
		return q.getResultList();
	}

	/// The window and domain terms for a per-minute sample (`alias` over
	/// [SampleRow], [ServerSampleRow], [CounterRow] or [TimingRow]). Samples
	/// carry the publishing server's domain, not a `cluster_name`, so
	/// [#where] does not apply to them. Bind with [#bindSampled].
	static String sampled(String alias, Filter f) {
		return sampled(alias, alias + ".sampledAt", alias + ".node", f);
	}

	/// [#sampled] for a row whose time and server are named otherwise: a
	/// configuration change ([ChangeRow]), an operations event ([OpsEventRow]).
	static String sampled(String alias, String timePath, String nodePath, Filter f) {
		return timePath + " >= :since" + (f.bounded() ? " AND " + timePath + " <= :until" : "")
				+ (f.server == null ? "" : " AND " + nodePath + " IN :server")
				+ (f.domain == null ? "" : " AND " + alias + ".domain = :domain")
				+ (f.access == null ? "" : f.access.samplePredicate(alias));
	}

	/// The window's end and the server, for a query whose text names them:
	/// [#where] and [#sampled] add them only when the filter has them, and a
	/// query built by hand may leave them out.
	private static void bindNarrowing(javax.persistence.Query q, Filter f) {
		for (javax.persistence.Parameter<?> p : q.getParameters()) {
			if ("until".equals(p.getName())) {
				q.setParameter("until", f.now);
			} else if ("server".equals(p.getName())) {
				// One server, or a site's servers, comma-separated.
				q.setParameter("server", java.util.Arrays.asList(f.server.split(",")));
			}
		}
	}

	private static void bindSampled(javax.persistence.Query q, Filter f) {
		q.setParameter("since", f.since());
		bindNarrowing(q, f);
		if (f.domain != null) {
			q.setParameter("domain", f.domain);
		}
		if (f.access != null) {
			f.access.bind(q);
		}
	}

	static final String CHAIN_SEPARATOR = " \u00b7 ";

	/// Which applications each call passed through, as counts per combination.
	private Table healthChains(EntityManager em, Filter f) {
		Map<String, Long> byChain = chains(em, f);
		List<String> keys = new ArrayList<>(byChain.keySet());
		keys.sort(Comparator.comparing((String k) -> -byChain.get(k)).thenComparing(k -> k));
		Table t = new Table("applications", "calls");
		for (String k : keys) {
			t.row(k, byChain.get(k));
		}
		return t;
	}

	/// Calls per set of applications that handled them ([#participation]), the
	/// names sorted and joined, so `listener · meetings` is one key.
	private Map<String, Long> chains(EntityManager em, Filter f) {
		Map<String, Long> byChain = new HashMap<>();
		for (TreeSet<String> apps : participation(em, f).values()) {
			byChain.merge(String.join(CHAIN_SEPARATOR, apps), 1L, Long::sum);
		}
		return byChain;
	}

	/// One call recorded as two: the same Vorpal-ID on two call rows born less
	/// than [#SPLIT_MS] apart.
	///
	/// **How it happens.** Every application on a call reports the same birth
	/// instant, read from the X-Vorpal-ID `ts` parameter, and that instant is
	/// part of the call's key. An application that finds no `ts` falls back to
	/// its own clock (`Analytics.getCallStartedAt`), and its events then key a
	/// second row, born when the call reached it. A Vorpal-ID is reused over
	/// time, but never while the first call is up, so two births a minute apart
	/// are the fallback, not reuse.
	private Table healthSplitCalls(EntityManager em, Filter f) {
		List<Object[]> pairs = splitCalls(em, f);
		Table t = new Table("vorpal id", "first row", "second row", "seconds apart", "first application",
				"second application");
		for (Object[] p : pairs.subList(0, Math.min(pairs.size(), 200))) {
			Object[] a = (Object[]) p[0];
			Object[] b = (Object[]) p[1];
			long ms = instant(b[2]).getTime() - instant(a[2]).getTime();
			t.row(label(a[1]), stamp(a[2], f), stamp(b[2], f), round(ms / 1000.0), label(a[3]), label(b[3]));
		}
		return t;
	}

	/// Adjacent rows of one correlator closer than [#SPLIT_MS], newest first.
	private List<Object[]> splitCalls(EntityManager em, Filter f) {
		// Only rows whose correlator has another row in the window: the database
		// narrows the set before it leaves.
		List<Object[]> rows = list(em, "SELECT c.clusterName, c.vorpalId, c.startedAt, c.application FROM CallRow c"
				+ where("c", "c.startedAt", f) + " AND EXISTS (SELECT d FROM CallRow d WHERE d.clusterName = c.clusterName"
				+ " AND d.vorpalId = c.vorpalId AND d.callId <> c.callId AND d.startedAt >= :since)"
				+ " ORDER BY c.clusterName, c.vorpalId, c.startedAt", f, true);
		List<Object[]> pairs = new ArrayList<>();
		for (int i = 1; i < rows.size(); i++) {
			Object[] a = rows.get(i - 1);
			Object[] b = rows.get(i);
			if (Objects.equals(a[0], b[0]) && Objects.equals(a[1], b[1])
					&& instant(b[2]).getTime() - instant(a[2]).getTime() < f.splitMs) {
				pairs.add(new Object[] { a, b });
			}
		}
		pairs.sort(Comparator.comparing((Object[] p) -> -instant(((Object[]) p[0])[2]).getTime()));
		return pairs;
	}

	// ── query plumbing ───────────────────────────────────────────────────────

	/// The scope clause for one alias: the time window (when `timePath` is
	/// given), the sample exclusion, the domain. Always starts " WHERE", so
	/// callers append further conditions with " AND".
	static String where(String alias, String timePath, Filter f) {
		return where(alias, timePath, f, alias);
	}

	/// [#where] for a call joined to its events, with the viewer's access
	/// applied to `accessAlias`, the event row, rather than to the call.
	///
	/// A whole call has no department, so its access rule is a subquery over
	/// `v_events`. Beside a join to `v_events` in the same query, Oracle ADB
	/// estimated that subquery at one row and planned a Cartesian product of
	/// it with every event and every application (rig, 2026-10-11: past an
	/// hour, for a viewer with a department rule). The event row carries its
	/// own department, so the rule needs no subquery there, and it counts
	/// what a department viewer may see: their own part of each call.
	static String where(String alias, String timePath, Filter f, String accessAlias) {
		StringBuilder w = new StringBuilder(" WHERE 1 = 1");
		if (timePath != null) {
			w.append(" AND ").append(timePath).append(" >= :since");
			if (f.bounded()) {
				w.append(" AND ").append(timePath).append(" <= :until");
			}
		}
		// Only a call row names its server; an event-based row is narrowed
		// through the calls it is joined to.
		if (f.server != null && "c".equals(alias)) {
			w.append(" AND c.server IN :server");
		}
		if (!f.includeSample) {
			w.append(" AND (").append(alias).append(".clusterName IS NULL OR ").append(alias)
					.append(".clusterName <> 'sample')");
		}
		if (f.domain != null) {
			w.append(" AND ").append(alias).append(".clusterName = :domain");
		}
		if (f.access != null) {
			w.append(f.access.predicate(accessAlias, !WHOLE_CALLS.contains(accessAlias)));
		}
		if (f.account != null) {
			w.append(" AND ").append(alias).append(".callId IN (SELECT k.callId FROM KeyRow k")
					.append(" WHERE k.keyName = 'account' AND k.keyValue = :account)");
		}
		return w.toString();
	}

	/// The aliases [#where] is given for a whole call ([CallRow] as `c`,
	/// [RiskCallRow] as `s`, [OutcomeRow] as `o`): rows with no department of their own. Every
	/// other alias is an event-based row that carries one.
	private static final Set<String> WHOLE_CALLS = new HashSet<>(Arrays.asList("c", "s", "o"));

	/// A call joined to its events by `callId` also bounds the events by time.
	/// The views' call ids are text, so the join cannot use an index: without
	/// a bound on the events it read every event ever stored (rig 2026-11-30:
	/// `calls.summary` and `calls.by-application` 6.5 s each over 4,000 calls,
	/// against 50 ms for the rest of the Calls report). Ten minutes before
	/// the window: an application can log a call's first event a little before
	/// the call row's start (a transfer's, 2 s).
	static final String EVENTS_FROM = " AND e.occurredAt >= :eventsFrom";

	private static void bind(TypedQuery<?> q, Filter f, boolean windowed) {
		if (windowed) {
			q.setParameter("since", f.since());
		}
		for (javax.persistence.Parameter<?> p : q.getParameters()) {
			if ("eventsFrom".equals(p.getName())) {
				q.setParameter("eventsFrom", new Date(f.since().getTime() - 600_000L));
			}
		}
		bindNarrowing(q, f);
		if (f.domain != null) {
			q.setParameter("domain", f.domain);
		}
		if (f.access != null) {
			f.access.bind(q);
		}
		if (f.account != null) {
			q.setParameter("account", f.account);
		}
	}

	private static List<Object[]> list(EntityManager em, String jpql, Filter f, boolean windowed) {
		TypedQuery<Object[]> q = em.createQuery(jpql, Object[].class);
		bind(q, f, windowed);
		return q.getResultList();
	}

	private static long single(EntityManager em, String jpql, Filter f, boolean windowed) {
		TypedQuery<Long> q = em.createQuery(jpql, Long.class);
		bind(q, f, windowed);
		Long n = q.getSingleResult();
		return n == null ? 0 : n;
	}

	private static long singleSince(EntityManager em, String jpql, Filter f, Date since) {
		TypedQuery<Long> q = em.createQuery(jpql, Long.class);
		bind(q, f, false);
		q.setParameter("since", since);
		Long n = q.getSingleResult();
		return n == null ? 0 : n;
	}

	private Map<String, Long> dayCounts(EntityManager em, String timePath, String aggregate, String from,
			String alias, Filter f, List<String> types) {
		return dayCounts(em, timePath, aggregate, from, alias, f, types, "");
	}

	/// A summable aggregate per calendar day in the viewer's zone, folded from
	/// [#quarters]. A count or a sum only: a distinct count or an average does
	/// not add up across quarters.
	private Map<String, Long> dayCounts(EntityManager em, String timePath, String aggregate, String from,
			String alias, Filter f, List<String> types, String extra) {
		Map<String, Long> byDay = new TreeMap<>();
		for (Map.Entry<Instant, Object[]> e : quarters(em, timePath, aggregate, from,
				where(alias, timePath, f) + extra
						+ (types == null ? "" : " AND LOWER(" + alias + ".eventType) IN :types"),
				f, true, types).entrySet()) {
			byDay.merge(day(e.getKey(), f), num(e.getValue()[0]), Long::sum);
		}
		return byDay;
	}

	/// A count or sum per hour in the viewer's zone, folded from [#quarters].
	private Map<LocalDateTime, Long> hourCounts(EntityManager em, String timePath, String aggregate, String from,
			String alias, Filter f) {
		Map<LocalDateTime, Long> byHour = new TreeMap<>();
		for (Map.Entry<Instant, Object[]> e : quarters(em, timePath, aggregate, from, where(alias, timePath, f), f,
				true).entrySet()) {
			byHour.merge(hour(e.getKey(), f), num(e.getValue()[0]), Long::sum);
		}
		return byHour;
	}

	private Map<Instant, Object[]> quarters(EntityManager em, String timePath, String aggregates, String from,
			String where, Filter f, boolean scoped) {
		return quarters(em, timePath, aggregates, from, where, f, scoped, null);
	}

	/// Aggregates per UTC quarter-hour, keyed by the instant each quarter starts.
	///
	/// **Why quarters.** The database holds UTC and is never told the viewer's
	/// zone: JPQL has no portable way to shift a timestamp, and each database's
	/// own way differs. Every zone in use sits a whole number of quarter-hours
	/// from UTC (India +5:30, Nepal +5:45), so no quarter straddles a local hour
	/// or day, and [#day] and [#hour] can cut either here, exactly. A month is
	/// under 3,000 rows.
	///
	/// @param where  the `WHERE` clause, with `:since` and, when `scoped`, the
	///               sample and domain terms ([#where])
	/// @param scoped whether to bind the domain as well as the window
	/// @param types  bound to `:types` when not null
	private Map<Instant, Object[]> quarters(EntityManager em, String timePath, String aggregates, String from,
			String where, Filter f, boolean scoped, List<String> types) {
		String parts = "EXTRACT(YEAR FROM " + timePath + "), EXTRACT(MONTH FROM " + timePath + "), EXTRACT(DAY FROM "
				+ timePath + "), EXTRACT(HOUR FROM " + timePath + "), FUNCTION('FLOOR', EXTRACT(MINUTE FROM "
				+ timePath + ") / 15)";
		TypedQuery<Object[]> q = em.createQuery("SELECT " + parts + ", " + aggregates + " FROM " + from + where
				+ " GROUP BY " + parts, Object[].class);
		if (scoped) {
			bind(q, f, true);
		} else {
			bindSampled(q, f);
		}
		if (types != null) {
			q.setParameter("types", types);
		}
		Map<Instant, Object[]> byQuarter = new HashMap<>();
		for (Object[] r : q.getResultList()) {
			Instant start = LocalDateTime.of((int) num(r[0]), (int) num(r[1]), (int) num(r[2]), (int) num(r[3]),
					(int) num(r[4]) * 15).toInstant(ZoneOffset.UTC);
			byQuarter.put(start, Arrays.copyOfRange(r, 5, r.length));
		}
		return byQuarter;
	}

	/// The viewer's calendar day an instant falls on, as `yyyy-MM-dd`.
	private static String day(Instant at, Filter f) {
		return LocalDate.ofInstant(at, f.zone).format(DAY);
	}

	/// The viewer's hour an instant falls in.
	private static LocalDateTime hour(Instant at, Filter f) {
		return LocalDateTime.ofInstant(at, f.zone).withMinute(0).withSecond(0).withNano(0);
	}

	/// The chart bucket an instant falls in, at the window's [Grain]: a day
	/// as `yyyy-MM-dd`, anything finer as `yyyy-MM-dd HH:mm` from its start.
	static String bucket(Instant at, Filter f) {
		Grain g = f.grain();
		if (g == Grain.DAY) {
			return day(at, f);
		}
		LocalDateTime t = LocalDateTime.ofInstant(at, f.zone).withSecond(0).withNano(0);
		return t.withMinute(t.getMinute() / g.minutes * g.minutes).format(MINUTE);
	}

	/// Every bucket of the window in order, so a quiet stretch shows as a gap
	/// rather than the bars closing ranks.
	static List<String> buckets(Filter f) {
		Grain g = f.grain();
		List<String> out = new ArrayList<>();
		if (g == Grain.DAY) {
			LocalDate end = LocalDate.ofInstant(f.now.toInstant(), f.zone);
			for (LocalDate d = LocalDate.ofInstant(f.since().toInstant(), f.zone); !d.isAfter(end); d = d.plusDays(1)) {
				out.add(d.format(DAY));
			}
			return out;
		}
		LocalDateTime t = LocalDateTime.ofInstant(f.since().toInstant(), f.zone).withSecond(0).withNano(0);
		t = t.withMinute(t.getMinute() / g.minutes * g.minutes);
		LocalDateTime end = LocalDateTime.ofInstant(f.now.toInstant(), f.zone);
		for (; !t.isAfter(end); t = t.plusMinutes(g.minutes)) {
			out.add(t.format(MINUTE));
		}
		return out;
	}

	/// A timestamp from a query result as the instant it stands for. A column
	/// selected through its entity attribute arrives converted ([UtcTimestamp]);
	/// one under an aggregate such as `MAX` may arrive as the raw column.
	private static Date instant(Object o) {
		return UtcTimestamp.fromDb(o);
	}

	private static Object higher(Object a, Object b) {
		if (a == null) {
			return b;
		}
		if (b == null) {
			return a;
		}
		return ((Number) a).doubleValue() >= ((Number) b).doubleValue() ? a : b;
	}

	/// Every day of the window in order, zero where nothing happened, so a gap
	/// shows as a gap instead of the bars closing ranks.
	private Map<String, Long> fillDays(Map<String, Long> byDay, Filter f) {
		Map<String, Long> all = new LinkedHashMap<>();
		LocalDate end = LocalDate.ofInstant(f.now.toInstant(), f.zone);
		for (LocalDate d = LocalDate.ofInstant(f.since().toInstant(), f.zone); !d.isAfter(end); d = d.plusDays(1)) {
			String key = d.format(DAY);
			all.put(key, byDay.getOrDefault(key, 0L));
		}
		return all;
	}

	/// Midnight today in the viewer's zone.
	private static Date startOfDay(Filter f) {
		return Date.from(LocalDate.ofInstant(f.now.toInstant(), f.zone).atStartOfDay(f.zone).toInstant());
	}

	private Table bandOrdered(Map<String, Long> counts, String bandColumn, String countColumn) {
		Table t = new Table(bandColumn, countColumn);
		for (String band : bandsIn(counts.keySet())) {
			t.row(band, counts.get(band));
		}
		return t;
	}

	/// The bands present, worst first; anything unexpected after them.
	private static List<String> bandsIn(java.util.Set<String> present) {
		List<String> out = new ArrayList<>();
		for (String b : BANDS) {
			if (present.contains(b)) {
				out.add(b);
			}
		}
		List<String> rest = new ArrayList<>(present);
		rest.removeAll(BANDS);
		Collections.sort(rest);
		out.addAll(rest);
		return out;
	}

	private static Comparator<Object[]> byCountDesc(int index) {
		return Comparator.comparing((Object[] r) -> -num(r[index])).thenComparing(r -> label(r[0]));
	}

	private static String weekday(DayOfWeek d) {
		String n = d.name();
		return n.charAt(0) + n.substring(1, 3).toLowerCase();
	}

	static Double median(List<Double> sorted) {
		int n = sorted.size();
		if (n == 0) {
			return null;
		}
		double m = (n % 2 == 1) ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
		return round(m);
	}

	private static long num(Object o) {
		return o == null ? 0 : ((Number) o).longValue();
	}

	private static String label(Object o) {
		return (o == null || o.toString().trim().isEmpty()) ? NONE : o.toString();
	}

	/// A time from a query result, printed in the viewer's zone.
	private static String lastOf(Map<String, Object[]> m, String key, int i, Filter f) {
		Object[] r = m.get(key);
		return r == null ? null : stamp(r[i], f);
	}

	private static String stamp(Object o, Filter f) {
		return o == null ? null : LocalDateTime.ofInstant(instant(o).toInstant(), f.zone).format(STAMP);
	}

	private static Double round(double v) {
		return Math.round(v * 100.0) / 100.0;
	}
}
