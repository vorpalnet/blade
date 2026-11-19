package org.vorpal.blade.applications.callflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/// A Trace settings file that leaves `access` out grants no message text: everyone
/// who sees a call gets the troubleshooting view; grants keep the admin roles.
class CallflowAccessDefaultTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Test
	void leavingAccessOutGivesTheTroubleshootingView() throws Exception {
		CallflowSettings s = MAPPER.readValue("{}", CallflowSettings.class);
		assertEquals(0, s.getAccess().getRules().size(), "no rule: nobody reads callers' details by default");
	}

	@Test
	void accessCanBeSetToNull() throws Exception {
		assertNull(MAPPER.readValue("{\"access\":null}", CallflowSettings.class).getAccess());
	}

	@Test
	void leavingGrantsOutKeepsTheAdminRoles() throws Exception {
		CallflowSettings s = MAPPER.readValue("{}", CallflowSettings.class);
		assertEquals(4, s.getGrants().size());
		assertEquals("Admin", s.getGrants().get(0).getGroup());
		assertNull(MAPPER.readValue("{\"grants\":null}", CallflowSettings.class).getGrants());
	}
}
