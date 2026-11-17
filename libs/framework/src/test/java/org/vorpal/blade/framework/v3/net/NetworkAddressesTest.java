package org.vorpal.blade.framework.v3.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.hsqldb.jdbc.JDBCDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// Addresses are recorded once, counted, located, and read back placed.
class NetworkAddressesTest {

	private JDBCDataSource ds;

	@BeforeEach
	void database() throws Exception {
		ds = new JDBCDataSource();
		ds.setUrl("jdbc:hsqldb:mem:netaddr" + System.nanoTime());
		ds.setUser("SA");
		try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE BLADE_NETWORK_ADDRESS (ADDRESS VARCHAR(255) NOT NULL PRIMARY KEY, SEEN_AS VARCHAR(16), "
					+ "SEEN_BY VARCHAR(64), FIRST_SEEN TIMESTAMP NOT NULL, LAST_SEEN TIMESTAMP NOT NULL, "
					+ "SEEN_COUNT BIGINT DEFAULT 1 NOT NULL, CITY VARCHAR(128), REGION VARCHAR(128), COUNTRY VARCHAR(2), "
					+ "LAT DECIMAL(9,6), LON DECIMAL(9,6), LOCATED_FROM VARCHAR(64), LOCATED_AT TIMESTAMP, AS_NUMBER BIGINT, AS_NAME VARCHAR(128), HOST_NAME VARCHAR(255))");
		}
	}

	private long count(String address) throws Exception {
		try (Connection c = ds.getConnection(); Statement s = c.createStatement();
				ResultSet rs = s.executeQuery("SELECT SEEN_COUNT FROM BLADE_NETWORK_ADDRESS WHERE ADDRESS = '" + address + "'")) {
			return rs.next() ? rs.getLong(1) : 0;
		}
	}

	@Test
	void aSightingCountsOnceWhateverHowOftenItIsRead() throws Exception {
		long call = 1_800_000_000_000L;
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("198.51.100.7", "hop", "engine0", call),
				new NetworkAddresses.Seen(" 198.51.100.7 ", "hop", "engine1", call)));
		assertEquals(1, count("198.51.100.7"), "the same address twice in one batch is one sighting");
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("198.51.100.7", "hop", "engine0", call)));
		assertEquals(1, count("198.51.100.7"), "reading the same call again counts nothing");
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("198.51.100.7", "hop", "engine0", call + 60_000)));
		assertEquals(2, count("198.51.100.7"), "a later call counts");
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("198.51.100.7", "hop", "engine0", call - 60_000)));
		assertEquals(2, count("198.51.100.7"), "an older call read now moves the first sighting, not the count");
		NetworkAddresses.Location l = new NetworkAddresses.Location();
		l.lat = 1.0;
		l.lon = 2.0;
		NetworkAddresses.locate(ds, "198.51.100.7", l);
		NetworkAddresses.Location got = NetworkAddresses.located(ds, Arrays.asList("198.51.100.7")).get("198.51.100.7");
		assertEquals(call - 60_000, (long) got.firstSeen);
		assertEquals(call + 60_000, (long) got.lastSeen);
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("198.51.100.7", "endpoint", null)));
		assertEquals(2, count("198.51.100.7"), "a sighting without a time only makes sure the row exists");
	}

	@Test
	void unlocatedRowsAreLocatedAndReadBackPlaced() throws Exception {
		NetworkAddresses.seen(ds, Arrays.asList(new NetworkAddresses.Seen("203.0.113.9", "hop", "engine0"),
				new NetworkAddresses.Seen("[2001:DB8::1]", "hop", null), new NetworkAddresses.Seen("10.1.1.211", "origin", "engine0")));
		List<NetworkAddresses.Unlocated> todo = NetworkAddresses.unlocated(ds, 10);
		assertEquals(3, todo.size());

		NetworkAddresses.Location portland = new NetworkAddresses.Location();
		portland.city = "Portland";
		portland.region = "Oregon";
		portland.country = "us";
		portland.lat = 45.523064;
		portland.lon = -122.676483;
		portland.from = "db-ip 2026-11";
		portland.asNumber = 64500L;
		portland.asName = "Example Networks";
		portland.hostName = "edge1.example.net";
		NetworkAddresses.locate(ds, "203.0.113.9", portland);
		NetworkAddresses.locate(ds, "2001:db8::1", null);

		assertEquals(1, NetworkAddresses.unlocated(ds, 10).size(), "a lookup that found nothing is not tried again");
		Map<String, NetworkAddresses.Location> got = NetworkAddresses.located(ds,
				Arrays.asList("203.0.113.9", "2001:db8::1", "10.1.1.211"));
		assertEquals(1, got.size(), "only placed rows come back");
		NetworkAddresses.Location l = got.get("203.0.113.9");
		assertEquals("Portland", l.city);
		assertEquals("US", l.country);
		assertEquals(45.523064, l.lat, 1e-6);
		assertEquals("db-ip 2026-11", l.from);
		assertEquals(64500L, l.asNumber);
		assertEquals("Example Networks", l.asName);
		assertEquals("edge1.example.net", l.hostName);
		assertEquals(1L, l.seenCount);
		assertTrue(l.firstSeen != null && l.lastSeen >= l.firstSeen);
	}

	@Test
	void privateAddresses() {
		for (String a : new String[] { "10.1.1.211", "172.20.0.4", "192.168.1.1", "127.0.0.1", "169.254.3.3",
				"100.64.0.9", "::1", "fd00::5", "fe80::1", "[fd12:3456::1]" }) {
			assertTrue(NetworkAddresses.isPrivate(a), a);
		}
		for (String a : new String[] { "198.51.100.7", "172.32.0.1", "8.8.8.8", "2001:db8::1", "pbx.example.net", null }) {
			assertFalse(NetworkAddresses.isPrivate(a), String.valueOf(a));
		}
	}
}
