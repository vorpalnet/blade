package org.vorpal.blade.applications.phone;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/// Random values handed to a browser (a sign-in cookie, a link in a mail) and the digest the
/// database keeps of each. Only the digest is stored, so whoever reads the tables cannot sign in
/// as anyone or use a link.
final class Secrets {

	private static final SecureRandom RANDOM = new SecureRandom();

	private Secrets() {
	}

	/// 256 random bits, base64url.
	static String random() {
		byte[] b = new byte[32];
		RANDOM.nextBytes(b);
		return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
	}

	/// The SHA-256 of `value`, hex: what the database keeps.
	static String digest(String value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException("SHA-256 is missing from this JDK", e);
		}
	}
}
