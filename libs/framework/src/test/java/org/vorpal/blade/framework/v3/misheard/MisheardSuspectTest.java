package org.vorpal.blade.framework.v3.misheard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.media.manifest.Utterance;

import com.fasterxml.jackson.databind.ObjectMapper;

public class MisheardSuspectTest {

	private static Utterance line(long startMillis, String tokens, String probs) throws Exception {
		String[] t = tokens.split("\\|");
		String[] p = probs.split(" ");
		StringBuilder json = new StringBuilder("{\"tokens\":[");
		StringBuilder stamps = new StringBuilder();
		StringBuilder durs = new StringBuilder();
		for (int i = 0; i < t.length; i++) {
			json.append(i > 0 ? "," : "").append('"').append(t[i]).append('"');
			stamps.append(i > 0 ? "," : "").append(i * 0.2);
			durs.append(i > 0 ? "," : "").append(0.1);
		}
		json.append("],\"ys_log_probs\":[").append(String.join(",", p)).append("],\"timestamps\":[").append(stamps)
				.append("],\"durations\":[").append(durs).append("]}");
		Utterance u = new Utterance();
		u.setStartMillis(startMillis);
		u.setWords(new ObjectMapper().readTree(json.toString()));
		return u;
	}

	@Test
	public void findsTheUnsureWords() throws Exception {
		// "Take silents every morning." with "silents" unsure
		Utterance u = line(1000, " Tak|e| sil|ents| ever|y| morning|.", "-0.35 -0.02 -1.25 -1.06 -0.01 -0.01 -0.02 -0.01");
		List<MisheardSuspect> s = MisheardSuspect.find(u, MisheardSuspect.THRESHOLD);
		assertEquals(1, s.size());
		assertEquals("silents", s.get(0).heard);
		assertEquals(1, s.get(0).word);
		assertEquals(1400, s.get(0).startMillis);
		assertEquals(1700, s.get(0).endMillis);
		assertEquals(-1.25, s.get(0).score, 1e-9);
	}

	@Test
	public void joinsAdjacentWordsAndFoldsThem() throws Exception {
		Utterance u = line(0, " I| take| Zell| Jans|.", "-0.1 -0.1 -0.9 -0.8 -0.1");
		List<MisheardSuspect> s = MisheardSuspect.find(u, -0.7);
		assertEquals("zell jans", s.get(0).heard);
		assertEquals(2, s.get(0).word);
	}

	@Test
	public void leavesOutEverydayWordsDigitsAndLongRuns() throws Exception {
		assertTrue(MisheardSuspect.find(line(0, " No|.", "-1.5 -0.1"), -0.7).isEmpty());
		assertTrue(MisheardSuspect.find(line(0, " Mm|.", "-1.5 -0.1"), -0.7).isEmpty());
		assertTrue(MisheardSuspect.find(line(0, " room| 4B", "-1.5 -1.5"), -0.7).isEmpty());
		assertTrue(MisheardSuspect.find(line(0, " a| b| c| d| e", "-1 -1 -1 -1 -1"), -0.7).isEmpty());
		assertTrue(MisheardSuspect.find(line(0, " Hello", "-0.1"), -0.7).isEmpty());
	}

	@Test
	public void leavesOutProtectedValues() throws Exception {
		Utterance u = line(0, " card| Visakard| then| Humiru", "-0.1 -1.2 -0.1 -1.3");
		Utterance.Redaction r = new Utterance.Redaction();
		r.setKind("card");
		r.setStartMillis(150L);
		r.setEndMillis(350L);
		u.setRedactions(Collections.singletonList(r));
		List<MisheardSuspect> s = MisheardSuspect.find(u, -0.7);
		assertEquals(1, s.size());
		assertEquals("humiru", s.get(0).heard);

		r.setStartMillis(null);
		assertTrue(MisheardSuspect.find(u, -0.7).isEmpty());
	}

	@Test
	public void aListEntryCoversTheWordsItContains() {
		List<Misheard> list = java.util.Arrays.asList(new Misheard("take silents", "take Xeljanz", "en"),
				new Misheard("sakramento", "Sacramento", "es"));
		assertTrue(MisheardSuspects.covered("silents", "en", list));
		assertTrue(MisheardSuspects.covered("silents", "en-US", list));
		assertTrue(!MisheardSuspects.covered("silents", "es", list));
		assertTrue(!MisheardSuspects.covered("sil", "en", list));
		assertTrue(MisheardSuspects.covered("sakramento", "es-MX", list));
	}

	@Test
	public void notMisheardSettlesByDecisionOwnAnswerOrEnoughReviewers() {
		List<MisheardSuspects.Dismissal> one = java.util.Arrays
				.asList(new MisheardSuspects.Dismissal("humiru", "en", "ann", false));
		assertTrue(MisheardSuspects.dismissed("humiru", "en", "ann", 2, one));
		assertTrue(!MisheardSuspects.dismissed("humiru", "en", "bob", 2, one));
		assertTrue(!MisheardSuspects.dismissed("humiru", "es", "ann", 2, one));
		List<MisheardSuspects.Dismissal> two = new java.util.ArrayList<>(one);
		two.add(new MisheardSuspects.Dismissal("humiru", "en", "cid", false));
		assertTrue(MisheardSuspects.dismissed("humiru", "en", "bob", 2, two));
		List<MisheardSuspects.Dismissal> decided = java.util.Arrays
				.asList(new MisheardSuspects.Dismissal("humiru", "en", "lead", true));
		assertTrue(MisheardSuspects.dismissed("humiru", "en", "bob", 2, decided));
	}
}
