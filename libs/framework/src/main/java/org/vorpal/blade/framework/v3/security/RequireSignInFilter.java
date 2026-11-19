package org.vorpal.blade.framework.v3.security;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/// Asks every HTTP caller of this application to sign in, when its settings
/// say `"requireSignIn": true` (the v3 `Configuration`). Off by default, and
/// then it passes everything straight through.
///
/// **Why a filter, not `web.xml`.** An application whose security constraints
/// leave its API open (a constraint with no `auth-constraint` beside one that
/// names a role opens the path, as the servlet specification combines them)
/// cannot be closed by configuration: the constraints are fixed at deploy. This
/// asks the container to authenticate the caller (`request.authenticate`),
/// which sends the application's own challenge, a 401 with `WWW-Authenticate:
/// Basic` for a BASIC `login-config`. A caller with good credentials goes on;
/// a caller without them never reaches the application. Proved on WebLogic
/// with such a pair of constraints: an unauthenticated GET went from 200 to
/// 401.
///
/// **What passes regardless.** `OPTIONS`, so a browser's CORS preflight (sent
/// without credentials) is still answered, and the OpenAPI document
/// (`openapi.json`, `openapi.yaml`), which describes the API and holds no call.
///
/// **Needs a `login-config`.** With none, the container cannot ask; the
/// caller is refused 401 and that is logged once.
///
/// The switch is per application (statics are per WAR, the framework being
/// bundled in each), set by the settings manager on every load
/// ([#setRequired]), so turning it on or off is a Publish, not a redeploy.
public class RequireSignInFilter implements Filter {

	private static final Logger LOG = Logger.getLogger(RequireSignInFilter.class.getName());

	private static volatile boolean required;
	private static volatile boolean warned;

	/// Turns the requirement on or off for this application.
	public static void setRequired(boolean on) {
		if (on != required) {
			LOG.info("requireSignIn " + (on ? "on: every HTTP caller must sign in" : "off"));
		}
		required = on;
	}

	public static boolean isRequired() {
		return required;
	}

	@Override
	public void init(FilterConfig filterConfig) {
		// nothing: the switch is set by the settings manager
	}

	@Override
	public void doFilter(ServletRequest req, ServletResponse resp, FilterChain chain)
			throws IOException, ServletException {
		if (required && req instanceof HttpServletRequest && !exempt((HttpServletRequest) req)
				&& ((HttpServletRequest) req).getUserPrincipal() == null) {
			HttpServletRequest request = (HttpServletRequest) req;
			HttpServletResponse response = (HttpServletResponse) resp;
			boolean in;
			try {
				in = request.authenticate(response);
			} catch (ServletException e) {
				if (!warned) {
					warned = true;
					LOG.log(Level.WARNING, "requireSignIn is on, but this application cannot ask for sign-in "
							+ "(no login-config in its web.xml): refusing unauthenticated callers", e);
				}
				response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Sign-in required");
				return;
			}
			if (!in) {
				return; // the container has sent its challenge
			}
		}
		chain.doFilter(req, resp);
	}

	/// True for what needs no sign-in: a CORS preflight, and the API's description.
	static boolean exempt(HttpServletRequest request) {
		if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
			return true;
		}
		String uri = request.getRequestURI();
		return uri != null && (uri.endsWith("/openapi.json") || uri.endsWith("/openapi.yaml"));
	}

	@Override
	public void destroy() {
	}
}
