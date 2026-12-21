package org.vorpal.blade.applications.phone;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// How often one address may try to sign in, register or reset a password: at most [#LIMIT] tries
/// in [#WINDOW_MS]. The account lock stops guessing one person's password; this stops one source
/// trying many accounts, and keeps the password hashing (half a second a try) from being used to
/// wear the server out.
///
/// Counted in this JVM. The phone app runs on the AdminServer, one server, so this is every try.
final class Throttle {

	static final int LIMIT = 20;
	static final long WINDOW_MS = 10 * 60 * 1000L;

	private static final Map<String, long[]> TRIES = new ConcurrentHashMap<>();

	private Throttle() {
	}

	/// Count a try from `address`; false when it is over `limit` tries in [#WINDOW_MS]. A limit of
	/// zero or less allows everything (`AccountSettings.addressLimit`).
	static boolean allow(String address, int limit) {
		if (limit <= 0) {
			return true;
		}
		long now = System.currentTimeMillis();
		if (TRIES.size() > 10_000) {
			TRIES.entrySet().removeIf((e) -> now - e.getValue()[0] > WINDOW_MS);
		}
		long[] w = TRIES.compute(address == null ? "?" : address, (k, v) -> {
			if (v == null || now - v[0] > WINDOW_MS) {
				return new long[] { now, 1 };
			}
			v[1]++;
			return v;
		});
		return w[1] <= limit;
	}
}
