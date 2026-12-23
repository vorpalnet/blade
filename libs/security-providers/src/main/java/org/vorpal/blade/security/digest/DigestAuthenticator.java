package org.vorpal.blade.security.digest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/// Checks SIP digest responses (RFC 3261 §22, RFC 8760) against stored HA1 values. Holds no
/// WebLogic types, so it runs in a unit test as it runs in the server.
///
/// One realm, one algorithm. A SIP challenge header carries a single challenge, so the server
/// offers one algorithm and accepts responses in that algorithm only.
public final class DigestAuthenticator {

	private static final Logger log = Logger.getLogger(DigestAuthenticator.class.getName());

	/// What to do with a request.
	public sealed interface Outcome {
	}

	/// The response checks out.
	public record Authenticated(String username) implements Outcome {
	}

	/// Send this challenge in a 401 or 407. The value omits the `Digest` scheme name.
	public record Challenge(String value) implements Outcome {
	}

	/// The response names a user we don't know or carries the wrong hash. The asserter refuses
	/// it and the container answers 403. The reason goes to the log, never to the client.
	public record Refused(String reason) implements Outcome {
	}

	private final String realm;
	private final DigestAlgorithm algorithm;
	private final Nonces nonces;
	private final List<CredentialStore> stores;

	/// @param secret the nonce signing key; servers that must accept each other's nonces share it
	/// @param stores read in order; the first that knows the user answers
	public DigestAuthenticator(String realm, DigestAlgorithm algorithm, long nonceLifetimeSeconds, byte[] secret,
			List<CredentialStore> stores) {
		this(realm, algorithm, nonceLifetimeSeconds, secret, stores, () -> System.currentTimeMillis() / 1000);
	}

	DigestAuthenticator(String realm, DigestAlgorithm algorithm, long nonceLifetimeSeconds, byte[] secret,
			List<CredentialStore> stores, LongSupplier clock) {
		if (realm == null || realm.isBlank()) {
			throw new IllegalArgumentException("realm is required");
		}
		this.realm = realm;
		this.algorithm = algorithm;
		this.nonces = new Nonces(secret, realm, nonceLifetimeSeconds, clock);
		this.stores = List.copyOf(stores);
	}

	/// A new challenge.
	///
	/// @param stale true when the client's nonce was ours but expired or used up; the client
	///              then retries with the password it has instead of asking its user
	public Challenge challenge(boolean stale) {
		StringBuilder c = new StringBuilder();
		c.append("realm=\"").append(realm).append('"');
		c.append(", nonce=\"").append(nonces.issue()).append('"');
		c.append(", algorithm=").append(algorithm.token());
		c.append(", qop=\"auth\"");
		if (stale) {
			c.append(", stale=TRUE");
		}
		return new Challenge(c.toString());
	}

	/// Checks the request's credentials.
	///
	/// @param headers the request's `Authorization` (or, for a proxy challenge,
	///                `Proxy-Authorization`) values; a client may send one per realm
	/// @param method the request method, which the response hash covers
	public Outcome authenticate(String[] headers, String method) {
		Map<String, String> p = null;
		if (headers != null) {
			for (String h : headers) {
				Map<String, String> candidate = DigestParams.parse(h);
				if (realm.equals(candidate.get("realm"))) {
					p = candidate;
					break;
				}
			}
		}
		if (p == null) {
			return challenge(false);
		}

		String username = p.get("username");
		String nonce = p.get("nonce");
		String uri = p.get("uri");
		String response = p.get("response");
		if (isEmpty(username) || isEmpty(nonce) || isEmpty(uri) || isEmpty(response)) {
			return challenge(false);
		}
		if (DigestAlgorithm.of(p.get("algorithm")) != algorithm) {
			return challenge(false);
		}

		switch (nonces.check(nonce)) {
			case FORGED:
				return challenge(false);
			case STALE:
				return challenge(true);
			case FRESH:
				break;
		}

		String qop = p.get("qop");
		String nc = p.get("nc");
		String cnonce = p.get("cnonce");
		if (qop != null) {
			if (!qop.equalsIgnoreCase("auth") || isEmpty(nc) || isEmpty(cnonce)) {
				return new Refused("unsupported qop " + qop + " from " + username);
			}
		} else {
			nc = null;
		}

		String ha1;
		try {
			ha1 = lookup(username);
		} catch (Exception e) {
			log.log(Level.WARNING, "credential store failed for " + username, e);
			return new Refused("credential store failed");
		}
		if (ha1 == null) {
			return new Refused("unknown user " + username);
		}

		String ha2 = algorithm.hash(method, uri);
		String expected = qop == null
				? algorithm.hash(ha1.toLowerCase(), nonce, ha2)
				: algorithm.hash(ha1.toLowerCase(), nonce, nc, cnonce, qop.toLowerCase(), ha2);
		if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
				response.toLowerCase().getBytes(StandardCharsets.US_ASCII))) {
			return new Refused("wrong response from " + username);
		}
		if (!nonces.use(nonce, nc)) {
			return challenge(true);
		}
		return new Authenticated(username);
	}

	private String lookup(String username) throws Exception {
		for (CredentialStore s : stores) {
			String ha1 = s.ha1(username);
			if (ha1 != null && !ha1.isBlank()) {
				return ha1.strip();
			}
		}
		return null;
	}

	public String realm() {
		return realm;
	}

	private static boolean isEmpty(String s) {
		return s == null || s.isEmpty();
	}
}
