package org.vorpal.blade.applications.callflow;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/// The troubleshooting view keeps how a call went and masks who it was about.
class TraceRedactionTest {

	private static final String INVITE = String.join("\r\n",
			"INVITE sip:+15550001111@carrier.example.net;user=phone SIP/2.0",
			"Via: SIP/2.0/UDP 198.51.100.7:5060;branch=z9hG4bK12345678901",
			"From: \"Alice Example\" <sip:+15551234567@carrier.example.net>;tag=88123",
			"To: Bob <tel:+15550001111>",
			"P-Asserted-Identity: <sip:+15551234567@carrier.example.net>",
			"Call-ID: 4567890123@10.1.1.124",
			"CSeq: 1 INVITE",
			"Identity: eyJhbGciOiJFUzI1NiJ9.eyJvcmlnIjp7InRuIjoiMTU1NTEyMzQ1NjcifX0.sig;info=<https://cert.example.net/x.pem>",
			"X-Member-Id: AB12CD",
			"X-Account: 99887766554",
			"Content-Type: multipart/mixed;boundary=unique",
			"",
			"--unique",
			"Content-Type: application/sdp",
			"",
			"v=0",
			"c=IN IP4 203.0.113.30",
			"m=audio 30000 RTP/AVP 0",
			"--unique",
			"Content-Type: application/rs-metadata+xml",
			"",
			"<recording><participant><nameID aor=\"sip:+15551234567@x\"/></participant></recording>",
			"--unique--",
			"");

	@Test
	void whoItWasAboutIsMaskedAndHowItWentIsKept() {
		String v = TraceRedaction.message(INVITE, Arrays.asList("X-Member-Id"));
		assertFalse(v.contains("15551234567"), "the caller's number is nowhere");
		assertFalse(v.contains("15550001111"), "nor the dialed number");
		assertFalse(v.contains("Alice") || v.contains("Bob"), "nor display names");
		assertFalse(v.contains("AB12CD"), "a header named in maskHeaders is masked whole");
		assertFalse(v.contains("99887766554"), "a long run of digits in a custom header is masked");
		assertFalse(v.contains("eyJ"), "the STIR Identity is masked whole");
		assertFalse(v.contains("<recording>"), "a non-SDP part is replaced by its type and size");
		assertTrue(v.startsWith("INVITE sip:•••@carrier.example.net;user=phone SIP/2.0"));
		assertTrue(v.contains("tag=88123"), "From's tag stays");
		assertTrue(v.contains("branch=z9hG4bK12345678901"), "Via is kept as it is");
		assertTrue(v.contains("Call-ID: 4567890123@10.1.1.124"), "Call-ID is kept as it is");
		assertTrue(v.contains("c=IN IP4 203.0.113.30"), "SDP stays, inside multipart too");
		assertTrue(v.contains("application/rs-metadata+xml"), "the masked part still says what it was");
		assertTrue(v.contains("198.51.100.7:5060"), "addresses stay");
		String contact = TraceRedaction.message("INVITE sip:a@b SIP/2.0\r\nContact: <sip:x@h;wlsscid=-229f47197322266c>\r\n", null);
		assertTrue(contact.contains("wlsscid=-229f47197322266c"), "a hexadecimal ID is not a number");
	}

	@Test
	void aRestRequestKeepsItsShape() {
		String post = "POST /tpcc/resources/api/v1/call?to=15550001111 HTTP/1.1\nContent-Type: application/json\n\n{\"from\":\"+15551234567\"}";
		String v = TraceRedaction.message(post, null);
		assertTrue(v.startsWith("POST /tpcc/resources/api/v1/call?to=••• HTTP/1.1"));
		assertFalse(v.contains("15551234567"));
		assertTrue(v.contains("application/json"));
	}
}
