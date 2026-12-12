package org.vorpal.blade.services.tpcc.v1;

import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import javax.ejb.Asynchronous;
import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipSession;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.container.AsyncResponse;
import javax.ws.rs.container.Suspended;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.Response.Status;
import javax.ws.rs.core.UriInfo;

import org.vorpal.blade.framework.v3.Callflow;
import org.vorpal.blade.framework.v3.events.BladeEventTypes;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.services.tpcc.TpccServlet;
import org.vorpal.blade.services.tpcc.callflows.CreateDialog;
import org.vorpal.blade.framework.v3.media.CallflowHold;
import org.vorpal.blade.services.tpcc.v1.dialog.CallRequest;
import org.vorpal.blade.services.tpcc.v1.dialog.CallResponse;
import org.vorpal.blade.services.tpcc.v1.dialog.Dialog;
import org.vorpal.blade.services.tpcc.v1.dialog.DialogProperties;
import org.vorpal.blade.services.tpcc.v1.dialog.DialogResponse;
import org.vorpal.blade.services.tpcc.v1.dialog.DialogPutAttributes;
import org.vorpal.blade.services.tpcc.v1.session.SessionCreateRequest;
import org.vorpal.blade.services.tpcc.v1.session.SessionGetResponse;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;

/// 3PCC (Third-Party Call Control) REST API — the atomic command set a
/// controller chains to build and manage a call between two or more parties:
///
/// ```
/// POST   /call                                             -- ring `from`, then connect it to `to`
/// POST   /session                                          -- create a session, returns {sessionId}
/// POST   /dialog/{sessionId}                               -- create a dialog, returns {sessionId, dialogId}
/// GET    /dialog/{sessionId}                               -- list the session's dialogs
/// GET    /dialog/{sessionId}/{dialogId}                    -- one dialog's properties
/// PUT    /dialog/{sessionId}/{dialogId}                    -- set a dialog's attributes
/// PUT    /dialog/{sessionId}/{dialogA}/connect/{dialogB}   -- bridge two dialogs
/// POST   /dialog/{sessionId}/{dialogId}/connect            -- connect a dialog to a new party
/// DELETE /dialog/{sessionId}/{dialogId}                    -- tear a dialog down (BYE)
/// ```
///
/// A `sessionId` is the SIP application-session key; a `dialogId` is one dialog's
/// Vorpal dialog id (the `X-Vorpal-Dialog` attribute). Create returns the
/// dialogId so the caller can chain connect/delete; `GET /dialog/{sessionId}`
/// lets a UI discover and poll every dialog.
///
/// `POST /call` is RFC 3725 Flow I in one request: an offerless INVITE to `from`,
/// whose 200 OK carries the offer; an INVITE to `to` carrying that offer; and the
/// ACK to `from` carrying `to`'s answer. Unlike create+create+connect, `to` never
/// sees an offerless INVITE, so it works for a party that needs an offer up front
/// (a media-server application anchors media from the INVITE's SDP).
/// The cost: `from`'s 200 OK waits unacknowledged while `to` rings, and per
/// RFC 3261 13.3.1.4 `from` gives up on it after 64*T1 (32 s by default). Make `to` the party that answers at once: an
/// application, a media server, an auto-answer endpoint.
///
/// Not yet implemented (roadmap): per-dialog mute / hold (the framework ships
/// `CallflowMute` / `CallflowHold` / `CallflowResume`).
@OpenAPIDefinition(info = @Info(title = "3PCC API", version = "1", description = "Allows one entity (the controller) to set up and manage a call between two or more other parties."))
@Path("api/v1")
public class DialogAPI extends Callflow implements Serializable {

	private static final long serialVersionUID = 1L;

	/// Parks the JAX-RS async continuation (which is not serializable) in static
	/// memory so the SIP callback in `CreateDialog` can resume it, keyed by the
	/// dialog's SipSession id. Carries the `sessionId` so the resume can echo it back.
	public static class ResponseStuff {
		public UriInfo uriInfo;
		public AsyncResponse asyncResponse;
		public String sessionId;

		public ResponseStuff(UriInfo uriInfo, AsyncResponse asyncResponse, String sessionId) {
			this.uriInfo = uriInfo;
			this.asyncResponse = asyncResponse;
			this.sessionId = sessionId;
		}
	}

	public static Map<String, ResponseStuff> responseMap = new ConcurrentHashMap<>();

	public DialogAPI() {
		// no-arg ctor for JAX-RS per-request instantiation
	}

	/// Find one dialog (SipSession) in a session by its Vorpal dialog id. Returns
	/// null if the session or the requested dialog is absent. Replaces three
	/// copy-pasted loops that overwrote the requested id with the last one
	/// enumerated (so they always resolved the wrong dialog).
	@SuppressWarnings("unchecked")
	private SipSession findLeg(SipApplicationSession appSession, String dialogId) {
		if (appSession == null || dialogId == null) {
			return null;
		}
		for (SipSession sipSession : (Set<SipSession>) appSession.getSessionSet(SIP)) {
			if (dialogId.equals(this.getVorpalDialogId(sipSession))) {
				return sipSession;
			}
		}
		return null;
	}

	/// The user part of `sip:user@host` or `"Name" <sip:user@host>`; the
	/// string itself when it has none.
	static String userPart(String party) {
		if (party == null) {
			return null;
		}
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("sips?:([^@;>]+)@").matcher(party);
		return m.find() ? m.group(1) : party;
	}

	/// A unique 8-hex application-session key. This IS the sessionId the caller
	/// uses on every later request.
	private String newSessionId() {
		String sessionId;
		do {
			sessionId = String.format("%08X", ThreadLocalRandom.current().nextLong(0, 0xFFFFFFFFL));
		} while (sipUtil.getApplicationSessionByKey(sessionId, false) != null);
		return sessionId;
	}

	@POST
	@Asynchronous
	@Path("call")
	@Consumes({ MediaType.APPLICATION_JSON })
	@Operation(operationId = "call", summary = "Ring `from`, then call `to` with its offer and connect them; returns when `to` answers.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "400", description = "Missing from or to"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public void call(@RequestBody(description = "the two parties", required = true) CallRequest callData,
			@Suspended AsyncResponse asyncResponse) {

		if (callData == null || callData.from == null || callData.to == null) {
			asyncResponse.resume(Response.status(Status.BAD_REQUEST).build());
			return;
		}

		// Plain strings only: the callbacks below are call state and must serialize.
		String toLocal = callData.to.localParty;
		String toRemote = callData.to.remoteParty;
		String toRequestUri = callData.to.requestUri;

		try {
			String sessionId = newSessionId();
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, true);
			SipServletRequest fromInvite = createInvite(appSession, callData.from.localParty,
					callData.from.remoteParty, callData.from.requestUri);
			TpccServlet.responseMap.put(sessionId, asyncResponse);

			// Offerless, so `from`'s 200 OK carries the offer `to` will answer.
			sendRequest(fromInvite, (fromResponse) -> {
				if (failure(fromResponse)) {
					resumeCall(sessionId, fromResponse, null, null);
					return;
				}
				if (!successful(fromResponse)) {
					return;
				}

				SipServletRequest toInvite = createInvite(appSession, toLocal, toRemote, toRequestUri);
				copyContent(fromResponse, toInvite);
				// Linked, so a BYE from either party ends the other (and a hang-up
				// while `to` still rings cancels it).
				linkSession(fromResponse.getSession(), toInvite.getSession());

				sendRequest(toInvite, (toResponse) -> {
					if (successful(toResponse)) {
						sendRequest(copyContent(toResponse, fromResponse.createAck()));
						sendRequest(toResponse.createAck());
						Events.publish(appSession, BladeEventTypes.CALL_CONNECTED,
								data -> data.put("dialog", getVorpalDialogId(fromResponse.getSession()))
										.put("otherDialog", getVorpalDialogId(toResponse.getSession())));
						resumeCall(sessionId, toResponse, fromResponse.getSession(), toResponse.getSession());

					} else if (failure(toResponse)) {
						// `from` answered and is owed an ACK with an answer to its
						// offer; park it inactive, then hang it up.
						SipServletRequest ack = fromResponse.createAck();
						String answer = CallflowHold.inactiveAnswerFor(fromResponse);
						if (answer != null) {
							ack.setContent(answer.getBytes(StandardCharsets.UTF_8), "application/sdp");
						}
						sendRequest(ack);
						unlinkSessions(fromResponse.getSession(), toResponse.getSession());
						sendRequest(fromResponse.getSession().createRequest(BYE));
						resumeCall(sessionId, toResponse, fromResponse.getSession(), toResponse.getSession());
					}
				});
			});

			// The call begins here, at an API request, not at an inbound INVITE, so the
			// framework never publishes its start: every click-to-call showed under
			// Applications > Gaps as "never sends started" (ashburn, 2026-11-28).
			// Published after the INVITE is sent: sending mints the call's Vorpal id,
			// and published before it the event belongs to no call.
			String caller = userPart(callData.from.remoteParty), destination = userPart(toRemote);
			Events.publish(appSession, BladeEventTypes.CALL_STARTED,
					data -> data.put("caller", caller).put("destination", destination));

		} catch (Exception e) {
			sipLogger.severe(e);
			asyncResponse.resume(Response.status(500, e.getMessage()).build());
		}
	}

	/// An INVITE on `appSession` from `localParty` to `remoteParty`, sent to
	/// `requestUri` when one is given.
	private SipServletRequest createInvite(SipApplicationSession appSession, String localParty, String remoteParty,
			String requestUri) throws ServletException {
		SipServletRequest invite = sipFactory.createRequest(appSession, INVITE, localParty, remoteParty);
		if (requestUri != null) {
			invite.setRequestURI(sipFactory.createURI(requestUri));
		}
		return invite;
	}

	/// Resume-and-remove the parked continuation for a call with the response
	/// that settled it.
	private void resumeCall(String sessionId, SipServletResponse settled, SipSession fromLeg, SipSession toLeg) {
		AsyncResponse parked = TpccServlet.responseMap.remove(sessionId);
		if (parked != null) {
			CallResponse body = new CallResponse(sessionId,
					fromLeg != null ? getVorpalDialogId(fromLeg) : getVorpalDialogId(settled.getSession()),
					toLeg != null ? getVorpalDialogId(toLeg) : null, settled.getStatus(), settled.getReasonPhrase());
			parked.resume(Response.status(settled.getStatus(), settled.getReasonPhrase()).entity(body).build());
		}
	}

	@POST
	@Path("session")
	@Consumes({ MediaType.APPLICATION_JSON })
	@Operation(operationId = "createSession", summary = "Create a 3PCC session; returns the sessionId to use for its dialogs.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public Response createSession(
			@RequestBody(description = "optional session properties", required = false) SessionCreateRequest sessionData) {

		try {
			String sessionId = newSessionId();
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, true);

			if (sessionData != null) {
				if (sessionData.expires != null) {
					appSession.setExpires(sessionData.expires);
				}
				if (sessionData.attributes != null) {
					for (Entry<String, String> entry : sessionData.attributes.entrySet()) {
						appSession.setAttribute("3pcc_" + entry.getKey(), entry.getValue());
					}
				}
			}

			sipLogger.info(appSession, "3PCC createSession: sessionId=" + sessionId);
			return Response.ok(Collections.singletonMap("sessionId", sessionId)).build();

		} catch (Exception e) {
			sipLogger.severe(e);
			return Response.status(500, e.getMessage()).build();
		}
	}

	@POST
	@Asynchronous
	@Path("dialog/{sessionId}")
	@Consumes({ MediaType.APPLICATION_JSON })
	@Operation(operationId = "createDialog", summary = "Create a new dialog (dialog); returns its dialogId.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Session Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public void createDialog(
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@RequestBody(description = "the party to call", required = true) Dialog dialogData,
			@Context UriInfo uriInfo, @Suspended AsyncResponse asyncResponse) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);

			if (appSession != null) {

				SipServletRequest invite = sipFactory.createRequest(appSession, INVITE, dialogData.localParty,
						dialogData.remoteParty);

				if (dialogData.requestUri != null) {
					invite.setRequestURI(sipFactory.createURI(dialogData.requestUri));
				}

				// OFFERLESS initial INVITE (RFC 3725 Flow I): the party answers
				// with its real offer and CreateDialog answers in the ACK with an
				// RFC 3264 inactive SDP — media parked until connectDialogs
				// re-INVITEs to bridge the call.

				// Park the async continuation (not serializable) in static memory,
				// keyed by the dialog's SipSession id, for CreateDialog to resume.
				responseMap.put(invite.getSession().getId(), new ResponseStuff(uriInfo, asyncResponse, sessionId));

				CreateDialog cd = new CreateDialog();
				cd.invoke(invite);

			} else {
				asyncResponse.resume(Response.status(Status.NOT_FOUND).build());
			}

		} catch (Exception e) {
			sipLogger.severe(e);
			asyncResponse.resume(Response.status(500, e.getMessage()).build());
		}
	}

	@GET
	@Path("dialog/{sessionId}")
	@Operation(operationId = "listDialogs", summary = "List every dialog in a session, keyed by dialogId.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Session Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public Response listDialogs(@Context UriInfo uriInfo,
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			if (appSession == null) {
				return Response.status(Status.NOT_FOUND).build();
			}
			return Response.ok(new SessionGetResponse(appSession)).build();

		} catch (Exception e) {
			sipLogger.severe(e);
			return Response.status(500, e.getMessage()).build();
		}
	}

	@GET
	@Path("dialog/{sessionId}/{dialogId}")
	@Operation(operationId = "getDialog", summary = "Get one dialog's properties.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public Response getDialog(@Context UriInfo uriInfo,
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@Parameter(required = true, example = "BA5E", description = "Dialog ID") @PathParam("dialogId") String dialogId) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			SipSession dialog = findLeg(appSession, dialogId);

			if (dialog == null) {
				return Response.status(Status.NOT_FOUND).build();
			}
			return Response.ok(new DialogProperties(dialog)).build();

		} catch (Exception e) {
			sipLogger.severe(e);
			return Response.status(500, e.getMessage()).build();
		}
	}

	@PUT
	@Path("dialog/{sessionId}/{dialogId}")
	@Consumes({ MediaType.APPLICATION_JSON })
	@Operation(operationId = "setDialogAttributes", summary = "Set a dialog's attributes.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public Response setDialogAttributes(@Context UriInfo uriInfo,
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@Parameter(required = true, example = "BA5E", description = "Dialog ID") @PathParam("dialogId") String dialogId,
			@RequestBody(description = "attributes to set", required = true) DialogPutAttributes dialogData) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			SipSession dialog = findLeg(appSession, dialogId);

			if (dialog == null) {
				return Response.status(Status.NOT_FOUND).build();
			}

			if (dialogData != null && dialogData.attributes != null) {
				for (Entry<String, String> entry : dialogData.attributes.entrySet()) {
					dialog.setAttribute("3pcc_" + entry.getKey(), entry.getValue());
				}
			}
			return Response.ok().build();

		} catch (Exception e) {
			sipLogger.severe(e);
			return Response.status(500, e.getMessage()).build();
		}
	}

	@PUT
	@Asynchronous
	@Path("dialog/{sessionId}/{dialogId}/connect/{dialogId2}")
	@Operation(operationId = "connectDialogs", summary = "Bridge two dialogs together.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Session or Dialog Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public void connectDialogs(@Context UriInfo uriInfo,
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@Parameter(required = true, example = "BA5E", description = "Dialog ID") @PathParam("dialogId") String dialogId,
			@Parameter(required = true, example = "BA11", description = "Dialog ID") @PathParam("dialogId2") String dialogId2,
			@Suspended AsyncResponse asyncResponse) {

		// Park the async continuation (not serializable) keyed by the sessionId
		// (a String path param — non-null). The former code keyed on
		// getVorpalSessionId(appSession), which is null for a REST-created
		// session, throwing a null-key NPE into ConcurrentHashMap.
		TpccServlet.responseMap.put(sessionId, asyncResponse);

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			SipSession aliceLeg = findLeg(appSession, dialogId);
			SipSession bobLeg = findLeg(appSession, dialogId2);

			if (aliceLeg == null || bobLeg == null) {
				resumeConnect(sessionId, Response.status(Status.NOT_FOUND).build());
				return;
			}

			SipServletRequest aliceRequest = aliceLeg.createRequest(INVITE);
			SipServletRequest bobRequest = bobLeg.createRequest(INVITE);

			// Offerless re-INVITE Alice; take her SDP offer to Bob; feed Bob's
			// answer back to Alice in her ACK; ACK Bob. Bridge complete.
			sendRequest(aliceRequest, (aliceResponse) -> {
				if (!successful(aliceResponse)) {
					// provisional responses simply keep waiting; only a final
					// non-2xx ends the attempt.
					if (failure(aliceResponse)) {
						resumeConnect(sessionId, Response
								.status(aliceResponse.getStatus(), aliceResponse.getReasonPhrase()).build());
					}
					return;
				}

				sendRequest(copyContent(aliceResponse, bobRequest), (bobResponse) -> {
					if (!successful(bobResponse)) {
						if (failure(bobResponse)) {
							// resume with BOB's status, not Alice's success.
							resumeConnect(sessionId, Response
									.status(bobResponse.getStatus(), bobResponse.getReasonPhrase()).build());
						}
						return;
					}

					// ACK Alice with Bob's answer; ACK Bob.
					sendRequest(copyContent(bobResponse, aliceResponse.createAck()));
					sendRequest(bobResponse.createAck());
					Events.publish(appSession, BladeEventTypes.CALL_CONNECTED, data -> data
							.put("dialog", dialogId).put("otherDialog", dialogId2));

					resumeConnect(sessionId,
							Response.status(aliceResponse.getStatus(), aliceResponse.getReasonPhrase()).build());
				});
			});

		} catch (Exception e) {
			sipLogger.severe(e);
			resumeConnect(sessionId, Response.status(500, e.getMessage()).build());
		}
	}

	/// Connect a dialog the session already holds to a new party: RFC 3725 Flow I with the first
	/// party already up. An offerless re-INVITE asks the dialog for a fresh offer, the new party
	/// gets an INVITE carrying it, and its answer goes back in the ACK. The new party never sees an
	/// offerless INVITE, so it may be an application or a media server, as in [#call].
	///
	/// The two dialogs are linked, so a BYE from either party ends the other. A controller that
	/// wants to keep the first party on the line and walk it from party to party deletes the old
	/// party's dialog itself (a BYE the API sends ends only that dialog), then connects the next.
	/// If the new party refuses, the first dialog is parked again.
	@POST
	@Asynchronous
	@Path("dialog/{sessionId}/{dialogId}/connect")
	@Consumes({ MediaType.APPLICATION_JSON })
	@Operation(operationId = "connectTo", summary = "Connect an existing dialog to a new party; returns the new party's dialogId once it answers.")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Session or Dialog Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public void connectTo(
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@Parameter(required = true, example = "BA5E", description = "Dialog ID") @PathParam("dialogId") String dialogId,
			@RequestBody(description = "the party to connect it to", required = true) Dialog party,
			@Suspended AsyncResponse asyncResponse) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			SipSession leg = findLeg(appSession, dialogId);
			if (leg == null || party == null || party.remoteParty == null) {
				asyncResponse.resume(Response.status(leg == null ? Status.NOT_FOUND : Status.BAD_REQUEST).build());
				return;
			}
			// Plain strings only: the callbacks below are call state and must serialize.
			String local = party.localParty, remote = party.remoteParty, requestUri = party.requestUri;
			String parkedKey = sessionId + "/" + dialogId + "/" + Long.toHexString(ThreadLocalRandom.current().nextLong());
			TpccServlet.responseMap.put(parkedKey, asyncResponse);

			// Offerless, so the dialog's 200 OK carries a fresh offer for the new party.
			sendRequest(leg.createRequest(INVITE), (legResponse) -> {
				if (failure(legResponse)) {
					resumeParked(parkedKey, Response.status(legResponse.getStatus(), legResponse.getReasonPhrase()).build());
					return;
				}
				if (!successful(legResponse)) {
					return;
				}

				// copyContent links the two dialogs, here and in the ACK below: a BYE from either
				// party ends the other, as in any two-party call.
				SipServletRequest invite = createInvite(appSession, local, remote, requestUri);
				copyContent(legResponse, invite);

				sendRequest(invite, (partyResponse) -> {
					if (successful(partyResponse)) {
						sendRequest(copyContent(partyResponse, legResponse.createAck()));
						sendRequest(partyResponse.createAck());
						String partyDialog = getVorpalDialogId(partyResponse.getSession());
						Events.publish(appSession, BladeEventTypes.CALL_CONNECTED,
								data -> data.put("dialog", dialogId).put("otherDialog", partyDialog));
						resumeParked(parkedKey, Response.ok(new DialogResponse(sessionId, partyDialog,
								partyResponse.getStatus(), partyResponse.getReasonPhrase())).build());

					} else if (failure(partyResponse)) {
						// The dialog is owed an ACK answering its offer: park it again.
						SipServletRequest ack = legResponse.createAck();
						String answer = CallflowHold.inactiveAnswerFor(legResponse);
						if (answer != null) {
							ack.setContent(answer.getBytes(StandardCharsets.UTF_8), "application/sdp");
						}
						sendRequest(ack);
						resumeParked(parkedKey, Response
								.status(partyResponse.getStatus(), partyResponse.getReasonPhrase()).build());
					}
				});
			});

		} catch (Exception e) {
			sipLogger.severe(e);
			asyncResponse.resume(Response.status(500, e.getMessage()).build());
		}
	}

	/// Resume-and-remove a continuation parked under its own key.
	private static void resumeParked(String key, Response response) {
		AsyncResponse parked = TpccServlet.responseMap.remove(key);
		if (parked != null) {
			parked.resume(response);
		}
	}

	/// Resume-and-remove the parked continuation for a connect, so the static
	/// map never leaks an entry after the response is sent.
	private void resumeConnect(String sessionId, Response response) {
		AsyncResponse parked = TpccServlet.responseMap.remove(sessionId);
		if (parked != null) {
			parked.resume(response);
		}
	}

	/// Set on the application session once a DELETE has reported the call's end.
	private static final String COMPLETED_ATTR = "tpcc.completedReported";

	@DELETE
	@Asynchronous
	@Path("dialog/{sessionId}/{dialogId}")
	@Operation(operationId = "deleteDialog", summary = "Tear a dialog down (send BYE).")
	@ApiResponses(value = { @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "404", description = "Not Found"),
			@ApiResponse(responseCode = "500", description = "Internal Server Error") })
	public void deleteDialog(@Context UriInfo uriInfo,
			@Parameter(required = true, example = "ABCD6789", description = "Session ID") @PathParam("sessionId") String sessionId,
			@Parameter(required = true, example = "BA5E", description = "Dialog ID") @PathParam("dialogId") String dialogId,
			@Suspended AsyncResponse asyncResponse) {

		try {
			SipApplicationSession appSession = sipUtil.getApplicationSessionByKey(sessionId, false);
			SipSession dialog = findLeg(appSession, dialogId);

			if (dialog == null) {
				asyncResponse.resume(Response.status(Status.NOT_FOUND).build());
				return;
			}

			// The callback is call state and must serialize, so it carries a key to the
			// parked AsyncResponse, never the AsyncResponse itself.
			// A hang-up from the API ends the call here, so this app reports the end
			// itself: the framework reports it only for a BYE that arrives. Once per
			// call, though the page ends each leg with its own DELETE.
			if (dialog.getState() == SipSession.State.CONFIRMED && appSession.getAttribute(COMPLETED_ATTR) == null) {
				appSession.setAttribute(COMPLETED_ATTR, Boolean.TRUE);
				Events.publish(appSession, BladeEventTypes.CALL_COMPLETED, data -> data
						.put("dialog", dialogId).put("disconnector", "api"));
			}

			String parkedKey = sessionId + "/" + dialogId + "/" + Long.toHexString(ThreadLocalRandom.current().nextLong());
			TpccServlet.responseMap.put(parkedKey, asyncResponse);
			sendRequest(dialog.createRequest(BYE), (byeResponse) -> {
				AsyncResponse parked = TpccServlet.responseMap.remove(parkedKey);
				if (parked != null) {
					parked.resume(Response.status(byeResponse.getStatus(), byeResponse.getReasonPhrase()).build());
				}
			});

		} catch (Exception e) {
			sipLogger.severe(e);
			asyncResponse.resume(Response.status(500, e.getMessage()).build());
		}
	}

	@Override
	public void process(SipServletRequest request) throws ServletException, IOException {
		throw new ServletException("DialogAPI is REST-initiated; it never handles an inbound SIP request.");
	}

}
