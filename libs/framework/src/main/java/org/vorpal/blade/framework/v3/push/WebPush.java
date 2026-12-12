package org.vorpal.blade.framework.v3.push;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/// Sends a Web Push message to a browser: the standard way to wake a web app whose page is closed.
///
/// A browser that agrees to take pushes hands its app a *subscription*: an HTTPS endpoint at its
/// push service (Apple's, Google's, Mozilla's), and two keys of its own. To push, the server POSTs
/// the message to the endpoint, encrypted to the browser's keys so the push service cannot read it
/// (RFC 8291, `aes128gcm`), and signed with the server's own key pair so the push service knows who
/// sent it (VAPID, RFC 8292). The browser's service worker receives the plaintext.
///
/// Everything here is the JDK: P-256 key agreement, HKDF over HMAC-SHA256, AES-128-GCM, ES256, and
/// `java.net.http`. No library.
///
/// ```
/// WebPush push = new WebPush(publicKey, privateKey, "mailto:ops@example.com");
/// push.send(endpoint, p256dh, auth, "{\"type\":\"call\"}", 30).thenAccept(status -> ...);
/// ```
public final class WebPush {

	private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
	private static final Base64.Decoder B64URL_IN = Base64.getUrlDecoder();
	private static final SecureRandom RANDOM = new SecureRandom();
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	/// Record size advertised in the header: one record holds any message a push service takes.
	private static final int RECORD_SIZE = 4096;

	private final ECPublicKey vapidPublic;
	private final ECPrivateKey vapidPrivate;
	private final byte[] vapidPublicRaw;
	private final String subject;

	/// @param publicKey  the server's VAPID public key: the 65-byte uncompressed P-256 point,
	///                   base64url. The browser subscribed with this same key.
	/// @param privateKey the server's VAPID private key: the 32-byte scalar, base64url
	/// @param subject    who to contact about these pushes, `mailto:` or `https:`; push services
	///                   may refuse a sender without one
	public WebPush(String publicKey, String privateKey, String subject) throws GeneralSecurityException {
		this.vapidPublicRaw = B64URL_IN.decode(publicKey);
		this.vapidPublic = publicKey(vapidPublicRaw);
		this.vapidPrivate = privateKey(B64URL_IN.decode(privateKey));
		this.subject = subject;
	}

	/// A new VAPID key pair, `{publicKey, privateKey}` in the forms the constructor takes: what to
	/// put in configuration once per deployment.
	public static String[] generateKeys() throws GeneralSecurityException {
		KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
		kpg.initialize(new ECGenParameterSpec("secp256r1"));
		KeyPair kp = kpg.generateKeyPair();
		return new String[] { B64URL.encodeToString(raw((ECPublicKey) kp.getPublic())),
				B64URL.encodeToString(fixed(((ECPrivateKey) kp.getPrivate()).getS(), 32)) };
	}

	/// POST `payload` to one subscription. Completes with the push service's HTTP status: 201 means
	/// accepted; 404 and 410 mean the subscription is gone for good and should be forgotten.
	///
	/// @param ttlSeconds how long the push service may hold the message for a phone that is offline;
	///                   for a ringing call, about as long as the caller will wait
	public CompletableFuture<Integer> send(String endpoint, String p256dh, String auth, String payload, int ttlSeconds)
			throws GeneralSecurityException {
		URI uri = URI.create(endpoint);
		byte[] body = encrypt(payload.getBytes(StandardCharsets.UTF_8), B64URL_IN.decode(p256dh),
				B64URL_IN.decode(auth), null, null);
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
				.header("Content-Encoding", "aes128gcm").header("Content-Type", "application/octet-stream")
				.header("TTL", Integer.toString(ttlSeconds)).header("Urgency", "high")
				.header("Authorization", "vapid t=" + vapidJwt(uri) + ", k=" + B64URL.encodeToString(vapidPublicRaw))
				.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
		return HTTP.sendAsync(request, HttpResponse.BodyHandlers.discarding()).thenApply(HttpResponse::statusCode);
	}

	/// The `aes128gcm` body for one message (RFC 8291 section 3, RFC 8188 section 2): a header naming
	/// the salt and our ephemeral public key, then a single record, padding delimiter 0x02.
	///
	/// @param salt      16 random bytes; null to draw them (tests pass a fixed one)
	/// @param ephemeral our one-message key pair; null to make one (tests pass a fixed one)
	static byte[] encrypt(byte[] plaintext, byte[] uaPublicRaw, byte[] authSecret, byte[] salt, KeyPair ephemeral)
			throws GeneralSecurityException {
		if (salt == null) {
			salt = new byte[16];
			RANDOM.nextBytes(salt);
		}
		if (ephemeral == null) {
			KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
			kpg.initialize(new ECGenParameterSpec("secp256r1"));
			ephemeral = kpg.generateKeyPair();
		}
		byte[] asPublicRaw = raw((ECPublicKey) ephemeral.getPublic());

		KeyAgreement ka = KeyAgreement.getInstance("ECDH");
		ka.init(ephemeral.getPrivate());
		ka.doPhase(publicKey(uaPublicRaw), true);
		byte[] ecdhSecret = ka.generateSecret();

		// RFC 8291 3.3: the input keying material mixes in the browser's auth secret and both keys.
		byte[] keyInfo = concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uaPublicRaw, asPublicRaw);
		byte[] ikm = hkdf(authSecret, ecdhSecret, keyInfo, 32);
		// RFC 8188 2.2 and 2.3: the content key and the nonce.
		byte[] cek = hkdf(salt, ikm, "Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), 16);
		byte[] nonce = hkdf(salt, ikm, "Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), 12);

		Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
		gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
		byte[] record = gcm.doFinal(concat(plaintext, new byte[] { 2 }));

		ByteBuffer header = ByteBuffer.allocate(16 + 4 + 1 + asPublicRaw.length);
		header.put(salt).putInt(RECORD_SIZE).put((byte) asPublicRaw.length).put(asPublicRaw);
		return concat(header.array(), record);
	}

	/// The VAPID token: an ES256 JWT naming the push service's origin, an expiry within a day, and us.
	private String vapidJwt(URI endpoint) throws GeneralSecurityException {
		String audience = endpoint.getScheme() + "://" + endpoint.getHost()
				+ (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
		long exp = System.currentTimeMillis() / 1000 + 12 * 3600;
		String header = B64URL.encodeToString("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
		String claims = B64URL.encodeToString(("{\"aud\":\"" + audience + "\",\"exp\":" + exp + ",\"sub\":\""
				+ subject.replace("\"", "") + "\"}").getBytes(StandardCharsets.UTF_8));
		String signingInput = header + "." + claims;
		Signature es256 = Signature.getInstance("SHA256withECDSA");
		es256.initSign(vapidPrivate);
		es256.update(signingInput.getBytes(StandardCharsets.US_ASCII));
		return signingInput + "." + B64URL.encodeToString(derToJose(es256.sign()));
	}

	// ---- primitives ----------------------------------------------------------------------------

	/// HKDF-SHA256 (RFC 5869), extract then expand, for outputs of at most one hash block.
	static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws GeneralSecurityException {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(salt, "HmacSHA256"));
		byte[] prk = mac.doFinal(ikm);
		mac.init(new SecretKeySpec(prk, "HmacSHA256"));
		mac.update(info);
		mac.update((byte) 1);
		return Arrays.copyOf(mac.doFinal(), length);
	}

	private static ECParameterSpec p256() throws GeneralSecurityException {
		AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
		params.init(new ECGenParameterSpec("secp256r1"));
		return params.getParameterSpec(ECParameterSpec.class);
	}

	/// A P-256 public key from its 65-byte uncompressed form (0x04, x, y).
	static ECPublicKey publicKey(byte[] raw) throws GeneralSecurityException {
		if (raw.length != 65 || raw[0] != 4) {
			throw new GeneralSecurityException("not an uncompressed P-256 point");
		}
		ECPoint point = new ECPoint(new BigInteger(1, Arrays.copyOfRange(raw, 1, 33)),
				new BigInteger(1, Arrays.copyOfRange(raw, 33, 65)));
		return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, p256()));
	}

	static ECPrivateKey privateKey(byte[] scalar) throws GeneralSecurityException {
		return (ECPrivateKey) KeyFactory.getInstance("EC")
				.generatePrivate(new ECPrivateKeySpec(new BigInteger(1, scalar), p256()));
	}

	/// The 65-byte uncompressed form of a P-256 public key.
	static byte[] raw(ECPublicKey key) {
		return concat(new byte[] { 4 }, fixed(key.getW().getAffineX(), 32), fixed(key.getW().getAffineY(), 32));
	}

	/// `n` as exactly `size` big-endian bytes.
	private static byte[] fixed(BigInteger n, int size) {
		byte[] b = n.toByteArray();
		if (b.length == size) {
			return b;
		}
		byte[] out = new byte[size];
		if (b.length > size) {
			System.arraycopy(b, b.length - size, out, 0, size);
		} else {
			System.arraycopy(b, 0, out, size - b.length, b.length);
		}
		return out;
	}

	/// The JDK signs ECDSA as DER; a JWT wants the two 32-byte integers side by side.
	static byte[] derToJose(byte[] der) {
		int offset = 2;
		if ((der[1] & 0x80) != 0) {
			offset += der[1] & 0x7f;
		}
		int rLen = der[offset + 1];
		BigInteger r = new BigInteger(1, Arrays.copyOfRange(der, offset + 2, offset + 2 + rLen));
		int sStart = offset + 2 + rLen;
		int sLen = der[sStart + 1];
		BigInteger s = new BigInteger(1, Arrays.copyOfRange(der, sStart + 2, sStart + 2 + sLen));
		return concat(fixed(r, 32), fixed(s, 32));
	}

	private static byte[] concat(byte[]... parts) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (byte[] p : parts) {
			out.writeBytes(p);
		}
		return out.toByteArray();
	}

	/// For a test or a tool: the public half of a key pair in raw form, base64url.
	static String encodePublic(PublicKey key) {
		return B64URL.encodeToString(raw((ECPublicKey) key));
	}
}
