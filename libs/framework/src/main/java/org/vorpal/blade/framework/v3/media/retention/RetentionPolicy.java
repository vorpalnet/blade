package org.vorpal.blade.framework.v3.media.retention;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// How long a recorded conversation is kept, per tenant.
///
/// A conversation is due when it is older than its tenant's period, and it is never
/// due while a legal hold is in force on it ([#due]). The tenant is a conversation
/// attribute ([#getAttribute], `tenant` unless set), so one platform can keep one
/// customer's calls seven years and another's ninety days.
///
/// Why this is decided in BLADE and not by a bucket lifecycle policy alone: a
/// lifecycle policy matches object names, and the names carry the date but not the
/// tenant, and it cannot see a hold. The bucket's own retention rule stays the floor
/// under all of this: it refuses any delete before it expires, whatever a policy here
/// says, so the shortest period here should not be shorter than that rule.
public class RetentionPolicy {

	private String attribute = "tenant";
	private int defaultDays = 0;
	private Map<String, Integer> tenants = new LinkedHashMap<>();

	@JsonPropertyDescription("The conversation attribute that names the tenant.")
	public String getAttribute() {
		return attribute;
	}

	public void setAttribute(String attribute) {
		this.attribute = attribute;
	}

	@JsonPropertyDescription("Days to keep a conversation whose tenant has no period of its own. 0 keeps it forever.")
	public int getDefaultDays() {
		return defaultDays;
	}

	public void setDefaultDays(int defaultDays) {
		this.defaultDays = Math.max(0, defaultDays);
	}

	@JsonPropertyDescription("Days to keep each tenant's conversations, by tenant name. 0 keeps them forever.")
	public Map<String, Integer> getTenants() {
		return tenants;
	}

	public void setTenants(Map<String, Integer> tenants) {
		this.tenants = (tenants == null) ? new LinkedHashMap<>() : tenants;
	}

	/// The days a tenant's conversations are kept; 0 means forever.
	public int daysFor(String tenant) {
		Integer days = (tenant == null) ? null : tenants.get(tenant);
		return (days == null) ? defaultDays : Math.max(0, days);
	}

	/// Whether a conversation that began at `epoch` may be deleted at `now`.
	public boolean due(Instant epoch, String tenant, boolean held, Instant now) {
		int days = daysFor(tenant);
		if (held || days == 0 || epoch == null) {
			return false;
		}
		return epoch.plus(Duration.ofDays(days)).isBefore(now);
	}

	/// Whether it would be due but for a hold: the calls a hold is actually keeping.
	public boolean keptByHold(Instant epoch, String tenant, boolean held, Instant now) {
		return held && due(epoch, tenant, false, now);
	}
}
