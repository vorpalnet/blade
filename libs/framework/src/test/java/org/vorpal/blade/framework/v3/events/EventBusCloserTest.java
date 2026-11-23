package org.vorpal.blade.framework.v3.events;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class EventBusCloserTest {

	@AfterEach
	void clean() {
		EventBus.unregisterAll();
	}

	@Test
	void aStoppingApplicationClosesItsPublishers() {
		EventBus.register(new EventPublisher("jms/test-factory", "jms/test-topic"));
		assertNotNull(EventBus.publisherFor("jms/test-topic"));

		new EventBusCloser().contextDestroyed(null);

		assertNull(EventBus.publisherFor("jms/test-topic"), "an open publisher keeps the undeployed WAR loaded");
	}

	@Test
	void closingTwiceDoesNothing() {
		new EventBusCloser().contextDestroyed(null);
		new EventBusCloser().contextDestroyed(null);
	}
}
