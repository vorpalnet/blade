package org.vorpal.blade.services.player;

import java.io.IOException;
import java.net.URI;

import javax.media.mscontrol.MediaSession;
import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.join.Joinable;
import javax.media.mscontrol.mediagroup.MediaGroup;
import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipURI;

import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.media.MediaCallflow;

/// One feature of the demo console: a call that does one standard JSR-309 thing, then stays on the
/// line until the caller hangs up. The console keeps the presenter's phone on the line through tpcc
/// and connects it to one feature after another; each arrives here as a new call whose Request-URI
/// names the feature (`sip:player@…;feature=play;walk=<token>`).
///
/// This class answers the call and connects a media group to it ([#process]); a feature says what to
/// do then ([#run]). The console shows each file in a popup, so they are written to be read whole.
/// Every media call is `javax.media.mscontrol` through BLADE's lambda verbs; nothing names the media
/// server, and `FeatureTest` fails the build if a feature imports anything vendor-specific.
///
/// The continuations are kept on the replicated call state, so they capture only the INVITE; the
/// live media objects are looked up again each time ([#group]).
public abstract class Feature extends MediaCallflow {
	private static final long serialVersionUID = 1L;

	/// The bus event the console follows: `{"demo": "console", "feature", "step", "walk", ...}`.
	public static final String STEP = "org.vorpal.blade.demo.step";

	protected final PlayerSettings cfg;

	protected Feature(PlayerSettings cfg) {
		this.cfg = cfg;
	}

	/// Answer the call, then connect a media group that can play, record and hear keys. The caller's
	/// SDP offer goes to the media server, and its answer goes back in the 200 OK. When the ACK
	/// confirms the call, the group joins the caller both ways and the feature runs.
	@Override
	public void process(SipServletRequest invite) throws ServletException, IOException {
		PlayerEvents.started(invite);
		String appId = invite.getApplicationSession().getId();
		try {
			MediaSession ms = createMediaSession(invite.getApplicationSession());
			PlayerServlet.Anchor call = new PlayerServlet.Anchor(ms);
			call.nc = ms.createNetworkConnection(NetworkConnection.BASIC);
			call.mg = ms.createMediaGroup(MediaGroup.PLAYER_RECORDER_SIGNALDETECTOR);
			PlayerServlet.LIVE.put(appId, call);

			processOffer(call.nc, invite.getRawContent(), answer -> {
				if (!answer.isSuccessful()) {
					decline(invite, 488);
					return;
				}
				SipServletResponse ok = invite.createResponse(200);
				ok.setContent(answer.getMediaServerSdp(), "application/sdp");
				sendResponse(ok, ack -> then(invite, () -> {
					PlayerEvents.answered(invite.getApplicationSession());
					PlayerServlet.Anchor live = PlayerServlet.LIVE.get(appId);
					join(live.mg, Joinable.Direction.DUPLEX, live.nc, joined -> then(invite, () -> {
						if (!joined.isSuccessful()) {
							throw new MsControlException(joined.getErrorText());
						}
						run(invite, group(invite));
					}));
				}));
			});
		} catch (MsControlException e) {
			decline(invite, 500);
		}
	}

	/// What the feature does once the caller hears the media group and the group hears the caller.
	protected abstract void run(SipServletRequest invite, MediaGroup mg) throws MsControlException;

	// ---- what every feature shares ----

	/// The call's media group, or an exception when the call has ended under the feature (the
	/// console moved on, or the caller hung up, mid-prompt).
	protected static MediaGroup group(SipServletRequest invite) {
		PlayerServlet.Anchor call = PlayerServlet.LIVE.get(invite.getApplicationSession().getId());
		if (call == null || call.mg == null) {
			throw new IllegalStateException("the call has ended");
		}
		return call.mg;
	}

	/// One of the console's prompts, by name: `<demoPrompts>/<name>.wav`.
	protected URI prompt(String name) {
		String base = cfg.getDemoPrompts();
		return URI.create(base + (base.endsWith("/") ? "" : "/") + name + ".wav");
	}

	/// Media steps that may fail.
	@FunctionalInterface
	protected interface Step {
		void run() throws MsControlException;
	}

	/// Run the next step from a completion. Every failure lands here once, so a feature holds only
	/// its media calls: a step the media server refused, or a call that ended under it, hangs up.
	protected void then(SipServletRequest invite, Step next) {
		try {
			next.run();
		} catch (MsControlException | RuntimeException e) {
			if (PlayerServlet.LIVE.containsKey(invite.getApplicationSession().getId())) {
				sipLogger.severe(invite, getClass().getSimpleName() + ": " + e.getMessage() + "; hanging up");
				hangUp(invite);
			}
		}
	}

	/// Tell the console what the feature is doing: a step name and anything it wants shown (the
	/// digits heard). The `walk` token is the console's, from the Request-URI, so a console follows
	/// only its own calls; nothing about the caller goes on the bus.
	protected static void step(SipServletRequest invite, String name, String... keyValues) {
		SipApplicationSession app = invite.getApplicationSession();
		SipURI ruri = (SipURI) invite.getRequestURI();
		app.setAttribute(WALK, ruri.getParameter("walk") == null ? "" : ruri.getParameter("walk"));
		app.setAttribute(FEATURE, ruri.getParameter(PARAM));
		publish(app, name, keyValues);
	}

	/// The feature's call ended, however it ended. [PlayerEvents#ended] calls this for every call;
	/// only a console call publishes.
	static void ended(SipApplicationSession app) {
		if (app.getAttribute(FEATURE) != null) {
			publish(app, "ended");
		}
	}

	private static void publish(SipApplicationSession app, String name, String... keyValues) {
		String walk = (String) app.getAttribute(WALK);
		String feature = (String) app.getAttribute(FEATURE);
		Events.publish(app, STEP, data -> {
			data.put("demo", "console");
			data.put("feature", feature);
			data.put("step", name);
			if (walk != null && !walk.isEmpty()) {
				data.put("walk", walk);
			}
			for (int i = 0; i + 1 < keyValues.length; i += 2) {
				data.put(keyValues[i], keyValues[i + 1]);
			}
		});
	}

	/// Something failed: BYE the caller and release the media session, which releases everything
	/// made in it. A feature that finishes does not hang up; the caller does.
	protected void hangUp(SipServletRequest invite) {
		try {
			sendRequest(invite.getSession().createRequest("BYE"), response -> {
			});
		} catch (Exception e) {
			sipLogger.warning(invite, getClass().getSimpleName() + ": BYE failed: " + e.getMessage());
		}
		PlayerBye.teardown(invite.getApplicationSession().getId());
		PlayerEvents.ended(invite.getApplicationSession(), BladeEventTypes.CALL_COMPLETED);
	}

	private void decline(SipServletRequest invite, int status) {
		PlayerBye.teardown(invite.getApplicationSession().getId());
		if (!invite.isCommitted()) {
			try {
				sendResponse(invite.createResponse(status));
			} catch (Exception e) {
				sipLogger.warning(invite, getClass().getSimpleName() + ": could not decline: " + e.getMessage());
			}
		}
		PlayerEvents.ended(invite.getApplicationSession(), BladeEventTypes.CALL_DECLINED);
	}

	/// The Request-URI parameter that names the feature.
	static final String PARAM = "feature";
	private static final String WALK = "demo.walk";
	private static final String FEATURE = "demo.feature";

	/// The feature a call asks for, or null when it is not a console call. A blank `demoPrompts`
	/// turns the console off: its calls then reach the ordinary player.
	static Feature choose(SipServletRequest invite, PlayerSettings cfg) {
		if (!(invite.getRequestURI() instanceof SipURI) || cfg.getDemoPrompts() == null
				|| cfg.getDemoPrompts().isBlank()) {
			return null;
		}
		String name = ((SipURI) invite.getRequestURI()).getParameter(PARAM);
		if (name == null) {
			return null;
		}
		switch (name) {
		case "play":
			return new PlayPrompt(cfg);
		case "digits":
			return new CollectDigits(cfg);
		case "record":
			return new RecordVoice(cfg);
		default:
			return null;
		}
	}
}
