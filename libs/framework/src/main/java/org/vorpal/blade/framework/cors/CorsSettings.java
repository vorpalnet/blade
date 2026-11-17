package org.vorpal.blade.framework.cors;

import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Which web pages on other sites may call this domain's HTTP APIs from a
/// browser: the domain-wide `config/custom/vorpal/blade-cors.json`, applied by
/// [CorsFilter] and [SameOriginFilter] in every BLADE application, live.
///
/// **One file for the domain, not one per application.** A page that calls
/// tpcc usually calls transfer and context too, and an operator thinks of
/// "the customer's portal" once. The Configurator owns the file: it writes a
/// default on first start, publishes a form for it (the schema is generated
/// from this class), and on a save (or Publish) copies it to every server
/// through each server's `Templates` MBean (`TemplatesMXBean.writeDomainFile`),
/// the channel `_templates/` files already travel. There are no cluster or
/// server variants: a copy under `_clusters/` or `_servers/` is not read.
///
/// **Live.** [#current] looks at the file at most once a second and re-reads
/// it when its time or size changed, so a published change takes effect within
/// a second on every server, with no restart and no redeploy. A file that
/// cannot be read keeps the last good list and logs why; a first read that
/// fails allows nothing.
///
/// **The old JVM properties still work.** With no file on a server, the
/// filters read `-Dblade.cors.allowedOrigins` and `-Dblade.cors.exposeHeaders`
/// as before. Once the file is there it alone counts, and a property still set
/// is logged as ignored: the Configurator seeds the first file from the
/// AdminServer's properties, so a domain that set them keeps its origins.
@JsonPropertyOrder({ "allowedOrigins", "exposeHeaders", "maxAgeSeconds" })
public class CorsSettings implements Serializable {

	private static final long serialVersionUID = 1L;
	private static final Logger LOG = Logger.getLogger(CorsSettings.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper()
			.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	/// The file's name without `.json`: its schema is `_schemas/blade-cors.jschema`.
	public static final String NAME = "blade-cors";
	/// The file's name in `config/custom/vorpal/`.
	public static final String FILE_NAME = NAME + ".json";
	/// The file, relative to the server's domain home (its working directory).
	public static final Path FILE = Paths.get("config/custom/vorpal", FILE_NAME);

	/// How often [#current] looks at the file, at most.
	static final long CHECK_NANOS = 1_000_000_000L;

	private List<String> allowedOrigins = new ArrayList<>();
	private List<String> exposeHeaders = new ArrayList<>();
	private int maxAgeSeconds = 600;

	public CorsSettings() {
	}

	@JsonPropertyDescription("Web pages allowed to call this domain's HTTP APIs from a browser, by origin: scheme, "
			+ "host and port, such as https://portal.example.com or https://portal.example.com:8443. No path. "
			+ "Case and a default port (443, 80) do not matter. Such a page may send credentials and read the "
			+ "answer; any other site's page gets no CORS headers, and its POST, PUT and DELETE are refused. "
			+ "Empty: no other site's page may call. Applied by every application within a second of publishing.")
	public List<String> getAllowedOrigins() {
		return allowedOrigins;
	}

	public void setAllowedOrigins(List<String> allowedOrigins) {
		this.allowedOrigins = (allowedOrigins == null) ? new ArrayList<>() : allowedOrigins;
	}

	@JsonPropertyDescription("Response headers an allowed page's script may read beyond the few every browser "
			+ "shows (Content-Type, Cache-Control and the like), such as Location after a create. Empty: none.")
	public List<String> getExposeHeaders() {
		return exposeHeaders;
	}

	public void setExposeHeaders(List<String> exposeHeaders) {
		this.exposeHeaders = (exposeHeaders == null) ? new ArrayList<>() : exposeHeaders;
	}

	@JsonPropertyDescription("How long, in seconds, a browser may reuse a preflight's answer before asking again. "
			+ "Browsers cap it (Chrome at 7200, Firefox at 86400). Default 600.")
	public int getMaxAgeSeconds() {
		return maxAgeSeconds;
	}

	public void setMaxAgeSeconds(int maxAgeSeconds) {
		this.maxAgeSeconds = Math.max(0, maxAgeSeconds);
	}

	/// The default file: no origins, unless the JVM properties name some, which
	/// it carries over so a domain that set them keeps working.
	public static CorsSettings seeded() {
		return seeded(Collections.<String>emptySet());
	}

	/// [#seeded], plus `moreOrigins`: those the other servers' start
	/// arguments name, which the Configurator reads from the domain's
	/// configuration (a property set only on the engines, as for the API
	/// Explorer's "try it", is otherwise lost when the file takes over).
	public static CorsSettings seeded(java.util.Collection<String> moreOrigins) {
		CorsSettings s = new CorsSettings();
		Set<String> origins = new LinkedHashSet<>(CorsFilter.parseOrigins(System.getProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY)));
		origins.addAll(moreOrigins);
		s.setAllowedOrigins(new ArrayList<>(origins));
		s.setExposeHeaders(new ArrayList<>(CorsFilter.parseOrigins(System.getProperty(CorsFilter.EXPOSE_HEADERS_PROPERTY))));
		return s;
	}

	/// What the filters apply: the allowed origins in [CorsFilter#normalize]d
	/// form, the expose list as one header value (null for none), the
	/// preflight cache time, and where they came from, for the log.
	public static final class Active {
		public final Set<String> origins;
		public final String exposeHeaders;
		public final int maxAgeSeconds;
		public final String source;

		Active(Set<String> origins, String exposeHeaders, int maxAgeSeconds, String source) {
			this.origins = Collections.unmodifiableSet(origins);
			this.exposeHeaders = exposeHeaders;
			this.maxAgeSeconds = maxAgeSeconds;
			this.source = source;
		}

		/// True when no other site's page may call: the filters do nothing.
		public boolean off() {
			return origins.isEmpty();
		}
	}

	private static final Object LOCK = new Object();
	private static volatile Active active;
	private static volatile long checkedAt;
	private static long seenModified = Long.MIN_VALUE;
	private static long seenSize = -1;

	/// What applies now on this server, from [#FILE] when it exists, else from
	/// the JVM properties. Cheap: the file is looked at once a second.
	public static Active current() {
		Active a = active;
		long now = System.nanoTime();
		if (a != null && now - checkedAt < CHECK_NANOS) {
			return a;
		}
		synchronized (LOCK) {
			if (active != null && now - checkedAt < CHECK_NANOS) {
				return active;
			}
			active = refresh(FILE, active);
			checkedAt = System.nanoTime();
			return active;
		}
	}

	/// Reads `file` when it changed since the last look, else keeps `previous`.
	static Active refresh(Path file, Active previous) {
		long modified, size;
		try {
			modified = Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : -1;
			size = modified < 0 ? -1 : Files.size(file);
		} catch (IOException e) {
			modified = -1;
			size = -1;
		}
		if (previous != null && modified == seenModified && size == seenSize) {
			return previous;
		}
		seenModified = modified;
		seenSize = size;
		Active next = read(file, previous, System.getProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY),
				System.getProperty(CorsFilter.EXPOSE_HEADERS_PROPERTY));
		if (previous == null || !next.origins.equals(previous.origins) || !next.source.equals(previous.source)) {
			LOG.info("CORS: " + (next.off() ? "no other site's page may call" : "allowed origins " + next.origins)
					+ " (" + next.source + ")");
		}
		return next;
	}

	/// The settings in `file`, or the properties when there is no file; a file
	/// that cannot be read keeps `previous` (nothing at all on a first read).
	static Active read(Path file, Active previous, String propertyOrigins, String propertyExpose) {
		if (!Files.isRegularFile(file)) {
			return active(CorsFilter.parseOrigins(propertyOrigins), CorsFilter.parseOrigins(propertyExpose), 600,
					propertyOrigins == null || propertyOrigins.trim().isEmpty() ? "no " + FILE_NAME
							: "-D" + CorsFilter.ALLOWED_ORIGINS_PROPERTY + ", no " + FILE_NAME);
		}
		CorsSettings s;
		try {
			s = MAPPER.readValue(file.toFile(), CorsSettings.class);
		} catch (IOException e) {
			LOG.log(Level.WARNING, "CORS: " + file + " could not be read; "
					+ (previous == null ? "allowing no other site's page" : "keeping the last good list"), e);
			return previous != null ? previous
					: new Active(new LinkedHashSet<>(), null, 600, FILE_NAME + " unreadable");
		}
		if (propertyOrigins != null && !propertyOrigins.trim().isEmpty()) {
			LOG.warning("CORS: -D" + CorsFilter.ALLOWED_ORIGINS_PROPERTY + " is ignored: " + FILE_NAME
					+ " is present and decides");
		}
		Set<String> dropped = new LinkedHashSet<>();
		for (String o : s.getAllowedOrigins()) {
			if (o != null && !o.trim().isEmpty() && CorsFilter.normalize(o) == null) {
				dropped.add(o);
			}
		}
		if (!dropped.isEmpty()) {
			LOG.warning("CORS: not origins, ignored: " + dropped + " (an origin is scheme://host[:port], no path)");
		}
		return active(new LinkedHashSet<>(s.getAllowedOrigins()), new LinkedHashSet<>(s.getExposeHeaders()),
				s.getMaxAgeSeconds(), FILE_NAME);
	}

	private static Active active(Set<String> origins, Set<String> expose, int maxAge, String source) {
		Set<String> normal = new LinkedHashSet<>();
		for (String o : origins) {
			String n = CorsFilter.normalize(o);
			if (n != null) {
				normal.add(n);
			}
		}
		Set<String> headers = new LinkedHashSet<>();
		for (String h : expose) {
			if (h != null && !h.trim().isEmpty()) {
				headers.add(h.trim());
			}
		}
		return new Active(normal, headers.isEmpty() ? null : String.join(", ", headers), maxAge, source);
	}

	/// Forgets what was read, so the next [#current] reads again (tests).
	static void reset() {
		synchronized (LOCK) {
			active = null;
			checkedAt = 0;
			seenModified = Long.MIN_VALUE;
			seenSize = -1;
		}
	}
}
