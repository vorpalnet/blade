package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/// A board left open asks for its call list every minute: one look an hour is
/// recorded, and a different request at once.
class AuditOnceTest {

	@Test
	void aRefreshIsNotANewLook() {
		long t0 = 1_795_000_000_000L;
		String list = "viewer-a|calls.list||days=1";
		assertTrue(AuditOnce.firstLook(list, t0));
		assertFalse(AuditOnce.firstLook(list, t0 + 60_000), "the next minute's refresh");
		assertTrue(AuditOnce.firstLook("viewer-a|calls.list||days=1&app=meetings", t0 + 90_000),
				"narrowed to an application is a new request");
		assertTrue(AuditOnce.firstLook("viewer-b|calls.list||days=1", t0 + 90_000), "another viewer");
		assertTrue(AuditOnce.firstLook(list, t0 + AuditOnce.REPEAT_MS), "an hour on, again");
	}
}
