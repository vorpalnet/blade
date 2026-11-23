package org.vorpal.blade.services.proxy.balancer;

import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/// The health of one endpoint as THIS node sees it (every node keeps its own
/// independent view — there is no cluster-shared health state). Written by
/// the OPTIONS ping cycle ([OptionsPingCallflow]) and passively by live call
/// dialogs ([InviteCallflow]): a 2xx marks the endpoint up, a 503 marks it down
/// (honoring Retry-After). Routing consults [#isRoutable].
///
/// Beyond the instantaneous state, each endpoint keeps a bounded ring of
/// recent observations (ping and passive, with OPTIONS round-trip times) and
/// live traffic counters — the raw material for the dashboard's sparklines,
/// heartbeat strips, and traffic-share bars. Health objects survive config
/// publishes for endpoint names that still exist (the name is the registry's
/// stable identity; see ProxyBalancerSettingsManager).
public class EndpointHealth implements Serializable {
	private static final long serialVersionUID = 1L;

	public enum Status {
		up, down
	}

	/// Ring capacity: at the default 60s ping interval this is two hours of
	/// pings; bounded so the health JSON and per-node memory stay flat.
	static final int MAX_SAMPLES = 120;

	/// One observation: a ping verdict or a passive mark from a live dialog.
	public static class Sample implements Serializable {
		private static final long serialVersionUID = 1L;

		/// Epoch millis of the observation.
		public final long time;
		public final boolean up;
		/// OPTIONS round-trip in millis; -1 when not measured (passive marks,
		/// and the locally-generated 408 when nothing answered).
		public final int rttMs;
		/// "ping" (OPTIONS cycle) or "call" (live INVITE dialog).
		public final String source;
		public final String note;

		Sample(long time, boolean up, int rttMs, String source, String note) {
			this.time = time;
			this.up = up;
			this.rttMs = rttMs;
			this.source = source;
			this.note = note;
		}
	}

	private volatile Status status = Status.up;

	/// Epoch millis until which the endpoint asked to be left alone
	/// (503 Retry-After). Null when no backoff is in force.
	private volatile Long downUntil;

	/// Epoch millis of the last observation (ping or live dialog), 0 if never.
	private volatile long lastChecked;

	/// Human-readable cause of the current state, e.g. "OPTIONS 200",
	/// "503 Retry-After 120".
	private volatile String note = "unchecked";

	/// The refusal behind the current down state, "503 Draining" or "503 Busy":
	/// the endpoint answered and asked not to be sent calls, which is not the
	/// same as not answering. The reason phrase is kept because it names the
	/// cause where the server sets one (BLADE's options app answers "Starting",
	/// "Draining" or "Busy"). Null when the endpoint is up or simply silent.
	private volatile String refused;

	/// Most recent measured OPTIONS round-trip in millis, -1 before any.
	private volatile int lastRttMs = -1;

	/// What put the endpoint down: "ping" or "call". Null while it is up.
	private volatile String downSource;

	/// Send time (epoch millis) of the ping whose verdict is in force, 0 before
	/// any. See [#takesPingVerdict].
	private long pingVerdictSentAt;

	/// Recent observations, oldest first; guarded by itself (writers are the
	/// ping timer thread and SIP worker threads — appends are cheap).
	private final ArrayDeque<Sample> samples = new ArrayDeque<>();

	// Live INVITE traffic on this node (see InviteCallflow.trackHealth):
	// every dialog-final response is an attempt; 2xx counts a success;
	// failover-classified failures (408, 480, 404, 5xx, 3xx) count a failover.
	private final AtomicLong attempts = new AtomicLong();
	private final AtomicLong successes = new AtomicLong();
	private final AtomicLong failovers = new AtomicLong();

	/// Should routing offer this endpoint a call right now? A Retry-After
	/// backoff wins until it expires; after expiry the endpoint is probed by
	/// live traffic again (a repeat 503 just renews the backoff).
	public boolean isRoutable(long now) {
		if (downUntil != null) {
			return now >= downUntil;
		}
		return status == Status.up;
	}

	/// May the ping sent at `sentAt` set the state? Not when a ping sent after
	/// it has already answered. Pings overlap: a dead endpoint's OPTIONS times
	/// out about 32 seconds after it went out, by which time a newer ping may
	/// have found the endpoint back. Applying that late 408 would mark a live
	/// endpoint down until the next cycle.
	///
	/// @return true, and remember `sentAt`, when this ping is the newest so far
	public synchronized boolean takesPingVerdict(long sentAt) {
		if (sentAt < pingVerdictSentAt) {
			return false;
		}
		pingVerdictSentAt = sentAt;
		return true;
	}

	/// Clear a down that only a ping can lift, once nothing pings the endpoint.
	/// A ping-made down has no backoff to expire, and routing skips the
	/// endpoint, so no call could mark it up either: without this it stays down
	/// for good after its pings are switched off.
	///
	/// @return true when this changed it from down
	public boolean clearPingDown(String note) {
		if (status == Status.down && downUntil == null && "ping".equals(downSource)) {
			return markUp(note, "config", -1);
		}
		return false;
	}

	/// Record the endpoint alive.
	///
	/// @return true when this changed it from down, the transition
	///         [BalancerEvents] announces
	public boolean markUp(String note, String source, int rttMs) {
		boolean changed = this.status != Status.up;
		this.status = Status.up;
		this.downUntil = null;
		this.refused = null;
		this.downSource = null;
		this.lastChecked = System.currentTimeMillis();
		this.note = note;
		if (rttMs >= 0) {
			this.lastRttMs = rttMs;
		}
		addSample(new Sample(this.lastChecked, true, rttMs, source, note));
		return changed;
	}

	/// Record the endpoint down.
	///
	/// @return true when this changed it from up
	public boolean markDown(String note, Integer retryAfterSeconds, String source, int rttMs) {
		this.refused = null;
		return down(note, retryAfterSeconds, source, rttMs);
	}

	/// Record the endpoint down because it refused: it answered `status` (a
	/// 503) with this reason phrase.
	///
	/// @return true when this changed it from up
	public boolean markRefused(int status, String reason, Integer retryAfterSeconds, String source, int rttMs) {
		this.refused = status + (reason == null || reason.isBlank() ? "" : " " + reason.trim());
		String note = ("ping".equals(source) ? "OPTIONS " : "") + this.refused
				+ (retryAfterSeconds != null && retryAfterSeconds > 0 ? " backoff " + retryAfterSeconds + "s" : "");
		return down(note, retryAfterSeconds, source, rttMs);
	}

	private boolean down(String note, Integer retryAfterSeconds, String source, int rttMs) {
		boolean changed = this.status != Status.down;
		this.status = Status.down;
		this.downSource = source;
		this.lastChecked = System.currentTimeMillis();
		// a plain down CLEARS any old backoff — otherwise a stale, expired
		// downUntil from an earlier 503 would keep isRoutable() true
		this.downUntil = (retryAfterSeconds != null && retryAfterSeconds > 0)
				? this.lastChecked + retryAfterSeconds * 1000L
				: null;
		this.note = note;
		if (rttMs >= 0) {
			this.lastRttMs = rttMs;
		}
		addSample(new Sample(this.lastChecked, false, rttMs, source, note));
		return changed;
	}

	private void addSample(Sample sample) {
		synchronized (samples) {
			samples.addLast(sample);
			while (samples.size() > MAX_SAMPLES) {
				samples.removeFirst();
			}
		}
	}

	/// Copy of the observation ring, oldest first.
	public List<Sample> snapshotSamples() {
		synchronized (samples) {
			return new ArrayList<>(samples);
		}
	}

	public void recordAttempt() {
		attempts.incrementAndGet();
	}

	public void recordSuccess() {
		successes.incrementAndGet();
	}

	public void recordFailover() {
		failovers.incrementAndGet();
	}

	public String getRefused() {
		return refused;
	}

	public Status getStatus() {
		return status;
	}

	public Long getDownUntil() {
		return downUntil;
	}

	public long getLastChecked() {
		return lastChecked;
	}

	public String getNote() {
		return note;
	}

	public int getLastRttMs() {
		return lastRttMs;
	}

	public long getAttempts() {
		return attempts.get();
	}

	public long getSuccesses() {
		return successes.get();
	}

	public long getFailovers() {
		return failovers.get();
	}

}
