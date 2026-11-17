package org.vorpal.blade.framework.cors;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/// Cross-origin filter for BLADE's HTTP APIs, registered fleet-wide via the
/// framework's `META-INF/web-fragment.xml` (so it applies to every WAR that
/// bundles the framework JAR, i.e. all of them).
///
/// **What it allows comes from [CorsSettings]:** the domain-wide
/// `blade-cors.json`, read live, or with no such file the JVM properties
/// [#ALLOWED_ORIGINS_PROPERTY] and [#EXPOSE_HEADERS_PROPERTY]. With no origin
/// allowed it passes every request straight through and adds no headers.
///
/// **For an allowed origin** it adds `Access-Control-Allow-Origin` (the
/// browser's own spelling of the origin) and `Access-Control-Allow-Credentials:
/// true`, so the page may send its credentials and read the answer, plus
/// `Access-Control-Expose-Headers` when the settings list any. A wildcard `*`
/// is never sent: it is invalid with credentials, and reflecting any origin
/// with credentials would hand every site the caller's session.
///
/// **Origins are compared in one form** ([#normalize]): scheme and host in
/// lower case, the scheme's default port dropped, no trailing slash. So
/// `https://Portal.example.com:443/` in the settings matches the browser's
/// `https://portal.example.com`.
///
/// **A preflight is an `OPTIONS` that asks** (`Access-Control-Request-Method`):
/// it is answered here, 204, with the method and headers it asked for and the
/// settings' cache time. A plain `OPTIONS` goes on to the application. A
/// preflight that asks for a private network (Chrome's
/// `Access-Control-Request-Private-Network`, a public page calling a private
/// address) is granted too. `Vary: Origin` is on every reply while any origin
/// is allowed, so a cache never hands one site's answer to another.
///
/// **The container answers first.** WebLogic checks a WAR's security
/// constraints before any filter runs, so a preflight to a path that requires
/// sign-in gets a 401 and never reaches this filter. A REST path meant for
/// cross-origin callers opens `OPTIONS` alone with a constraint that has no
/// `auth-constraint` (tpcc, transfer and context do). For the same reason a
/// 401 or 403 the container sends on the real call carries no CORS headers,
/// and the browser reports it as a CORS failure rather than a refusal.
public class CorsFilter implements Filter {

	/// System property holding the comma-separated list of origins allowed to
	/// make credentialed cross-origin requests, read only when the server has
	/// no `blade-cors.json` ([CorsSettings]).
	public static final String ALLOWED_ORIGINS_PROPERTY = "blade.cors.allowedOrigins";

	/// System property holding the comma-separated list of response headers to
	/// surface to the browser via `Access-Control-Expose-Headers`, read only when
	/// the server has no `blade-cors.json` ([CorsSettings]).
	public static final String EXPOSE_HEADERS_PROPERTY = "blade.cors.exposeHeaders";

	@Override
	public void init(FilterConfig filterConfig) {
		// nothing: each request reads CorsSettings.current(), which is live
	}

	/// Parse a comma-separated origin list into a set, trimming blanks.
	public static Set<String> parseOrigins(String csv) {
		Set<String> out = new LinkedHashSet<>();
		if (csv != null) {
			for (String token : csv.split(",")) {
				String trimmed = token.trim();
				if (!trimmed.isEmpty()) {
					out.add(trimmed);
				}
			}
		}
		return out;
	}

	/// The allowed origins from a comma-separated list, each [#normalize]d;
	/// an entry that is not an origin is dropped.
	public static Set<String> allowedOrigins(String csv) {
		Set<String> out = new LinkedHashSet<>();
		for (String o : parseOrigins(csv)) {
			String n = normalize(o);
			if (n != null) {
				out.add(n);
			}
		}
		return out;
	}

	/// An origin in the form origins are compared in: `scheme://host[:port]`,
	/// scheme and host in lower case, the scheme's default port dropped; null
	/// for anything that is not an http or https origin (including `null`).
	public static String normalize(String origin) {
		if (origin == null) {
			return null;
		}
		URI uri;
		try {
			uri = URI.create(origin.trim());
		} catch (IllegalArgumentException e) {
			return null;
		}
		String scheme = uri.getScheme() == null ? null : uri.getScheme().toLowerCase(Locale.ROOT);
		if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null) {
			return null;
		}
		int port = uri.getPort();
		boolean defaultPort = port == -1 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
		String host = uri.getHost().toLowerCase(Locale.ROOT);
		return scheme + "://" + host + (defaultPort ? "" : ":" + port);
	}

	@Override
	public void doFilter(ServletRequest req, ServletResponse resp, FilterChain chain)
			throws IOException, ServletException {

		CorsSettings.Active cors = CorsSettings.current();
		if (cors.off() || !(req instanceof HttpServletRequest)) {
			chain.doFilter(req, resp);
			return;
		}

		HttpServletRequest request = (HttpServletRequest) req;
		HttpServletResponse response = (HttpServletResponse) resp;
		String origin = request.getHeader("Origin");
		// The answer depends on Origin whether or not it is allowed, so a cache
		// between here and the browser must not hand one origin's reply to another.
		response.addHeader("Vary", "Origin");

		if (origin == null || !cors.origins.contains(normalize(origin))) {
			// Same-origin request, or an origin we don't recognize — leave it
			// untouched so behavior matches the pre-CORS world.
			chain.doFilter(req, resp);
			return;
		}

		response.setHeader("Access-Control-Allow-Origin", origin);
		response.setHeader("Access-Control-Allow-Credentials", "true");
		if (cors.exposeHeaders != null) {
			response.setHeader("Access-Control-Expose-Headers", cors.exposeHeaders);
		}

		String requestedMethod = request.getHeader("Access-Control-Request-Method");
		if ("OPTIONS".equalsIgnoreCase(request.getMethod()) && requestedMethod != null) {
			// Preflight: echo the requested method/headers and cache the grant.
			response.setHeader("Access-Control-Allow-Methods",
					requestedMethod != null ? requestedMethod : "GET, POST, PUT, DELETE, OPTIONS");
			String requestedHeaders = request.getHeader("Access-Control-Request-Headers");
			if (requestedHeaders != null) {
				response.setHeader("Access-Control-Allow-Headers", requestedHeaders);
			}
			if ("true".equalsIgnoreCase(request.getHeader("Access-Control-Request-Private-Network"))) {
				response.setHeader("Access-Control-Allow-Private-Network", "true");
			}
			response.addHeader("Vary", "Access-Control-Request-Method, Access-Control-Request-Headers");
			response.setHeader("Access-Control-Max-Age", String.valueOf(cors.maxAgeSeconds));
			response.setStatus(HttpServletResponse.SC_NO_CONTENT);
			return;
		}

		chain.doFilter(req, resp);
	}

	@Override
	public void destroy() {
	}
}
