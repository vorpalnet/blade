package org.vorpal.blade.security.digest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/// Signed, self-describing nonces: nothing is stored to issue one.
///
/// A nonce is `base64url(issued seconds · 12 random bytes · HMAC-SHA256 tag)`; the tag covers
/// the first two parts and the realm. Any server holding the same secret can check it, so a
/// retry that lands on another engine still verifies, and a nonce survives no container state
/// because it needs none.
///
/// Replays are refused per server: each accepted nonce remembers the highest nonce count (`nc`)
/// it has seen until the nonce expires, and a response must raise it. A client that sends no
/// `qop` (so no `nc`) may use a nonce once.
final class Nonces {

	enum Check {
		/// Signed by us and unexpired.
		FRESH,
		/// Signed by us but expired or replayed: re-challenge with `stale=true`, so the client
		/// retries with the same password without asking its user.
		STALE,
		/// Not one of ours.
		FORGED
	}

	private static final int RANDOM = 12;
	private static final int TAG = 16;
	private static final int LENGTH = Long.BYTES + RANDOM + TAG;

	private final SecretKeySpec key;
	private final byte[] realm;
	private final long lifetimeSeconds;
	private final LongSupplier clock;
	private final SecureRandom random = new SecureRandom();

	/// Nonce → highest nc accepted; -1 when the nonce was used without qop.
	private final Map<String, Long> seen = new ConcurrentHashMap<>();
	private volatile long lastPrune;

	/// @param secret the HMAC key; servers that must accept each other's nonces share it
	/// @param clock seconds since the epoch
	Nonces(byte[] secret, String realm, long lifetimeSeconds, LongSupplier clock) {
		this.key = new SecretKeySpec(secret, "HmacSHA256");
		this.realm = realm.getBytes(StandardCharsets.UTF_8);
		this.lifetimeSeconds = lifetimeSeconds;
		this.clock = clock;
		this.lastPrune = clock.getAsLong();
	}

	String issue() {
		ByteBuffer b = ByteBuffer.allocate(LENGTH);
		b.putLong(clock.getAsLong());
		byte[] r = new byte[RANDOM];
		random.nextBytes(r);
		b.put(r);
		b.put(tag(b.array(), Long.BYTES + RANDOM));
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b.array());
	}

	/// Checks a nonce's signature and age. Says nothing about replay: see [#use].
	Check check(String nonce) {
		byte[] raw;
		try {
			raw = Base64.getUrlDecoder().decode(nonce);
		} catch (IllegalArgumentException e) {
			return Check.FORGED;
		}
		if (raw.length != LENGTH) {
			return Check.FORGED;
		}
		byte[] expected = tag(raw, Long.BYTES + RANDOM);
		byte[] actual = new byte[TAG];
		System.arraycopy(raw, Long.BYTES + RANDOM, actual, 0, TAG);
		if (!MessageDigest.isEqual(expected, actual)) {
			return Check.FORGED;
		}
		long now = clock.getAsLong();
		long issued = ByteBuffer.wrap(raw).getLong();
		if (now - issued > lifetimeSeconds || issued > now + 5) {
			return Check.STALE;
		}
		return Check.FRESH;
	}

	/// Records a verified response's nonce count. Called only after the response hash
	/// matched, so a forged response cannot use up a count that belongs to the real client.
	///
	/// @param nc the response's nonce count in hex, or null when the response has no qop
	/// @return false when this count (or a higher one) was already used: a replay
	boolean use(String nonce, String nc) {
		prune(clock.getAsLong());
		long count;
		if (nc == null) {
			count = -1;
		} else {
			try {
				count = Long.parseLong(nc, 16);
			} catch (NumberFormatException e) {
				return false;
			}
		}
		boolean[] fresh = { false };
		seen.compute(nonce, (k, last) -> {
			if (last == null || (count >= 0 && count > last)) {
				fresh[0] = true;
				return count;
			}
			return last;
		});
		return fresh[0];
	}

	/// Drops remembered nonces once they are too old to pass the expiry check anyway; runs
	/// at most once per lifetime, on the request thread.
	private void prune(long now) {
		if (now - lastPrune < lifetimeSeconds) {
			return;
		}
		lastPrune = now;
		seen.keySet().removeIf(n -> now - ByteBuffer.wrap(Base64.getUrlDecoder().decode(n)).getLong() > lifetimeSeconds);
	}

	int remembered() {
		return seen.size();
	}

	private byte[] tag(byte[] data, int length) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(key);
			mac.update(data, 0, length);
			mac.update(realm);
			byte[] full = mac.doFinal();
			byte[] t = new byte[TAG];
			System.arraycopy(full, 0, t, 0, TAG);
			return t;
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("HmacSHA256 missing from the JDK", e);
		}
	}
}
