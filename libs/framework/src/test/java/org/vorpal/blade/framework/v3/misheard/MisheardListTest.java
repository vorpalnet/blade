package org.vorpal.blade.framework.v3.misheard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class MisheardListTest {

	private static MisheardList list(String... pairs) {
		Misheard[] m = new Misheard[pairs.length / 2];
		for (int i = 0; i < m.length; i++) {
			m[i] = new Misheard(pairs[2 * i], pairs[2 * i + 1]);
		}
		return new MisheardList(Arrays.asList(m));
	}

	@Test
	void findsTheTimedWordsAReplacementCovered() {
		// the timed words as the recognizer wrote them; the replacement noted by the media server
		List<String> words = Arrays.asList("Take", "silents", "every", "morning.");
		List<MisheardList.Hit> hits = list("Take silents", "take Xeljanz").find(words);
		assertEquals(1, hits.size());
		assertEquals(0, hits.get(0).first);
		assertEquals(1, hits.get(0).last);
	}

	@Test
	void aWordHoldingSeveralWordsMatches() {
		List<MisheardList.Hit> hits = list("zell jan s", "Xeljanz").find(Arrays.asList("I", "take", "Zell", "Jan's", "daily"));
		assertEquals(1, hits.size());
		assertEquals(2, hits.get(0).first);
		assertEquals(3, hits.get(0).last);
	}

	@Test
	void longestPhraseWinsAndProtectedTagsNeverMatch() {
		MisheardList l = list("sack", "SAC", "sack ramento", "Sacramento", "number", "N");
		List<MisheardList.Hit> hits = l.find(Arrays.asList("sack", "ramento", "[number]"));
		assertEquals(1, hits.size());
		assertEquals("Sacramento", hits.get(0).entry.getReads());
	}

	@Test
	void marksArePartOfAWord() {
		// a Hindi vowel sign is a mark, not a separator
		assertEquals("दिल्ली", new Misheard("दिल्ली", "Delhi").heardKey());
		assertEquals(1, list("दिल्ली", "Delhi").find(Arrays.asList("मैं", "दिल्ली", "जा")).size());
	}

	@Test
	void heardWordsNormalize() {
		assertEquals("who mira s", new Misheard("  Who-Mira's ", "Humira").heardKey());
		assertTrue(new Misheard("...", "x").heardWords().isEmpty());
	}
}
