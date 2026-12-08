package org.vorpal.blade.framework.v3.media.siprec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

/// An offer shaped like RFC 7866's examples: two audio streams, labelled 1 and 2,
/// each sent by one participant.
class SiprecOfferTest {

	static final String TYPE = "multipart/mixed;boundary=foobar";

	static final String SDP = "v=0\r\no=SRC 2890844526 2890844526 IN IP4 198.51.100.1\r\ns=-\r\nc=IN IP4 198.51.100.1\r\n"
			+ "t=0 0\r\nm=audio 12240 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=label:1\r\na=sendonly\r\n"
			+ "m=audio 12242 RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\na=label:2\r\na=sendonly\r\n";

	static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
			+ "<recording xmlns='urn:ietf:params:xml:ns:recording:1'>\r\n"
			+ "<datamode>complete</datamode>\r\n"
			+ "<session session_id=\"hVpd7YQgRW2nD22h7q60JQ==\"/>\r\n"
			+ "<participant participant_id=\"srfBElmCRp2QB23b7Mpk0w==\">"
			+ "<nameID aor=\"sip:alice@example.com\"><name xml:lang=\"en\">Alice</name></nameID></participant>\r\n"
			+ "<participant participant_id=\"zSfPoSvdSDCmU3A3TRDxAw==\">"
			+ "<nameID aor=\"sip:bob@example.com\"/></participant>\r\n"
			+ "<stream stream_id=\"UAAMm5GRQKSCMVvLyl4rFw==\" session_id=\"hVpd7YQgRW2nD22h7q60JQ==\"><label>1</label></stream>\r\n"
			+ "<stream stream_id=\"i1Pz3to5hGk8fuXl+PbwCw==\" session_id=\"hVpd7YQgRW2nD22h7q60JQ==\"><label>2</label></stream>\r\n"
			+ "<participantstreamassoc participant_id=\"srfBElmCRp2QB23b7Mpk0w==\">"
			+ "<send>UAAMm5GRQKSCMVvLyl4rFw==</send><recv>i1Pz3to5hGk8fuXl+PbwCw==</recv></participantstreamassoc>\r\n"
			+ "<participantstreamassoc participant_id=\"zSfPoSvdSDCmU3A3TRDxAw==\">"
			+ "<send>i1Pz3to5hGk8fuXl+PbwCw==</send><recv>UAAMm5GRQKSCMVvLyl4rFw==</recv></participantstreamassoc>\r\n"
			+ "</recording>\r\n";

	static final String BODY = "--foobar\r\nContent-Type: application/sdp\r\n\r\n" + SDP
			+ "--foobar\r\nContent-Type: application/rs-metadata+xml\r\nContent-Disposition: recording-session\r\n\r\n"
			+ XML + "--foobar--\r\n";

	@Test
	void eachStreamIsSplitIntoItsOwnOffer() {
		SiprecOffer offer = SiprecOffer.parse(BODY, TYPE);
		assertEquals(2, offer.streams());
		assertEquals("1", offer.label(0));
		String one = offer.streamOffer(1);
		assertTrue(one.startsWith("v=0\r\n"), one);
		assertTrue(one.contains("m=audio 12242"), one);
		assertFalse(one.contains("m=audio 12240"), one);
	}

	@Test
	void theMetadataNamesWhoSendsEachStream() {
		SiprecOffer offer = SiprecOffer.parse(BODY, TYPE);
		assertEquals("sip:alice@example.com", offer.sender(0).aor);
		assertEquals("Alice", offer.sender(0).party());
		assertEquals("bob", offer.sender(1).party());
	}

	@Test
	void theAnswerKeepsTheLabelsAndOnlyReceives() {
		SiprecOffer offer = SiprecOffer.parse(BODY, TYPE);
		String a = "v=0\r\no=KMS 1 1 IN IP4 10.1.1.211\r\ns=-\r\nc=IN IP4 10.1.1.211\r\nt=0 0\r\n";
		String answer = offer.answer(Arrays.asList(a + "m=audio 40000 RTP/AVP 0\r\na=sendrecv\r\n",
				a + "m=audio 40002 RTP/AVP 0\r\na=sendrecv\r\n"));
		assertEquals(1, answer.split("o=KMS", -1).length - 1, answer);
		assertTrue(answer.contains("m=audio 40000 RTP/AVP 0\r\na=label:1\r\na=recvonly\r\n"), answer);
		assertTrue(answer.contains("m=audio 40002 RTP/AVP 0\r\na=label:2\r\na=recvonly\r\n"), answer);
		assertFalse(answer.contains("sendrecv"), answer);
	}

	@Test
	void anOfferWithoutMetadataStillSplitsAndHasNoSenders() {
		SiprecOffer offer = SiprecOffer.parse(SDP, "application/sdp");
		assertEquals(2, offer.streams());
		assertNull(offer.sender(0));
	}

	@Test
	void anOfferWithoutSdpOrWithADoctypeIsRefused() {
		assertThrows(IllegalArgumentException.class, () -> SiprecOffer.parse("x", "text/plain"));
		String evil = BODY.replace("<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
				"<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>");
		assertThrows(IllegalArgumentException.class, () -> SiprecOffer.parse(evil, TYPE));
	}
}
