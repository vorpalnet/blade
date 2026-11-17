package org.vorpal.blade.framework.v3.diagnostics;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// An arm ends by itself: once every rule's time is up, tracing is off with no
/// timer, and arming again clears the expired rules away.
class TraceRuleExpiryTest {

	@AfterEach
	void disarm() {
		TraceLog.disarm();
	}

	@Test
	void tracingSwitchesItselfOffWhenTheLastRuleExpires() {
		TraceLog.arm("past", "From", ".*5551234.*", System.currentTimeMillis() - 1);
		assertFalse(TraceLog.diagnostics().isEnabled(), "an expired arm traces nothing");
		TraceLog.arm("now", "To", ".*5550000.*", System.currentTimeMillis() + 300_000);
		assertTrue(TraceLog.diagnostics().isEnabled());
		assertTrue(TraceLog.diagnostics().getRules().size() == 1, "the expired rule is dropped when another is armed");
		TraceLog.disarm();
		assertFalse(TraceLog.diagnostics().isEnabled());
	}
}
