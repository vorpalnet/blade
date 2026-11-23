package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/// engine0 on ashburn, 2026-11-22: 922 MB of 1024 all morning, 1018 after a
/// round of redeploys, and the next meetings call failed.
class MetaspaceCeilingTest {

	private static final long MB = 1048576L;

	@Test
	void atTheCeilingItSaysRestart() {
		String said = MetaspaceCeiling.summary("engine0", 1018 * MB, 1024 * MB, 75);
		assertTrue(said != null && said.contains("1018 of its 1024 MB") && said.contains("99%")
				&& said.contains("restart engine0"), String.valueOf(said));
		assertTrue(MetaspaceCeiling.summary("engine0", 922 * MB, 1024 * MB, 75) != null, "90% is past 75%");
	}

	@Test
	void underTheCeilingOrWithoutOneItSaysNothing() {
		assertNull(MetaspaceCeiling.summary("engine0", 530 * MB, 1024 * MB, 75), "after the restart");
		assertNull(MetaspaceCeiling.summary("AdminServer", 900 * MB, -1, 75), "no -XX:MaxMetaspaceSize");
	}
}
