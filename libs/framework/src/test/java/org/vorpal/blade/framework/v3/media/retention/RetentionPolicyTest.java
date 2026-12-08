package org.vorpal.blade.framework.v3.media.retention;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class RetentionPolicyTest {

	private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

	private static RetentionPolicy policy() {
		RetentionPolicy p = new RetentionPolicy();
		p.setDefaultDays(365);
		p.setTenants(Collections.singletonMap("tenant_001", 90));
		return p;
	}

	@Test
	void eachTenantKeepsItsOwnPeriod() {
		Instant old = NOW.minus(Duration.ofDays(100));
		assertTrue(policy().due(old, "tenant_001", false, NOW));
		assertFalse(policy().due(old, "tenant_002", false, NOW));
		assertFalse(policy().due(old, null, false, NOW));
	}

	@Test
	void aHoldKeepsACallThatIsOtherwiseDue() {
		Instant old = NOW.minus(Duration.ofDays(100));
		assertFalse(policy().due(old, "tenant_001", true, NOW));
		assertTrue(policy().keptByHold(old, "tenant_001", true, NOW));
		assertFalse(policy().keptByHold(NOW, "tenant_001", true, NOW));
	}

	@Test
	void zeroDaysAndNoPolicyKeepForever() {
		assertFalse(new RetentionPolicy().due(Instant.EPOCH, "tenant_001", false, NOW));
		RetentionPolicy p = policy();
		p.setTenants(Collections.singletonMap("tenant_001", 0));
		assertFalse(p.due(Instant.EPOCH, "tenant_001", false, NOW));
	}

	@Test
	void aPolicyReadsFromJson() throws Exception {
		RetentionPolicy p = new ObjectMapper().readValue(
				"{\"defaultDays\":2555,\"tenants\":{\"tenant_001\":30},\"attribute\":\"department\"}", RetentionPolicy.class);
		assertEquals(30, p.daysFor("tenant_001"));
		assertEquals(2555, p.daysFor("other"));
		assertEquals("department", p.getAttribute());
	}
}
