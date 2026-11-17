package org.vorpal.blade.applications.agent;

import java.security.Principal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.websocket.CloseReason;
import javax.websocket.OnClose;
import javax.websocket.OnError;
import javax.websocket.OnMessage;
import javax.websocket.OnOpen;
import javax.websocket.Session;
import javax.websocket.server.ServerEndpoint;

import org.vorpal.blade.framework.v3.access.Access;
import org.vorpal.blade.framework.v3.access.Grant;
import org.vorpal.blade.framework.v3.security.JwtIdentity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// The console's one channel, both directions.
///
/// A signed-in agent's browser opens a single socket. Screen-pops arrive on it
/// as calls come in ([AgentServlet] pushes them through [AgentConsoleRegistry]);
/// the agent's one action, reporting a call, goes back up the same socket. There
/// is no second protocol: the page already holding a socket open does not also
/// make HTTP calls.
///
/// ## Identity
///
/// Authentication is OpenID Connect, handled by the `OidcLoginFilter` in front
/// of this WAR (see `web.xml`): the socket's users are corporate agents with no
/// WebLogic account. The filter runs on the upgrade request like any other, so
/// an unauthenticated upgrade never reaches [#onOpen], and an authenticated one
/// arrives with the [JwtIdentity] as its principal, carrying the token's group
/// claims. Cross-site upgrades are refused before this class by the fleet-wide
/// same-origin filter, so there is no origin check here.
///
/// ## Who may report
///
/// Watching needs only a signed-in identity. Reporting is gated against the
/// identity's groups: a report frame is honored only from a member of one of
/// [AgentSettings#getReportGroups]. A container-role check is deliberately not
/// used, because it cannot reach a single WebSocket frame. Attribution needs no
/// trust in the client: the reporting agent is the socket's authenticated
/// principal, never a field the browser sent.
@ServerEndpoint("/console")
public class AgentConsoleEndpoint {

	private static final Logger LOG = Logger.getLogger(AgentConsoleEndpoint.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	@OnOpen
	public void onOpen(Session session) {
		Principal principal = session.getUserPrincipal();
		if (principal == null) {
			// OidcLoginFilter should have refused the upgrade; refuse defensively.
			close(session, "sign-in required");
			return;
		}
		// The container closes an idle WebSocket after 30 s by default, and a
		// console is idle for as long as no call arrives: without this the page
		// flickered to "reconnecting" every half minute. Liveness comes from the
		// registry's ping instead (AgentConsoleRegistry.ping), which also keeps a
		// reverse proxy's idle cutoff from doing the same thing a minute later.
		session.setMaxIdleTimeout(0);
		AgentSettings current = AgentServlet.settings();
		AgentConsoleRegistry.add(session, principal.getName(),
				scopeOf(principal, (current == null) ? null : current.getGrants()));
		// Tell the page who it is and whether its report button should be live.
		ObjectNode hello = MAPPER.createObjectNode();
		hello.put("t", "hello");
		hello.put("user", principal.getName());
		hello.put("mayReport", mayReport(session));
		AgentSettings settings = AgentServlet.settings();
		com.fasterxml.jackson.databind.node.ArrayNode people = hello.putArray("people");
		if (settings != null && mayReport(session)) {
			for (String name : settings.getPeople().keySet()) {
				people.add(name);
			}
		}
		AgentConsoleRegistry.send(session, hello.toString());
		// Then what this screen would already be showing had it been open: the
		// last few calls, each as its pop followed by every update, oldest first.
		int replayed = AgentConsoleRegistry.replayTo(session, principal.getName());
		if (replayed > 0) {
			AgentConsoleRegistry.log("agent: replayed " + replayed + " recent call(s) to " + principal.getName());
		}
		LOG.fine("agent: console open for " + principal.getName() + " (" + AgentConsoleRegistry.size() + " open)");
	}

	/// A message from the browser. The only kind is a disposition; anything else
	/// is ignored. A disposition labels the conversation, blocks the number if the
	/// action says so, and puts the record on the bus ([DispositionService]), then
	/// the result goes back to this one socket.
	@OnMessage
	public void onMessage(String text, Session session) {
		Principal principal = session.getUserPrincipal();
		if (principal == null) {
			return; // never happens after onOpen, but never act without a principal
		}
		JsonNode in;
		try {
			in = MAPPER.readTree(text == null ? "{}" : text);
		} catch (Exception e) {
			sendResult(session, null, false, "malformed message", null);
			return;
		}

		String type = str(in, "t");
		if ("addParty".equals(type)) {
			addParty(session, principal.getName(), str(in, "vorpalId"), str(in, "label"));
			return;
		}
		if (!"dispose".equals(type)) {
			return; // the page speaks only "dispose" and "addParty" upstream
		}

		DispositionService.Disposition d = new DispositionService.Disposition();
		// The call's identity is its Vorpal-ID, the same key the card carries.
		d.vorpalId = str(in, "vorpalId");
		d.ani = str(in, "ani");
		d.conversation = str(in, "conversation");
		d.outcome = str(in, "outcome");
		d.identity = str(in, "identity");
		d.action = str(in, "action");
		d.notes = str(in, "notes");
		if (d.notes != null && d.notes.length() > 1000) {
			d.notes = d.notes.substring(0, 1000);
		}
		// The face, 1 to 7; anything else is "not said".
		JsonNode face = in.path("face");
		if (face.isNumber() || (face.isTextual() && face.asText().matches("[1-7]"))) {
			int f = face.asInt();
			if (f >= 1 && f <= 7) {
				d.face = f;
			}
		}
		// The gut: which tells the agent noticed, as a list of fixed codes.
		JsonNode reasons = in.path("reasons");
		if (reasons.isArray() && reasons.size() > 0) {
			java.util.List<String> codes = new java.util.ArrayList<>();
			for (JsonNode r : reasons) {
				String code = r.asText("").trim().replaceAll("[^a-z0-9-]", "");
				if (!code.isEmpty() && codes.size() < 12) {
					codes.add(code);
				}
			}
			d.reasons = codes.isEmpty() ? null : String.join(",", codes);
		}

		if (!mayReport(session)) {
			sendResult(session, d.vorpalId, false, "your account is not permitted to update calls", null);
			return;
		}
		DispositionService dispositions = AgentServlet.dispositions();
		if (dispositions == null) {
			sendResult(session, d.vorpalId, false, "settings not loaded", null);
			return;
		}
		if (d.ani == null && d.vorpalId == null) {
			sendResult(session, d.vorpalId, false, "the call is not identified", null);
			return;
		}

		DispositionService.Result result = dispositions.record(d, principal.getName());
		AgentConsoleRegistry.log("agent: disposition vorpalId=" + d.vorpalId + " outcome=" + d.outcome + " identity="
				+ d.identity + " action=" + d.action + " reasons=" + d.reasons + " by " + principal.getName() + " -> blocked=" + result.blocked
				+ " labelled=" + result.labelled + " published=" + result.published);
		sendResult(session, d.vorpalId, true, null, result);
		// The card is a work item and Update is how it leaves the queue: every
		// console holding this call takes it down, and a reload will not bring it
		// back. The agent's own console gets the result first, then the clear.
		AgentConsoleRegistry.cleared(d.vorpalId, principal.getName());
	}

	/// Bring someone into the call, by name. Gated like an update: an account that
	/// may not update calls may not add to them.
	private static void addParty(Session session, String agent, String vorpalId, String label) {
		ObjectNode reply = MAPPER.createObjectNode();
		reply.put("t", "addPartyResult");
		reply.put("vorpalId", vorpalId);
		reply.put("label", label);
		String why = !mayReport(session) ? "your account is not permitted to bring anyone in"
				: PartyService.request(vorpalId, label, agent);
		reply.put("ok", why == null);
		if (why != null) {
			reply.put("error", why);
		}
		AgentConsoleRegistry.log("agent: bring " + label + " into " + vorpalId + " by " + agent + " -> "
				+ (why == null ? "requested" : why));
		AgentConsoleRegistry.send(session, reply.toString());
	}

	@OnClose
	public void onClose(Session session) {
		AgentConsoleRegistry.remove(session);
	}

	@OnError
	public void onError(Session session, Throwable t) {
		LOG.log(Level.FINE, "agent: console socket error", t);
		AgentConsoleRegistry.remove(session);
	}

	/// May the signed-in user on this socket report a call? A report group is one
	/// of the identity provider's groups (or roles), named in settings. With none
	/// configured, any signed-in user may report. When the identity is the OpenID
	/// one ([JwtIdentity]) its group claims decide; under the container-login
	/// fallback the caller is an administrator with a real account, so a report
	/// is allowed.
	private static boolean mayReport(Session session) {
		AgentSettings s = AgentServlet.settings();
		String cfg = (s == null) ? null : s.getReportGroups();
		Principal principal = session.getUserPrincipal();
		if (principal instanceof JwtIdentity) {
			JwtIdentity id = (JwtIdentity) principal;
			return mayReport(cfg, id.groups(), id.roles(), true);
		}
		// Container-login fallback: a real WebLogic account, not the OpenID path.
		return mayReport(cfg, null, null, false);
	}

	/// Which calls a console signed in as `principal` sees beyond those popped to
	/// it by name: null for every call, when there are no grants (null); an
	/// empty list shows a console only the calls popped to it. An
	/// OpenID identity holds the grants naming one of its groups (or roles), and
	/// sees no other call when it holds none. Under the container-login fallback
	/// the caller is a WebLogic administrator, who sees every call as in every
	/// other admin application.
	static Access scopeOf(Principal principal, List<Grant> grants) {
		if (grants == null) {
			return null;
		}
		if (!(principal instanceof JwtIdentity)) {
			return Access.all();
		}
		JwtIdentity id = (JwtIdentity) principal;
		List<Grant> held = new ArrayList<>();
		for (Grant g : grants) {
			if (g != null && g.getGroup() != null && (in(g.getGroup(), id.groups()) || in(g.getGroup(), id.roles()))) {
				held.add(g);
			}
		}
		return Access.of(held);
	}

	private static boolean in(String group, Set<String> values) {
		return values != null && values.contains(group);
	}

	/// The report gate, as a pure decision so it can be tested without a socket.
	/// With no groups configured, anyone signed in may report. Otherwise an
	/// OpenID identity must hold one of the groups (or roles); a non-OpenID
	/// caller is the container-login fallback and is allowed. Matching ignores
	/// case.
	static boolean mayReport(String reportGroupsCsv, Set<String> groups, Set<String> roles, boolean openIdIdentity) {
		Set<String> allowed = new HashSet<>();
		if (reportGroupsCsv != null) {
			for (String part : reportGroupsCsv.split(",")) {
				String g = part.trim().toLowerCase(Locale.ROOT);
				if (!g.isEmpty()) {
					allowed.add(g);
				}
			}
		}
		if (allowed.isEmpty()) {
			return true;
		}
		if (!openIdIdentity) {
			return true;
		}
		if (containsAny(allowed, groups) || containsAny(allowed, roles)) {
			return true;
		}
		return false;
	}

	private static boolean containsAny(Set<String> allowedLower, Set<String> values) {
		if (values == null) {
			return false;
		}
		for (String v : values) {
			if (v != null && allowedLower.contains(v.toLowerCase(Locale.ROOT))) {
				return true;
			}
		}
		return false;
	}

	/// Send a disposition outcome back to the one socket that asked. The Vorpal-ID
	/// is echoed so the page can match the result to the card that raised it.
	private void sendResult(Session session, String vorpalId, boolean ok, String error,
			DispositionService.Result result) {
		ObjectNode msg = MAPPER.createObjectNode();
		msg.put("t", "disposeResult");
		msg.put("ok", ok);
		if (vorpalId != null) {
			msg.put("vorpalId", vorpalId);
		}
		if (error != null) {
			msg.put("error", error);
		}
		if (result != null) {
			msg.put("treatment", result.treatment);
			msg.put("blocked", result.blocked);
			msg.put("labelled", result.labelled);
			msg.put("published", result.published);
		}
		AgentConsoleRegistry.send(session, msg.toString());
	}

	private static String str(JsonNode node, String field) {
		JsonNode v = node.get(field);
		if (v == null || v.isNull()) {
			return null;
		}
		String s = v.asText().trim();
		return s.isEmpty() ? null : s;
	}

	private static void close(Session session, String reason) {
		try {
			session.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, reason));
		} catch (Exception e) {
			LOG.log(Level.FINE, "agent: closing refused console", e);
		}
	}
}
