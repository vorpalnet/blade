package org.vorpal.blade.framework.v3.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;

import javax.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.security.AccessPolicy;
import org.vorpal.blade.framework.v3.security.AccessRule;

/// No policy or no grants is open, said out loud; settings that never loaded
/// are closed; the admin defaults keep today's behaviour.
class AccessSettingsTest {

	/// Settings with a policy and grants, either of which may be null.
	private static GrantSettings settings(AccessPolicy policy, List<Grant> grants) {
		return new GrantSettings() {
			@Override
			public AccessPolicy getAccess() {
				return policy;
			}

			@Override
			public List<Grant> getGrants() {
				return grants;
			}
		};
	}

	/// A request signed in as `user`, in the WebLogic roles `roles`.
	private static HttpServletRequest request(String user, String... roles) {
		return (HttpServletRequest) Proxy.newProxyInstance(AccessSettingsTest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> {
					switch (method.getName()) {
					case "isUserInRole":
						return Arrays.asList(roles).contains(args[0]);
					case "getRemoteUser":
						return user;
					case "getUserPrincipal":
						return user == null ? null : (java.security.Principal) () -> user;
					default:
						Class<?> t = method.getReturnType();
						return t == boolean.class ? false : t == int.class ? 0 : t == long.class ? 0L : null;
					}
				});
	}

	@Test
	void sectionsLeftToTheDefaultAreSaidOutLoud() {
		List<String> w = AccessSettings.warnings(settings(null, null));
		assertEquals(Arrays.asList("no access policy: only the WebLogic administrators and the group Admin may read what was said",
				"no grants: only the WebLogic admin roles see calls"), w);
		assertTrue(AccessSettings.warnings(settings(Access.defaultPolicy(), Access.defaultGrants(Grant::new))).isEmpty());
	}

	@Test
	void aPermitNameThatGrantsNothingIsSaid() {
		AccessPolicy p = new AccessPolicy();
		p.getRules().add(new AccessRule("typo", Arrays.asList("Admin"), null, Arrays.asList("phi:transcripts")));
		assertEquals(Arrays.asList("access rules permit names that grant nothing: phi:transcripts"),
				AccessSettings.warnings(settings(p, Access.defaultGrants(Grant::new))));
	}

	@Test
	void noGrantsOrPolicyIsTheAdministrators() {
		Access pat = Access.forRequest(request("pat"), settings(null, null));
		assertTrue(pat.rules().isEmpty(), "signing in alone shows nothing");
		assertFalse(pat.seesContent());
		Access admin = Access.forRequest(request("weblogic", "Admin"), settings(null, null));
		assertTrue(admin.seesAllCalls());
		assertEquals("Calls: all (no grants)", Access.describe(admin).get(0));
	}

	@Test
	void anEmptyGrantListShowsNoOne() {
		assertTrue(Access.forRequest(request("pat", "Admin"), settings(null, Arrays.asList())).rules().isEmpty());
	}

	@Test
	void theDefaultGrantsAreTheAdminRoles() {
		GrantSettings s = settings(Access.defaultPolicy(), Access.defaultGrants(Grant::new));
		assertTrue(Access.forRequest(request("weblogic", "Monitor"), s).seesAllCalls());
		assertTrue(Access.forRequest(request("weblogic", "Monitor"), s).seesAnyPlatform());
		assertTrue(Access.forRequest(request("pat"), s).rules().isEmpty(), "anyone else sees no call");
		assertEquals("Calls: all", Access.describe(Access.forRequest(request("weblogic", "Admin"), s)).get(0));
	}

	@Test
	void settingsThatNeverLoadedShowNothing() {
		Access a = Access.forRequest(request("weblogic", "Admin"), (GrantSettings) null);
		assertTrue(a.rules().isEmpty());
		assertFalse(a.seesAnyPlatform());
		assertFalse(a.seesContent());
	}
}
