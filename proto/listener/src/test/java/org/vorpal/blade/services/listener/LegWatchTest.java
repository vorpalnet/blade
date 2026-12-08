package org.vorpal.blade.services.listener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/// The hang-up rule: a call is hung up for dead media only when every leg has been failing, its
/// run still reported, for the configured time.
class LegWatchTest {

	private static ListenerAnchor.Anchor siprec(String... legs) {
		ListenerAnchor.Anchor anchor = new ListenerAnchor.Anchor();
		for (String leg : legs) {
			anchor.parties.put(leg, new ListenerAnchor.Party(leg.toUpperCase(), null));
			anchor.streams.add(leg);
		}
		return anchor;
	}

	private static void failing(ListenerAnchor.Anchor anchor, String leg, long since, long last) {
		LegWatch.Run run = new LegWatch.Run(since);
		run.last = last;
		anchor.failing.put(leg, run);
	}

	@Test
	void everyLegDeadLongEnoughHangsUp() {
		ListenerAnchor.Anchor anchor = siprec("a", "b");
		failing(anchor, "a", 0, 59_000);
		failing(anchor, "b", 1_000, 59_000);
		assertTrue(LegWatch.everyLegDead(anchor, 61_000, 60_000));
	}

	@Test
	void oneLegStillDeliveringKeepsTheCall() {
		ListenerAnchor.Anchor anchor = siprec("a", "b");
		failing(anchor, "a", 0, 59_000);
		assertFalse(LegWatch.everyLegDead(anchor, 61_000, 60_000), "b has media: one-way audio, not a dead call");
	}

	@Test
	void aRunNoLongerReportedHasEnded() {
		ListenerAnchor.Anchor anchor = siprec("a", "b");
		failing(anchor, "a", 0, 10_000);
		failing(anchor, "b", 0, 200_000);
		assertFalse(LegWatch.everyLegDead(anchor, 200_000, 60_000), "a's audio came back after 10 s");
	}

	@Test
	void notDeadLongEnoughYet() {
		ListenerAnchor.Anchor anchor = siprec("a");
		failing(anchor, "a", 30_000, 59_000);
		assertFalse(LegWatch.everyLegDead(anchor, 61_000, 60_000));
	}

	@Test
	void legsAreNamedByTheirParty() {
		ListenerAnchor.Anchor anchor = siprec("gryphon:nc:1");
		assertEquals("GRYPHON:NC:1", LegWatch.legName(anchor, "gryphon:nc:1"));
		assertNull(LegWatch.legName(anchor, "gryphon:nc:2"));
	}
}
