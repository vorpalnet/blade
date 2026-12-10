package org.vorpal.blade.framework.v3.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import javax.servlet.sip.SipServletMessage;

import org.junit.jupiter.api.Test;

/// [MediaCallflow#sdpOf]: the SDP a message carries, wherever in the body it is, and never a
/// non-SDP body mistaken for an offer.
class SdpOfTest {

	private static final String SDP = "v=0\r\no=- 1 1 IN IP4 192.0.2.1\r\ns=-\r\nc=IN IP4 192.0.2.1\r\nt=0 0\r\n"
			+ "m=audio 4000 RTP/AVP 0\r\n";

	private static SipServletMessage message(String type, String body) {
		return (SipServletMessage) Proxy.newProxyInstance(SdpOfTest.class.getClassLoader(),
				new Class<?>[] { SipServletMessage.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "getContentType":
						return type;
					case "getRawContent":
						return body == null ? null : body.getBytes(StandardCharsets.UTF_8);
					default:
						return null;
					}
				});
	}

	private static String sdpOf(SipServletMessage m) throws IOException {
		byte[] sdp = MediaCallflow.sdpOf(m);
		return sdp == null ? null : new String(sdp, StandardCharsets.UTF_8);
	}

	@Test
	void anSdpBodyIsTheSdp() throws IOException {
		assertEquals(SDP, sdpOf(message("application/sdp", SDP)));
	}

	@Test
	void theSdpPartOfAMultipartBody() throws IOException {
		String body = "--b1\r\nContent-Type: application/sdp\r\n\r\n" + SDP + "\r\n--b1\r\n"
				+ "Content-Type: application/pidf+xml\r\nContent-ID: <loc@example.com>\r\n\r\n<presence/>\r\n--b1--\r\n";
		assertEquals(SDP, sdpOf(message("multipart/mixed;boundary=b1", body)));
	}

	@Test
	void theSdpPartOfANestedMultipart() throws IOException {
		String inner = "--b2\r\nContent-Type: application/sdp\r\n\r\n" + SDP + "\r\n--b2--\r\n";
		String body = "--b1\r\nContent-Type: application/pidf+xml\r\n\r\n<presence/>\r\n--b1\r\n"
				+ "Content-Type: multipart/alternative;boundary=b2\r\n\r\n" + inner + "\r\n--b1--\r\n";
		assertEquals(SDP, sdpOf(message("multipart/mixed;boundary=b1", body)));
	}

	@Test
	void aBodyThatIsNotSdpIsNoOffer() throws IOException {
		assertNull(sdpOf(message("application/isup;version=itu-t92+", "\u0001\u0002")));
		String body = "--b1\r\nContent-Type: application/pidf+xml\r\n\r\n<presence/>\r\n--b1--\r\n";
		assertNull(sdpOf(message("multipart/mixed;boundary=b1", body)));
	}

	@Test
	void noBodyIsNoOffer() throws IOException {
		assertNull(sdpOf(message(null, null)));
		assertNull(sdpOf(message("application/sdp", "")));
	}

	@Test
	void anUnreadableBodyIsAnError() {
		SipServletMessage broken = (SipServletMessage) Proxy.newProxyInstance(SdpOfTest.class.getClassLoader(),
				new Class<?>[] { SipServletMessage.class }, (proxy, method, args) -> {
					if ("getRawContent".equals(method.getName())) {
						throw new IOException("truncated");
					}
					return "application/sdp";
				});
		assertThrows(IOException.class, () -> MediaCallflow.sdpOf(broken));
	}
}
