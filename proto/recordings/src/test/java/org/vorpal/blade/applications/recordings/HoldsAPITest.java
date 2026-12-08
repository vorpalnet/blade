package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.applications.recordings.HoldStore.Hold;

class HoldsAPITest {

	private static Hold hold(String matter, boolean released) {
		Hold h = new Hold();
		h.id = matter;
		h.matter = matter;
		h.placedBy = "legal1";
		h.placed = Instant.EPOCH;
		if (released) {
			h.releasedBy = "legal1";
			h.released = Instant.EPOCH.plusSeconds(60);
		}
		return h;
	}

	@Test
	void aCallerWithoutHoldSeesThatACallIsHeldButNotTheMatter() {
		Map<String, Object> v = HoldsAPI.view(Arrays.asList(hold("customer_a v. example_co", false)), false);
		assertEquals(Boolean.TRUE, v.get("held"));
		assertFalse(v.containsKey("holds"));
		assertFalse(v.toString().contains("example_co"));
	}

	@Test
	void aReleasedHoldNoLongerHoldsButStaysInTheHistory() {
		Map<String, Object> v = HoldsAPI.view(Arrays.asList(hold("m-1", true)), true);
		assertEquals(Boolean.FALSE, v.get("held"));
		assertEquals(1, ((List<?>) v.get("holds")).size());
	}

	@Test
	void oneOpenHoldAmongReleasedOnesStillHolds() {
		assertTrue((Boolean) HoldsAPI.view(Arrays.asList(hold("m-1", true), hold("m-2", false)), true).get("held"));
	}
}
