package org.vorpal.blade.framework.v3.block;

import java.io.Serializable;
import java.time.Instant;

/// One row of a [BlockList]: who is blocked, what happens to their calls, why,
/// who said so, and until when.
public final class BlockEntry implements Serializable {
	private static final long serialVersionUID = 1L;

	/// The caller number or source address, in the form [BlockList#key] gives it.
	public final String key;
	/// `review`, `tarpit` or `decline`; see [BlockList#TREATMENTS]. Null on an
	/// allowed number.
	public final String treatment;
	public final String reason;
	/// Free text kept beside a source address, such as what Fraud Detection saw.
	/// Numbers have no detail column, so it is always null for them.
	public final String detail;
	public final String markedBy;
	public final Instant markedAt;
	/// Null when the entry lasts until it is removed.
	public final Instant expiresAt;

	public BlockEntry(String key, String treatment, String reason, String detail, String markedBy,
			Instant markedAt, Instant expiresAt) {
		this.key = key;
		this.treatment = treatment;
		this.reason = reason;
		this.detail = detail;
		this.markedBy = markedBy;
		this.markedAt = markedAt;
		this.expiresAt = expiresAt;
	}

	/// True while the entry applies to calls.
	public boolean inForce(Instant now) {
		return expiresAt == null || expiresAt.isAfter(now);
	}
}
