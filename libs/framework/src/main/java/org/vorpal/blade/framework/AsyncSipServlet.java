package org.vorpal.blade.framework;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.logging.Level;

import javax.servlet.ServletConfig;
import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.servlet.ServletException;
import javax.servlet.sip.Address;
import javax.servlet.sip.Parameterable;
import javax.servlet.sip.ServletParseException;
import javax.servlet.sip.ServletTimer;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipApplicationSessionEvent;
import javax.servlet.sip.SipApplicationSessionListener;
import javax.servlet.sip.SipErrorEvent;
import javax.servlet.sip.SipErrorListener;
import javax.servlet.sip.SipFactory;
import javax.servlet.sip.SipServlet;
import javax.servlet.sip.SipServletContextEvent;
import javax.servlet.sip.SipServletListener;
import javax.servlet.sip.SipServletMessage;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;
import javax.servlet.sip.SipSession.State;
import javax.servlet.sip.SipSessionsUtil;
import javax.servlet.sip.SipURI;
import javax.servlet.sip.TimerListener;
import javax.servlet.sip.TimerService;
import javax.servlet.sip.UAMode;
import javax.servlet.sip.URI;

import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.v3.events.AnalyticsEvent;
import org.vorpal.blade.framework.v3.events.EventBus;
import org.vorpal.blade.framework.v3.events.EventBusSettings;
import org.vorpal.blade.framework.v3.events.EventPublisher;
import org.vorpal.blade.framework.v3.metrics.Counter;
import org.vorpal.blade.framework.v3.net.CallOrigin;
import org.vorpal.blade.framework.v3.net.Legs;
import org.vorpal.blade.framework.v3.net.DroppedCalls;
import org.vorpal.blade.framework.v3.diagnostics.FlightRecorder;
import org.vorpal.blade.framework.v3.deploy.ApplicationKey;
import org.vorpal.blade.framework.v3.metrics.Histogram;
import org.vorpal.blade.framework.v3.metrics.MetricsRegistry;
import org.vorpal.blade.framework.v3.b2bua.Terminate;
import org.vorpal.blade.framework.v3.CallflowAckBye;
import org.vorpal.blade.framework.v3.CallflowCallConnectedError;
import org.vorpal.blade.framework.Callflow.GlareState;
import org.vorpal.blade.framework.v2.config.AttributeSelector;
import org.vorpal.blade.framework.v2.config.AttributeSelector.DialogType;
import org.vorpal.blade.framework.v2.config.AttributesKey;
import org.vorpal.blade.framework.v2.config.SessionParameters;
import org.vorpal.blade.framework.v2.keepalive.KeepAlive;
import org.vorpal.blade.framework.v2.keepalive.KeepAliveExpiry;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v2.logging.LogManager;
import org.vorpal.blade.framework.v2.logging.Logger;
import org.vorpal.blade.framework.v2.logging.Logger.Direction;

/// Abstract SIP servlet implementing the BLADE asynchronous APIs with lambda expression support
/// 
/// This servlet provides core functionality for asynchronous SIP message processing, including:
/// - Lambda-based callback handling for SIP requests and responses
/// - Glare detection and message queuing for UDP transport reliability
/// - Session linking and management for B2BUA applications
/// - Analytics integration and configuration support
/// - Session parameter extraction using configurable attribute selectors
/// - Error recovery and graceful call termination
/// 
/// ## Usage
/// 
/// Extend this class to create specialized SIP servlet implementations:
/// 
/// ```java
/// public class MyServlet extends AsyncSipServlet {
///     protected Callflow chooseCallflow(SipServletRequest request) {
///         return new MyCallflow();
///     }
/// }
/// ```
/// 
/// See [B2buaServlet][org.vorpal.blade.framework.v2.b2bua.B2buaServlet] for a complete implementation example.
/// 
/// ## Key Features
/// 
/// - **Asynchronous Processing**: Uses [Callback] lambdas for non-blocking message handling
/// - **Glare Prevention**: Queues conflicting requests to prevent 491 responses
/// - **Session Management**: Automatic session linking and attribute extraction
/// - **Analytics Integration**: Optional JMS-based event publishing
/// - **Error Recovery**: Automatic upstream error notification and downstream termination
/// 
/// @author Jeff McDonald
public abstract class AsyncSipServlet extends SipServlet
		implements SipServletListener, ServletContextListener, TimerListener, SipApplicationSessionListener,
		SipErrorListener {

	private static final long serialVersionUID = 1L;

	/// Initial SIP servlet context event, preserved for cleanup operations
	protected static SipServletContextEvent initialSipServletContextEvent;

	/// Global SIP logger instance for message and event logging
	protected static Logger sipLogger;

	/// SIP factory for creating SIP messages, addresses, and URIs
	protected static SipFactory sipFactory;

	/// SIP sessions utility for looking up application sessions by key
	protected static SipSessionsUtil sipUtil;

	/// SIP methods broken out by [#sipRequests]. Anything else is counted under
	/// `(other)` — the label space is declared rather than discovered, because
	/// an unbounded one is what turns in-process metrics into an outage.
	private static final List<String> SIP_METHODS = Arrays.asList("INVITE", "ACK", "BYE", "CANCEL", "OPTIONS",
			"REGISTER", "PRACK", "SUBSCRIBE", "NOTIFY", "PUBLISH", "INFO", "REFER", "MESSAGE", "UPDATE");

	/// Response classes broken out by [#sipResponses].
	private static final List<String> STATUS_CLASSES = Arrays.asList("1xx", "2xx", "3xx", "4xx", "5xx", "6xx");

	/// Inbound requests by method. Null until [#servletInitialized] declares it,
	/// or if the metrics registry was unavailable — every use is null-guarded so
	/// a missing registry costs a null check, not a call.
	private transient Counter sipRequests;

	/// Inbound responses by status class.
	private transient Counter sipResponses;

	/// Messages whose handling threw, already resolved to its cell.
	private transient Counter.Series sipErrors;

	/// How long this app's handler took per message. The signal that degrades
	/// first under load, and the reason [#service] is timed at all.
	private transient Histogram sipServiceTime;

	/// Timer service for creating and managing servlet timers
	protected static TimerService timerService;

	/// Session attribute key for INVITE response callbacks
	private static final String RESPONSE_CALLBACK_INVITE = "RESPONSE_CALLBACK_INVITE";

	/// Session attribute key for glare request queue
	protected static final String GLARE_QUEUE = "GLARE_QUEUE";

	/// Most in-dialog requests held while waiting for an ACK; beyond it they are
	/// answered 491.
	static final int MAX_GLARE_QUEUE = 4;

	/// Request attribute marking a request replayed from the glare queue, so it is handled rather
	/// than parked again behind the requests still waiting.
	private static final String GLARE_REPLAY = "GLARE_REPLAY";

	/// This application's servlet, which replays parked requests through [#doRequest] when a
	/// [Callflow] answer releases a dialog. Set once the servlet is initialized, per application,
	/// like the logger and factory [Callflow] holds.
	static AsyncSipServlet replayer;

	/// Session attribute key for linked session references
	private static final String LINKED_SESSION = "LINKED_SESSION";

	/// Application session attribute key for hash key storage
	private static final String HASHKEY = "HASHKEY";

	/// Application session attribute key for hash collision detection
	private static final String HASHKEY_COLLISION = "HASHKEY_COLLISION";

	/// Application session attribute key for the per-call 3xx auto-follow counter
	protected static final String AUTO_REDIRECT_COUNT = "AUTO_REDIRECT_COUNT";

	/// Maximum number of 3xx redirects the framework will auto-follow on a single
	/// AppSession before giving up and delivering the redirect response to the
	/// developer's callback. Bounds chained or looped redirects.
	private static final int MAX_AUTO_REDIRECTS = 5;

	/// SIP CANCEL method constant
	private static final String CANCEL = "CANCEL";

	/// SIP INVITE method constant
	private static final String INVITE = "INVITE";

	/// SIP BYE method constant
	private static final String BYE = "BYE";

	/// SIP ACK method constant
	private static final String ACK = "ACK";

	/// SIP REFER method constant
	private static final String REFER = "REFER";

	/// SIP method name constant for PRACK (RFC 3262), which acknowledges a reliable provisional.
	private static final String PRACK = "PRACK";

	/// SIP NOTIFY method constant
	private static final String NOTIFY = "NOTIFY";

	/// Configuration for session attribute extraction and indexing
	protected static SessionParameters sessionParameters;

	/// Called when the SipServlet has been created and initialized
	///
	/// Implement this method to perform application-specific initialization tasks
	/// such as loading configuration, setting up resources, or registering
	/// services.
	///
	/// @param event the SIP servlet context event containing initialization
	/// information
	/// @throws ServletException if servlet initialization fails
	/// @throws IOException if an I/O error occurs during initialization
	protected abstract void servletCreated(SipServletContextEvent event) throws ServletException, IOException;

	/// Called when the SipServlet is being destroyed
	///
	/// Implement this method to perform cleanup tasks such as releasing resources,
	/// closing connections, or persisting state before servlet shutdown.
	///
	/// @param event the SIP servlet context event containing destruction
	/// information
	/// @throws ServletException if servlet destruction fails
	/// @throws IOException if an I/O error occurs during destruction
	protected abstract void servletDestroyed(SipServletContextEvent event) throws ServletException, IOException;

	/// Selects the appropriate callflow for processing incoming SIP requests
	///
	/// Implement this method to choose different [Callflow] objects based on
	/// request
	/// characteristics such as method, headers, or routing logic. This method is
	/// only
	/// called for requests that don't already have an associated callflow.
	///
	/// @param request the incoming SIP request requiring callflow assignment
	/// @return the selected [Callflow] instance, or null to send a 501 Not
	/// Implemented response
	/// @throws ServletException if callflow selection fails
	/// @throws IOException if an I/O error occurs during selection
	protected abstract Callflow chooseCallflow(SipServletRequest request) throws ServletException, IOException;

	/// What [ApplicationKey#install] did in [#init], logged once the logger exists.
	private static ApplicationKey.Outcome applicationKey;

	/// Installs the servlet's `@SipApplicationKey` method when the container's
	/// annotation scan is switched off; see [ApplicationKey].
	///
	/// Here rather than in [#servletInitialized]: the container runs `init` for a
	/// load-on-startup servlet before it tells the application router the
	/// application exists, and calls the servlet listeners only after.
	@Override
	public void init(ServletConfig config) throws ServletException {
		super.init(config);
		applicationKey = ApplicationKey.install(config.getServletContext(), getClass());
	}

	/// Initializes the servlet when the SIP container starts
	///
	/// This method sets up the SIP factory, session utilities, timer service, and
	/// logger.
	/// It also invokes the abstract servletCreated method for application-specific
	/// initialization,
	/// configures analytics if enabled, and logs system configuration parameters.
	///
	/// @param event the SIP servlet context event containing initialization
	/// information
	@Override
	public void servletInitialized(SipServletContextEvent event) {
		initialSipServletContextEvent = event;
		replayer = this;
		sipFactory = (SipFactory) event.getServletContext().getAttribute("javax.servlet.sip.SipFactory");
		sipUtil = (SipSessionsUtil) event.getServletContext().getAttribute("javax.servlet.sip.SipSessionsUtil");
		timerService = (TimerService) event.getServletContext().getAttribute("javax.servlet.sip.TimerService");

		Callflow.setSipFactory(sipFactory);
		Callflow.setSipUtil(sipUtil);
		Callflow.setTimerService(timerService);

		try {
			sipLogger = LogManager.getLogger(event);
			// Push the freshly-created logger into Callflow now. SettingsManager.build
			// repeats this during servletCreated, but anything that logs before the
			// app builds its SettingsManager needs it already set. (This call used to
			// happen before the LogManager.getLogger assignment above — passing the
			// previous, possibly null, logger.)
			Callflow.setLogger(sipLogger);

			initializeMetrics(event);

			Package pkg = AsyncSipServlet.class.getPackage();
			String title = pkg.getSpecificationTitle();
			String version = pkg.getImplementationVersion();
			String application = event.getServletContext().getServletContextName();

			if (title != null) {
				sipLogger.info(application + " compiled using " + title + " version " + version);
			}

			switch (applicationKey == null ? ApplicationKey.Outcome.NONE : applicationKey) {
			case INSTALLED:
				sipLogger.info(application + " @SipApplicationKey installed without the annotation scan");
				break;
			case UNREACHABLE:
				sipLogger.severe(application + " @SipApplicationKey not reachable on the container; with the annotation scan off, every request gets a new application session");
				break;
			default:
				break;
			}

			servletCreated(event);

			// AFTER servletCreated, not before. This is where the application
			// builds its SettingsManager, and that is the only place `events` and
			// `analytics` are hoisted out of its Configuration — so running this
			// earlier read nulls, returned early, and left every app without a
			// publisher. EventBus.publish is a deliberate no-op when none is
			// registered, so nothing said a word.
			initializeEventBus();

			// Note: servletCreated used to be invoked a SECOND time here when
			// getAnalytics() returned null — a double-init for every app without
			// analytics configured. Removed; it now runs exactly once (above).
			Analytics analytics = SettingsManager.getAnalytics();
			if (analytics != null) {

				logSystemConfiguration(event);

				if (publishing()) {
					// Before the load balancer sends any SIP to this node, so the
					// fact is on the bus ahead of any session that references it.
					Analytics.applicationStart();
				}

				AnalyticsEvent servletCreated = SettingsManager.createEvent("start", event);
				if (servletCreated != null) {
					start(servletCreated);
					SettingsManager.sendEvent(servletCreated, event);
				}

			}

		} catch (Exception ex1) {
			sipLogger.severe("AsyncSipServlet.servletInitialized - caught Exception #ex1");
			sipLogger.severe(ex1);
			sipLogger.getParent().severe(event.getServletContext().getServletContextName() + " " + ex1.getMessage());
		}

	}

	/// Dump the servlet init params, context attributes, environment variables
	/// and system properties — the values that can be logged through
	/// 'analytics' — at the configuration logging level. No-op unless that
	/// level is loggable.
	private static void logSystemConfiguration(SipServletContextEvent event) {

		if (sipLogger.isLoggable(sipLogger.getConfigurationLoggingLevel())) {

			sipLogger.log(sipLogger.getConfigurationLoggingLevel(),
					"These are the system properties that can be logged through 'analytics':");

			String key, value;
			Iterator<String> itr = event.getServletContext().getInitParameterNames().asIterator();
			while (itr.hasNext()) {
				key = itr.next();
				value = event.getServletContext().getInitParameter(key);
				sipLogger.log(sipLogger.getConfigurationLoggingLevel(),
						"AsyncSipServlet.servletInitialized - init\t" + key + "=" + value);
			}

			itr = event.getServletContext().getAttributeNames().asIterator();
			while (itr.hasNext()) {
				key = itr.next();
				value = event.getServletContext().getAttribute(key).toString();
				sipLogger.log(sipLogger.getConfigurationLoggingLevel(),
						"AsyncSipServlet.servletInitialized - attr\t" + key + "=" + value);
			}

			for (Entry<String, String> entry : System.getenv().entrySet()) {
				sipLogger.log(sipLogger.getConfigurationLoggingLevel(),
						"AsyncSipServlet.servletInitialized - env\t" + entry.getKey() + "=" + entry.getValue());
			}

			for (Entry<Object, Object> entry : System.getProperties().entrySet()) {
				sipLogger.log(sipLogger.getConfigurationLoggingLevel(),
						"AsyncSipServlet.servletInitialized - props\t" + entry.getKey().toString() + "="
								+ entry.getValue().toString());
			}

		}
	}

	/// Declares this app's built-in SIP metrics, so every BLADE application gets
	/// them without writing a line of code.
	///
	/// Called from [#servletInitialized]. Never fatal: an app that cannot count
	/// must still answer calls, so a failure here is logged and dropped and the
	/// null-guards in [#service] take over.
	private void initializeMetrics(SipServletContextEvent event) {
		try {
			MetricsRegistry metrics = MetricsRegistry.from(event.getServletContext());
			if (metrics == null) {
				return;
			}
			sipRequests = metrics.counter("sip.requests", "Inbound SIP requests, by method", "method", SIP_METHODS);
			sipResponses = metrics.counter("sip.responses", "Inbound SIP responses, by status class", "class",
					STATUS_CLASSES);
			sipErrors = metrics.counter("sip.errors", "Messages whose handling threw").series();
			sipServiceTime = metrics.histogram("sip.service.time", "Handler time per SIP message, milliseconds");
		} catch (Throwable t) {
			if (sipLogger != null) {
				sipLogger.warning("AsyncSipServlet.initializeMetrics - SIP metrics unavailable: " + t);
			}
		}
	}

	/// Gives this application its own connection to the event bus, so
	/// [org.vorpal.blade.framework.v3.events.EventBus#publish] actually
	/// publishes something.
	///
	/// **Why every app needs its own.** The framework jar ships *inside* each
	/// WAR — `libs/shared` carries third-party jars only — so `EventBus`'s
	/// publisher registry is per-WAR static state. The publisher that
	/// `services/events` installs is invisible to every other application. Until
	/// this ran, a SIP app calling `EventBus.publish` reached
	/// `publisherFor(...) == null` and returned **silently**: the same
	/// looks-like-no-events-yet failure the catalog was built to abolish,
	/// reappearing one layer down.
	///
	/// Decided by the `"events"` config block ([EventBus#reconcile]): unset
	/// publishes when the bus is provisioned and stays silent when it is not.
	/// Never fatal: a bus that cannot be reached must not stop an application
	/// from answering calls.
	private void initializeEventBus() {
		EventBusSettings settings = SettingsManager.getEventBus();
		if (settings == null) {
			// `SettingsManager.build` always leaves a non-null EventBusSettings,
			// defaults included — so null here does not mean "not configured", it
			// means this ran before the application built its SettingsManager.
			// Say so. Returning quietly is how this went unnoticed the first time.
			sipLogger.warning("AsyncSipServlet.initializeEventBus - no settings yet; this must run after "
					+ "servletCreated. Nothing this application publishes will reach the bus.");
			return;
		}
		// Meter the bus before reconciling. The settings load inside
		// servletCreated has usually built the publisher already, so the
		// meters go onto the publishers that exist and onto any a later
		// config reload builds (EventBus.setPublisherMeters).
		meterEventBus();

		Analytics analytics = SettingsManager.getAnalytics();
		EventBus.reconcile(settings, analytics != null && Boolean.TRUE.equals(analytics.isEnabled()));
	}

	/// Counts this app's bus publishes in its metrics registry, beside the SIP
	/// counters.
	///
	/// The failure count is the one worth watching: a failed send is a **dropped
	/// event** — the shared destination quota filling behind a stalled subscriber
	/// looks exactly like this — and `Analytics` deliberately swallows the
	/// exception so call processing survives, which used to make the drop
	/// invisible. Never fatal, same as [#initializeMetrics]: an app that cannot
	/// count must still publish.
	///
	/// Handed to the bus rather than to one publisher, so a publisher rebuilt
	/// by a later config reload is counted too. Metering the instance directly
	/// counted only the publisher that happened to exist at startup.
	/// A send is well under a millisecond while the broker keeps up, so the
	/// buckets start at 1 ms, not the default 10.
	static final long[] PUBLISH_BOUNDS_MS = { 1, 2, 5, 10, 25, 50, 100, 250, 1000, 5000 };

	private void meterEventBus() {
		try {
			MetricsRegistry metrics = MetricsRegistry.from(getServletContext());
			if (metrics == null) {
				return;
			}
			EventBus.setPublisherMeters(
					metrics.counter("events.published", "CloudEvents successfully handed to the bus").series(),
					metrics.counter("events.publish.failures",
							"Sends the bus refused — broker down or destination quota full. Each one is a dropped event.")
							.series());
			EventBus.setPublishTimer(metrics.histogram("events.publish.time",
					"How long each send to the bus held the publishing thread, in milliseconds.", PUBLISH_BOUNDS_MS));
		} catch (Throwable t) {
			if (sipLogger != null) {
				sipLogger.warning("AsyncSipServlet.meterEventBus - publish counters unavailable: " + t);
			}
		}
	}

	/// Counts and times every SIP message this application handles, then
	/// delegates.
	///
	/// **Why here.** `service` is the one funnel both handler generations pass
	/// through: `v3.AsyncSipServlet` overrides `doRequest`/`doResponse` outright
	/// and does not call `super`, so instrumenting those would miss every v3 app.
	/// One override here covers all of them.
	///
	/// **What it costs.** A null check, one hash lookup on a string already in
	/// hand, a [java.util.concurrent.atomic.LongAdder] increment, and two
	/// `nanoTime` reads. No allocation, no locks, no string building. At 1000 CPS
	/// that is a rounding error against parsing and dispatching the message
	/// itself — but it is on the call path of every BLADE app, so it is written
	/// to be measured rather than assumed: run the Test Console against a build
	/// with and without it.
	@Override
	public void service(javax.servlet.ServletRequest request, javax.servlet.ServletResponse response)
			throws ServletException, IOException {

		final Histogram timer = sipServiceTime;
		final long startNanos = (timer == null) ? 0L : System.nanoTime();

		try {
			if (request instanceof SipServletRequest) {
				Counter counter = sipRequests;
				if (counter != null) {
					counter.increment(((SipServletRequest) request).getMethod());
				}
			} else if (response instanceof SipServletResponse) {
				Counter counter = sipResponses;
				if (counter != null) {
					counter.increment(statusClassOf(((SipServletResponse) response).getStatus()));
				}
			}

			super.service(request, response);

		} catch (ServletException | IOException | RuntimeException e) {
			Counter.Series errors = sipErrors;
			if (errors != null) {
				errors.increment();
			}
			throw e;
		} finally {
			if (timer != null) {
				timer.record((System.nanoTime() - startNanos) / 1000000L);
			}
		}
	}

	/// `180` becomes `1xx`. Anything outside 100–699 is left for the counter's
	/// `(other)` bucket.
	private static String statusClassOf(int status) {
		int family = status / 100;
		return (family >= 1 && family <= 6) ? STATUS_CLASSES.get(family - 1) : null;
	}

	/// Customizes the analytics start event before it is published
	///
	/// Override this method to add application-specific data to the analytics
	/// event that is sent when the servlet starts. The event will be automatically
	/// published after this method returns.
	///
	/// @param event the analytics start event to customize
	public void start(AnalyticsEvent event) {
		// override by user
	}

	/// Customizes the analytics stop event before it is published
	///
	/// Override this method to add application-specific data to the analytics
	/// event that is sent when the servlet stops. The event will be automatically
	/// published after this method returns.
	///
	/// @param event the analytics stop event to customize
	public void stop(AnalyticsEvent event) {
		// override by user
	}

	/// Handles SIP request events that fall outside the scope of defined callflows
	///
	/// Override this method to process requests that don't match any registered
	/// callflow or callback. This is useful for handling OPTIONS pings, MESSAGE
	/// requests, or other out-of-dialog messages.
	///
	/// @param request the SIP request to handle
	/// @throws ServletException if request processing fails
	/// @throws IOException if an I/O error occurs
	public void requestEvent(SipServletRequest request) throws ServletException, IOException {
		// override this method
	}

	/// Handles SIP response events that fall outside the scope of defined callflows
	///
	/// Override this method to process responses that don't match any registered
	/// callflow or callback. This is useful for handling responses to OPTIONS
	/// requests or other out-of-dialog responses.
	///
	/// @param response the SIP response to handle
	/// @throws ServletException if response processing fails
	/// @throws IOException if an I/O error occurs
	public void responseEvent(SipServletResponse response) throws ServletException, IOException {
		// override this method
	}

	/// Handles servlet context initialization
	///
	/// This implementation is empty by default. Override in subclasses if needed.
	///
	/// @param sce the servlet context event
	@Override
	public void contextInitialized(ServletContextEvent sce) {
		// do nothing;
	}

	/// Handles servlet context destruction and cleanup
	///
	/// Invokes the servletDestroyed method for application-specific cleanup
	/// and shuts down analytics publisher if configured.
	///
	/// @param sce the servlet context event
	@Override
	public void contextDestroyed(ServletContextEvent sce) {
		try {

			servletDestroyed(initialSipServletContextEvent);

			// The stop event, published before the bus connection closes under it.
			// This was previously commented out with a FIXME: `sendEvent` took a
			// SipServletContextEvent and looked the event up by a ServletContext
			// attribute that `createEvent` deliberately never set, so it could
			// only ever have been a no-op. It now takes the event directly.
			AnalyticsEvent servletStopped = SettingsManager.createEvent("stop", initialSipServletContextEvent);
			if (servletStopped != null) {
				stop(servletStopped);
				SettingsManager.sendEvent(servletStopped, initialSipServletContextEvent);
			}

			if (publishing()) {
				Analytics.applicationStop();
			}

			// Close this app's bus connection, last: everything above still needs
			// to publish. Per-WAR static state, so this only tears down what this
			// application registered.
			EventBus.unregisterAll();

			// The recording pools' threads are this application's: left running, they keep its
			// undeployed copy loaded. Queued commits still finish first.
			org.vorpal.blade.framework.v3.media.ConversationRecording.shutdown();

		} catch (Exception ex1) {
			sipLogger.warning("AsyncSipServlet.contextDestroyed - Exception #ex1");
			sipLogger.severe(ex1);
			sipLogger.getParent().severe(
					initialSipServletContextEvent.getServletContext().getServletContextName() + " " + ex1.getMessage());
		}
	}

	/// Called beside every sequence-diagram arrow in [#doRequest], [#doResponse] and [#sendResponse]:
	/// the places where the message, its direction and the code handling it are all in scope, under
	/// the application-session lock. Does nothing here. The v3 servlet overrides it to record the call
	/// trace; an application that never arms tracing pays one call to an empty method per arrow.
	///
	/// This hook is why there is one copy of the request and response handling. The v3 servlet used
	/// to copy all three methods only to add these calls, and the copies drifted: a hardening fix to
	/// the glare queue landed here and never reached v3.
	///
	/// @param direction  whether the message was received or sent
	/// @param request    the request, or null for a response
	/// @param response   the response, or null for a request
	/// @param handler    what handles it: a callflow, a callback, or a class name as a String
	/// @param methodHint the handler's method, when the handler does not name one
	protected void traced(Direction direction, SipServletRequest request, SipServletResponse response,
			Object handler, String methodHint) {
	}

	/// Called with each request inside a dialog once the glare and transfer
	/// guards have let it through, before its callback or callflow runs. Does
	/// nothing here; the v3 servlet runs the CRUD `receive` rules, which must
	/// not see a request that is then answered 491 and dropped.
	///
	/// @param request the request inside a dialog
	protected void inDialogRequest(SipServletRequest request) {
	}

	/// Called with each initial request just before [#chooseCallflow], under the
	/// application-session lock. Does nothing here. The v3 servlet overrides it
	/// to run the application's CRUD pipeline, which must finish before the
	/// callflow sends anything.
	///
	/// @param request the initial request
	/// @return true when it answered the request itself (a CRUD rule refused
	///         the call); then no callflow runs
	protected boolean initialRequest(SipServletRequest request) {
		return false;
	}


	/// Processes incoming SIP requests with glare detection and callback handling
	///
	/// This method handles initial INVITE session setup, glare detection and
	/// queuing,
	/// callback invocation for expected requests, callflow selection and
	/// processing,
	/// session attribute extraction based on configured selectors, and proxy
	/// request logging.
	///
	/// @param request the incoming SIP request
	/// @throws ServletException if a servlet error occurs during processing
	/// @throws IOException if an I/O error occurs during processing
	@SuppressWarnings("unchecked")
	@Override
	protected void doRequest(SipServletRequest request) throws ServletException, IOException {

		if (request == null) {
			return; // nothing to do
		}

		try {
			SipSession sipSession = request.getSession();

// UDP makes queuing necessary, sigh!			
			LinkedList<SipServletRequest> glareQueue = (LinkedList<SipServletRequest>) sipSession
					.getAttribute(GLARE_QUEUE);
			if (glareQueue == null) {
				glareQueue = new LinkedList<>();
			}

			SipApplicationSession appSession = request.getApplicationSession();
			String method = request.getMethod();
			SipSession linkedSession = Callflow.getLinkedSession(request.getSession());

			// get the Vorpal ID first thing (skip short-lived, fire-and-forget methods)
			if (request.isInitial()) {
				switch (method) {
				case "OPTIONS":
				case "INFO":
				case "MESSAGE":
					break;
				default:
					String indexKey = Callflow.getVorpalSessionId(request);
					if (indexKey != null) {
						appSession.addIndexKey(indexKey);
					}
					// Every application that handles a call opens its session here,
					// proxies and media anchors as much as a B2BUA; see
					// Analytics.SESSION_STATE for how it is closed.
					if (INVITE.equals(method)) {
						Analytics.sessionStart(request);
						CallOrigin.publish(appSession);
					}
					break;
				}
			}

			// Log useful variables for debugging purposes
			logRequestDiagnostics(request, sipSession, linkedSession);

			// Check for GLARE
			switch (method) {
			case BYE:
				// The BYE ends the dialog, so a request parked ahead of the ACK is answered 487 now
				// rather than replayed to the application after the call is gone (Callflow.rejectGlareQueue).
				Callflow.rejectGlareQueue(sipSession);
				Callflow.setGlareState(sipSession, GlareState.ALLOW);
				break;
			case CANCEL:
			case ACK:
				Callflow.setGlareState(sipSession, GlareState.ALLOW);
				break;
			case REFER:
				// One transfer at a time per dialog. A second REFER is refused while the first is
				// still open (PROTECT) or its transfer has not finished (see Callflow.isReferPending).
				// Back-to-back REFERs without waiting are what this guard exists for.
				if (Callflow.getGlareState(sipSession) == GlareState.PROTECT || Callflow.isReferPending(sipSession)) {
					sipLogger.warning(request, "AsyncSipServlet.doRequest - transfer in progress, sending 491 response");
					sendResponse(request.createResponse(491));
					return; // -- RETURN, STOP PROCESSING
				}
				Callflow.setGlareState(sipSession, GlareState.PROTECT);
				Callflow.setReferPending(sipSession, true);
				break;
			case NOTIFY:
				// A NOTIFY reports on a subscription, a usage of the dialog separate from its INVITEs,
				// and the first one after a REFER can overtake the 202 (RFC 3515 section 2.4.4: the
				// agent that issued the REFER "MUST be prepared to receive a NOTIFY before the REFER
				// transaction completes"). So it is never refused, and it leaves the glare state as it
				// is. The final one ends the transfer.
				if (Callflow.endsRefer(request)) {
					Callflow.setReferPending(sipSession, false);
				}
				break;
			case PRACK:
				// A PRACK acknowledges a reliable provisional response inside an INVITE transaction
				// that is still open (RFC 3262), so it always arrives while this dialog is protected.
				// Answering it 491 would leave the provisional unacknowledged and stall the call.
				// It neither opens nor closes protection: the state is left as it is.
				break;
			default:
				// Only an INVITE or UPDATE waits for protection or opens it (Callflow.carriesOffer).
				// Anything else, an INFO for instance, passes a protected dialog and leaves its state
				// alone. It is still parked between our 2xx and the ACK, and behind anything already
				// parked, so requests reach the application in the order they arrived.
				boolean offer = Callflow.carriesOffer(method);
				switch (Callflow.getGlareState(sipSession)) {
				case PROTECT:
					if (!offer) {
						if (!glareQueue.isEmpty() && !Boolean.TRUE.equals(request.getAttribute(GLARE_REPLAY))) {
							if (glareQueue.size() >= MAX_GLARE_QUEUE) {
								sipLogger.warning(request, "AsyncSipServlet.doRequest - glare queue full ("
										+ MAX_GLARE_QUEUE + "), sending 491 response");
								sendResponse(request.createResponse(491));
								return; // -- RETURN, STOP PROCESSING
							}
							glareQueue.add(request);
							sipSession.setAttribute(GLARE_QUEUE, glareQueue);
							return; // -- RETURN, STOP PROCESSING; replayed once the dialog clears
						}
						break;
					}
					sipLogger.warning(request, "AsyncSipServlet.doRequest - glare, sending 491 response");
					sendResponse(request.createResponse(491));
					return; // -- RETURN, STOP PROCESSING
				case QUEUE:
					// The queue waits for the far end's ACK, which a caller can withhold
					// while sending request after request; each would be kept and
					// replicated for the life of the session. A handful covers any real
					// overlap; past that, answer 491 as for PROTECT.
					if (glareQueue.size() >= MAX_GLARE_QUEUE) {
						sipLogger.warning(request, "AsyncSipServlet.doRequest - glare queue full ("
								+ MAX_GLARE_QUEUE + "), sending 491 response");
						sendResponse(request.createResponse(491));
						return; // -- RETURN, STOP PROCESSING
					}
					sipLogger.warning(request, "AsyncSipServlet.doRequest - glare, adding to queue");
					glareQueue.add(request);
					sipSession.setAttribute(GLARE_QUEUE, glareQueue);
					return; // -- RETURN, STOP PROCESSING
				default:
					// Requests parked earlier go first: one that arrives while they wait is parked
					// behind them, and the oldest is replayed now.
					if (!glareQueue.isEmpty() && !Boolean.TRUE.equals(request.getAttribute(GLARE_REPLAY))) {
						if (glareQueue.size() >= MAX_GLARE_QUEUE) {
							sipLogger.warning(request, "AsyncSipServlet.doRequest - glare queue full ("
									+ MAX_GLARE_QUEUE + "), sending 491 response");
							sendResponse(request.createResponse(491));
							return; // -- RETURN, STOP PROCESSING
						}
						glareQueue.add(request);
						sipSession.setAttribute(GLARE_QUEUE, glareQueue);
						drainGlareQueue(sipSession);
						return; // -- RETURN, STOP PROCESSING
					}
					if (offer) {
						Callflow.setGlareState(sipSession, GlareState.PROTECT);
					}
				}
			}

			if (method.equals(INVITE) && request.isInitial()) {
				saveCallerInfo(request, sipSession);
			}

			// Past the glare and transfer guards: the request will be handled.
			if (!request.isInitial()) {
				inDialogRequest(request);
			}

			// ignore reINVITEs, INFO messages, etc if this is a proxy request
			if (!isProxy(request)) {

				try {
					Callback<SipServletRequest> requestLambda = Callflow.pullCallback(request);
					if (requestLambda != null) {

						Callflow.getLogger().superArrow(Direction.RECEIVE, request, null,
								requestLambda.getClass().getSimpleName());
						traced(Direction.RECEIVE, request, null, requestLambda, "received");

						requestLambda.accept(request);

					} else {

						// initialRequest may answer the request itself (a CRUD rule
						// refused the call): then nothing else handles it.
						if (request.isInitial() && initialRequest(request)) {
							return;
						}

						Callflow callflow = chooseCallflow(request);

						if (callflow == null) {

							Callflow.getLogger().superArrow(Direction.RECEIVE, request, null, "null");
							traced(Direction.RECEIVE, request, null, this.getClass().getName(), "received");
							if (!method.equals(ACK)) {
								SipServletResponse response = request.createResponse(501);
								Callflow.getLogger().superArrow(Direction.SEND, null, response, "null");
								traced(Direction.SEND, null, response, this.getClass().getName(), "doRequest");
								Callflow.getLogger().warning(
										"AsyncSipServlet.doRequest - No registered callflow for request method "
												+ method
												+ ", consider overriding the 'chooseCallflow' method in your SipServlet class.");
								response.send();
							}

						} else {
							sipLogger.superArrow(Direction.RECEIVE, request, null, callflow.getClass().getSimpleName());
							traced(Direction.RECEIVE, request, null, callflow, "process");

							// Apply session.expiration (default 60 min) on inbound initial
							// requests too. Callflow.sendRequest covers B2BUA/UAC dialogs
							// (idempotent — highest value wins), but a pure-UAS app that
							// answers locally never sends an initial request, and its SAS
							// would otherwise sit at the container default and expire under
							// the peer's eventual BYE. Not applied on the proxy branch.
							Callflow.applySessionExpiration(request, appSession);

							// create any index keys defined by selectors in the config file
							if (request.isInitial() && Callflow.getSessionParameters() != null) {
								applyOriginSelectors(request, appSession, sipSession);
							}

							logCallflowDispatch(request, callflow, sipSession, appSession);

							try {
								callflow.process(request);
							} catch (Exception ex2) {
								sipLogger.warning(request, "AsyncSipServlet.doRequest - Exception #ex2");
								throw new ServletException(ex2);
							}

							if (linkedSession != null && request.isInitial()
									&& Callflow.getSessionParameters() != null) {
								applyDestinationSelectors(request, sipSession, linkedSession);
							}

						}
					}

				} catch (Exception ex3) {
					recoverFromRequestError(request, ex3);
				}

			} else { // isProxy, for logging purposes only
				boolean diagramLeft = true;
				Callflow.getLogger().superArrow(Direction.RECEIVE, diagramLeft, request, null, "proxy", null);
				traced(Direction.RECEIVE, request, null, "proxy", "received");
				Callflow.getLogger().superArrow(Direction.SEND, !diagramLeft, request, null, "proxy", null);
				traced(Direction.SEND, request, null, "proxy", "send");
			}

			// Replay a request parked during glare — but only now that the dialog is clear
			// (ALLOW). Replaying while still PROTECT, as this used to unconditionally, just
			// re-glares the parked request straight into a 491. drainGlareQueue replays one
			// and recurses through doRequest, so a parked INVITE that flips the dialog back to
			// PROTECT stops the drain, and its own completion resumes it: parked requests
			// replay in order, one transaction at a time.
			drainGlareQueue(sipSession);

		} catch (Exception ex6) { // this should never happen, but if it does...
			if (sipLogger != null) {
				sipLogger.warning("AsyncSipServlet.doRequest - Exception #ex6");
				sipLogger.severe(request, ex6);
				sipLogger.getParent().severe(ex6.getClass().getName() + " " + ex6.getMessage());
			} else {
				ex6.printStackTrace();
			}
		}

	}

	/// Replay what is parked on a dialog that a [Callflow] answer has just released. A B2BUA answers
	/// a relayed request from the far leg's callback, after [#doRequest] has returned, so neither of
	/// the servlet's own drain points sees that release.
	static void replayParked(SipSession sipSession) throws ServletException, IOException {
		if (replayer != null) {
			replayer.drainGlareQueue(sipSession);
		}
	}

	/// Replay the oldest request parked by glare, but only while the dialog is clear (ALLOW).
	///
	/// Called at every point the glare state returns to ALLOW: the tail of [#doRequest] (after an
	/// inbound ACK or CANCEL, or an answered in-dialog request) and after a final response clears
	/// glare in [#doResponse]. It removes one request and re-enters [#doRequest]; if that request is
	/// an INVITE it flips the dialog back to PROTECT, which ends the drain until that transaction
	/// finishes and clears glare again. So parked requests replay in FIFO order, one transaction at a
	/// time, and never into a PROTECT dialog (which would 491 them). A BYE empties the queue first
	/// (see [Callflow#rejectGlareQueue]), so nothing replays after the dialog ends.
	@SuppressWarnings("unchecked")
	private void drainGlareQueue(SipSession sipSession) throws ServletException, IOException {
		if (sipSession == null || !sipSession.isValid()) {
			return;
		}
		if (Callflow.getGlareState(sipSession) != GlareState.ALLOW) {
			return;
		}
		LinkedList<SipServletRequest> glareQueue = (LinkedList<SipServletRequest>) sipSession
				.getAttribute(GLARE_QUEUE);
		if (glareQueue == null || glareQueue.isEmpty()) {
			return;
		}
		SipServletRequest glareRequest = glareQueue.removeFirst();
		sipSession.setAttribute(GLARE_QUEUE, glareQueue);
		sipLogger.warning(glareRequest, "AsyncSipServlet.drainGlareQueue - replaying request parked during glare");
		glareRequest.setAttribute(GLARE_REPLAY, Boolean.TRUE);
		doRequest(glareRequest);
	}

	/// Container callback when a SipApplicationSession expires. Final: it reports
	/// a call whose signaling was dropped ([DroppedCalls#expiring]), runs the
	/// framework's last-chance keep-alive probe (which cannot be suppressed), then
	/// delegates to the overridable [#onSessionExpired] hook. Applications override
	/// the hook, never this method.
	@Override
	public final void sessionExpired(SipApplicationSessionEvent event) {
		DroppedCalls.expiring((event != null) ? event.getApplicationSession() : null);
		onSessionExpired(event);
		runExpirationProbe((event != null) ? event.getApplicationSession() : null);
	}

	@Override
	public final void sessionCreated(SipApplicationSessionEvent event) {
		onSessionCreated(event);
	}

	/// Final: closes this application's analytics session if no callflow did
	/// ([Analytics#sessionClose]) and lets the call's [FlightRecorder] ladder
	/// go, publishing it if the call went wrong, then runs the hook.
	@Override
	public final void sessionDestroyed(SipApplicationSessionEvent event) {
		closeSession(event);
		onSessionDestroyed(event);
	}

	/// Final: closes this application's analytics session if no callflow did
	/// ([Analytics#sessionClose]), then runs the hook. The attributes are still
	/// readable here, which they may not be by `sessionDestroyed`.
	@Override
	public final void sessionReadyToInvalidate(SipApplicationSessionEvent event) {
		closeSession(event);
		onSessionReadyToInvalidate(event);
	}

	private static void closeSession(SipApplicationSessionEvent event) {
		try {
			Analytics.sessionClose((event == null) ? null : event.getApplicationSession());
		} catch (Throwable t) {
			// A lost stop must never fail the container's session cleanup.
		}
		FlightRecorder.finish((event == null) ? null : event.getApplicationSession(), false);
		try {
			if (event != null && event.getApplicationSession() != null) {
				org.vorpal.blade.framework.v3.media.MediaCallflow.sessionEnded(event.getApplicationSession().getId());
			}
		} catch (Throwable t) {
			// Node-local cleanup; never fail the container's session cleanup over it.
		}
	}

	/// Overridable hook, invoked when a SipApplicationSession expires, before the
	/// framework's keep-alive probe runs. Default no-op; override for app-specific
	/// expiry handling. (The session is still valid here; the probe may extend or
	/// tear it down after.)
	///
	/// @param event the expiration event
	protected void onSessionExpired(SipApplicationSessionEvent event) {
		// no-op
	}

	/// Overridable hook, invoked when a SipApplicationSession is created. Default no-op.
	///
	/// @param event the creation event
	protected void onSessionCreated(SipApplicationSessionEvent event) {
		// no-op
	}

	/// Overridable hook, invoked when a SipApplicationSession is destroyed. Default no-op.
	///
	/// @param event the destruction event
	protected void onSessionDestroyed(SipApplicationSessionEvent event) {
		// no-op
	}

	/// Overridable hook, invoked when a SipApplicationSession is ready to invalidate.
	/// Default no-op.
	///
	/// @param event the ready-to-invalidate event
	protected void onSessionReadyToInvalidate(SipApplicationSessionEvent event) {
		// no-op
	}

	/// Last-chance keep-alive probe when a SipApplicationSession expires: run the
	/// keep-alive's re-INVITE chain through the call once, and keep the session only
	/// if its endpoints still have the call. A call an external element is still
	/// holding up (BLADE keep-alive off) is saved; a dead one is hung up. The chain's
	/// responses arrive after this returns, so the session is first extended by a
	/// short grace window (the container clamps it up to its floor, ~3 minutes) to
	/// survive the round-trip; the probe then restores the lifetime BLADE applied at
	/// setup. A call whose application anchors its media is left to expire
	/// ([Callflow#declineKeepAlive]). See
	/// [KeepAlive#probeAndConfirm][org.vorpal.blade.framework.v2.keepalive.KeepAlive#probeAndConfirm].
	private void runExpirationProbe(SipApplicationSession appSession) {
		if (appSession == null || !appSession.isValid()) {
			return;
		}

		try {
			SessionParameters params = Callflow.getSessionParameters();

			// Default on: only an explicit false disables the probe.
			boolean probeEnabled = (params == null) || !Boolean.FALSE.equals(params.getExpirationProbe());
			if (!probeEnabled) {
				return; // let the container invalidate
			}

			if (Boolean.TRUE.equals(appSession.getAttribute(Callflow.NO_KEEP_ALIVE))) {
				return; // the application anchors this call's media; see Callflow.declineKeepAlive
			}

			SipSession first = firstLinkedDialog(appSession);
			if (first == null) {
				return; // not a live two-party call; let it expire normally
			}
			// Start from the called party's dialog, as the refresh does (it fires on
			// the dialog BLADE sent the INVITE on), so the offerless re-INVITE goes the
			// same way either time.
			if ("caller".equals(first.getAttribute("userAgent"))) {
				SipSession called = Callflow.getLinkedSession(first);
				if (called != null && called.isValid()) {
					first = called;
				}
			}

			// Restore the lifetime BLADE actually applied at setup (which already
			// honors a developer's higher setExpires and the configured default),
			// never a blind config value that could lower an intentional 900.
			Integer appliedExpires = (Integer) appSession.getAttribute(Callflow.VORPAL_APPSESSION_EXPIRES);
			int fullMinutes = (appliedExpires != null) ? appliedExpires
					: (params != null && params.getExpiration() != null) ? params.getExpiration() : 60;
			int maxMinutes = (params != null && params.getMaxSessionMinutes() != null)
					? params.getMaxSessionMinutes()
					: 720;

			long ageMinutes = (System.currentTimeMillis() - appSession.getCreationTime()) / 60000;
			if (ageMinutes >= maxMinutes) {
				// Ceiling reached: stop probing so a responsive-but-dead endpoint
				// cannot pin a session open forever. Tear down and let it expire.
				if (sipLogger.isLoggable(Level.FINE)) {
					sipLogger.fine(appSession, "AsyncSipServlet.runExpirationProbe - max session age (" + maxMinutes
							+ "m) reached; letting session expire");
				}
				new KeepAliveExpiry().handle(first);
				return;
			}

			// Extend by a grace window so the session survives the probe
			// round-trip; setExpires(1) is clamped up to the container floor.
			appSession.setExpires(1);
			new KeepAlive().probeAndConfirm(first, fullMinutes);

		} catch (Exception ex) {
			sipLogger.logStackTrace(appSession, ex);
		}
	}

	/// The first valid SIP dialog in this appSession that is half of a linked
	/// (B2BUA) call, or null when the session holds no such two-party call.
	private static SipSession firstLinkedDialog(SipApplicationSession appSession) {
		@SuppressWarnings("unchecked")
		Iterator<SipSession> itr = (Iterator<SipSession>) appSession.getSessions("SIP");
		while (itr.hasNext()) {
			SipSession session = itr.next();
			if (session != null && session.isValid() && Callflow.getLinkedSession(session) != null) {
				return session;
			}
		}
		return null;
	}

	/// FINER diagnostics for every inbound request: request, session and
	/// linked-session state. No-op unless FINER is loggable.
	protected static void logRequestDiagnostics(SipServletRequest request, SipSession sipSession,
			SipSession linkedSession) {
		if (sipLogger.isLoggable(Level.FINER)) {
			try {

				String linkedDialog = null;
				boolean linkedSessionIsValid = false;
				String linkedSessionState = "unknown";
				boolean linkedSessionIsReadyToInvalidate = false;
				if (linkedSession != null && linkedSession.isValid()) {
					linkedDialog = Callflow.getVorpalDialogId(linkedSession);
					linkedSessionIsValid = linkedSession.isValid();
					linkedSessionState = linkedSession.getState().toString();
					linkedSessionIsReadyToInvalidate = linkedSession.isReadyToInvalidate();
				}

				sipLogger.finer(request, //
						"AsyncSipServlet.doRequest - " + "method=" + request.getMethod() //
								+ ", isInitial=" + request.isInitial() //
								+ ", isCommitted=" + request.isCommitted() //
								+ ", session.isValid=" + sipSession.isValid() //
								+ ", session.state=" + sipSession.getState() //
								+ ", session.isReadyToInvalidate=" + sipSession.isReadyToInvalidate() //
								+ ", session.glare=" + Callflow.getGlareState(sipSession) //
								+ ", linkedSession=" + (linkedSession != null) //
								+ ", linkedSession.dialog=" + linkedDialog //
								+ ", linkedSession.isValid=" + linkedSessionIsValid //
								+ ", linkedSession.state=" + linkedSessionState //
								+ ", linkedSession.isReadyToInvalidate=" + linkedSessionIsReadyToInvalidate //
				);

			} catch (Exception ex1) {
				sipLogger.warning("AsyncSipServlet.doRequest - Exception #ex1");
				sipLogger.severe(request, ex1);
			}
		}
	}

	/// Bookkeeping for an initial inbound INVITE: tag the SipSession as the
	/// caller's, and cache the Session-Expires / Min-SE values so a B2BUA like
	/// 'transfer' can re-apply them on a new outbound INVITE (see
	/// Callflow.applyKeepAlive).
	protected static void saveCallerInfo(SipServletRequest request, SipSession sipSession)
			throws ServletParseException {

		// attempt to keep track of who called whom
		sipSession.setAttribute("userAgent", "caller");
		sipSession.setAttribute("_diagramLeft", Boolean.TRUE);

		// save keep-alive information
		Parameterable sessionExpires = request.getParameterableHeader("Session-Expires");
		if (sessionExpires != null) {
			sipSession.setAttribute("Session-Expires", sessionExpires);
			String minSE = request.getHeader("Min-SE");
			if (minSE != null) {
				sipSession.setAttribute("Min-SE", minSE);
			}
			sipLogger.finer(request,
					"AsyncSipServlet.doRequest - Saving sessionExpires=" + sessionExpires + ", minSE=" + minSE);
		}
	}

	/// Process the configured non-destination AttributeSelectors on an initial
	/// request: create appSession index keys, publish session.key events,
	/// and copy named regex groups onto the sessions.
	/// Whether this application's own configuration has analytics switched on.
	/// The publisher being non-null is not the same question.
	/// Whether this application publishes: a publisher is up
	/// ([EventBus#reconcile] decided). The same test `SettingsManager.collecting()`
	/// makes, so the application's start, its sessions' keys and its call facts
	/// all go out together or not at all.
	private static boolean publishing() {
		return EventBus.isReady();
	}

	protected static void applyOriginSelectors(SipServletRequest request, SipApplicationSession appSession,
			SipSession sipSession) {

		List<AttributeSelector> selectors = Callflow.getSessionParameters().getSessionSelectors();
		if (selectors == null) {
			return;
		}

		AttributesKey rr;
		for (AttributeSelector selector : selectors) {

			if (DialogType.destination.equals(selector.getDialog())) {
				continue;
			}

			rr = selector.findKey(request);
			if (sipLogger.isLoggable(Level.FINEST)) {
				sipLogger.finest(request,
						"AsyncSipServlet.doRequest - selector.id=" + selector.getId() + ", rr=" + rr);
			}

			if (rr == null) {
				continue;
			}

			// Create an index key for the appSession
			if (rr.key != null) {
				if (sipLogger.isLoggable(Level.FINER)) {
					sipLogger.finer(request, "AsyncSipServlet - doRequest, addingIndexKey: " + rr.key);
				}
				appSession.addIndexKey(rr.key);

				// Kept on the call as well, so its callStarted event carries every
				// key its selectors found ([Analytics#recordSessionKey]).
				Analytics.recordSessionKey(appSession, selector.getId(), rr.key);

				// Publish the index key so the call can be found afterwards by
				// something other than its Vorpal-ID. Naturally idempotent on a
				// retransmission: the correlator, the selector id and the matched
				// value are the same every time.
				//
				// Gated on this application's own configuration ([#publishing]),
				// and nothing else. It used to be gated on a static publisher
				// reference being non-null as well — per-WAR state set by
				// whichever code path ran first, not a statement about what this
				// app was configured to do.
				if (publishing()) {
					Analytics.sessionKey(appSession, selector.getId(), rr.key);
				}
			}

			// Add named groups to SipSession
			for (Entry<String, String> entry : rr.attributes.entrySet()) {
				sipSession.setAttribute(entry.getKey(), entry.getValue());
			}

			// jwm - testing; this should only be for SipSession
			for (Entry<String, String> entry : rr.attributes.entrySet()) {
				appSession.setAttribute(entry.getKey(), entry.getValue());
			}

		}
	}

	/// Process the configured destination-dialog AttributeSelectors on an
	/// initial request, copying named regex groups onto the linked (origin)
	/// session, then FINER-dump the linked session's attributes.
	protected static void applyDestinationSelectors(SipServletRequest request, SipSession sipSession,
			SipSession linkedSession) {

		List<AttributeSelector> selectors = Callflow.getSessionParameters().getSessionSelectors();

		if (selectors != null) {
			AttributesKey rr;
			for (AttributeSelector selector : selectors) {

				if (DialogType.destination.equals(selector.getDialog())) {

					rr = selector.findKey(request);
					if (rr != null) {
						// add any origin dialog session parameters from config file
						for (Entry<String, String> entry : rr.attributes.entrySet()) {
							linkedSession.setAttribute(entry.getKey(), entry.getValue());
						}
					}

				}

			}
		}

		if (sipLogger.isLoggable(Level.FINER)) {
			Map<String, String> attrMap = new HashMap<>();

			Object value;
			for (String name : linkedSession.getAttributeNameSet()) {
				value = linkedSession.getAttribute(name);
				if (value instanceof String) {
					attrMap.put(name, (String) value);
				}
			}
			sipLogger.finer(sipSession, "AsyncSipServlet.doRequest - Destination session attributes: " + attrMap);
		}
	}

	/// FINER dump of the appSession and SipSession state just before a request
	/// is dispatched to its callflow. No-op unless FINER is loggable.
	protected static void logCallflowDispatch(SipServletRequest request, Callflow callflow, SipSession sipSession,
			SipApplicationSession appSession) {
		if (sipLogger.isLoggable(Level.FINER)) {
			sipLogger.finer(request, "AsyncSipServlet.doRequest - appSession id=" + appSession.getId() + //
					", indexKeys=" + appSession.getIndexKeys() + //
					", sessions=" + appSession.getSessionSet().size() + //
					", timers=" + appSession.getTimers().size());

			Map<String, String> attrMap = new HashMap<>();
			Object value;
			for (String name : sipSession.getAttributeNameSet()) {
				value = sipSession.getAttribute(name);
				if (value instanceof String) {
					attrMap.put(name, (String) value);
				} else if (value instanceof Boolean) {
					attrMap.put(name, Boolean.toString((Boolean) value));
				} else if (value instanceof Integer) {
					attrMap.put(name, Integer.toString((Integer) value));
				} else {
					// too wordy
				}
			}

			sipLogger.finer(sipSession, "AsyncSipServlet.doRequest - callflow=" + callflow.getClass().getSimpleName()
					+ ", SipSession attributes: " + attrMap);
		}
	}

	/// Last-ditch error recovery when a callflow throws while processing a
	/// request: for INVITE, send a 500 (with stack trace) back upstream; for
	/// ACK the call is already connected, so terminate both dialogs via
	/// [CallflowCallConnectedError].
	protected final void recoverFromRequestError(SipServletRequest request, Exception ex3) {
		sipLogger.warning("AsyncSipServlet.doRequest - Exception #ex3");

		Throwable cause = ex3.getCause() != null ? ex3.getCause() : ex3;
		while (cause.getCause() != null) {
			cause = cause.getCause();
		}

		String reasonPhrase = convertCamelCaseToRegularWords(
				SettingsManager.getApplicationName() + " " + cause.getClass().getSimpleName());

		try { // this is a "hail mary"; if it fails, who cares?

			if (request.getMethod().equals(INVITE)) {

				sipLogger.warning(request, "AsyncSipServlet.doRequest - Unknown error, sending 500 response");
				SipServletResponse response = request.createResponse(500, reasonPhrase);
				response.setContent(Logger.stackTraceToString(ex3), "text/plain");
				sendResponse(response);
			} else if (request.getMethod().equals(ACK)) {

				// must send BYE back upstream
				// must send ACK downstream, followed by BYE

				Callflow cf = new CallflowCallConnectedError(ex3);
				cf.process(request);

			}

		} catch (Exception ex4) {
			// Last-resort error handler - error recovery itself failed, just log it
			sipLogger.warning("AsyncSipServlet.doRequest - Exception #ex4...");
			sipLogger.severe(request, ex4);
		}

		sipLogger.severe(request, "Exception on SIP request: \n" + request.toString());
		sipLogger.severe(request, ex3);
		sipLogger.getParent().severe(reasonPhrase);
	}

	/// Processes incoming SIP responses with callback handling and error recovery
	///
	/// This method handles detection of responses arriving after call cancellation,
	/// callback invocation for pending response handlers, early dialog session
	/// merging
	/// when To-tag changes, proxy response logging and session invalidation for
	/// loose routing,
	/// and error recovery including upstream error notification and downstream call
	/// termination.
	///
	/// @param response the incoming SIP response
	/// @throws ServletException if a servlet error occurs during processing
	/// @throws IOException if an I/O error occurs during processing
	@Override
	protected void doResponse(SipServletResponse response) throws ServletException, IOException {
		try {
			boolean isProxy = isProxy(response);
			Callback<SipServletResponse> callback;
			SipSession sipSession = response.getSession();
			SipApplicationSession appSession = response.getApplicationSession();
			String method = response.getMethod();
			SipSession linkedSession = Callflow.getLinkedSession(response.getSession());

			logResponseDiagnostics(response, isProxy, sipSession, linkedSession);

			// Which server refused a leg, whatever kind of application sent it.
			if (response.getStatus() >= 400 && INVITE.equals(method)) {
				Legs.failed(response);
			}

			// For GLARE: a received final response ends the transaction we opened as the UAC,
			// so the dialog is clear again — for a 2xx INVITE too. Do NOT special-case 2xx out
			// of this. The earlier code did, on the theory that "the ACK arriving in doRequest
			// releases glare" — but that only holds on the UAS side, where the ACK is inbound.
			// A UAC's ACK is outbound, and clears glare only if it happens to go through
			// sendRequest; a raw createAck().send() would leave the dialog stuck in PROTECT and
			// 491 every later re-INVITE. Releasing on the final response here makes the release
			// independent of how the ACK is sent. A provisional (1xx) leaves the transaction
			// open, so glare protection stays until the final arrives.
			// A final response to a PRACK closes only the PRACK: the INVITE it belongs to is still
			// open, so its protection stays. So does a final response to an INFO, OPTIONS or any
			// other request that never opened protection (Callflow.releasesGlare).
			if (false == Callflow.provisional(response) && Callflow.releasesGlare(response.getMethod())) {
				Callflow.setGlareState(sipSession, GlareState.ALLOW);
				drainGlareQueue(sipSession);
			}

			// A refused REFER ends the transfer before it starts; a 2xx leaves it in progress until
			// the final NOTIFY.
			if (REFER.equals(method) && Callflow.failure(response)) {
				Callflow.setReferPending(sipSession, false);
			}

			// A second callee answering the same INVITE, through a forking proxy downstream:
			// the first 2xx is the call, this one is acknowledged and ended. A proxy forwards
			// every 2xx instead, so it is not ours to end.
			if (method.equals(INVITE) && Callflow.successful(response) && !isProxy
					&& isExtraAnswer(response, appSession)) {
				sipLogger.warning(response,
						"AsyncSipServlet.doResponse - another dialog of this INVITE answered first; ACK and BYE");
				traced(Direction.RECEIVE, null, response, CallflowAckBye.class.getName(), "process");
				try {
					new CallflowAckBye().process(response);
				} catch (Exception exExtra) {
					sipLogger.warning(response, "AsyncSipServlet.doResponse - extra answer not ended: " + exExtra);
				}
				return;
			}

			// Check for the possibility that an INVITE response comes back *after* the call
			// has been canceled
			if (method.equals(INVITE) && Callflow.successful(response) && linkedSession != null && //
					(!linkedSession.isValid() || linkedSession.getState().equals(SipSession.State.TERMINATED))) {
				sipLogger.warning(response,
						"AsyncSipServlet.doResponse - Linked session terminated (CANCEL?), but an INVITE response came through anyway. Killing the session with CallflowAckBye");
				CallflowAckBye ackAndBye = new CallflowAckBye();
				traced(Direction.RECEIVE, null, response, CallflowAckBye.class.getName(), "process");
				try {
					ackAndBye.process(response);
				} catch (Exception ex2) {
					sipLogger.warning(response, "AsyncSipServlet.doResponse - Exception #ex2");
					throw new ServletException(ex2);
				}

				return;
			}

			if (!isProxy) {

				try {

					if (sipSession != null && sipSession.isValid()) {

						callback = Callflow.pullCallback(response);

						if (callback == null) {
							callback = Callflow.pullProxyCallback(response);

							if (callback != null) {
								isProxy = true;
							} else if (response.getMethod().equals(INVITE)) {
								// A new early dialog of our INVITE (forking downstream, or a
								// changed To tag): it shares the original's callback.
								callback = mergeEarlyDialogSession(response, sipSession, appSession, linkedSession);
							} else {
								// (An isProxy(response) re-check here was provably dead: isProxy
								// was false to reach this branch and nothing changes the attribute
								// in between — removed.)
								Callflow.getLogger().superArrow(Direction.RECEIVE, null, response,
										this.getClass().getSimpleName());
								traced(Direction.RECEIVE, null, response, this.getClass().getName(), "received");
							}
						}

						if (callback != null && !isProxy) {

							// Auto-follow 3xx redirects on outbound INVITEs so the developer
							// doesn't have to. Non-INVITE 3xx and proxy mode bypass naturally.
							// Failure (no Contact, send error, etc.) falls through to the
							// existing callback dispatch — the developer always gets exactly
							// one final-response callback.
							if (method.equals(INVITE) && Callflow.redirection(response)) {
								Integer prior = (Integer) appSession.getAttribute(AUTO_REDIRECT_COUNT);
								int count = (prior == null ? 0 : prior) + 1;
								appSession.setAttribute(AUTO_REDIRECT_COUNT, count);

								if (shouldFollowRedirect(response, count)) {
									try {
										followRedirect(response, callback);
										return; // -- RETURN, response handled by auto-follow
									} catch (Exception followEx) {
										sipLogger.warning(response,
												"AsyncSipServlet.doResponse - auto-follow failed at attempt " + count
														+ ", delivering 3xx to callback: " + followEx.getMessage());
										// fall through to existing dispatch
									}
								}
							}

							Callflow.getLogger().superArrow(Direction.RECEIVE, null, response,
									callback.getClass().getSimpleName());
							traced(Direction.RECEIVE, null, response, callback, "received");
							callback.accept(response);
						}

					} else {
						if (sipSession == null) {
							sipLogger.warning(response, "AsyncSipServlet.doResponse - SipSession is null.");
						} else {
							sipLogger.warning(response,
									"AsyncSipServlet.doResponse - SipSession " + sipSession.getId() + " is invalid.");
						}
					}
				} catch (Exception ex3) {
					recoverFromResponseError(response, ex3);
				}

			} else { // isProxy

				// For logging purposes
				boolean diagramLeft = false;
				Callflow.getLogger().superArrow(Direction.RECEIVE, diagramLeft, null, response, "proxy", null);
				traced(Direction.RECEIVE, null, response, "proxy", "received");
				Callflow.getLogger().superArrow(Direction.SEND, !diagramLeft, null, response, "proxy", null);
				traced(Direction.SEND, null, response, "proxy", "send");

				// For 'loose' routing, since no BYE is received, we must manually invalidate
				// the session
				if (response.getSession().getState().equals(State.EARLY) //
						&& !response.getProxy().getRecordRoute()) {
					sipLogger.finer(response,
							"AsyncSipServlet.doResponse - invalidating proxy appSession: " + appSession.getId());
					appSession.invalidate();
				}

			}

		} catch (Exception ex7) { // this should never happen, but if it does...
			if (sipLogger != null) {
				sipLogger.warning(response, "AsyncSipServlet.doResponse - Exception #ex7");
				sipLogger.severe(response, ex7);
				sipLogger.getParent().severe(ex7.getClass().getName() + " " + ex7.getMessage());
			} else {
				ex7.printStackTrace();
			}
		}

	}

	/// FINER diagnostics for every inbound response: response, session and
	/// linked-session state. No-op unless FINER is loggable.
	protected static void logResponseDiagnostics(SipServletResponse response, boolean isProxy, SipSession sipSession,
			SipSession linkedSession) {
		if (sipLogger.isLoggable(Level.FINER)) {
			try {
				String sessionState = "unknown";
				if (sipSession.isValid()) {
					sessionState = sipSession.getState().toString();
				}

				String linkedDialog = null;
				boolean linkedSessionIsValid = false;
				String linkedSessionState = "unknown";
				boolean linkedSessionIsReadyToInvalidate = false;
				if (linkedSession != null && linkedSession.isValid()) {
					linkedDialog = Callflow.getVorpalDialogId(linkedSession);
					linkedSessionIsValid = linkedSession.isValid();
					linkedSessionState = linkedSession.getState().toString();
					linkedSessionIsReadyToInvalidate = linkedSession.isReadyToInvalidate();
				}

				sipLogger.finer(response, //
						"AsyncSipServlet.doResponse - " + "method=" + response.getMethod() //
								+ ", status=" + response.getStatus() //
								+ ", reasonPhrase=" + response.getReasonPhrase() //
								+ ", isProxy=" + isProxy //
								+ ", session.isValid=" + sipSession.isValid() //
								+ ", session.state=" + sessionState //
								+ ", session.isReadyToInvalidate=" + sipSession.isReadyToInvalidate() //
								+ ", linkedSession=" + (linkedSession != null) //
								+ ", linkedSession.dialog=" + linkedDialog //
								+ ", linkedSession.isValid=" + linkedSessionIsValid //
								+ ", linkedSession.state=" + linkedSessionState //
								+ ", linkedSession.isReadyToInvalidate=" + linkedSessionIsReadyToInvalidate //
				);

			} catch (Exception ex1) {
				sipLogger.warning("AsyncSipServlet.doResponse - Exception #ex1");
				sipLogger.severe(response, ex1);
			}
		}
	}

	/// A response to our INVITE arrived on a new early dialog: a forking proxy
	/// downstream sent the INVITE to more than one callee, or the callee changed
	/// its To tag. The container gives each early dialog a session of its own,
	/// and only the original one carries the INVITE's response callback.
	///
	/// Copy the original session's attributes, the callback and the link to the
	/// caller's leg among them, onto the new one, so every dialog reports to the
	/// callflow. The original stays as it is: with forking it is a live early
	/// dialog whose callee may still answer, and its 2xx must reach a session
	/// that can acknowledge it. Which answer wins, and what happens to the
	/// others, is [#doResponse]'s to decide (see `isExtraAnswer`).
	///
	/// @return the response callback, or null if no early dialog of this INVITE
	///         carries one
	@SuppressWarnings("unchecked")
	protected static Callback<SipServletResponse> mergeEarlyDialogSession(SipServletResponse response,
			SipSession sipSession, SipApplicationSession appSession, SipSession linkedSession) {

		Set<SipSession> sessions = (Set<SipSession>) appSession.getSessionSet("SIP");
		for (SipSession session : sessions) {
			if (session == response.getSession() || !session.isValid()
					|| !session.getCallId().equals(sipSession.getCallId())) {
				continue;
			}
			Callback<SipServletResponse> callback = (Callback<SipServletResponse>) session
					.getAttribute(RESPONSE_CALLBACK_INVITE);
			if (callback == null) {
				continue;
			}
			if (sipLogger.isLoggable(Level.FINER)) {
				sipLogger.finer(response, "AsyncSipServlet.doResponse - early dialog " + sipSession.getId()
						+ " of the INVITE on " + session.getId() + "; sharing its callback");
			}
			for (String attr : session.getAttributeNameSet()) {
				sipSession.setAttribute(attr, session.getAttribute(attr));
			}
			return callback;
		}
		return null;
	}

	private static final String ANSWERED_ = "org.vorpal.blade.answered.";

	/// Is this 2xx a second answer to one of our initial INVITEs? A forking
	/// proxy downstream can make several dialogs of one INVITE, all sharing its
	/// Call-ID, and more than one callee can answer. The first 2xx is the call;
	/// RFC 3261 section 13.2.2.4 has the UAC acknowledge every later one and
	/// end it with a BYE. Records the first answering dialog per Call-ID.
	static boolean isExtraAnswer(SipServletResponse response, SipApplicationSession appSession) {
		if (!response.getRequest().isInitial()) {
			return false;
		}
		String key = ANSWERED_ + response.getCallId();
		String first = (String) appSession.getAttribute(key);
		String dialog = response.getSession().getId();
		if (first == null) {
			appSession.setAttribute(key, dialog);
			return false;
		}
		return !first.equals(dialog);
	}

	/// Error recovery when a response callback throws: send a 500 (with stack
	/// trace) upstream on the linked session, then attempt to kill the call
	/// going downstream — ACK+BYE ([CallflowAckBye]) for a successful INVITE
	/// response, CANCEL ([Terminate]) for a provisional one.
	protected final void recoverFromResponseError(SipServletResponse response, Exception ex3) {
		sipLogger.severe(response, "AsyncSipServlet.doResponse - Exception #ex3");
		sipLogger.severe(response, "AsyncSipServlet.doResponse - Exception on SIP response: \n" + response.toString());
		sipLogger.severe(response, ex3);
		sipLogger.getParent().severe(initialSipServletContextEvent.getServletContext().getServletContextName() + " "
				+ ex3.getClass().getName() + ": " + ex3.getMessage());

		try { // attempt to send error back upstream;

			Throwable cause = ex3.getCause() != null ? ex3.getCause() : ex3;
			while (cause.getCause() != null) {
				cause = cause.getCause();
			}
			SipSession linkedSession = Callflow.getLinkedSession(response.getSession());
			if (linkedSession == null) {
				throw new ServletException("No linked session for error recovery", ex3);
			}
			SipServletRequest linkedRequest = linkedSession.getActiveInvite(UAMode.UAS);
			SipServletResponse linkedResponse = linkedRequest.createResponse(500, convertCamelCaseToRegularWords(
					SettingsManager.getApplicationName() + " " + cause.getClass().getSimpleName()));
			linkedResponse.setContent(Logger.stackTraceToString(ex3), "text/plain");
			sendResponse(linkedResponse);
		} catch (Exception ex4) {
			// Failed to send error response upstream - nothing more we can do
			sipLogger.severe(response, "AsyncSipServlet.doResponse - Exception #ex4");
			sipLogger.severe(response, ex4);
		}

		try { // attempt to kill the call going downstream
			sipLogger.severe(response, "AsyncSipServlet.doResponse - Attempting to kill the call going downstream");
			if (response.getMethod().equals(INVITE)) {
				if (Callflow.successful(response)) {
					CallflowAckBye callflow = new CallflowAckBye();
					sipLogger.severe(response, "AsyncSipServlet.doResponse - invoking CallflowAckBye");
					callflow.process(response);
				} else if (Callflow.provisional(response)
						&& Callflow.getLinkedSession(response.getSession()) != null) {
					SipServletRequest rqst = Callflow.getLinkedSession(response.getSession())
							.getActiveInvite(UAMode.UAS);
					Callflow callflow = new Terminate(null);
					sipLogger.severe(response, "AsyncSipServlet.doResponse - invoking Cancel, rqst=" + rqst);
					callflow.process(rqst);
				}
			}

		} catch (Exception ex5) {
			// Failed to terminate downstream call - nothing more we can do
			sipLogger.severe(response, "AsyncSipServlet.doResponse - Logging #ex5");
			sipLogger.severe(response, ex5);
		}
	}

	/// The far end never acknowledged our 2xx to its INVITE: the container retransmitted it for 64*T1
	/// and gave up. RFC 3261 section 13.3.1.4: "the dialog is confirmed, but the session SHOULD be
	/// terminated. This is accomplished with a BYE". Until then the dialog sits in `QUEUE`, parking or
	/// refusing everything that arrives and refusing our own INVITEs and UPDATEs, for the life of the
	/// call. So hang up this dialog and the one linked to it; our BYE answers the parked requests 487.
	///
	/// Override for another policy.
	@Override
	public void noAckReceived(SipErrorEvent event) {
		SipServletRequest invite = event.getRequest();
		SipSession sipSession = invite.getSession();
		sipLogger.warning(invite, "AsyncSipServlet.noAckReceived - no ACK for our 2xx, ending the call");
		Unconfirmed ender = new Unconfirmed();
		SipSession linkedSession = Callflow.getLinkedSession(sipSession);
		ender.end(sipSession);
		if (sipSession.isValid()) {
			Callflow.setGlareState(sipSession, GlareState.ALLOW);
		}
		ender.end(linkedSession);
	}

	/// The far end never acknowledged a reliable provisional response: the container retransmitted it
	/// for 64*T1 and gave up. RFC 3262 section 3: "the UAS SHOULD reject the original request with a
	/// 5xx response". The INVITE is answered 500 and the linked leg, if any, is ended.
	///
	/// Override for another policy.
	@Override
	public void noPrackReceived(SipErrorEvent event) {
		SipServletRequest invite = event.getRequest();
		sipLogger.warning(invite, "AsyncSipServlet.noPrackReceived - no PRACK for our reliable provisional, rejecting the INVITE 500");
		try {
			if (!invite.isCommitted()) {
				sendResponse(invite.createResponse(500));
			}
		} catch (Exception e) {
			sipLogger.warning(invite, "AsyncSipServlet.noPrackReceived - unable to reject the INVITE: " + e.getMessage());
		}
		new Unconfirmed().end(Callflow.getLinkedSession(invite.getSession()));
	}

	/// No NOTIFY arrived for a subscription we started. Logged only: the application that sent the
	/// SUBSCRIBE or REFER owns what happens next.
	@Override
	public void noNotifyReceived(SipErrorEvent event) {
		sipLogger.warning(event.getRequest(), "AsyncSipServlet.noNotifyReceived - no NOTIFY for our "
				+ event.getRequest().getMethod());
	}

	/// Ends a leg of a call the far end never confirmed, through the framework's own send path so
	/// the glare bookkeeping applies (a BYE answers the parked requests 487, see
	/// [Callflow#rejectGlareQueue]). A confirmed dialog gets a BYE; one still ringing gets a CANCEL.
	/// A v3 callflow, so a traced call records the BYE or CANCEL it sends.
	private static class Unconfirmed extends org.vorpal.blade.framework.v3.Callflow {
		private static final long serialVersionUID = 1L;

		@Override
		public void process(SipServletRequest request) throws ServletException, IOException {
		}

		void end(SipSession sipSession) {
			if (sipSession == null || !sipSession.isValid()) {
				return;
			}
			try {
				switch (sipSession.getState()) {
				case CONFIRMED:
					sendRequest(sipSession.createRequest(BYE));
					break;
				case INITIAL:
				case EARLY:
					SipServletRequest invite = sipSession.getActiveInvite(UAMode.UAC);
					if (invite != null && invite.isCommitted()) {
						sendRequest(invite.createCancel());
					}
					break;
				default:
					break;
				}
			} catch (Exception e) {
				sipLogger.warning(sipSession, "AsyncSipServlet.Unconfirmed - unable to end the dialog: " + e.getMessage());
			}
		}
	}

	/// Handles servlet timer expiration events
	///
	/// Retrieves and invokes the callback function stored in the timer's info
	/// object
	/// when the timer was created. Callbacks are executed using the acceptThrows
	/// method
	/// to handle exceptions properly.
	///
	/// @param timer the expired servlet timer containing the callback in its info
	/// object
	@Override
	final public void timeout(ServletTimer timer) {
		try {
			Callback<ServletTimer> callback = Callflow.pullCallback(timer);

			if (callback != null) {
				// callback.accept(timer);
				callback.acceptThrows(timer);
			}

		} catch (Exception ex1) {
			sipLogger.warning("AsyncSipServlet.timeout - Exception #ex1");
			sipLogger.severe("AsyncSipServlet.timeout - Exception on timer: " + timer.getId());
			sipLogger.severe(ex1);
			sipLogger.getParent().severe(
					initialSipServletContextEvent.getServletContext().getServletContextName() + " " + ex1.getMessage());
		}
	}

	/// Returns the global SIP logger instance used for message and event logging
	///
	/// @return the SIP logger instance
	final public static Logger getSipLogger() {
		return sipLogger;
	}

	/// Sets the global SIP logger instance used for message and event logging
	///
	/// @param _sipLogger the SIP logger instance to set
	final public static void setSipLogger(Logger _sipLogger) {
		sipLogger = _sipLogger;
	}

	/// Returns the SIP factory used for creating SIP messages, addresses, and URIs
	///
	/// @return the SIP factory instance
	final public static SipFactory getSipFactory() {
		return sipFactory;
	}

	/// Sets the SIP factory used for creating SIP messages, addresses, and URIs
	///
	/// @param _sipFactory the SIP factory instance to set
	final public static void setSipFactory(SipFactory _sipFactory) {
		sipFactory = _sipFactory;
	}

	/// Returns the SIP sessions utility for looking up application sessions by key
	///
	/// @return the SIP sessions utility instance
	final public static SipSessionsUtil getSipUtil() {
		return sipUtil;
	}

	/// Sets the SIP sessions utility for looking up application sessions by key
	///
	/// @param _sipUtil the SIP sessions utility instance to set
	final public static void setSipUtil(SipSessionsUtil _sipUtil) {
		sipUtil = _sipUtil;
	}

	/// Returns the timer service used for creating and managing servlet timers
	///
	/// @return the timer service instance
	final public static TimerService getTimerService() {
		return timerService;
	}

	/// Converts a byte array to an alphanumeric string representation
	///
	/// Uses a 62-character alphabet (0-9, a-z, A-Z) for compact encoding.
	///
	/// @param bytes the byte array to convert
	/// @return an alphanumeric string representation of the bytes
	private static String byteArray2Text(byte[] bytes) {
		final char[] alphanum = { // 62 characters for randomish pattern distribution
				'0', '1', '2', '3', '4', '5', '6', '7', //
				'8', '9', 'a', 'b', 'c', 'd', 'e', 'f', //
				'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', //
				'o', 'p', 'q', 'r', 's', 't', 'u', 'v', //
				'w', 'x', 'y', 'z', 'A', 'B', 'C', 'D', //
				'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', //
				'M', 'N', 'O', 'P', 'Q', 'R', 'S', 'T', //
				'U', 'V', 'W', 'X', 'Y', 'Z' };
		StringBuilder sb = new StringBuilder();
		for (final byte b : bytes) {
			sb.append(alphanum[Byte.toUnsignedInt(b) % alphanum.length]);
		}
		return sb.toString();
	}

	/// Computes an MD5 hash of the input string and returns it as an alphanumeric
	/// string
	///
	/// Note: MD5 is used here for hash distribution, not cryptographic security.
	/// This method is useful for generating unique keys for SIP application
	/// sessions.
	///
	/// @param stringToHash the string to hash
	/// @return the hashed string in alphanumeric format, or null if hashing fails
	public static String hash(String stringToHash) {
		String stringHash = null;

		MessageDigest messageDigest;
		try {
			messageDigest = MessageDigest.getInstance("MD5");
			messageDigest.update(stringToHash.getBytes());
			stringHash = byteArray2Text(messageDigest.digest());
		} catch (NoSuchAlgorithmException ex1) {
			sipLogger.warning("AsyncSipServlet.hash - Exception #ex1");
			sipLogger.severe(ex1);
		}

		return stringHash;
	}

	/// Gets or creates a SIP application session using a hashed key derived from
	/// the input string
	///
	/// This method detects and logs hash collisions when different input strings
	/// produce
	/// the same hash. Useful in `@SipApplicationKey` methods for correlating
	/// related SIP sessions.
	///
	/// @param stringToHash the string to hash for generating the session key
	/// @return the hashed string used as the application session key
	public static String getAppSessionHashKey(String stringToHash) {
		String hashedString = hash(stringToHash);
		SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(hashedString, true);

		// The session stores the key it was created for, not the hash: the hash
		// is what found it, so comparing hashes would always match.
		String existingKey = (String) appSession.getAttribute(HASHKEY);

		if (existingKey == null) {
			// this is good because the AppSession did not previously exist
			appSession.setAttribute(HASHKEY, stringToHash);
		} else if (!existingKey.equals(stringToHash)) {
			// this is bad because two keys hash to the same session
			sipLogger.severe("@SipApplicationKey hash key collision. SipApplicationSession.id: " + appSession.getId()
					+ ", hash " + hashedString + " is shared by " + existingKey + " and " + stringToHash);
			appSession.setAttribute(HASHKEY_COLLISION, true);
		}

		return hashedString;
	}

	/// Extracts the account name from a SIP address in the format "user@host"
	///
	/// @param address the SIP address to extract the account name from
	/// @return the account name in lowercase (user@host format)
	public static String getAccountName(Address address) {
		return getAccountName(address.getURI());
	}

	/// Extracts the account name from a SIP URI in the format "user@host"
	///
	/// @param uri the SIP URI to extract the account name from
	/// @return the account name in lowercase (user@host format)
	public static String getAccountName(URI uri) {
		SipURI sipUri = (SipURI) uri;
		return (sipUri.getUser() + "@" + sipUri.getHost()).toLowerCase();
	}

	/// Decides whether the framework should automatically follow a 3xx redirect
	/// response by issuing a new INVITE to the response's `Contact` header.
	///
	/// Default returns true while the per-AppSession redirect budget
	/// ([MAX_AUTO_REDIRECTS] = 5) has not been exhausted. Subclasses that want
	/// to receive the 3xx response in their own callback — for example, to
	/// implement custom q-value selection or special-case handling for
	/// particular Contact targets — should override this method and return
	/// false (either always or based on the response).
	///
	/// Only called for INVITE responses with status 300–399 in non-proxy mode.
	///
	/// @param response the 3xx redirect response
	/// @param count the redirect attempt number (1-based) for this AppSession
	/// @return true to have the framework auto-follow the redirect; false to
	/// deliver the response to the registered callback as today
	protected boolean shouldFollowRedirect(SipServletResponse response, int count) {
		return count <= MAX_AUTO_REDIRECTS;
	}

	/// Builds and sends a new INVITE to the redirect target named by the 3xx
	/// response's `Contact` header, on the same SipApplicationSession, and
	/// re-registers the original callback so the developer transparently
	/// receives the eventual non-3xx final response.
	///
	/// Throws if the response has no Contact header, the original request
	/// can't be reached via [SipServletResponse#getRequest()], or the new
	/// INVITE fails to send. The caller in [doResponse] catches and falls
	/// through to the existing callback dispatch on any exception, so failure
	/// is never silent — the developer always gets exactly one final-response
	/// callback.
	///
	/// The container auto-ACKs the original 3xx, so this method does not.
	protected final void followRedirect(SipServletResponse response, Callback<SipServletResponse> callback)
			throws ServletException, IOException {
		Address contact = response.getAddressHeader("Contact");
		if (contact == null) {
			throw new ServletException("auto-follow: 3xx response has no Contact header");
		}

		SipServletRequest origInvite = response.getRequest();
		if (origInvite == null) {
			throw new ServletException("auto-follow: response has no associated original request");
		}

		SipServletRequest newInvite = sipFactory.createRequest(origInvite.getApplicationSession(), INVITE,
				origInvite.getFrom(), origInvite.getTo());
		newInvite.setRequestURI(contact.getURI());
		Callflow.copyContentAndHeaders(origInvite, newInvite);

		if (sipLogger.isLoggable(Level.INFO)) {
			sipLogger.info(response, "AsyncSipServlet.followRedirect - " + "redirecting from "
					+ origInvite.getRequestURI() + " to " + contact.getURI());
		}

		// Anonymous Callflow because sendRequest is an instance method.
		// Using AsyncSipServlet's class for the log line origin would be wrong;
		// this stand-in is intentional and limited to one call site.
		new Callflow() {
			private static final long serialVersionUID = 1L;

			@Override
			public void process(SipServletRequest request) {
				// never invoked — we only need sendRequest's behavior
			}
		}.sendRequest(newInvite, callback);
	}

	/// Sends a SIP response with centralized logging and error handling
	///
	/// This method provides a central point for response transmission with
	/// automatic
	/// logging and consistent error handling across the application.
	///
	/// @param response the SIP response to send
	/// @throws ServletException if a servlet error occurs while sending
	/// @throws IOException if an I/O error occurs while sending
	public void sendResponse(SipServletResponse response) throws ServletException, IOException {
		if (Callflow.dropResponseToCancel(response)) {
			return;
		}
		Callflow.getLogger().superArrow(Direction.SEND, null, response, this.getClass().getSimpleName());
		traced(Direction.SEND, null, response, this.getClass().getName(), "sendResponse");
		try {
			response.send();
		} catch (Exception ex1) {
			sipLogger.warning("AsyncSipServlet.sendResponse - Exception #ex1");
			sipLogger.severe(response, "Exception on SIP response: \n" + response.toString());
			sipLogger.severe(response, ex1);
			sipLogger.getParent().severe(
					initialSipServletContextEvent.getServletContext().getServletContextName() + " " + ex1.getMessage());
		}
	}

	/// Determines if the SIP message is being handled in proxy mode
	///
	/// Returns true if `proxyRequest` was previously invoked on this application
	/// session.
	///
	/// @param msg the SIP message to check
	/// @return true if the message is in proxy mode, false otherwise
	public static boolean isProxy(SipServletMessage msg) {
		return Boolean.TRUE.equals((Boolean) msg.getApplicationSession().getAttribute("isProxy"));
	}

	/// Returns the session parameters configuration used for session attribute
	/// extraction
	///
	/// @return the current session parameters, or null if not configured
	public static SessionParameters getSessionParameters() {
		return sessionParameters;
	}

	/// Sets the session parameters configuration used for session attribute
	/// extraction
	///
	/// @param _sessionParameters the session parameters to set
	public static void setSessionParameters(SessionParameters _sessionParameters) {
		sessionParameters = _sessionParameters;
	}

	/// Converts a camelCase string to regular words separated by spaces
	///
	/// For example, "myVariableName" becomes "My Variable Name". Used for
	/// generating
	/// human-readable error messages from exception class names.
	///
	/// @param camelCaseString the camelCase string to convert
	/// @return the string with spaces inserted before uppercase letters and first
	/// letter capitalized
	public static String convertCamelCaseToRegularWords(String camelCaseString) {
		// Regex explanation:
		// (?<=[a-z]) looks for an uppercase letter that is preceded by a lowercase
		// letter (positive lookbehind).
		// [A-Z] matches the actual uppercase letter.
		// It replaces the matched uppercase letter with a space followed by the letter
		// itself.
		String result = camelCaseString.replaceAll("(?<=[a-z])([A-Z])", " $1");

		// Optional: Capitalize the first letter of the resulting sentence
		if (!result.isEmpty()) {
			result = result.substring(0, 1).toUpperCase() + result.substring(1);
		}

		return result;
	}

	/// Retrieves the analytics event associated with a SIP message
	///
	/// @param message the SIP message to get the event from
	/// @return the associated analytics event, or null if none exists
	public static AnalyticsEvent getEvent(SipServletMessage message) {
		return (AnalyticsEvent) message.getAttribute("event");
	}

	/// Retrieves the analytics event associated with a servlet context event
	///
	/// @param contextEvent the context event to get the event from
	/// @return the associated analytics event, or null if none exists
	public static AnalyticsEvent getEvent(SipServletContextEvent contextEvent) {
		return (AnalyticsEvent) contextEvent.getServletContext().getAttribute("event");
	}

	/// Associates an analytics event with a SIP message
	///
	/// @param event the analytics event to associate
	/// @param message the SIP message to associate the event with
	public static void setEvent(AnalyticsEvent event, SipServletMessage message) {
		message.setAttribute("event", event);
	}

	/// Associates an analytics event with a servlet context event
	///
	/// @param event the analytics event to associate
	/// @param contextEvent the context event to associate the event with
	public static void setEvent(AnalyticsEvent event, SipServletContextEvent contextEvent) {
		contextEvent.getServletContext().setAttribute("event", event);
	}

	/// Extracts the Vorpal session ID from a SIP message using either X-Vorpal-ID
	/// or X-Vorpal-Session headers
	///
	/// Tries the newer X-Vorpal-ID parameterable format first, then falls back to
	/// the
	/// legacy X-Vorpal-Session colon-separated format for backwards compatibility.
	///
	/// @param msg the SIP message to extract the session ID from
	/// @return the Vorpal session ID, or null if not found
	public static String getVorpalSessionIdFromMessage(SipServletMessage msg) {
		String vorpalSessionId = null;

		try {
			// Try X-Vorpal-ID (new parameterable format) first
			Parameterable xVorpalId = msg.getParameterableHeader(Callflow.X_VORPAL_ID);
			if (xVorpalId != null) {
				vorpalSessionId = xVorpalId.getValue();
			}
		} catch (Exception ex) {
			sipLogger.severe(msg, ex);
		}

		// Fall back to X-Vorpal-Session (old colon format)
		if (vorpalSessionId == null) {
			try {
				String session = msg.getHeader(Callflow.X_VORPAL_SESSION);
				if (session != null) {
					int colonIndex = session.indexOf(':');
					vorpalSessionId = (colonIndex >= 0) ? session.substring(0, colonIndex) : session;
				}
			} catch (Exception ex) {
				sipLogger.severe(msg, ex);
			}
		}

		return vorpalSessionId;
	}

	/// Extracts the Vorpal dialog ID from a SIP message using either X-Vorpal-ID or
	/// X-Vorpal-Session headers
	///
	/// Tries the newer X-Vorpal-ID parameterable format first, then falls back to
	/// the
	/// legacy X-Vorpal-Session colon-separated format for backwards compatibility.
	///
	/// @param msg the SIP message to extract the dialog ID from
	/// @return the Vorpal dialog ID, or null if not found
	public static String getVorpalDialogIdFromMessage(SipServletMessage msg) {
		String dialog = null;

		try {
			// Try X-Vorpal-ID (new parameterable format) first
			Parameterable xVorpalId = msg.getParameterableHeader(Callflow.X_VORPAL_ID);
			if (xVorpalId != null) {
				dialog = xVorpalId.getParameter(Callflow.DIALOG_PARAM);
			}
		} catch (Exception ex) {
			sipLogger.severe(msg, ex);
		}

		// Fall back to X-Vorpal-Session (old colon format)
		if (dialog == null) {
			try {
				String session = msg.getHeader(Callflow.X_VORPAL_SESSION);
				if (session != null) {
					int colonIndex = session.indexOf(':');
					if (colonIndex >= 0) {
						dialog = session.substring(colonIndex + 1);
					}
				}
			} catch (Exception ex) {
				sipLogger.severe(msg, ex);
			}
		}

		return dialog;
	}

}