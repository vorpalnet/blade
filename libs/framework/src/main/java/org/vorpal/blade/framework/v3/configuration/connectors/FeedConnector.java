package org.vorpal.blade.framework.v3.configuration.connectors;

import java.io.Serializable;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v2.logging.Logger;
import org.vorpal.blade.framework.v3.block.FeedMatch;
import org.vorpal.blade.framework.v3.block.FeedPack;
import org.vorpal.blade.framework.v3.block.Feeds;
import org.vorpal.blade.framework.v3.configuration.Context;
import org.vorpal.blade.framework.v3.configuration.selectors.Selector;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/// Matches the call against the signed indicator packs in a `_templates/`
/// folder ([Feeds]) and writes the strongest match to the context:
///
/// | Variable | Value |
/// |---|---|
/// | `${feed}` | the entry's category, such as `scanner` or `monitor` |
/// | `${feed.confidence}` | 0 to 100 |
/// | `${feed.kind}` | `address`, `caller`, `dialed` or `userAgent` |
/// | `${feed.value}` | the entry that matched: an address, range, number prefix or text |
/// | `${feed.pack}` | the pack and version, such as `scanners@42` |
///
/// With no match nothing is written, so `${feed}` stays empty. The connector
/// decides nothing: routing reads these and picks the outcome, which is how a
/// site runs a pack in shadow first, tagging the calls it matches with
/// `X-Call-Screen: watch;reason=feed-...` and blocking none, then turns on
/// the clauses that act on it.
///
/// Matching is in memory on the call thread, with no database round trip:
/// see [org.vorpal.blade.framework.v3.block.FeedIndex].
///
/// The key expressions name where the pipeline put each part of the call.
/// One left empty is not looked up.
@JsonPropertyOrder({ "type", "id", "description", "folder", "trustedKeys", "address", "caller", "dialed",
		"userAgent", "variable" })
public class FeedConnector extends Connector implements Serializable {
	private static final long serialVersionUID = 1L;

	private String folder = "feeds";
	private List<String> trustedKeys = new LinkedList<>();
	private String address = "${source}";
	private String caller = "${ani}";
	private String dialed = "${dnis}";
	private String userAgent = "${userAgent}";
	private String variable = "feed";

	@JsonIgnore
	private transient volatile Feeds feeds;

	public FeedConnector() {
	}

	@JsonPropertyDescription("Folder of signed pack files, under _templates/ so the Configurator pushes them to every engine. Default feeds")
	public String getFolder() { return folder; }
	public void setFolder(String folder) { this.folder = folder; feeds = null; }

	@JsonPropertyDescription("Public keys (base64 X.509, EC P-256) whose packs this site loads. A pack signed by any other key is refused")
	public List<String> getTrustedKeys() { return trustedKeys; }
	public void setTrustedKeys(List<String> trustedKeys) {
		this.trustedKeys = (trustedKeys != null) ? trustedKeys : new LinkedList<>();
		feeds = null;
	}

	@JsonPropertyDescription("${var} template for the call's source address. Default ${source}")
	public String getAddress() { return address; }
	public void setAddress(String address) { this.address = address; }

	@JsonPropertyDescription("${var} template for the calling number. Default ${ani}")
	public String getCaller() { return caller; }
	public void setCaller(String caller) { this.caller = caller; }

	@JsonPropertyDescription("${var} template for the dialed number, matched against toll-fraud destinations. Default ${dnis}")
	public String getDialed() { return dialed; }
	public void setDialed(String dialed) { this.dialed = dialed; }

	@JsonPropertyDescription("${var} template for the User-Agent header. Default ${userAgent}")
	public String getUserAgent() { return userAgent; }
	public void setUserAgent(String userAgent) { this.userAgent = userAgent; }

	@JsonPropertyDescription("Context variable for the matched category; the other values go in <variable>.confidence, .kind, .value and .pack. Default feed")
	public String getVariable() { return variable; }
	public void setVariable(String variable) { this.variable = variable; }

	/// Selectors are meaningless here; the match is written to `variable`.
	@Override
	@JsonIgnore
	public List<Selector> getSelectors() {
		return super.getSelectors();
	}

	/// The packs this connector reads, for the block-list API's status and check.
	@JsonIgnore
	public Feeds feeds() {
		Feeds f = feeds;
		if (f == null) {
			synchronized (this) {
				if (feeds == null) {
					Path root = Paths.get(TEMPLATES_DIR).toAbsolutePath().normalize();
					Path dir = root.resolve(folder != null ? folder : "").normalize();
					if (!dir.startsWith(root)) throw new IllegalArgumentException(tag() + " folder is outside _templates/: " + folder);
					feeds = Feeds.shared(dir, keys());
				}
				f = feeds;
			}
		}
		return f;
	}

	/// Read `f` instead of the folder under `_templates/`; for tests.
	@JsonIgnore
	public void useFeeds(Feeds f) {
		feeds = f;
	}

	private List<PublicKey> keys() {
		List<PublicKey> keys = new ArrayList<>();
		for (String k : trustedKeys) {
			try {
				keys.add(FeedPack.publicKey(k));
			} catch (Exception e) {
				Logger log = SettingsManager.getSipLogger();
				if (log != null) log.warning(tag() + " trusted key is not a base64 EC public key: " + k);
			}
		}
		return keys;
	}

	@Override
	public CompletableFuture<Void> invoke(Context ctx) {
		if (ctx == null || variable == null) return CompletableFuture.completedFuture(null);
		try {
			match(ctx);
		} catch (Exception e) {
			Logger log = SettingsManager.getSipLogger();
			if (log != null) log.warning(ctx.getRequest(), tag() + " failed: " + e);
		}
		return CompletableFuture.completedFuture(null);
	}

	/// Matches and writes; the match, or null.
	FeedMatch match(Context ctx) {
		Feeds f = feeds();
		FeedMatch m = f.index().match(value(ctx, address), value(ctx, caller), value(ctx, dialed),
				value(ctx, userAgent));
		if (m == null) return null;
		f.hit(m);
		ctx.put(variable, m.entry.category);
		ctx.put(variable + ".confidence", Integer.toString(m.entry.confidence));
		ctx.put(variable + ".kind", m.entry.kind.name());
		ctx.put(variable + ".value", m.entry.value);
		ctx.put(variable + ".pack", m.pack + "@" + m.version);
		Logger log = SettingsManager.getSipLogger();
		if (log != null && log.isLoggable(Level.FINE)) log.fine(ctx.getRequest(), tag() + " matched " + m);
		return m;
	}

	private static String value(Context ctx, String template) {
		if (template == null || template.isEmpty()) return null;
		String v = ctx.resolve(template);
		return (v == null || v.isEmpty() || v.contains("${")) ? null : v;
	}

	static final String TEMPLATES_DIR = "./config/custom/vorpal/_templates/";
}
