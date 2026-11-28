package org.vorpal.blade.services.fraud;

import java.time.Instant;
import java.util.List;

/// What a rule concluded about one source address, with the evidence for it.
public final class Finding {

	/// The rule's name, stored as the block entry's reason, e.g.
	/// `fraud:dial-plan-probe`.
	public final String reason;
	public final String source;
	/// The number the source was after: the trailing digits every variant shared.
	public final String target;
	/// The distinct prefixes it tried in front of the target, in the order first seen.
	public final List<String> prefixes;
	/// The calls behind the finding.
	public final int calls;
	public final Instant first;
	public final Instant last;

	public Finding(String reason, String source, String target, List<String> prefixes, int calls, Instant first,
			Instant last) {
		this.reason = reason;
		this.source = source;
		this.target = target;
		this.prefixes = List.copyOf(prefixes);
		this.calls = calls;
		this.first = first;
		this.last = last;
	}

	/// One line for the block entry's `detail` column and the log: the target,
	/// the prefixes tried and the call count. Cut to `max` characters.
	public String detail(int max) {
		StringBuilder b = new StringBuilder();
		b.append(calls).append(" calls to ...").append(target).append(", ").append(prefixes.size())
				.append(" prefixes:");
		for (String p : prefixes) {
			b.append(' ').append(p.isEmpty() ? "(none)" : p);
		}
		return (b.length() <= max) ? b.toString() : b.substring(0, Math.max(0, max - 3)) + "...";
	}

	@Override
	public String toString() {
		return reason + " " + source + ": " + detail(256);
	}
}
