package org.vorpal.blade.framework.v3.block;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// A signed, versioned set of [FeedEntry] indicators: the block list's
/// antivirus-style update. Whoever runs a honeypot or a fraud desk writes a
/// pack, signs it, and every site that trusts the signing key loads it.
///
/// ## The file
///
/// ```json
/// {
///   "format": 1,
///   "key": "3f1c09a2b47e5d10",
///   "signature": "MEUCIQ...",
///   "pack": "{\"name\":\"scanners\",\"version\":42,\"issued\":\"2026-11-30T00:00:00Z\",\"entries\":[...]}"
/// }
/// ```
///
/// `pack` is the pack's JSON as a string, and `signature` is ECDSA P-256 over
/// SHA-256 of that string's UTF-8 bytes. Signing the exact bytes, rather than
/// a re-serialized object, means no canonical JSON form is needed and the pack
/// stays readable: `jq -r .pack scanners.json | jq` shows every entry.
/// `key` is [#keyId] of the signing key, so a site holding several keys knows
/// which one to try.
///
/// ## The pack
///
/// | Field | |
/// |---|---|
/// | `name` | one word; a site keeps one version of each name |
/// | `version` | a number that grows with each release |
/// | `issued` | ISO-8601 instant |
/// | `expires` | optional instant; past it the whole pack stops applying |
/// | `description` | optional |
/// | `entries` | `[{kind, value, category, confidence, expires?, note?}]` |
///
/// A pack's `expires` is the stale-signature guard: a site whose updates
/// stopped arriving stops blocking on old data instead of blocking forever.
/// An entry without its own `expires` takes the pack's.
///
/// An unsigned file, one signed by an untrusted key, or one whose bytes changed
/// after signing does not load ([#open] throws). There is no partial load: one
/// bad entry refuses the whole pack, since a pack its author did not test is
/// not one to enforce.
public final class FeedPack {

	public static final int FORMAT = 1;
	static final String ALGORITHM = "SHA256withECDSA";
	private static final ObjectMapper JSON = new ObjectMapper();

	public final String name;
	public final long version;
	public final Instant issued;
	/// Null when the pack does not expire.
	public final Instant expires;
	public final String description;
	/// [#keyId] of the key that signed it.
	public final String signedBy;
	public final List<FeedEntry> entries;

	private FeedPack(String name, long version, Instant issued, Instant expires, String description, String signedBy,
			List<FeedEntry> entries) {
		this.name = name;
		this.version = version;
		this.issued = issued;
		this.expires = expires;
		this.description = description;
		this.signedBy = signedBy;
		this.entries = Collections.unmodifiableList(entries);
	}

	/// True until the pack's own expiry.
	public boolean inForce(Instant now) {
		return expires == null || expires.isAfter(now);
	}

	/// The pack in a signed file, once its signature checks out against one of
	/// `trusted`.
	///
	/// @throws IllegalArgumentException naming what is wrong: not a pack file,
	///         an untrusted key, a bad signature, or a bad entry
	public static FeedPack open(String file, Collection<PublicKey> trusted) {
		JsonNode envelope;
		try {
			envelope = JSON.readTree(file);
		} catch (Exception e) {
			throw new IllegalArgumentException("not JSON: " + e.getMessage());
		}
		if (envelope == null || envelope.path("format").asInt() != FORMAT) {
			throw new IllegalArgumentException("not a format " + FORMAT + " pack file");
		}
		String pack = envelope.path("pack").asText(null);
		String signature = envelope.path("signature").asText(null);
		if (pack == null || signature == null) throw new IllegalArgumentException("unsigned");
		String keyId = envelope.path("key").asText("");
		PublicKey key = null;
		for (PublicKey k : trusted) {
			if (keyId(k).equals(keyId)) key = k;
		}
		if (key == null) throw new IllegalArgumentException("signed by a key this site does not trust: " + keyId);
		boolean signed;
		try {
			Signature verify = Signature.getInstance(ALGORITHM);
			verify.initVerify(key);
			verify.update(pack.getBytes(StandardCharsets.UTF_8));
			signed = verify.verify(Base64.getDecoder().decode(signature));
		} catch (GeneralSecurityException | IllegalArgumentException e) {
			signed = false; // not base64, or not an ECDSA signature
		}
		if (!signed) throw new IllegalArgumentException("bad signature");
		return parse(pack, keyId);
	}

	/// The pack's own JSON, already trusted.
	static FeedPack parse(String pack, String signedBy) {
		JsonNode p;
		try {
			p = JSON.readTree(pack);
		} catch (Exception e) {
			throw new IllegalArgumentException("pack is not JSON: " + e.getMessage());
		}
		String name = p.path("name").asText("");
		if (!name.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("bad pack name: " + name);
		if (!p.path("version").canConvertToLong()) throw new IllegalArgumentException("no version");
		List<FeedEntry> entries = new ArrayList<>();
		int i = 0;
		for (JsonNode e : p.path("entries")) {
			try {
				FeedEntry.Kind kind = FeedEntry.Kind.valueOf(e.path("kind").asText(""));
				entries.add(new FeedEntry(kind, e.path("value").asText(null), e.path("category").asText(null),
						e.path("confidence").asInt(-1), instant(e, "expires"), e.path("note").asText(null)));
			} catch (IllegalArgumentException x) {
				throw new IllegalArgumentException(name + " entry " + i + ": " + x.getMessage());
			}
			i++;
		}
		return new FeedPack(name, p.path("version").asLong(), instant(p, "issued"), instant(p, "expires"),
				p.path("description").asText(null), signedBy, entries);
	}

	private static Instant instant(JsonNode node, String field) {
		JsonNode v = node.get(field);
		if (v == null || v.isNull()) return null;
		try {
			return Instant.parse(v.asText());
		} catch (DateTimeParseException e) {
			throw new IllegalArgumentException(field + " is not an ISO-8601 instant: " + v.asText());
		}
	}

	/// A signed pack file for `pack`, the pack's JSON as it should be read.
	/// The pack is parsed first, so a pack that would not load is never signed.
	public static String sign(String pack, PrivateKey key, PublicKey publicKey) throws GeneralSecurityException {
		parse(pack, null);
		Signature s = Signature.getInstance(ALGORITHM);
		s.initSign(key);
		s.update(pack.getBytes(StandardCharsets.UTF_8));
		ObjectNode envelope = JSON.createObjectNode();
		envelope.put("format", FORMAT);
		envelope.put("key", keyId(publicKey));
		envelope.put("signature", Base64.getEncoder().encodeToString(s.sign()));
		envelope.put("pack", pack);
		try {
			return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(envelope);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/// The first 16 hex digits of SHA-256 over the key's X.509 encoding.
	public static String keyId(PublicKey key) {
		try {
			byte[] h = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
			StringBuilder s = new StringBuilder();
			for (int i = 0; i < 8; i++) s.append(String.format("%02x", h[i]));
			return s.toString();
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	/// A public key from its base64 X.509 encoding, the form [#newKeyPair] prints.
	public static PublicKey publicKey(String base64) throws GeneralSecurityException {
		return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
	}

	/// A private key from its base64 PKCS#8 encoding.
	public static PrivateKey privateKey(String base64) throws GeneralSecurityException {
		return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64.trim())));
	}

	/// A new P-256 signing key pair.
	public static KeyPair newKeyPair() throws GeneralSecurityException {
		KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
		g.initialize(new ECGenParameterSpec("secp256r1"));
		return g.generateKeyPair();
	}
}
