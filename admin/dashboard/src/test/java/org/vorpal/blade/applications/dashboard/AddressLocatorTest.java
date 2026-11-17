package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.hsqldb.jdbc.JDBCDataSource;
import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.net.NetworkAddresses;
import org.vorpal.blade.framework.v3.net.NetworkSite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// The map's unplaced addresses are recorded, located, and come back placed.
class AddressLocatorTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static NetworkSite site(String name, double lat, String role, String... servers) {
		NetworkSite s = new NetworkSite(name, name + " city", lat, -77.0, Arrays.asList(role));
		s.setServers(Arrays.asList(servers));
		return s;
	}

	private static final List<NetworkSite> SITES = Arrays.asList(
			site("Ashburn", 39.0, "cluster", "AdminServer", "engine0"),
			site("Ashburn media", 39.1, "downstream", "media0"));

	@Test
	void everyUnplacedListNamesItsAddresses() throws Exception {
		JsonNode unplaced = MAPPER.readTree("{\"origins\":[{\"origin\":\"198.51.100.7:5060\",\"calls\":3}],"
				+ "\"failures\":[{\"server\":\"sip:pbx.example.net:5070\"}],"
				+ "\"remotes\":[{\"remote\":\"lookup.example.com\",\"server\":\"engine1\"},{\"remote\":\"jdbc/BladeAnalytics\"}],"
				+ "\"endpoints\":[{\"name\":\"blade5\",\"uri\":\"sip:192.0.2.5;transport=tcp\",\"node\":\"engine2\"}]}");
		List<NetworkAddresses.Seen> seen = AddressLocator.unplaced(unplaced);
		assertEquals(4, seen.size(), "a datasource is not an address");
		assertEquals("198.51.100.7", seen.get(0).address);
		assertEquals("pbx.example.net", seen.get(1).address);
		assertEquals("engine1", seen.get(2).by);
		assertEquals("192.0.2.5", seen.get(3).address);
		assertEquals("endpoint", seen.get(3).as);
	}

	@Test
	void aPrivateAddressIsWhereItsServerIs() {
		assertEquals("site Ashburn media", AddressLocator.privateLocation("media0", SITES).from);
		assertEquals("site Ashburn", AddressLocator.privateLocation(null, SITES).from, "no server: the cluster site");
		assertNull(AddressLocator.privateLocation(null, Arrays.asList()));
	}

	@Test
	void aPassRecordsLocatesAndReadsBack() throws Exception {
		JDBCDataSource ds = new JDBCDataSource();
		ds.setUrl("jdbc:hsqldb:mem:locator" + System.nanoTime());
		ds.setUser("SA");
		try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
			s.execute("CREATE TABLE BLADE_NETWORK_ADDRESS (ADDRESS VARCHAR(255) NOT NULL PRIMARY KEY, SEEN_AS VARCHAR(16), "
					+ "SEEN_BY VARCHAR(64), FIRST_SEEN TIMESTAMP NOT NULL, LAST_SEEN TIMESTAMP NOT NULL, "
					+ "SEEN_COUNT BIGINT DEFAULT 1 NOT NULL, CITY VARCHAR(128), REGION VARCHAR(128), COUNTRY VARCHAR(2), "
					+ "LAT DECIMAL(9,6), LON DECIMAL(9,6), LOCATED_FROM VARCHAR(64), LOCATED_AT TIMESTAMP, AS_NUMBER BIGINT, AS_NAME VARCHAR(128), HOST_NAME VARCHAR(255))");
		}
		JsonNode unplaced = MAPPER.readTree("{\"origins\":[{\"origin\":\"10.1.1.211\"},{\"origin\":\"198.51.100.7\"}]}");
		JsonNode located = AddressLocator.pass(ds, unplaced, SITES, new GeoIp("/no/such/file.mmdb"));
		assertTrue(located.has("10.1.1.211"), "a private address is placed without a geo-IP file");
		assertEquals("site Ashburn", located.path("10.1.1.211").path("from").asText());
		assertFalse(located.has("198.51.100.7"), "a public one waits for the file");
		assertEquals(1, NetworkAddresses.unlocated(ds, 10).size(), "and is still owed a location");
	}

	@Test
	void aCityRecordBecomesALocation() {
		Map<String, Object> rec = new HashMap<>();
		Map<String, Object> loc = new HashMap<>();
		loc.put("latitude", 45.5234);
		loc.put("longitude", -122.676);
		rec.put("location", loc);
		rec.put("city", Map.of("names", Map.of("en", "Portland")));
		rec.put("subdivisions", Arrays.asList(Map.of("names", Map.of("en", "Oregon"))));
		rec.put("country", Map.of("iso_code", "US"));
		NetworkAddresses.Location l = GeoIp.from(rec, "db-ip 2026-11");
		assertEquals("Portland", l.city);
		assertEquals("Oregon", l.region);
		assertEquals("US", l.country);
		assertEquals(-122.676, l.lon, 1e-9);
		assertEquals("db-ip 2026-11", l.from);
		assertNull(GeoIp.from(Map.of("country", Map.of("iso_code", "US")), "x"), "no coordinates, no place");
	}

	@Test
	void anAsnRecordNamesTheNetwork() {
		NetworkAddresses.Location l = new NetworkAddresses.Location();
		GeoIp.network(Map.of("autonomous_system_number", 64500L, "autonomous_system_organization", "Example Networks"), l);
		assertEquals(64500L, l.asNumber);
		assertEquals("Example Networks", l.asName);
		assertNull(GeoIp.hostName("pbx.example.net"), "a host name is not looked up again");
	}
}
