package org.vorpal.blade.services.proxy.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/// The ping passes run on this engine's own thread, keep running through a
/// pass that throws and through config publishes, and stop with the app.
class PingScheduleTest {

	/// The rig, 2026-11-27: engine2's ping chain ran on a SIP timer, moved to
	/// engine1 when engine1 rejoined the cluster, and stopped. A pass must run
	/// on the thread the engine started, and keep running.
	@Test
	void everyPassRunsOnTheEnginesOwnThread() throws Exception {
		List<String> threads = new CopyOnWriteArrayList<>();
		PingSchedule s = new PingSchedule("balancer-ping edge", () -> threads.add(Thread.currentThread().getName()),
				() -> 20L);
		try {
			Thread.sleep(300);
		} finally {
			s.stop();
		}
		assertTrue(threads.size() >= 5, "it keeps pinging: " + threads.size());
		assertTrue(threads.stream().allMatch("balancer-ping edge"::equals), threads.toString());
	}

	@Test
	void aPassThatThrowsDoesNotEndTheCycle() throws Exception {
		AtomicInteger passes = new AtomicInteger();
		PingSchedule s = new PingSchedule("t", () -> {
			passes.incrementAndGet();
			throw new IllegalStateException("bad endpoint");
		}, () -> 20L);
		try {
			Thread.sleep(200);
		} finally {
			s.stop();
		}
		assertTrue(passes.get() >= 3, "passes after a throw: " + passes.get());
	}

	/// A publish storm while passes run leaves one cycle, not one per
	/// publish, and the new interval governs at once.
	@Test
	void publishesLeaveOneCycleAtTheNewInterval() throws Exception {
		AtomicInteger passes = new AtomicInteger();
		AtomicLong interval = new AtomicLong(10_000L);
		PingSchedule s = new PingSchedule("t", passes::incrementAndGet, interval::get);
		try {
			for (int i = 0; i < 50; i++) {
				s.replan(); // still 10 s: nothing runs
			}
			Thread.sleep(100);
			assertEquals(0, passes.get(), "fifty publishes with a 10 s interval ran a pass");

			interval.set(100L);
			for (int i = 0; i < 50; i++) {
				s.replan();
			}
			Thread.sleep(1050);
		} finally {
			s.stop();
		}
		// one cycle at 100 ms makes about ten passes in a second; fifty
		// cycles would make hundreds
		assertTrue(passes.get() >= 7 && passes.get() <= 11, "passes in a second at 100 ms: " + passes.get());
	}

	@Test
	void stopEndsIt() throws Exception {
		AtomicInteger passes = new AtomicInteger();
		PingSchedule s = new PingSchedule("t", passes::incrementAndGet, () -> 20L);
		Thread.sleep(100);
		s.stop();
		s.replan(); // a publish after the undeploy does nothing
		int at = passes.get();
		Thread.sleep(100);
		assertEquals(at, passes.get());
	}
}
