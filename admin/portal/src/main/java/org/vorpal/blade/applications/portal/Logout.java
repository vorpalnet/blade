package org.vorpal.blade.applications.portal;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.naming.InitialContext;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/// GET /logout: signs the browser out of every application on this server
/// ([SignOut#everywhere]) and shows the login page.
///
/// An identity-domain sign-in reaches here from an application's
/// `/oidc/logout?then=/blade/portal/logout`, which first ends the session at
/// the identity domain with the ID token only that application holds. The
/// path is public in `web.xml` for that reason: the identity domain returns
/// a browser with no WebLogic login.
///
/// A SAML sign-in goes first to WebLogic's own single logout,
/// `/saml2/sp/slo/init`, which ends the session at the identity provider and
/// then here: ending only the local session would leave the identity
/// provider's, and the next page would sign the browser straight back in.
/// WebLogic returns the browser to `slo_redirect_uri` only when that value is
/// listed, exactly, in the server's Single Sign-On Services setting "Service
/// Provider Single Logout Redirect URIs" ([#RETURN]); otherwise it sends it
/// to the service provider's default URL. On the way back the browser holds
/// no sign-in, so the local sign-out runs and the browser goes to
/// [#SIGN_IN_AGAIN], which a SAML server answers with the identity
/// provider's sign-in page; the login form is for servers without SAML.
public class Logout extends HttpServlet {

	private static final long serialVersionUID = 1L;
	private static final Logger log = Logger.getLogger(Logout.class.getName());

	/// WebLogic's service-provider-initiated single logout.
	static final String SAML_SIGN_OUT = "/saml2/sp/slo/init";

	/// Where single logout returns the browser: this page.
	static final String RETURN = "/blade/portal/logout";

	/// Where a SAML server sends a signed-out browser: a protected page, so
	/// the identity provider's sign-in, and then the dashboard.
	static final String SIGN_IN_AGAIN = "/blade/dashboard/";

	@Override
	public final void doGet(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
		response.setHeader("Cache-Control", "no-cache, no-store");
		response.setHeader("Pragma", "no-cache");
		boolean saml = samlServiceProvider();
		if (SignOut.samlSignIn(request.getUserPrincipal() != null, request.getAuthType(), saml)) {
			response.sendRedirect(SAML_SIGN_OUT + "?slo_redirect_uri=" + RETURN);
			return;
		}
		SignOut.everywhere(request);
		response.sendRedirect(saml ? SIGN_IN_AGAIN : request.getContextPath() + "/login.jsp");
	}

	/// Whether this server's Single Sign-On Services act as a SAML service
	/// provider. False when it cannot be read (outside WebLogic).
	private static boolean samlServiceProvider() {
		try {
			MBeanServer mbs = (MBeanServer) new InitialContext().lookup("java:comp/env/jmx/runtime");
			ObjectName runtime = new ObjectName("com.bea:Name=RuntimeService,Type=weblogic.management.mbeanservers.runtime.RuntimeServiceMBean");
			ObjectName server = (ObjectName) mbs.getAttribute(runtime, "ServerConfiguration");
			ObjectName sso = (ObjectName) mbs.getAttribute(server, "SingleSignOnServices");
			return sso != null && Boolean.TRUE.equals(mbs.getAttribute(sso, "ServiceProviderEnabled"));
		} catch (Exception e) {
			log.log(Level.FINE, "single sign-on services unreadable", e);
			return false;
		}
	}
}
