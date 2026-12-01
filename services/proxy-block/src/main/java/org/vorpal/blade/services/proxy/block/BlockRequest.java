package org.vorpal.blade.services.proxy.block;

/// The body of a block-list PUT: what happens to the caller, why, and for how
/// long. Give `expires` (an ISO-8601 instant), `days`, or `permanent: true`
/// for an entry that lasts until it is removed; with none, the entry lasts
/// [BlockListRestAPI#DEFAULT_DAYS] days. An allowed number takes no treatment.
public class BlockRequest {

	private String treatment;
	private String reason;
	private Integer days;
	private String expires;
	private boolean permanent;

	public String getTreatment() {
		return treatment;
	}

	public void setTreatment(String treatment) {
		this.treatment = treatment;
	}

	public String getReason() {
		return reason;
	}

	public void setReason(String reason) {
		this.reason = reason;
	}

	public Integer getDays() {
		return days;
	}

	public void setDays(Integer days) {
		this.days = days;
	}

	public String getExpires() {
		return expires;
	}

	public void setExpires(String expires) {
		this.expires = expires;
	}

	public boolean isPermanent() {
		return permanent;
	}

	public void setPermanent(boolean permanent) {
		this.permanent = permanent;
	}
}
