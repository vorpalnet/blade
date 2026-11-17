package org.vorpal.blade.applications.callflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

/// A Trace settings file that leaves `access` out keeps the WebLogic
/// administrators' rule; only `"access": null` opens Trace to everyone signed in.
class CallflowAccessDefaultTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	@Test
	void leavingAccessOutKeepsTheDefaultRule() throws Exception {
		CallflowSettings s = MAPPER.readValue("{}", CallflowSettings.class);
		assertEquals(1, s.getAccess().getRules().size());
		assertEquals("weblogic", s.getAccess().getRules().get(0).getSignIn());
	}

	@Test
	void accessSetToNullIsOpen() throws Exception {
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
