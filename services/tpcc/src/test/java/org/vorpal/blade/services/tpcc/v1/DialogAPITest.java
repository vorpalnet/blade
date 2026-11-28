package org.vorpal.blade.services.tpcc.v1;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/// The parties a click-to-call names, as its `callStarted` reports them.
class DialogAPITest {

	@Test
	void aPartyIsReportedByItsUserPart() {
		assertEquals("12094400001", DialogAPI.userPart("sip:12094400001@us-east-va.sip.flowroute.com"));
		assertEquals("alice", DialogAPI.userPart("\"Alice\" <sip:alice@example.com;transport=tcp>"));
		assertEquals("+16465550100", DialogAPI.userPart("+16465550100"));
		assertEquals(null, DialogAPI.userPart(null));
	}
}
