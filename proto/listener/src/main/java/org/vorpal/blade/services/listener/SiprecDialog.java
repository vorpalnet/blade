package org.vorpal.blade.services.listener;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import javax.servlet.ServletException;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;

import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v2.sdp.Sdp;
import org.vorpal.blade.framework.v3.media.MediaDirection;
import org.vorpal.blade.framework.v3.media.SdpMedia;
import org.vorpal.blade.framework.v3.media.siprec.SiprecOffer;

/// The rest of a recording session's dialog. BYE ends it: the conversation is
/// committed and the media released, as an anchored call's end does. A re-INVITE (a
/// session refresh, a hold, or new metadata after a transfer) is answered with the
/// session's existing answer: the media server does not renegotiate an endpoint, and a
/// recording server never sends media. A stream the client marks `inactive` or
/// `recvonly` is on hold: it sends nothing by agreement, and [LegWatch] leaves it be
/// until a later re-INVITE marks it sending again. Anything else is acknowledged.
public class SiprecDialog extends Callflow {

	private static final long serialVersionUID = 1L;

	@Override
	public void process(SipServletRequest request) throws ServletException, IOException {
		String appId = request.getApplicationSession().getId();
		switch (request.getMethod()) {
		case "BYE":
			sendResponse(request.createResponse(200));
			ListenerAnchor.release(appId);
			break;
		case "INVITE":
			ListenerAnchor.Anchor anchor = ListenerAnchor.LIVE.get(appId);
			if (anchor != null) {
				noteHolds(anchor, request);
			}
			SipServletResponse ok = request.createResponse(200);
			if (anchor != null && anchor.answerForCaller != null) {
				ok.setContent(anchor.answerForCaller, "application/sdp");
			}
			sendResponse(ok);
			break;
		case "ACK":
			break;
		default:
			sendResponse(request.createResponse(200));
		}
	}

	/// Which streams the client now sends on, from the re-INVITE's offer; an offerless
	/// re-INVITE says nothing and changes nothing.
	static void noteHolds(ListenerAnchor.Anchor anchor, SipServletRequest request) {
		try {
			byte[] body = request.getRawContent();
			if (body == null || body.length == 0) {
				return;
			}
			SiprecOffer offer = SiprecOffer.parse(new String(body, StandardCharsets.UTF_8), request.getContentType());
			for (int i = 0; i < offer.streams() && i < anchor.streams.size(); i++) {
				List<MediaDirection> d = SdpMedia.captureDirections(Sdp.parse(offer.streamOffer(i)));
				MediaDirection direction = (d == null || d.isEmpty()) ? null : d.get(0);
				String leg = anchor.streams.get(i);
				if (direction == MediaDirection.INACTIVE || direction == MediaDirection.RECVONLY) {
					anchor.held.add(leg);
				} else {
					anchor.held.remove(leg);
				}
			}
		} catch (Exception unreadable) {
			// an offer we cannot read changes nothing about holds
		}
	}
}
