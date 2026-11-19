package org.vorpal.blade.applications.portal;

import java.lang.reflect.Method;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;

import org.vorpal.blade.framework.v3.security.OidcLoginFilter;

/// Ends every sign-in this browser holds on the server.
///
/// The admin applications share one session cookie, so a WebLogic login lives
/// on in every other application's session after one of them ends its own.
/// WebLogic's `ServletAuthentication.invalidateAll` ends them all.
/// Applications on another server (the engine tier) keep their sessions,
/// which end on their own or through their own sign-out.
final class SignOut {

	private static final Logger log = Logger.getLogger(SignOut.class.getName());

	private SignOut() {
	}

	/// Every session on this server, then the container login. Outside
	/// WebLogic, this application's session alone.
	static void everywhere(HttpServletRequest request) {
		if (!invalidateAll(request)) {
			HttpSession session = request.getSession(false);
			if (session != null) {
				session.invalidate();
			}
		}
		try {
			request.logout();
		} catch (ServletException e) {
			log.log(Level.FINE, "container logout failed", e);
		}
	}

	/// `weblogic.servlet.security.ServletAuthentication.invalidateAll`, called
	/// by reflection: the class is in the server's servlet module, which the
	/// build's WebLogic dependency does not put on the compile path. False
	/// where it is missing or cannot run (outside WebLogic).
	static boolean invalidateAll(HttpServletRequest request) {
		try {
			Method m = Class.forName("weblogic.servlet.security.ServletAuthentication").getMethod("invalidateAll",
					HttpServletRequest.class);
			m.invoke(null, request);
			return true;
		} catch (ReflectiveOperationException | LinkageError e) {
			log.log(Level.FINE, "invalidateAll unavailable", e);
			return false;
		}
	}

	/// True for a sign-in WebLogic's SAML service provider made: someone is
	/// signed in on a server that is a SAML service provider, and not by this
	/// framework's own identity-domain sign-in. A form or basic login cannot be
	/// told apart from a SAML one (WebLogic reports the descriptor's
	/// `auth-method`, `CLIENT_CERT,FORM`, for both), so on such a server every
	/// admin page signs in by SAML and the login form never shows.
	static boolean samlSignIn(boolean signedIn, String authType, boolean serviceProvider) {
		return signedIn && serviceProvider && !OidcLoginFilter.AUTH_TYPE.equals(authType);
	}
}
