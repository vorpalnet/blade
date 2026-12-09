package org.vorpal.blade.framework.v3.misheard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.misheard.MisheardTally.Decision;

class MisheardTallyTest {

	private static List<MisheardVote> votes(String heard, String... readsCallReviewer) {
		List<MisheardVote> out = new ArrayList<>();
		for (String v : readsCallReviewer) {
			String[] p = v.split("\\|");
			out.add(new MisheardVote(heard, p[0], "*", p[1], p[2]));
		}
		return out;
	}

	@Test
	void agreeingReviewersPublish() {
		MisheardTally t = MisheardTally.of(votes("is he mirror", "Humira|c1|ann", "Humira|c2|bob", "humira|c3|ann"), 3, 2);
		assertEquals(Decision.PUBLISH, t.decision);
		assertEquals("Humira", t.top().reads);
		assertEquals(3, t.top().votes);
	}

	@Test
	void tooFewVotesWait() {
		assertEquals(Decision.PENDING, MisheardTally.of(votes("is he mirror", "Humira|c1|ann", "Humira|c2|bob"), 3, 2).decision);
	}

	@Test
	void onePersonIsOneOpinionWhateverIsConfigured() {
		MisheardTally t = MisheardTally.of(votes("is he mirror", "Humira|c1|ann", "Humira|c2|ann", "Humira|c3|ann",
				"Humira|c4|ann"), 3, 1);
		assertEquals(Decision.PENDING, t.decision);
	}

	@Test
	void disagreementIsHeldForAPerson() {
		MisheardTally t = MisheardTally.of(votes("erica", "Yreka|c1|ann", "Yreka|c2|bob", "Yreka|c3|cat", "Eureka|c4|dan"), 3, 2);
		assertEquals(Decision.HOLD, t.decision);
		assertTrue(t.reason.contains("disagree"), t.reason);
		assertEquals("Yreka", t.top().reads);
	}

	@Test
	void everydayWordsAreHeldForAPerson() {
		MisheardTally t = MisheardTally.of(votes("for the", "Vorpal|c1|ann", "Vorpal|c2|bob", "Vorpal|c3|cat"), 3, 2);
		assertEquals(Decision.HOLD, t.decision);
		assertTrue(t.reason.contains("everyday"), t.reason);
	}
}
