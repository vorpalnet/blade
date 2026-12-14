package org.vorpal.blade.services.webrtc;

import javax.media.mscontrol.MsControlFactory;
import java.util.Properties;
import java.util.ServiceLoader;

import javax.media.mscontrol.spi.Driver;
import javax.servlet.annotation.WebListener;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.annotation.SipApplication;
import javax.servlet.sip.annotation.SipListener;
import javax.servlet.sip.annotation.SipServlet;

import org.vorpal.blade.framework.v3.configuration.SettingsManager;
import org.vorpal.blade.framework.v3.AsyncSipServlet;
import org.vorpal.blade.framework.v3.Callflow;
import org.vorpal.blade.framework.v3.media.MediaCallflow;
import org.vorpal.blade.framework.v3.security.JwtAuthConfig;
import org.vorpal.blade.services.webrtc.v3.MessageToBrowser;

/// The SIP half of the WebRTC gateway.
///
/// One WAR holds both this and [SignalEndpoint]; WebLogic runs the SIP and WebSocket containers over
/// a shared classloader, so a call arriving on a SIP trunk and a browser arriving on `wss://` meet
/// in the same application with no bridge between them.
///
/// ## Media is optional
///
/// The JSR-309 driver is resolved the same way `proto/player` resolves it — from the registered
/// driver, with its properties passed through verbatim — and **failing to find one is not fatal**.
/// Browser-to-browser calls are relayed peer-to-peer and never touch a media server, so a
/// deployment with no media plane at all still places and receives calls between browsers. What it
/// cannot do is reach a phone, because a phone cannot speak ICE or DTLS-SRTP and something has to
/// terminate one side and speak the other. Nor can any downstream service — recording,
/// transcription, conferencing — get at a relayed call's audio, which is encrypted directly between
/// the two browsers; anchoring is what makes media available to anything at all.
@WebListener
@SipApplication(distributable = true)
@SipServlet(loadOnStartup = 1)
@SipListener
public class WebrtcServlet extends AsyncSipServlet {
	private static final long serialVersionUID = 1L;

	/// Read by [SignalEndpoint] on every `session.connect`. Static because the
	/// WebSocket container builds its own endpoint instances and hands them no
	/// reference to the SIP servlet; this is the seam between the two halves of
	/// the converged application.
	public static SettingsManager<WebrtcSettings> settings;

	/// This engine's SIP interface, captured at startup from the standard
	/// `javax.servlet.sip.outboundInterfaces` context attribute. It is the host
	/// and port [BrowserRegistration] writes into every contact — the address
	/// that makes a registered browser's contact routable back to this node.
	private static volatile javax.servlet.sip.SipURI outboundInterface;

	public static javax.servlet.sip.SipURI outboundInterface() {
		return outboundInterface;
	}

	@Override
	protected void servletCreated(SipServletContextEvent event) {
		try {
			captureOutboundInterface(event);
		} catch (RuntimeException e) {
			sipLogger.severe("WebrtcServlet: could not read the outbound interfaces: " + e);
		}
		if (outboundInterface == null) {
			outboundInterface = fallbackInterface();
		}
		try {
			settings = new SettingsManager<WebrtcSettings>(event) {
				@Override
				protected WebrtcSettings sample() {
					return new WebrtcSettingsSample();
				}

				@Override
				protected void refreshed(WebrtcSettings config) {
				}
			};
			JwtAuthConfig jwt = jwtConfig();
			if (jwt == null || !jwt.isEnabled()) {
				sipLogger.severe("WebrtcServlet: browser authentication is DISABLED — "
						+ "any client that can reach this node may claim any address and place calls. "
						+ "Set jwt.enabled and jwt.jwksUri in webrtc.json to close it.");
			} else {
				sipLogger.info("WebrtcServlet: browser authentication enabled; issuer=" + jwt.getIssuer()
						+ ", jwks=" + jwt.getJwksUri());
			}
		} catch (Exception e) {
			// Without settings the authenticator sees a null config, which is the
			// open path — so this cannot be allowed to pass quietly.
			sipLogger.severe("WebrtcServlet: could not load settings, so browser authentication "
					+ "is NOT in force: " + e.getMessage());
		}

		try {
			WebrtcSettings current = (settings == null) ? null : settings.getCurrent();
			String wanted = (current == null) ? null : current.getDriverName();
			Driver driver = findDriver(wanted);
			if (driver == null) {
				if (wanted != null && !wanted.isEmpty()) {
					// Asked for a specific driver and it is not installed. Still not fatal — the
					// relayed path needs no media plane — but it is a configuration mistake rather
					// than a deployment without media, and the two deserve different volumes.
					sipLogger.severe("WebrtcServlet: no JSR-309 driver named '" + wanted + "' is registered — "
							+ "check driverName in webrtc.json; calls to phones will not work");
				} else {
					sipLogger.info("WebrtcServlet: no JSR-309 driver registered — "
							+ "browser-to-browser calls will work; calls to phones will not");
				}
				return;
			}
			MediaCallflow.setMsControlFactory(driver.getFactory(mediaProperties(current)));
			sipLogger.info("WebrtcServlet: media driver '" + driver.getName() + "' installed");
		} catch (Exception e) {
			// Don't fail deployment: the relayed path needs nothing from the media plane.
			sipLogger.severe("WebrtcServlet: could not obtain a JSR-309 factory: " + e.getMessage());
		}
	}

	/// A call's application session ended: its browser can take no more events ([BrowserCalls]), and
	/// its socket holds it no longer ([BrowserRegistry]).
	@Override
	protected void onSessionDestroyed(javax.servlet.sip.SipApplicationSessionEvent event) {
		if (event != null && event.getApplicationSession() != null) {
			BrowserCalls.forget(event.getApplicationSession().getId());
			BrowserRegistry.forgetCall(event.getApplicationSession().getId());
		}
	}

	@Override
	protected void servletDestroyed(SipServletContextEvent event) {
		sipLogger.info("WebrtcServlet: stopped");
		try {
			// A driver may own threads (node probes) and control channels; an undeploy must stop
			// them or the old classloader lives on. Vendor-neutral: only AutoCloseable is assumed.
			// Calls another engine handed to this one hold their own control sessions; close them too,
			// or each lingers on the media server after the undeploy.
			MediaCallflow.releaseAllReattached();
			MsControlFactory factory = MediaCallflow.getMsControlFactory();
			if (factory instanceof AutoCloseable) {
				try {
					((AutoCloseable) factory).close();
				} catch (Exception ignore) {
					// best effort
				}
			}
			MediaCallflow.setMsControlFactory(null);
			if (settings != null) {
				settings.unregister();
			}
		} catch (Exception e) {
			sipLogger.warning("WebrtcServlet: settings MBean not unregistered: " + e);
		}
	}

	@Override
	protected Callflow chooseCallflow(SipServletRequest request) {
		// In-dialog requests reach the callflow's own continuations through the framework; only a
		// new call, or a room's message for a browser, needs one chosen.
		if (request.isInitial()) {
			switch (request.getMethod()) {
			case "INVITE":
				return new InboundToBrowser();
			case "MESSAGE":
				return new MessageToBrowser();
			default:
				break;
			}
		}
		return null;
	}

	/// The live browser-authentication settings, or null when the app has none —
	/// which [BrowserAuthenticator] treats as "refuse", not as "allow".
	public static JwtAuthConfig jwtConfig() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		return (current == null) ? null : current.getJwt();
	}

	/// The roles, beyond the admin roles, whose tokens may connect a browser; empty when settings are
	/// not loaded.
	public static java.util.List<String> browserRoles() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		return (current == null || current.getBrowserRoles() == null) ? java.util.Collections.emptyList()
				: current.getBrowserRoles();
	}

	/// The event types [FarSideEvents] relays to browsers; empty when settings are not loaded.
	public static java.util.List<String> relayedEventTypes() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		return (current == null || current.getRelayedEventTypes() == null) ? java.util.Collections.emptyList()
				: current.getRelayedEventTypes();
	}

	/// How long a call waits for its browser after the socket closes
	/// ([WebrtcSettings#getResumeSeconds]): 30 when settings are not loaded, 0 for no wait.
	public static int resumeSeconds() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		Integer s = (current == null) ? null : current.getResumeSeconds();
		return (s == null) ? 30 : Math.max(0, s);
	}

	/// The configured media policy, AUTO when settings are not loaded.
	public static MediaMode mediaMode() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		return (current == null || current.getMediaMode() == null) ? MediaMode.AUTO : current.getMediaMode();
	}

	/// Whether calls to `targetAor` always pass their media straight through
	/// ([WebrtcSettings#getRelayTargets]).
	public static boolean relaysTo(String targetAor) {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		if (current == null || targetAor == null) {
			return false;
		}
		for (String pattern : current.getRelayTargets()) {
			try {
				if (pattern != null && targetAor.matches(pattern)) {
					return true;
				}
			} catch (java.util.regex.PatternSyntaxException e) {
				// a bad pattern matches nothing
			}
		}
		return false;
	}

	/// Expires for the REGISTER sent on a browser's behalf. The setter clamps,
	/// so the only case handled here is settings not being loaded at all.
	public static int registerExpiresSeconds() {
		SettingsManager<WebrtcSettings> sm = settings;
		WebrtcSettings current = (sm == null) ? null : sm.getCurrent();
		return (current == null || current.getRegisterExpiresSeconds() == null)
				? 3600 : current.getRegisterExpiresSeconds();
	}

	/// Pick the interface browsers' contacts will name. First TCP interface,
	/// else the first of any transport — TCP because the fork that comes back
	/// through it carries a full SDP body, which UDP would fragment.
	@SuppressWarnings("unchecked")
	private void captureOutboundInterface(SipServletContextEvent event) {
		Object attribute = event.getServletContext().getAttribute("javax.servlet.sip.outboundInterfaces");
		if (!(attribute instanceof java.util.List) || ((java.util.List<?>) attribute).isEmpty()) {
			sipLogger.severe("WebrtcServlet: no javax.servlet.sip.outboundInterfaces — "
					+ "browser registrations cannot build a routable contact");
			return;
		}
		java.util.List<javax.servlet.sip.SipURI> interfaces = (java.util.List<javax.servlet.sip.SipURI>) attribute;
		// The container parses each entry as it is read, and an engine listening on every address
		// lists the IPv6 loopback with its zone id, `sips:[0:0:0:0:0:0:0:1%lo]`, which its own
		// parser refuses with IllegalArgumentException. Skip such an entry rather than let it end
		// servletCreated before the settings load (the gateway then refuses every browser).
		javax.servlet.sip.SipURI chosen = null;
		for (int i = 0; i < interfaces.size(); i++) {
			javax.servlet.sip.SipURI candidate;
			try {
				candidate = interfaces.get(i);
			} catch (IllegalArgumentException unparseable) {
				sipLogger.warning("WebrtcServlet: skipping outbound interface " + i + ": " + unparseable.getMessage());
				continue;
			}
			if (chosen == null) {
				chosen = candidate;
			}
			if ("tcp".equalsIgnoreCase(candidate.getTransportParam())) {
				chosen = candidate;
				break;
			}
		}
		if (chosen == null) {
			sipLogger.severe("WebrtcServlet: no outbound interface parses; "
					+ "browser registrations cannot build a routable contact");
			return;
		}
		outboundInterface = chosen;
		sipLogger.info("WebrtcServlet: contact interface " + chosen);
	}

	/// The SIP port a contact names when the container lists no interface we can read: the
	/// standard one, which the engines listen on.
	private static final int SIP_PORT = 5060;

	/// A contact interface when the container's list cannot be read: this host's first site-local
	/// IPv4 address, on [#SIP_PORT] over TCP. An engine listening on every address lists the IPv6
	/// loopback with its zone id, which the container's own parser refuses, and on some engines the
	/// whole list then fails to read; without this every browser registered there is unreachable.
	/// Null when the host has no such address.
	private static javax.servlet.sip.SipURI fallbackInterface() {
		try {
			for (java.net.NetworkInterface nic : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
				if (!nic.isUp() || nic.isLoopback()) {
					continue;
				}
				for (java.net.InetAddress address : java.util.Collections.list(nic.getInetAddresses())) {
					if (address instanceof java.net.Inet4Address && address.isSiteLocalAddress()) {
						javax.servlet.sip.SipURI uri = getSipFactory().createSipURI(null, address.getHostAddress());
						uri.setPort(SIP_PORT);
						uri.setTransportParam("tcp");
						sipLogger.warning("WebrtcServlet: no readable outbound interface; contact interface " + uri
								+ " from " + nic.getName());
						return uri;
					}
				}
			}
		} catch (Exception e) {
			sipLogger.severe("WebrtcServlet: no fallback contact interface: " + e);
		}
		sipLogger.severe("WebrtcServlet: no contact interface at all; browser registrations cannot build a routable contact");
		return null;
	}

	/// The installed JSR-309 driver, or null if none is on the classpath.
	///
	/// Deliberately **not** `javax.media.mscontrol.spi.DriverManager`. That class dates from 2009 and
	/// discovers drivers through `sun.misc.Service`, which was removed in Java 9 — so merely touching
	/// `DriverManager` on a modern JVM throws `ClassNotFoundException: sun.misc.Service` and, from a
	/// servlet with `loadOnStartup`, fails the whole deployment. `ServiceLoader` reads exactly the
	/// same `META-INF/services/javax.media.mscontrol.spi.Driver` entries, so discovery is unchanged.
	/// @param wanted the configured `driverName`, or null/blank to take whichever driver is
	///               registered — the usual case, since a deployment installs one
	private static Driver findDriver(String wanted) {
		Driver first = null;
		for (Driver driver : ServiceLoader.load(Driver.class, WebrtcServlet.class.getClassLoader())) {
			if (wanted != null && !wanted.isEmpty()) {
				if (wanted.equals(driver.getName())) {
					return driver;
				}
			} else if (first == null) {
				first = driver;
			}
		}
		return first;
	}

	/// Driver settings from `webrtc.json`, handed to the driver verbatim.
	///
	/// These used to be harvested from servlet context init-parameters, which meant the one part of
	/// this application an operator most needs to change — where the media server is — was the one
	/// part not in its configuration file. It also swept in every unrelated context parameter the
	/// container happened to expose. No BLADE application ships a `<context-param>`, so nothing was
	/// configured this way in practice; `proto/player` already reads the same settings from its own
	/// configuration, and this matches it.
	private static Properties mediaProperties(WebrtcSettings current) {
		Properties properties = new Properties();
		if (current != null && current.getDriverProperties() != null) {
			properties.putAll(current.getDriverProperties());
		}
		return properties;
	}
}
