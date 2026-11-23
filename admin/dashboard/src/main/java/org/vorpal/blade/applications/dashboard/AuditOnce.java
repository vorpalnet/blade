package org.vorpal.blade.applications.dashboard;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// Which looks at individual calls [AnalyticsServlet] records: the first of
/// each kind within [#REPEAT_MS]. Held in memory on this server; a restart
/// records the next look of each kind again, which errs toward recording.
final class AuditOnce {

	/// How long the same viewer's same request is one look.
	static final long REPEAT_MS = 60 * 60_000L;

	/// `viewer|reports|access|query` → when it was last recorded.
	private static final Map<String, Long> RECORDED = new ConcurrentHashMap<>();

	private AuditOnce() {
	}

	/// Whether this look is to be recorded. Forgets looks older than
	/// [#REPEAT_MS] as it goes, so the map holds one hour's distinct looks.
	static boolean firstLook(String key, long now) {
		RECORDED.values().removeIf(at -> now - at >= REPEAT_MS);
		return RECORDED.putIfAbsent(key, now) == null;
	}
}
