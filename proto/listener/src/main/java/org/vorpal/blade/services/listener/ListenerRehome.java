package org.vorpal.blade.services.listener;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import javax.media.mscontrol.MediaSession;
import javax.media.mscontrol.join.Joinable;
import javax.media.mscontrol.mixer.MediaMixer;
import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;

import org.vorpal.blade.framework.v3.media.ConversationRecording;
import org.vorpal.blade.framework.v3.media.MediaCallflow;
import org.vorpal.blade.framework.v3.media.siprec.SiprecOffer;

import com.bea.wcp.sip.WlssSipApplicationSession;

/// The media server under a call was lost ([MediaCallflow.MediaLostListener]):
/// its pipeline went with it, and both parties are sending to an address nobody
/// reads. Build the call again on a fresh media session, which the driver's
/// placement puts on a node that answers, and move each party onto it.
///
/// Each party is asked with a re-INVITE carrying no SDP, so it offers its media
/// again in the 200; the fresh media server answers that offer and the answer
/// rides the ACK. The parties' media addresses do not change, only ours. For an
/// anchored call that is the caller, then the callee, one after the other,
/// because a media session takes one offer at a time; for a SIPREC session it is
/// the one dialog with the recording client, whose offer carries every stream.
///
/// The conversation the lost server was recording ends at its last audio heard
/// ([ConversationRecording#abandon]); a new one starts once every leg is back on
/// the mix. Parties brought in mid-call are hung up rather than rebuilt.
///
/// A restarted media server refuses connections for some seconds, so the rebuild
/// tries again every [#RETRY_MILLIS] up to [#ATTEMPTS] times, and hangs up the
/// call if no media server takes it.
public class ListenerRehome extends MediaCallflow {
	private static final long serialVersionUID = 1L;

	static final int ATTEMPTS = 20;
	static final long RETRY_MILLIS = 3000;

	/// Calls with a rebuild under way: every leg reports the same loss.
	private static final ConcurrentHashMap.KeySetView<String, Boolean> IN_FLIGHT = ConcurrentHashMap.newKeySet();

	@Override
	public void process(SipServletRequest request) throws ServletException, java.io.IOException {
		// never dispatched
	}

	/// Entry point: the servlet registers this as the media-lost listener. Runs on the
	/// driver's loss thread, outside any SIP lock, so it may wait between attempts.
	static void mediaLost(String appId, String msUri) {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		if (anchor == null || anchor.ms == null || !anchor.ms.getURI().toString().equals(msUri)
				|| !IN_FLIGHT.add(appId)) {
			return; // gone, already rebuilt, or another leg's report is carrying it
		}
		try {
			sipLogger.warning("ListenerRehome: the media server under " + appId + " was lost; rebuilding the call");
			for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
				Boolean done = underLock(appId, () -> new ListenerRehome().rebuild(appId));
				if (done == null || done) {
					return;
				}
				try {
					Thread.sleep(RETRY_MILLIS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
			sipLogger.severe("ListenerRehome: no media server took " + appId + " after " + ATTEMPTS + " attempts");
			ListenerAnchor.hangUp(appId, "no media server took the call after its own was lost");
		} finally {
			IN_FLIGHT.remove(appId);
		}
	}

	/// Under the call's lock: close the old conversation, build the fresh session and
	/// legs, and ask the first party to offer. False when no media server answered.
	Boolean rebuild(String appId) throws Exception {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (anchor == null || app == null || !app.isValid()) {
			return null;
		}
		// Build the whole new session first: a media server that is still starting can
		// take the session and refuse a leg, and a failed attempt must leave the call as
		// it was for the next one.
		boolean siprec = !anchor.streams.isEmpty();
		List<String> labels = new ArrayList<>();
		for (String uri : anchor.streams) {
			ListenerAnchor.Party party = anchor.parties.get(uri);
			labels.add((party == null) ? "stream " + (labels.size() + 1) : party.label);
		}
		MediaSession fresh = null;
		MediaMixer mixer;
		List<NetworkConnection> legs = new ArrayList<>();
		try {
			fresh = createMediaSession(app);
			mixer = fresh.createMediaMixer(MediaMixer.AUDIO);
			for (int n = siprec ? labels.size() : 2; n > 0; n--) {
				NetworkConnection leg = fresh.createNetworkConnection(NetworkConnection.BASIC);
				join(leg, Joinable.Direction.DUPLEX, mixer);
				legs.add(leg);
			}
		} catch (Exception e) {
			sipLogger.warning("ListenerRehome: no media server for " + appId + " yet: " + e.getMessage());
			if (fresh != null) {
				try {
					fresh.release();
				} catch (Exception ignore) {
					// it never came up
				}
			}
			return Boolean.FALSE;
		}

		// The conversation the lost server held ends at its last audio heard. Its
		// recorder and transcriber went with the server; nothing is left to stop.
		ConversationRecording record = anchor.record;
		anchor.record = null;
		anchor.mg = null;
		if (record != null) {
			record.abandon(null);
		}
		MediaSession dead = anchor.ms;
		anchor.ms = fresh;
		anchor.mixer = mixer;
		anchor.failing.clear();
		anchor.held.clear();
		anchor.probing.clear();
		try {
			dead.release();
		} catch (Exception ignore) {
			// its server is gone
		}
		MediaCallflow.forget(appId);

		if (siprec) {
			anchor.parties.clear();
			anchor.streams.clear();
			for (int n = 0; n < labels.size(); n++) {
				String uri = legs.get(n).getURI().toString();
				anchor.parties.put(uri, new ListenerAnchor.Party(labels.get(n), legs.get(n)));
				anchor.streams.add(uri);
			}
		} else {
			ListenerAnchor.hangUpParties(appId, anchor);
			anchor.caller = legs.get(0);
			anchor.callee = legs.get(1);
		}
		ask(app, anchor, 0);
		return Boolean.TRUE;
	}

	/// Ask leg `i`'s party to offer: the caller (0) then the callee (1), or the one
	/// SIPREC dialog for all its streams.
	private void ask(SipApplicationSession app, ListenerAnchor.Anchor anchor, int i) throws Exception {
		boolean siprec = !anchor.streams.isEmpty();
		String legUri = siprec ? anchor.streams.get(0)
				: (i == 0 ? anchor.caller : anchor.callee).getURI().toString();
		SipSession dialog = LegWatch.dialogOf(app, anchor, legUri);
		final String appId = app.getId();
		if (dialog == null) {
			sipLogger.warning("ListenerRehome: no dialog for leg " + i + " of " + appId + "; hanging up");
			ListenerAnchor.hangUp(appId, "a leg could not be moved to the new media server");
			return;
		}
		sendRequest(dialog.createRequest("INVITE"), response -> offered(appId, i, response));
	}

	/// The party offered its media in the 200: answer it from the fresh media server.
	void offered(String appId, int i, SipServletResponse response) throws Exception {
		if (response.getStatus() < 200) {
			return;
		}
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		if (anchor == null) {
			return;
		}
		if (response.getStatus() >= 300 || response.getRawContent() == null) {
			sipLogger.warning(response, "ListenerRehome: leg " + i + " would not move (" + response.getStatus()
					+ "); hanging up");
			ListenerAnchor.hangUp(appId, "a leg would not move to the new media server");
			return;
		}
		SipServletRequest ack = response.createAck();
		String body = new String(response.getRawContent(), StandardCharsets.UTF_8);
		if (!anchor.streams.isEmpty()) {
			SiprecOffer offer = SiprecOffer.parse(body, response.getContentType());
			negotiate(appId, ack, offer, 0, new ArrayList<>());
			return;
		}
		NetworkConnection leg = (i == 0) ? anchor.caller : anchor.callee;
		processOffer(leg, response.getRawContent(), answered -> {
			ack.setContent(answered.getMediaServerSdp(), "application/sdp");
			ack.send();
			if (i == 0) {
				ListenerAnchor.LIVE.get(appId).answerForCaller = answered.getMediaServerSdp();
				underLockNow(appId, 1);
			} else {
				listen(appId);
			}
		});
	}

	/// A SIPREC client's re-offer, one stream at a time, then the merged answer on the ACK.
	private void negotiate(String appId, SipServletRequest ack, SiprecOffer offer, int i, ArrayList<String> answers)
			throws Exception {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		if (anchor == null || i >= anchor.streams.size() || i >= offer.streams()) {
			byte[] sdp = offer.answer(answers).getBytes(StandardCharsets.UTF_8);
			if (anchor != null) {
				anchor.answerForCaller = sdp;
			}
			ack.setContent(sdp, "application/sdp");
			ack.send();
			listen(appId);
			return;
		}
		ListenerAnchor.Party party = anchor.parties.get(anchor.streams.get(i));
		processOffer(party.leg, offer.streamOffer(i).getBytes(StandardCharsets.UTF_8), answered -> {
			answers.add(new String(answered.getMediaServerSdp(), StandardCharsets.UTF_8));
			negotiate(appId, ack, offer, i + 1, answers);
		});
	}

	/// Every leg is on the fresh mix: start the next conversation.
	private static void listen(String appId) {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (anchor == null || app == null) {
			return;
		}
		ListenerSettings cfg = (ListenerServlet.settings == null) ? null : ListenerServlet.settings.getCurrent();
		new ListenerAnchor().startListening(app, anchor, cfg);
		sipLogger.warning("ListenerRehome: " + appId + " rebuilt on a new media session; a new conversation begins");
		LegWatch.publish(app, anchor.streams.isEmpty() ? "caller" : "recording client", "media-server-lost",
				"rebuilt");
	}

	/// Ask the next leg from inside a media continuation, which already holds the lock.
	private void underLockNow(String appId, int next) throws Exception {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (anchor != null && app != null) {
			ask(app, anchor, next);
		}
	}

	private interface LockedWork {
		Boolean run() throws Exception;
	}

	private static Boolean underLock(String appId, LockedWork work) {
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		if (!(app instanceof WlssSipApplicationSession) || !app.isValid()) {
			return null;
		}
		try {
			return (Boolean) ((WlssSipApplicationSession) app).doAction(work::run);
		} catch (Exception e) {
			sipLogger.warning("ListenerRehome: rebuilding " + appId + " failed: " + e);
			return Boolean.FALSE;
		}
	}
}
