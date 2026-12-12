package org.vorpal.blade.framework.v3.push;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.util.Base64;

import org.junit.jupiter.api.Test;

/// The encryption must be byte-for-byte what RFC 8291 specifies, or every browser's push service
/// throws the message away. Appendix A of the RFC is a worked example with fixed keys and salt.
class WebPushTest {

	private static byte[] b64(String s) {
		return Base64.getUrlDecoder().decode(s);
	}

	@Test
	void matchesTheRfc8291Example() throws Exception {
		KeyPair as = new KeyPair(WebPush.publicKey(b64(
				"BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")),
				WebPush.privateKey(b64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")));
		byte[] body = WebPush.encrypt("When I grow up, I want to be a watermelon".getBytes(StandardCharsets.UTF_8),
				b64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
				b64("BTBZMqHH6r4Tts7J_aSIgg"), b64("DGv6ra1nlYgDCS1FRnbzlw"), as);
		assertEquals("DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzA"
				+ "C8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN",
				Base64.getUrlEncoder().withoutPadding().encodeToString(body));
	}

	@Test
	void signsAVerifiableToken() throws Exception {
		String[] keys = WebPush.generateKeys();
		assertEquals(65, b64(keys[0]).length);
		assertEquals(32, b64(keys[1]).length);
		// A JOSE signature converted back to DER must verify under the public key.
		Signature signer = Signature.getInstance("SHA256withECDSA");
		signer.initSign(WebPush.privateKey(b64(keys[1])));
		signer.update(new byte[] { 1, 2, 3 });
		byte[] jose = WebPush.derToJose(signer.sign());
		assertEquals(64, jose.length);
		Signature verifier = Signature.getInstance("SHA256withECDSA");
		verifier.initVerify(WebPush.publicKey(b64(keys[0])));
		verifier.update(new byte[] { 1, 2, 3 });
		assertTrue(verifier.verify(der(jose)));
	}

	private static byte[] der(byte[] jose) {
		byte[] r = integer(java.util.Arrays.copyOfRange(jose, 0, 32));
		byte[] s = integer(java.util.Arrays.copyOfRange(jose, 32, 64));
		byte[] out = new byte[2 + r.length + s.length];
		out[0] = 0x30;
		out[1] = (byte) (r.length + s.length);
		System.arraycopy(r, 0, out, 2, r.length);
		System.arraycopy(s, 0, out, 2 + r.length, s.length);
		return out;
	}

	private static byte[] integer(byte[] v) {
		byte[] n = new java.math.BigInteger(1, v).toByteArray();
		byte[] out = new byte[2 + n.length];
		out[0] = 0x02;
		out[1] = (byte) n.length;
		System.arraycopy(n, 0, out, 2, n.length);
		return out;
	}
}
