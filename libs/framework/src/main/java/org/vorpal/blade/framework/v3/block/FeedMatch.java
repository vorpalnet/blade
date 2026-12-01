package org.vorpal.blade.framework.v3.block;

import java.io.Serializable;

/// A [FeedEntry] that matched a call, with the pack and version it came from,
/// so a blocked call can always be traced to the release that blocked it.
public final class FeedMatch implements Serializable {
	private static final long serialVersionUID = 1L;

	public final FeedEntry entry;
	public final String pack;
	public final long version;

	public FeedMatch(FeedEntry entry, String pack, long version) {
		this.entry = entry;
		this.pack = pack;
		this.version = version;
	}

	@Override
	public String toString() {
		return pack + "@" + version + " " + entry.kind + " " + entry.value + " " + entry.category + " "
				+ entry.confidence;
	}
}
