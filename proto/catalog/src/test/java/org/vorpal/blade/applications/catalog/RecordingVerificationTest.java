package org.vorpal.blade.applications.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.media.manifest.ConversationManifest;
import org.vorpal.blade.framework.v3.media.manifest.PartyLevel;

class RecordingVerificationTest {

	private static final String PATTERN = "record-verify.*";

	private static PartyLevel party(String name, long speech) {
		PartyLevel p = new PartyLevel();
		p.setParty(name);
		p.setHeardMillis(speech == 0 ? 0 : 28_000L);
		p.setSpeechMillis(speech);
		return p;
	}

	private static ConversationManifest call(long millis, PartyLevel... heard) {
		ConversationManifest m = new ConversationManifest();
		m.setConversation("c-1");
		m.setDurationMillis(millis);
		m.setComplete(true);
		m.setHeard(Arrays.asList(heard));
		return m;
	}

	@Test
	void anOrdinaryCallIsNotJudged() {
		assertNull(RecordingVerification.of(call(30_000L), "+15551230000", PATTERN, 20_000L));
		assertNull(RecordingVerification.of(call(30_000L), "record-verify", "", 20_000L));
	}

	@Test
	void bothPartiesHeardSpeakingPasses() {
		assertTrue(RecordingVerification.of(call(30_000L, party("caller", 1_360L), party("callee", 3_920L)),
				"record-verify-1", PATTERN, 20_000L).pass);
	}

	@Test
	void aDeadLegFailsAndSaysWhichParty() {
		RecordingVerification.Verdict v = RecordingVerification.of(
				call(30_000L, party("caller", 1_360L), party("callee", 0L)), "record-verify-1", PATTERN, 20_000L);
		assertFalse(v.pass);
		assertEquals(1, v.reasons.size());
		assertTrue(v.reasons.get(0).startsWith("callee"), v.toString());
	}

	@Test
	void aShortOrUnmeasuredCallFails() {
		RecordingVerification.Verdict v = RecordingVerification.of(call(5_000L), "record-verify", PATTERN, 20_000L);
		assertFalse(v.pass);
		assertEquals(2, v.reasons.size(), v.toString());
	}
}
