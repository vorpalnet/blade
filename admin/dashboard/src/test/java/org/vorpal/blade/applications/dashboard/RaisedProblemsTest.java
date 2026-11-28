package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// A problem the dashboard raises goes out once, survives the dashboard's
/// restart without going out again, and clears even when its condition ended
/// while the dashboard was down.
class RaisedProblemsTest {

	private final List<String> sent = new ArrayList<>();
	private RaisedProblems.Publisher was;
	private Path dir;

	@BeforeEach
	void record() throws Exception {
		dir = Files.createTempDirectory("raised");
		RaisedProblems.file = dir.resolve("problems.json");
		RaisedProblems.reset();
		was = RaisedProblems.publisher;
		RaisedProblems.publisher = new RaisedProblems.Publisher() {
			@Override
			public void raise(String key, String summary, String open) {
				sent.add("raise " + key + " " + summary);
			}

			@Override
			public void clear(String key) {
				sent.add("clear " + key);
			}
		};
	}

	@AfterEach
	void restore() {
		RaisedProblems.publisher = was;
		RaisedProblems.reset();
	}

	/// The rig, 2026-11-27: the parked-events problem went out again at every
	/// dashboard redeploy.
	@Test
	void aRestartSendsNothingNew() {
		RaisedProblems.raise("bus:parked", "438 events parked", null, null, 1_000L);
		RaisedProblems.raise("bus:parked", "438 events parked", null, null, 61_000L);
		assertEquals(1, sent.size(), "every reading while it holds sends one raise");

		RaisedProblems.reset(); // the dashboard restarts
		RaisedProblems.raise("bus:parked", "438 events parked", null, null, 9_000_000L);
		assertEquals(1, sent.size(), "a restarted dashboard reading the same condition sends nothing");
		assertEquals("1970-01-01T00:00:01Z", RaisedProblems.open().get(0).path("time").asText(),
				"the row keeps the first raise as its age");
	}

	@Test
	void itClearsWhatEndedWhileTheDashboardWasDown() {
		RaisedProblems.raise("stuck:engine1:[ACTIVE] ExecuteThread: '5'", "stuck 700 s", "/blade/logs", null, 1L);
		RaisedProblems.reset();
		assertEquals(List.of("stuck:engine1:[ACTIVE] ExecuteThread: '5'"), RaisedProblems.keys("stuck:engine1:"));
		RaisedProblems.clear("stuck:engine1:[ACTIVE] ExecuteThread: '5'");
		RaisedProblems.clear("stuck:engine1:[ACTIVE] ExecuteThread: '5'");
		assertEquals("clear stuck:engine1:[ACTIVE] ExecuteThread: '5'", sent.get(1));
		assertEquals(2, sent.size(), "a clear goes out once, for a problem on record");
		assertTrue(RaisedProblems.open().isEmpty());
	}

	@Test
	void aRestateTokenSendsItAgainWhenItChanges() {
		RaisedProblems.raise("metaspace:engine0", "922 of 1024 MB (90%)", null, "90", 1L);
		RaisedProblems.raise("metaspace:engine0", "925 of 1024 MB (90%)", null, "90", 2L);
		RaisedProblems.raise("metaspace:engine0", "933 of 1024 MB (91%)", null, "91", 3L);
		assertEquals(2, sent.size(), "each new whole percent, not each MB");
		assertEquals("933 of 1024 MB (91%)", RaisedProblems.open().get(0).path("summary").asText());
	}
}
