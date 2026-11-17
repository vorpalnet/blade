package org.vorpal.blade.framework.v3.diagnostics;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import javax.servlet.sip.SipServletRequest;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Framework-level tracing policy: the armed [TraceRule]s that decide which live
/// calls get source-line traced, edited in the Configurator and published live.
///
/// This is the "arm a Selector at runtime, catch the calls, remove it" control.
/// It's framework-level (one place arms tracing across every service) rather
/// than per-service, so an operator debugging a chain says "trace calls from
/// this From, anywhere" once. It's OFF by default and does nothing until a rule
/// is added, so it's safe to leave deployed.
///
/// [#armFor] is called once when a call is first seen (the initial request); a
/// match arms that call's `SipApplicationSession`. Each application decides for
/// itself, and the viewer joins their records by the call's X-Vorpal-ID.
public class Diagnostics implements Serializable {
	private static final long serialVersionUID = 1L;

	protected boolean enabled = false;
	protected List<TraceRule> rules = new ArrayList<>();

	@JsonPropertyDescription("Master switch. When false, no call is ever traced regardless of the rules below.")
	public boolean isEnabled() {
		return enabled && armed(System.currentTimeMillis());
	}

	/// True while some rule has time left: the last one expiring switches
	/// tracing off with no timer, on the next call that asks.
	private boolean armed(long now) {
		if (rules == null) {
			return false;
		}
		for (TraceRule r : rules) {
			if (r != null && !r.isExpired(now)) {
				return true;
			}
		}
		return false;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	@JsonPropertyDescription("Arming rules: each a Selector (which calls) and when it expires. Empty: nothing traced.")
	public List<TraceRule> getRules() {
		return rules;
	}

	public void setRules(List<TraceRule> rules) {
		this.rules = rules;
	}

	/// The rule this request matches, or null. Evaluated once per call, at the
	/// first message this application sends or receives for it; the caller then
	/// calls `Callflow.enableTrace(appSession)` on a non-null result. An expired
	/// rule is skipped before the request is touched.
	public TraceRule armFor(SipServletRequest request) {
		if (!enabled || request == null || rules == null) {
			return null;
		}
		long now = System.currentTimeMillis();
		for (TraceRule rule : rules) {
			if (rule == null || rule.getSelector() == null || rule.isExpired(now)) {
				continue;
			}
			if (rule.getSelector().findKey(request) != null) {
				return rule;
			}
		}
		return null;
	}
}
