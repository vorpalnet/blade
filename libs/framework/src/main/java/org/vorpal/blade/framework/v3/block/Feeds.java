package org.vorpal.blade.framework.v3.block;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.configuration.connectors.TemplateCache;

/// The packs in one folder, verified and indexed. Every `*.json` file in the
/// folder is a signed [FeedPack]; a file that fails verification is reported
/// in [#status] and left out, and the rest still load.
///
/// The folder sits under `_templates/`, so the Configurator pushes a pack to
/// every engine as it pushes a SQL template: a pack downloaded or copied onto
/// the admin server reaches the cluster with no step of its own. Files are
/// read through [TemplateCache], so a replaced pack is seen within a second of
/// the folder's next look, and the folder is listed at most once every
/// [#LIST_MILLIS].
///
/// When two files carry the same pack name, the higher version is used. A new
/// [FeedIndex] is built only when a file changed or an entry expired.
public final class Feeds {

	/// How long a listing of the folder is trusted before the folder is listed again.
	static final long LIST_MILLIS = 5000;

	/// One file's outcome, for an operator: the pack it holds or why it was refused.
	public static final class Status {
		public final String file;
		public final FeedPack pack;
		public final String error;
		/// Calls this pack's entries matched since the application started.
		public final long hits;

		Status(String file, FeedPack pack, String error, long hits) {
			this.file = file;
			this.pack = pack;
			this.error = error;
			this.hits = hits;
		}
	}

	private static final class Built {
		final Map<Path, String> texts;
		final List<Status> status;
		final FeedIndex index;
		final long listed;

		Built(Map<Path, String> texts, List<Status> status, FeedIndex index, long listed) {
			this.texts = texts;
			this.status = status;
			this.index = index;
			this.listed = listed;
		}
	}

	private final Path folder;
	private final List<PublicKey> trusted;
	private final ConcurrentHashMap<String, LongAdder> hits = new ConcurrentHashMap<>();
	private volatile Built built;

	public Feeds(Path folder, List<PublicKey> trusted) {
		this.folder = folder;
		this.trusted = trusted;
	}

	private static final ConcurrentHashMap<String, Feeds> SHARED = new ConcurrentHashMap<>();

	/// The one [Feeds] in this JVM for `folder` and `trusted`: a configuration
	/// reload builds new connectors, and they keep the loaded packs and the hit
	/// counts instead of verifying every file again.
	public static Feeds shared(Path folder, List<PublicKey> trusted) {
		StringBuilder key = new StringBuilder(folder.toAbsolutePath().normalize().toString());
		for (PublicKey k : trusted) key.append(' ').append(FeedPack.keyId(k));
		return SHARED.computeIfAbsent(key.toString(), k -> new Feeds(folder, trusted));
	}

	public Path folder() {
		return folder;
	}

	/// The index to match this call against, rebuilt first when the folder or an
	/// expiry calls for it.
	public FeedIndex index() {
		return current(System.currentTimeMillis()).index;
	}

	/// Each file in the folder, newest look.
	public List<Status> status() {
		List<Status> out = new ArrayList<>();
		for (Status s : current(System.currentTimeMillis()).status) {
			LongAdder n = (s.pack != null) ? hits.get(s.pack.name) : null;
			out.add(new Status(s.file, s.pack, s.error, (n != null) ? n.sum() : 0));
		}
		return out;
	}

	/// Counts one call matched by `m`, for [#status].
	public void hit(FeedMatch m) {
		if (m != null) hits.computeIfAbsent(m.pack, k -> new LongAdder()).increment();
	}

	private Built current(long now) {
		Built b = built;
		if (b != null && now - b.listed < LIST_MILLIS && !expired(b, now)) return b;
		synchronized (this) {
			b = built;
			if (b != null && now - b.listed < LIST_MILLIS && !expired(b, now)) return b;
			Map<Path, String> texts = read();
			if (b != null && same(b.texts, texts) && !expired(b, now)) {
				b = new Built(b.texts, b.status, b.index, now);
			} else {
				b = build(texts, Instant.ofEpochMilli(now), now);
			}
			built = b;
			return b;
		}
	}

	private static boolean expired(Built b, long now) {
		Instant until = b.index.validUntil();
		return until != null && !until.isAfter(Instant.ofEpochMilli(now));
	}

	/// Same files with the same text: [TemplateCache] hands back the same
	/// instance until a file changes, so identity is enough.
	private static boolean same(Map<Path, String> a, Map<Path, String> b) {
		if (a.size() != b.size()) return false;
		for (Map.Entry<Path, String> e : a.entrySet()) {
			if (b.get(e.getKey()) != e.getValue()) return false;
		}
		return true;
	}

	private Map<Path, String> read() {
		Map<Path, String> texts = new TreeMap<>();
		if (!Files.isDirectory(folder)) return texts;
		try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
			for (Path f : files) {
				try {
					String text = TemplateCache.read(f);
					if (text != null) texts.put(f, text);
				} catch (IOException e) {
					warn("Feeds: cannot read " + f + ": " + e);
				}
			}
		} catch (IOException e) {
			warn("Feeds: cannot list " + folder + ": " + e);
		}
		return texts;
	}

	private Built build(Map<Path, String> texts, Instant now, long listed) {
		Built old = built;
		Map<String, FeedPack> byName = new LinkedHashMap<>();
		Map<FeedPack, String> fileOf = new IdentityHashMap<>();
		List<Status> status = new ArrayList<>();
		for (Map.Entry<Path, String> f : texts.entrySet()) {
			String file = f.getKey().getFileName().toString();
			try {
				FeedPack p = FeedPack.open(f.getValue(), trusted);
				fileOf.put(p, file);
				FeedPack other = byName.get(p.name);
				if (other == null || p.version > other.version) {
					byName.put(p.name, p);
					if (other != null) status.add(new Status(fileOf.get(other), other, "superseded by version " + p.version, 0));
				} else {
					status.add(new Status(file, p, "superseded by version " + other.version, 0));
				}
			} catch (IllegalArgumentException e) {
				status.add(new Status(file, null, e.getMessage(), 0));
			}
		}
		for (FeedPack p : byName.values()) {
			status.add(new Status(fileOf.get(p), p, p.inForce(now) ? null : "expired " + p.expires, 0));
		}
		status.sort((a, b) -> a.file.compareTo(b.file));
		FeedIndex index = FeedIndex.build(byName.values(), now);
		if (old == null || !same(old.texts, texts)) report(status, index);
		return new Built(texts, Collections.unmodifiableList(status), index, listed);
	}

	private void report(List<Status> status, FeedIndex index) {
		for (Status s : status) {
			if (s.error == null) {
				info("Feeds: loaded " + s.file + ": " + s.pack.name + " version "
						+ s.pack.version + ", " + s.pack.entries.size() + " entries, signed by " + s.pack.signedBy);
			} else {
				warn("Feeds: not using " + s.file + ": " + s.error);
			}
		}
		info("Feeds: " + index.size() + " indicators in force from " + folder);
	}

	private static void info(String message) {
		if (SettingsManager.getSipLogger() != null) SettingsManager.getSipLogger().info(message);
	}

	private static void warn(String message) {
		if (SettingsManager.getSipLogger() != null) SettingsManager.getSipLogger().warning(message);
	}
}
