package org.vorpal.blade.services.proxy.registrar.v3;

import java.io.IOException;
import java.io.Serializable;
import java.util.LinkedList;
import java.util.List;
import java.util.logging.Level;

import javax.servlet.ServletException;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;
import javax.servlet.sip.SipServletResponse;
import javax.servlet.sip.SipURI;
import javax.servlet.sip.URI;
import javax.servlet.sip.ar.SipApplicationRoutingDirective;

import org.vorpal.blade.framework.AsyncSipServlet;
import org.vorpal.blade.framework.Callback;
import org.vorpal.blade.framework.v3.Callflow;

/// Forks an initial INVITE to every contact registered for the account — a
/// forking B2BUA built on [Callflow#sendRequestsInParallel]: the first 2xx
/// wins and the framework CANCELs the losing dialogs. With `session:passthru`
/// set, the INVITE is proxied instead and the service leaves the call; the
/// container then answers the caller, so this callflow neither rings nor
/// answers it itself ([Callflow#isPassthru]).
///
/// When the account has no device to call but has push bindings (RFC 8599: devices asleep that
/// left a Web Push subscription), the call waits instead of failing: every
/// device gets a push naming the caller (the caller hears ringing, except under passthru, where the
/// call must stay unanswered to be proxied later), and once a second the call looks again for a live contact,
/// which the woken device registers when its app opens. The first one found gets the call. When none
/// comes within `pushWaitSeconds`, or the caller gives up first, the devices get a second push that
/// turns the ringing notification into a missed call.
public class InviteCallflow extends Callflow implements Serializable {
	private static final long serialVersionUID = 397213565821542521L;

	@Override
	public void process(SipServletRequest aliceRequest) throws ServletException, IOException {
		// The caller's answer to this service's digest challenge is spent here: the container has
		// already checked it. Forwarded, it reaches the next hop, and a carrier that sees credentials
		// for a realm not its own refuses the call (403) instead of challenging for its own.
		aliceRequest.removeHeader("Proxy-Authorization");
		String accountName = AsyncSipServlet.getAccountName(aliceRequest.getRequestURI());
		Settings settings = PRServlet.settingsManager.getCurrent();
		List<URI> contacts = liveContacts(accountName, aliceRequest);

		if (contacts.isEmpty() && forwards(settings.getForwardUnregistered(), aliceRequest.getRequestURI())) {
			if (!assertOutsideCaller(aliceRequest, settings)) {
				sendResponse(aliceRequest.createResponse(403, "Outside calls are not enabled for this account"));
				return;
			}
			contacts = new LinkedList<>();
			contacts.add(aliceRequest.getRequestURI());
		} else if (contacts.isEmpty() && Boolean.TRUE.equals(settings.getProxyOnUnregistered())) {
			contacts = new LinkedList<>();
			contacts.add(aliceRequest.getRequestURI());
		}

		if (sipLogger.isLoggable(Level.FINER)) {
			sipLogger.finer(aliceRequest,
					"InviteCallflow.process - accountName=" + accountName + ", contacts=" + contacts);
		}

		if (contacts.isEmpty()) {
			List<String> sleeping = pushHandles(accountName);
			int wait = (settings.getPushWaitSeconds() == null) ? 30 : settings.getPushWaitSeconds();
			if (!sleeping.isEmpty() && wait > 0 && Wake.configured(settings)) {
				awaken(aliceRequest, accountName, sleeping, wait, settings);
				return;
			}
			// Only true wisdom consists in knowing that you know nothing.
			sendResponse(aliceRequest.createResponse(404));
			return;
		}

		fork(aliceRequest, contacts, settings);
	}

	/// True when `pattern` (the `forwardUnregistered` setting) is set and matches the whole user part of
	/// the called URI. A URI with no user part never matches.
	static boolean forwards(String pattern, URI called) {
		if (pattern == null || pattern.isBlank() || !(called instanceof SipURI)) {
			return false;
		}
		String user = ((SipURI) called).getUser();
		return user != null && user.matches(pattern);
	}

	/// True when the caller may call out: the container authenticated them (a request from a trusted
	/// host carries no name) and `outsideCallers` lists that name. Then P-Asserted-Identity is set to
	/// the caller ID it maps to, replacing whatever the caller sent, so the gateway can present it.
	private boolean assertOutsideCaller(SipServletRequest request, Settings settings) {
		java.security.Principal principal = request.getUserPrincipal();
		String name = (principal == null) ? null : principal.getName();
		String callerId = (name == null || settings.getOutsideCallers() == null) ? null
				: settings.getOutsideCallers().get(name);
		sipLogger.fine(request, "InviteCallflow - outside call by " + name + ", caller ID " + callerId);
		if (callerId == null || callerId.isBlank()) {
			sipLogger.info(request, "InviteCallflow - outside call refused: " + (name == null
					? "no authenticated account" : name + " is not in outsideCallers"));
			return false;
		}
		String host = (request.getFrom().getURI() instanceof SipURI from) ? from.getHost() : "invalid";
		String number = callerId.trim().startsWith("+") ? callerId.trim() : "+" + callerId.trim();
		request.setHeader("P-Asserted-Identity", "<sip:" + number + "@" + host + ">");
		return true;
	}

	/// The account's callable contacts: the live ones, not its push bindings.
	private static List<URI> liveContacts(String accountName, SipServletRequest request) {
		Registrar registrar = registrar(accountName);
		return (registrar == null) ? new LinkedList<>() : registrar.getContacts(request);
	}

	private static List<String> pushHandles(String accountName) {
		Registrar registrar = registrar(accountName);
		return (registrar == null) ? new LinkedList<>() : registrar.getPushHandles();
	}

	private static Registrar registrar(String accountName) {
		SipApplicationSession registrarSession = sipUtil.getApplicationSessionByKey(accountName, false);
		return (registrarSession == null) ? null : (Registrar) registrarSession.getAttribute("registrar");
	}

	/// Ring the caller, wake the account's devices, and look for a live contact once a second until
	/// one registers, the caller gives up, or `wait` seconds pass.
	private void awaken(SipServletRequest aliceRequest, String accountName, List<String> sleeping, int wait,
			Settings settings) throws ServletException, IOException {
		SipApplicationSession appSession = aliceRequest.getApplicationSession();
		String callId = appSession.getId();
		String caller = callerOf(aliceRequest);
		String address = addressOf(aliceRequest);
		// Ringing, unless this service is to proxy the call once a device wakes: the container lets an
		// application proxy only a request it has not answered itself, even provisionally. The caller's
		// own phone keeps up its ringback meanwhile.
		if (!isPassthru()) {
			sendResponse(aliceRequest.createResponse(180));
		}
		Wake.ring(settings, sleeping, caller, address, callId, wait);
		sipLogger.info(aliceRequest, "proxy-registrar: " + accountName + " is asleep on " + sleeping.size()
				+ " device(s); waking them, waiting up to " + wait + "s");
		long deadline = System.currentTimeMillis() + wait * 1000L;
		startTimer(appSession, 1000, 1000, true, false, (timer) -> {
			if (aliceRequest.isCommitted()) {
				// The caller hung up while the devices were waking: the container has answered 487.
				timer.cancel();
				Wake.missed(PRServlet.settingsManager.getCurrent(), sleeping, caller, address, callId);
				return;
			}
			List<URI> woken = liveContacts(accountName, aliceRequest);
			if (!woken.isEmpty()) {
				timer.cancel();
				sipLogger.info(aliceRequest, "proxy-registrar: " + accountName + " woke; forking to " + woken.size());
				fork(aliceRequest, woken, PRServlet.settingsManager.getCurrent());
			} else if (System.currentTimeMillis() > deadline) {
				timer.cancel();
				sipLogger.info(aliceRequest, "proxy-registrar: " + accountName + " did not wake in " + wait + "s");
				sendResponse(aliceRequest.createResponse(480));
				Wake.missed(PRServlet.settingsManager.getCurrent(), sleeping, caller, address, callId);
			}
		});
	}

	/// Who is calling, as the woken device shows it: the From display name, else its user part.
	private static String callerOf(SipServletRequest request) {
		String name = request.getFrom().getDisplayName();
		if (name != null && !name.isBlank()) {
			return name;
		}
		URI uri = request.getFrom().getURI();
		return (uri instanceof javax.servlet.sip.SipURI) ? ((javax.servlet.sip.SipURI) uri).getUser() : String.valueOf(uri);
	}

	/// The caller's `user@host`.
	private static String addressOf(SipServletRequest request) {
		URI uri = request.getFrom().getURI();
		return (uri instanceof javax.servlet.sip.SipURI)
				? ((javax.servlet.sip.SipURI) uri).getUser() + "@" + ((javax.servlet.sip.SipURI) uri).getHost()
				: String.valueOf(uri);
	}

	/// Fork the INVITE to every contact: the first 2xx wins and the framework CANCELs the rest.
	private void fork(SipServletRequest aliceRequest, List<URI> contacts, Settings settings)
			throws ServletException, IOException {
		// Ring the caller immediately — their UA generates local ringback until
		// a dialog answers. Not under passthru: a proxy's caller hears only the
		// callees.
		if (!isPassthru()) {
			sendResponse(aliceRequest.createResponse(180));
		}

		SipApplicationSession appSession = aliceRequest.getApplicationSession();

		List<SipServletRequest> bobRequests = new LinkedList<>();
		for (URI contact : contacts) {
			SipServletRequest bobRequest = sipFactory.createRequest(appSession, INVITE, aliceRequest.getFrom(),
					aliceRequest.getTo());
			bobRequest.setRoutingDirective(SipApplicationRoutingDirective.CONTINUE, aliceRequest);
			copyContentAndHeaders(aliceRequest, bobRequest); // links each dialog back to alice
			bobRequest.setRequestURI(contact);
			bobRequests.add(bobRequest);
		}

		long timeout = (settings.getTimeout() != null) ? settings.getTimeout() * 1000L : 0;

		// relay real ringing (180/183) from any dialog upstream, on top of the
		// immediate 180 above; 100 Trying is hop-by-hop
		Callback<SipServletResponse> dialogObserver = (dialogResponse) -> {
			int status = dialogResponse.getStatus();
			if (status > 100 && status < 200 && !isPassthru() && !aliceRequest.isCommitted()) {
				SipServletResponse aliceRinging = aliceRequest.createResponse(status);
				copyContentAndHeaders(dialogResponse, aliceRinging);
				sendResponse(aliceRinging);
			}
		};

		sendRequestsInParallel(timeout, bobRequests, (bobResponse) -> {

			// under passthru the container has already answered the caller
			if (!isPassthru() && !aliceRequest.isCommitted()) {

				SipServletResponse aliceResponse = aliceRequest.createResponse(bobResponse.getStatus());
				copyContentAndHeaders(bobResponse, aliceResponse); // links alice to the winning dialog

				if (successful(bobResponse)) {
					sendResponse(aliceResponse, (aliceAck) -> {
						sendAcknowledgement(aliceAck, bobResponse);
					});
				} else {
					sendResponse(aliceResponse);
				}

			}

		}, dialogObserver);

	}

}
