package org.vorpal.blade.services.fraud;

import java.sql.Connection;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import javax.naming.InitialContext;
import javax.sql.DataSource;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.block.BlockEntry;
import org.vorpal.blade.framework.v3.block.BlockList;
import org.vorpal.blade.framework.v3.events.Events;

import inet.ipaddr.IPAddress;
import inet.ipaddr.IPAddressString;

/// One pass every `intervalSeconds`: read the last `windowMinutes` of calls,
/// run the rules, list what they find, and announce each newly listed source as
/// a [#SOURCE_FLAGGED] event.
///
/// Runs on every engine the application is deployed to. [BlockList#flag] makes
/// sure each source is announced by one engine only. With `block` off nothing
/// is written and each engine reports on its own, once per source per
/// `blockDays`.
///
/// A daemon thread of its own that reschedules itself after each pass, like the
/// options service's overload monitor: a SIP application's startup has no
/// `java:comp` binding for the container's managed scheduler.
final class Detector implements Runnable {

	/// The event a newly listed source raises, declared in `WEB-INF/blade-events.json`.
	static final String SOURCE_FLAGGED = "org.vorpal.blade.services.fraud.sourceFlagged";
	static final int SOURCE_FLAGGED_VERSION = 1;

	/// Who a block entry says listed the source.
	static final String MARKED_BY = "fraud";

	private static final Logger fallback = Logger.getLogger(Detector.class.getName());

	/// How the detector announces a source; [Events#publish] on the bus, a list in tests.
	interface Announcer {
		boolean announce(Finding finding, String treatment, boolean blocked, Instant expires);
	}

	private final Supplier<FraudSettings> settings;
	private final CallReader reader = new CallReader();
	private final BlockList blockList = new BlockList(BlockList.Kind.SOURCE);
	private final Announcer announcer;
	/// Report-only mode: when each source was last reported from this engine.
	private final Map<String, Instant> reported = new ConcurrentHashMap<>();

	private ScheduledExecutorService executor;
	private volatile ScheduledFuture<?> next;
	private volatile boolean stopped;
	private volatile String lastProblem;

	Detector(Supplier<FraudSettings> settings, Announcer announcer) {
		this.settings = settings;
		this.announcer = announcer;
	}

	/// Start passes, the first a minute after deploy. Never throws: Fraud
	/// Detection failing to start must not fail the deploy.
	static Detector start(Supplier<FraudSettings> settings) {
		Detector detector = new Detector(settings, Detector::publish);
		try {
			detector.executor = Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "fraud-detector");
				t.setDaemon(true);
				return t;
			});
			detector.next = detector.executor.schedule(detector, 60, TimeUnit.SECONDS);
		} catch (Exception e) {
			log(Level.WARNING, "Fraud - detector not started: " + e);
		}
		return detector;
	}

	void stop() {
		stopped = true;
		ScheduledFuture<?> f = next;
		if (f != null) {
			f.cancel(false);
		}
		if (executor != null) {
			executor.shutdownNow();
		}
	}

	@Override
	public void run() {
		FraudSettings s = settings.get();
		try {
			if (s != null) {
				pass(s, lookup(s.getDataSource()), Instant.now());
			}
		} catch (Throwable t) {
			// One message per distinct failure, not one every pass.
			String problem = String.valueOf(t);
			if (!problem.equals(lastProblem)) {
				lastProblem = problem;
				log(Level.WARNING, "Fraud - pass failed: " + problem);
			}
		} finally {
			if (!stopped) {
				next = executor.schedule(this, (s != null) ? s.interval() : 300, TimeUnit.SECONDS);
			}
		}
	}

	/// One pass at `now`. Returns the sources newly listed (or, report-only,
	/// newly reported).
	List<Finding> pass(FraudSettings s, DataSource ds, Instant now) throws Exception {
		List<Finding> flagged = new ArrayList<>();
		try (Connection c = ds.getConnection()) {
			List<CallRecord> calls = reader.read(c, s.getApplications(),
					now.minus(s.window(), ChronoUnit.MINUTES));
			List<IPAddress> exempt = subnets(s.getExempt());
			List<CallRecord> considered = new ArrayList<>(calls.size());
			for (CallRecord call : calls) {
				if (call.source != null && !exempt(exempt, call.source)) {
					considered.add(call);
				}
			}
			String treatment = s.treatmentOrDefault();
			Instant expires = now.plus(s.days(), ChronoUnit.DAYS);
			for (Finding finding : s.probeRule().evaluate(considered)) {
				boolean announce;
				if (s.blocking()) {
					announce = blockList.flag(c, new BlockEntry(finding.source, treatment, finding.reason,
							finding.detail(256), MARKED_BY, now, expires));
				} else {
					Instant last = reported.get(finding.source);
					announce = last == null || last.isBefore(now.minus(s.days(), ChronoUnit.DAYS));
					if (announce) {
						reported.put(finding.source, now);
					}
				}
				if (announce) {
					flagged.add(finding);
					log(Level.INFO, "Fraud - " + (s.blocking() ? "blocked " : "flagged ") + finding);
					announcer.announce(finding, treatment, s.blocking(), expires);
				}
			}
		}
		lastProblem = null;
		return flagged;
	}

	private static boolean publish(Finding f, String treatment, boolean blocked, Instant expires) {
		return Events.publish(SOURCE_FLAGGED, SOURCE_FLAGGED_VERSION, f.source, data -> {
			data.put("source", f.source);
			data.put("reason", f.reason);
			data.put("target", f.target);
			data.putArray("prefixes").addAll(
					f.prefixes.stream().map(data::textNode).collect(Collectors.toList()));
			data.put("calls", f.calls);
			if (f.first != null) {
				data.put("firstCall", f.first.toString());
			}
			if (f.last != null) {
				data.put("lastCall", f.last.toString());
			}
			data.put("blocked", blocked);
			if (blocked) {
				data.put("treatment", treatment);
				data.put("expiresAt", expires.toString());
			}
		});
	}

	private static DataSource lookup(String jndi) throws Exception {
		if (jndi == null || jndi.isBlank()) {
			throw new IllegalStateException("no dataSource configured");
		}
		return (DataSource) new InitialContext().lookup(jndi);
	}

	static List<IPAddress> subnets(List<String> entries) {
		List<IPAddress> out = new ArrayList<>();
		if (entries != null) {
			for (String entry : entries) {
				IPAddress a = new IPAddressString(entry.trim()).getAddress();
				if (a != null) {
					out.add(a.toPrefixBlock());
				}
			}
		}
		return out;
	}

	static boolean exempt(List<IPAddress> subnets, String source) {
		IPAddress ip = new IPAddressString(source).getAddress();
		if (ip == null) {
			return false;
		}
		for (IPAddress subnet : subnets) {
			if (subnet.contains(ip)) {
				return true;
			}
		}
		return false;
	}

	private static void log(Level level, String message) {
		Logger sip = SettingsManager.getSipLogger();
		(sip != null ? sip : fallback).log(level, message);
	}
}
