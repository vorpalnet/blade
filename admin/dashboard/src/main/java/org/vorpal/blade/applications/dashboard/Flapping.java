package org.vorpal.blade.applications.dashboard;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// Counts how often each endpoint or trunk goes down on each server, and says
/// when that is often enough to be flapping.
///
/// A Down clears itself when the thing comes back, so one that goes down and
/// up all night shows under Issues only for the minutes it is down, and an
/// admin who was not watching never sees it. Flapping is the issue that stays:
/// [OpsFeed] raises it as a problem the dashboard owns, and nothing but an
/// admin's Clear closes it. The Clear also resets the count here, so it comes
/// back only if the thing goes down `downs` more times within the window,
/// not on its next blip.
///
/// Only a new Down counts: a Down restating one already open is the same
/// outage. Held in memory: after the dashboard restarts the count starts
/// over, yet a flap already raised stays raised, because it is stored.
final class Flapping {

	private final Map<String, ArrayDeque<Long>> downs = new ConcurrentHashMap<>();

	/// A new Down for `key` at `at`. True when it makes `threshold` Downs
	/// within `windowMs`: the moment to raise the flap, and every Down after
	/// it while it keeps flapping, which only restates the raise.
	boolean down(String key, long at, int threshold, long windowMs) {
		ArrayDeque<Long> times = downs.computeIfAbsent(key, k -> new ArrayDeque<>());
		synchronized (times) {
			times.addLast(at);
			while (!times.isEmpty() && times.peekFirst() <= at - windowMs) {
				times.removeFirst();
			}
			return times.size() >= threshold;
		}
	}

	/// An admin cleared the flap: count from nothing again.
	void reset(String key) {
		downs.remove(key);
	}

	/// The problem key a flap is raised under. The board words a problem with
	/// this prefix `flapping`.
	static String problemKey(String kind, String subject, String node) {
		return "flapping:" + kind + ":" + subject + ":" + node;
	}
}
