/*
 * MIT License
 *
 * Copyright (c) 2021 Vorpal Networks, LLC (https://vorpal.net)
 *  
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.vorpal.blade.framework;

import java.io.IOException;
import java.io.Serializable;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

import javax.servlet.ServletException;
import javax.servlet.sip.Parameterable;
import javax.servlet.sip.Proxy;
import javax.servlet.sip.ServletParseException;
import javax.servlet.sip.ServletTimer;
import javax.servlet.sip.SessionKeepAlive;
import javax.servlet.sip.SessionKeepAlive.Refresher;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipFactory;
import javax.servlet.sip.SipServletMessage;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;
import javax.servlet.sip.SipSession.State;
import javax.servlet.sip.SipSessionsUtil;
import javax.servlet.sip.SipURI;
import javax.servlet.sip.TimerService;
import javax.servlet.sip.UAMode;
import javax.servlet.sip.URI;

import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.v3.net.CallOrigin;
import org.vorpal.blade.framework.v3.net.Legs;
import org.vorpal.blade.framework.v2.config.KeepAliveParameters;
import org.vorpal.blade.framework.v2.config.KeepAliveParameters.KeepAlive;
import org.vorpal.blade.framework.v2.config.SessionParameters;
import org.vorpal.blade.framework.v2.keepalive.KeepAliveExpiry;
import org.vorpal.blade.framework.v2.logging.Color;
import org.vorpal.blade.framework.v2.logging.Logger;
import org.vorpal.blade.framework.v2.logging.Logger.Direction;
import org.vorpal.blade.framework.sip.DetachedResponse;

public abstract class Callflow implements Serializable {

	public enum GlareState {
		ALLOW, // no glare, process all messages
		QUEUE, // okay to queue requests that come in out of order
		PROTECT, // protect against glare by issuing 491
	}

	private static final long serialVersionUID = 1L;
	protected static SipFactory sipFactory;
	protected static SipSessionsUtil sipUtil;
	protected static TimerService timerService;
	protected static Logger sipLogger;
	protected static SessionParameters sessionParameters;

	public static SessionParameters getSessionParameters() {
		return sessionParameters;
	}

	public static void setSessionParameters(SessionParameters sessionParameters) {
		Callflow.sessionParameters = sessionParameters;
	}

	// Useful strings
	public static final String INVITE = "INVITE";
	public static final String ACK = "ACK";
	public static final String BYE = "BYE";
	public static final String CANCEL = "CANCEL";
	public static final String REGISTER = "REGISTER";
	public static final String OPTIONS = "OPTIONS";
	public static final String PRACK = "PRACK";
	public static final String SUBSCRIBE = "SUBSCRIBE";
	public static final String NOTIFY = "NOTIFY";
	public static final String PUBLISH = "PUBLISH";
	public static final String INFO = "INFO";
	public static final String UPDATE = "UPDATE";
	public static final String REFER = "REFER";
	public static final String MESSAGE = "MESSAGE";
	public static final String SIP = "SIP";
	public static final String Contact = "Contact";
	public static final String RELIABLE = "100rel";
	public static final String SESSION_EXPIRES = "Session-Expires";
	public static final String MIN_SE = "Min-SE";
	public static final String X_VORPAL_SESSION = "X-Vorpal-Session";
	public static final String X_VORPAL_ID = "X-Vorpal-ID";

	protected static final String REQUEST_CALLBACK_ = "REQUEST_CALLBACK_";
	protected static final String RESPONSE_CALLBACK_ = "RESPONSE_CALLBACK_";
	protected static final String PROXY_CALLBACK_ = "PROXY_CALLBACK_";
	public static final String LINKED_SESSION = "LINKED_SESSION";
	protected static final String WITHHOLD_RESPONSE = "WITHHOLD_RESPONSE";

	private static final String VORPAL_SESSION = "VORPAL_SESSION";
	private static final String VORPAL_DIALOG = "VORPAL_DIALOG";

	/// SipApplicationSession attribute: the expiration (minutes) BLADE last applied
	/// in [#extendSessionExpiration], i.e. the highest-wins result of config, an
	/// upstream `se`, a `Session-Expires` header, and the time already remaining
	/// (which captures a developer's own higher `setExpires` made at or before
	/// setup). The expiration probe restores THIS on a confirmed refresh rather
	/// than the config default, so it never lowers an intentionally longer
	/// lifetime. The JSR-359 API exposes only the absolute due time
	/// (`getExpirationTime`), never the delta, and by the time `sessionExpired`
	/// fires the session has already expired — so the applied value cannot be read
	/// back and must be cached here when set. A developer `setExpires` made
	/// mid-call, after setup and bypassing BLADE, is not seen and cannot be cached.
	static final String VORPAL_APPSESSION_EXPIRES = "VORPAL_APPSESSION_EXPIRES";

	/// Request and SipApplicationSession attribute: this application anchors the
	/// call's media itself, so the framework's keep-alive neither claims the call's
	/// refresh nor probes it on expiry. Set with [#declineKeepAlive].
	public static final String NO_KEEP_ALIVE = "noKeepAlive";

	/// The SDP content type, `application/sdp`.
	public static final String APPLICATION_SDP = "application/sdp";

	public static final String DIALOG_PARAM = "dialog";
	/// Parameterable key on X-Vorpal-ID carrying the transport-level
	/// address of whoever sent the original INVITE into OCCAS. Populated
	/// by the first BLADE service to see a new request; propagated by
	/// downstream forwards. Absent for purely-internally-originated
	/// requests (test-uac etc.) — consumers must tolerate the absence.
	public static final String ORIGIN_PARAM = "origin";
	private static final String VORPAL_ORIGIN = "VORPAL_ORIGIN";

	/// Parameterable key on X-Vorpal-ID carrying the call's birth instant as
	/// upper-case hex of epoch millis (`Long.toHexString(currentTimeMillis)`).
	/// Stamped once at first-touch by [#createVorpalSessionId] and propagated
	/// unchanged across forwards and cluster-to-cluster hops. This is the same
	/// instant the Analytics layer records as the Session's `created` time —
	/// see Analytics.createSession — so the wire tag and the DB row agree to the
	/// millisecond.
	public static final String TIMESTAMP_PARAM = "ts";
	private static final String VORPAL_TIMESTAMP = "VORPAL_TIMESTAMP";

	/// Parameterable key on X-Vorpal-ID carrying this app's SipApplicationSession
	/// expiration, in minutes, so a chain of B2BUAs staggers its expiry timers.
	/// Each hop adopts the upstream value plus one (see [#adoptStaggeredExpiration])
	/// and re-stamps its own, so the originating app's timer fires first and owns
	/// the keep-alive; the rest fire strictly later. Kept on X-Vorpal-ID (a private
	/// header) so non-BLADE elements never interpret it, unlike `Session-Expires`.
	public static final String SE_PARAM = "se";
	/// Parameterable keys on X-Vorpal-ID carrying who may see this call: the
	/// tenant (the platform's customer) and the department within it. Set where
	/// the call's scope is decided, usually by a routing table keyed on the
	/// dialed number ([#setTenant], [#setDepartment]), and carried to every
	/// later hop like `ts`, so every application's events carry the same scope.
	/// A later hop may change the department; its events, and the hops after
	/// it, carry the new one. Read only from a trusted peer: a caller cannot
	/// claim a scope.
	public static final String TENANT_PARAM = "tn";
	public static final String DEPARTMENT_PARAM = "dp";
	private static final String VORPAL_TENANT = "VORPAL_TENANT";
	private static final String VORPAL_DEPARTMENT = "VORPAL_DEPARTMENT";

	/// What a tenant or department may be: a name, not free text. It travels as
	/// a SIP header parameter and lands in a 64-character column.
	private static final java.util.regex.Pattern SCOPE_NAME = java.util.regex.Pattern
			.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

	/// SipApplicationSession attribute holding this app's staggered expiration
	/// (minutes) adopted from an upstream X-Vorpal-ID `se`, or unset when this app
	/// originates the chain and uses its configured expiration.
	private static final String VORPAL_SESSION_EXPIRES = "VORPAL_SESSION_EXPIRES";

	protected static final String SIP_ADDRESS_ATTR = "sipAddress";
	protected static final String IS_PROXY_ATTR = "isProxy";
	private static final String MESSAGE_SIPFRAG = "message/sipfrag";
	private static final String SEND_REQUESTS_PREFIX = "SEND_REQUESTS_";

	private static final String GLARE_STATE = "GLARE_STATE";

	// Response code constants
	private static final int RESPONSE_CODE_408 = 408;
	private static final int RESPONSE_CODE_486 = 486;
	protected static final int RESPONSE_CODE_500 = 500;

	/**
	 * Checks if the response is a provisional response (1xx status code).
	 *
	 * @param response the SIP response to check
	 * @return true if the status code is between 100 and 199 inclusive
	 */
	public static boolean provisional(SipServletResponse response) {
		return (response.getStatus() >= 100 && response.getStatus() < 200);
	}

	/**
	 * Checks if the response is a successful response (2xx status code).
	 *
	 * @param response the SIP response to check
	 * @return true if the status code is between 200 and 299 inclusive
	 */
	public static boolean successful(SipServletResponse response) {
		return (response.getStatus() >= 200 && response.getStatus() < 300);
	}

	/**
	 * Checks if the response is a redirection response (3xx status code).
	 *
	 * @param response the SIP response to check
	 * @return true if the status code is between 300 and 399 inclusive
	 */
	public static boolean redirection(SipServletResponse response) {
		return (response.getStatus() >= 300 && response.getStatus() < 400);
	}

	/**
	 * Checks if the response is a failure response (4xx, 5xx, or 6xx status code).
	 *
	 * @param response the SIP response to check
	 * @return true if the status code is 400 or greater
	 */
	public static boolean failure(SipServletResponse response) {
		return (response.getStatus() >= 400);
	}

	/**
	 * Not to be called by the end user. This method finds the callback method
	 * associated with either the SipSession or SipApplicationSession. Special logic
	 * is in place to not clear the callback if the request is a NOTIFY with a
	 * sipfrag of less that 200.
	 * 
	 * @param request
	 * @return the callback method
	 */
	@SuppressWarnings("unchecked")
	public static Callback<SipServletRequest> pullCallback(SipServletRequest request) {
		Callback<SipServletRequest> callback = null;
		SipSession sipSession = request.getSession();
		String attribute = REQUEST_CALLBACK_ + request.getMethod();
		callback = (Callback<SipServletRequest>) sipSession.getAttribute(attribute);
		if (callback != null) {
			boolean removeAttribute = true;

			try {
				if (request.getMethod().equals(NOTIFY) && MESSAGE_SIPFRAG.equals(request.getContentType())) {
					String sipfrag;
					if (request.getContent() instanceof String) {
						sipfrag = (String) request.getContent();
					} else {
						sipfrag = new String(request.getRawContent()).trim();
					}

					// Keep callback for provisional NOTIFY responses (sipfrag without final status)
					if (!sipfrag.matches(".*[2-5][0-9][0-9].*")) {
						removeAttribute = false;
					}

				}
			} catch (Exception e) {
				sipLogger.warning(request, "#Q1 Callflow.pullCallback - Exception e");
				sipLogger.logStackTrace(request, e);
			}

			if (removeAttribute) {
				sipSession.removeAttribute(attribute);
			}

		} else {
			SipApplicationSession appSession = request.getApplicationSession();
			callback = (Callback<SipServletRequest>) appSession.getAttribute(attribute);
			if (callback != null) {
				appSession.removeAttribute(attribute);
			}
		}

		return callback;
	}

	/// The session attribute that holds the callback for a request's responses.
	///
	/// INVITE keeps one name per dialog: the glare guard in [#sendRequest] lets
	/// only one INVITE be open at a time, and early-dialog merging
	/// (`AsyncSipServlet.mergeEarlyDialogSession`) looks the callback up by that
	/// name. Every other method is keyed by its CSeq number as well. Two requests
	/// of one method can be open on a dialog at once (a transfer's 100 Trying
	/// NOTIFY and its final one, PRACKs for two reliable 1xx, INFOs for DTMF),
	/// and keyed by method alone the second callback replaced the first, so a
	/// relaying B2BUA answered the second request with the first one's response
	/// and never answered the first. The container fixes a request's CSeq when
	/// it creates it, and a transaction timeout's 408 carries the same CSeq, so
	/// every callback is found by its own response and removed by its final one.
	///
	/// @param message a request about to be sent, or a response to one
	/// @return the attribute name
	public static String responseCallbackKey(SipServletMessage message) {
		String method = message.getMethod();
		if (INVITE.equals(method)) {
			return RESPONSE_CALLBACK_ + method;
		}
		String cseq = message.getHeader("CSeq"); // "2 NOTIFY"
		int space = (cseq != null) ? cseq.trim().indexOf(' ') : -1;
		return (space > 0) ? RESPONSE_CALLBACK_ + method + "_" + cseq.trim().substring(0, space)
				: RESPONSE_CALLBACK_ + method;
	}

	/**
	 * Retrieves and removes the response callback associated with the SIP session.
	 * For proxy responses, retrieves the callback from the original request's
	 * session. Only removes the callback attribute for final responses (status >=
	 * 200).
	 *
	 * @param response the SIP response
	 * @return the callback function, or null if none was registered
	 */
	@SuppressWarnings("unchecked")
	public static Callback<SipServletResponse> pullCallback(SipServletResponse response) {

		Callback<SipServletResponse> callback = null;
		SipSession sipSession = response.getSession();
		String attribute = responseCallbackKey(response);
		callback = (Callback<SipServletResponse>) sipSession.getAttribute(attribute);
		if (callback != null) {

			Proxy proxy = response.getProxy();
			if (proxy != null) {
				// If this is due to a 'proxy' event, the incoming request object
				// has the real callback. The response object just has a copy of it, which
				// can't be relied upon for session locking to ensure consistent variable data.
				callback = (Callback<SipServletResponse>) response.getRequest().getSession().getAttribute(attribute);
			}

			// If this is the final response, remove the callback attribute to prevent weird
			// echos. It is unnecessary to delete it for proxy requests since this will
			// never be called again.
			if (response.getProxyBranch() == null && response.getStatus() >= 200) {
				sipSession.removeAttribute(attribute);
			}

		}
		return callback;
	}

	/**
	 * Retrieves and removes the proxy callback associated with the application
	 * session. Only removes the callback attribute for final responses (status >=
	 * 200).
	 *
	 * @param response the SIP response from a proxy branch
	 * @return the callback function, or null if none was registered
	 */
	@SuppressWarnings("unchecked")
	public static Callback<SipServletResponse> pullProxyCallback(SipServletResponse response) {
		Callback<SipServletResponse> callback = null;
		SipApplicationSession appSession = response.getApplicationSession();
		String attribute = PROXY_CALLBACK_ + response.getMethod();
		callback = (Callback<SipServletResponse>) appSession.getAttribute(attribute);
		if (callback != null) {
			if (response.getProxyBranch() == null && response.getStatus() >= 200) {
				appSession.removeAttribute(attribute);
			}
		}
		return callback;
	}

	/**
	 * Retrieves the callback stored in the timer's info object.
	 *
	 * @param timer the servlet timer
	 * @return the callback function stored when the timer was created
	 */
	@SuppressWarnings("unchecked")
	public static Callback<ServletTimer> pullCallback(ServletTimer timer) {
		return (Callback<ServletTimer>) timer.getInfo();
	}

	/**
	 * Returns the SIP logger used for logging SIP messages and callflow events.
	 *
	 * @return the SIP logger instance
	 */
	public static Logger getLogger() {
		return sipLogger;
	}

	/**
	 * Sets the SIP logger used for logging SIP messages and callflow events.
	 *
	 * @param sipLogger the SIP logger instance to set
	 */
	public static void setLogger(Logger sipLogger) {
		Callflow.sipLogger = sipLogger;
	}

	/**
	 * Returns the timer service used to create and manage servlet timers.
	 *
	 * @return the timer service instance
	 */
	public static TimerService getTimerService() {
		return timerService;
	}

	/**
	 * Sets the timer service used to create and manage servlet timers.
	 *
	 * @param timerService the timer service instance to set
	 */
	public static void setTimerService(TimerService timerService) {
		Callflow.timerService = timerService;
	}

	/**
	 * Returns the SIP factory used to create SIP messages, addresses, and URIs.
	 *
	 * @return the SIP factory instance
	 */
	public static SipFactory getSipFactory() {
		return sipFactory;
	}

	/**
	 * Returns the SIP sessions utility for looking up application sessions by key.
	 *
	 * @return the SIP sessions utility instance
	 */
	public static SipSessionsUtil getSipUtil() {
		return sipUtil;
	}

	/**
	 * Processes an incoming SIP request. Subclasses must implement this method to
	 * define their specific callflow logic.
	 *
	 * @param request the incoming SIP request to process
	 * @throws ServletException if a servlet error occurs during processing
	 * @throws IOException      if an I/O error occurs during processing
	 */
	public abstract void process(SipServletRequest request) throws ServletException, IOException;

	/**
	 * Creates a one-time ServletTimer and schedules it to expire after the
	 * specified delay.
	 * 
	 * @param appSession     the application session with which the new ServletTimer
	 *                       is to be associated
	 * @param delay          delay in milliseconds before timer is to expire
	 * @param isPersistent   if true, the ServletTimer will be reinstated after a
	 *                       shutdown be it due to complete failure or operator
	 *                       shutdown
	 * @param lambdaFunction
	 * @return the newly created ServletTimer's id
	 */
	public static String startTimer(SipApplicationSession appSession, //
			long delay, //
			boolean isPersistent, //
			Callback<ServletTimer> lambdaFunction) {
		return timerService.createTimer(appSession, delay, isPersistent, lambdaFunction).getId();
	}

	/**
	 * @param appSession     the application session with which the new ServletTimer
	 *                       is to be associated
	 * @param delay          delay in milliseconds before timer is to expire
	 * @param period         time in milliseconds between successive timer
	 *                       expirations
	 * @param fixedDelay     if true, the repeating timer is scheduled in a
	 *                       fixed-delay mode, otherwise in a fixed-rate mode
	 * @param isPersistent   if true, the ServletTimer will be reinstated after a
	 *                       shutdown be it due to complete failure or operator
	 *                       shutdown
	 * @param lambdaFunction
	 * @return the newly created ServletTimer's id
	 */
	public static String startTimer(SipApplicationSession appSession, //
			long delay, //
			long period, //
			boolean fixedDelay, //
			boolean isPersistent, //
			Callback<ServletTimer> lambdaFunction) {

		return timerService.createTimer(appSession, delay, period, fixedDelay, isPersistent, lambdaFunction).getId();
	}

	/**
	 * Cancels the timer.
	 * 
	 * @param appSession
	 * @param timerId
	 */
	public static void stopTimer(SipApplicationSession appSession, String timerId) {
		if (appSession != null && timerId != null) {
			ServletTimer timer = appSession.getTimer(timerId);
			if (timer != null) {
				timer.cancel();

			}
		}
	}

	/**
	 * Stops all timers for the application session.
	 * 
	 * @param appSession
	 */
	public static void stopTimers(SipApplicationSession appSession) {
		if (appSession != null) {
			for (ServletTimer timer : appSession.getTimers()) {
				timer.cancel();
			}
		}
	}

	/**
	 * Use this method to create a lambda expression which is called when a
	 * particular SIP method like CANCEL is expected. Using this technique means you
	 * don't have to write a complete CANCEL Callflow class. How convenient!
	 * 
	 * @param sipSession
	 * @param method
	 * @param callback
	 * @return an expectation object
	 */
	public Expectation expectRequest(SipSession sipSession, String method, Callback<SipServletRequest> callback) {

		String attribute = REQUEST_CALLBACK_ + method;

		if (callback != null && sipSession.isValid()) {
			sipSession.setAttribute(attribute, callback);
		}

		return new Expectation(sipSession, method, callback);
	}

	/**
	 * Use this method to create a lambda expression which is called when a
	 * particular SIP method like CANCEL is expected. Using this technique means you
	 * don't have to write a complete CANCEL Callflow class. How convenient!
	 * 
	 * @param appSession
	 * @param method
	 * @param callback
	 * @return an expectation object
	 */
	public Expectation expectRequest(SipApplicationSession appSession, String method,
			Callback<SipServletRequest> callback) {

		String attribute = REQUEST_CALLBACK_ + method;

		if (appSession.isValid() && callback != null) {
			appSession.setAttribute(attribute, callback);
		} else {

			if (sipLogger.isLoggable(Level.WARNING)) {
				sipLogger.warning(appSession,
						"#1.2 Callflow.expectRequest - Failed to set expectation; appSession is invalid. This should not be possible. (Check your code.)");
			}

		}

		return new Expectation(appSession, method, callback);
	}

	/**
	 * This method generates a unique 8-digit hexadecimal number 'vorpal-id', to be
	 * used as a tracking number for messages traveling through the system.
	 * 
	 * @param appSession
	 * @return
	 */
	private static String createVorpalSessionId(SipApplicationSession appSession) {

		String indexKey = null;

		do {
			// nextLong(0, bound) is already non-negative
			indexKey = String.format("%08X", //
					ThreadLocalRandom.current().nextLong(0, 0xFFFFFFFFL) //
			).toUpperCase();

		} while (!getSipUtil().getSipApplicationSessionIds(indexKey).isEmpty());

		appSession.setAttribute(VORPAL_SESSION, indexKey);

		// Birth instant of the call. This single currentTimeMillis() read is the
		// canonical source for both the X-Vorpal-ID `ts` param (stamped on the
		// wire) and the Analytics Session `created` column, so they agree to the
		// millisecond. Hex of epoch millis is lossless back to a Date.
		appSession.setAttribute(VORPAL_TIMESTAMP, Long.toHexString(System.currentTimeMillis()).toUpperCase());

		return indexKey;
	}

	/**
	 * Returns the Vorpal session ID for the given application session. The Vorpal
	 * session ID is a unique 8-digit hexadecimal identifier used for tracking
	 * messages across the system.
	 *
	 * @param appSession the SIP application session
	 * @return the Vorpal session ID, or null if not set
	 */
	public static String getVorpalSessionId(SipApplicationSession appSession) {
		if (appSession == null) {
			return null;
		}
		// `getAttribute` throws IllegalStateException once the container has
		// invalidated the attribute store (cleanup window between BYE/2xx and
		// session removal). This helper is on the hot logging path via
		// `Logger.hexHash` — a log line must never crash the calling thread.
		try {
			return (String) appSession.getAttribute(VORPAL_SESSION);
		} catch (IllegalStateException e) {
			return null;
		}
	}

	/// Returns this call's birth instant as upper-case hex of epoch millis (the
	/// X-Vorpal-ID `ts` param), or null if none was stamped (legacy-only peers,
	/// or an appSession that never went through first-touch). Set once by
	/// [#createVorpalSessionId] and adopted from an inbound X-Vorpal-ID `ts`.
	/// This is the canonical creation timestamp the Analytics layer parses into
	/// the Session's `created` column — never fabricated here, so the two stay
	/// identical.
	///
	/// @param appSession the SIP application session
	/// @return the hex birth timestamp, or null if unset or the session is invalid
	public static String getVorpalTimestamp(SipApplicationSession appSession) {
		if (appSession == null) {
			return null;
		}
		// Same hot-path / cleanup-window guard as getVorpalSessionId.
		try {
			return (String) appSession.getAttribute(VORPAL_TIMESTAMP);
		} catch (IllegalStateException e) {
			return null;
		}
	}

	/// The call's tenant, or null if no hop set one. A deployment's
	/// `blade.tenant` default is applied where events are written, not here.
	///
	/// @param appSession the SIP application session
	/// @return the tenant, or null
	public static String getTenant(SipApplicationSession appSession) {
		return scopeAttribute(appSession, VORPAL_TENANT);
	}

	/// The call's department within its tenant, or null if none was set.
	///
	/// @param appSession the SIP application session
	/// @return the department, or null
	public static String getDepartment(SipApplicationSession appSession) {
		return scopeAttribute(appSession, VORPAL_DEPARTMENT);
	}

	/// Set the call's tenant: carried on X-Vorpal-ID to every later hop and
	/// stamped on every event this application publishes for the call.
	///
	/// @param appSession the SIP application session
	/// @param tenant     a name of letters, digits, `.`, `_` or `-`, at most 64;
	///                   null to clear
	/// @throws IllegalArgumentException if the name is not one
	public static void setTenant(SipApplicationSession appSession, String tenant) {
		setScope(appSession, VORPAL_TENANT, tenant);
	}

	/// Set the call's department, as [#setTenant] sets its tenant. The call's
	/// events from here on, and the hops after this one, carry it.
	///
	/// @param appSession the SIP application session
	/// @param department a name as for [#setTenant]; null to clear
	/// @throws IllegalArgumentException if the name is not one
	public static void setDepartment(SipApplicationSession appSession, String department) {
		setScope(appSession, VORPAL_DEPARTMENT, department);
	}

	/// True if `name` may be a tenant or department.
	public static boolean isScopeName(String name) {
		return name != null && SCOPE_NAME.matcher(name).matches();
	}

	private static void setScope(SipApplicationSession appSession, String attribute, String value) {
		if (value == null) {
			appSession.removeAttribute(attribute);
			return;
		}
		if (!isScopeName(value)) {
			throw new IllegalArgumentException("not a tenant or department name: '" + value + "'");
		}
		appSession.setAttribute(attribute, value);
	}

	private static String scopeAttribute(SipApplicationSession appSession, String attribute) {
		if (appSession == null) {
			return null;
		}
		try {
			return (String) appSession.getAttribute(attribute);
		} catch (IllegalStateException e) {
			return null; // invalidated: as for getVorpalSessionId
		}
	}

	/**
	 * Returns the Vorpal session ID for the given request, creating one if
	 * necessary and storing it in memory. If they exist, this method will save the
	 * 'dialog' parameter and the analytics session ID in memory.
	 *
	 * @param request the SIP request
	 * @return the Vorpal session ID
	 */
	public static String getVorpalSessionId(SipServletRequest request) {
		String indexKey = null;
		String dialogId = null;

		if (request != null) {
			SipApplicationSession appSession = request.getApplicationSession();
			SipSession sipSession = request.getSession();

			indexKey = (String) appSession.getAttribute(VORPAL_SESSION);
			boolean trusted = indexKey == null && TrustedPeers.isTrusted(request);
			if (indexKey == null && !trusted && sipLogger.isLoggable(Level.FINE)
					&& (request.getHeader(X_VORPAL_ID) != null || request.getHeader(X_VORPAL_SESSION) != null)) {
				sipLogger.fine(request, "Callflow.getVorpalSessionId - ignoring X-Vorpal headers from untrusted peer "
						+ request.getRemoteAddr() + "; see TrustedPeers");
			}
			if (trusted) {

				// Try X-Vorpal-ID (new parameterable format) first
				try {
					Parameterable xVorpalId = request.getParameterableHeader(X_VORPAL_ID);
					if (xVorpalId != null) {
						indexKey = xVorpalId.getValue();
						dialogId = xVorpalId.getParameter(DIALOG_PARAM);
						// Propagate the `origin` param from upstream BLADE
						// services — they already captured the real external
						// sender when they were first-in-chain.
						String origin = xVorpalId.getParameter(ORIGIN_PARAM);
						if (origin != null && !origin.isEmpty()) {
							appSession.setAttribute(VORPAL_ORIGIN, origin);
						}
						// Propagate the `ts` (birth instant) param the same way,
						// so the whole call chain — and the Analytics row on every
						// cluster — shares one creation timestamp.
						String ts = xVorpalId.getParameter(TIMESTAMP_PARAM);
						if (ts != null && !ts.isEmpty()) {
							appSession.setAttribute(VORPAL_TIMESTAMP, ts);
						}
						// The call's scope, from the hop that decided it. A value
						// that is not a name is dropped, never half-trusted.
						String tenant = xVorpalId.getParameter(TENANT_PARAM);
						if (isScopeName(tenant)) {
							appSession.setAttribute(VORPAL_TENANT, tenant);
						}
						String department = xVorpalId.getParameter(DEPARTMENT_PARAM);
						if (isScopeName(department)) {
							appSession.setAttribute(VORPAL_DEPARTMENT, department);
						}
						// Adopt an upstream app's expiration plus one minute, so this
						// hop's timer fires strictly after the app that stamped it.
						// The originating app carries no `se` and uses its own config.
						String se = xVorpalId.getParameter(SE_PARAM);
						if (se != null && !se.isEmpty()) {
							try {
								appSession.setAttribute(VORPAL_SESSION_EXPIRES,
										Math.min(Integer.parseInt(se.trim()) + 1, maxSessionMinutes()));
							} catch (NumberFormatException nfe) {
								// malformed upstream value: fall back to this app's own config
							}
						}
					}
				} catch (Exception ex) {
					sipLogger.warning(request, "Callflow.getVorpalSessionId - Unable to parse header '" + X_VORPAL_ID
							+ "': " + ex.getClass().getSimpleName() + " " + ex.getMessage());
				}

				// Fall back to X-Vorpal-Session (legacy colon format). Some
				// customer clusters still emit this in cluster-to-cluster
				// traffic; the standalone X-Vorpal-Timestamp header is no longer
				// read, so a legacy peer carries no birth instant and this hop
				// stamps its own below. The Vorpal-ID + dialog chain is
				// preserved.
				if (indexKey == null) {
					try {
						String session = request.getHeader(X_VORPAL_SESSION);
						if (session != null) {
							int colonIndex = session.indexOf(':');
							if (colonIndex >= 0) {
								indexKey = session.substring(0, colonIndex);
								dialogId = session.substring(colonIndex + 1);
							} else {
								indexKey = session;
							}
						}
					} catch (Exception ex) {
						sipLogger.warning(request,
								"Callflow.getVorpalSessionId - Unable to parse header '" + X_VORPAL_SESSION + "': "
										+ ex.getClass().getSimpleName() + " " + ex.getMessage()
										+ ". Creating a new one.");
					}
				}

			}

			if (trusted && indexKey != null) {
				// Adopted from the hop before.
				if (dialogId != null) {
					sipSession.setAttribute(VORPAL_DIALOG, dialogId);
				}
				appSession.setAttribute(VORPAL_SESSION, indexKey);
				// A hop that sent no `ts` (a legacy peer, or a header written
				// by hand) leaves the call with no birth instant. Stamp it once,
				// here, so every event this application sends names the same
				// birth and the next hop is handed it. Without this each event
				// fell back to its own "now", and analytics, whose key for a
				// call includes its birth, filed one call as several.
				if (appSession.getAttribute(VORPAL_TIMESTAMP) == null) {
					appSession.setAttribute(VORPAL_TIMESTAMP,
							Long.toHexString(System.currentTimeMillis()).toUpperCase());
				}
			} else if (indexKey == null) {
				// True first-touch: appSession has no VORPAL_SESSION and no
				// upstream BLADE stamped an X-Vorpal-ID header. Generate one
				// and cache request.getRemoteAddr() as the upstream sender so
				// sendRequest can stamp `origin` on outbound forwards.
				indexKey = createVorpalSessionId(appSession);
				String remote = request.getRemoteAddr();
				if (remote != null && !remote.isEmpty()) {
					appSession.setAttribute(VORPAL_ORIGIN, remote);
				}
				// The call enters BLADE here, so this is the one application
				// that records where it came from and where its caller is.
				if (INVITE.equals(request.getMethod())) {
					CallOrigin.note(request);
				}
			}
			// else: appSession already has VORPAL_SESSION — preserve it.
			// Skipping this branch used to clobber it with a fresh random
			// value on every initial inbound INVITE that arrived on an
			// established appSession (e.g. an application's own back-INVITE),
			// causing logs and wire to disagree. The dialog ID for this new
			// SipSession is filled in lazily by getVorpalDialogId on demand.

		}

		return indexKey;
	}

	/**
	 * Creates a unique 4-digit hexadecimal dialog ID for the session.
	 *
	 * @param sipSession the SIP session
	 * @return the newly created dialog ID, or null if session is null
	 * @throws Exception
	 */
	private static String createVorpalDialogId(SipSession sipSession) {

		String dialog = null;

		if (sipSession != null) {
			try {
				dialog = String.format("%04X", Math.abs(sipSession.getId().hashCode()) % 0xFFFF);
				sipSession.setAttribute(VORPAL_DIALOG, dialog);
			} catch (Exception e) {
				e.printStackTrace();
			}
		}

		return dialog;
	}

	/**
	 * Returns the Vorpal dialog ID for the given SIP session, creating one if
	 * necessary.
	 *
	 * @param sipSession the SIP session
	 * @return the Vorpal dialog ID, or null if session is null
	 */
	public static String getVorpalDialogId(SipSession sipSession) {
		String dialog = null;

		if (sipSession != null && sipSession.isValid()) {
			// `getAttribute` can still throw IllegalStateException even after
			// `isValid()` returns true — there's a cleanup window between
			// BYE/2xx processing (when the attribute store goes invalid) and
			// the SipSession being removed from the SAS. On the hot logging
			// path via `Logger.hexHash`, falling back to null lets the caller
			// emit a default hash instead of crashing the calling thread.
			try {
				dialog = (String) sipSession.getAttribute(VORPAL_DIALOG);
			} catch (IllegalStateException e) {
				return null;
			}
			if (dialog == null) {
				try {
					dialog = createVorpalDialogId(sipSession);
				} catch (IllegalStateException e) {
					return null;
				}
			}
		}

		return dialog;
	}

	/**
	 * Returns the Vorpal dialog ID for the given SIP message, creating one if
	 * necessary for requests.
	 *
	 * @param msg the SIP message (request or response)
	 * @return the Vorpal dialog ID, or null if message is null
	 */
	public static String getVorpalDialogId(SipServletMessage msg) {
		String dialog = null;

		if (msg != null) {
			dialog = getVorpalDialogId(msg.getSession());

			if (dialog == null && msg instanceof SipServletRequest) {
				dialog = createVorpalDialogId(msg.getSession());
			}
		}

		return dialog;
	}

	/// Stamp the Vorpal tracking headers on an outbound message, if this
	/// appSession has a Vorpal session ID. Writes both formats:
	///
	/// - `X-Vorpal-Session` — legacy colon-pair, retained for
	///   cluster-to-cluster compat with peers that haven't upgraded to
	///   X-Vorpal-ID. (The standalone `X-Vorpal-Timestamp` header stays
	///   retired; the birth instant now rides on X-Vorpal-ID as `ts`.)
	/// - `X-Vorpal-ID` — new parameterable format, carrying the `dialog`
	///   param, the `ts` (call birth instant) param, and, when known, the
	///   `origin` param. Origin is cached by
	///   [#getVorpalSessionId(SipServletRequest)] either from an inbound
	///   X-Vorpal-ID header or from `request.getRemoteAddr()` at
	///   first-touch; absent for purely-internal UAC originations, in which
	///   case the param is simply skipped. The `ts` param is the same instant
	///   the Analytics Session records as `created`.
	///
	/// Does nothing when the appSession has no `VORPAL_SESSION` attribute.
	///
	/// @param message    the outbound request or response to stamp
	/// @param appSession the application session holding the Vorpal session ID
	/// @param sipSession the dialog's SipSession (for the dialog ID)
	protected static void stampVorpalIdHeaders(SipServletMessage message, SipApplicationSession appSession,
			SipSession sipSession) throws ServletParseException {

		String vorpalSessionId = getVorpalSessionId(appSession);
		if (vorpalSessionId == null && appSession != null && message instanceof SipServletRequest) {
			// REST/UAC-originated calls (e.g. 3PCC) have no inbound first-touch to
			// stamp them; mint the tracking id here, on the way out, so the initial
			// request carries X-Vorpal-ID and its birth timestamp for Analytics.
			vorpalSessionId = createVorpalSessionId(appSession);
		}
		if (vorpalSessionId != null) {
			String dialogId = getVorpalDialogId(sipSession);

			// Legacy format: X-Vorpal-Session colon-pair
			message.setHeader(X_VORPAL_SESSION, vorpalSessionId + ":" + dialogId);

			// New format: X-Vorpal-ID (parameterable)
			Parameterable xVorpalId = sipFactory.createParameterable(vorpalSessionId);
			xVorpalId.setParameter(DIALOG_PARAM, dialogId);

			String origin = (String) appSession.getAttribute(VORPAL_ORIGIN);
			if (origin != null && !origin.isEmpty()) {
				xVorpalId.setParameter(ORIGIN_PARAM, origin);
			}

			String timestamp = getVorpalTimestamp(appSession);
			if (timestamp != null && !timestamp.isEmpty()) {
				xVorpalId.setParameter(TIMESTAMP_PARAM, timestamp);
			}

			String tenant = getTenant(appSession);
			if (tenant != null) {
				xVorpalId.setParameter(TENANT_PARAM, tenant);
			}
			String department = getDepartment(appSession);
			if (department != null) {
				xVorpalId.setParameter(DEPARTMENT_PARAM, department);
			}

			// Stamp this app's expiration (minutes) so a downstream B2BUA staggers
			// one minute later. An adopted value (VORPAL_SESSION_EXPIRES) is already
			// upstream+1; the originator advertises its configured expiration.
			Integer myExpires = (Integer) appSession.getAttribute(VORPAL_SESSION_EXPIRES);
			if (myExpires == null) {
				SessionParameters params = getSessionParameters();
				myExpires = (params != null) ? params.getExpiration() : null;
			}
			if (myExpires != null) {
				xVorpalId.setParameter(SE_PARAM, Integer.toString(myExpires));
			}

			message.setParameterableHeader(X_VORPAL_ID, xVorpalId);
		}
	}

	/// Sends a SipServletRequest object. Supplies a SipServletResponse object
	/// to the user as part of the lambda function.
	///
	/// On initial INVITEs this also stamps the Vorpal tracking headers
	/// ([#stampVorpalIdHeaders]), sets the appSession expiration and arms the
	/// session keep-alive when configured.
	///
	/// @param request        the request to send
	/// @param lambdaFunction supplies the SipServletResponse
	/// @throws ServletException
	/// @throws IOException
	@SuppressWarnings("serial")
	public void sendRequest(SipServletRequest request, Callback<SipServletResponse> lambdaFunction)
			throws ServletException, IOException {

		if (request == null) {
			return;
		}

		try {
			SipApplicationSession appSession = request.getApplicationSession();
			SipSession sipSession = request.getSession();

			if (sipSession != null && sipSession.isValid()) {

				// For GLARE
				switch (request.getMethod()) {
				case UPDATE:
				case INVITE:
					// One transaction at a time per dialog, the rule doRequest applies to what arrives,
					// applied to what we send. For INVITEs it is RFC 3261 section 14.1: a UAC "MUST NOT
					// initiate a new INVITE transaction within a dialog while another INVITE transaction
					// is in progress in either direction". An UPDATE carries an offer the same way, and
					// RFC 3311 section 5.2 has the far end refuse one that crosses ours, so it is guarded
					// and protected alike. Sending anyway would let the next ACK or final response clear
					// protection while this request is still open. The callback gets the 491 the peer
					// would owe it and handles it as a peer's: a B2BUA relays it, a refresh waits.
					if (getGlareState(sipSession) != GlareState.ALLOW) {
						sipLogger.warning(request,
								"Callflow.sendRequest - transaction in progress on this dialog, "
										+ request.getMethod() + " not sent, 491 returned");
						if (lambdaFunction != null) {
							lambdaFunction.accept(requestPending(request));
						}
						return;
					}
					if (request.isInitial()) {
						stampVorpalIdHeaders(request, appSession, sipSession);
						// An application that places a call opens its session as
						// one that receives a call does (AsyncSipServlet.doRequest).
						if (INVITE.equals(request.getMethod())) {
							Analytics.sessionStart(request);
						}
					}
					setGlareState(sipSession, GlareState.PROTECT);
					break;

				case REFER:
					setGlareState(sipSession, GlareState.PROTECT);
					// the transfer lasts until its final NOTIFY, past this transaction; see isReferPending
					setReferPending(sipSession, true);
					break;

				case NOTIFY:
					// our final NOTIFY ends the transfer we accepted
					if (endsRefer(request)) {
						setReferPending(sipSession, false);
					}
					break;

				case ACK:
				case CANCEL:
					setGlareState(sipSession, GlareState.ALLOW);
					break;

				case BYE:
					// our BYE ends the dialog: answer what is parked rather than replay it later
					rejectGlareQueue(sipSession);
					break;

				default:
					// leave glare state as-is
				}

				try {
					applySessionExpiration(request, appSession);
					applyKeepAlive(request, appSession);
				} catch (Exception exk) {
					sipLogger.severe(request,
							"Callflow.sendRequest - Unable to set keep alive: " + exk.getMessage());
				}

				if (lambdaFunction != null) {
					request.getSession().setAttribute(responseCallbackKey(request), lambdaFunction);
				}

				// useful for identifying sessions
				if (request.getTo() != null) {
					sipSession.setAttribute(SIP_ADDRESS_ATTR, request.getTo());
				}

				// Useful for associating SIP with HTTP
				Analytics.sipServletRequest.set(request);

				request.send();
				sipLogger.superArrow(Direction.SEND, request, null, this.getClass().getSimpleName());

			}

		} catch (Exception ex300) {
			sipLogger.warning(request, "#1.5 Callflow.sendRequest - catch Exception ex300");
			sipLogger.severe(request, ex300);
			// The server is unreachable: no response will pass doResponse to say so.
			Legs.notSent(request, ex300);

			if (!request.getMethod().equals(ACK) && !request.getMethod().equals(PRACK)) {

				// It's too maddening to write callflows where you have to worry about both
				// error responses and exceptions. Let's create a dummy error response.
				SipServletResponse errorResponse = new DetachedResponse(request, RESPONSE_CODE_500,
						ex300.getClass().getSimpleName());
				errorResponse.setContent(ex300.getMessage(), "text/plain");

				if (lambdaFunction != null) {
					lambdaFunction.accept(errorResponse);
				}

			}

		}

	}

	/// Set the SipApplicationSession expiration for an initial request.
	/// Priority (highest value wins, except 0 which means never-expire):
	///
	/// 1. Developer may have set appSession expires manually (0 = never expire)
	/// 2. `SessionParameters.expiration` from the config file (in minutes)
	/// 3. `Session-Expires` SIP header value (in seconds, converted to minutes)
	///
	/// Skipped for non-initial requests and for OPTIONS, INFO and MESSAGE.
	public static void applySessionExpiration(SipServletRequest request, SipApplicationSession appSession)
			throws ServletParseException {

		if (!request.isInitial()) {
			return;
		}

		switch (request.getMethod()) {
		case OPTIONS:
		case INFO:
		case MESSAGE:
			return;
		default:
			break;
		}

		extendSessionExpiration(request, appSession);
	}

	/// Public seam for UAS-style apps whose dialogs never traverse
	/// [#sendRequest] — e.g. a held dialog answered locally with 200 OK —
	/// so [#applySessionExpiration] never runs for them. Applies the same
	/// highest-value-wins rule, but without the initial-request guard so a
	/// session-timer refresh (re-INVITE) can also push the appSession
	/// expiration out on long calls.
	/// The most minutes a value from a request, a `Session-Expires` header or an
	/// upstream `se`, may add to a session's lifetime: `maxSessionMinutes` from
	/// the session configuration, 720 when unset.
	static int maxSessionMinutes() {
		SessionParameters params = Callflow.getSessionParameters();
		return (params != null && params.getMaxSessionMinutes() != null) ? params.getMaxSessionMinutes() : 720;
	}

	public static void extendSessionExpiration(SipServletRequest request, SipApplicationSession appSession)
			throws ServletParseException {

		long expirationTime = appSession.getExpirationTime();

		if (expirationTime != 0) { // 0 means never expires, don't override
			int expiresInMinutes = (int) (((expirationTime - System.currentTimeMillis()) / 60000) + 1);

			// Check config file expiration
			SessionParameters params = Callflow.getSessionParameters();
			if (params != null && params.getExpiration() != null) {
				expiresInMinutes = Math.max(expiresInMinutes, params.getExpiration());
			}

			// Staggered chain expiration adopted from an upstream X-Vorpal-ID `se`
			// (upstream value + 1). Highest wins, so with uniform config across the
			// chain each downstream hop lands one minute later than the one before.
			Integer staggered = (Integer) appSession.getAttribute(VORPAL_SESSION_EXPIRES);
			if (staggered != null) {
				expiresInMinutes = Math.max(expiresInMinutes, Math.min(staggered, maxSessionMinutes()));
			}

			// Check Session-Expires header (value is in seconds)
			Parameterable sessionExpires = request.getParameterableHeader(SESSION_EXPIRES);
			if (sessionExpires == null) {
				sessionExpires = (Parameterable) appSession.getAttribute(SESSION_EXPIRES);
			}
			if (sessionExpires != null) {
				// The header is the caller's to write. Capped, or one INVITE with
				// Session-Expires: 2147483647 holds a replicated session for decades.
				int headerExpiresInMinutes = Integer.parseInt(sessionExpires.getValue()) / 60;
				expiresInMinutes = Math.max(expiresInMinutes, Math.min(headerExpiresInMinutes, maxSessionMinutes()));
			}

			appSession.setExpires(expiresInMinutes);
			// Remember what we applied so the expiration probe can restore this
			// exact lifetime on a confirmed refresh, instead of lowering it to the
			// config default (see Callflow.VORPAL_APPSESSION_EXPIRES).
			appSession.setAttribute(VORPAL_APPSESSION_EXPIRES, expiresInMinutes);

			if (sipLogger.isLoggable(Level.FINER)) {
				sipLogger.finer(request,
						"Callflow.sendRequest - setting appSession expires=" + expiresInMinutes + " minutes");
			}
		}
	}

	/// Leave this call's keep-alive to someone else. For an application that
	/// anchors the call's media (a media server between the legs): the keep-alive
	/// refresh relays one endpoint's offer to the other, which would carry media
	/// around the anchor. Declining leaves `Session-Expires` unclaimed, so the next
	/// BLADE application downstream claims the refresh and its re-INVITE passes
	/// through this one to be re-anchored; and the expiration probe leaves the call
	/// alone. Call before the outbound initial INVITE is sent.
	///
	/// @param outbound the outbound initial INVITE
	public static void declineKeepAlive(SipServletRequest outbound) {
		outbound.setAttribute(NO_KEEP_ALIVE, Boolean.TRUE);
		outbound.getApplicationSession().setAttribute(NO_KEEP_ALIVE, Boolean.TRUE);
	}

	/// Arm the session keep-alive on an initial outbound INVITE, per the
	/// configured [KeepAliveParameters]. Does nothing when keep-alive is
	/// disabled in config, the request is not an initial INVITE, the request
	/// carries the `noKeepAlive` attribute, or the appSession is set to
	/// never expire.
	///
	/// In the case of a complicated B2BUA like 'transfer' where a new INVITE
	/// is sent out, the original `Session-Expires` (cached on the appSession)
	/// is re-applied if the request doesn't already carry one.
	@SuppressWarnings("serial")
	protected static void applyKeepAlive(SipServletRequest request, SipApplicationSession appSession)
			throws ServletParseException {

		SessionParameters sessionParams = Callflow.getSessionParameters();
		KeepAliveParameters kap = (sessionParams != null) ? sessionParams.getKeepAlive() : null;
		boolean keepAliveEnabled = (kap != null && kap.getStyle() != null
				&& !KeepAlive.DISABLED.equals(kap.getStyle()));

		if (!keepAliveEnabled || !request.isInitial() || !request.getMethod().equals(INVITE)
				|| request.getAttribute(NO_KEEP_ALIVE) != null) {
			return;
		}

		if (appSession.getExpirationTime() == 0) {
			// Session set to never-expire, skip keep-alive setup
			return;
		}

		// In the case of a complicated B2BUA like 'transfer' where a new INVITE is
		// sent out, supply the original 'Session-Expires' if it exists.
		Parameterable sessionExpires = request.getParameterableHeader(SESSION_EXPIRES);
		if (sessionExpires == null) {
			sessionExpires = (Parameterable) appSession.getAttribute(SESSION_EXPIRES);
			if (sessionExpires != null) {
				request.setHeader(SESSION_EXPIRES, sessionExpires.toString());
				String minSE = (String) appSession.getAttribute(MIN_SE);
				if (minSE != null) {
					request.setHeader(MIN_SE, minSE);
				}
			}
		}

		int sessionExpiresInSeconds = (kap.getSessionExpires() != null) ? kap.getSessionExpires() : 1800; // 30 min
		int minSEinSeconds = (kap.getMinSE() != null) ? kap.getMinSE() : 900; // 15 minutes

		// Only one application in a chain of B2BUAs drives the refresh. An upstream
		// app claims it by stamping refresher=uac on the propagated Session-Expires;
		// a downstream app that sees that claim stands down. A header carrying no
		// refresher param is UNCLAIMED — this app should claim it, not stand down —
		// so only refresher=uac suppresses arming here.
		String refresher = (sessionExpires != null) ? sessionExpires.getParameter("refresher") : null;
		boolean alreadyClaimedUpstream = "uac".equals(refresher);

		if (!alreadyClaimedUpstream) {

			if (sessionExpires != null) {
				// Honor the interval already negotiated on the header rather than
				// overriding it with the config default.
				sessionExpiresInSeconds = Integer.parseInt(sessionExpires.getValue());
				String strMinSE = request.getHeader(MIN_SE);
				if (strMinSE != null) {
					minSEinSeconds = Integer.parseInt(strMinSE);
				} else {
					minSEinSeconds = Math.max(sessionExpiresInSeconds / 2, 90); // RFC 4028 Min-SE floor
				}

				// Claim the refresh for this app and propagate the claim downstream,
				// so no other app in the chain also refreshes. setHeader writes the
				// stamped value back onto the outgoing request (the addHeader path
				// used to stamp a copy the wire never saw).
				sessionExpires.setParameter("refresher", "uac");
				request.setHeader(SESSION_EXPIRES, sessionExpires.toString());
			}

			request.getSessionKeepAlivePreference().setEnabled(true);
			request.getSessionKeepAlivePreference().setExpiration(sessionExpiresInSeconds);
			request.getSessionKeepAlivePreference().setMinimumExpiration(minSEinSeconds);
			request.getSessionKeepAlivePreference().setRefresher(Refresher.UAC);
			SessionKeepAlive skl = request.getSession().getKeepAlive();

			skl.setRefreshCallback(new SessionKeepAlive.Callback() {
				public void handle(SipSession session) {
					try {
						org.vorpal.blade.framework.v2.keepalive.KeepAlive ka = new org.vorpal.blade.framework.v2.keepalive.KeepAlive();
						ka.handle(session);
					} catch (Exception e100) {
						sipLogger.warning(session, "#1.3 Callflow.applyKeepAlive - catch Exception e100");
					}
				}
			});

			skl.setExpiryCallback(new SessionKeepAlive.Callback() {
				public void handle(SipSession session) {
					try {
						KeepAliveExpiry expiry = new KeepAliveExpiry();
						// Use the live session handed in by the container, not a
						// captured reference that may be stale after failover.
						expiry.handle(session);
					} catch (Exception e200) {
						sipLogger.warning(session, "#1.4 Callflow.applyKeepAlive - catch Exception e200");
					}
				}
			});

			if (sipLogger.isLoggable(Level.FINER)) {
				sipLogger.finer(request, "Callflow.sendRequest - setting keep alive timer; "//
						+ "Session-Expires=" + request.getHeader(SESSION_EXPIRES) //
						+ ", Min-SE=" + request.getHeader(MIN_SE));
			}
		}
	}

	/**
	 * Sends a SipServletRequest object. This method does not supply a
	 * SipServletResponse object to the user. (Useful for messages like ACK or
	 * INFO.)
	 * 
	 * @param request
	 * @throws ServletException
	 * @throws IOException
	 */
	public void sendRequest(SipServletRequest request) throws ServletException, IOException {
		sendRequest(request, null);
	}

	/// Sends multiple requests (INVITE) in serial. Each request gets
	/// `milliseconds` to produce a final response before it is canceled and
	/// the next request is tried. If every request fails, a dummy 408 is
	/// delivered to the callback.
	///
	/// @param milliseconds   timer duration in milliseconds for each request
	/// @param requests       a list of SipServletRequest objects
	/// @param lambdaFunction supplies a SipServletResponse object
	/// @throws ServletException
	/// @throws IOException
	public void sendRequestsInSerial(long milliseconds, List<SipServletRequest> requests,
			Callback<SipServletResponse> lambdaFunction) throws ServletException, IOException {
		sendRequestsInSerial(milliseconds, requests, lambdaFunction, null);
	}

	/// Request attribute marking a serial-hunt request abandoned by its timer.
	/// The late final response (487 after our CANCEL) must not advance the
	/// hunt a second time — the timeout path already did.
	private static final String SERIAL_ABANDONED = "serialRequestAbandoned";

	/// Sends multiple requests (INVITE) in serial, with a per-dialog observer.
	/// `dialogResponse` (may be null) is called with EVERY response each dialog
	/// produces — provisional and final — before any hunt logic runs; use it
	/// to relay ringing upstream or track endpoint health. Provisional
	/// responses never stop the per-request timer, advance the hunt, or reach
	/// `lambdaFunction`; only final responses do.
	///
	/// The hunt works through `requests` in place, so emptying it ends the hunt:
	/// the request in flight runs to its final response, which goes to
	/// `lambdaFunction`, and nothing more is sent. That is how a B2BUA stops
	/// when its caller cancels mid-hunt:
	///
	/// ```java
	/// sendRequestsInSerial(3000, requests, (response) -> {
	///     if (callerInvite.isCommitted()) {
	///         return;
	///     }
	///     ...
	/// }, (response) -> {
	///     if (endIfAbandoned(callerInvite, response)) {
	///         requests.clear();
	///     }
	/// });
	/// ```
	///
	/// @param milliseconds   timer duration in milliseconds for each request
	/// @param requests       a list of SipServletRequest objects
	/// @param lambdaFunction supplies the winning (or last failing) final response
	/// @param dialogResponse    observer for every per-dialog response, or null
	/// @throws ServletException
	/// @throws IOException
	public void sendRequestsInSerial(long milliseconds, List<SipServletRequest> requests,
			Callback<SipServletResponse> lambdaFunction, Callback<SipServletResponse> dialogResponse)
			throws ServletException, IOException {

		if (requests.isEmpty()) {
			sipLogger.warning("#1.7 Callflow.sendRequestsInSerial... Empty request list.");
			return;
		}

		SipServletRequest request = requests.remove(0);
		String timerId = startTimer(request.getApplicationSession(), milliseconds, false, (timeout) -> {
			request.setAttribute(SERIAL_ABANDONED, Boolean.TRUE);
			// endIfAbandoned may have cancelled it already; one CANCEL per INVITE
			if (!Boolean.TRUE.equals(request.getSession().getAttribute(ATTR_CANCEL_SENT))) {
				sendRequest(request.createCancel());
				request.getSession().setAttribute(ATTR_CANCEL_SENT, true);
			}
			sendNextInSerialOrFail(milliseconds, requests, lambdaFunction, dialogResponse, request);
		});

		try {
			sendRequest(request, (response) -> {

				if (dialogResponse != null) {
					dialogResponse.accept(response);
				}

				if (provisional(response)) {
					// keep the timer running; await a final response
					return;
				}

				if (Boolean.TRUE.equals(response.getRequest().getAttribute(SERIAL_ABANDONED))) {
					// late final (e.g. 487 after our CANCEL); the timeout
					// path already advanced the hunt. A 2xx that crossed our
					// CANCEL is a callee who answered: acknowledge it, as every
					// 2xx to an INVITE must be, and end that call.
					if (successful(response)) {
						sendRequest(response.createAck());
						sendRequest(response.getSession().createRequest(BYE));
					}
					return;
				}

				stopTimer(response.getApplicationSession(), timerId);
				if (!failure(response) || requests.isEmpty()) {
					lambdaFunction.accept(response);
				} else {
					// failure and more requests remain; try the next one
					sendRequestsInSerial(milliseconds, requests, lambdaFunction, dialogResponse);
				}
			});
		} catch (Exception ex500) {
			sipLogger.warning(request,
					"#1.6 Callflow.sendRequestsInSerial - catch Exception ex500: " + ex500.getMessage());
			sipLogger.severe(request, ex500.getMessage());
			stopTimer(request.getApplicationSession(), timerId);
			sendNextInSerialOrFail(milliseconds, requests, lambdaFunction, dialogResponse, request);
		}

	}

	/// Continue with the next request in the serial list, or deliver a dummy
	/// 408 response built from the request that just failed if none remain.
	private void sendNextInSerialOrFail(long milliseconds, List<SipServletRequest> requests,
			Callback<SipServletResponse> lambdaFunction, Callback<SipServletResponse> dialogResponse,
			SipServletRequest request) throws ServletException, IOException {
		if (!requests.isEmpty()) {
			sendRequestsInSerial(milliseconds, requests, lambdaFunction, dialogResponse);
		} else {
			// No valid responses, create a dummy one
			lambdaFunction.accept(request.createResponse(RESPONSE_CODE_408));
		}
	}

	/**
	 * Sends multiple requests (INVITE) in parallel.
	 * 
	 * @param requests       a list of SipServletRequest objects
	 * @param lambdaFunction supplies a SipServletResponse object
	 * @throws ServletException
	 * @throws IOException
	 */
	public void sendRequestsInParallel(List<SipServletRequest> requests, Callback<SipServletResponse> lambdaFunction)
			throws ServletException, IOException {
		sendRequestsInParallel(0, requests, lambdaFunction);
	}

	/**
	 * Sends multiple requests (INVITE) in parallel, with a timeout.
	 * 
	 * @param timeout        timer duration in milliseconds for all requests
	 * @param requests       a list of SipServletRequest objects
	 * @param lambdaFunction supplies a SipServletResponse object
	 * @throws ServletException
	 * @throws IOException
	 */
	public void sendRequestsInParallel(long timeout, List<SipServletRequest> requests,
			Callback<SipServletResponse> lambdaFunction) throws ServletException, IOException {
		sendRequestsInParallel(timeout, requests, lambdaFunction, null);
	}

	/**
	 * Sends multiple requests (INVITE) in parallel, with a timeout and a per-dialog
	 * observer. {@code dialogResponse} (may be null) is called with EVERY response
	 * each dialog produces — provisional and final — before the race logic runs;
	 * use it to relay ringing upstream or track endpoint health. Provisional
	 * responses never affect the race and never reach {@code lambdaFunction}.
	 *
	 * @param timeout        timer duration in milliseconds for all requests
	 * @param requests       a list of SipServletRequest objects
	 * @param lambdaFunction supplies the winning (or last failing) final response
	 * @param dialogResponse    observer for every per-dialog response, or null
	 * @throws ServletException
	 * @throws IOException
	 */
	public void sendRequestsInParallel(long timeout, List<SipServletRequest> requests,
			Callback<SipServletResponse> lambdaFunction, Callback<SipServletResponse> dialogResponse)
			throws ServletException, IOException {

		// Save requests in appSession memory.
		// Use a unique identifier to prevent simultaneous invocations of
		// 'sendRequests' from clobbering each other.

		SipServletRequest firstRequest = requests.iterator().next();
		SipApplicationSession appSession = firstRequest.getApplicationSession();

		String id = SEND_REQUESTS_PREFIX + Math.abs(ThreadLocalRandom.current().nextInt());

		// create a hash map for outstanding requests, use the SipSession id as the key
		Map<String, SipServletRequest> requestMap = new HashMap<>();
		for (SipServletRequest request : requests) {
			requestMap.put(request.getSession().getId(), request);
		}

		appSession.setAttribute(id, requestMap);

		// create a timer for canceling requests, if needed
		// using a little syntactical magic for lambda expressions
		final String timerId = (timeout > 0) ? startTimer(appSession, timeout, false, (timer) -> {
			// get the requests from appSession memory
			@SuppressWarnings("unchecked")
			Map<String, SipServletRequest> savedRequests = (Map<String, SipServletRequest>) appSession.getAttribute(id);

			if (savedRequests != null && !savedRequests.isEmpty()) {

				appSession.removeAttribute(id);

				// cancel outstanding messages
				for (SipServletRequest rqst : savedRequests.values()) {
					try {
						sendRequest(rqst.createCancel());
					} catch (Exception ex900) {
						sipLogger.warning(rqst, "#1.8 Callflow.startTimer - catch Exception ex900");
						// do nothing;
					}
				}

				// create a dummy response and give it to the user
				lambdaFunction.accept(firstRequest.createResponse(RESPONSE_CODE_408));
			}
		}) : null;

		// Now send all the requests
		for (SipServletRequest request : requests) {

			sendRequest(request, (response) -> {

				if (dialogResponse != null) {
					dialogResponse.accept(response);
				}

				if (!provisional(response)) {

					// get the requests saved in the appSession. It is the only reliable source.
					@SuppressWarnings("unchecked")
					Map<String, SipServletRequest> savedRequests = (Map<String, SipServletRequest>) appSession
							.getAttribute(id);

					if (successful(response)) {
						stopTimer(appSession, timerId);
						appSession.removeAttribute(id);

						// cancel outstanding messages
						if (savedRequests != null) for (SipServletRequest rqst : savedRequests.values()) {
							try {
								sendRequest(rqst.createCancel());
							} catch (Exception exAA1) {
								sipLogger.warning(rqst, "#1.9 Callflow.startTimer - catch Exception exAA1");
								// do nothing;
							}
						}

						// give the successful response to the user
						lambdaFunction.accept(response);
					} else {

						if (savedRequests != null) {

							savedRequests.remove(response.getSession().getId());

							if (savedRequests.isEmpty()) {
								stopTimer(appSession, timerId);

								// give the error response to the user
								lambdaFunction.accept(response);
							} else {
								// save the outstanding requests and await for future responses
								appSession.setAttribute(id, savedRequests);
							}

						}

					}

				}

			});
		}

	}

	/**
	 * Marks the response to be sent 'reliably', meaning you should expect at PRACK
	 * request.
	 * 
	 * @param response a SipServletResponse object
	 * @return the same response as the input parameter
	 */
	public SipServletResponse makeReliable(SipServletResponse response) {
		response.setAttribute(RELIABLE, true);
		return response;
	}

	/**
	 * Mark the response as 'withheld' to prevent the method sendResponse() from
	 * actually sending the message. This gives the user the ability to prevent an
	 * automatically created response in the B2BUA or Proxy APIs from being sent
	 * back upstream.
	 * 
	 * @param response
	 */
	public void withholdResponse(SipServletResponse response) {
		response.setAttribute(WITHHOLD_RESPONSE, true);
	}

	/// Send a response back upstream and expect an ACK/PRACK. On responses to
	/// initial INVITEs this also stamps the Vorpal tracking headers
	/// ([#stampVorpalIdHeaders]).
	///
	/// @param response       the response to send
	/// @param lambdaFunction called with the ACK or PRACK
	/// @throws ServletException
	/// @throws IOException
	public void sendResponse(SipServletResponse response, Callback<SipServletRequest> lambdaFunction)
			throws ServletException, IOException {

		if (dropResponseToCancel(response)) {
			return;
		}

		// Matches sendRequest above, and the v3 override — a null message is
		// nothing to send, not a crash.
		if (response == null) {
			return;
		}

		SipApplicationSession appSession = response.getApplicationSession();
		SipSession sipSession = response.getSession();
		String method = response.getMethod();
		int status = response.getStatus();

		if (false == Boolean.TRUE.equals((Boolean)response.getAttribute(WITHHOLD_RESPONSE))) {

			// Glare logic
			switch (method) {
			case REFER:
				// A 2xx leaves PROTECT: the dialog clears when the transferor answers our first NOTIFY.
				// A refusal ends the transfer outright, since no subscription exists. A 491 refuses a
				// second REFER and leaves the first one's state alone.
				if (failure(response) && status != 491) {
					setGlareState(sipSession, GlareState.ALLOW);
					setReferPending(sipSession, false);
				}
				break;
			case PRACK:
				// A PRACK and its response live inside the INVITE transaction they acknowledge a
				// reliable provisional for (RFC 3262). They neither open nor close glare protection:
				// answering one while the INVITE is still open must not release the INVITE's guard.
				break;
			case INVITE:
				// Keep the Vorpal tracking headers on responses too — useful for
				// downstream services tracing a call back to its entry point.
				if (response.getRequest().isInitial()) {
					stampVorpalIdHeaders(response, appSession, sipSession);
				}

				// Glare handling. After we (UAS) answer 2xx, the dialog is confirmed only once the
				// ACK arrives, so hold in QUEUE, not PROTECT: an in-dialog request that races in
				// ahead of the ACK is parked rather than 491'd, and the inbound ACK (doRequest)
				// flips the session to ALLOW and drains it. A non-2xx final ends the transaction
				// outright (the container ACKs it), so glare clears.
				if (status != 491) {
					if (successful(response)) {
						setGlareState(sipSession, GlareState.QUEUE);
					} else if (failure(response)) {
						setGlareState(sipSession, GlareState.ALLOW);
					}
				}

				break;
			default:
				// Clear GLARE on a final response, but only to a request that opened protection or
				// ends it (releasesGlare): answering an INFO must not release our open re-INVITE.
				if (releasesGlare(method) && false == (provisional(response) || status == 491)) {
					setGlareState(sipSession, GlareState.ALLOW);
				}

			}

			if (lambdaFunction != null) {
				response.getSession().setAttribute(REQUEST_CALLBACK_ + ACK, lambdaFunction);
			}

			if (provisional(response)) {

				if (response.isReliableProvisional() || null != response.getAttribute(RELIABLE)) {

					if (response.getSession().isValid() && lambdaFunction != null) {
						response.getSession().setAttribute(REQUEST_CALLBACK_ + PRACK, lambdaFunction);
						response.sendReliably();
					}

				} else {
					// Log before send: a final response invalidates the session,
					// after which superArrow's hexHash → getGlareState →
					// session.getAttribute path throws "Invalid attribute store!"
					// and the diagram + FINEST raw-message dump are lost.
					// AsyncSipServlet.sendResponse (this same module, ~line 1346)
					// already follows this order — keep them consistent.
					sipLogger.superArrow(Direction.SEND, null, response, this.getClass().getSimpleName());
					response.send();

				}

			} else {
				// Same reasoning as above — log before send so the final-response
				// case (3xx/4xx/5xx/6xx on initial INVITEs) doesn't lose its log
				// entry to a post-send "Invalid attribute store!".
				sipLogger.superArrow(Direction.SEND, null, response, this.getClass().getSimpleName());
				response.send();

			}
		}

		// A final response releases the dialog: what was parked behind the request goes next.
		replayParked(sipSession);

	}

	/**
	 * Send a response back upstream and do not expect and ACK/PRACK. If one is
	 * received, it will be absorbed by the framework without exception.
	 * 
	 * @param response
	 * @throws ServletException
	 * @throws IOException
	 */

	public void sendResponse(SipServletResponse response) throws ServletException, IOException {
		sendResponse(response, (ackOrPrack) -> {
			// do nothing;
		});
	}

	/**
	 * Drops an application's response to a CANCEL, and says so. Returns true when the response was
	 * dropped and the caller should stop.
	 *
	 * <p>
	 * RFC 3261 gives the CANCEL transaction to the server that receives it, and the container is
	 * that server: it generates the 200 to the CANCEL and the 487 to the INVITE before an
	 * application is ever called. An application's own response is therefore a <em>second</em> final
	 * response to a transaction that has already finished.
	 *
	 * <p>
	 * Nothing beneath us stops it. Building a response to a CANCEL succeeds — only ACK is refused —
	 * and the container does not decline to send it the way it declines every other response to a
	 * finished transaction. So it goes out, and the result is a protocol violation that shows up
	 * nowhere but a trace.
	 *
	 * <p>
	 * Any status, not just 2xx: the whole transaction belongs to the container, so there is no
	 * response an application could send that would be correct. Logged rather than swallowed
	 * silently, because the message is the thing that teaches the rule — and in correct code this
	 * never fires.
	 *
	 * @param response the response about to be sent
	 * @return true if this was a response to a CANCEL and has been dropped
	 */
	public static boolean dropResponseToCancel(SipServletResponse response) {
		if (response == null || !CANCEL.equals(response.getMethod())) {
			return false;
		}
		if (sipLogger != null) {
			sipLogger.warning(response,
					"Callflow.sendResponse - dropping a " + response.getStatus() + " response to a CANCEL. "
							+ "The container owns that transaction and has already answered it; sending "
							+ "another would put a second final response on the wire.");
		}
		return true;
	}

	/// Set on a callee's SipSession once a CANCEL has gone out for its INVITE, by
	/// [org.vorpal.blade.framework.v3.b2bua.Terminate] or by [#endIfAbandoned], so
	/// that neither sends a second one.
	public static final String ATTR_CANCEL_SENT = "cancel_sent";

	/// Ends the callee's leg if the caller has already gone. Call it first in every
	/// response callback of a callee INVITE; when it returns true, the callback is done.
	///
	/// A caller who cancels while the callee is ringing is answered by the container,
	/// so `callerInvite.isCommitted()` turns true, yet the callee knows nothing of it.
	/// The CANCEL handler cannot always tell it: RFC 3261 section 9.1 bars a CANCEL
	/// before the callee's first response, and a caller who hangs up while a listener
	/// is still working gets there moments after the INVITE left. So the callee's own
	/// response finishes the job:
	///
	/// - a provisional gets the CANCEL, unless one already went out
	/// - an answer that crossed the CANCEL gets an ACK and a BYE (section 9.1 again)
	/// - a failure needs nothing, since the container acknowledges it
	///
	/// Without this a callee keeps ringing for a caller who is gone, and an answer
	/// nobody relays leaves it holding a call nobody is on.
	///
	/// @param callerInvite   the caller's INVITE, the one the callee leg serves
	/// @param calleeResponse a response to the callee's INVITE
	/// @return true if the caller is gone and the callee has been dealt with
	/// @throws ServletException if sending fails
	/// @throws IOException      if sending fails
	public boolean endIfAbandoned(SipServletRequest callerInvite, SipServletResponse calleeResponse)
			throws ServletException, IOException {
		if (!callerInvite.isCommitted()) {
			return false;
		}

		SipSession callee = calleeResponse.getSession();
		if (provisional(calleeResponse)) {
			if (!Boolean.TRUE.equals(callee.getAttribute(ATTR_CANCEL_SENT))) {
				sipLogger.fine(calleeResponse, "Callflow.endIfAbandoned - caller cancelled; cancelling callee");
				sendRequest(calleeResponse.getRequest().createCancel());
				callee.setAttribute(ATTR_CANCEL_SENT, true);
			}
		} else if (successful(calleeResponse)) {
			sipLogger.fine(calleeResponse,
					"Callflow.endIfAbandoned - callee answered after the caller cancelled; hanging up");
			sendRequest(calleeResponse.createAck());
			sendRequest(callee.createRequest(BYE));
		}
		return true;
	}

	/**
	 * Sets the SIP factory used to create SIP messages, addresses, and URIs.
	 *
	 * @param sipFactory the SIP factory instance to set
	 */
	public static void setSipFactory(SipFactory sipFactory) {
		Callflow.sipFactory = sipFactory;
	}

	/**
	 * Sets the SIP sessions utility for looking up application sessions by key.
	 *
	 * @param sipUtil the SIP sessions utility instance to set
	 */
	public static void setSipUtil(SipSessionsUtil sipUtil) {
		Callflow.sipUtil = sipUtil;
	}

	/**
	 * Acknowledges a downstream response with whichever method arrived upstream,
	 * and sends it. This is the one call a B2BUA needs inside a
	 * {@code sendResponse()} continuation — it replaces the hand-written
	 * {@code if (ack.getMethod().equals(PRACK)) … else …} branch:
	 *
	 * <ul>
	 *   <li><b>PRACK</b> &mdash; builds the downstream PRACK, sends it, and relays
	 *       the PRACK's own response back upstream.</li>
	 *   <li><b>ACK</b> &mdash; builds the downstream ACK and sends it.</li>
	 *   <li><b>anything else</b> &mdash; treated as glare; answers 486 Busy Here
	 *       upstream and sends nothing downstream.</li>
	 * </ul>
	 *
	 * Every branch carries the body and non-system headers across with
	 * {@link #copyContentAndHeaders(SipServletMessage, SipServletRequest)}.
	 * <p>
	 * <b>This fires once per acknowledgement, and forwarding a PRACK does not end
	 * the exchange.</b> On a dialog using reliable provisional responses it runs
	 * twice: {@code sendResponse} registers its callback under
	 * {@code REQUEST_CALLBACK_PRACK} as well as {@code REQUEST_CALLBACK_ACK}, so
	 * the PRACK invokes it, and then the callee's 200 re-fires the enclosing
	 * {@code sendRequest} callback, which sends the 200 upstream and registers the
	 * callback again for the ACK. The call site therefore never has to ask which
	 * one it is — it hands over whatever arrived and this matches it.
	 * <p>
	 * When something must modify the outbound request before it is sent — a
	 * {@link org.vorpal.blade.framework.v3.b2bua.B2buaListener} hook, typically —
	 * build it with
	 * {@link #createAcknowledgement(SipServletResponse, SipServletRequest)
	 * createAcknowledgement} and send it yourself instead.
	 *
	 * @param origin the upstream ACK or PRACK request
	 * @param dest   the downstream response to acknowledge
	 * @throws IOException      if an I/O error occurs
	 * @throws ServletException if a servlet error occurs
	 */
	public void sendAcknowledgement(SipServletRequest origin, SipServletResponse dest)
			throws IOException, ServletException {
		if (origin.getMethod().equals(PRACK)) {
			SipServletRequest destPrack = copyContentAndHeaders(origin, dest.createPrack());
			sendRequest(destPrack, (prackResponse) -> {
				sendResponse(origin.createResponse(prackResponse.getStatus()));
			});
		} else if (origin.getMethod().equals(ACK)) {
			SipServletRequest destAck = copyContentAndHeaders(origin, dest.createAck());
			sendRequest(destAck);
		} else {
			// Glare, send 486 busy
			sendResponse(origin.createResponse(RESPONSE_CODE_486));
		}
	}

	/*
	 * Applications must not add, delete, or modify so-called "system" headers.
	 * 
	 * These are header fields that the servlet container manages:
	 * 
	 * From, To, Call-ID, CSeq, Via, Route (except through pushRoute), Record-Route,
	 * Path.
	 * 
	 * Contact is a system header field in messages other than REGISTER requests and
	 * responses, 3xx and 485 responses, and 200/OPTIONS responses. Additionally,
	 * for containers implementing the reliable provisional responses extension,
	 * RAck and RSeq are considered system headers also. Note that From and To are
	 * system header fields only with respect to their tags (i.e., tag parameters on
	 * these headers are not allowed to be modified but modifications are allowed to
	 * the other parts).
	 */

	private static void copyHeadersMsg(SipServletMessage copyFrom, SipServletMessage copyTo)
			throws ServletParseException {

		if (copyFrom != null && copyTo != null) {

			for (String header : copyFrom.getHeaderNameList()) {

				switch (header) {
				case "To":
				case "From":
				case "Via":
				case "Call-ID":
				case "Contact":
				case "Content-Length":
				case "CSeq":
				case "Max-Forwards":
				case "Content-Type":
				case "Record-Route":
				case "Route":
				case "RSeq":
				case "RAck":
					// do not copy these headers
					break;
				default:
					copyHeader(header, copyFrom, copyTo);
				}

			}
		}
	}

	/**
	 * Copies a specific header from one SIP message to another, deduplicating
	 * values.
	 *
	 * @param header   the name of the header to copy
	 * @param copyFrom the source SIP message
	 * @param copyTo   the destination SIP message
	 */
	public static void copyHeader(String header, SipServletMessage copyFrom, SipServletMessage copyTo) {
		if (copyFrom != null && copyTo != null) {
			Set<String> uniqueValues = new HashSet<>(copyFrom.getHeaderList(header));
			copyTo.setHeader(header, String.join(",", uniqueValues));
		}
	}

	/**
	 * Copies the content body from one SIP message to a request. Automatically
	 * links the two sessions in the case of INVITE or ACK.
	 *
	 * @param copyFrom the source SIP message
	 * @param copyTo   the destination SIP request
	 * @return the destination request with copied content
	 * @throws UnsupportedEncodingException if the content encoding is not supported
	 * @throws IOException                  if an I/O error occurs
	 */
	public static SipServletRequest copyContent(SipServletMessage copyFrom, SipServletRequest copyTo)
			throws UnsupportedEncodingException, IOException {
		if (copyFrom != null && copyTo != null) {
			if (copyFrom.getContentType() != null) {
				copyTo.setContent(copyFrom.getContent(), copyFrom.getContentType());
			}

			// automatically link session
			switch (copyTo.getMethod()) {
			case INVITE:
			case ACK:
				linkSession(copyFrom, copyTo);
				break;
			}

		}
		return copyTo;
	}

	/**
	 * Copies the content body from one SIP message to a response. Automatically
	 * links the two sessions in the case of a successful response to INVITE.
	 *
	 * @param copyFrom the source SIP message
	 * @param copyTo   the destination SIP response
	 * @return the destination response with copied content
	 * @throws UnsupportedEncodingException if the content encoding is not supported
	 * @throws IOException                  if an I/O error occurs
	 */
	public static SipServletResponse copyContent(SipServletMessage copyFrom, SipServletResponse copyTo)
			throws UnsupportedEncodingException, IOException {
		if (copyFrom != null && copyTo != null) {
			if (copyFrom.getContentType() != null) {
				copyTo.setContent(copyFrom.getContent(), copyFrom.getContentType());
			}

			// automatically link session
			if (successful(copyTo)) {
				switch (copyTo.getMethod()) {
				case INVITE:
					linkSession(copyFrom, copyTo);
				}
			}

		}
		return copyTo;
	}

	/**
	 * Copy non-system headers, and Contact as well for REGISTER requests, where the
	 * spec does not treat it as a system header.
	 *
	 * @param copyFrom the source SIP request
	 * @param copyTo   the destination SIP request
	 * @return copyTo
	 * @throws ServletParseException if a header fails to parse
	 */
	public static SipServletRequest copyHeaders(SipServletRequest copyFrom, SipServletRequest copyTo)
			throws ServletParseException {
		if (copyFrom != null && copyTo != null) {

			// Special case, copy Contact headers for REGISTER message
			if (copyFrom.getMethod().equals(REGISTER)) {
				for (String value : copyFrom.getHeaderList(Contact)) {
					copyTo.setHeader(Contact, value);
				}
			}

			copyHeadersMsg(copyFrom, copyTo);
		}
		return copyTo;
	}

	/**
	 * Copy non-system headers, and Contact as well for REGISTER responses, 3xx and
	 * 485 responses, and 200/OPTIONS responses — the cases where the spec does not
	 * treat Contact as a system header.
	 *
	 * @param copyFrom the source SIP response
	 * @param copyTo   the destination SIP response
	 * @return copyTo
	 * @throws ServletParseException if a header fails to parse
	 */
	public static SipServletResponse copyHeaders(SipServletResponse copyFrom, SipServletResponse copyTo)
			throws ServletParseException {

		if (copyFrom != null && copyTo != null) {
			boolean copyContact = false;

			if (copyFrom.getMethod().equals(REGISTER)) {
				copyContact = true;
			} else if (copyFrom.getStatus() >= 300 && copyFrom.getStatus() < 400) {
				copyContact = true;
			} else if (copyFrom.getStatus() == 485) {
				copyContact = true;
			} else if (copyFrom.getMethod().equals(OPTIONS) && copyFrom.getStatus() == 200) {
				copyContact = true;
			}

			if (copyContact) {
				for (String value : copyFrom.getHeaderList(Contact)) {
					copyTo.setHeader(Contact, value);
				}
			}

			copyHeadersMsg(copyFrom, copyTo);

		}
		return copyTo;
	}

	/// Copies the non-system headers and the content body from one SIP message to a
	/// request.
	///
	/// Contact is deliberately **not** carried across, which is where this differs
	/// from [#copyHeaders(SipServletRequest,SipServletRequest)] on a REGISTER. A
	/// B2BUA sending a request upstream must present its own Contact; relaying the
	/// caller's would register the caller's address at the upstream registrar. The
	/// response direction is the opposite case and does relay it — see
	/// [#copyContentAndHeaders(SipServletResponse,SipServletResponse)].
	///
	/// @param copyFrom the source SIP message
	/// @param copyTo   the destination SIP request
	/// @return the destination request with copied headers and content
	/// @throws ServletParseException        if parsing fails
	/// @throws UnsupportedEncodingException if the content encoding is not supported
	/// @throws IOException                  if an I/O error occurs
	public static SipServletRequest copyContentAndHeaders(SipServletMessage copyFrom, SipServletRequest copyTo)
			throws ServletParseException, UnsupportedEncodingException, IOException {
		if (copyFrom != null && copyTo != null) {
			copyHeadersMsg(copyFrom, copyTo);
			copyContent(copyFrom, copyTo);
		}
		return copyTo;
	}

	/// Copies the non-system headers and the content body from one SIP response to
	/// another, and carries **Contact** across in the cases where the spec does not
	/// treat it as a system header — see
	/// [#copyHeaders(SipServletResponse,SipServletResponse)], which does that work.
	///
	/// Relaying Contact matters upstream: it is the whole payload of a 3xx, it names
	/// the alternatives in a 485, and it carries the registrar's bindings on a
	/// REGISTER or the reachable target on a 200/OPTIONS.
	///
	/// @param copyFrom the source SIP response
	/// @param copyTo   the destination SIP response
	/// @return the destination response with copied headers and content
	/// @throws ServletParseException        if parsing fails
	/// @throws UnsupportedEncodingException if the content encoding is not supported
	/// @throws IOException                  if an I/O error occurs
	public static SipServletResponse copyContentAndHeaders(SipServletResponse copyFrom, SipServletResponse copyTo)
			throws ServletParseException, UnsupportedEncodingException, IOException {
		if (copyFrom != null && copyTo != null) {
			copyHeaders(copyFrom, copyTo);
			copyContent(copyFrom, copyTo);
		}
		return copyTo;
	}

	/**
	 * Records the inbound message's session on the outbound message's session, so
	 * {@link #getLinkedSession(SipSession) getLinkedSession(outboundSession)} finds
	 * the inbound dialog.
	 * <p>
	 * <b>This links one way only.</b> The attribute is written on the outbound
	 * session; the inbound session is not touched. A B2BUA ends up linked in both
	 * directions because it copies in both directions — forwarding the request runs
	 * {@code copyContentAndHeaders(aliceRequest, bobRequest)} and links Bob to
	 * Alice, then relaying the response runs
	 * {@code copyContentAndHeaders(bobResponse, aliceResponse)} and links Alice to
	 * Bob. A callflow that skips one of those copies leaves that direction
	 * unlinked.
	 * <p>
	 * Called for you by {@link #copyContent(SipServletMessage, SipServletRequest)}
	 * on INVITE and ACK requests, and on successful INVITE responses; call it
	 * directly only when neither copy applies.
	 *
	 * @param inbound  the message whose session is being pointed at
	 * @param outbound the message whose session records the link
	 */
	public static void linkSession(SipServletMessage inbound, SipServletMessage outbound) {
		if (inbound.getSession().isValid() && outbound.getSession().isValid()) {

			if (sipLogger.isLoggable(Level.FINER)) {
				sipLogger.finer(inbound, "Callflow.linkSession - linkSession(" + getVorpalDialogId(inbound) + ", "
						+ getVorpalDialogId(outbound) + ")");
			}
			outbound.getSession().setAttribute(LINKED_SESSION, inbound.getSession().getId());
		}
	}

	/**
	 * Session-level form of
	 * {@link #linkSession(SipServletMessage, SipServletMessage)}. Links one way
	 * only: the attribute is written on {@code outbound}, naming {@code inbound}.
	 *
	 * @param inbound  the session being pointed at
	 * @param outbound the session that records the link
	 */
	public static void linkSession(SipSession inbound, SipSession outbound) {
		if (inbound.isValid() && outbound.isValid()) {
			if (sipLogger.isLoggable(Level.FINER)) {
				sipLogger.finer(inbound, Color.YELLOW_BOLD_BRIGHT("Callflow.linkSession - linkSession("
						+ getVorpalDialogId(inbound) + ", " + getVorpalDialogId(outbound) + ")"));
			}
			outbound.setAttribute(LINKED_SESSION, inbound.getId());
		}
	}

	/**
	 * Unlinks two previously linked SIP sessions by removing the LINKED_SESSION
	 * attribute from each session. Only removes attributes from sessions that are
	 * still valid.
	 *
	 * @param ss1 the first SIP session to unlink
	 * @param ss2 the second SIP session to unlink
	 */
	public static void unlinkSessions(SipSession ss1, SipSession ss2) {
		if (ss1 != null && ss1.isValid()) {
			ss1.removeAttribute(LINKED_SESSION);
		}
		if (ss2 != null && ss2.isValid()) {
			ss2.removeAttribute(LINKED_SESSION);
		}
	}

	/// Removes the link recorded on this message's own session, so
	/// [#getLinkedSession(SipSession)] on that session no longer finds a peer.
	///
	/// Because [#linkSession(SipServletMessage,SipServletMessage)] writes one way
	/// only, this clears one direction. Severing a B2BUA's two dialogs takes a call
	/// on each side, or [#unlinkSessions(SipSession,SipSession)].
	///
	/// @param msg the message whose session should forget its peer
	public static void unlinkSession(SipServletMessage msg) {
		SipSession session = (msg != null) ? msg.getSession() : null;
		if (session != null && session.isValid()) {
			session.removeAttribute(LINKED_SESSION);
		}
	}

	/**
	 * Retrieves the linked SIP session for the given session in a B2BUA scenario.
	 *
	 * @param ss the SIP session to get the linked session for
	 * @return the linked SIP session, or null if the session is invalid or not
	 *         linked
	 */
	public static SipSession getLinkedSession(SipSession ss) {

		SipSession linkedSession = null;
		if (ss != null && ss.isValid()) {
			String strLinkedSession;

			strLinkedSession = (String) ss.getAttribute(LINKED_SESSION);
			if (strLinkedSession != null) {
				linkedSession = ss.getApplicationSession().getSipSession(strLinkedSession);
			}

		}

		return linkedSession;
	}

	/**
	 * This method is designed to be overloaded by the developer. It is the natural
	 * continuation of calling 'doNotProcess';
	 * 
	 * @throws ServletException
	 * @throws IOException
	 */
	public void processContinue() throws ServletException, IOException {
		// Must be overloaded
	}

	/**
	 * Answers the upstream request with the downstream response's status code and
	 * reason phrase, plus its body and non-system headers. A successful INVITE
	 * response links the two sessions as a side effect of the content copy.
	 * <p>
	 * <b>Never returns null.</b> It used to return null when the upstream dialog had
	 * gone away, which pushed the failure to whatever dereferenced the result — a
	 * NullPointerException nowhere near the cause. It now says what happened:
	 * It throws {@code ServletParseException} instead, with a message naming the
	 * cause:
	 * <ul>
	 * <li>either argument was null &mdash; a coding mistake.</li>
	 * <li>the upstream dialog is gone: its session is null, invalid, or TERMINATED.
	 * That is a race rather than a bug &mdash; the caller hung up or CANCELed
	 * before the downstream response arrived. Callflows that expect it already
	 * guard with {@code !aliceRequest.isCommitted()} before calling; the far dialog
	 * does not leak, because {@code Terminate} tears it down when the upstream BYE
	 * or CANCEL arrives.</li>
	 * </ul>
	 * The exception was already declared, so no caller needs a new try/catch. This
	 * matches {@code v3.Callflow.createRequest}, which reports its failures the
	 * same way.
	 *
	 * @param aliceRequest the upstream request to answer
	 * @param bobResponse  the downstream response to copy from
	 * @return the created response, never null
	 * @throws ServletParseException        if header parsing fails
	 * @throws UnsupportedEncodingException if the content encoding is not supported
	 * @throws IOException                  if an I/O error occurs
	 */
	public static SipServletResponse createResponse(SipServletRequest aliceRequest, SipServletResponse bobResponse)
			throws ServletParseException, UnsupportedEncodingException, IOException {

		if (aliceRequest == null || bobResponse == null) {
			throw new ServletParseException("createResponse needs both messages, but "
					+ (aliceRequest == null ? "aliceRequest" : "bobResponse") + " was null.");
		}

		SipSession aliceSession = aliceRequest.getSession();
		if (aliceSession == null || !aliceSession.isValid() || aliceSession.getState() == State.TERMINATED) {
			throw new ServletParseException("Cannot answer the upstream " + aliceRequest.getMethod()
					+ " with " + bobResponse.getStatus() + ": that dialog is already gone (session="
					+ (aliceSession == null ? "null"
							: "valid=" + aliceSession.isValid() + ", state=" + aliceSession.getState())
					+ "). The caller hung up or CANCELed before the downstream response arrived; test "
					+ "aliceRequest.isCommitted() first where that race is expected.");
		}

		SipServletResponse aliceResponse = aliceRequest.createResponse(bobResponse.getStatus(),
				bobResponse.getReasonPhrase());

		if (aliceResponse == null) {
			throw new ServletParseException("The container returned no response for the upstream "
					+ aliceRequest.getMethod() + " at status " + bobResponse.getStatus() + ".");
		}

		copyContentAndHeaders(bobResponse, aliceResponse);
		return aliceResponse;
	}

	/**
	 * Builds the acknowledgement for a downstream response, matching whichever
	 * method arrived upstream &mdash; an ACK for an ACK, a PRACK for a PRACK
	 * &mdash; and copying the body and non-system headers across. The request is
	 * returned, not sent.
	 * <p>
	 * Reach for this only when something has to touch the request before it goes
	 * on the wire; a {@link org.vorpal.blade.framework.v3.b2bua.B2buaListener}
	 * hook is the usual reason, since those are handed a modifiable outbound
	 * request. Otherwise call
	 * {@link #sendAcknowledgement(SipServletRequest, SipServletResponse)
	 * sendAcknowledgement}, which builds and sends in one step and additionally
	 * relays the PRACK's own response back upstream.
	 * <p>
	 * <b>Throws for any other method.</b> Only ACK and PRACK can be built here, so
	 * an unexpected in-dialog request raises {@code ServletParseException} rather
	 * than returning null. A caller that would rather ignore such a request must
	 * check the method itself first.
	 *
	 * @param bobResponse     the downstream response to acknowledge
	 * @param aliceAckOrPrack the upstream ACK or PRACK request to copy from
	 * @return the created ACK or PRACK request, never null
	 * @throws ServletParseException if the method is neither ACK nor PRACK, or if
	 *                               parsing fails
	 */
	public static SipServletRequest createAcknowledgement(SipServletResponse bobResponse,
			SipServletRequest aliceAckOrPrack) throws ServletParseException {
		SipServletRequest bobAckOrPrack = null;

		try {
			if (aliceAckOrPrack.getMethod().equals(PRACK)) {
				bobAckOrPrack = copyContentAndHeaders(aliceAckOrPrack, bobResponse.createPrack());
			} else if (aliceAckOrPrack.getMethod().equals(ACK)) {
				bobAckOrPrack = copyContentAndHeaders(aliceAckOrPrack, bobResponse.createAck());
			}
		} catch (Exception ex) {
			sipLogger.warning(bobResponse, "#5.99 Callflow.createAcknowledgement - Exception "
					+ ex.getClass().getSimpleName() + ": " + ex.getMessage());
			throw new ServletParseException(ex);
		}

		if (bobAckOrPrack == null) {
			throw new ServletParseException("Acknowledgement for " + aliceAckOrPrack.getMethod() + " not allowed.");
		}

		return bobAckOrPrack;
	}

	/**
	 * Copies user and parameters (that do not already exist) from one URI to
	 * another.
	 * 
	 * @param from
	 * @param to
	 * @return the update URI
	 * @throws ServletParseException
	 */

	public static URI copyParameters(URI from, URI to) throws ServletParseException {

		if (from != null && to != null) {

			SipURI sipFrom = (SipURI) from;
			SipURI sipTo = (SipURI) to;

			// copy user (if it doesn't exist)
			if (sipFrom.getUser() != null && sipTo.getUser() == null) {
				sipTo.setUser(sipFrom.getUser());
			}

			// copy URI parameters (if they don't exist)
			String value;
			for (String name : from.getParameterNameSet()) {
				value = from.getParameter(name);
				if (value != null && to.getParameter(name) == null && !"tag".equals(name)) {
					to.setParameter(name, value);
				}
			}

		}

		return to;
	}

	/**
	 * Returns the SIP logger used for logging SIP messages and callflow events.
	 * Alias for {@link #getLogger()}.
	 *
	 * @return the SIP logger instance
	 */
	public static Logger getSipLogger() {
		return sipLogger;
	}

	/**
	 * Sets the SIP logger used for logging SIP messages and callflow events. Alias
	 * for {@link #setLogger(Logger)}.
	 *
	 * @param sipLogger the SIP logger instance to set
	 */
	public static void setSipLogger(Logger sipLogger) {
		Callflow.sipLogger = sipLogger;
	}

	/**
	 * Given a SipApplicationSession, this method returns a SipSession with the
	 * matching attribute value pair.
	 * 
	 * @param appSession
	 * @param name
	 * @param value
	 * @return
	 */
	@SuppressWarnings("unchecked")
	public static SipSession getSession(SipApplicationSession appSession, String name, String value) {
		SipSession sipSession = null;

		Object attribute;
		for (SipSession ss : (Set<SipSession>) appSession.getSessionSet("SIP")) {
			attribute = ss.getAttribute(name);
			if (attribute != null && attribute instanceof String) {
				if (value.equalsIgnoreCase((String) attribute)) {
					sipSession = ss;
					break;
				}
			}
		}

		return sipSession;
	}

	/**
	 * Returns the original incoming request which initiated the callStarted method.
	 * Useful when used in conjunction with 'doNotProcess'.
	 * 
	 * @param outboundRequest
	 * @return incoming request
	 */
	public static SipServletRequest getIncomingRequest(SipServletRequest outboundRequest) {
		if (outboundRequest == null) {
			return null;
		}
		SipSession linkedSession = Callflow.getLinkedSession(outboundRequest.getSession());
		if (linkedSession == null) {
			return null;
		}
		return linkedSession.getActiveInvite(UAMode.UAS);
	}

	/// Whether a request of this method, arriving on a dialog, is held to one at a time.
	///
	/// Only requests that carry an offer are: an INVITE (RFC 3261 section 14.1 forbids a second
	/// while one is open in either direction) and an UPDATE (RFC 3311 section 5.2 refuses one that
	/// crosses ours). Each opens protection, and either is answered 491 while the dialog is
	/// protected. A REFER has its own rule (one transfer at a time). Every other method, INFO,
	/// MESSAGE, OPTIONS, SUBSCRIBE and the rest, is its own transaction and may overlap anything:
	/// it neither waits for protection nor opens it. Refusing them dropped DTMF sent as INFO,
	/// one request per digit, wherever the next digit came before the last was answered.
	///
	/// @param method the request method
	/// @return true for INVITE and UPDATE
	public static boolean carriesOffer(String method) {
		return INVITE.equals(method) || UPDATE.equals(method);
	}

	/// Whether a final response to a request of this method ends glare protection on its dialog.
	///
	/// True only for the methods that open it, INVITE, UPDATE and REFER, plus two more. NOTIFY:
	/// a REFER we accepted keeps the dialog protected until the transferor answers our first
	/// NOTIFY. BYE: the dialog is over. A final response to anything else, a 200 to a keep-alive
	/// OPTIONS or to an INFO, says nothing about an INVITE still open on the dialog, and releasing
	/// on it let a crossing re-INVITE through.
	///
	/// @param method the method of the request the response answers
	/// @return true when its final response clears the dialog
	public static boolean releasesGlare(String method) {
		switch (method) {
		case INVITE:
		case UPDATE:
		case REFER:
		case NOTIFY:
		case BYE:
			return true;
		default:
			return false;
		}
	}

	public static void setGlareState(SipSession sipSession, GlareState state) {
		if (state != null) {
			sipSession.setAttribute(GLARE_STATE, state);
		} else {
			sipSession.setAttribute(GLARE_STATE, GlareState.ALLOW);
		}

		// jwm - color coding to understand glare; remove in the future
		if (sipLogger.isLoggable(Level.FINER)) {
			state = (state != null) ? state : GlareState.ALLOW;
			String msg = "Callflow.setGlareState - Setting state to " + state;
			switch (getGlareState(sipSession)) {
			case ALLOW:
				msg = Color.GREEN_BOLD_BRIGHT(msg);
				break;
			case QUEUE:
				msg = Color.YELLOW_BOLD_BRIGHT(msg);
				break;
			case PROTECT:
				msg = Color.RED_BOLD_BRIGHT(msg);
				break;
			}
			sipLogger.finer(sipSession, msg);
		}

	}

	public static GlareState getGlareState(SipSession sipSession) {
		GlareState state = (GlareState) sipSession.getAttribute(GLARE_STATE);
		state = (state != null) ? state : GlareState.ALLOW;
		return state;
	}

	/// The `491 Request Pending` an application's callback receives in place of an INVITE or UPDATE
	/// that [#sendRequest] refused to send because another transaction is open on the dialog.
	///
	/// It is created locally and never sent. It carries only the headers a peer's 491 echoes (From,
	/// To, Call-ID, CSeq, Via), so a B2BUA relaying it upstream copies nothing of the refused request.
	protected static SipServletResponse requestPending(SipServletRequest request) {
		DetachedResponse pending = new DetachedResponse(request, 491);
		for (String name : new ArrayList<>(pending.getHeaderNameList())) {
			switch (name.toLowerCase()) {
			case "from":
			case "to":
			case "call-id":
			case "cseq":
			case "via":
				break;
			default:
				pending.removeHeader(name);
			}
		}
		return pending;
	}

	/// Once a final response has released the dialog, replay the requests parked behind the one it
	/// answered. Called at the end of `sendResponse`, after the response is on its way.
	protected static void replayParked(SipSession sipSession) throws ServletException, IOException {
		if (sipSession != null && sipSession.isValid() && getGlareState(sipSession) == GlareState.ALLOW) {
			AsyncSipServlet.replayParked(sipSession);
		}
	}

	/// Answer `487 Request Terminated` to every request parked by glare on this dialog, and empty
	/// the queue. Called when a BYE ends the dialog, in either direction.
	///
	/// A request parked while our 2xx waited for its ACK is still pending when the BYE arrives or
	/// leaves. Replaying it would hand the application an INFO or re-INVITE for a call it has just
	/// torn down; RFC 3261 section 15.1.2 says instead: "The UAS MUST still respond to any pending
	/// requests received for that dialog. It is RECOMMENDED that a 487 (Request Terminated) response
	/// be generated to those pending requests."
	@SuppressWarnings("unchecked")
	public static void rejectGlareQueue(SipSession sipSession) {
		if (sipSession == null || !sipSession.isValid()) {
			return;
		}
		List<SipServletRequest> glareQueue = (List<SipServletRequest>) sipSession
				.getAttribute(AsyncSipServlet.GLARE_QUEUE);
		if (glareQueue == null || glareQueue.isEmpty()) {
			return;
		}
		sipSession.removeAttribute(AsyncSipServlet.GLARE_QUEUE);
		for (SipServletRequest parked : glareQueue) {
			try {
				SipServletResponse response = parked.createResponse(487);
				sipLogger.warning(parked, "Callflow.rejectGlareQueue - dialog ended, answering parked request 487");
				sipLogger.superArrow(Direction.SEND, null, response, "Callflow");
				response.send();
			} catch (Exception e) {
				sipLogger.warning(parked, "Callflow.rejectGlareQueue - unable to answer parked request: " + e.getMessage());
			}
		}
	}

	/// Session attribute marking a transfer in progress on this dialog: a REFER accepted and its
	/// implicit subscription (RFC 3515) not yet finished.
	private static final String REFER_PENDING = "REFER_PENDING";

	/// Whether a transfer is in progress on this dialog, in either direction.
	///
	/// This is separate from the glare state on purpose. Glare protection covers one transaction and
	/// ends with its final response, so a REFER's ends at its 202. A transfer lasts until the final
	/// NOTIFY, which can be the whole time the target rings. Holding PROTECT that long would answer 491
	/// to everything else on the dialog, a session refresh included; this flag refuses only a second
	/// REFER.
	public static boolean isReferPending(SipSession sipSession) {
		return sipSession != null && Boolean.TRUE.equals(sipSession.getAttribute(REFER_PENDING));
	}

	/// Mark a transfer in progress on this dialog, or finished.
	public static void setReferPending(SipSession sipSession, boolean pending) {
		if (pending) {
			sipSession.setAttribute(REFER_PENDING, Boolean.TRUE);
		} else {
			sipSession.removeAttribute(REFER_PENDING);
		}
	}

	/// Whether this NOTIFY ends a REFER's subscription: `Subscription-State: terminated`, or a
	/// `message/sipfrag` body whose status line is final (200 or above). Only a NOTIFY for the
	/// `refer` event counts; a NOTIFY for any other event on the dialog never ends a transfer.
	public static boolean endsRefer(SipServletRequest notify) {
		String event = notify.getHeader("Event");
		if (event == null || !event.trim().toLowerCase().startsWith("refer")) {
			return false;
		}
		String subscriptionState = notify.getHeader("Subscription-State");
		if (subscriptionState != null && subscriptionState.trim().toLowerCase().startsWith("terminated")) {
			return true;
		}
		return sipfragStatus(notify) >= 200;
	}

	/// The status code of a `message/sipfrag` body's status line (`SIP/2.0 200 OK`), or 0 if the
	/// message carries no such body.
	private static int sipfragStatus(SipServletMessage message) {
		try {
			if (!MESSAGE_SIPFRAG.equalsIgnoreCase(message.getContentType())) {
				return 0;
			}
			Object content = message.getContent();
			String body = (content instanceof byte[]) ? new String((byte[]) content, StandardCharsets.UTF_8)
					: String.valueOf(content);
			String[] statusLine = body.trim().split("\\s+", 3);
			if (statusLine.length >= 2 && statusLine[0].startsWith("SIP/")) {
				return Integer.parseInt(statusLine[1]);
			}
		} catch (Exception e) {
			// not a status line: no final status
		}
		return 0;
	}

}
