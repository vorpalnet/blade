package org.vorpal.blade.services.listener;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import javax.media.mscontrol.MediaErr;
import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;

import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v2.sdp.Sdp;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.media.ConversationRecording;
import org.vorpal.blade.framework.v3.media.MediaDirection;
import org.vorpal.blade.framework.v3.media.SdpMedia;
import org.vorpal.blade.framework.v3.media.manifest.ConversationManifest;
import org.vorpal.blade.framework.v3.media.manifest.MediaGap;

import com.bea.wcp.sip.WlssSipApplicationSession;

/// What the listener does when the media driver says a leg's media failed
/// ([org.vorpal.blade.framework.v3.media.MediaCallflow.MediaStreamListener]): no
/// audio from the network for the driver's timeout, or a WebRTC leg's ICE failed.
///
/// A leg on hold sends nothing by agreement, so a failure is ignored while the
/// call is paused for a hold, or while a SIPREC stream's sender has marked it
/// inactive. Otherwise the first report of a run asks the leg's dialog with a
/// re-INVITE carrying no SDP, which makes the far end offer its media in the 200:
///
/// - **No answer, 408 or 481:** the dialog is gone too, so the call is over.
///   Hang up every leg; the recording ends at the last audio heard.
/// - **A 200 whose offer moved the media:** the party moved without telling us
///   (a failed-over border controller, say). Rebuild the leg on the new address,
///   as [ListenerAnchor#moveLeg] does for a re-INVITE the party sends.
/// - **Any other answer:** the signalling lives and the media does not, which no
///   SIP can repair (a NAT binding, a firewall). The ACK carries our SDP as it
///   was, the manifest gets a [MediaGap.Reason#LOSS] gap, and an event goes out.
///   The call is hung up only once every leg has been without media for
///   [ListenerSettings#getDeadMediaSeconds].
///
/// The driver repeats the report every timeout while the leg stays silent and
/// says nothing when audio comes back. So reports less than [#RUN_GAP_MILLIS]
/// apart are one run, and a run that stops being reported has ended: its gap
/// ends at its last report, which is up to one timeout early.
///
/// Every outcome publishes [BladeEventTypes#CALL_MEDIA_FAILED].
public class LegWatch extends Callflow {
	private static final long serialVersionUID = 1L;

	/// Reports further apart than this start a new run. Comfortably more than
	/// the driver's repeat (15 s by default), so one missed report does not split
	/// a run in two.
	static final long RUN_GAP_MILLIS = 60_000;

	/// One leg's run of failure reports. Node-local, like the anchor it hangs on.
	static final class Run {
		final long since;
		volatile long last;
		volatile MediaGap gap;
		/// Whether this run's probe went out; a 491 or a busy dialog leaves it for the next report.
		volatile boolean probed;

		Run(long now) {
			this.since = now;
			this.last = now;
		}
	}

	@Override
	public void process(SipServletRequest request) throws ServletException, java.io.IOException {
		// never dispatched: driven by the media driver's reports
	}

	/// Entry point: the servlet registers this as the media stream listener.
	static void failed(String appId, String legUri, MediaErr err, String why) {
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		SipApplicationSession app = (anchor == null) ? null : getSipUtil().getApplicationSessionById(appId);
		if (!(app instanceof WlssSipApplicationSession) || !app.isValid()) {
			return;
		}
		try {
			((WlssSipApplicationSession) app).doAction(() -> {
				new LegWatch().handle(app, anchor, legUri, err, why);
				return null;
			});
		} catch (Exception e) {
			sipLogger.warning("LegWatch: could not act on " + appId + ": " + e);
		}
	}

	/// Under the call's lock.
	void handle(SipApplicationSession app, ListenerAnchor.Anchor anchor, String legUri, MediaErr err, String why)
			throws Exception {
		String leg = legName(anchor, legUri);
		if (leg == null) {
			return; // a leg this call no longer has
		}
		if (ListenerServlet.isPaused(app) || anchor.held.contains(legUri)) {
			anchor.failing.remove(legUri);
			sipLogger.fine("LegWatch: " + leg + " of " + app.getId() + " sends nothing on hold; " + why);
			return;
		}
		long now = System.currentTimeMillis();
		Run run = anchor.failing.get(legUri);
		if (run == null || now - run.last > RUN_GAP_MILLIS) {
			run = new Run(now);
			anchor.failing.put(legUri, run);
			sipLogger.warning("LegWatch: " + leg + " of " + app.getId() + ": " + why + "; asking its dialog");
			publish(app, leg, err, "probing");
		}
		run.last = now;
		if (!run.probed) {
			run.probed = probe(app, anchor, legUri, leg, err);
			return;
		}
		if (run.gap != null && anchor.record != null) {
			run.gap.setEndMillis(anchor.record.millis());
		}
		ListenerSettings cfg = (ListenerServlet.settings == null) ? null : ListenerServlet.settings.getCurrent();
		long deadMillis = (cfg == null) ? 0L : cfg.getDeadMediaSeconds() * 1000L;
		if (deadMillis > 0 && everyLegDead(anchor, now, deadMillis)) {
			publish(app, leg, err, "hung-up");
			ListenerAnchor.hangUp(app.getId(), "no leg has had media for " + (deadMillis / 1000) + " s");
		}
	}

	/// Ask the leg's dialog: a re-INVITE without SDP, so the 200 carries the far end's offer. One
	/// probe per dialog at a time: a SIPREC session's streams share one. False when nothing was
	/// sent, so the next report asks again.
	private boolean probe(SipApplicationSession app, ListenerAnchor.Anchor anchor, String legUri, String leg,
			MediaErr err) throws Exception {
		if (anchor.reinviteDirection != null) {
			return false; // a party's own re-INVITE is being answered; it says what we would ask
		}
		SipSession dialog = dialogOf(app, anchor, legUri);
		if (dialog == null || !anchor.probing.add(dialog.getId())) {
			return false;
		}
		final String appId = app.getId();
		final String cause = cause(err);
		final String dialogId = dialog.getId();
		sendRequest(dialog.createRequest("INVITE"), response -> probed(appId, legUri, leg, cause, dialogId, response));
		return true;
	}

	/// The dialog answered, or the container gave up on it (408).
	void probed(String appId, String legUri, String leg, String cause, String dialogId, SipServletResponse response)
			throws Exception {
		int status = response.getStatus();
		if (status < 200) {
			return;
		}
		SipApplicationSession app = response.getApplicationSession();
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		if (anchor != null) {
			anchor.probing.remove(dialogId);
		}
		if (status == 491) {
			// Another transaction on the dialog: ask again on the next report.
			Run run = (anchor == null) ? null : anchor.failing.get(legUri);
			if (run != null) {
				run.probed = false;
			}
			return;
		}
		if (status == 408 || status == 481) {
			sipLogger.warning(response, "LegWatch: " + leg + "'s dialog is gone too (" + status + "); the call is over");
			publish(app, leg, cause, "signalling-lost");
			ListenerAnchor.hangUp(appId, leg + "'s dialog answered " + status);
			return;
		}
		if (status >= 300) {
			// The dialog answered, so the signalling lives; it only declined to renegotiate.
			lost(app, anchor, legUri, leg, cause, status + " " + response.getReasonPhrase());
			return;
		}
		SipServletRequest ack = response.createAck();
		byte[] offer = response.getRawContent();
		NetworkConnection nc = (anchor == null) ? null : legOf(anchor, legUri);
		if (anchor == null || nc == null) {
			ack.send();
			return;
		}
		boolean anchored = nc == anchor.caller || nc == anchor.callee;
		MediaDirection direction = firstDirection(offer);
		if (anchored && offer != null && offer.length > 0
				&& AnchoredSdp.moved(nc.getSdpPortManager().getUserAgentSessionDescription(), offer)) {
			sipLogger.warning(response, "LegWatch: " + leg + " moved its media without saying so; rebuilding the leg");
			anchor.failing.remove(legUri);
			publish(app, leg, cause, "moved");
			CompletableFuture<byte[]> answer = new CompletableFuture<>();
			new ListenerAnchor().moveLeg(anchor, nc == anchor.caller, offer, answer);
			answer.whenComplete((sdp, t) -> ackLater(appId, ack, sdp, direction));
			return;
		}
		byte[] body = currentAnswer(anchor, nc, legUri, direction);
		if (body != null && offer != null && offer.length > 0) {
			ack.setContent(body, "application/sdp");
		}
		ack.send();
		lost(app, anchor, legUri, leg, cause, "the dialog answered and its media did not move");
	}

	/// The signalling lives and the media does not: a gap in the record and an event.
	private static void lost(SipApplicationSession app, ListenerAnchor.Anchor anchor, String legUri, String leg,
			String cause, String why) {
		sipLogger.warning("LegWatch: " + leg + " of " + app.getId() + " has no media and live signalling (" + why + ")");
		publish(app, leg, cause, "media-lost");
		Run run = (anchor == null) ? null : anchor.failing.get(legUri);
		ConversationRecording record = (anchor == null) ? null : anchor.record;
		ConversationManifest manifest = (record == null) ? null : record.manifest();
		if (run == null || manifest == null || manifest.getTracks().isEmpty()) {
			return;
		}
		long nowMillis = record.millis();
		long fromMillis = Math.max(0L, nowMillis - (System.currentTimeMillis() - run.since));
		MediaGap gap = new MediaGap(fromMillis, nowMillis, MediaGap.Reason.LOSS);
		gap.setDetail(leg + " sent no media (" + cause + ") while its signalling still answered; the gap starts "
				+ "when the media driver reported it, up to its timeout after the last audio");
		manifest.getTracks().get(0).addGap(gap);
		run.gap = gap;
	}

	/// Send a held ACK once a moved leg's fresh endpoint has answered.
	private static void ackLater(String appId, SipServletRequest ack, byte[] sdp, MediaDirection direction) {
		SipApplicationSession app = getSipUtil().getApplicationSessionById(appId);
		ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
		if (!(app instanceof WlssSipApplicationSession) || !app.isValid()) {
			return;
		}
		try {
			((WlssSipApplicationSession) app).doAction(() -> {
				if (sdp != null && anchor != null) {
					MediaDirection mine = (direction == null) ? MediaDirection.SENDRECV : direction.reverse();
					ack.setContent(AnchoredSdp.rewrite(sdp, mine, anchor.reissued.get()), "application/sdp");
				}
				ack.send();
				return null;
			});
		} catch (Exception e) {
			sipLogger.warning("LegWatch: could not acknowledge the rebuilt leg of " + appId + ": " + e);
		}
	}

	/// The SDP this leg's party last had from us, for the ACK that answers its offer.
	private static byte[] currentAnswer(ListenerAnchor.Anchor anchor, NetworkConnection nc, String legUri,
			MediaDirection offered) throws Exception {
		if (nc == anchor.caller || nc == anchor.callee) {
			anchor.reissued.incrementAndGet();
			return ListenerAnchor.anchoredSdp(anchor, nc,
					(offered == null) ? MediaDirection.SENDRECV : offered.reverse());
		}
		if (anchor.streams.contains(legUri)) {
			return anchor.answerForCaller; // a SIPREC session's merged answer
		}
		return nc.getSdpPortManager().getMediaServerSessionDescription();
	}

	/// Whether every leg of the call has been failing for `deadMillis`, its run still reported.
	static boolean everyLegDead(ListenerAnchor.Anchor anchor, long now, long deadMillis) {
		List<String> legs = legsOf(anchor);
		if (legs.isEmpty()) {
			return false;
		}
		for (String uri : legs) {
			Run run = anchor.failing.get(uri);
			if (run == null || now - run.last > RUN_GAP_MILLIS || now - run.since < deadMillis) {
				return false;
			}
		}
		return true;
	}

	/// Every leg the call's media flows on: the two anchored legs, and each added party or SIPREC stream.
	static List<String> legsOf(ListenerAnchor.Anchor anchor) {
		List<String> out = new ArrayList<>();
		if (anchor.caller != null) {
			out.add(anchor.caller.getURI().toString());
		}
		if (anchor.callee != null) {
			out.add(anchor.callee.getURI().toString());
		}
		out.addAll(anchor.parties.keySet());
		return out;
	}

	/// `caller`, `callee`, or the added party's or SIPREC stream's name; null when the leg is not this call's.
	static String legName(ListenerAnchor.Anchor anchor, String uri) {
		if (anchor.caller != null && uri.equals(anchor.caller.getURI().toString())) {
			return "caller";
		}
		if (anchor.callee != null && uri.equals(anchor.callee.getURI().toString())) {
			return "callee";
		}
		ListenerAnchor.Party party = anchor.parties.get(uri);
		return (party == null) ? null : party.label;
	}

	private static NetworkConnection legOf(ListenerAnchor.Anchor anchor, String uri) {
		if (anchor.caller != null && uri.equals(anchor.caller.getURI().toString())) {
			return anchor.caller;
		}
		if (anchor.callee != null && uri.equals(anchor.callee.getURI().toString())) {
			return anchor.callee;
		}
		ListenerAnchor.Party party = anchor.parties.get(uri);
		return (party == null) ? null : party.leg;
	}

	/// The SIP dialog that reaches a leg's party: the caller's, the callee's, an added party's, or a
	/// SIPREC session's one dialog with its recording client.
	static SipSession dialogOf(SipApplicationSession app, ListenerAnchor.Anchor anchor, String legUri) {
		String leg = legName(anchor, legUri);
		ListenerAnchor.Party party = anchor.parties.get(legUri);
		Iterator<?> sessions = app.getSessions("SIP");
		while (sessions.hasNext()) {
			Object s = sessions.next();
			if (!(s instanceof SipSession) || !((SipSession) s).isValid()
					|| ((SipSession) s).getState() != SipSession.State.CONFIRMED) {
				continue;
			}
			SipSession dialog = (SipSession) s;
			boolean siprec = dialog.getAttribute(SiprecSession.SIPREC) != null;
			boolean isParty = dialog.getAttribute(ListenerAnchor.PARTY) != null;
			boolean isCaller = dialog.getId().equals(anchor.callerSessionId);
			if (anchor.streams.contains(legUri) ? siprec
					: party != null ? dialog.getId().equals(party.dialogId)
							: "caller".equals(leg) ? isCaller : !isCaller && !isParty && !siprec) {
				return dialog;
			}
		}
		return null;
	}

	private static MediaDirection firstDirection(byte[] sdp) {
		try {
			if (sdp == null || sdp.length == 0) {
				return null;
			}
			List<MediaDirection> all = SdpMedia.captureDirections(Sdp.parse(new String(sdp, StandardCharsets.UTF_8)));
			return (all == null || all.isEmpty()) ? null : all.get(0);
		} catch (Exception unparseable) {
			return null;
		}
	}

	private static String cause(MediaErr err) {
		return MediaErr.CALL_DROPPED.equals(err) ? "ice-failed" : "no-audio";
	}

	private static void publish(SipApplicationSession app, String leg, MediaErr err, String outcome) {
		publish(app, leg, cause(err), outcome);
	}

	static void publish(SipApplicationSession app, String leg, String cause, String outcome) {
		try {
			Events.publish(app, BladeEventTypes.CALL_MEDIA_FAILED, f -> {
				f.put("leg", leg);
				f.put("cause", cause);
				f.put("outcome", outcome);
			});
		} catch (Throwable t) {
			sipLogger.fine("LegWatch: the event was not published: " + t);
		}
	}
}
