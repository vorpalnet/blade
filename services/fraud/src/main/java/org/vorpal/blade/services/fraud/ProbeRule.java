package org.vorpal.blade.services.fraud;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/// The dial-plan probe: one source dials the same number behind several
/// different prefixes and never completes a call.
///
/// A toll-fraud scanner does not know the dial plan of the system it found, so it
/// tries the international access codes and outside-line digits it knows in
/// front of one premium or international number (`011`, `9011`, `00`, `810`,
/// `+`, ...) and waits for a 200 OK. It never sends the ACK: the 200 already
/// told it which prefix routes out. The SIP honeypot recorded this on its first
/// day, one source walking twelve prefixes in front of a Rome number at one
/// call every seven minutes, and the next day four sources doing the same at
/// up to 900 calls an hour.
///
/// The rule groups a window's unconnected calls by source and by the last
/// `suffixDigits` digits dialed, and flags a source once one of its groups has
/// `minPrefixes` distinct prefixes over at least `minCalls` calls. A connected
/// call never counts: a person who dials `9` for an outside line and gets
/// through is not probing. Short dial strings (extensions, `100`) never count
/// either, because they cannot end in `suffixDigits` digits.
///
/// Pure: no clock, no database. [Detector] feeds it a window of calls.
public final class ProbeRule {

	/// The reason stored on a block entry this rule makes.
	public static final String REASON = "fraud:dial-plan-probe";

	private final int suffixDigits;
	private final int minPrefixes;
	private final int minCalls;

	public ProbeRule(int suffixDigits, int minPrefixes, int minCalls) {
		this.suffixDigits = Math.max(4, suffixDigits);
		this.minPrefixes = Math.max(2, minPrefixes);
		this.minCalls = Math.max(1, minCalls);
	}

	/// The sources in `calls` that probed, one finding each (the target with the
	/// most prefixes, when a source probed more than one number), in no
	/// particular order.
	public List<Finding> evaluate(Collection<CallRecord> calls) {
		Map<String, Map<String, Group>> bySource = new HashMap<>();
		for (CallRecord call : calls) {
			if (call.connected || call.source == null || call.dialed == null) {
				continue;
			}
			String target = trailingDigits(call.dialed);
			if (target == null) {
				continue;
			}
			String prefix = call.dialed.substring(0, call.dialed.length() - target.length());
			bySource.computeIfAbsent(call.source, s -> new HashMap<>())
					.computeIfAbsent(target, t -> new Group())
					.add(prefix, call.at);
		}

		List<Finding> findings = new ArrayList<>();
		for (Map.Entry<String, Map<String, Group>> source : bySource.entrySet()) {
			String bestTarget = null;
			Group best = null;
			for (Map.Entry<String, Group> target : source.getValue().entrySet()) {
				Group g = target.getValue();
				if (g.prefixes.size() >= minPrefixes && g.calls >= minCalls
						&& (best == null || g.prefixes.size() > best.prefixes.size())) {
					bestTarget = target.getKey();
					best = g;
				}
			}
			if (best != null) {
				findings.add(new Finding(REASON, source.getKey(), bestTarget, new ArrayList<>(best.prefixes),
						best.calls, best.first, best.last));
			}
		}
		return findings;
	}

	/// The last `suffixDigits` characters of `dialed` when they are all digits;
	/// null when the string is shorter or ends in anything else.
	String trailingDigits(String dialed) {
		int n = dialed.length();
		if (n < suffixDigits) {
			return null;
		}
		for (int i = n - suffixDigits; i < n; i++) {
			char c = dialed.charAt(i);
			if (c < '0' || c > '9') {
				return null;
			}
		}
		return dialed.substring(n - suffixDigits);
	}

	/// One source's calls to one target.
	private static final class Group {
		final LinkedHashSet<String> prefixes = new LinkedHashSet<>();
		int calls;
		Instant first;
		Instant last;

		void add(String prefix, Instant at) {
			prefixes.add(prefix);
			calls++;
			if (at != null) {
				if (first == null || at.isBefore(first)) {
					first = at;
				}
				if (last == null || at.isAfter(last)) {
					last = at;
				}
			}
		}
	}
}
