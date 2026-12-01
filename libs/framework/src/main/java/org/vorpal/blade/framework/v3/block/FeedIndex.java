package org.vorpal.blade.framework.v3.block;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/// Every [FeedEntry] of the loaded [FeedPack]s, held in memory for matching on
/// the call thread. A lookup is a handful of hash probes and touches no
/// database: at most 15 for a number (one per prefix length), one per range
/// size the packs use for an address, and a scan of the User-Agent texts,
/// which number in the tens.
///
/// An index is immutable and built for one moment: entries already expired
/// are left out, and [#validUntil] is the next expiry, after which the owner
/// builds a new one. A match therefore never checks a clock.
///
/// When two packs list the same value, the entry with the higher confidence
/// is kept.
public final class FeedIndex {

	/// The index with nothing in it.
	public static final FeedIndex EMPTY = build(Collections.emptyList(), Instant.EPOCH);

	private final Map<String, FeedMatch> addresses = new HashMap<>();
	/// Ranges by address length (4 or 16 bytes), then by prefix length, longest first.
	private final Map<Integer, TreeMap<Integer, Map<String, FeedMatch>>> ranges = new HashMap<>();
	private final Map<String, FeedMatch> callers = new HashMap<>();
	private final Map<String, FeedMatch> dialed = new HashMap<>();
	private final List<FeedMatch> userAgents = new ArrayList<>();
	private int size;
	private Instant validUntil;

	private FeedIndex() {
	}

	/// The entries of `packs` in force at `now`.
	public static FeedIndex build(Collection<FeedPack> packs, Instant now) {
		FeedIndex index = new FeedIndex();
		for (FeedPack pack : packs) {
			if (!pack.inForce(now)) continue;
			for (FeedEntry e : pack.entries) {
				Instant expires = (e.expires != null) ? e.expires : pack.expires;
				if (expires != null && !expires.isAfter(now)) continue;
				if (expires != null && (index.validUntil == null || expires.isBefore(index.validUntil))) {
					index.validUntil = expires;
				}
				index.add(new FeedMatch(e, pack.name, pack.version));
			}
		}
		index.userAgents.sort((a, b) -> Integer.compare(b.entry.confidence, a.entry.confidence));
		return index;
	}

	private void add(FeedMatch m) {
		String v = m.entry.value;
		switch (m.entry.kind) {
		case address: {
			int slash = v.indexOf('/');
			if (slash < 0) {
				keep(addresses, v, m);
			} else {
				byte[] net = FeedEntry.literal(v.substring(0, slash));
				int bits = Integer.parseInt(v.substring(slash + 1));
				keep(ranges.computeIfAbsent(net.length, k -> new TreeMap<>(Collections.reverseOrder()))
						.computeIfAbsent(bits, k -> new HashMap<>()), v.substring(0, slash), m);
			}
			break;
		}
		case caller:
			keep(callers, v, m);
			break;
		case dialed:
			keep(dialed, v, m);
			break;
		case userAgent:
			userAgents.add(m);
			size++;
			break;
		}
	}

	private void keep(Map<String, FeedMatch> map, String key, FeedMatch m) {
		FeedMatch old = map.get(key);
		if (old == null) size++;
		if (old == null || m.entry.confidence > old.entry.confidence) map.put(key, m);
	}

	/// How many distinct indicators are in force.
	public int size() {
		return size;
	}

	/// When the soonest entry expires; null when none does.
	public Instant validUntil() {
		return validUntil;
	}

	/// The strongest match for a call, or null. Any argument may be null or
	/// empty. On equal confidence the address wins, then the User-Agent, then
	/// the caller, then the dialed number.
	public FeedMatch match(String address, String caller, String dialedNumber, String userAgent) {
		FeedMatch best = null;
		for (FeedMatch m : new FeedMatch[] { address(address), userAgent(userAgent), caller(caller),
				dialed(dialedNumber) }) {
			if (m != null && (best == null || m.entry.confidence > best.entry.confidence)) best = m;
		}
		return best;
	}

	/// The entry for an address: the exact address, else the narrowest range holding it.
	public FeedMatch address(String raw) {
		byte[] bytes = FeedEntry.literal(raw);
		if (bytes == null) return null;
		FeedMatch exact = addresses.get(FeedEntry.text(bytes));
		if (exact != null) return exact;
		TreeMap<Integer, Map<String, FeedMatch>> byBits = ranges.get(bytes.length);
		if (byBits == null) return null;
		for (Map.Entry<Integer, Map<String, FeedMatch>> r : byBits.entrySet()) {
			FeedMatch m = r.getValue().get(FeedEntry.text(FeedEntry.mask(bytes, r.getKey())));
			if (m != null) return m;
		}
		return null;
	}

	public FeedMatch caller(String raw) {
		return longestPrefix(callers, number(raw));
	}

	public FeedMatch dialed(String raw) {
		return longestPrefix(dialed, number(raw));
	}

	/// The most confident User-Agent entry found in `raw`, compared without case.
	public FeedMatch userAgent(String raw) {
		if (raw == null || raw.isEmpty() || userAgents.isEmpty()) return null;
		String ua = raw.toLowerCase();
		for (FeedMatch m : userAgents) {
			if (ua.contains(m.entry.value)) return m;
		}
		return null;
	}

	private static FeedMatch longestPrefix(Map<String, FeedMatch> map, String digits) {
		if (digits == null || map.isEmpty()) return null;
		for (int n = digits.length(); n > 0; n--) {
			FeedMatch m = map.get(digits.substring(0, n));
			if (m != null) return m;
		}
		return null;
	}

	private static final Pattern DIALABLE = Pattern.compile("\\+?[\\d\\s().-]{1,24}");

	/// A number as a call carries it, in the E.164 digits packs use, or null.
	///
	/// - `+` followed by digits is E.164 already.
	/// - `011` (the North American international prefix) or `00` (most others)
	///   is dropped.
	/// - Ten digits are a North American number and get its country code, 1.
	/// - Anything else is taken as E.164 without the `+`.
	///
	/// A URI or a name is not a number; the pipeline extracts the user part first.
	public static String number(String raw) {
		if (raw == null) return null;
		String t = raw.trim();
		if (!DIALABLE.matcher(t).matches()) return null;
		boolean plus = t.startsWith("+");
		String d = t.replaceAll("\\D", "");
		if (!plus) {
			if (d.startsWith("011")) {
				d = d.substring(3);
			} else if (d.startsWith("00")) {
				d = d.substring(2);
			} else if (d.length() == 10) {
				d = "1" + d;
			}
		}
		return (d.isEmpty() || d.length() > 15) ? null : d;
	}
}
