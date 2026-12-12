package org.vorpal.blade.services.webrtc.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// A ring's shape: the callee's address completed and lower-cased, the sender as the socket says,
/// and anything a SIP user part or the four actions cannot carry refused.
public class RingTest {

	@Test
	public void bareUserTakesTheCallersHost() {
		ObjectNode ring = Ring.shape("jeff-test@vorpal.net", "Yolanda-Test", "room-call-1a2b3c4d", "offer");
		assertEquals("yolanda-test@vorpal.net", ring.get("to").asText());
		assertEquals("jeff-test@vorpal.net", ring.get("from").asText());
		assertEquals("room-call-1a2b3c4d", ring.get("room").asText());
		assertEquals("offer", ring.get("action").asText());
	}

	@Test
	public void sipSchemeAndCaseAreDropped() {
		ObjectNode ring = Ring.shape("Jeff-Test@vorpal.net", "sip:Yolanda-Test@Vorpal.net", "room-call-x", "DECLINE");
		assertEquals("yolanda-test@vorpal.net", ring.get("to").asText());
		assertEquals("jeff-test@vorpal.net", ring.get("from").asText());
		assertEquals("decline", ring.get("action").asText());
	}

	@Test
	public void anchorMovesACallIntoARoom() {
		ObjectNode ring = Ring.shape("jeff-test@vorpal.net", "yolanda-test", "room-call-9f8e", "anchor");
		assertEquals("anchor", ring.get("action").asText());
		assertEquals("room-call-9f8e", ring.get("room").asText());
	}

	@Test
	public void refusesWhatARoomOrAddressCannotCarry() {
		assertNull(Ring.shape("a@b", "c@d", "room call", "offer"));
		assertNull(Ring.shape("a@b", "c@d", "../room", "offer"));
		assertNull(Ring.shape("a@b", "c@d\r\nX: y", "room1", "offer"));
		assertNull(Ring.shape("a@b", "c@d", "room1", "steal"));
		assertNull(Ring.shape("a@b", null, "room1", "offer"));
		assertNull(Ring.shape("a@b", "c@d", null, "offer"));
		assertNull(Ring.shape("nohost", "c", "room1", "offer"));
	}
}
