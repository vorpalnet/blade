package org.vorpal.blade.framework.v3.media;

import java.io.IOException;
import java.io.Serializable;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;

import javax.media.mscontrol.MediaEvent;
import javax.media.mscontrol.MediaErr;
import javax.media.mscontrol.MediaEventListener;
import javax.media.mscontrol.MediaEventNotifier;
import javax.media.mscontrol.MediaSession;
import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.MsControlFactory;
import javax.media.mscontrol.Parameter;
import javax.media.mscontrol.Parameters;
import javax.media.mscontrol.join.JoinEvent;
import javax.media.mscontrol.join.JoinEventListener;
import javax.media.mscontrol.join.JoinEventNotifier;
import javax.media.mscontrol.join.Joinable;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.mediagroup.Player;
import javax.media.mscontrol.mediagroup.PlayerEvent;
import javax.media.mscontrol.mediagroup.Recorder;
import javax.media.mscontrol.mediagroup.RecorderEvent;
import javax.media.mscontrol.mediagroup.signals.SignalDetector;
import javax.media.mscontrol.mediagroup.signals.SignalDetectorEvent;
import javax.media.mscontrol.mediagroup.signals.SpeechRecognitionEvent;
import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.media.mscontrol.networkconnection.SdpPortManager;
import javax.media.mscontrol.networkconnection.SdpPortManagerEvent;
import javax.media.mscontrol.resource.AllocationEvent;
import javax.media.mscontrol.resource.AllocationEventListener;
import javax.media.mscontrol.resource.AllocationEventNotifier;
import javax.media.mscontrol.resource.RTC;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;

import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.v3.events.AnalyticsEventMapper;

import com.bea.wcp.sip.WlssSipApplicationSession;

import org.vorpal.blade.framework.Callback;
import org.vorpal.blade.framework.v3.Callflow;
import org.vorpal.blade.framework.v3.media.manifest.Utterance;

/// A [Callflow] with **JSR-309 media-server verbs written in the lambda-continuation
/// style of [Callflow#sendRequest]**: a media conversation reads top-to-bottom
/// instead of scattered across `MediaEventListener.onEvent` handlers plus a
/// hand-rolled Coherence cache.
///
/// ## What this replaces
///
/// A traditional JSR-309 conference app
/// smears one media conversation across many callbacks and keeps its state by hand
/// in a distributed cache: a singleton `ConferenceManager` holding
/// `com.tangosol.net.NamedCache` replicas, `ParticipantInfo`/`ConferenceSessionInfo`
/// structs cached because the live 309 objects aren't serializable, and every
/// callback rehydrating a throwaway wrapper via
/// `factory.getMediaObject(uri)`. That's the media-plane equivalent of the
/// choose-your-own-adventure SIP handler model BLADE's lambda callflows retired.
///
/// This class does for media what [Callflow#sendRequest] does for SIP: you write
///
/// ```java
/// processOffer(nc, callerSdp, answered -> {
///     if (!answered.isSuccessful()) {
///         sendResponse(invite.createResponse(488));  // the app decides what a failure means
///         return;
///     }
///     SipServletResponse ok = invite.createResponse(200);
///     ok.setContent(answered.getMediaServerSdp(), "application/sdp");
///     sendResponse(ok, ack ->
///         play(mg, greeting, p ->
///             receiveSignals(mg, 4, pin ->           // collect a 4-digit PIN
///                 join(nc, Joinable.Direction.DUPLEX, mixer))));
/// });
/// ```
///
/// and the framework carries the continuation across the media round-trip, and
/// across cluster failover, the same way `sendRequest` carries a response
/// continuation.
///
/// ## How the continuation survives (the mechanism, mirrored from `sendRequest`)
///
/// `sendRequest` stashes its `Callback` as a [javax.servlet.sip.SipSession]
/// attribute keyed by method; the container replicates it (Coherence) and
/// re-invokes it when the response arrives. Media events don't arrive as SIP
/// messages, so we supply the two missing pieces:
///
/// 1. **Binding.** A [MediaSession] is created via [#createMediaSession] (or bound
///    with [#bindMediaSession]), which stamps the owning [SipApplicationSession]'s
///    id onto the MediaSession as an attribute. Every 309 event chains back to its
///    MediaSession (`event.getSource().getMediaSession()`), so from any event we
///    can recover the owning app session.
/// 2. **Continuation store + dispatcher.** Each verb stashes its `Callback` on the
///    **[SipApplicationSession]** (replicated, survives failover; NOT on the
///    MediaSession, whose attributes are driver-local), keyed by MediaSession URI +
///    verb, and registers ONE framework listener ([MediaDispatcher]). When the 309
///    event fires (typically on a media/driver thread, outside the SIP lock), the
///    dispatcher re-enters the app-session lock ([WlssSipApplicationSession#doAction],
///    the same primitive such apps use for out-of-band sends), pulls the
///    stashed `Callback`, and runs it. Continuations therefore execute under the
///    SAS lock exactly like a SIP continuation, and read/modify replicated call
///    state safely.
///
/// Only serializable state is stored (the `Callback` is [Serializable]; the
/// dispatcher holds only id/uri/verb strings). Live 309 objects are never stored:
/// like `sendRequest` stores no live transaction. A continuation should capture the
/// same: ids, not JSR-309 objects. Keep the live objects in a node-local map by
/// app-session id (the player's `Anchor` is the pattern) and look them up inside the
/// continuation; after a failover, [#reattach] rebuilds the media session.
///
/// ## Verification status
///
/// Compiles and the logic is unit-checkable against the plain 309 interfaces. The
/// one part that can only be proven on a live OCCAS + a real 309 driver is the
/// **lock re-entry on a media/driver thread** ([MediaDispatcher#onEvent]): whether
/// a given driver fires `onEvent` already under the SAS lock (in which case
/// `doAction` is a cheap re-entrant no-op) or on a foreign thread (where `doAction`
/// must acquire it). The JSR-309 media controller driver, which we control, will fire
/// events under the lock; this defensive `doAction` makes the API correct for
/// arbitrary drivers too. **Failover re-attach** is [#reattach]: the continuations
/// survive in the replicated SAS, and the driver rebuilds the live media session from
/// the recovery record it publishes ([#RECOVERY_ATTRIBUTE]).
///
/// ## Nothing but JSR-309 crosses to the driver
///
/// A driver may be deployed apart from the application, in the domain `lib/`, where it
/// shares no classes with BLADE. So everything this class needs from a driver travels
/// through standard `javax.media.mscontrol` calls and string names: the owning session
/// as a [MediaSession] attribute, failover through [MsControlFactory#getMediaObject],
/// media-server loss as an [AllocationEvent], a recorder pause as [Recorder#PAUSE].
/// Never a BLADE type a driver would have to implement.
public abstract class MediaCallflow extends Callflow {
	private static final long serialVersionUID = 1L;

	/// [MediaSession] attribute (String): the id of the owning [SipApplicationSession].
	/// Stamped by [#bindMediaSession]; read by [MediaDispatcher] to recover the app
	/// session from any media event.
	public static final String SIP_APP_SESSION_ID = "org.vorpal.blade.v3.media.sasId";

	/// [MediaSession] attribute (String): the name of the application that owns the session, as
	/// [SipApplicationSession#getApplicationName] reports it. Stamped by [#bindMediaSession]; a
	/// driver copies it onto the media server's objects so a party that finds them later, the
	/// media server itself when a control socket dies, knows which application to call back
	/// ([MediaRefresh]).
	public static final String SIP_APP_NAME = "org.vorpal.blade.v3.media.app";

	/// [MediaSession] attribute (String) a driver that supports failover recovery publishes: a URI
	/// that [MsControlFactory#getMediaObject] turns back into this live session on another node.
	/// What the URI holds is the driver's business. BLADE copies it onto the replicated
	/// [SipApplicationSession] whenever media coordinates may have changed, and hands it back in
	/// [#reattach]. A driver that publishes nothing gets no recovery, and [#reattach] returns null.
	public static final String RECOVERY_ATTRIBUTE = "org.vorpal.blade.v3.media.recovery";

	/// [MediaObject] parameter (String value): the id of the [SipApplicationSession] that owns one
	/// resource container (a [NetworkConnection] or [MediaGroup]) when several calls share a
	/// [MediaSession]. Stamped by [#bindMediaObject]; consulted by the verbs before the session-level
	/// binding. `Parameter` is an empty interface in JSR-309, so a framework constant is a legal key.
	public static final javax.media.mscontrol.Parameter SIP_APP_SESSION_ID_PARAMETER = new javax.media.mscontrol.Parameter() {
		@Override
		public String toString() {
			return SIP_APP_SESSION_ID;
		}
	};

	/// Prefix for the [SipApplicationSession] attribute under which a verb stashes its continuations.
	/// Full key is `MEDIA_CB_ + <uri> + ":" + <verb>`, where `<uri>` is the MediaSession's, or the
	/// resource container's when the app bound one ([#bindMediaObject]). The value is the [Pending]
	/// continuations of that slot, oldest first; see [#arm].
	private static final String MEDIA_CB_ = "org.vorpal.blade.v3.media.cb.";

	/// Prefix for the [SipApplicationSession] marker recording that `<mediaSessionUri>` is bound to
	/// this app session. Full key is `MEDIA_MS_ + <mediaSessionUri>`; [#reattach] scans these to find
	/// the call's media session(s) on the node that takes over after failover.
	private static final String MEDIA_MS_ = "org.vorpal.blade.v3.media.ms.";

	/// Prefix for the [SipApplicationSession] copy of a driver's recovery record. Full key is
	/// `MEDIA_REC_ + <mediaSessionUri>`; see [#RECOVERY_ATTRIBUTE].
	private static final String MEDIA_REC_ = "org.vorpal.blade.v3.media.rec.";

	// Verb tags: each names a queue of pending continuations on one resource ([#arm]).
	private static final String PLAY = "PLAY";
	private static final String COLLECT = "COLLECT";
	private static final String RECORD = "RECORD";
	private static final String JOIN = "JOIN";
	private static final String UNJOIN = "UNJOIN";
	private static final String SDP = "SDP";

	/// The 309 factory. Set once at servlet init ([#setMsControlFactory]); the
	/// media-plane analog of the SIP factory the base [Callflow] holds. Volatile:
	/// written on the init thread, read on request/media threads.
	private static volatile MsControlFactory msControlFactory;

	/// Installs the JSR-309 factory the media verbs create sessions from. Called
	/// once from the SIP servlet's init (from the registered driver's
	/// `getFactory(props)`), before any media verb runs.
	/// The JSR-309 factory from the driver named `driverName`, or from the only registered driver
	/// when the name is blank, configured with `properties` verbatim.
	///
	/// Drivers are found through [java.util.ServiceLoader] on `loader`, never through the
	/// specification's `DriverManager`, which finds drivers by a mechanism Java 9 removed: touching it
	/// throws, and from a servlet that loads on startup that fails the whole deployment. The loader is
	/// the application's own, because the driver ships in the application's WAR.
	///
	/// @throws MsControlException when no such driver is registered, or it refuses the properties
	public static MsControlFactory obtainFactory(String driverName, Map<String, String> properties,
			ClassLoader loader) throws MsControlException {
		java.util.Properties props = new java.util.Properties();
		if (properties != null) {
			props.putAll(properties);
		}
		javax.media.mscontrol.spi.Driver fallback = null;
		for (javax.media.mscontrol.spi.Driver driver : java.util.ServiceLoader
				.load(javax.media.mscontrol.spi.Driver.class, loader)) {
			if (driverName != null && !driverName.isEmpty()) {
				if (driverName.equals(driver.getName())) {
					return driver.getFactory(props);
				}
			} else if (fallback == null) {
				fallback = driver;
			}
		}
		if (driverName != null && !driverName.isEmpty()) {
			throw new MsControlException("no JSR-309 driver named '" + driverName + "' is registered");
		}
		if (fallback == null) {
			throw new MsControlException("no JSR-309 driver is registered");
		}
		return fallback.getFactory(props);
	}

	public static void setMsControlFactory(MsControlFactory factory) {
		msControlFactory = factory;
	}

	/// The installed 309 factory, or null if none has been set yet.
	public static MsControlFactory getMsControlFactory() {
		return msControlFactory;
	}

	// ============================================================= session setup

	/// Create a [MediaSession] already bound to `app`, so the media verbs can
	/// recover the owning app session from any resulting event. Equivalent to
	/// `factory.createMediaSession()` followed by [#bindMediaSession].
	protected MediaSession createMediaSession(SipApplicationSession app) throws MsControlException {
		MsControlFactory factory = msControlFactory;
		if (factory == null) {
			throw new MsControlException("MediaCallflow: no MsControlFactory set (call setMsControlFactory at init)");
		}
		MediaSession ms = factory.createMediaSession();
		bindMediaSession(ms, app);
		return ms;
	}

	/// Bind an existing [MediaSession] to its owning [SipApplicationSession]: the
	/// prerequisite for using any media verb on resources of this session. Records
	/// the app-session id on the MediaSession (see [#SIP_APP_SESSION_ID]), and a
	/// reverse marker on the (replicated) app session so [#reattach] can find this
	/// media session on the node that takes over after failover.
	protected static void bindMediaSession(MediaSession ms, SipApplicationSession app) {
		ms.setAttribute(SIP_APP_SESSION_ID, app.getId());
		String applicationName = app.getApplicationName();
		if (applicationName != null) {
			ms.setAttribute(SIP_APP_NAME, applicationName);
		}
		app.setAttribute(MEDIA_MS_ + ms.getURI(), ms.getURI().toString());
	}

	/// Bind one resource container (a [NetworkConnection] or [MediaGroup]) to the
	/// [SipApplicationSession] of the call it serves, for the case where several calls
	/// share one [MediaSession]: a conference. In JSR-309 a [javax.media.mscontrol.mixer.MediaMixer]
	/// and every leg joined to it belong to the same MediaSession (one media-server context), so
	/// the session-level binding of [#bindMediaSession] would name only one of the callers. With
	/// this binding, an event on the container's resources (the SDP answer for its leg, a play
	/// completion on its group) continues under *its* caller's app session, and the continuation
	/// is keyed by the container's URI, so concurrent verbs on different legs of one session never
	/// collide.
	///
	/// Unbound containers fall back to the session binding, so single-call apps need nothing new.
	protected static void bindMediaObject(javax.media.mscontrol.MediaObject container, SipApplicationSession app) {
		Parameters p = container.createParameters();
		p.put(SIP_APP_SESSION_ID_PARAMETER, app.getId());
		container.setParameters(p);
	}

	// ==================================================================== verbs

	/// Play one prompt on `mediaGroup`, then run `onComplete` when the play ends. See
	/// [#play(MediaGroup, URI[], RTC[], Parameters, Callback)].
	protected void play(MediaGroup mediaGroup, URI prompt, Callback<PlayerEvent> onComplete)
			throws MsControlException {
		play(mediaGroup, new URI[] { prompt }, null, Parameters.NO_PARAMETER, onComplete);
	}

	/// Play `prompts` in order on `mediaGroup`, then run `onComplete` when the play ends. See
	/// [#play(MediaGroup, URI[], RTC[], Parameters, Callback)].
	protected void play(MediaGroup mediaGroup, URI[] prompts, Callback<PlayerEvent> onComplete)
			throws MsControlException {
		play(mediaGroup, prompts, null, Parameters.NO_PARAMETER, onComplete);
	}

	/// Play `prompts` in order on `mediaGroup` with JSR-309's runtime controls and parameters, then run
	/// `onComplete` when the play ends: [Player#play(URI[], RTC[], Parameters)] one-for-one.
	///
	/// The play ends in one [PlayerEvent#PLAY_COMPLETED], and the event says how:
	///
	/// - [MediaEvent#isSuccessful] false: the media server failed; [MediaEvent#getError] and
	///   [MediaEvent#getErrorText] say why.
	/// - [javax.media.mscontrol.resource.ResourceEvent#getQualifier]: [PlayerEvent#END_OF_PLAY_LIST]
	///   when the playlist finished, [PlayerEvent#DURATION_EXCEEDED] at `Player.MAX_DURATION`,
	///   `ResourceEvent.STOPPED` when the app stopped it (`mediaGroup.getPlayer().stop(true)`), and
	///   `ResourceEvent.RTC_TRIGGERED` when a runtime control did, with the trigger in
	///   [javax.media.mscontrol.resource.ResourceEvent#getRTCTrigger].
	/// - [PlayerEvent#getIndex] and [PlayerEvent#getOffset]: the playlist item playing when it ended,
	///   and how far into it.
	///
	/// A pause, resume, speed or volume change is not the end, and does not run `onComplete`.
	///
	/// @param rtcs   runtime controls, such as `new RTC(SignalDetector.DETECTION_OF_ONE_SIGNAL,
	///               Player.STOP)` to stop the prompt on the caller's first digit; may be null
	/// @param params JSR-309 player parameters (`Player.REPEAT_COUNT`, `Player.MAX_DURATION`, ...), or
	///               `Parameters.NO_PARAMETER`
	protected void play(MediaGroup mediaGroup, URI[] prompts, RTC[] rtcs, Parameters params,
			Callback<PlayerEvent> onComplete) throws MsControlException {
		Player player = mediaGroup.getPlayer();
		Armed armed = arm(player, PLAY, new Pending(onComplete, 0));
		try {
			player.play(prompts, rtcs, params);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	/// Collect `numSignals` DTMF digits on `mediaGroup`, then run `onCollected`. See
	/// [#receiveSignals(MediaGroup, int, Parameter[], RTC[], Parameters, Callback)].
	protected void receiveSignals(MediaGroup mediaGroup, int numSignals, Callback<SignalDetectorEvent> onCollected)
			throws MsControlException {
		receiveSignals(mediaGroup, numSignals, SignalDetector.NO_PATTERN, null, Parameters.NO_PARAMETER, onCollected);
	}

	/// Collect DTMF digits on `mediaGroup`, then run `onCollected`:
	/// [SignalDetector#receiveSignals(int, Parameter[], RTC[], Parameters)] one-for-one.
	///
	/// The collect ends in one [SignalDetectorEvent#RECEIVE_SIGNALS_COMPLETED]: the digits are
	/// [SignalDetectorEvent#getSignalString], and
	/// [javax.media.mscontrol.resource.ResourceEvent#getQualifier] says why it ended:
	/// `NUM_SIGNALS_DETECTED`, `PATTERN_MATCHING[i]` (and [SignalDetectorEvent#getPatternIndex] is `i`),
	/// `INITIAL_TIMEOUT_EXCEEDED`, `INTER_SIG_TIMEOUT_EXCEEDED`, `DURATION_EXCEEDED`, or `STOPPED`
	/// (`mediaGroup.getSignalDetector().stop()`). A failure has [MediaEvent#isSuccessful] false.
	/// `numSignals` of -1 means no count. Digits pressed before the collect began wait in the
	/// detector's signal buffer and count toward it (JSR-309's typeahead); times are milliseconds.
	///
	/// The digits may come from the media (RFC 4733 telephone-events, in-band tones) or from SIP, an
	/// INFO the app hands to [#deliverDtmf] / [#deliverInfoDtmf]. Either way the driver's detector counts
	/// them, so the patterns and timeouts apply to every caller however the phone carries DTMF. A driver
	/// that does not take SIP digits (it does not advertise [#DTMF_RELAY_PATTERN]) leaves BLADE
	/// counting them itself, against `numSignals` and the DTMF-string patterns.
	///
	/// @param patterns which of `params`' `SignalDetector.PATTERN[i]` end the collect, or
	///                 `SignalDetector.NO_PATTERN`. A pattern is a string of DTMF keys pressed in a
	///                 row (`"##"`), or an SRGS grammar where the driver supports one
	/// @param rtcs     runtime controls; may be null
	/// @param params   `PATTERN[i]` values, `INITIAL_TIMEOUT`, `INTER_SIG_TIMEOUT`, `MAX_DURATION`, ...;
	///                 or `Parameters.NO_PARAMETER`
	protected void receiveSignals(MediaGroup mediaGroup, int numSignals, Parameter[] patterns, RTC[] rtcs,
			Parameters params, Callback<SignalDetectorEvent> onCollected) throws MsControlException {
		SignalDetector detector = mediaGroup.getSignalDetector();
		// BLADE's own count of SIP digits, for a driver that does not take them: replicated with the
		// continuation, a half-entered PIN survives a failover.
		Pending pending = new Pending(onCollected, numSignals);
		pending.patterns = dtmfPatterns(patterns, params);
		Armed armed = arm(detector, COLLECT, pending);
		COLLECTORS.put(armed.key, detector);
		LAST_DETECTOR.put(armed.app.getId(), detector);
		try {
			detector.receiveSignals(numSignals, patterns, rtcs, params);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	/// The patterns of a collect that are strings of DTMF keys, by `PATTERN` index, or null when none
	/// is: what BLADE matches SIP digits against when it counts them itself. A grammar is the
	/// driver's alone.
	private static java.util.TreeMap<Integer, String> dtmfPatterns(Parameter[] patterns, Parameters params) {
		if (patterns == null || params == null) {
			return null;
		}
		java.util.TreeMap<Integer, String> out = new java.util.TreeMap<>();
		List<Parameter> all = java.util.Arrays.asList(SignalDetector.PATTERN);
		for (Parameter key : patterns) {
			int index = all.indexOf(key);
			Object value = params.get(key);
			if (index >= 0 && value instanceof String && ((String) value).matches("[0-9*#A-Da-d]+")) {
				out.put(index, ((String) value).toUpperCase(java.util.Locale.ROOT));
			}
		}
		return out.isEmpty() ? null : out;
	}

	/// @deprecated Renamed [#receiveSignals(MediaGroup, int, Callback)], after the JSR-309 call it makes.
	///             "Prompt" also names a different JSR-309 thing: `SignalDetector.PROMPT`, a prompt
	///             played while collecting.
	@Deprecated
	protected void prompt(MediaGroup mediaGroup, int numDigits, Callback<SignalDetectorEvent> onDigits)
			throws MsControlException {
		receiveSignals(mediaGroup, numDigits, onDigits);
	}

	/// The `PATTERN[0]` that hands a SignalDetector digits heard in SIP, with the digits in `PATTERN[1]`:
	/// a delivery to the collect in progress, not a new collect. A driver says it understands it by
	/// carrying this name as a factory property set to `true`
	/// ([javax.media.mscontrol.MsControlFactory#getProperties]); BLADE uses it only then, because a
	/// driver that did not know it would take it for a new collect. See [#deliverDtmf].
	public static final String DTMF_RELAY_PATTERN = "builtin:dtmf-relay";

	/// The detectors collecting on this node, by continuation key: where [#deliverDtmf] hands SIP
	/// digits. Node-local, like the live detector; on a node that took the call over after a failover
	/// there is none, and BLADE counts the digits itself.
	private static final Map<String, SignalDetector> COLLECTORS = new java.util.concurrent.ConcurrentHashMap<>();

	/// The detector each call last collected on, by app-session id: where [#deliverDtmf] hands SIP
	/// digits pressed between collects, so they wait in its signal buffer as typeahead. Node-local;
	/// an entry leaves when its app session ends ([#sessionEnded]).
	private static final Map<String, SignalDetector> LAST_DETECTOR = new java.util.concurrent.ConcurrentHashMap<>();

	/// Forget node-local media state kept for the app session `appId`. The framework calls this
	/// when an app session ends; nothing else needs to.
	public static void sessionEnded(String appId) {
		if (appId != null) {
			LAST_DETECTOR.remove(appId);
		}
	}

	/// Record the mix reaching `mediaGroup` to `destination`, then run `onComplete`.
	///
	/// A `rec:` destination is resolved through the deployment's
	/// [RecordingDestinations] first, so an application names a recording and
	/// never a path. Every other scheme is passed to the driver unchanged, so
	/// `file:` still works and needs nothing installed.
	protected void record(MediaGroup mediaGroup, URI destination, Callback<RecorderEvent> onComplete)
			throws MsControlException {
		record(mediaGroup, destination, java.util.Collections.<String, String>emptyMap(), onComplete);
	}

	/// Record, and say what the recording is.
	///
	/// `attributes` are what an access rule matches on: department, tenant,
	/// queue, agent. They are written down before the first byte of audio, so a
	/// recording is classified while it is still running and stays classified if
	/// the node dies. See [RecordingDestinations#describe] for why that ordering
	/// matters and why the media server is not the thing that writes them.
	///
	/// Describing is best effort and never fails the recording. It fails closed:
	/// attributes that did not get written match no rule that names one, so the
	/// recording is reachable only by a rule with an empty `match`. Refusing to
	/// record at all would be worse, because the alternative to a poorly labelled
	/// recording is usually no evidence.
	protected void record(MediaGroup mediaGroup, URI destination, Map<String, String> attributes,
			Callback<RecorderEvent> onComplete) throws MsControlException {
		record(mediaGroup, destination, attributes, null, Parameters.NO_PARAMETER, onComplete);
	}

	/// Record, with JSR-309's runtime controls and parameters:
	/// [Recorder#record(URI, RTC[], Parameters)] one-for-one, after BLADE resolves a `rec:`
	/// destination and writes down `attributes`, as the shorter forms do.
	///
	/// The recording ends in one [RecorderEvent#RECORD_COMPLETED]. [RecorderEvent#getDuration] is how
	/// long it ran, in milliseconds, and [javax.media.mscontrol.resource.ResourceEvent#getQualifier]
	/// says why it ended: `STOPPED` (`mediaGroup.getRecorder().stop()`, or a new `record` on the same
	/// recorder), `DURATION_EXCEEDED` (`Recorder.MAX_DURATION`), `SILENCE`, `RTC_TRIGGERED`. A
	/// recording that failed, including one the destination refused after it began, has
	/// [MediaEvent#isSuccessful] false and the media server's report in `getErrorText`. Which
	/// parameters a driver honours is the driver's: Gryphon's honours `MAX_DURATION` and
	/// `VIDEO_CODEC` (record the leg's camera instead of its voice).
	///
	/// @param attributes what the recording is, for access rules; may be null or empty
	/// @param rtcs       runtime controls; may be null
	/// @param params     `Recorder.MAX_DURATION`, `Recorder.VIDEO_CODEC`, ...; or `Parameters.NO_PARAMETER`
	protected void record(MediaGroup mediaGroup, URI destination, Map<String, String> attributes, RTC[] rtcs,
			Parameters params, Callback<RecorderEvent> onComplete) throws MsControlException {
		Recorder recorder = mediaGroup.getRecorder();
		Armed armed = arm(recorder, RECORD, new Pending(onComplete, 0));
		try {
			URI resolved = resolveDestination(destination);
			describeRecording(destination, attributes);
			recorder.record(resolved, rtcs, params);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	/// Record with no continuation and no call: what [#record(MediaGroup, URI, Map, Callback)] does
	/// to the media group (resolve the destination, describe the recording, start the recorder),
	/// for a recorder that runs where there is no SIP application session to hold a callback, such
	/// as a room on the media tier. The recorder runs until its group is stopped or released; the
	/// caller listens on the recorder itself if it needs to hear the end.
	public static void recordUnbound(MediaGroup mediaGroup, URI destination, Map<String, String> attributes)
			throws MsControlException {
		URI resolved = resolveDestination(destination);
		describeRecording(destination, attributes);
		mediaGroup.getRecorder().record(resolved, null, Parameters.NO_PARAMETER);
	}

	/// Harvest the recording's attributes from session state.
	///
	/// This is the bridge between the two halves of classifying a call. A
	/// [org.vorpal.blade.framework.v3.configuration.selectors.Selector] derives a
	/// value from the signaling and writes it to session state, which is where a
	/// `TableSelector` lands a department mapped from a dialed number or a queue.
	/// Session state dies with the call, and the access decision happens days
	/// later, so the value has to be copied onto the recording while the call is
	/// still up. That copy is this method.
	///
	/// Names absent from the session are left out rather than stored empty. A
	/// missing attribute and an attribute that is present but blank mean
	/// different things to a rule: the first matches nothing, the second matches
	/// a rule looking for blank.
	///
	/// @param app   the call's session, where selectors wrote
	/// @param names the attribute names to carry onto the recording
	/// @return the attributes that were present, never null
	public static Map<String, String> recordingAttributes(SipApplicationSession app, Collection<String> names) {
		Map<String, String> found = new LinkedHashMap<>();
		if (app == null) {
			return found;
		}

		// The call this recording belongs to, stamped on every recording rather
		// than left to the identifier. A call with a transfer produces several
		// recordings with unrelated ids, and this is what says they were one
		// call. Putting the relationship in an attribute rather than in the
		// object key means a rule can match on it like any other fact, and the
		// store needs no hierarchy to express it.
		Long vorpalId = Analytics.getVorpalId(app);
		if (vorpalId != null) {
			found.put("call", AnalyticsEventMapper.subject(vorpalId, Analytics.getCallStartedAt(app)));
		}

		if (names == null) {
			return found;
		}
		for (String name : names) {
			if (name == null) {
				continue;
			}
			Object value = app.getAttribute(name);
			if (value != null) {
				found.put(name, String.valueOf(value));
			}
		}
		return found;
	}

	/// Write the recording's attributes through the deployment's
	/// [RecordingDestinations]. Never throws: see [#record].
	private static void describeRecording(URI destination, Map<String, String> attributes) {
		RecordingDestinations destinations = RecordingDestinations.installed();
		if (destinations == null || destination == null || attributes == null || attributes.isEmpty()
				|| !RecordingDestinations.SCHEME.equals(destination.getScheme())) {
			return;
		}
		try {
			destinations.describe(destination.getSchemeSpecificPart(), attributes);
		} catch (Exception e) {
			// Loud, because a recording nobody can find later is a quiet failure
			// with a long delay before anyone notices.
			sipLogger.severe("the recording " + destination + " could not be classified, so only a rule with an "
					+ "empty match will reach it: " + e);
		}
	}

	/// The logical name of the recording for this call: `rec:<vorpalId>.<startedAt>`.
	///
	/// The identifier is the pair the rest of BLADE already uses for a call, and
	/// deliberately the same string as the CloudEvents subject and the analytics
	/// correlator, so a recording, an event on the bus and a session row all name
	/// the call identically and nothing has to be joined by guesswork later.
	///
	/// An application passes this to [#record] and never composes a path itself.
	public static URI recordingUri(SipApplicationSession app) {
		Long vorpalId = Analytics.getVorpalId(app);
		if (vorpalId == null) {
			throw new IllegalStateException("this call has no Vorpal-ID, so its recording cannot be named");
		}
		return URI.create(RecordingDestinations.SCHEME + ":"
				+ AnalyticsEventMapper.subject(vorpalId, Analytics.getCallStartedAt(app)));
	}

	/// Stop writing to the recording on `mediaGroup`, keeping it open.
	///
	/// For hold and for a PCI pause. The paused span never reaches the muxer, so
	/// it is not in the file to be found later. A transcription running on the
	/// group ([#transcribe]) pauses with it, for the same reason: a card number
	/// kept out of the audio must not be written down as text.
	///
	/// The pause is JSR-309's own [Recorder#PAUSE] action, and it counts only when the
	/// recorder confirms it with [RecorderEvent#PAUSED] before the action returns. A
	/// driver that ignores the action, or confirms later, is reported as not having
	/// paused. That errs toward telling the operator, which is the safe side for a pause
	/// taken on privacy grounds.
	///
	/// @return true if the recorder confirmed the pause. **False means the passage
	///         was recorded**, and a caller that asked for a pause on privacy grounds
	///         needs to know it did not happen.
	public static boolean pauseRecording(MediaGroup mediaGroup) {
		return setPaused(mediaGroup, true);
	}

	/// Resume writing into the same recording. See [#pauseRecording].
	public static boolean resumeRecording(MediaGroup mediaGroup) {
		return setPaused(mediaGroup, false);
	}

	private static boolean setPaused(MediaGroup mediaGroup, boolean pause) {
		if (mediaGroup == null) {
			return false;
		}
		boolean recorderPaused;
		try {
			Recorder recorder = mediaGroup.getRecorder();
			Confirmation confirmed = new Confirmation(pause ? RecorderEvent.PAUSED : RecorderEvent.RESUMED);
			recorder.addListener(confirmed);
			try {
				mediaGroup.triggerAction(pause ? Recorder.PAUSE : Recorder.RESUME);
			} finally {
				recorder.removeListener(confirmed);
			}
			recorderPaused = confirmed.seen;
			if (!recorderPaused) {
				// Loud, and not an exception. The call is not worth dropping, and
				// the operator has to learn that a pause they configured is not
				// being honoured by the driver they installed.
				sipLogger.warning(pause
						? "this JSR-309 driver's recorder did not confirm the pause, so the passage that was to be "
								+ "left out has been recorded"
						: "this JSR-309 driver's recorder did not confirm resuming, so what follows may be missing "
								+ "from the recording");
			}
		} catch (Exception e) {
			sipLogger.warning("the recorder would not " + (pause ? "pause" : "resume") + ": " + e);
			recorderPaused = false;
		}
		// The transcription follows, independently: a recorder that would not
		// pause is no reason to keep writing the words down.
		Transcription transcription = TRANSCRIPTIONS.get(mediaGroup.getURI().toString());
		if (transcription != null) {
			try {
				transcription.setPaused(pause);
			} catch (Exception e) {
				sipLogger.warning("the transcription would not " + (pause ? "pause" : "resume") + ": " + e);
			}
		}
		return recorderPaused;
	}

	/// The pattern that arms a [SignalDetector] to transcribe rather than collect DTMF.
	///
	/// JSR-309 carries speech recognition on the detector: a `receiveSignals` whose pattern names a
	/// grammar, answered with [SpeechRecognitionEvent]s. BLADE uses that door for transcription, so a
	/// driver needs nothing but the standard interfaces:
	///
	/// - [#transcribe] arms the detector with this value as `SignalDetector.PATTERN[0]`, a signal
	///   count of -1 (no end), and [SignalDetectorEvent#SIGNAL_DETECTED] enabled.
	/// - The phrases from [#expectInTranscript], one per line, ride as `PATTERN[1]`. They arrive on
	///   every arming, and a driver that can bias its recognizer toward them does.
	/// - Each utterance comes back as a `SIGNAL_DETECTED` [SpeechRecognitionEvent] whose
	///   [SpeechRecognitionEvent#getUserInput] is the utterance as JSON, in the shape of [Utterance],
	///   with `party` naming by URI the leg whose audio it was.
	/// - A driver with a fast first decode also sends it, the same way, with `"pass":"live"` in the
	///   JSON. It becomes a [TranscriberEvent.Type#LIVE_UTTERANCE].
	/// - A driver that knows when a party starts speaking sends that too, with `"pass":"onset"`, the
	///   party, and no text. It becomes a [TranscriberEvent.Type#SPEECH_STARTED].
	/// - When the arming carries [#TRANSCRIPTION_LEVELS] as `PATTERN[2]`, the driver also sends each
	///   party's audio level, the same way, with `"pass":"level"`, the party, `tap` naming the
	///   measurement, and the fields of [org.vorpal.blade.framework.v3.media.manifest.PartyLevel]. It
	///   becomes a [TranscriberEvent.Type#LEVEL]. Only an arming that asks gets levels: a framework
	///   that predates them would read one as an utterance with no words.
	/// - Everything else is a [TranscriberEvent.Type#UTTERANCE].
	/// - A pause is a `receiveSignals` whose `PATTERN[0]` is [#TRANSCRIPTION_PAUSE], and a resume is
	///   the same arming again; the driver keeps the transcription's clock across it. The end is
	///   [#TRANSCRIPTION_END]. Neither touches a digit collect on the same detector: JSR-309's
	///   [SignalDetector#STOP] and [SignalDetector#CANCEL] belong to the collect.
	///
	/// A driver that cannot transcribe refuses the pattern, and [#transcribe] returns false.
	public static final String TRANSCRIPTION_PATTERN = "builtin:transcription";

	/// `PATTERN[0]` that pauses the group's transcription. See [#TRANSCRIPTION_PATTERN].
	public static final String TRANSCRIPTION_PAUSE = "builtin:transcription-pause";

	/// `PATTERN[0]` that ends the group's transcription. See [#TRANSCRIPTION_PATTERN].
	public static final String TRANSCRIPTION_END = "builtin:transcription-end";

	/// `PATTERN[2]` of a transcription arming that asks for party levels. See [#TRANSCRIPTION_PATTERN].
	public static final String TRANSCRIPTION_LEVELS = "levels";

	/// Transcribe every party on the source `mediaGroup` is joined to, delivering each utterance to
	/// `listener` as it is heard.
	///
	/// Each party is heard separately, so every utterance arrives knowing whose it was, even when the
	/// recording is one mixed track. Utterance bounds are offsets from the moment this was called, so a
	/// transcription started beside [#record] puts its words on the recording's own clock.
	/// [#pauseRecording] pauses the transcription too: what is said during a pause is never heard, and
	/// the clock keeps running, so offsets after the pause stay true.
	///
	/// The listener is node-local and runs on a driver thread. It is not a continuation and is not
	/// stored on the application session: a transcript's durable state is what the listener wrote to
	/// the [org.vorpal.blade.framework.v3.media.manifest.TranscriptArchive], and after a failover the
	/// new node starts a transcription of its own. The group's detector is busy while a transcription
	/// runs on it, so collect DTMF on another group. The wire contract is [#TRANSCRIPTION_PATTERN].
	///
	/// @return true if transcription started. **False means nothing is being transcribed**, because
	///         the installed driver refused, and it is logged at warning so an operator who configured
	///         transcription learns the driver they installed cannot do it.
	public static boolean transcribe(MediaGroup mediaGroup, MediaEventListener<TranscriberEvent> listener) {
		return transcribe(mediaGroup, listener, false);
	}

	/// [#transcribe(MediaGroup, MediaEventListener)], and with `speechStarts` also each moment a party
	/// starts speaking ([TranscriberEvent.Type#SPEECH_STARTED]), for a listener that acts on who is
	/// talking before their words are decoded. A driver that cannot tell sends none.
	public static boolean transcribe(MediaGroup mediaGroup, MediaEventListener<TranscriberEvent> listener,
			boolean speechStarts) {
		return transcribe(mediaGroup, listener, speechStarts, false);
	}

	/// [#transcribe(MediaGroup, MediaEventListener, boolean)], and with `levels` also each party's
	/// audio level every few seconds ([TranscriberEvent.Type#LEVEL]), for a recording that must be able
	/// to tell a silent party from a quiet one. A driver that cannot measure sends none.
	public static boolean transcribe(MediaGroup mediaGroup, MediaEventListener<TranscriberEvent> listener,
			boolean speechStarts, boolean levels) {
		if (mediaGroup == null || listener == null) {
			return false;
		}
		stopTranscribing(mediaGroup);
		String key = mediaGroup.getURI().toString();
		Transcription transcription = null;
		try {
			transcription = new Transcription(mediaGroup, listener, speechStarts, levels);
			transcription.detector.addListener(transcription);
			TRANSCRIPTIONS.put(key, transcription);
			transcription.arm();
			return true;
		} catch (Exception e) {
			if (transcription != null) {
				TRANSCRIPTIONS.remove(key, transcription);
				transcription.detector.removeListener(transcription);
			}
			sipLogger.warning("this JSR-309 driver would not transcribe, so the conversation is recorded without a "
					+ "transcript: " + e);
			return false;
		}
	}

	/// Tell the transcription on `mediaGroup` which names and identifiers this call is likely to
	/// contain, so the recognizer can lean toward them. Replaces any earlier set; empty clears.
	/// Text-level correction against the same phrases is the framework's job, see
	/// [org.vorpal.blade.framework.v3.media.manifest.ContextBias], and works whatever the driver did.
	/// Returns false when nothing is transcribing on the group.
	public static boolean expectInTranscript(MediaGroup mediaGroup, Collection<String> phrases) {
		Transcription transcription = (mediaGroup == null) ? null
				: TRANSCRIPTIONS.get(mediaGroup.getURI().toString());
		if (transcription == null) {
			return false;
		}
		try {
			transcription.expect(phrases);
			return true;
		} catch (Exception e) {
			sipLogger.warning("the transcription would not take the expected phrases: " + e);
			return false;
		}
	}

	/// Stop transcribing on `mediaGroup` and take the listener off. Safe when nothing was transcribing.
	public static void stopTranscribing(MediaGroup mediaGroup) {
		Transcription transcription = (mediaGroup == null) ? null
				: TRANSCRIPTIONS.remove(mediaGroup.getURI().toString());
		if (transcription == null) {
			return;
		}
		transcription.detector.removeListener(transcription);
		try {
			transcription.send(TRANSCRIPTION_END);
		} catch (Exception e) {
			sipLogger.warning("the transcription would not stop: " + e);
		}
	}

	/// Transcriptions running on this node, by media group URI. Node-local, like the listeners they
	/// carry; an entry leaves when the application stops transcribing.
	private static final java.util.concurrent.ConcurrentHashMap<String, Transcription> TRANSCRIPTIONS =
			new java.util.concurrent.ConcurrentHashMap<>();

	/// One transcription: a group's detector armed with [#TRANSCRIPTION_PATTERN], and the listener that
	/// turns each [SpeechRecognitionEvent] into the application's [TranscriberEvent].
	private static final class Transcription implements MediaEventListener<SignalDetectorEvent> {
		private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
				new com.fasterxml.jackson.databind.ObjectMapper().configure(
						com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

		final MediaGroup group;
		final SignalDetector detector;
		private final MediaEventListener<TranscriberEvent> listener;
		private final boolean speechStarts;
		private final boolean levels;
		private volatile java.util.List<String> phrases = java.util.Collections.emptyList();
		private volatile boolean paused;

		Transcription(MediaGroup group, MediaEventListener<TranscriberEvent> listener, boolean speechStarts,
				boolean levels) throws MsControlException {
			this.group = group;
			this.detector = group.getSignalDetector();
			this.listener = listener;
			this.speechStarts = speechStarts;
			this.levels = levels;
		}

		void arm() throws MsControlException {
			Parameters p = group.createParameters();
			p.put(SignalDetector.PATTERN[0], TRANSCRIPTION_PATTERN);
			if (!phrases.isEmpty()) {
				p.put(SignalDetector.PATTERN[1], String.join("\n", phrases));
			}
			if (levels) {
				p.put(SignalDetector.PATTERN[2], TRANSCRIPTION_LEVELS);
			}
			p.put(SignalDetector.ENABLED_EVENTS,
					new javax.media.mscontrol.EventType[] { SignalDetectorEvent.SIGNAL_DETECTED });
			detector.receiveSignals(-1, new javax.media.mscontrol.Parameter[] { SignalDetector.PATTERN[0] }, null, p);
		}

		void expect(Collection<String> expected) throws MsControlException {
			java.util.List<String> next = new java.util.ArrayList<>();
			if (expected != null) {
				for (String phrase : expected) {
					if (phrase != null && !phrase.trim().isEmpty()) {
						next.add(phrase.trim());
					}
				}
			}
			phrases = next;
			if (!paused) {
				arm();
			}
		}

		void setPaused(boolean pause) throws MsControlException {
			if (pause == paused) {
				return;
			}
			paused = pause;
			if (pause) {
				send(TRANSCRIPTION_PAUSE);
			} else {
				arm();
			}
		}

		/// A transcription command: a `receiveSignals` with `command` as `PATTERN[0]` and nothing else.
		void send(String command) throws MsControlException {
			Parameters p = group.createParameters();
			p.put(SignalDetector.PATTERN[0], command);
			detector.receiveSignals(-1, new javax.media.mscontrol.Parameter[] { SignalDetector.PATTERN[0] }, null, p);
		}

		@Override
		public void onEvent(SignalDetectorEvent event) {
			if (!(event instanceof SpeechRecognitionEvent)
					|| !SignalDetectorEvent.SIGNAL_DETECTED.equals(event.getEventType())) {
				return;
			}
			Utterance utterance;
			TranscriberEvent.Type type;
			try {
				com.fasterxml.jackson.databind.JsonNode tree = JSON.readTree(((SpeechRecognitionEvent) event).getUserInput());
				switch (tree.path("pass").asText("")) {
				case "live":
					type = TranscriberEvent.Type.LIVE_UTTERANCE;
					break;
				case "onset":
					if (!speechStarts) {
						return;
					}
					type = TranscriberEvent.Type.SPEECH_STARTED;
					break;
				case "level":
					if (levels) {
						Utterance party = new Utterance();
						party.setParty(tree.path("party").asText(null));
						org.vorpal.blade.framework.v3.media.manifest.PartyLevel level =
								new org.vorpal.blade.framework.v3.media.manifest.PartyLevel();
						level.setParty(party.getParty());
						level.setHeardMillis(tree.path("heardMillis").asLong(0));
						level.setLevelDbfs(tree.path("levelDbfs").asDouble(level.getLevelDbfs()));
						level.setSpeechMillis(tree.path("speechMillis").asLong(0));
						level.setSpeechDbfs(tree.path("speechDbfs").asDouble(level.getSpeechDbfs()));
						level.setPeakDbfs(tree.path("peakDbfs").asDouble(level.getPeakDbfs()));
						listener.onEvent(new Heard(event.getSource(), party, TranscriberEvent.Type.LEVEL, level,
								tree.path("tap").asText(party.getParty())));
					}
					return;
				default:
					type = TranscriberEvent.Type.UTTERANCE;
					break;
				}
				if (tree instanceof com.fasterxml.jackson.databind.node.ObjectNode) {
					((com.fasterxml.jackson.databind.node.ObjectNode) tree).remove("pass");
				}
				utterance = JSON.treeToValue(tree, Utterance.class);
			} catch (Exception e) {
				sipLogger.warning("an utterance from the JSR-309 driver could not be read and was dropped: " + e);
				return;
			}
			listener.onEvent(new Heard(event.getSource(), utterance, type));
		}
	}

	/// An utterance as the application's listener receives it.
	private static final class Heard implements TranscriberEvent {
		private final SignalDetector source;
		private final Utterance utterance;
		private final TranscriberEvent.Type type;
		private final org.vorpal.blade.framework.v3.media.manifest.PartyLevel level;
		private final String levelSource;

		Heard(SignalDetector source, Utterance utterance, TranscriberEvent.Type type) {
			this(source, utterance, type, null, null);
		}

		Heard(SignalDetector source, Utterance utterance, TranscriberEvent.Type type,
				org.vorpal.blade.framework.v3.media.manifest.PartyLevel level, String levelSource) {
			this.source = source;
			this.utterance = utterance;
			this.type = type;
			this.level = level;
			this.levelSource = levelSource;
		}

		@Override
		public org.vorpal.blade.framework.v3.media.manifest.PartyLevel getLevel() {
			return level;
		}

		@Override
		public String getLevelSource() {
			return levelSource;
		}

		@Override
		public Utterance getUtterance() {
			return utterance;
		}

		@Override
		public SignalDetector getSource() {
			return source;
		}

		@Override
		public javax.media.mscontrol.EventType getEventType() {
			return type;
		}

		@Override
		public boolean isSuccessful() {
			return true;
		}

		@Override
		public javax.media.mscontrol.MediaErr getError() {
			return MediaEvent.NO_ERROR;
		}

		@Override
		public String getErrorText() {
			return null;
		}
	}

	/// The pattern that arms a [SignalDetector] to score voices rather than collect DTMF.
	///
	/// The same door as [#TRANSCRIPTION_PATTERN], and on the same detector, so a driver needs nothing
	/// but the standard interfaces:
	///
	/// - [#assessVoice] arms the detector with this value as `SignalDetector.PATTERN[0]` and the URIs
	///   of the legs to score, one per line, as `PATTERN[1]`; none means every party.
	/// - Each scored window comes back as a `SIGNAL_DETECTED` [SignalDetectorEvent] that is not a
	///   [SpeechRecognitionEvent], whose [SignalDetectorEvent#getSignalString] is JSON:
	///   `{"party":"<leg URI>","score":0.93,"model":"<name>","offsetMillis":41000}`.
	/// - The assessment runs until the group is released. It is not paused with the recording,
	///   because nothing it hears is kept.
	///
	/// A driver that cannot score voices refuses the pattern, and [#assessVoice] returns false.
	public static final String VOICE_ASSESSMENT_PATTERN = "builtin:voice-assessment";

	/// Score the voices of `parties` on the source `mediaGroup` is joined to, delivering each
	/// scored window to `listener`. An empty `parties` scores everyone.
	///
	/// The listener is node-local and runs on a driver thread, like a transcription's; see
	/// [#transcribe]. It can run beside a transcription on the same group.
	///
	/// @return true if the assessment started. False means no voice is being scored, because the
	///         installed driver refused, and it is logged at warning.
	public static boolean assessVoice(MediaGroup mediaGroup, Collection<URI> parties,
			MediaEventListener<VoiceAssessmentEvent> listener) {
		if (mediaGroup == null || listener == null) {
			return false;
		}
		stopAssessingVoice(mediaGroup);
		String key = mediaGroup.getURI().toString();
		Assessment assessment = null;
		try {
			assessment = new Assessment(mediaGroup, listener);
			assessment.detector.addListener(assessment);
			ASSESSMENTS.put(key, assessment);
			Parameters p = mediaGroup.createParameters();
			p.put(SignalDetector.PATTERN[0], VOICE_ASSESSMENT_PATTERN);
			if (parties != null && !parties.isEmpty()) {
				StringBuilder lines = new StringBuilder();
				for (URI party : parties) {
					if (party != null) {
						lines.append(party).append('\n');
					}
				}
				p.put(SignalDetector.PATTERN[1], lines.toString().trim());
			}
			p.put(SignalDetector.ENABLED_EVENTS,
					new javax.media.mscontrol.EventType[] { SignalDetectorEvent.SIGNAL_DETECTED });
			assessment.detector.receiveSignals(-1, new javax.media.mscontrol.Parameter[] { SignalDetector.PATTERN[0] },
					null, p);
			return true;
		} catch (Exception e) {
			if (assessment != null) {
				ASSESSMENTS.remove(key, assessment);
				assessment.detector.removeListener(assessment);
			}
			sipLogger.warning("this JSR-309 driver would not score voices: " + e);
			return false;
		}
	}

	/// Stop delivering scored windows from `mediaGroup`. Safe when nothing was being assessed. The
	/// driver's scoring itself ends when the group is released.
	public static void stopAssessingVoice(MediaGroup mediaGroup) {
		Assessment assessment = (mediaGroup == null) ? null : ASSESSMENTS.remove(mediaGroup.getURI().toString());
		if (assessment != null) {
			assessment.detector.removeListener(assessment);
		}
	}

	/// Assessments running on this node, by media group URI. Node-local, like [#TRANSCRIPTIONS].
	private static final java.util.concurrent.ConcurrentHashMap<String, Assessment> ASSESSMENTS =
			new java.util.concurrent.ConcurrentHashMap<>();

	/// One assessment: the listener that turns each scored window into a [VoiceAssessmentEvent].
	private static final class Assessment implements MediaEventListener<SignalDetectorEvent> {
		private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

		final SignalDetector detector;
		private final MediaEventListener<VoiceAssessmentEvent> listener;

		Assessment(MediaGroup group, MediaEventListener<VoiceAssessmentEvent> listener) throws MsControlException {
			this.detector = group.getSignalDetector();
			this.listener = listener;
		}

		@Override
		public void onEvent(SignalDetectorEvent event) {
			if (event instanceof SpeechRecognitionEvent
					|| !SignalDetectorEvent.SIGNAL_DETECTED.equals(event.getEventType())) {
				return;
			}
			String json = event.getSignalString();
			if (json == null || !json.trim().startsWith("{")) {
				return;
			}
			try {
				com.fasterxml.jackson.databind.JsonNode tree = JSON.readTree(json);
				if (!tree.has("score")) {
					return;
				}
				listener.onEvent(new Scored(event.getSource(), tree.path("party").asText(null),
						tree.path("score").asDouble(), tree.path("model").asText(null),
						tree.path("offsetMillis").asLong(0)));
			} catch (Exception e) {
				sipLogger.warning("a voice score from the JSR-309 driver could not be read and was dropped: " + e);
			}
		}
	}

	/// A scored window as the application's listener receives it.
	private static final class Scored implements VoiceAssessmentEvent {
		private final SignalDetector source;
		private final String party;
		private final double score;
		private final String model;
		private final long offsetMillis;

		Scored(SignalDetector source, String party, double score, String model, long offsetMillis) {
			this.source = source;
			this.party = party;
			this.score = score;
			this.model = model;
			this.offsetMillis = offsetMillis;
		}

		@Override
		public String getParty() {
			return party;
		}

		@Override
		public double getScore() {
			return score;
		}

		@Override
		public String getModel() {
			return model;
		}

		@Override
		public long getOffsetMillis() {
			return offsetMillis;
		}

		@Override
		public SignalDetector getSource() {
			return source;
		}

		@Override
		public javax.media.mscontrol.EventType getEventType() {
			return VoiceAssessmentEvent.Type.ASSESSED;
		}

		@Override
		public boolean isSuccessful() {
			return true;
		}

		@Override
		public javax.media.mscontrol.MediaErr getError() {
			return MediaEvent.NO_ERROR;
		}

		@Override
		public String getErrorText() {
			return null;
		}
	}

	/// The name of a **new conversation** within this call.
	///
	/// One call can hold several conversations. A transfer replaces the party on
	/// the far side, and who may hear what changes at that instant, so the
	/// recording changes with it: the application stops the current recording,
	/// releases its destination, and starts a new one named by this.
	///
	/// ## Why a whole recording and not a marked span
	///
	/// A conversation boundary is the line at which the answer to "who may hear
	/// this" changes. Making it a boundary between two recordings lets the
	/// existing per-recording decision do all the work: a billing reviewer is
	/// granted the billing conversation and refused the support one that preceded
	/// it, with an audit record for each. Keeping one recording and marking spans
	/// inside it would mean authorizing a time range and serving a clipped
	/// stream, which is a second access-control mechanism to get right.
	///
	/// This is not the timed chunking that was removed. That split on a clock,
	/// which served no listener and existed only to bound a credential's life.
	/// This splits on the only boundary that means anything to a reviewer.
	///
	/// ## Nothing about this reaches the media server
	///
	/// The media server is told to stop writing here and start writing there. It
	/// has no notion of a conversation, a transfer, or a department, and needs
	/// none. Deciding where one conversation ends is the application's job,
	/// because the application is the only party that knows what the call means.
	///
	/// ## How conversations of one call are found together
	///
	/// Not by the identifier, which is flat and unique per conversation, but by
	/// the `call` attribute that [#recordingAttributes] stamps on every
	/// recording. The relationship is data the policy can match on rather than a
	/// shape in an object key, so a rule can name the call as readily as the
	/// conversation, and the store needs no hierarchy to express it.
	///
	/// The application must release the previous destination at the boundary. A
	/// capability outlives its recording otherwise, until its backstop expiry.
	public static URI conversationUri(SipApplicationSession app) {
		Long vorpalId = Analytics.getVorpalId(app);
		if (vorpalId == null) {
			throw new IllegalStateException("this call has no Vorpal-ID, so its conversation cannot be named");
		}
		return URI.create(RecordingDestinations.SCHEME + ":"
				+ AnalyticsEventMapper.subject(vorpalId, new java.util.Date()));
	}

	/// Release the destination for a recording that has stopped.
	///
	/// Best effort by design: it runs during teardown, where a destination that
	/// outlives its recording is a small bounded problem and an exception is not.
	public static void releaseRecording(URI destination) {
		RecordingDestinations destinations = RecordingDestinations.installed();
		if (destinations == null || destination == null
				|| !RecordingDestinations.SCHEME.equals(destination.getScheme())) {
			return;
		}
		try {
			destinations.release(destination.getSchemeSpecificPart());
		} catch (RuntimeException e) {
			sipLogger.warning("could not release the recording destination for " + destination + ": " + e);
		}
	}

	private static URI resolveDestination(URI destination) throws MsControlException {
		if (destination == null || !RecordingDestinations.SCHEME.equals(destination.getScheme())) {
			return destination;
		}
		RecordingDestinations destinations = RecordingDestinations.installed();
		if (destinations == null) {
			throw new MsControlException("a " + RecordingDestinations.SCHEME
					+ ": destination needs a RecordingDestinations on the classpath");
		}
		try {
			String resolved = destinations.resolve(destination.getSchemeSpecificPart());
			if (resolved == null || resolved.isEmpty()) {
				throw new MsControlException("no destination was produced for " + destination);
			}
			return URI.create(resolved);
		} catch (MsControlException e) {
			throw e;
		} catch (Exception e) {
			throw new MsControlException("could not resolve " + destination, e);
		}
	}

	/// Ask the media server to offer **first**, and run `onOffer` when its offer is ready. The SDP is
	/// on the event: [SdpPortManagerEvent#getMediaServerSdp].
	///
	/// This is the mirror of [#processOffer] and it is what two things need:
	///
	/// - **Late media**: an INVITE arrives with no SDP, so the offer must go out in the `200 OK`
	///   and the caller's answer comes back in the `ACK`, for [#processAnswer].
	/// - **Dropping the media server into a call that is already up**: a browser-to-browser call
	///   being escalated to recording or conferencing has to be re-offered from the media server,
	///   because the two endpoints' media is encrypted directly to each other and cannot be tapped.
	///
	/// Completion arrives as [SdpPortManagerEvent#OFFER_GENERATED].
	protected void generateOffer(NetworkConnection networkConnection, Callback<SdpPortManagerEvent> onOffer)
			throws MsControlException {
		SdpPortManager sdp = networkConnection.getSdpPortManager();
		Armed armed = arm(sdp, SDP, new Pending(onOffer, 0));
		try {
			sdp.generateSdpOffer();
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
		captureRecovery(appOf(networkConnection.getMediaSession()), networkConnection.getMediaSession());
	}

	/// Feed the peer's answer to an offer this media server generated, and run `onProcessed` once the
	/// negotiation is complete ([SdpPortManagerEvent#ANSWER_PROCESSED]).
	protected void processAnswer(NetworkConnection networkConnection, byte[] peerAnswer,
			Callback<SdpPortManagerEvent> onProcessed) throws MsControlException {
		SdpPortManager sdp = networkConnection.getSdpPortManager();
		Armed armed = arm(sdp, SDP, new Pending(onProcessed, 0));
		try {
			sdp.processSdpAnswer(peerAnswer);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	/// @deprecated The media verbs take and return SDP; how it travels is the application's. Compose
	///             [#generateOffer], [#sendResponse] and [#processAnswer], checking each event's
	///             [MediaEvent#isSuccessful]; this one never reports a media failure.
	@Deprecated
	protected void answerWithLateMedia(SipServletRequest invite, NetworkConnection nc,
			Callback<SipServletRequest> onNegotiated) throws MsControlException {
		answerWithLateMedia(invite, nc, null, onNegotiated);
	}

	/// @deprecated See [#answerWithLateMedia(SipServletRequest, NetworkConnection, Callback)]. Its
	///             ACK continuation holds the live `nc`, which only the node that answered can use:
	///             a call that fails over between the `200 OK` and the `ACK` cannot finish the
	///             negotiation. A continuation of your own should hold ids, not JSR-309 objects.
	@Deprecated
	protected void answerWithLateMedia(SipServletRequest invite, NetworkConnection nc,
			Callback<SipServletResponse> onAnswering, Callback<SipServletRequest> onNegotiated)
			throws MsControlException {
		generateOffer(nc, offered -> {
			SipServletResponse ok = invite.createResponse(200);
			ok.setContent(offered.getMediaServerSdp(), "application/sdp");
			if (onAnswering != null) {
				onAnswering.accept(ok);
			}
			sendResponse(ok, ack -> {
				byte[] answer = sdpOf(ack);
				if (answer != null) {
					processAnswer(nc, answer, processed -> {
						if (onNegotiated != null) {
							onNegotiated.accept(ack);
						}
					});
				} else if (onNegotiated != null) {
					onNegotiated.accept(ack);
				}
			});
		});
	}

	/// @deprecated Says "no body", not "no offer": an INVITE whose only body is not SDP (ISUP from
	///             a gateway) is not an offer either. Write `sdpOf(invite) == null`.
	@Deprecated
	protected static boolean isLateMedia(SipServletRequest request) throws IOException {
		return sdpOf(request) == null;
	}

	/// The SDP a message carries, or null when it carries none: the body when it is
	/// `application/sdp`, or the `application/sdp` part of a `multipart/*` body (nested ones
	/// included), such as an INVITE with a location (PIDF-LO), recording metadata or ISUP beside its
	/// offer. This is what the SDP
	/// verbs ([#processOffer], [#processAnswer]) take; an INVITE where this is null is late media.
	///
	/// @throws IOException when the body cannot be read: an unreadable offer is an error, never "no
	///                     offer"
	public static byte[] sdpOf(javax.servlet.sip.SipServletMessage message) throws IOException {
		String type = message.getContentType();
		byte[] raw = message.getRawContent();
		if (type == null || raw == null || raw.length == 0) {
			return null;
		}
		String t = type.toLowerCase(java.util.Locale.ROOT);
		if (t.startsWith(SDP_TYPE)) {
			return raw;
		}
		if (t.startsWith("multipart/")) {
			String sdp = sdpIn(new String(raw, StandardCharsets.UTF_8), type, 0);
			return (sdp == null) ? null : sdp.getBytes(StandardCharsets.UTF_8);
		}
		return null;
	}

	/// The `application/sdp` part of a multipart `body`, searching a multipart nested inside it
	/// (`multipart/alternative` inside `multipart/mixed`) up to three levels down.
	private static String sdpIn(String body, String type, int depth) {
		for (org.vorpal.blade.framework.v3.crud.MimeHelper.MimePart part : org.vorpal.blade.framework.v3.crud.MimeHelper
				.parseParts(body, type)) {
			String partType = part.getContentType();
			if (partType == null || part.body == null || part.body.isEmpty()) {
				continue;
			}
			String pt = partType.toLowerCase(java.util.Locale.ROOT);
			if (pt.startsWith(SDP_TYPE)) {
				// The parser strips a part's trailing line ends; every SDP line ends in one.
				return part.body.endsWith("\n") ? part.body : part.body + "\r\n";
			}
			if (pt.startsWith("multipart/") && depth < 2) {
				String nested = sdpIn(part.body, partType, depth + 1);
				if (nested != null) {
					return nested;
				}
			}
		}
		return null;
	}

	private static final String SDP_TYPE = "application/sdp";

	/// A message's body as bytes, whatever its type, or null when there is none. For the SDP, use
	/// [#sdpOf]: this returns a multipart body whole.
	///
	/// @throws IOException when the body cannot be read
	protected static byte[] rawContent(javax.servlet.sip.SipServletMessage message) throws IOException {
		byte[] bytes = message.getRawContent();
		return (bytes == null || bytes.length == 0) ? null : bytes;
	}

	/// Feed the far end's offer to the media server, and run `onAnswer` when its answer is ready
	/// ([SdpPortManagerEvent#ANSWER_GENERATED]; the answer is [SdpPortManagerEvent#getMediaServerSdp]).
	/// A failure arrives in the same event ([MediaEvent#isSuccessful], [MediaEvent#getError]).
	protected void processOffer(NetworkConnection networkConnection, byte[] callerSdpOffer,
			Callback<SdpPortManagerEvent> onAnswer) throws MsControlException {
		SdpPortManager sdp = networkConnection.getSdpPortManager();
		Armed armed = arm(sdp, SDP, new Pending(onAnswer, 0));
		try {
			sdp.processSdpOffer(callerSdpOffer);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
		// The anchor now exists on the media server (processSdpOffer created the pipeline + dialog).
		// Refresh the failover recovery record so a node that takes over between now and the next
		// verb can still reclaim, and release, the running media. Closes the leak window.
		captureRecovery(appOf(networkConnection.getMediaSession()), networkConnection.getMediaSession());
	}

	/// @deprecated Renamed [#processOffer], after the JSR-309 call it makes
	///             (`SdpPortManager.processSdpOffer`).
	@Deprecated
	protected void offer(NetworkConnection networkConnection, byte[] callerSdpOffer,
			Callback<SdpPortManagerEvent> onAnswer) throws MsControlException {
		processOffer(networkConnection, callerSdpOffer, onAnswer);
	}

	/// Join two media endpoints, such as a caller's [NetworkConnection] to a conference
	/// [javax.media.mscontrol.mixer.MediaMixer]: [Joinable#join] one-for-one, complete when it
	/// returns. `direction` is from `from`'s side: `SEND` is media from `from` to `to`.
	///
	/// A mixer and its legs share one [MediaSession]; bind each caller's leg to its own app
	/// session with [#bindMediaObject] before using the other verbs on it.
	protected void join(Joinable from, Joinable.Direction direction, Joinable to)
			throws MsControlException {
		from.join(direction, to);
	}

	/// Join, then run `onJoined`: [Joinable#joinInitiate] one-for-one. The join ends in one
	/// [JoinEvent#JOINED]; a join that failed has [MediaEvent#isSuccessful] false and says why
	/// ([JoinEvent#TOO_MANY_JOINEES], [JoinEvent#NO_TRANSCODER], or the driver's `getErrorText`).
	///
	/// @param from a [NetworkConnection], [MediaGroup] or [javax.media.mscontrol.mixer.MediaMixer]:
	///             the side whose events complete the join
	protected void join(Joinable from, Joinable.Direction direction, Joinable to, Callback<JoinEvent> onJoined)
			throws MsControlException {
		Armed armed = armJoin(from, JOIN, new Pending(onJoined, 0));
		try {
			from.joinInitiate(direction, to, null);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	/// Undo a join, both directions: [Joinable#unjoin] one-for-one, complete when it returns.
	protected void unjoin(Joinable from, Joinable to) throws MsControlException {
		from.unjoin(to);
	}

	/// Undo a join, then run `onUnjoined`: [Joinable#unjoinInitiate] one-for-one, ending in one
	/// [JoinEvent#UNJOINED].
	protected void unjoin(Joinable from, Joinable to, Callback<JoinEvent> onUnjoined) throws MsControlException {
		Armed armed = armJoin(from, UNJOIN, new Pending(onUnjoined, 0));
		try {
			from.unjoinInitiate(to, null);
		} catch (MsControlException | RuntimeException e) {
			armed.withdraw();
			throw e;
		}
	}

	// =========================================================== out-of-band DTMF

	/// Deliver out-of-band DTMF (digits that arrived in the signaling plane, typically a SIP INFO) to
	/// `app`'s pending [#receiveSignals].
	///
	/// The digits go to the driver's SignalDetector ([#DTMF_RELAY_PATTERN]), which counts them with the
	/// media's own, against the collect's patterns and timeouts, and ends it with its own event. When
	/// the driver does not take them, or the detector is on another node, BLADE counts them itself,
	/// with the same endings: the digit count, or a pattern that is a string of DTMF keys
	/// (`PATTERN_MATCHING[i]`). The continuation runs with an event BLADE builds. Timeouts and
	/// grammars are the driver's alone.
	///
	/// Between collects, the digits go to the detector the call last collected on, where the driver
	/// keeps them in its signal buffer for the next collect (JSR-309's typeahead).
	///
	/// Returns true if a collect, or the last detector's buffer, took the digits; false if neither did. `digits` is the
	/// raw DTMF string, e.g. `"5"` or `"1234"`. Call it holding `app`'s lock, as a SIP callflow does.
	public static boolean deliverDtmf(SipApplicationSession app, String digits) {
		if (app == null || digits == null || digits.isEmpty()) {
			return false;
		}
		String key = pendingCollect(app);
		if (key == null) {
			// Between collects: typeahead for the detector this call last collected on.
			SignalDetector last = LAST_DETECTOR.get(app.getId());
			if (last == null || !relaysDigits()) {
				return false;
			}
			try {
				relay(last, digits);
				return true;
			} catch (MsControlException | RuntimeException e) {
				LAST_DETECTOR.remove(app.getId(), last); // released with its group
				return false;
			}
		}
		SignalDetector detector = COLLECTORS.get(key);
		if (detector != null && relaysDigits()) {
			try {
				relay(detector, digits);
				return true;
			} catch (MsControlException | RuntimeException e) {
				sipLogger.warning("MediaCallflow: the SignalDetector refused SIP digits, so BLADE counts them: " + e);
			}
		}
		// BLADE counts: the same endings the driver's detector would give, against the collect's
		// count and its DTMF-string patterns. Digits past the ending are dropped (no buffer here).
		List<Pending> queue = queue(app, key);
		Pending collecting = queue.get(0);
		StringBuilder collected = new StringBuilder(collecting.heard);
		for (int i = 0; i < digits.length(); i++) {
			collected.append(Character.toUpperCase(digits.charAt(i)));
			if (collecting.patterns != null) {
				for (Map.Entry<Integer, String> pattern : collecting.patterns.entrySet()) {
					if (collected.toString().endsWith(pattern.getValue())) {
						completeCollect(app, key, new CollectedDigits(collected.toString(),
								SignalDetectorEvent.PATTERN_MATCHING[pattern.getKey()], pattern.getKey()));
						return true;
					}
				}
			}
			if (collecting.wanted > 0 && collected.length() >= collecting.wanted) {
				completeCollect(app, key, new CollectedDigits(collected.toString(),
						SignalDetectorEvent.NUM_SIGNALS_DETECTED, -1));
				return true;
			}
		}
		collecting.heard = collected.toString();
		app.setAttribute(key, new ArrayList<>(queue)); // replicate the digits heard so far
		return true;
	}

	/// Hand `digits` to `detector` as heard in SIP ([#DTMF_RELAY_PATTERN]).
	private static void relay(SignalDetector detector, String digits) throws MsControlException {
		Parameters relay = ((MediaGroup) detector.getContainer()).createParameters();
		relay.put(SignalDetector.PATTERN[0], DTMF_RELAY_PATTERN);
		relay.put(SignalDetector.PATTERN[1], digits);
		detector.receiveSignals(0, SignalDetector.NO_PATTERN, null, relay);
	}

	/// Whether the installed driver takes SIP digits on its SignalDetector ([#DTMF_RELAY_PATTERN]).
	private static boolean relaysDigits() {
		MsControlFactory factory = msControlFactory;
		return factory != null && factory.getProperties() != null
				&& "true".equals(factory.getProperties().getProperty(DTMF_RELAY_PATTERN));
	}

	/// The continuation key of the collect `app` is waiting on, or null when none is.
	private static String pendingCollect(SipApplicationSession app) {
		String suffix = ":" + COLLECT;
		java.util.Iterator<String> names = app.getAttributeNames();
		while (names.hasNext()) {
			String name = names.next();
			if (name.startsWith(MEDIA_CB_) && name.endsWith(suffix) && !queue(app, name).isEmpty()) {
				return name;
			}
		}
		return null;
	}

	/// Run the oldest pending collect's continuation with `digits`.
	@SuppressWarnings("unchecked")
	private static void completeCollect(SipApplicationSession app, String key, CollectedDigits done) {
		Pending collect = dequeue(app, key);
		if (collect != null) {
			((Callback<SignalDetectorEvent>) collect.callback).accept(done);
		}
	}

	/// The completion BLADE hands a collect that out-of-band digits finished. It has no source: the
	/// detector is a live object on whichever node armed it, and the digits came from SIP.
	private static final class CollectedDigits implements SignalDetectorEvent {
		private final String digits;
		private final javax.media.mscontrol.Qualifier qualifier;
		private final int patternIndex;

		CollectedDigits(String digits, javax.media.mscontrol.Qualifier qualifier, int patternIndex) {
			this.digits = digits;
			this.qualifier = qualifier;
			this.patternIndex = patternIndex;
		}

		@Override
		public String getSignalString() {
			return digits;
		}

		@Override
		public javax.media.mscontrol.Value[] getSignalBuffer() {
			return new javax.media.mscontrol.Value[0];
		}

		@Override
		public int getPatternIndex() {
			return patternIndex;
		}

		@Override
		public javax.media.mscontrol.Qualifier getQualifier() {
			return qualifier;
		}

		@Override
		public javax.media.mscontrol.resource.Trigger getRTCTrigger() {
			return null;
		}

		@Override
		public SignalDetector getSource() {
			return null;
		}

		@Override
		public javax.media.mscontrol.EventType getEventType() {
			return SignalDetectorEvent.RECEIVE_SIGNALS_COMPLETED;
		}

		@Override
		public boolean isSuccessful() {
			return true;
		}

		@Override
		public javax.media.mscontrol.MediaErr getError() {
			return MediaEvent.NO_ERROR;
		}

		@Override
		public String getErrorText() {
			return null;
		}
	}

	/// Extract the DTMF from a SIP INFO request and [#deliverDtmf] it to the call's SignalDetector. A
	/// media app routes in-dialog INFO here from its servlet's INFO callflow; the app still owns the
	/// INFO's SIP response. Returns true if a digit was delivered to an armed detector, false for
	/// non-DTMF INFO (a video keyframe request, say) and when nothing is collecting. An app that needs
	/// to tell those two apart calls the halves itself: [#parseDtmf], then [#deliverDtmf].
	public static boolean deliverInfoDtmf(SipServletRequest info) throws IOException {
		if (info == null) {
			return false;
		}
		String digits = parseDtmf(info.getContentType(), info.getContent());
		return digits != null && deliverDtmf(info.getApplicationSession(), digits);
	}

	/// Send a DTMF digit out of band, as a SIP `INFO` carrying `application/dtmf-relay`, and ignore
	/// the far end's response. See [#sendInfoDtmf(SipSession, String, int, Callback)], which hears it.
	///
	/// @throws ServletException when the INFO cannot be created or sent
	/// @throws IOException      when the INFO cannot be sent
	public void sendInfoDtmf(SipSession session, String digit, int duration) throws ServletException, IOException {
		sendInfoDtmf(session, digit, duration, response -> {
		});
	}

	/// Send a DTMF digit out of band, as a SIP `INFO` carrying `application/dtmf-relay`, then run
	/// `onResponse` with the far end's response. The send half of [#deliverInfoDtmf].
	///
	/// Out of band because a digit cannot always go in the media: JSR-309 emits tones through
	/// `MediaGroup.getSignalGenerator()`, a driver without one throws, and a call relayed peer to peer
	/// has no media session to inject into. The INFO rides the SIP dialog either way.
	///
	/// A far end that will not take INFO digits says so in its response (415, 488, 501 and the like);
	/// what to do then is the application's. The body is the `Signal=`/`Duration=` format
	/// [#parseDtmf] reads back:
	///
	/// ```
	/// Signal=5
	/// Duration=250
	/// ```
	///
	/// @param session    the dialog to send on, facing the party that should hear the tone; must be
	///                   confirmed
	/// @param digit      one of `0`-`9`, `*`, `#`, `A`-`D`
	/// @param duration   tone duration in milliseconds, as advertised to the far end
	/// @param onResponse the far end's response
	/// @throws ServletException when the INFO cannot be created or sent
	/// @throws IOException      when the INFO cannot be sent
	public void sendInfoDtmf(SipSession session, String digit, int duration, Callback<SipServletResponse> onResponse)
			throws ServletException, IOException {
		SipServletRequest info = session.createRequest(INFO);
		info.setContent(("Signal=" + digit + "\r\nDuration=" + duration + "\r\n").getBytes(StandardCharsets.US_ASCII),
				"application/dtmf-relay");
		sendRequest(info, onResponse);
	}

	/// Parse the DTMF string from an INFO body. Handles the two carriages seen in the field:
	/// `application/dtmf-relay` (the de-facto Cisco format: `Signal=<d>` lines, with `10`/`11`
	/// sometimes standing in for `*`/`#`) and `application/dtmf` (the bare digit). Returns null if the
	/// content is neither. This is not an IETF-standardized format; it matches what gateways send.
	/// Public so a media app can reuse the parse without also delivering (e.g. to log or gate on a
	/// digit); [#deliverInfoDtmf] is the one-call parse-and-deliver path.
	public static String parseDtmf(String contentType, Object content) {
		if (contentType == null || content == null) {
			return null;
		}
		String ct = contentType.toLowerCase();
		String body = (content instanceof byte[])
				? new String((byte[]) content, StandardCharsets.US_ASCII)
				: content.toString();
		if (ct.startsWith("application/dtmf-relay")) {
			for (String line : body.split("\\r?\\n")) {
				int eq = line.indexOf('=');
				if (eq > 0 && line.substring(0, eq).trim().equalsIgnoreCase("Signal")) {
					return normalizeSignal(line.substring(eq + 1).trim());
				}
			}
			return null;
		}
		if (ct.startsWith("application/dtmf")) {
			return normalizeSignal(body.trim());
		}
		return null;
	}

	/// Normalize one signaled DTMF token to its digit character. Passes through `0`-`9`, `*`, `#`,
	/// `A`-`D`; maps the numeric `10`/`11` encodings to `*`/`#`. Null/empty → null.
	private static String normalizeSignal(String s) {
		if (s == null || s.isEmpty()) {
			return null;
		}
		switch (s) {
		case "10":
			return "*";
		case "11":
			return "#";
		default:
			return s;
		}
	}

	// ================================================================ machinery

	/// Queue `pending` as a continuation for `verb` on `notifier`'s resource, and attach the
	/// framework dispatcher. Stores it on the replicated [SipApplicationSession] (so it survives
	/// failover) keyed by resource URI + verb. Requires the MediaSession to have been bound
	/// ([#bindMediaSession]).
	///
	/// **A queue, not a slot.** A verb armed again before its last request has finished (a new play
	/// while one plays, which the driver ends as stopped) leaves both continuations pending, and each
	/// completion event runs the oldest. Every request ends in exactly one completion event, delivered
	/// in the order the requests were made, so each continuation gets its own request's end. A slot
	/// held one: the new continuation replaced the old, the old request's end ran the new
	/// continuation, and the new request's end found none.
	private <E extends MediaEvent<?>> Armed arm(MediaEventNotifier<E> notifier, String verb, Pending pending)
			throws MsControlException {
		MediaSession ms = notifier.getMediaSession();
		// The continuation is keyed by, and the app resolved from, the resource's container when the
		// app bound one (a shared conference session); otherwise by the MediaSession.
		javax.media.mscontrol.MediaObject container = containerOf(notifier);
		String appId = (container == null) ? null : boundAppId(container);
		String keyUri = (appId == null) ? ms.getURI().toString() : container.getURI().toString();
		if (appId == null) {
			appId = (String) ms.getAttribute(SIP_APP_SESSION_ID);
		}
		if (appId == null) {
			throw new MsControlException(
					"MediaCallflow: MediaSession is not bound to a SipApplicationSession "
							+ "(create it with createMediaSession(app) or call bindMediaSession)");
		}
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (app == null) {
			throw new MsControlException("MediaCallflow: SipApplicationSession " + appId + " no longer valid");
		}
		String key = cbKey(keyUri, verb);
		List<Pending> queue = queue(app, key);
		queue.add(pending);
		app.setAttribute(key, queue);
		// One dispatcher per resource and verb, however often the verb is armed. A continuation that
		// arms its own verb again (a prompt that plays itself on a loop) would otherwise add one more
		// each time, and every dispatcher still delivering the event that finished the last play would
		// find the new continuation and run it too: one play becomes two, then many. Dispatchers for the
		// same app, resource and verb are equal, so removing first leaves exactly one.
		MediaDispatcher<E> dispatcher = new MediaDispatcher<E>(appId, keyUri, verb);
		notifier.removeListener(dispatcher);
		notifier.addListener(dispatcher);
		// Hear media-server loss on every container a verb touches. The listener is equal per media
		// session, so a driver that keeps listeners as a set holds one per container and reports a
		// loss once per session.
		if (container instanceof AllocationEventNotifier) {
			String owner = (String) ms.getAttribute(SIP_APP_SESSION_ID);
			((AllocationEventNotifier) container)
					.addListener(new MediaLossListener(owner != null ? owner : appId, ms.getURI().toString()));
		}
		// Hear a leg's media failing on every SDP port manager a verb touches: no audio from the
		// network, or ICE given up. Equal per owner and leg, so a set holds one.
		if (notifier instanceof SdpPortManager && ((SdpPortManager) notifier).getContainer() != null) {
			String owner = (String) ms.getAttribute(SIP_APP_SESSION_ID);
			@SuppressWarnings("unchecked")
			MediaEventNotifier<SdpPortManagerEvent> ports = (MediaEventNotifier<SdpPortManagerEvent>) notifier;
			MediaStreamWatcher watcher = new MediaStreamWatcher(owner != null ? owner : appId,
					((SdpPortManager) notifier).getContainer().getURI().toString());
			ports.removeListener(watcher);
			ports.addListener(watcher);
		}
		// Keep the failover recovery record current with whatever media coordinates now exist.
		captureRecovery(app, ms);
		return new Armed(app, key, pending);
	}

	/// [#arm] for a join: the continuation is queued on `from` itself, the container whose
	/// [JoinEvent]s complete it, and keyed by its URI, so joins on two legs of one session keep
	/// separate queues.
	private Armed armJoin(Joinable from, String verb, Pending pending) throws MsControlException {
		if (!(from instanceof JoinEventNotifier) || !(from instanceof javax.media.mscontrol.MediaObject)) {
			throw new MsControlException("MediaCallflow: a join with a continuation starts from a "
					+ "NetworkConnection, MediaGroup or MediaMixer, not " + from);
		}
		JoinEventNotifier notifier = (JoinEventNotifier) from;
		javax.media.mscontrol.MediaObject container = (javax.media.mscontrol.MediaObject) from;
		MediaSession ms = notifier.getMediaSession();
		String appId = boundAppId(container);
		if (appId == null) {
			appId = (String) ms.getAttribute(SIP_APP_SESSION_ID);
		}
		if (appId == null) {
			throw new MsControlException(
					"MediaCallflow: MediaSession is not bound to a SipApplicationSession "
							+ "(create it with createMediaSession(app) or call bindMediaSession)");
		}
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (app == null) {
			throw new MsControlException("MediaCallflow: SipApplicationSession " + appId + " no longer valid");
		}
		String keyUri = container.getURI().toString();
		String key = cbKey(keyUri, verb);
		List<Pending> queue = queue(app, key);
		queue.add(pending);
		app.setAttribute(key, queue);
		JoinDispatcher dispatcher = new JoinDispatcher(appId, keyUri); // equal per app and container
		notifier.removeListener(dispatcher);
		notifier.addListener(dispatcher);
		captureRecovery(app, ms);
		return new Armed(app, key, pending);
	}

	/// The [MediaDispatcher] for joins: a `JOINED` runs the oldest join continuation, an `UNJOINED`
	/// the oldest unjoin continuation, under the call's lock.
	static final class JoinDispatcher implements JoinEventListener, Serializable {
		private static final long serialVersionUID = 1L;

		private final String appId;
		private final String uri;

		JoinDispatcher(String appId, String uri) {
			this.appId = appId;
			this.uri = uri;
		}

		@Override
		public boolean equals(Object other) {
			if (!(other instanceof JoinDispatcher)) {
				return false;
			}
			JoinDispatcher that = (JoinDispatcher) other;
			return java.util.Objects.equals(appId, that.appId) && java.util.Objects.equals(uri, that.uri);
		}

		@Override
		public int hashCode() {
			return java.util.Objects.hash(appId, uri);
		}

		@Override
		public void onEvent(final JoinEvent event) {
			final String verb = JoinEvent.UNJOINED.equals(event.getEventType()) ? UNJOIN : JOIN;
			final SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
			if (app == null) {
				return;
			}
			try {
				locked(app, () -> {
					Pending oldest = dequeue(app, cbKey(uri, verb));
					if (oldest != null) {
						@SuppressWarnings("unchecked")
						Callback<JoinEvent> callback = (Callback<JoinEvent>) oldest.callback;
						callback.accept(event);
					}
					return null;
				});
			} catch (Exception e) {
				sipLogger.severe("MediaCallflow.JoinDispatcher: continuation for " + verb + " on " + uri
						+ " failed: " + e.getMessage());
			}
		}
	}

	/// A continuation waiting on a verb, with what a collect counts: the digits its [#receiveSignals] wants,
	/// and the out-of-band digits heard so far ([#deliverDtmf]).
	static final class Pending implements Serializable {
		private static final long serialVersionUID = 1L;

		final Callback<?> callback;
		final int wanted;
		String heard = "";
		/// A collect's DTMF-string patterns by `PATTERN` index, for BLADE's own count of SIP digits;
		/// null for any other verb or a collect without patterns.
		java.util.TreeMap<Integer, String> patterns;

		Pending(Callback<?> callback, int wanted) {
			this.callback = callback;
			this.wanted = wanted;
		}
	}

	/// The continuations pending under `key`, oldest first: a copy, which the caller stores back with
	/// `setAttribute` so the change replicates. A value from before the queue (one bare continuation)
	/// reads as a queue of one.
	@SuppressWarnings("unchecked")
	static List<Pending> queue(SipApplicationSession app, String key) {
		Object stored = app.getAttribute(key);
		if (stored instanceof List) {
			return new ArrayList<>((List<Pending>) stored);
		}
		List<Pending> queue = new ArrayList<>();
		if (stored instanceof Callback) {
			queue.add(new Pending((Callback<?>) stored, 0));
		}
		return queue;
	}

	/// Take the oldest continuation pending under `key`, or null when none is.
	static Pending dequeue(SipApplicationSession app, String key) {
		List<Pending> queue = queue(app, key);
		if (queue.isEmpty()) {
			return null;
		}
		Pending oldest = queue.remove(0);
		if (queue.isEmpty()) {
			app.removeAttribute(key);
			COLLECTORS.remove(key);
		} else {
			app.setAttribute(key, queue);
		}
		return oldest;
	}

	/// Where [#arm] queued a continuation.
	private static final class Armed {
		final SipApplicationSession app;
		final String key;
		final Pending pending;

		Armed(SipApplicationSession app, String key, Pending pending) {
			this.app = app;
			this.key = key;
			this.pending = pending;
		}

		/// Take the continuation back out: its request was refused before it started, so no event
		/// will ever complete it, and left in the queue it would take the next request's end.
		void withdraw() {
			List<Pending> queue = queue(app, key);
			// Its own entry; the last, if the session hands back copies. Nothing armed in between:
			// the arm and its request run on one thread, under the call's lock.
			if (queue.remove(pending) || (!queue.isEmpty() && queue.remove(queue.size() - 1) != null)) {
				if (queue.isEmpty()) {
					app.removeAttribute(key);
					COLLECTORS.remove(key);
				} else {
					app.setAttribute(key, queue);
				}
			}
		}
	}

	/// Sees whether a resource reported `expected` while an action ran. See [#pauseRecording].
	private static final class Confirmation implements MediaEventListener<RecorderEvent> {
		private final javax.media.mscontrol.EventType expected;
		volatile boolean seen;

		Confirmation(javax.media.mscontrol.EventType expected) {
			this.expected = expected;
		}

		@Override
		public void onEvent(RecorderEvent event) {
			if (event != null && expected.equals(event.getEventType())) {
				seen = true;
			}
		}
	}

	/// The resource container ([NetworkConnection] / [MediaGroup]) a notifier belongs to, or null
	/// when the notifier is not a contained resource.
	private static javax.media.mscontrol.MediaObject containerOf(MediaEventNotifier<?> notifier) {
		if (notifier instanceof javax.media.mscontrol.resource.Resource) {
			Object c = ((javax.media.mscontrol.resource.Resource<?>) notifier).getContainer();
			if (c instanceof javax.media.mscontrol.MediaObject) {
				return (javax.media.mscontrol.MediaObject) c;
			}
		}
		return null;
	}

	/// The app-session id stamped on a container by [#bindMediaObject], or null.
	private static String boundAppId(javax.media.mscontrol.MediaObject container) {
		Parameters p = container.getParameters(new javax.media.mscontrol.Parameter[] { SIP_APP_SESSION_ID_PARAMETER });
		Object v = (p == null) ? null : p.get(SIP_APP_SESSION_ID_PARAMETER);
		return (v == null) ? null : v.toString();
	}

	/// Resolve the [SipApplicationSession] that owns `ms` from the id stamped by [#bindMediaSession],
	/// or null if the session is unbound or no longer valid.
	private static SipApplicationSession appOf(MediaSession ms) {
		String appId = (String) ms.getAttribute(SIP_APP_SESSION_ID);
		return appId == null ? null : getSipUtil().getApplicationSessionById(appId);
	}

	/// Copy the recovery record the driver publishes on `ms` ([#RECOVERY_ATTRIBUTE]) onto the replicated
	/// `app`, so a node that takes over can [#reattach]. No-op when the driver publishes none.
	private static void captureRecovery(SipApplicationSession app, MediaSession ms) {
		if (app == null || ms == null) {
			return;
		}
		Object record = ms.getAttribute(RECOVERY_ATTRIBUTE);
		if (record != null) {
			app.setAttribute(MEDIA_REC_ + ms.getURI(), record.toString());
		}
	}

	// ================================================================= failover

	/// Rebuild the live media objects for `app` on the node that has taken over after a cluster
	/// failover, and return the reclaimed [MediaSession] (or null if there is nothing to recover or
	/// the driver does not support recovery). The continuations themselves rode the replicated SAS
	/// across the failover; this rebuilds the live driver objects that were lost with the old engine:
	/// e.g. so a teardown can [MediaSession#release] the still-running media instead of leaking it.
	///
	/// The app speaks only 309, so it calls this (typically from its BYE/failover path) without any
	/// knowledge of the underlying media server. The driver does the reclaim, from the record it
	/// published ([#RECOVERY_ATTRIBUTE]), through the standard [MsControlFactory#getMediaObject].
	public static MediaSession reattach(SipApplicationSession app) throws MsControlException {
		MsControlFactory factory = msControlFactory;
		if (app == null || factory == null) {
			return null;
		}
		MediaSession cached = LIVE.get(app.getId());
		if (cached != null) {
			return cached; // already reattached on this node: one socket per session, not one per ask
		}
		String msUri = findBoundMediaSessionUri(app);
		if (msUri == null) {
			return null;
		}
		Object record = app.getAttribute(MEDIA_REC_ + msUri);
		if (record == null) {
			return null; // the driver published nothing to recover from
		}
		javax.media.mscontrol.MediaObject found;
		try {
			found = factory.getMediaObject(URI.create(record.toString()));
		} catch (IllegalArgumentException e) {
			throw new MsControlException("the recovery record for " + msUri + " is not a URI", e);
		}
		if (!(found instanceof MediaSession)) {
			return null;
		}
		MediaSession ms = (MediaSession) found;
		bindMediaSession(ms, app); // re-stamp the binding on the rebuilt (fresh) live object
		LIVE.put(app.getId(), ms);
		return ms;
	}

	/// Node-local cache of media sessions rebuilt by [#reattach], keyed by app-session id. A
	/// reattach may be asked for twice (a refresh from the media server, then the call's next
	/// message) and must not open two control sockets for one session. Entries leave via
	/// [#forget] when the app releases the session.
	private static final java.util.concurrent.ConcurrentHashMap<String, MediaSession> LIVE = new java.util.concurrent.ConcurrentHashMap<>();

	/// The media session already reattached on this node for `appId`, or null.
	public static MediaSession liveSession(String appId) {
		return (appId == null) ? null : LIVE.get(appId);
	}

	/// Drop the reattached session for `appId` from the node-local cache; call after releasing it.
	public static void forget(String appId) {
		if (appId != null) {
			LIVE.remove(appId);
		}
	}

	/// Release the reattached session for `appId`, if there is one, and forget it. The app calls
	/// this when it tears a call down: after a refresh on the *same* node the app's own objects
	/// are stale (their socket died) and this is the live one; releasing only the stale copy
	/// would leave the media running under the reattached control session. No-op otherwise.
	public static void releaseReattached(String appId) {
		MediaSession ms = (appId == null) ? null : LIVE.remove(appId);
		if (ms != null) {
			try {
				ms.release();
			} catch (Exception ignore) {
				// best effort
			}
		}
	}

	/// Release every reattached session on this node at servlet destroy, so a redeploy leaves no
	/// control socket (and no media) behind.
	public static void releaseAllReattached() {
		for (String appId : new java.util.ArrayList<>(LIVE.keySet())) {
			releaseReattached(appId);
		}
	}

	// ============================================================ media-server loss

	/// What an application registers to hear that a call's **media server** went away under it:
	/// the engine's control socket died and it was not this side closing. Engine loss looks
	/// nothing like this (the media keeps running and another engine reattaches); media-server
	/// loss means the pipeline is gone, the phones are streaming at a dead address, and the only
	/// recovery is to re-anchor on another node and re-INVITE every leg. That re-anchoring is the
	/// listener's job; the framework only delivers the fact.
	public interface MediaLostListener {
		/// `appId` owns the lost media session `msUri`. Called on a dedicated thread, outside
		/// any SIP lock; take it ([com.bea.wcp.sip.WlssSipApplicationSession#doAction]) before
		/// touching call state.
		void mediaSessionLost(String appId, String msUri);
	}

	private static volatile MediaLostListener mediaLostListener;

	/// Register the application's media-server-loss handler (servlet init; clear at destroy).
	public static void setMediaLostListener(MediaLostListener listener) {
		mediaLostListener = listener;
	}

	/// Report a lost media session to the application, if it registered.
	private static void mediaSessionLost(String appId, String msUri) {
		org.vorpal.blade.framework.v3.net.Remotes.failed("media",
				org.vorpal.blade.framework.v3.net.Remotes.hostOf(msUri), "media session lost", 0);
		MediaLostListener listener = mediaLostListener;
		if (listener != null && appId != null) {
			listener.mediaSessionLost(appId, msUri);
		}
	}

	/// Told when one leg's media fails while its media server lives on: JSR-309's
	/// [SdpPortManagerEvent#NETWORK_STREAM_FAILURE] with [MediaErr#TIMEOUT] (no audio from the network
	/// for the driver's timeout, repeated every timeout while it lasts) or [MediaErr#CALL_DROPPED] (a
	/// WebRTC leg's ICE failed). A failed SDP verb is not reported here; its continuation hears it.
	public interface MediaStreamListener {
		/// `appId`'s leg `legUri` (a NetworkConnection's URI) has failed; `why` says how. Called on
		/// the driver's thread, outside any SIP lock: take it before touching call state.
		void mediaStreamFailed(String appId, String legUri, MediaErr err, String why);
	}

	private static volatile MediaStreamListener mediaStreamListener;

	/// Register the application's leg-failure handler (servlet init; clear at destroy).
	public static void setMediaStreamListener(MediaStreamListener listener) {
		mediaStreamListener = listener;
	}

	/// Whether `event` reports a leg's media failing rather than a verb completing.
	static boolean isStreamFailure(MediaEvent<?> event) {
		return event != null && SdpPortManagerEvent.NETWORK_STREAM_FAILURE.equals(event.getEventType())
				&& (MediaErr.TIMEOUT.equals(event.getError()) || MediaErr.CALL_DROPPED.equals(event.getError()));
	}

	/// Turns a leg's [#isStreamFailure] into a [MediaStreamListener] call. Equal per owner and leg.
	static final class MediaStreamWatcher implements MediaEventListener<SdpPortManagerEvent>, Serializable {
		private static final long serialVersionUID = 1L;

		private final String appId;
		private final String legUri;

		MediaStreamWatcher(String appId, String legUri) {
			this.appId = appId;
			this.legUri = legUri;
		}

		@Override
		public void onEvent(SdpPortManagerEvent event) {
			MediaStreamListener listener = mediaStreamListener;
			if (listener != null && isStreamFailure(event)) {
				listener.mediaStreamFailed(appId, legUri, event.getError(), event.getErrorText());
			}
		}

		@Override
		public boolean equals(Object other) {
			if (!(other instanceof MediaStreamWatcher)) {
				return false;
			}
			MediaStreamWatcher that = (MediaStreamWatcher) other;
			return java.util.Objects.equals(appId, that.appId) && java.util.Objects.equals(legUri, that.legUri);
		}

		@Override
		public int hashCode() {
			return java.util.Objects.hash(appId, legUri);
		}
	}

	/// Turns JSR-309's [AllocationEvent#IRRECOVERABLE_FAILURE] on a media session's containers into a
	/// [MediaLostListener] call. [#arm] puts one on every container a verb touches, and they compare
	/// equal per owner and media session, so a driver that keeps its listeners as a set reports a loss
	/// once per session. A driver that reports it once per container repeats it; the application's
	/// listener already has to tolerate a second report, because a loss can reach it from more than
	/// one leg.
	static final class MediaLossListener implements AllocationEventListener, Serializable {
		private static final long serialVersionUID = 1L;

		private final String appId;
		private final String msUri;

		MediaLossListener(String appId, String msUri) {
			this.appId = appId;
			this.msUri = msUri;
		}

		@Override
		public void onEvent(AllocationEvent event) {
			if (event != null && AllocationEvent.IRRECOVERABLE_FAILURE.equals(event.getEventType())) {
				mediaSessionLost(appId, msUri);
			}
		}

		@Override
		public boolean equals(Object other) {
			if (!(other instanceof MediaLossListener)) {
				return false;
			}
			MediaLossListener that = (MediaLossListener) other;
			return java.util.Objects.equals(appId, that.appId) && java.util.Objects.equals(msUri, that.msUri);
		}

		@Override
		public int hashCode() {
			return java.util.Objects.hash(appId, msUri);
		}
	}

	/// Convenience overload that resolves the app session by id first (for callers that hold only the
	/// id, e.g. a BYE handler keyed by app-session id). Returns null if the session is gone.
	public static MediaSession reattach(String appId) throws MsControlException {
		SipApplicationSession app = (appId == null) ? null : getSipUtil().getApplicationSessionById(appId);
		return reattach(app);
	}

	/// The first media-session URI bound to `app` (see the `MEDIA_MS_` markers written by
	/// [#bindMediaSession]), or null if none. A player call anchors exactly one media session.
	private static String findBoundMediaSessionUri(SipApplicationSession app) {
		java.util.Iterator<String> names = app.getAttributeNames();
		while (names.hasNext()) {
			String n = names.next();
			if (n.startsWith(MEDIA_MS_)) {
				return n.substring(MEDIA_MS_.length());
			}
		}
		return null;
	}

	/// The single framework [MediaEventListener] behind every media verb. Holds only
	/// serializable coordinates (app-session id, MediaSession URI, verb), never the
	/// continuation itself, which lives in the replicated SAS. On an event it
	/// re-enters the app-session lock and runs the oldest pending continuation, so the
	/// continuation executes under the same lock a SIP continuation would.
	static final class MediaDispatcher<E extends MediaEvent<?>> implements MediaEventListener<E>, Serializable {
		private static final long serialVersionUID = 1L;

		private final String appId;
		private final String msUri;
		private final String verb;

		MediaDispatcher(String appId, String msUri, String verb) {
			this.appId = appId;
			this.msUri = msUri;
			this.verb = verb;
		}

		/// Equal when they would run the same continuation: the same app, resource and verb.
		@Override
		public boolean equals(Object other) {
			if (!(other instanceof MediaDispatcher)) {
				return false;
			}
			MediaDispatcher<?> that = (MediaDispatcher<?>) other;
			return java.util.Objects.equals(appId, that.appId) && java.util.Objects.equals(msUri, that.msUri)
					&& java.util.Objects.equals(verb, that.verb);
		}

		@Override
		public int hashCode() {
			return java.util.Objects.hash(appId, msUri, verb);
		}

		@Override
		public void onEvent(final E event) {
			if (isProgress(event)) {
				return; // a report on the way to finishing, not the completion the continuation waits for
			}
			final SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
			if (app == null) {
				return; // call is gone; nothing to continue
			}
			try {
				// Re-enter the app-session lock. If the driver already fired us under
				// the lock, doAction is a re-entrant no-op; otherwise it acquires it.
				locked(app, () -> {
					// The oldest continuation is this event's: one completion per request, in order.
					Pending oldest = dequeue(app, cbKey(msUri, verb));
					if (oldest != null) {
						@SuppressWarnings("unchecked")
						Callback<E> callback = (Callback<E>) oldest.callback;
						callback.accept(event); // Callback.accept wraps checked exceptions
					}
					return null;
				});
			} catch (Exception e) {
				sipLogger.severe("MediaCallflow.MediaDispatcher: continuation for " + verb + " on " + msUri
						+ " failed: " + e.getMessage());
			}
		}
	}

	private static String cbKey(String mediaSessionUri, String verb) {
		return MEDIA_CB_ + mediaSessionUri + ":" + verb;
	}

	/// Whether `event` is a report a resource makes on the way to finishing: a recorder that started,
	/// paused or resumed, a detector that heard one signal, matched a pattern it was only told to
	/// report, overflowed its buffer or flushed it, a player paused, resumed, or changed speed or
	/// volume. A continuation waits for the completion, so these pass it by. Without this a pause
	/// would run a recording's continuation, and one transcribed utterance or a `flushBuffer` would
	/// complete a pending DTMF collect. A leg's media failing
	/// ([#isStreamFailure]) is not a verb's completion either: it goes to the [MediaStreamListener].
	static boolean isProgress(MediaEvent<?> event) {
		javax.media.mscontrol.EventType type = (event == null) ? null : event.getEventType();
		return isStreamFailure(event) || RecorderEvent.STARTED.equals(type) || RecorderEvent.PAUSED.equals(type)
				|| RecorderEvent.RESUMED.equals(type) || SignalDetectorEvent.SIGNAL_DETECTED.equals(type)
				|| PlayerEvent.PAUSED.equals(type) || PlayerEvent.RESUMED.equals(type)
				|| PlayerEvent.SPEED_CHANGED.equals(type) || PlayerEvent.VOLUME_CHANGED.equals(type)
				|| SignalDetectorEvent.FLUSH_BUFFER_COMPLETED.equals(type) || SignalDetectorEvent.OVERFLOWED.equals(type)
				|| java.util.Arrays.asList(SignalDetectorEvent.PATTERN_MATCHED).contains(type);
	}
}
