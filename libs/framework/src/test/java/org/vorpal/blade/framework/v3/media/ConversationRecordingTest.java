package org.vorpal.blade.framework.v3.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Collections;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.media.manifest.PartyLevel;

class ConversationRecordingTest {

	private static ConversationRecording open() {
		return ConversationRecording.open(URI.create("oci:test-conversation"), Collections.singletonMap("call", "c1"));
	}

	private static PartyLevel heard(long millis) {
		PartyLevel level = new PartyLevel();
		level.setHeardMillis(millis);
		return level;
	}

	@Test
	void theAudioEndsAtTheLastReportInWhichAPartyWasHeardMore() throws Exception {
		ConversationRecording record = open();
		Thread.sleep(50);
		record.measured("Alice", "Alice", heard(2000));
		Thread.sleep(50);
		record.measured("Bob", "Bob", heard(2000));
		long end = record.millis();
		Thread.sleep(200);
		// The signalling is gone and so is the RTP: reports keep coming, but heard stays put.
		record.measured("Alice", "Alice", heard(2000));
		record.measured("Bob", "Bob", heard(2000));
		long audio = record.audioMillis();
		assertTrue(audio >= 100 && audio <= end, "audio " + audio + " ms, last growth by " + end + " ms");
		assertTrue(record.millis() - audio >= 200, "the dead air after the audio is not counted");
	}

	@Test
	void withNoLevelReportedTheAudioRunsToNow() throws Exception {
		ConversationRecording record = open();
		Thread.sleep(50);
		assertTrue(record.audioMillis() >= 50);
	}

	@Test
	void withLevelsReportedButNobodyHeardThereWasNoAudio() {
		ConversationRecording record = open();
		record.measured("Alice", "Alice", heard(0));
		record.measured("Bob", "Bob", heard(0));
		assertEquals(0L, record.audioMillis());
	}
}
