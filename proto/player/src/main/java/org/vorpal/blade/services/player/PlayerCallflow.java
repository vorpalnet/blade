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

import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.media.MediaCallflow;

/// Answer an inbound INVITE, anchor its media on the 309 media server, and play the configured prompt
/// (optionally recording the caller). A call may name one of the configured prompts with a
/// `;play=<name>` Request-URI parameter ([PlayerSettings#mediaUriFor]). The whole conversation reads top-to-bottom via the media verbs:
///
/// `offer` (SDP anchor → 200 OK) → on ACK: `join` group↔caller → optional `record` → `play` → on
/// completion, loop or hang up.
///
/// In conference mode the leg is created on the room's shared session and, on ACK, `join`ed to the
/// room's mixer instead: `offer` → 200 OK → on ACK: `join` caller↔mixer. The caller stays until they
/// hang up ([PlayerBye]).
public class PlayerCallflow extends MediaCallflow {
	private static final long serialVersionUID = 1L;

	private final PlayerSettings cfg;

	public PlayerCallflow(PlayerSettings cfg) {
		this.cfg = cfg;
	}

	@Override
	public void process(SipServletRequest invite) throws ServletException, IOException {
		final SipApplicationSession app = invite.getApplicationSession();
		PlayerEvents.started(invite);
		try {
			final MediaSession ms;
			final Room room;
			if (cfg.isConference()) {
				// The room's session is bound to whoever opened it; each leg is bound to its own
				// caller below, so this caller's SDP answer continues under this caller's app.
				room = Room.open(roomId(invite), () -> createMediaSession(app));
				ms = room.ms;
			} else {
				room = null;
				ms = createMediaSession(app);
			}
			PlayerServlet.Anchor anchor = new PlayerServlet.Anchor(ms);
			PlayerServlet.LIVE.put(app.getId(), anchor);

			final NetworkConnection nc = ms.createNetworkConnection(NetworkConnection.BASIC);
			anchor.nc = nc;
			if (room != null) {
				bindMediaObject(nc, app);
				anchor.room = room.id;
				room.join(app.getId());
			}
			byte[] callerSdp = invite.getRawContent();

			// The ACK continuation below is stored on the replicated call state, so it may capture
			// only serializable things — the app-session id, never the live 309 objects (those are
			// re-resolved from the node-local anchor when the ACK arrives).
			final String appId = app.getId();
			final boolean conference = (room != null);

			// Feed the caller's offer to the media server; its answer goes in our 200 OK.
			processOffer(nc, callerSdp, answerEvent -> {
				if (!answerEvent.isSuccessful()) {
					sipLogger.warning(invite, "PlayerCallflow: the media server refused the caller's offer: "
							+ answerEvent.getErrorText());
					PlayerBye.teardown(appId);
					if (!invite.isCommitted()) {
						sendResponse(invite.createResponse(488, "Not Acceptable Here"));
					}
					return;
				}
				SipServletResponse ok = invite.createResponse(200);
				ok.setContent(answerEvent.getMediaServerSdp(), "application/sdp");

				// Start media once the dialog is confirmed (ACK).
				sendResponse(ok, ack -> {
					PlayerEvents.answered(ack.getApplicationSession());
					if (conference) {
						joinRoom(appId, invite);
					} else {
						startMedia(appId, invite);
					}
				});
			});
		} catch (MsControlException e) {
			sipLogger.severe(invite, "PlayerCallflow: media anchor failed: " + e.getMessage());
			PlayerBye.teardown(app.getId());
			// A refused offer may have been answered already (488, from the event above): the driver
			// reports the failure as an event and then throws. One final response only.
			if (!invite.isCommitted()) {
				sendResponse(invite.createResponse(500, "Media server unavailable"));
			}
			PlayerEvents.ended(app, BladeEventTypes.CALL_DECLINED);
		}
	}

	/// The room a call lands in: the dialed user. `sip:daily@example.net` and `sip:daily@other.net`
	/// are the same room; a routing tier that wants tenant-scoped rooms prefixes the user.
	static String roomId(SipServletRequest invite) {
		String user = null;
		if (invite.getTo().getURI() instanceof javax.servlet.sip.SipURI) {
			user = ((javax.servlet.sip.SipURI) invite.getTo().getURI()).getUser();
		}
		return (user == null || user.isEmpty()) ? "default" : user;
	}

	/// Put the caller in the mix. Nothing else to do: the room keeps running until the last BYE.
	private void joinRoom(String appId, SipServletRequest invite) {
		PlayerServlet.Anchor anchor = PlayerServlet.LIVE.get(appId);
		Room room = (anchor == null) ? null : Room.get(anchor.room);
		if (room == null) {
			sipLogger.warning(invite, "PlayerCallflow: no live anchor/room at ACK (hung up already?)");
			return;
		}
		try {
			join(anchor.nc, Joinable.Direction.DUPLEX, room.mixer);
			sipLogger.info(invite, "PlayerCallflow: joined room " + room.id + " (" + room.size() + " in)");
		} catch (MsControlException e) {
			sipLogger.severe(invite, "PlayerCallflow: join room " + room.id + " failed: " + e.getMessage());
			hangup(invite);
		}
	}

	/// Wire the player/recorder to the caller and begin playback.
	private void startMedia(String appId, SipServletRequest invite) throws ServletException, IOException {
		PlayerServlet.Anchor anchor = PlayerServlet.LIVE.get(appId);
		if (anchor == null) {
			sipLogger.warning(invite, "PlayerCallflow: no live anchor at ACK (hung up already?)");
			return;
		}
		MediaSession ms = anchor.ms;
		NetworkConnection nc = anchor.nc;
		try {
			MediaGroup mg = ms.createMediaGroup(MediaGroup.PLAYER_RECORDER_SIGNALDETECTOR);
			anchor.mg = mg;
			if (wantsMenu(invite)) {
				// The digit menu joins asynchronously, the way an app that waits on the media server would.
				join(mg, Joinable.Direction.DUPLEX, nc, joined -> {
					if (!joined.isSuccessful()) {
						sipLogger.severe(invite, "PlayerCallflow: menu join failed: " + joined.getErrorText());
						hangup(invite);
						return;
					}
					sipLogger.info(invite, "PlayerCallflow: menu joined " + joined.getEventType());
					try {
						menuFirst(appId, invite);
					} catch (MsControlException | RuntimeException e) {
						menuFailed(invite, e);
					}
				});
				return;
			}
			join(mg, Joinable.Direction.DUPLEX, nc); // player -> caller, caller -> recorder

			if (cfg.isRecord() && cfg.getRecordUri() != null && !cfg.getRecordUri().isEmpty()) {
				// Two tokens, and they answer different questions. (Braces without a
				// dollar sign on purpose: ${...} is the config layer's own variable
				// syntax and is expanded — to nothing, for unknown names — before the
				// application ever sees the value.)
				//
				// {id}        this call's app-session id, so concurrent calls never
				//             record into one file. Right for a file: destination.
				// {recording} the call's logical recording name. The whole configured
				//             value becomes "rec:<name>", which the deployment's
				//             RecordingDestinations turns into a real destination —
				//             for object storage, a capability minted for this
				//             recording alone. The application never names a path.
				//
				// Recording is set up inside its own try. Whatever goes wrong here —
				// no destination resolver installed, a call with no Vorpal-ID to name
				// a recording after, object storage refusing to mint — must be said
				// out loud and must not take the call down with it. Silence was the
				// actual bug: an unchecked exception escaped this method, the caller
				// caught only MsControlException, and the call carried on with no
				// recording and no complaint.
				try {
					String configured = cfg.getRecordUri();
					URI dest = configured.contains("{recording}")
							? MediaCallflow.recordingUri(invite.getApplicationSession())
							: URI.create(configured.replace("{id}", appId.replaceAll("[^A-Za-z0-9._-]", "_")));
					anchor.recording = dest;
					sipLogger.info(invite, "PlayerCallflow: recording to " + dest.getScheme() + ":...");
					// What the recording IS, copied from session state before any audio.
					// A Selector put these there during the call; the access decision
					// happens days later, when the session is long gone.
					record(mg, dest, MediaCallflow.recordingAttributes(
							invite.getApplicationSession(), cfg.getRecordAttributes()), rec -> {
						// recording continues until teardown flushes it
					});
				} catch (Exception e) {
					sipLogger.severe(invite, "PlayerCallflow: recording could not be started: " + e);
				}
			}
			playOnce(appId, invite);
		} catch (MsControlException e) {
			sipLogger.severe(invite, "PlayerCallflow: startMedia failed: " + e.getMessage());
			hangup(invite);
		}
	}

	/// Play the configured media once; on completion, loop (music) or hang up.
	///
	/// The completion is a continuation, stored on the replicated call state like the ACK's, so
	/// it carries the app-session id and finds the media group on the node-local anchor each
	/// time round. Capturing the group itself put a live 309 object in the call state, and
	/// every replication of a looping call failed on it (BEA-331004).
	private void playOnce(String appId, SipServletRequest invite) throws MsControlException {
		PlayerServlet.Anchor anchor = PlayerServlet.LIVE.get(appId);
		if (anchor == null || anchor.mg == null) {
			sipLogger.warning(invite, "PlayerCallflow: no live media group to play on (hung up already?)");
			return;
		}
		String media = cfg.mediaUriFor(promptName(invite));
		play(anchor.mg, new URI[] { URI.create(media) }, done -> {
			if (cfg.isLoop()) {
				// Music on a loop is not news each time round.
				playOnce(appId, invite);
			} else {
				Events.publish(invite.getApplicationSession(), BladeEventTypes.MEDIA_PLAYED,
						data -> data.put("media", media));
				hangup(invite);
			}
		});
	}

	/// Whether the call asked for the digit menu: a `menu` parameter on its Request-URI.
	static boolean wantsMenu(SipServletRequest invite) {
		return (invite.getRequestURI() instanceof javax.servlet.sip.SipURI)
				&& ((javax.servlet.sip.SipURI) invite.getRequestURI()).getParameter("menu") != null;
	}

	/// The digit menu, first round: the prompt with barge-in, and a one-key collect beside it. A key
	/// stops the prompt and is the collect's digit.
	///
	/// The menu exercises the JSR-309 verbs a real IVR leans on, end to end, from any phone: barge-in
	/// (`MediaGroup.SIGDET_STOPPLAY`), digit collects with patterns and timeouts, the signal buffer
	/// (keys pressed between collects wait for the next one), and the async `join`/`unjoin`.
	private void menuFirst(String appId, SipServletRequest invite) throws MsControlException {
		PlayerServlet.Anchor anchor = PlayerServlet.LIVE.get(appId);
		if (anchor == null || anchor.mg == null) {
			return;
		}
		URI prompt = URI.create(cfg.mediaUriFor(promptName(invite)));
		play(anchor.mg, new URI[] { prompt }, new javax.media.mscontrol.resource.RTC[] { MediaGroup.SIGDET_STOPPLAY },
				javax.media.mscontrol.Parameters.NO_PARAMETER, played -> sipLogger.info(invite,
						"PlayerCallflow: menu prompt ended " + played.getQualifier()
								+ (played.getRTCTrigger() == null ? "" : " by " + played.getRTCTrigger())));
		receiveSignals(anchor.mg, 1, javax.media.mscontrol.mediagroup.signals.SignalDetector.NO_PATTERN, null,
				timeouts(anchor.mg), first -> {
					sipLogger.info(invite, "PlayerCallflow: menu first key '" + first.getSignalString() + "' ("
							+ first.getQualifier() + ")");
					try {
						menuSecond(appId, invite, prompt);
					} catch (MsControlException | RuntimeException e) {
						menuFailed(invite, e);
					}
				});
	}

	/// Second round: the prompt again, without barge-in; keys pressed while it plays wait in the
	/// detector's buffer, and the collect that starts when it ends takes them at once (typeahead).
	/// Two keys or `#` end it.
	private void menuSecond(String appId, SipServletRequest invite, URI prompt) throws MsControlException {
		PlayerServlet.Anchor anchor = PlayerServlet.LIVE.get(appId);
		if (anchor == null || anchor.mg == null) {
			return;
		}
		play(anchor.mg, prompt, played -> {
			PlayerServlet.Anchor a = PlayerServlet.LIVE.get(appId);
			if (a == null || a.mg == null) {
				return;
			}
			javax.media.mscontrol.Parameters p = timeouts(a.mg);
			p.put(javax.media.mscontrol.mediagroup.signals.SignalDetector.PATTERN[0], "#");
			try {
			receiveSignals(a.mg, 2, new javax.media.mscontrol.Parameter[] {
					javax.media.mscontrol.mediagroup.signals.SignalDetector.PATTERN[0] }, null, p, second -> {
						sipLogger.info(invite, "PlayerCallflow: menu second keys '" + second.getSignalString()
								+ "' (" + second.getQualifier() + ")");
						PlayerServlet.Anchor b = PlayerServlet.LIVE.get(appId);
						if (b == null || b.mg == null) {
							return;
						}
						unjoin(b.mg, b.nc, unjoined -> {
							sipLogger.info(invite, "PlayerCallflow: menu unjoined " + unjoined.getEventType()
									+ (unjoined.isSuccessful() ? "" : " " + unjoined.getErrorText()));
							hangup(invite);
						});
					});
			} catch (MsControlException | RuntimeException e) {
				menuFailed(invite, e);
			}
		});
	}

	/// A menu step the media server refused (it was unreachable, or the call's media is gone): end
	/// the call rather than leave the caller in silence, waiting on a collect that never started.
	private void menuFailed(SipServletRequest invite, Exception e) {
		sipLogger.severe(invite, "PlayerCallflow: menu step failed, hanging up: " + e.getMessage());
		hangup(invite);
	}

	/// Ten seconds for the first key, five between keys.
	private static javax.media.mscontrol.Parameters timeouts(MediaGroup mg) {
		javax.media.mscontrol.Parameters p = mg.createParameters();
		p.put(javax.media.mscontrol.mediagroup.signals.SignalDetector.INITIAL_TIMEOUT, 10000);
		p.put(javax.media.mscontrol.mediagroup.signals.SignalDetector.INTER_SIG_TIMEOUT, 5000);
		return p;
	}

	/// The prompt this call asked for: the `play` parameter of its Request-URI, or null.
	static String promptName(SipServletRequest invite) {
		return (invite.getRequestURI() instanceof javax.servlet.sip.SipURI)
				? ((javax.servlet.sip.SipURI) invite.getRequestURI()).getParameter("play")
				: null;
	}

	/// BYE the caller, then release the media anchor. In that order for the reason [PlayerBye]
	/// answers first: teardown can wait out the media server, and the caller should not.
	private void hangup(SipServletRequest invite) {
		SipApplicationSession app = invite.getApplicationSession();
		try {
			SipServletRequest bye = invite.getSession().createRequest("BYE");
			sendRequest(bye, resp -> {
				// caller acknowledged the hangup; nothing further
			});
		} catch (Exception e) {
			sipLogger.warning(invite, "PlayerCallflow: BYE after playback failed: " + e.getMessage());
		}
		PlayerBye.teardown(app.getId());
		PlayerEvents.ended(app, BladeEventTypes.CALL_COMPLETED);
	}
}
