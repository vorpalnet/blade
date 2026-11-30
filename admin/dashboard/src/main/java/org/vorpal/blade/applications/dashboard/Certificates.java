package org.vorpal.blade.applications.dashboard;

import java.net.InetSocketAddress;
import java.net.URI;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.vorpal.blade.framework.v3.events.Problems;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// The certificate every TLS listener in the domain presents, read the way a
/// client reads it: the dashboard connects to each secure channel's address
/// (HTTPS, SIP-TLS) and takes the certificate from the handshake. No keystore
/// is opened and no password is needed, and what is checked is what callers
/// get, whatever the keystore holds.
///
/// Read once an hour from the minute sampling ([AppSampling]), so a
/// certificate is watched whether or not anyone has the board open. Inside
/// `warningDays` of expiry it is one issue under Operations › Issues, however
/// many listeners present it (a domain's HTTPS and SIP-TLS listeners usually
/// share one), and goes once every listener that presented it presents a
/// renewed one.
///
/// **Raised once a day.** The issue is shown live from this reading
/// ([#open], merged by [OpsServlet]), so it never needs an event to stay on
/// the board. The `problem.raised` that notifies and is stored goes out when
/// the certificate enters its window and then once a day, restating the days
/// left. When it last went out is kept in
/// `servers/<this server>/data/blade-dashboard/certificates.json` beside
/// [CrashRestarts]' record, so a redeploy or restart of the dashboard sends
/// nothing new.
///
/// **The handshake trusts anything.** It only reads the certificate, sends
/// nothing, and closes: an expired or self-signed certificate is exactly what
/// it must be able to see.
final class Certificates {

	private static final Logger logger = Logger.getLogger(Certificates.class.getName());

	static final long EVERY_MS = 3_600_000L;
	static final int TIMEOUT_MS = 5_000;

	/// The latest reading, one entry per listener.
	static volatile List<Map<String, Object>> latest = Collections.emptyList();
	static volatile long readAt;
	/// How often a certificate's warning is raised again while it lasts.
	static final long RAISE_EVERY_MS = 86_400_000L;

	private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

	/// `{ "certificates": { key: { "summary", "firstRaised", "lastRaised", "listeners": [address...] } }, "legacyCleared": true }`:
	/// each certificate inside its warning window. Loaded from [#file] once.
	private static ObjectNode state;

	/// How a warning goes out: [Problems], or a test's own.
	interface Raiser {
		void raise(String key, String summary);

		void clear(String key);
	}

	static Raiser raiser = new Raiser() {
		@Override
		public void raise(String key, String summary) {
			Problems.raise(key, summary, null);
		}

		@Override
		public void clear(String key) {
			Problems.clear(key);
		}
	};

	private Certificates() {
	}

	/// Read every listener again if the last reading is an hour old.
	static void refresh(MBeanServer dr, int warningDays, long now) {
		if (now - readAt < EVERY_MS) {
			return;
		}
		readAt = now;
		List<Map<String, Object>> found = new ArrayList<>();
		for (Map.Entry<String, String[]> l : listeners(dr).entrySet()) {
			found.add(read(l.getValue()[0], l.getValue()[1], l.getKey(), now));
		}
		latest = found;
		synchronized (Certificates.class) {
			ObjectNode s = load();
			warn(s, found, warningDays, now, raiser);
			save(s);
		}
	}

	/// One issue per certificate inside `warningDays` of expiry: raised when
	/// it enters, again each [#RAISE_EVERY_MS], cleared once no listener that
	/// presented it still does (an unreadable listener clears nothing).
	/// Package-private for the test.
	static void warn(ObjectNode s, List<Map<String, Object>> found, int warningDays, long now, Raiser r) {
		ObjectNode certs = s.with("certificates");
		if (!s.path("legacyCleared").asBoolean()) {
			// Before 2026-11-27 each listener was its own issue: close those once.
			for (Map<String, Object> f : found) {
				r.clear("cert:" + f.get("server") + ":" + f.get("address"));
			}
			s.put("legacyCleared", true);
		}
		Map<String, List<Map<String, Object>>> byCert = new LinkedHashMap<>();
		Map<String, String> presenting = new LinkedHashMap<>();
		for (Map<String, Object> f : found) {
			if (f.get("certificate") == null) {
				continue;
			}
			presenting.put((String) f.get("address"), (String) f.get("certificate"));
			if (((Number) f.get("daysLeft")).longValue() <= warningDays) {
				byCert.computeIfAbsent((String) f.get("certificate"), k -> new ArrayList<>()).add(f);
			}
		}
		for (Map.Entry<String, List<Map<String, Object>>> c : byCert.entrySet()) {
			ObjectNode one = certs.with(c.getKey());
			String summary = summary(c.getValue());
			one.put("summary", summary);
			com.fasterxml.jackson.databind.node.ArrayNode at = one.putArray("listeners");
			c.getValue().forEach(f -> at.add((String) f.get("address")));
			if (!one.has("firstRaised")) {
				one.put("firstRaised", now);
			}
			if (now - one.path("lastRaised").asLong(0) >= RAISE_EVERY_MS) {
				r.raise(c.getKey(), summary);
				one.put("lastRaised", now);
			}
		}
		java.util.Iterator<Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it = certs.fields();
		while (it.hasNext()) {
			Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> e = it.next();
			if (byCert.containsKey(e.getKey())) {
				continue;
			}
			boolean gone = true;
			for (com.fasterxml.jackson.databind.JsonNode a : e.getValue().path("listeners")) {
				String presentsNow = presenting.get(a.asText());
				if (presentsNow == null || presentsNow.equals(e.getKey())) {
					gone = false; // unreadable, or still that certificate (outside the window: settings changed)
				}
			}
			if (gone || e.getValue().path("listeners").isEmpty()) {
				r.clear(e.getKey());
				it.remove();
			}
		}
	}

	/// `The certificate for ashburn.vorpal.net expires in 30 days (2026-12-28), presented by AdminServer, engine1, engine2`:
	/// the servers, each once. A listener's address is how the certificate was
	/// read, not what anyone knows it by, so it is left out.
	static String summary(List<Map<String, Object>> listeners) {
		Map<String, Object> first = listeners.get(0);
		long left = ((Number) first.get("daysLeft")).longValue();
		java.util.Set<String> servers = new java.util.TreeSet<>();
		for (Map<String, Object> f : listeners) {
			servers.add(String.valueOf(f.get("server")));
		}
		String by = String.join(", ", servers);
		return "The certificate for " + first.get("name") + " "
				+ (left < 0 ? "expired " + -left + " days ago" : "expires in " + left + (left == 1 ? " day" : " days"))
				+ " (" + java.time.Instant.ofEpochMilli(((Number) first.get("notAfter")).longValue()).toString().substring(0, 10)
				+ "), presented by " + by;
	}

	/// Each certificate inside its window, as a `problem.raised` reads: the
	/// rows [OpsServlet] shows live, opened at its first raise.
	static synchronized com.fasterxml.jackson.databind.node.ArrayNode open() {
		com.fasterxml.jackson.databind.node.ArrayNode out = MAPPER.createArrayNode();
		ObjectNode s = load();
		s.with("certificates").fields().forEachRemaining(e -> {
			ObjectNode p = out.addObject();
			p.put("application", "blade-dashboard");
			p.put("appName", "blade-dashboard");
			p.put("key", e.getKey());
			p.put("summary", e.getValue().path("summary").asText());
			p.put("node", System.getProperty("weblogic.Name", "AdminServer"));
			p.put("server", System.getProperty("weblogic.Name", "AdminServer"));
			p.put("time", java.time.Instant.ofEpochMilli(e.getValue().path("firstRaised").asLong()).toString());
		});
		return out;
	}

	static java.nio.file.Path file() {
		return java.nio.file.Paths.get("servers", System.getProperty("weblogic.Name", "AdminServer"), "data",
				"blade-dashboard", "certificates.json");
	}

	private static ObjectNode load() {
		if (state != null) {
			return state;
		}
		try {
			java.nio.file.Path f = file();
			if (java.nio.file.Files.exists(f)) {
				com.fasterxml.jackson.databind.JsonNode read = MAPPER.readTree(java.nio.file.Files.readAllBytes(f));
				if (read instanceof ObjectNode) {
					return state = (ObjectNode) read;
				}
			}
		} catch (Exception e) {
			logger.log(Level.WARNING, "certificates.json unreadable, starting a new record: " + e);
		}
		return state = MAPPER.createObjectNode();
	}

	private static void save(ObjectNode s) {
		try {
			java.nio.file.Path f = file();
			java.nio.file.Files.createDirectories(f.getParent());
			java.nio.file.Path tmp = f.resolveSibling("certificates.json.tmp");
			java.nio.file.Files.write(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(s));
			java.nio.file.Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
					java.nio.file.StandardCopyOption.ATOMIC_MOVE);
		} catch (Exception e) {
			logger.log(Level.WARNING, "certificates.json not written: " + e);
		}
	}

	/// Whether `host` (as a URI gives it: `[0:0:0:0:0:0:0:1%lo]`, `127.0.0.1`,
	/// `localhost`) is this machine's loopback. A literal address is read
	/// without a name lookup.
	static boolean loopback(String host) {
		if (host == null) {
			return false;
		}
		String h = host.replaceAll("^\\[|\\]$", "");
		int scope = h.indexOf('%');
		if (scope >= 0) {
			h = h.substring(0, scope);
		}
		if (h.equalsIgnoreCase("localhost")) {
			return true;
		}
		try {
			return (h.indexOf(':') >= 0 || h.matches("[0-9.]+")) && java.net.InetAddress.getByName(h).isLoopbackAddress();
		} catch (Exception notAnAddress) {
			return false;
		}
	}

	/// Secure listeners by `host:port`: {server, protocol}. HTTPS, T3S and the
	/// rest share a port, and one handshake reads it once.
	static Map<String, String[]> listeners(MBeanServer dr) {
		Map<String, String[]> out = new LinkedHashMap<>();
		try {
			for (ObjectName on : dr.queryNames(new ObjectName("com.bea:Type=ServerChannelRuntime,*"), null)) {
				Object url = HealthServlet.get(dr, on, "PublicURL");
				if (url == null) {
					continue;
				}
				URI u = URI.create(String.valueOf(url));
				String scheme = String.valueOf(u.getScheme()).toLowerCase(java.util.Locale.ROOT);
				if (!(scheme.equals("https") || scheme.equals("sips") || scheme.equals("t3s"))) {
					continue;
				}
				// A loopback channel is no caller's listener, and another server's
				// loopback cannot be reached from here: read as a failure, it raised
				// "unreadable" for certificates nobody is ever shown.
				if (loopback(u.getHost())) {
					continue;
				}
				String key = u.getHost() + ":" + u.getPort();
				String[] seen = out.get(key);
				// One name per port, the one a person knows it by.
				if (seen == null || (!seen[1].equals("https") && !seen[1].equals("sips"))) {
					out.put(key, new String[] { on.getKeyProperty("Location"), scheme });
				}
			}
		} catch (Exception e) {
			logger.log(Level.FINE, "channels unreadable", e);
		}
		return out;
	}

	private static Map<String, Object> read(String server, String protocol, String address, long now) {
		Map<String, Object> r = new LinkedHashMap<>();
		r.put("server", server);
		r.put("protocol", protocol);
		r.put("address", address);
		try {
			X509Certificate cert = presented(address);
			long left = (cert.getNotAfter().getTime() - now) / 86_400_000L;
			r.put("subject", cert.getSubjectX500Principal().getName());
			r.put("issuer", cert.getIssuerX500Principal().getName());
			r.put("notAfter", cert.getNotAfter().getTime());
			r.put("daysLeft", left);
			r.put("name", commonName(cert.getSubjectX500Principal().getName()));
			r.put("certificate", "cert:" + commonName(cert.getSubjectX500Principal().getName()) + ":"
					+ cert.getSerialNumber().toString(16).toUpperCase(java.util.Locale.ROOT));
		} catch (Exception e) {
			r.put("error", e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
		}
		return r;
	}

	/// `CN=ashburn.vorpal.net,O=…` → `ashburn.vorpal.net`; the whole name when it has no CN.
	static String commonName(String dn) {
		for (String part : dn.split(",")) {
			if (part.trim().startsWith("CN=")) {
				return part.trim().substring(3);
			}
		}
		return dn;
	}

	/// The leaf certificate a TLS listener presents.
	static X509Certificate presented(String address) throws Exception {
		int colon = address.lastIndexOf(':');
		SSLContext ctx = SSLContext.getInstance("TLS");
		ctx.init(null, new TrustManager[] { new X509TrustManager() {
			@Override
			public void checkClientTrusted(X509Certificate[] chain, String auth) {
			}

			@Override
			public void checkServerTrusted(X509Certificate[] chain, String auth) {
			}

			@Override
			public X509Certificate[] getAcceptedIssuers() {
				return new X509Certificate[0];
			}
		} }, null);
		try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
			s.connect(new InetSocketAddress(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1))),
					TIMEOUT_MS);
			s.setSoTimeout(TIMEOUT_MS);
			s.startHandshake();
			Certificate[] chain = s.getSession().getPeerCertificates();
			return (X509Certificate) chain[0];
		}
	}
}
