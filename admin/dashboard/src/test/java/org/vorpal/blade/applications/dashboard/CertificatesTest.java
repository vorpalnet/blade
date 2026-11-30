package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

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

	private static final long DAY = 86_400_000L;
	private static final long NOT_AFTER = 1_798_425_680_000L; // 2026-12-28

	private static Map<String, Object> listener(String server, String protocol, String address, String cert, long daysLeft) {
		Map<String, Object> r = new LinkedHashMap<>();
		r.put("server", server);
		r.put("protocol", protocol);
		r.put("address", address);
		r.put("certificate", cert);
		r.put("name", "ashburn.vorpal.net");
		r.put("notAfter", NOT_AFTER);
		r.put("daysLeft", daysLeft);
		return r;
	}

	/// The rig on 2026-11-27: five listeners, one certificate.
	private static List<Map<String, Object>> rig(String cert, long daysLeft) {
		List<Map<String, Object>> l = new ArrayList<>();
		l.add(listener("AdminServer", "https", "10.1.1.124:7002", cert, daysLeft));
		l.add(listener("engine1", "https", "10.1.1.112:8100", cert, daysLeft));
		l.add(listener("engine1", "sips", "10.1.1.112:5061", cert, daysLeft));
		l.add(listener("engine2", "https", "10.1.1.185:8100", cert, daysLeft));
		l.add(listener("engine2", "sips", "10.1.1.185:5061", cert, daysLeft));
		return l;
	}

	private static final class Seen implements Certificates.Raiser {
		final List<String> raised = new ArrayList<>(), cleared = new ArrayList<>();

		@Override
		public void raise(String key, String summary) {
			raised.add(key + " " + summary);
		}

		@Override
		public void clear(String key) {
			cleared.add(key);
		}
	}

	@Test
	void oneCertificateIsOneWarningRaisedOnceADay() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		s.put("legacyCleared", true);
		Seen seen = new Seen();
		long t0 = 1_795_783_000_000L;
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 30), 30, t0, seen);
		assertEquals(1, seen.raised.size(), "five listeners, one certificate, one warning");
		assertTrue(seen.raised.get(0).endsWith("expires in 30 days (2026-12-28), presented by AdminServer, engine1, engine2"),
				"the servers, each once; no listener address: " + seen.raised.get(0));

		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 30), 30, t0 + 3_600_000L, seen);
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 29), 30, t0 + DAY - 1, seen);
		assertEquals(1, seen.raised.size(), "the hourly readings of the same day raise nothing");
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 29), 30, t0 + DAY, seen);
		assertEquals(2, seen.raised.size(), "a day on, it is restated");
		assertTrue(seen.raised.get(1).contains("expires in 29 days"));
		assertEquals(t0, s.path("certificates").path("cert:ashburn.vorpal.net:5FA").path("firstRaised").asLong(),
				"the issue stays open from its first raise");
	}

	@Test
	void itClearsOnlyOnceEveryListenerPresentsTheRenewedOne() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		s.put("legacyCleared", true);
		Seen seen = new Seen();
		long t0 = 1_795_783_000_000L;
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 30), 30, t0, seen);

		List<Map<String, Object>> half = rig("cert:ashburn.vorpal.net:NEW", 89);
		half.set(4, listener("engine2", "sips", "10.1.1.185:5061", "cert:ashburn.vorpal.net:5FA", 30));
		Certificates.warn(s, half, 30, t0 + 3_600_000L, seen);
		assertTrue(seen.cleared.isEmpty(), "engine2's SIP-TLS listener still presents the old one");

		List<Map<String, Object>> unread = rig("cert:ashburn.vorpal.net:NEW", 89);
		unread.get(4).remove("certificate"); // that listener did not answer
		Certificates.warn(s, unread, 30, t0 + 7_200_000L, seen);
		assertTrue(seen.cleared.isEmpty(), "an unreadable listener clears nothing");

		Certificates.warn(s, rig("cert:ashburn.vorpal.net:NEW", 89), 30, t0 + 10_800_000L, seen);
		assertEquals(List.of("cert:ashburn.vorpal.net:5FA"), seen.cleared);
		assertEquals(0, s.path("certificates").size());
	}

	@Test
	void theOldPerListenerWarningsAreClosedOnce() {
		ObjectNode s = new ObjectMapper().createObjectNode();
		Seen seen = new Seen();
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 30), 30, 1L, seen);
		Certificates.warn(s, rig("cert:ashburn.vorpal.net:5FA", 30), 30, 2L, seen);
		assertEquals(5, seen.cleared.size());
		assertTrue(seen.cleared.contains("cert:engine2:10.1.1.185:5061"));
	}
}
