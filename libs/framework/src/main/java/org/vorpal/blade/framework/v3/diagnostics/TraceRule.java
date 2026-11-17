package org.vorpal.blade.framework.v3.diagnostics;

import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Selector;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// One arming rule for per-call tracing: a [Selector] that decides WHICH calls
/// to trace, and the moment the rule expires.
///
/// The Selector reuses BLADE's matching primitive (`From`, `To`, any header),
/// so "trace calls from +1-555-…" is a Selector on `From`. There is no cap on
/// how many calls a rule takes: real traffic passes any cap in seconds. A rule
/// instead stops matching at [#getExpiresAt], so one a tester forgets cannot
/// trace forever; the calls it caught stay in the buffer.
public class TraceRule implements Serializable {
	private static final long serialVersionUID = 1L;

	protected String label;
	protected Selector selector;
	protected long expiresAt;

	public TraceRule() {
	}

	/// `expiresAt` is epoch milliseconds; 0 never expires.
	public TraceRule(String label, Selector selector, long expiresAt) {
		this.label = label;
		this.selector = selector;
		this.expiresAt = expiresAt;
	}

	@JsonPropertyDescription("Human label for this trace rule, e.g. \"debugging customer_a dropped calls\".")
	public String getLabel() {
		return label;
	}

	public void setLabel(String label) {
		this.label = label;
	}

	@JsonPropertyDescription("Which calls to trace: a Selector (match on From, To, any header).")
	public Selector getSelector() {
		return selector;
	}

	public void setSelector(Selector selector) {
		this.selector = selector;
	}

	@JsonPropertyDescription("When the rule stops matching new calls, in epoch milliseconds. 0 never expires.")
	public long getExpiresAt() {
		return expiresAt;
	}

	public void setExpiresAt(long expiresAt) {
		this.expiresAt = expiresAt;
	}

	/// True once the rule's time is up: it matches no new call.
	@JsonIgnore
	public boolean isExpired(long now) {
		return expiresAt > 0 && now >= expiresAt;
	}
}
