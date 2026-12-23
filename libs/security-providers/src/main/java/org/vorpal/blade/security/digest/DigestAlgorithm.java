package org.vorpal.blade.security.digest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/// The digest hash functions of RFC 8760 (SIP) and RFC 7616 (HTTP).
///
/// The `-sess` variants are left out on purpose: they need the client's cnonce to build
/// HA1, so a stored HA1 cannot serve them.
public enum DigestAlgorithm {
	MD5("MD5", "MD5"),
	SHA_256("SHA-256", "SHA-256"),
	SHA_512_256("SHA-512-256", "SHA-512/256");

	private final String token;
	private final String jca;

	DigestAlgorithm(String token, String jca) {
		this.token = token;
		this.jca = jca;
	}

	/// The name as it appears in the `algorithm` parameter.
	public String token() {
		return token;
	}

	/// The algorithm a challenge or response names. A response with no `algorithm`
	/// parameter means MD5 (RFC 3261 §22.4).
	///
	/// @return the algorithm, or null when the name is not one of these
	public static DigestAlgorithm of(String token) {
		if (token == null || token.isEmpty()) {
			return MD5;
		}
		for (DigestAlgorithm a : values()) {
			if (a.token.equalsIgnoreCase(token)) {
				return a;
			}
		}
		return null;
	}

	/// Lowercase hex of the hash of the parts joined by colons.
	public String hash(String... parts) {
		MessageDigest md = newDigest();
		for (int i = 0; i < parts.length; i++) {
			if (i > 0) {
				md.update((byte) ':');
			}
			md.update(parts[i].getBytes(StandardCharsets.UTF_8));
		}
		return HexFormat.of().formatHex(md.digest());
	}

	/// HA1 = H(username:realm:password): what a credential store holds for this algorithm.
	public String ha1(String username, String realm, String password) {
		return hash(username, realm, password);
	}

	private MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance(jca);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(jca + " missing from the JDK", e);
		}
	}
}
