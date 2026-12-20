package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import javax.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;

/// Who a request is, by the groups it is in, decides what it sees.
class AccessTest {

	private static HttpServletRequest inGroups(String... groups) {
		List<String> held = Arrays.asList(groups);
		return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (p, m, a) -> {
					if (m.getName().equals("isUserInRole")) {
						return held.contains(a[0]);
					}
					return null;
				});
	}

	private static DashboardGrant grant(String group, List<String> platform, List<String> tenants) {
		DashboardGrant g = new DashboardGrant();
		g.setGroup(group);
		g.setPlatform(platform);
		g.setTenants(tenants);
		return g;
	}

	@Test
	void withoutGrantsOnlyTheAdminRolesSeeAnything() {
		DashboardSettings none = new DashboardSettings();
		Access monitor = Access.forRequest(inGroups("Monitor"), none);
		assertTrue(monitor.seesAllCalls(), "an admin role: every call");
		assertTrue(monitor.seesPlatform("ashburn"));
		assertFalse(monitor.seesContent(), "but a role alone reads nothing: the policy names groups");
		Access stranger = Access.forRequest(inGroups("Reviewer"), none);
		assertTrue(stranger.rules().isEmpty(), "signed in, but no calls");
		assertFalse(stranger.seesAnyPlatform());
		assertFalse(stranger.seesContent());
	}

	@Test
	void aViewerHoldsTheGrantsOfTheirGroups() {
		DashboardSettings s = new DashboardSettings();
		s.setGrants(Arrays.asList(grant("operators", Arrays.asList("*"), Arrays.asList()),
				grant("tenant1-sales", Arrays.asList(), Arrays.asList("tenant1"))));

		Access operator = Access.forRequest(inGroups("operators"), s);
		assertTrue(operator.rules().isEmpty(), "the operator sees no calls");
		assertTrue(operator.seesPlatform("ashburn"));

		Access sales = Access.forRequest(inGroups("tenant1-sales", "Admin"), s);
		assertEquals(1, sales.rules().size(), "grants exist, so Admin alone grants nothing extra");
		assertFalse(sales.seesPlatform("ashburn"));
	}

	@Test
	void starMeansAllAndAbsentMeansNone() {
		assertNull(Access.set(Arrays.asList("x", "*")));
		assertTrue(Access.set(null).isEmpty());
		assertEquals(2, Access.set(Arrays.asList("a", "b", "")).size());
	}

	@Test
	void theAccountMenuSaysWhatAGrantShows() {
		DashboardGrant radiology = grant("tenant1-radiology", Arrays.asList(), Arrays.asList("tenant1"));
		radiology.setDepartments(Arrays.asList("radiology"));
		assertEquals(Arrays.asList("Calls: tenant tenant1 \u00b7 department radiology", "Servers: none",
				"Transcripts and callers: no"), Access.describe(Access.of(Arrays.asList(radiology))));
		assertEquals(Arrays.asList("Calls: none", "Servers: none", "Transcripts and callers: no"),
				Access.describe(Access.of(Arrays.<DashboardGrant>asList())));
		assertEquals("Calls: all", Access.describe(Access.forRequest(inGroups("Admin"), new DashboardSettings())).get(0),
				"the no-grants administrator");
	}
}
