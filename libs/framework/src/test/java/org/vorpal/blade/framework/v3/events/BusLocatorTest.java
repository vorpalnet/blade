package org.vorpal.blade.framework.v3.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Arrays;
import java.util.Collections;

import org.junit.jupiter.api.Test;

class BusLocatorTest {

	@Test
	void severalServersShareOneScheme() {
		assertEquals("t3://10.1.1.185:8001,10.1.1.124:8001,10.1.1.112:8001",
				BusLocator.providerUrl(Arrays.asList("t3://10.1.1.185:8001", "t3://10.1.1.124:8001", "t3://10.1.1.112:8001")),
				"WebLogic refuses a scheme repeated in a provider list: port expected");
	}

	@Test
	void oneServerIsItsOwnUrl() {
		assertEquals("t3://engine0:8001", BusLocator.providerUrl(Collections.singletonList("t3://engine0:8001")));
	}

	@Test
	void anAddressListedTwiceIsKeptOnce() {
		assertEquals("t3s://a:8002,b:8002", BusLocator.providerUrl(Arrays.asList("t3s://a:8002", "t3s://b:8002", "t3s://a:8002")));
	}

	@Test
	void noServersIsNoUrl() {
		assertNull(BusLocator.providerUrl(Collections.emptyList()));
	}
}
