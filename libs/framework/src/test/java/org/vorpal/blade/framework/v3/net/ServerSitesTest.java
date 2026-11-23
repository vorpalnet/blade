package org.vorpal.blade.framework.v3.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ServerSitesTest {

	private static NetworkAddresses.Location at(String city, double lat, double lon) {
		NetworkAddresses.Location l = new NetworkAddresses.Location();
		l.city = city;
		l.country = "US";
		l.lat = lat;
		l.lon = lon;
		l.from = "db-ip 2026-11";
		return l;
	}

	private static Map<String, List<String>> servers() {
		Map<String, List<String>> a = new LinkedHashMap<>();
		a.put("AdminServer", Arrays.asList("10.1.1.124"));
		a.put("engine0", Arrays.asList("10.1.1.124", "admin.example.net", "203.0.113.7"));
		a.put("media0", Arrays.asList("10.1.1.211"));
		return a;
	}

	private static NetworkSite named(List<NetworkSite> sites, String name) {
		return sites.stream().filter(s -> s.getName().equals(name)).findFirst().orElse(null);
	}

	@Test
	void aDomainWithNoSitesGetsOneWhereItsPublicAddressIs() {
		Map<String, NetworkAddresses.Location> located = Collections.singletonMap("203.0.113.7", at("Ashburn", 39.04, -77.49));
		List<NetworkSite> out = ServerSites.place(Collections.emptyList(), servers(), located, "ashburn");
		assertEquals(1, out.size());
		NetworkSite s = out.get(0);
		assertEquals("ashburn", s.getName());
		assertTrue(s.has("cluster"));
		assertEquals(Arrays.asList("engine0", "AdminServer", "media0"), s.getServers(),
				"the located server first, then the private-only ones join it");
		assertTrue(s.getCity().startsWith("Ashburn, US"), s.getCity());
		assertTrue(s.getAddresses().contains("10.1.1.211"));
	}

	@Test
	void aWrittenSiteKeepsItsServersAndANearbyServerJoinsIt() {
		NetworkSite written = new NetworkSite("Ashburn DC", "Ashburn, VA", 39.0438, -77.4874, Collections.singletonList("cluster"));
		written.setServers(Arrays.asList("AdminServer", "engine0"));
		Map<String, List<String>> a = servers();
		a.put("engine1", Arrays.asList("198.51.100.9"));
		Map<String, NetworkAddresses.Location> located = Collections.singletonMap("198.51.100.9", at("Sterling", 39.0, -77.4));
		List<NetworkSite> out = ServerSites.place(Collections.singletonList(written), a, located, "ashburn");
		assertEquals(1, out.size(), "no new site: engine1 is within 50 km of the written one");
		assertEquals(Arrays.asList("AdminServer", "engine0", "engine1", "media0"), out.get(0).getServers());
		assertEquals(Arrays.asList("AdminServer", "engine0"), written.getServers(), "the settings' own site is not changed");
	}

	@Test
	void serversInTwoPlacesGetTwoSitesNamedForTheirCities() {
		Map<String, List<String>> a = new LinkedHashMap<>();
		a.put("east0", Arrays.asList("203.0.113.7"));
		a.put("west0", Arrays.asList("198.51.100.9"));
		Map<String, NetworkAddresses.Location> located = new LinkedHashMap<>();
		located.put("203.0.113.7", at("Ashburn", 39.04, -77.49));
		located.put("198.51.100.9", at("Phoenix", 33.45, -112.07));
		List<NetworkSite> out = ServerSites.place(Collections.emptyList(), a, located, "prod");
		assertEquals(2, out.size());
		assertEquals(Collections.singletonList("east0"), named(out, "prod · Ashburn").getServers());
		assertEquals(Collections.singletonList("west0"), named(out, "prod · Phoenix").getServers());
	}

	@Test
	void nothingLocatedYetPlacesNothing() {
		List<NetworkSite> out = ServerSites.place(Collections.emptyList(), servers(), Collections.emptyMap(), "ashburn");
		assertTrue(out.isEmpty(), "with no geo-IP answer and no written site there is nowhere to put them");
		assertNull(named(out, "ashburn"));
	}

	@Test
	void distance() {
		assertEquals(0, ServerSites.km(39, -77, 39, -77), 0.001);
		assertEquals(3143, ServerSites.km(39.04, -77.49, 33.45, -112.07), 20, "Ashburn to Phoenix, great circle");
	}
}
