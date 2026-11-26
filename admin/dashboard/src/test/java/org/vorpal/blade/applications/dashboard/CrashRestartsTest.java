package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

class CrashRestartsTest {

	private static int crashes(ObjectNode s, String server) {
		return s.path("servers").path(server).path("crashes").size();
	}

	@Test
	void aNewActivationNoAdminStartedIsACrash() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "engine1", 1000, 1500, false);
		assertEquals(0, crashes(s, "engine1"), "the first reading only sets where it starts");
		CrashRestarts.observe(s, "engine1", 1000, 2500, false);
		assertEquals(0, crashes(s, "engine1"), "the same run is no restart");
		CrashRestarts.observe(s, "engine1", 9000, 9500, false);
		assertEquals(1, crashes(s, "engine1"), "rig 2026-11-25: a killed engine1 that Node Manager restarted");
		assertEquals(9000, s.path("servers").path("engine1").path("crashes").get(0).asLong());
	}

	@Test
	void aNewActivationAnAdminStartedIsAChoice() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		CrashRestarts.observe(s, "engine1", 1000, 1500, false);
		CrashRestarts.observe(s, "engine1", 9000, 9500, true);
		assertEquals(0, crashes(s, "engine1"));
	}

	@Test
	void anOldRecordByCountStartsOverByActivation() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		s.with("servers").putObject("engine2").put("count", 10).putArray("crashes");
		CrashRestarts.observe(s, "engine2", 5000, 5500, false);
		assertEquals(0, crashes(s, "engine2"));
		assertEquals(5000, s.path("servers").path("engine2").path("activated").asLong());
	}
}
