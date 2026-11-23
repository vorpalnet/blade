package org.vorpal.blade.services.options;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/// The latency reading over the container's running histogram.
class EngineLatencyTest {

	/// 21 counts: 0–9 ms, 10–19 ms … 190–199 ms, then 200 ms or more.
	private static String[] histogram(int[] counts) {
		return Arrays.stream(counts).mapToObj(String::valueOf).toArray(String[]::new);
	}

	private static int[] counts(int fastest, int slowest) {
		int[] c = new int[21];
		c[0] = fastest;
		c[20] = slowest;
		return c;
	}

	/// The ashburn morning of 2026-11-22: an idle engine, then one INVITE the
	/// meetings application held 245 ms. One slow message in a quiet second is
	/// not overload, and no reading is taken from it.
	@Test
	void oneSlowMessageOnAnIdleEngineIsNoReading() {
		EngineLatency latency = new EngineLatency();
		latency.sample(histogram(counts(1000, 0)));
		assertEquals(-1, latency.sample(histogram(counts(1002, 1))), "two quick and one slow message");
	}

	@Test
	void aBusySecondOfSlowMessagesIsAReading() {
		EngineLatency latency = new EngineLatency();
		latency.sample(histogram(counts(1000, 0)));
		assertEquals(200, latency.sample(histogram(counts(1002, 40))));
		assertEquals(-1, new EngineLatency().sample(histogram(counts(0, 40))), "the first sample has no window yet");
	}

	@Test
	void enoughQuickMessagesReadAsQuick() {
		EngineLatency latency = new EngineLatency();
		latency.sample(histogram(counts(0, 0)));
		assertEquals(0, latency.sample(histogram(counts(EngineLatency.MIN_MESSAGES, 0))));
	}
}
