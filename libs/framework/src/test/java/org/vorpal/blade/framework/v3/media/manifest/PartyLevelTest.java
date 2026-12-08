package org.vorpal.blade.framework.v3.media.manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class PartyLevelTest {

	private static PartyLevel level(long heard, double dbfs, long speech, double speechDbfs, double peak) {
		PartyLevel l = new PartyLevel();
		l.setHeardMillis(heard);
		l.setLevelDbfs(dbfs);
		l.setSpeechMillis(speech);
		l.setSpeechDbfs(speechDbfs);
		l.setPeakDbfs(peak);
		return l;
	}

	@Test
	void twoEqualMeasurementsCombineToTheSameLevel() {
		PartyLevel c = PartyLevel.combine("caller",
				List.of(level(1000, -20.0, 500, -15.0, -3.0), level(1000, -20.0, 500, -15.0, -6.0)));
		assertEquals("caller", c.getParty());
		assertEquals(2000, c.getHeardMillis());
		assertEquals(-20.0, c.getLevelDbfs(), 0.05);
		assertEquals(1000, c.getSpeechMillis());
		assertEquals(-15.0, c.getSpeechDbfs(), 0.05);
		assertEquals(-3.0, c.getPeakDbfs(), 0.0001, "the peak is the loudest, not an average");
	}

	@Test
	void levelsAddAsEnergyNotAsDecibels() {
		// Half the time at -20 dBFS and half in silence is 3 dB down, not -70.
		PartyLevel c = PartyLevel.combine("caller",
				List.of(level(1000, -20.0, 1000, -20.0, -3.0), level(1000, PartyLevel.FLOOR_DBFS, 0,
						PartyLevel.FLOOR_DBFS, PartyLevel.FLOOR_DBFS)));
		assertEquals(-23.0, c.getLevelDbfs(), 0.05);
		assertEquals(-20.0, c.getSpeechDbfs(), 0.05, "the silent measurement had no speech to dilute");
	}

	@Test
	void silenceStaysAtTheFloorAndNothingIsNull() {
		PartyLevel c = PartyLevel.combine("callee", List.of(level(5000, PartyLevel.FLOOR_DBFS, 0,
				PartyLevel.FLOOR_DBFS, PartyLevel.FLOOR_DBFS)));
		assertEquals(PartyLevel.FLOOR_DBFS, c.getLevelDbfs());
		assertEquals(PartyLevel.FLOOR_DBFS, c.getSpeechDbfs());
		assertNull(PartyLevel.combine("callee", List.of()));
	}

	@Test
	void aDeadLegIsAnErrorAndAQuietListenerIsOnlyAWarning() {
		ConversationManifest m = new ConversationManifest("conv", "call", Instant.parse("2026-12-06T00:00:00Z"));
		PartyLevel dead = level(20000, PartyLevel.FLOOR_DBFS, 0, PartyLevel.FLOOR_DBFS, PartyLevel.FLOOR_DBFS);
		dead.setParty("callee");
		PartyLevel listener = level(20000, -60.0, 0, PartyLevel.FLOOR_DBFS, -45.0);
		listener.setParty("attendee");
		PartyLevel talker = level(20000, -30.0, 9000, -22.0, -4.0);
		talker.setParty("caller");
		m.setHeard(List.of(dead, listener, talker));

		List<ManifestCheck.Problem> problems = ManifestCheck.check(m);
		ManifestCheck.Problem silent = problems.stream().filter(p -> p.code().equals("party-silent")).findFirst()
				.orElseThrow();
		assertTrue(silent.isError());
		ManifestCheck.Problem quiet = problems.stream().filter(p -> p.code().equals("party-no-speech")).findFirst()
				.orElseThrow();
		assertFalse(quiet.isError());
		assertEquals(2, problems.stream().filter(p -> p.code().startsWith("party-")).count(),
				"the party who spoke is fine");
	}

	@Test
	void theLevelsSurviveTheManifestsJson() throws Exception {
		ConversationManifest m = new ConversationManifest("conv", "call", Instant.parse("2026-12-06T00:00:00Z"));
		PartyLevel talker = level(20000, -30.0, 9000, -22.0, -4.0);
		talker.setParty("caller");
		m.setHeard(List.of(talker));
		ObjectMapper json = new ObjectMapper();
		ConversationManifest after = json.readValue(json.writeValueAsString(m), ConversationManifest.class);
		assertEquals(1, after.getHeard().size());
		assertEquals("caller", after.getHeard().get(0).getParty());
		assertEquals(9000, after.getHeard().get(0).getSpeechMillis());
		assertEquals(-22.0, after.getHeard().get(0).getSpeechDbfs(), 0.0001);
	}
}
