package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CertificatesTest {

	@Test
	void loopbackChannelsAreNotListenersAnyoneUses() {
		assertTrue(Certificates.loopback("[0:0:0:0:0:0:0:1%lo]"), "the IPv6 loopback WebLogic opens beside a listener");
		assertTrue(Certificates.loopback("127.0.0.1"));
		assertTrue(Certificates.loopback("localhost"));
		assertFalse(Certificates.loopback("10.1.1.124"));
		assertFalse(Certificates.loopback("admin.example.net"), "a name is not looked up");
		assertFalse(Certificates.loopback(null));
	}
}
