package org.vorpal.blade.services.listener;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.media.mscontrol.MsControlException;
import javax.media.mscontrol.join.Joinable;
import javax.media.mscontrol.mixer.MediaMixer;
import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;

import org.vorpal.blade.framework.v3.media.siprec.SiprecOffer;

/// A SIPREC recording session (RFC 7866): an SBC forks a call to this application,
/// and the listener records it without being in the call's path.
///
/// The INVITE carries one SDP with a labelled m-line per stream and metadata saying
/// which participant sends which ([SiprecOffer]). Each stream gets its own network
/// connection on the media server, joined to the mixer the recorder taps, exactly as
/// an anchored call's two legs are; from there the recording, the transcript and the
/// per-party levels are [ListenerAnchor#startListening]'s, unchanged. What differs is
/// the naming: each stream's leg is an added party named from the metadata, so the
/// transcript says who spoke rather than which stream it came on.
///
/// The streams are negotiated one after another. The media server's answer is a
/// continuation keyed by the media session and the verb, so two offers in flight on
/// one session would overwrite each other's; each answer arms the next offer.
///
/// The continuations are kept on the replicated application session, so they capture
/// the leg URIs, never the connections themselves.
public class SiprecSession extends ListenerAnchor {

	private static final long serialVersionUID = 1L;

	/// SIP session attribute: this dialog is a recording session, so its BYE and
	/// re-INVITE are this application's, not the B2BUA's.
	static final String SIPREC = "org.vorpal.blade.listener.siprec";

	/// Whether an initial INVITE is a recording session: a multipart body carrying
	/// recording metadata. A SIPREC client may send metadata later, but every client
	/// in practice sends it with the INVITE, and without it a plain call with a
	/// multipart body would be mistaken for one.
	static boolean isRecordingSession(SipServletRequest request) throws IOException {
		String type = request.getContentType();
		if (!"INVITE".equals(request.getMethod()) || type == null || !type.toLowerCase().startsWith("multipart/")) {
			return false;
		}
		byte[] body = request.getRawContent();
		return body != null
				&& new String(body, StandardCharsets.UTF_8).toLowerCase().contains("application/rs-metadata+xml");
	}

	@Override
	public void process(SipServletRequest invite) throws ServletException, IOException {
		SipApplicationSession app = invite.getApplicationSession();
		SiprecOffer offer;
		try {
			offer = SiprecOffer.parse(new String(invite.getRawContent(), StandardCharsets.UTF_8),
					invite.getContentType());
		} catch (IllegalArgumentException e) {
			sipLogger.warning(invite, "SiprecSession: not a recording session we can read: " + e.getMessage());
			sendResponse(invite.createResponse(488, "Unreadable recording session"));
			return;
		}
		if (offer.streams() == 0) {
			sendResponse(invite.createResponse(488, "No streams offered"));
			return;
		}
		invite.getSession().setAttribute(SIPREC, Boolean.TRUE);
		try {
			Anchor anchor = new Anchor();
			anchor.ms = createMediaSession(app);
			anchor.mixer = anchor.ms.createMediaMixer(MediaMixer.AUDIO);
			try {
				Long id = org.vorpal.blade.framework.v2.analytics.Analytics.getVorpalId(app);
				anchor.vorpalId = (id == null) ? null : String.format("%08X", id);
			} catch (Throwable ignore) {
				// no correlator: nothing but a bus request needs it
			}
			ArrayList<String> legs = new ArrayList<>();
			for (int i = 0; i < offer.streams(); i++) {
				NetworkConnection leg = anchor.ms.createNetworkConnection(NetworkConnection.BASIC);
				join(leg, Joinable.Direction.DUPLEX, anchor.mixer);
				String uri = leg.getURI().toString();
				anchor.parties.put(uri, new Party(partyOf(offer, i), leg));
				anchor.streams.add(uri);
				legs.add(uri);
			}
			LIVE.put(app.getId(), anchor);
			// Who called whom, as the listener stamps an anchored call: the first
			// stream's sender is taken as the caller.
			stampFromMetadata(app, offer);
			sipLogger.info(invite, "SiprecSession: recording " + offer.streams() + " streams of " + anchor.vorpalId);
			negotiate(invite, offer, legs, 0, new ArrayList<>());
		} catch (MsControlException e) {
			sipLogger.severe(invite, "SiprecSession: the media server could not take the session: " + e);
			release(app.getId());
			sendResponse(invite.createResponse(500, "Media server unavailable"));
		}
	}

	/// Offer stream `i` to its leg; on the answer, offer the next. After the last,
	/// start listening, then answer the INVITE with the merged SDP.
	private void negotiate(SipServletRequest invite, SiprecOffer offer, ArrayList<String> legs, int i,
			ArrayList<String> answers) throws MsControlException {
		String appId = invite.getApplicationSession().getId();
		Anchor anchor = LIVE.get(appId);
		Party party = (anchor == null) ? null : anchor.parties.get(legs.get(i));
		if (party == null) {
			return;
		}
		processOffer(party.leg, offer.streamOffer(i).getBytes(StandardCharsets.UTF_8), answered -> {
			answers.add(new String(answered.getMediaServerSdp(), StandardCharsets.UTF_8));
			if (i + 1 < legs.size()) {
				negotiate(invite, offer, legs, i + 1, answers);
				return;
			}
			byte[] sdp = offer.answer(answers).getBytes(StandardCharsets.UTF_8);
			Anchor live = LIVE.get(appId);
			if (live != null) {
				live.answerForCaller = sdp;
			}
			// Listen before answering: a client may send media as soon as it has the
			// answer, ahead of its ACK, and what is said first is the part a
			// recording kept for an obligation cannot lose. Starting on the ACK cut
			// the first second of each stream on the rig.
			if (live != null) {
				ListenerSettings cfg = (ListenerServlet.settings == null) ? null : ListenerServlet.settings.getCurrent();
				startListening(invite.getApplicationSession(), live, cfg);
			}
			SipServletResponse ok = invite.createResponse(200);
			ok.setContent(sdp, "application/sdp");
			sendResponse(ok);
		});
	}

	/// Stream `i`'s party name: its sender's, else the stream's label.
	static String partyOf(SiprecOffer offer, int i) {
		SiprecOffer.Participant sender = offer.sender(i);
		if (sender != null) {
			return sender.party();
		}
		return "stream " + (offer.label(i) != null ? offer.label(i) : String.valueOf(i + 1));
	}

	private static void stampFromMetadata(SipApplicationSession app, SiprecOffer offer) {
		SiprecOffer.Participant from = offer.sender(0);
		SiprecOffer.Participant to = (offer.streams() > 1) ? offer.sender(1) : null;
		if (from != null && from.user() != null) {
			app.setAttribute("listener.from", from.user());
		}
		if (to != null && to.user() != null) {
			app.setAttribute("listener.to", to.user());
		}
	}
}
