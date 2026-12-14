package org.vorpal.blade.services.webrtc;

import java.nio.charset.StandardCharsets;


import javax.media.mscontrol.networkconnection.NetworkConnection;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;

import org.vorpal.blade.framework.v3.media.MediaCallflow;

import com.fasterxml.jackson.databind.node.ObjectNode;

/// What both directions of a browser call do the same way.
///
/// A call is either [InboundToBrowser] or [OutboundFromBrowser] depending on who dialled, and up to
/// the moment it is answered the two have almost nothing in common. After that they are the same
/// call: one browser on a WebSocket, one dialog on the network, and the same two things can happen
/// to it — the browser presses a key, or the far end re-offers. Handling those twice, once per
/// direction, is how the two copies drift.
public abstract class WebrtcCallflow extends MediaCallflow {
	private static final long serialVersionUID = 1L;

	protected static final String SDP_TYPE = "application/sdp";

	/// Advertised tone length on an out-of-band digit. Nothing plays it locally — the far end decides
	/// what to do with the duration — so this only has to be a plausible keypress.
	protected static final int DTMF_DURATION_MS = 250;

	// ---- DTMF ---------------------------------------------------------------------------------

	/// Forward every digit the browser presses to the far end for the rest of the call, as a SIP
	/// `INFO`.
	///
	/// **Repeating, not one-shot.** Digits recur (a caller keying an account number sends a dozen),
	/// and re-arming after each would leave a window in which one is dropped. [BrowserSignals] names
	/// this exact case.
	///
	/// Signaling-plane because it has to work on both media paths: a relayed call has no media
	/// session to inject a tone into, its audio being encrypted end to end, and the INFO rides the
	/// dialog either way. A far end that refuses INFO digits is logged; the browser keeps the call.
	protected void expectDtmf(SipApplicationSession app, SipSession dialog) {
		BrowserSignals.expectRepeating(app, SignalProtocol.CALL_DTMF, event -> {
			String digit = SignalProtocol.field(event, "digit");
			if (digit != null) {
				sendInfoDtmf(dialog, digit, DTMF_DURATION_MS, response -> {
					if (response.getStatus() >= 300) {
						sipLogger.warning(response, "webrtc: far end refused DTMF '" + digit + "': "
								+ response.getStatus() + " " + response.getReasonPhrase());
					}
				});
			}
		});
	}

	// ---- events from the far side ---------------------------------------------------------------


	/// Record this browser call by its Vorpal-ID, so events an application sends it on the bus
	/// reach its socket ([FarSideEvents]). Called once the call is established.
	protected static void rememberCall(javax.servlet.sip.SipApplicationSession app, String aor, String callId) {
		app.setAttribute(CallHandover.ESTABLISHED, Boolean.TRUE);
		BrowserCalls.remember(getVorpalSessionId(app), aor, callId);
	}

	// ---- re-INVITE ----------------------------------------------------------------------------

	/// Handle a re-INVITE for the rest of the call.
	///
	/// Without this a re-offer found no callback and no callflow — `WebrtcServlet.chooseCallflow`
	/// answers only *initial* INVITEs — and `AsyncSipServlet` replied `501`. A phone putting a
	/// browser on hold got an error, and so would the re-INVITE that moves an established relayed
	/// call onto a media server.
	///
	/// Re-armed after each one, because `expectRequest` is one-shot and a call is re-offered
	/// repeatedly in normal use: hold, unhold, a session refresh, a codec change.
	///
	/// `networkLeg` is null on the pass-through path, where there is no media server and the browser
	/// owns the SDP; non-null on the anchored path, where the media server answers and the browser
	/// need never hear about it.
	protected void expectReoffer(SipApplicationSession app, SipSession dialog, String aor, String callId,
			NetworkConnection networkLeg) {
		expectRequest(dialog, "INVITE", reinvite -> onReoffer(reinvite, app, aor, callId, networkLeg));
		expectBrowserReoffer(app, dialog, aor, callId, networkLeg != null);
	}

	/// Take the browser's own re-offer ([SignalProtocol#CALL_REOFFER]) for the rest of the call: a
	/// phone that changed networks restarts ICE from the new one, and the offer goes to the far end
	/// as a re-INVITE. Its answer goes back as [SignalProtocol#CALL_REANSWER].
	///
	/// Pass-through only. On the anchored path the browser's half of the media ends on the media
	/// server, which would have to take the new offer itself; that is refused, and the page keeps
	/// the call it has.
	private void expectBrowserReoffer(SipApplicationSession app, SipSession dialog, String aor, String callId,
			boolean anchored) {
		BrowserSignals.expect(app, SignalProtocol.CALL_REOFFER, event -> {
			String sdp = SignalProtocol.field(event, "sdp");
			if (anchored || sdp == null) {
				expectBrowserReoffer(app, dialog, aor, callId, anchored);
				BrowserRegistry.deliver(aor, SignalProtocol.event(SignalProtocol.CALL_REANSWER, callId,
						SignalProtocol.data().put("status", 488).put("reason",
								anchored ? "this call's media is anchored and cannot be re-offered from the browser"
										: "call.reoffer needs an sdp")));
				return;
			}
			SipServletRequest reinvite = dialog.createRequest("INVITE");
			reinvite.setContent(sdp.getBytes(StandardCharsets.UTF_8), SDP_TYPE);
			sendRequest(reinvite, response -> {
				int status = response.getStatus();
				if (status < 200) {
					return;
				}
				expectBrowserReoffer(app, dialog, aor, callId, anchored);
				if (status >= 300) {
					sipLogger.warning(response, "webrtc: the far end refused the browser's re-offer: " + status);
					BrowserRegistry.deliver(aor, SignalProtocol.event(SignalProtocol.CALL_REANSWER, callId,
							SignalProtocol.data().put("status", status).put("reason", response.getReasonPhrase())));
					return;
				}
				response.createAck().send();
				byte[] answer = sdpOf(response);
				ObjectNode data = SignalProtocol.data().put("status", status);
				if (answer != null) {
					data.put("sdp", new String(answer, StandardCharsets.UTF_8));
				}
				BrowserRegistry.deliver(aor, SignalProtocol.event(SignalProtocol.CALL_REANSWER, callId, data));
			});
		});
	}

	private void onReoffer(SipServletRequest reinvite, SipApplicationSession app, String aor, String callId,
			NetworkConnection networkLeg) throws Exception {

		expectReoffer(app, reinvite.getSession(), aor, callId, networkLeg);
		byte[] reoffer = sdpOf(reinvite);

		if (networkLeg != null) {
			// Anchored: this belongs to the network dialog alone. The browser's dialog is untouched, so it
			// is not told and does not re-key — the point of anchoring is that the two negotiations
			// are independent of each other.
			if (reoffer == null) {
				// No SDP: the media server offers in the 200 OK, and the answer comes back in the ACK.
				generateOffer(networkLeg, offered -> {
					if (!offered.isSuccessful()) {
						sipLogger.warning(reinvite, "webrtc: the media server made no offer for the re-INVITE: "
								+ offered.getErrorText());
						sendResponse(reinvite.createResponse(500, "Server Internal Error"));
						return;
					}
					SipServletResponse ok = reinvite.createResponse(200);
					ok.setContent(offered.getMediaServerSdp(), SDP_TYPE);
					sendResponse(ok, ack -> {
						byte[] answer = sdpOf(ack);
						if (answer != null) {
							processAnswer(networkLeg, answer, processed -> {
								if (!processed.isSuccessful()) {
									sipLogger.warning(ack, "webrtc: the media server refused the answer in the ACK: "
											+ processed.getErrorText());
								}
							});
						}
					});
				});
			} else {
				processOffer(networkLeg, reoffer, answerEvent -> {
					if (!answerEvent.isSuccessful()) {
						sipLogger.warning(reinvite, "webrtc: the media server refused the re-INVITE's offer: "
								+ answerEvent.getErrorText());
						sendResponse(reinvite.createResponse(488, "Not Acceptable Here"));
						return;
					}
					SipServletResponse ok = reinvite.createResponse(200);
					ok.setContent(answerEvent.getMediaServerSdp(), SDP_TYPE);
					sendResponse(ok);
				});
			}
			return;
		}

		// Pass-through: the browser owns both halves of this negotiation, so the offer goes to it and
		// its answer is the answer. This is the path a media-server escalation from the far side
		// arrives on, and it needs no escalation-specific code — a re-INVITE carrying new SDP is
		// handled exactly the way the original INVITE was.
		if (reoffer == null) {
			// A re-INVITE with no SDP asks *us* to offer, and on this path there is nothing to offer
			// with: no media server, and a browser cannot be made to produce an offer on demand.
			sipLogger.warning(reinvite, "webrtc: re-INVITE with no SDP on a pass-through call; "
					+ "nothing here can generate an offer without a media server");
			sendResponse(reinvite.createResponse(488, "Not Acceptable Here"));
			return;
		}

		BrowserSignals.expect(app, SignalProtocol.CALL_ANSWER, answer -> {
			String browserAnswer = SignalProtocol.field(answer, "sdp");
			if (browserAnswer == null) {
				sendResponse(reinvite.createResponse(488, "Not Acceptable Here"));
				return;
			}
			SipServletResponse ok = reinvite.createResponse(200);
			ok.setContent(browserAnswer.getBytes(StandardCharsets.UTF_8), SDP_TYPE);
			sendResponse(ok);
		});
		BrowserRegistry.deliver(aor,
				SignalProtocol.sdp(SignalProtocol.CALL_UPDATE, callId, new String(reoffer, StandardCharsets.UTF_8)));
	}
}
