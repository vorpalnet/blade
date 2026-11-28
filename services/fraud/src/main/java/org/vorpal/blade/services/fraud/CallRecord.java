package org.vorpal.blade.services.fraud;

import java.time.Instant;

/// One call as Fraud Detection sees it: where it came from, what it dialed, and
/// whether the caller ever confirmed it.
///
/// `source` and `dialed` come from the call's `callStarted` event, whose
/// `source` and `requestUri` fields the application's `analytics.events`
/// selectors put there. `connected` is true when a `callConnected` event (the
/// caller's ACK) followed.
public final class CallRecord {

	public final String source;
	public final String dialed;
	public final boolean connected;
	public final Instant at;

	public CallRecord(String source, String dialed, boolean connected, Instant at) {
		this.source = source;
		this.dialed = dialed;
		this.connected = connected;
		this.at = at;
	}

	/// The user part of a request URI: `sip:+0014692423620@192.0.2.1:5060;user=phone`
	/// gives `+0014692423620`. Null when there is none.
	public static String userPart(String requestUri) {
		if (requestUri == null) {
			return null;
		}
		String s = requestUri.trim();
		int colon = s.indexOf(':');
		if (s.startsWith("sip") && colon > 0) {
			s = s.substring(colon + 1);
		}
		int at = s.indexOf('@');
		if (at < 0) {
			return null;
		}
		s = s.substring(0, at);
		int semi = s.indexOf(';');
		if (semi >= 0) {
			s = s.substring(0, semi);
		}
		return s.isEmpty() ? null : s;
	}
}
