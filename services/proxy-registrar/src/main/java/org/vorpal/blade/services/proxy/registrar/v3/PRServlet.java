package org.vorpal.blade.services.proxy.registrar.v3;

import java.io.IOException;

import javax.servlet.ServletException;
import javax.servlet.annotation.WebListener;
import javax.servlet.sip.SipApplicationSessionEvent;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.annotation.SipApplicationKey;
import javax.servlet.sip.annotation.security.SipLogin;
import javax.servlet.sip.annotation.security.SipMethodConstraint;
import javax.servlet.sip.annotation.security.SipSecurity;
import javax.annotation.security.DeclareRoles;

import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v3.configuration.SettingsManager;
import org.vorpal.blade.framework.v3.B2buaServlet;

/// The Proxy Registrar — a REGISTER server plus a config-driven forwarder.
///
/// REGISTER requests maintain the location database (one app session per
/// account, indexed by [#sessionKey]). Initial INVITEs fork to every
/// registered contact ([InviteCallflow] over `sendRequestsInParallel`); the
/// b2bua callflows inherited from [B2buaServlet] relay everything in-dialog.
/// With `session:passthru` set in the config, the forwarding callflow
/// stitches the endpoints' Contacts together and drops out of the dialog
/// after setup — proxy-like behavior without the v2 Proxy API.
/// ## Digest authentication
///
/// A device registers and calls only with an account: the container challenges a REGISTER with 401
/// and an INVITE with 407, and checks the answer against the domain's default security realm, never
/// this code. The realm needs a digest identity asserter, such as the container's DBMS Digest
/// Identity Asserter reading `SIP_HA1_MD5` from Vorpal Phone's `BLADE_PHONE_ACCOUNT`; without one
/// this application does not deploy. The digest realm in the challenge is that asserter's
/// `DigestRealmName`. `@SipLogin` names no realm, because there it would name a security realm
/// (`myrealm`), and the default one is meant. An account must be in group [#SIP_USER_ROLE]
/// (mapped to the role of that name in `weblogic.xml`).
@WebListener
@javax.servlet.sip.annotation.SipApplication(distributable = true, loginConfig = @SipLogin(authMethod = "DIGEST"))
@javax.servlet.sip.annotation.SipServlet(loadOnStartup = 1)
@DeclareRoles(PRServlet.SIP_USER_ROLE)
@SipSecurity(sipMethodConstraints = {
		@SipMethodConstraint(value = "REGISTER", rolesAllowed = PRServlet.SIP_USER_ROLE),
		@SipMethodConstraint(value = "INVITE", proxyAuthentication = true, rolesAllowed = PRServlet.SIP_USER_ROLE) })
@javax.servlet.sip.annotation.SipListener
public class PRServlet extends B2buaServlet {
	private static final long serialVersionUID = 2804504496149776315L;
	public static SettingsManager<Settings> settingsManager;

	/// The role, and the realm group, an account needs to register or call.
	public static final String SIP_USER_ROLE = "sip-user";

	@SipApplicationKey
	public static String sessionKey(SipServletRequest request) {
		String key = null;

		switch (request.getMethod()) {
		case "REGISTER":
			key = getAccountName(request.getFrom());
			break;
		}

		sipLogger.finer("sessionKey method=" + request.getMethod() + ", key=" + key);
		return key;
	}

	@Override
	protected void servletCreated(SipServletContextEvent event) throws ServletException, IOException {
		settingsManager = new SettingsManager<Settings>(event) {
			@Override
			protected Settings sample() {
				return new SettingsSample();
			}

			@Override
			protected void refreshed(Settings config) {
			}
		};
		sipLogger.finer("PRServlet.servletCreated");
	}

	@Override
	protected void servletDestroyed(SipServletContextEvent event) throws ServletException, IOException {
		sipLogger.finer("PRServlet.servletDestroyed...");
		settingsManager.unregister();
	}

	/// A registration's session expires once its longest contact has lapsed;
	/// report the contacts that went without a REGISTER saying so.
	@Override
	protected void onSessionExpired(SipApplicationSessionEvent event) {
		Object registrar = event.getApplicationSession().getAttribute("registrar");
		if (registrar instanceof Registrar) {
			((Registrar) registrar).lapsed();
		}
	}

	@Override
	protected Callflow chooseCallflow(SipServletRequest request) throws ServletException, IOException {
		switch (request.getMethod()) {
		case "REGISTER":
			return new RegisterCallflow();
		case "INVITE":
			if (request.isInitial()) {
				return new InviteCallflow();
			}
			// fall through to the b2bua Reinvite
		default:
			// b2bua dispatch: Reinvite / Terminate / Passthru
			return super.chooseCallflow(request);
		}
	}

	@Override
	public void callStarted(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callAnswered(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callConnected(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callCompleted(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

	@Override
	public void callDeclined(SipServletResponse outboundResponse) throws ServletException, IOException {
	}

	@Override
	public void callAbandoned(SipServletRequest outboundRequest) throws ServletException, IOException {
	}

}
