package org.vorpal.blade.services.fraud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

class ProbeRuleTest {

	private final ProbeRule rule = new ProbeRule(8, 3, 3);

	private static CallRecord call(String source, String dialed, boolean connected, int minute) {
		return new CallRecord(source, dialed, connected, Instant.parse("2026-11-24T06:00:00Z").plusSeconds(60L * minute));
	}

	@Test
	void prefixWalkIsFlagged() {
		List<CallRecord> calls = List.of(
				call("192.0.2.1", "01139065551234", false, 0),
				call("192.0.2.1", "901139065551234", false, 7),
				call("192.0.2.1", "+39065551234", false, 14));
		List<Finding> findings = rule.evaluate(calls);
		assertEquals(1, findings.size());
		Finding f = findings.get(0);
		assertEquals("192.0.2.1", f.source);
		assertEquals("65551234", f.target);
		assertEquals(List.of("011390", "9011390", "+390"), f.prefixes);
		assertEquals(3, f.calls);
		assertEquals(ProbeRule.REASON, f.reason);
	}

	@Test
	void connectedCallsNeverCount() {
		// A person who dials an outside-line digit and gets through is not probing.
		List<CallRecord> calls = List.of(
				call("192.0.2.2", "914155551234", true, 0),
				call("192.0.2.2", "14155551234", true, 1),
				call("192.0.2.2", "+14155551234", true, 2));
		assertTrue(rule.evaluate(calls).isEmpty());
	}

	@Test
	void sameDialStringRepeatedIsNotAProbe() {
		List<CallRecord> calls = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			calls.add(call("192.0.2.3", "0018025551234", false, i));
		}
		assertTrue(rule.evaluate(calls).isEmpty());
	}

	@Test
	void extensionsAndScannersAreNotThisRule() {
		// sipvicious and friends dial 100 or 10000: too short to be a number abroad.
		List<CallRecord> calls = List.of(
				call("192.0.2.4", "100", false, 0),
				call("192.0.2.4", "10000", false, 1),
				call("192.0.2.4", "1000", false, 2),
				call("192.0.2.4", "200", false, 3));
		assertTrue(rule.evaluate(calls).isEmpty());
	}

	@Test
	void callsWithoutSourceOrNumberAreSkipped() {
		List<CallRecord> calls = List.of(
				call(null, "01139065551234", false, 0),
				call("192.0.2.5", null, false, 1));
		assertTrue(rule.evaluate(calls).isEmpty());
	}

	@Test
	void userPartOfRequestUri() {
		assertEquals("+0014692423620", CallRecord.userPart("sip:+0014692423620@192.0.2.1:5060;user=phone"));
		assertEquals("100", CallRecord.userPart("sips:100;ext=1@192.0.2.1"));
		assertNull(CallRecord.userPart("sip:192.0.2.1"));
		assertNull(CallRecord.userPart(null));
	}

	// ── the honeypot replay ─────────────────────────────────────────────────

	/// Sources in the fixture that walked prefixes in front of one number. The
	/// fixture is the SIP honeypot's calls from 2026-11-23 17:50 to 2026-11-24
	/// 11:30 UTC, with addresses and numbers replaced (see its header).
	private static final Set<String> PROBERS = Set.of(
			"198.51.100.23", // 2,354 calls, 11 prefixes on one US number
			"192.0.2.16", // 851 calls, 128 variants
			"192.0.2.22", // 715 calls, 83 variants
			"192.0.2.13", // the Rome probe of 2026-11-23: one call every 7 minutes, a new prefix each
			"203.0.113.12", // 126 calls, 111 variants
			"203.0.113.27"); // 5 calls, 5 prefixes

	@Test
	void honeypotDayFlagsEveryProberAndNothingElse() throws Exception {
		List<CallRecord> calls = fixture();
		Set<String> flagged = new TreeSet<>();
		for (Finding f : rule.evaluate(calls)) {
			flagged.add(f.source);
		}
		assertEquals(new TreeSet<>(PROBERS), flagged);
		// Not flagged, on purpose:
		// 192.0.2.10 is the honeypot's own late-media test (one prefix);
		// 192.0.2.19 dialed four numbers behind only 00 and 011 each, 895 calls,
		// a different shape that needs a rule of its own.
	}

	@Test
	void slidingWindowFlagsEachProberEarly() throws Exception {
		// What the detector sees: a three-hour window, read every five minutes.
		List<CallRecord> calls = fixture();
		Instant start = calls.get(0).at;
		Instant end = calls.get(calls.size() - 1).at;
		Map<String, Instant> firstFlag = new TreeMap<>();
		// The rule needs three calls, so the earliest it can fire is a source's third.
		Map<String, Instant> thirdCall = new TreeMap<>();
		Map<String, Integer> seen = new TreeMap<>();
		for (CallRecord c : calls) {
			if (seen.merge(c.source, 1, Integer::sum) == 3) {
				thirdCall.put(c.source, c.at);
			}
		}
		for (Instant now = start; !now.isAfter(end.plusSeconds(300)); now = now.plusSeconds(300)) {
			Instant from = now.minus(Duration.ofMinutes(180));
			List<CallRecord> window = new ArrayList<>();
			for (CallRecord c : calls) {
				if (!c.at.isBefore(from) && !c.at.isAfter(now)) {
					window.add(c);
				}
			}
			for (Finding f : rule.evaluate(window)) {
				firstFlag.putIfAbsent(f.source, now);
			}
		}
		assertEquals(new TreeSet<>(PROBERS), firstFlag.keySet());
		for (Map.Entry<String, Instant> e : firstFlag.entrySet()) {
			Duration taken = Duration.between(thirdCall.get(e.getKey()), e.getValue());
			System.out.println("flagged " + e.getKey() + " " + taken.toSeconds() + " s after its third call");
			// Flagged by the first pass after the third call: nothing waits for more evidence.
			assertTrue(taken.compareTo(Duration.ofMinutes(5)) <= 0, e.getKey() + " took " + taken);
		}
	}

	static List<CallRecord> fixture() throws Exception {
		List<CallRecord> calls = new ArrayList<>();
		try (BufferedReader r = new BufferedReader(new InputStreamReader(
				ProbeRuleTest.class.getResourceAsStream("/honeypot-calls.txt"), StandardCharsets.UTF_8))) {
			String line;
			while ((line = r.readLine()) != null) {
				if (line.isBlank() || line.startsWith("#")) {
					continue;
				}
				String[] f = line.split("\\|", -1);
				calls.add(new CallRecord(f[1], f[2], Boolean.parseBoolean(f[3]), Instant.parse(f[0])));
			}
		}
		return calls;
	}
}
