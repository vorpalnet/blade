package org.vorpal.blade.applications.phone;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/// Password hashing: PBKDF2 with HMAC-SHA256, a random 16-byte salt per password, in the JDK.
///
/// A stored value is `pbkdf2-sha256$<iterations>$<salt>$<hash>` (base64url), so the work factor
/// can rise later without touching old rows: a sign-in checks with the count the row says, and
/// [#stale] tells the caller to store a fresh hash. 600,000 iterations is OWASP's figure for
/// PBKDF2-HMAC-SHA256 (Password Storage Cheat Sheet, 2023); one check costs about half a second of
/// one core, which is why sign-ins are throttled per address as well.
final class Passwords {

	static final int ITERATIONS = 600_000;
	private static final String SCHEME = "pbkdf2-sha256";
	private static final int SALT_BYTES = 16;
	private static final int HASH_BITS = 256;
	private static final SecureRandom RANDOM = new SecureRandom();

	/// The shortest password taken. Length beats rules about symbols (NIST SP 800-63B).
	static final int MIN_LENGTH = 10;

	private Passwords() {
	}

	static String hash(String password) {
		byte[] salt = new byte[SALT_BYTES];
		RANDOM.nextBytes(salt);
		return format(ITERATIONS, salt, derive(password, salt, ITERATIONS));
	}

	/// Whether `password` is the one `stored` was made from. Compares in constant time.
	static boolean matches(String password, String stored) {
		String[] p = (stored == null) ? new String[0] : stored.split("\\$");
		if (p.length != 4 || !SCHEME.equals(p[0]) || password == null) {
			return false;
		}
		int iterations;
		try {
			iterations = Integer.parseInt(p[1]);
		} catch (NumberFormatException e) {
			return false;
		}
		Base64.Decoder b64 = Base64.getUrlDecoder();
		byte[] expected = b64.decode(p[3]);
		return MessageDigest.isEqual(expected, derive(password, b64.decode(p[2]), iterations));
	}

	/// Everything stored for one password: the PBKDF2 hash this application checks, and the SIP
	/// digest HA1s the container checks when a device registers or calls as the account.
	record Hashes(String pbkdf2, String sipHa1Md5, String sipHa1Sha256) {
	}

	/// Every hash of `password` for the account `handle`, with `realm` the SIP digest realm (the realm's
	/// DBMS Digest Identity Asserter's DigestRealmName; a change to either makes the HA1s stale).
	static Hashes hashes(String handle, String realm, String password) {
		return new Hashes(hash(password), ha1("MD5", handle, realm, password), ha1("SHA-256", handle, realm, password));
	}

	/// The digest HA1, `H(user:realm:password)` in lower-case hex (RFC 3261 for MD5, RFC 8760 for SHA-256).
	static String ha1(String algorithm, String user, String realm, String password) {
		try {
			byte[] d = MessageDigest.getInstance(algorithm)
					.digest((user + ":" + realm + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return java.util.HexFormat.of().formatHex(d);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/// Whether `stored` was made with less work than today's: store a new hash at the next sign-in.
	static boolean stale(String stored) {
		String[] p = (stored == null) ? new String[0] : stored.split("\\$");
		return p.length != 4 || !SCHEME.equals(p[0]) || !String.valueOf(ITERATIONS).equals(p[1]);
	}

	/// Why `password` is refused, or null when it is taken.
	static String weakness(String password) {
		if (password == null || password.length() < MIN_LENGTH) {
			return "A password needs at least " + MIN_LENGTH + " characters.";
		}
		if (password.length() > 200) {
			return "A password is at most 200 characters.";
		}
		return null;
	}

	private static byte[] derive(String password, byte[] salt, int iterations) {
		try {
			KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS);
			return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
		} catch (Exception e) {
			throw new IllegalStateException("PBKDF2WithHmacSHA256 is missing from this JDK", e);
		}
	}

	private static String format(int iterations, byte[] salt, byte[] hash) {
		Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
		return SCHEME + "$" + iterations + "$" + b64.encodeToString(salt) + "$" + b64.encodeToString(hash);
	}
}
