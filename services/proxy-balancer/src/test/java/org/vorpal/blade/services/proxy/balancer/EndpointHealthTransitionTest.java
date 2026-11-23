package org.vorpal.blade.services.proxy.balancer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/// The bus hears an endpoint change state, not every ping that confirms it.
class EndpointHealthTransitionTest {

	@Test
	void onlyAChangeIsReported() {
		EndpointHealth health = new EndpointHealth();

		assertFalse(health.markUp("OPTIONS 200", "ping", 5), "a new endpoint starts up");
		assertTrue(health.markDown("OPTIONS 408", null, "ping", -1));
		assertFalse(health.markDown("OPTIONS 408", null, "ping", -1), "still down is not news");
		assertFalse(health.markDown("503 backoff 30s", 30, "call", -1), "a renewed backoff is not news");
		assertTrue(health.markUp("OPTIONS 200", "ping", 4));
		assertFalse(health.markUp("INVITE 200", "call", -1));
	}

	@Test
	void aRefusalKeepsItsReasonUntilTheEndpointAnswersOrGoesSilent() {
		EndpointHealth health = new EndpointHealth();

		assertTrue(health.markRefused(503, "Draining", null, "ping", 3));
		assertEquals("503 Draining", health.getRefused());
		assertEquals("OPTIONS 503 Draining", health.getNote());
		assertFalse(health.markRefused(503, "Busy", 30, "call", -1), "still down is not news");
		assertEquals("503 Busy", health.getRefused(), "the latest reason wins");
		assertEquals("503 Busy backoff 30s", health.getNote());
		assertTrue(health.getDownUntil() != null);

		health.markDown("OPTIONS 408", null, "ping", -1);
		assertNull(health.getRefused(), "silence is not a refusal");
		health.markRefused(503, null, null, "ping", 2);
		assertEquals("503", health.getRefused(), "no reason phrase, just the code");
		health.markUp("OPTIONS 200", "ping", 2);
		assertNull(health.getRefused());
	}

	@Test
	void aLatePingVerdictDoesNotOverwriteANewerOne() {
		EndpointHealth health = new EndpointHealth();

		// sent at 1000 to a dead endpoint; its 408 arrives 32 s later
		// sent at 21000 after the endpoint came back; its 200 arrives first
		assertTrue(health.takesPingVerdict(21_000));
		health.markUp("OPTIONS 200", "ping", 3);
		assertFalse(health.takesPingVerdict(1_000), "the older ping's 408 is history");
		assertEquals(EndpointHealth.Status.up, health.getStatus());
		assertTrue(health.takesPingVerdict(31_000), "the next cycle still counts");
	}

	@Test
	void aPingDownIsClearedOnlyWhenNothingElseCanLiftIt() {
		EndpointHealth health = new EndpointHealth();

		health.markDown("OPTIONS 404", null, "ping", 2);
		assertTrue(health.clearPingDown("not pinged"), "a ping's verdict with no pings left to lift it");
		assertEquals(EndpointHealth.Status.up, health.getStatus());

		health.markRefused(503, "Busy", 30, "call", -1);
		assertFalse(health.clearPingDown("not pinged"), "a backoff expires by itself");

		health.markDown("503", null, "call", -1);
		assertFalse(health.clearPingDown("not pinged"), "a call's verdict is not a ping's");

		health.markUp("INVITE 200", "call", -1);
		assertFalse(health.clearPingDown("not pinged"), "already up");
	}
}
