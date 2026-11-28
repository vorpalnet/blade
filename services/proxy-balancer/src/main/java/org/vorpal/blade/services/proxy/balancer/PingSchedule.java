package org.vorpal.blade.services.proxy.balancer;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/// When this engine pings: one daemon thread of its own that runs the ping
/// pass, waits the configured interval, and runs it again.
///
/// Not a SIP timer. A timer lives on an application session, and the
/// container replicates the session and fires its timer on whichever engine
/// owns it. On the rig, 2026-11-27, engine1 rejoined the cluster at 18:11:52;
/// engine2's ping timer fired its next three times in engine1's log and then
/// stopped. engine2 kept routing on its last verdict, "engine1 down", until
/// edge was restarted.
/// Timer affinity did not keep it home. A thread belongs to the engine that
/// started it, so no cluster change can move it.
///
/// The interval is read after every pass, and [#replan] (a config publish)
/// replaces the pending wait with one of the new length. Both run on the
/// schedule's own thread, so a pass and a replan never overlap and there is
/// never more than one wait pending.
///
/// Runs on its own thread, not the container's managed scheduler: a SIP
/// application's startup has no `java:comp` binding for it (as for the
/// options service's `OverloadMonitor`).
final class PingSchedule {

	private static final Logger logger = Logger.getLogger(PingSchedule.class.getName());

	private final ScheduledExecutorService executor;
	private final Runnable pass;
	private final LongSupplier intervalMillis;

	/// The pending wait. Read and written only on the executor's thread.
	private ScheduledFuture<?> next;

	/// Starts the schedule: the first pass runs one interval from now.
	PingSchedule(String name, Runnable pass, LongSupplier intervalMillis) {
		this.pass = pass;
		this.intervalMillis = intervalMillis;
		this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, name);
			t.setDaemon(true);
			return t;
		});
		executor.execute(this::waitAgain);
	}

	/// The interval changed: drop the pending wait and start one of the new
	/// length.
	void replan() {
		try {
			executor.execute(this::waitAgain);
		} catch (java.util.concurrent.RejectedExecutionException stopped) {
			// stopped; nothing to replan
		}
	}

	/// No more passes. The undeploy calls it, so the thread does not outlive
	/// the application.
	void stop() {
		executor.shutdownNow();
	}

	private void waitAgain() {
		if (next != null) {
			next.cancel(false);
		}
		if (!executor.isShutdown()) {
			next = executor.schedule(this::run, intervalMillis.getAsLong(), TimeUnit.MILLISECONDS);
		}
	}

	private void run() {
		try {
			pass.run();
		} catch (Throwable t) {
			// the schedule must survive anything a pass throws
			logger.log(Level.WARNING, "ping pass failed", t);
		}
		next = null;
		waitAgain();
	}
}
