package org.vorpal.blade.security.digest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DigestAuthenticatorTest {

	private static final String REALM = "vorpal.net";
	private static final byte[] SECRET = "test-secret".getBytes(StandardCharsets.UTF_8);
	private static final String USER = "alice";
	private static final String PASSWORD = "correct horse";
	private static final String URI = "sip:vorpal.net";

	private final AtomicLong now = new AtomicLong(1_800_000_000L);

	private DigestAuthenticator authenticator(DigestAlgorithm algorithm) {
		String ha1 = algorithm.ha1(USER, REALM, PASSWORD);
		CredentialStore store = u -> u.equals(USER) ? ha1 : null;
		return new DigestAuthenticator(REALM, algorithm, 300, SECRET, List.of(store), now::get);
	}

	private static String nonceOf(DigestAuthenticator.Outcome challenge) {
		return DigestParams.parse(((DigestAuthenticator.Challenge) challenge).value()).get("nonce");
	}

	/// What a phone sends back, computed the way RFC 3261 and RFC 8760 describe.
	private static String response(DigestAlgorithm a, String user, String password, String method, String nonce,
			String nc, String cnonce) {
		String ha1 = a.ha1(user, REALM, password);
		String ha2 = a.hash(method, URI);
		String resp = a.hash(ha1, nonce, nc, cnonce, "auth", ha2);
		return "Digest username=\"" + user + "\", realm=\"" + REALM + "\", nonce=\"" + nonce + "\", uri=\"" + URI
				+ "\", response=\"" + resp + "\", algorithm=" + a.token() + ", cnonce=\"" + cnonce
				+ "\", qop=auth, nc=" + nc;
	}

	@Test
	void noCredentialsDrawsChallenge() {
		DigestAuthenticator.Outcome o = authenticator(DigestAlgorithm.MD5).authenticate(new String[0], "REGISTER");
		DigestAuthenticator.Challenge c = assertInstanceOf(DigestAuthenticator.Challenge.class, o);
		Map<String, String> p = DigestParams.parse(c.value());
		assertEquals(REALM, p.get("realm"));
		assertEquals("MD5", p.get("algorithm"));
		assertEquals("auth", p.get("qop"));
		assertNull(p.get("stale"));
	}

	@Test
	void correctPasswordAuthenticatesEveryAlgorithm() {
		for (DigestAlgorithm a : DigestAlgorithm.values()) {
			DigestAuthenticator auth = authenticator(a);
			String nonce = nonceOf(auth.challenge(false));
			String h = response(a, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
			DigestAuthenticator.Outcome o = auth.authenticate(new String[] { h }, "REGISTER");
			assertEquals(new DigestAuthenticator.Authenticated(USER), o, a.token());
		}
	}

	@Test
	void wrongPasswordIsRefused() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, "wrong", "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Refused.class, auth.authenticate(new String[] { h }, "REGISTER"));
	}

	@Test
	void unknownUserIsRefused() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String h = response(DigestAlgorithm.MD5, "mallory", PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Refused.class, auth.authenticate(new String[] { h }, "REGISTER"));
	}

	@Test
	void responseIsBoundToTheMethod() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Refused.class, auth.authenticate(new String[] { h }, "INVITE"));
	}

	@Test
	void expiredNonceDrawsStaleChallenge() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		now.addAndGet(301);
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		DigestAuthenticator.Challenge c = assertInstanceOf(DigestAuthenticator.Challenge.class,
				auth.authenticate(new String[] { h }, "REGISTER"));
		assertEquals("TRUE", DigestParams.parse(c.value()).get("stale"));
	}

	@Test
	void replayedCountDrawsStaleChallenge() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "INVITE", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Authenticated.class, auth.authenticate(new String[] { h }, "INVITE"));
		DigestAuthenticator.Challenge c = assertInstanceOf(DigestAuthenticator.Challenge.class,
				auth.authenticate(new String[] { h }, "INVITE"));
		assertEquals("TRUE", DigestParams.parse(c.value()).get("stale"));
	}

	@Test
	void higherCountOnTheSameNonceIsAccepted() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String first = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		String second = response(DigestAlgorithm.MD5, USER, PASSWORD, "INVITE", nonce, "00000002", "def");
		assertInstanceOf(DigestAuthenticator.Authenticated.class, auth.authenticate(new String[] { first }, "REGISTER"));
		assertInstanceOf(DigestAuthenticator.Authenticated.class, auth.authenticate(new String[] { second }, "INVITE"));
	}

	@Test
	void forgedResponseDoesNotUseUpTheRealClientsCount() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String forged = response(DigestAlgorithm.MD5, USER, "guess", "REGISTER", nonce, "00000009", "x");
		assertInstanceOf(DigestAuthenticator.Refused.class, auth.authenticate(new String[] { forged }, "REGISTER"));
		String real = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Authenticated.class, auth.authenticate(new String[] { real }, "REGISTER"));
	}

	@Test
	void nonceFromAnotherSecretIsNotOurs() {
		DigestAuthenticator other = new DigestAuthenticator(REALM, DigestAlgorithm.MD5, 300,
				"other".getBytes(StandardCharsets.UTF_8), List.of(u -> null), now::get);
		String nonce = nonceOf(other.challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		DigestAuthenticator.Challenge c = assertInstanceOf(DigestAuthenticator.Challenge.class,
				authenticator(DigestAlgorithm.MD5).authenticate(new String[] { h }, "REGISTER"));
		assertNull(DigestParams.parse(c.value()).get("stale"));
	}

	@Test
	void serversSharingTheSecretAcceptEachOthersNonces() {
		String nonce = nonceOf(authenticator(DigestAlgorithm.MD5).challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Authenticated.class,
				authenticator(DigestAlgorithm.MD5).authenticate(new String[] { h }, "REGISTER"));
	}

	@Test
	void responseInAnotherAlgorithmDrawsChallenge() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.SHA_256);
		String nonce = nonceOf(auth.challenge(false));
		String h = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Challenge.class, auth.authenticate(new String[] { h }, "REGISTER"));
	}

	@Test
	void otherRealmsHeadersAreIgnored() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		String foreign = "Digest username=\"x\", realm=\"carrier.example\", nonce=\"n\", uri=\"" + URI
				+ "\", response=\"0\"";
		String ours = response(DigestAlgorithm.MD5, USER, PASSWORD, "REGISTER", nonce, "00000001", "abc");
		assertInstanceOf(DigestAuthenticator.Authenticated.class,
				auth.authenticate(new String[] { foreign, ours }, "REGISTER"));
	}

	@Test
	void responseWithoutQopIsSingleUse() {
		DigestAuthenticator auth = authenticator(DigestAlgorithm.MD5);
		String nonce = nonceOf(auth.challenge(false));
		DigestAlgorithm a = DigestAlgorithm.MD5;
		String resp = a.hash(a.ha1(USER, REALM, PASSWORD), nonce, a.hash("REGISTER", URI));
		String h = "Digest username=\"" + USER + "\", realm=\"" + REALM + "\", nonce=\"" + nonce + "\", uri=\"" + URI
				+ "\", response=\"" + resp + "\"";
		assertInstanceOf(DigestAuthenticator.Authenticated.class, auth.authenticate(new String[] { h }, "REGISTER"));
		assertInstanceOf(DigestAuthenticator.Challenge.class, auth.authenticate(new String[] { h }, "REGISTER"));
	}

	@Test
	void knownMd5Vector() {
		// RFC 2617 §3.5: Mufasa / "Circle Of Life" in realm testrealm@host.com.
		DigestAlgorithm a = DigestAlgorithm.MD5;
		String ha1 = a.ha1("Mufasa", "testrealm@host.com", "Circle Of Life");
		String ha2 = a.hash("GET", "/dir/index.html");
		assertEquals("6629fae49393a05397450978507c4ef1",
				a.hash(ha1, "dcd98b7102dd2f0e8b11d0f600bfb0c093", "00000001", "0a4f113b", "auth", ha2));
	}

	@Test
	void knownSha256Vector() {
		// RFC 7616 §3.9.1: Mufasa / "Circle of Life" in realm http-auth@example.org.
		DigestAlgorithm a = DigestAlgorithm.SHA_256;
		String ha1 = a.ha1("Mufasa", "http-auth@example.org", "Circle of Life");
		String ha2 = a.hash("GET", "/dir/index.html");
		assertEquals("753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1",
				a.hash(ha1, "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v", "00000001",
						"f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ", "auth", ha2));
	}

	@Test
	void parserHandlesQuotedCommas() {
		Map<String, String> p = DigestParams.parse("Digest username=\"a,b\", uri=\"sip:x;y=\\\"z\\\"\", nc=00000001");
		assertEquals("a,b", p.get("username"));
		assertEquals("sip:x;y=\"z\"", p.get("uri"));
		assertEquals("00000001", p.get("nc"));
	}

	@Test
	void propertiesStoreReloadsOnEdit(@TempDir Path dir) throws Exception {
		Path f = dir.resolve("users.properties");
		Files.writeString(f, "alice=aaa\n");
		PropertiesCredentialStore s = new PropertiesCredentialStore(f);
		assertEquals("aaa", s.ha1("alice"));
		assertNull(s.ha1("bob"));
		Files.writeString(f, "alice=aaa\nbob=bbb\n");
		Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
		assertEquals("bbb", s.ha1("bob"));
	}

	@Test
	void prunesExpiredNonces() {
		Nonces n = new Nonces(SECRET, REALM, 300, now::get);
		String a = n.issue();
		assertTrue(n.use(a, "1"));
		assertEquals(1, n.remembered());
		now.addAndGet(301);
		String b = n.issue();
		assertTrue(n.use(b, "1"));
		assertEquals(1, n.remembered());
		assertFalse(n.use(b, "1"));
	}
}
