package org.vorpal.blade.applications.recordings;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.media.RecordingArchive;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Quality evaluation of one call: an evaluator scores it against a form, the agent
/// it is about reads the score and may appeal it, and another evaluator decides the
/// appeal.
///
/// ## Who does what
///
/// - Scoring, and deciding an appeal, take `phi:evaluate` on the call. The evaluator
///   alone edits, submits or discards their draft. An appeal is decided by someone
///   other than the evaluator who scored it and the agent who appealed.
/// - The agent named on the call reads every submitted score about them and may
///   appeal one with a reason, without `phi:evaluate`. The agent is the recording's
///   `agent` attribute, or, on a recording without one, the name the evaluator
///   gives; the evaluation keeps it.
/// - Everyone needs `phi:list` on the call, as for knowing the call exists.
///
/// ## Calibration
///
/// Several evaluators score the same call under one session name to compare their
/// judgement. Each sees the others' scores only after submitting their own, so
/// nobody anchors on a colleague's number; the comparison ([Evaluations#calibration])
/// gives the spread of scores and, per question, how many gave the most common
/// answer. A calibration score is about the evaluators, not the agent, so the agent
/// does not see it.
///
/// Every act is an access record. Writes accept only `application/json`, as
/// [AnnotationsAPI] explains.
@Path("recordings/{id}/evaluations")
public class EvaluationsAPI {

	static final int MAX_TEXT = 4000;

	private static final ObjectMapper JSON = new ObjectMapper();

	@Context
	private HttpServletRequest request;

	/// The forms, the evaluations this caller may see, and what they may do.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response list(@PathParam("id") String id) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision listing = RecordingsAPI.evaluator().evaluate(caller, DataPermission.LIST, attributes);
		RecordingsAPI.publish(request, caller, listing, "evaluations", id);
		if (!listing.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		boolean canEvaluate = canEvaluate(caller, attributes);
		try {
			List<EvaluationStore.Evaluation> all = store().of(TranscriptView.conversationOf(id));
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("me", caller.name());
			body.put("agent", attributes.get("agent"));
			body.put("canEvaluate", canEvaluate);
			body.put("forms", canEvaluate ? forms() : List.of());
			List<Map<String, Object>> out = new ArrayList<>();
			for (EvaluationStore.Evaluation e : all) {
				if (visible(caller, e, canEvaluate, all)) {
					out.add(view(e));
				}
			}
			body.put("evaluations", out);
			if (canEvaluate) {
				body.put("calibration", calibrations(caller, all));
			}
			return Response.ok(body).build();
		} catch (SQLException e) {
			return failed("read", id, e);
		}
	}

	/// Score the call: `{"form": "<name>", "answers": {...}, "coaching": "<text>",
	/// "calibration": "<session>", "submit": true}`. Without `submit` it is a draft.
	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response create(@PathParam("id") String id, String json) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		JsonNode in = parse(json);
		if (in == null) {
			return bad("the request is not a JSON object");
		}
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.EVALUATE, attributes);
		RecordingsAPI.publish(request, caller, decision, "evaluation-create", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		EvaluationForm form = form(in.path("form").asText(""));
		if (form == null) {
			return bad("no form named " + in.path("form").asText(""));
		}
		EvaluationStore.Evaluation e = new EvaluationStore.Evaluation();
		e.id = UUID.randomUUID().toString();
		e.conversation = TranscriptView.conversationOf(id);
		e.form = form;
		e.formName = form.getName();
		// The recording names its agent when the routing stamped one; until then the
		// evaluator does, and the name is kept with the score.
		e.agent = attributes.get("agent");
		if (e.agent == null || e.agent.isEmpty()) {
			String named = in.path("agent").asText("").trim();
			e.agent = named.isEmpty() ? null : (named.length() > 128 ? named.substring(0, 128) : named);
		}
		e.evaluator = caller.name();
		e.calibration = session(in);
		e.created = Instant.now();
		String why = fill(e, in);
		if (why != null) {
			return bad(why);
		}
		if (e.agent != null && e.agent.equals(caller.name())) {
			return bad("an agent does not score their own call");
		}
		try {
			store().add(e);
			return Response.ok(view(e)).build();
		} catch (SQLException x) {
			return failed("create", id, x);
		}
	}

	/// Change a draft, or submit it with `"submit": true`. The evaluator's own only.
	@PUT
	@Path("{eid}")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response update(@PathParam("id") String id, @PathParam("eid") String eid, String json) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		JsonNode in = parse(json);
		if (in == null) {
			return bad("the request is not a JSON object");
		}
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.EVALUATE, attributes);
		RecordingsAPI.publish(request, caller, decision, "evaluation-update", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		try {
			EvaluationStore.Evaluation e = mine(id, eid, caller);
			if (e == null || !EvaluationStore.DRAFT.equals(e.state)) {
				return conflict("not a draft of yours on this call");
			}
			if (in.has("calibration")) {
				e.calibration = session(in);
			}
			String why = fill(e, in);
			if (why != null) {
				return bad(why);
			}
			return store().saveDraft(e, caller.name()) ? Response.ok(view(e)).build()
					: conflict("not a draft of yours on this call");
		} catch (SQLException x) {
			return failed("update", id, x);
		}
	}

	/// Discard a draft. The evaluator's own only; a submitted score stays.
	@DELETE
	@Path("{eid}")
	public Response discard(@PathParam("id") String id, @PathParam("eid") String eid) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.EVALUATE, attributes);
		RecordingsAPI.publish(request, caller, decision, "evaluation-discard", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		try {
			EvaluationStore.Evaluation e = mine(id, eid, caller);
			return (e != null && store().discard(eid, caller.name(), Instant.now())) ? Response.noContent().build()
					: conflict("not a draft of yours on this call");
		} catch (SQLException x) {
			return failed("discard", id, x);
		}
	}

	/// The agent disputes a submitted score: `{"reason": "..."}`.
	@POST
	@Path("{eid}/appeal")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response appeal(@PathParam("id") String id, @PathParam("eid") String eid, String json) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		JsonNode in = parse(json);
		String reason = (in == null) ? "" : in.path("reason").asText("").trim();
		AccessDecision listing = RecordingsAPI.evaluator().evaluate(caller, DataPermission.LIST, attributes);
		RecordingsAPI.publish(request, caller, listing, "evaluation-appeal", id);
		if (!listing.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		if (reason.isEmpty() || reason.length() > MAX_TEXT) {
			return bad("a reason is required, at most " + MAX_TEXT + " characters");
		}
		try {
			EvaluationStore.Evaluation e = store().get(eid);
			if (e == null || !e.conversation.equals(TranscriptView.conversationOf(id)) || e.calibration != null
					|| e.agent == null || !e.agent.equals(caller.name())) {
				return Response.status(Response.Status.FORBIDDEN).build();
			}
			if (!store().appeal(eid, caller.name(), reason, Instant.now())) {
				return conflict("only a submitted score can be appealed, once");
			}
			return Response.ok(view(store().get(eid))).build();
		} catch (SQLException x) {
			return failed("appeal", id, x);
		}
	}

	/// The agent acknowledges a score and its coaching. Only the agent named on it,
	/// once, and not on a calibration score, which is not about them.
	@POST
	@Path("{eid}/acknowledge")
	@Produces(MediaType.APPLICATION_JSON)
	public Response acknowledge(@PathParam("id") String id, @PathParam("eid") String eid) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision listing = RecordingsAPI.evaluator().evaluate(caller, DataPermission.LIST, attributes);
		RecordingsAPI.publish(request, caller, listing, "evaluation-acknowledge", id);
		if (!listing.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		try {
			EvaluationStore.Evaluation e = store().get(eid);
			if (e == null || !e.conversation.equals(TranscriptView.conversationOf(id)) || e.calibration != null
					|| e.agent == null || !e.agent.equals(caller.name())) {
				return Response.status(Response.Status.FORBIDDEN).build();
			}
			if (!store().acknowledge(eid, caller.name(), Instant.now())) {
				return conflict("only a submitted score can be acknowledged, once");
			}
			return Response.ok(view(store().get(eid))).build();
		} catch (SQLException x) {
			return failed("acknowledge", id, x);
		}
	}

	/// Decide an appeal: `{"decision": "<reason>", "answers": {...}}`. Answers are
	/// optional: without them the score stands.
	@POST
	@Path("{eid}/decide")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response decide(@PathParam("id") String id, @PathParam("eid") String eid, String json) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		JsonNode in = parse(json);
		if (in == null) {
			return bad("the request is not a JSON object");
		}
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.EVALUATE, attributes);
		RecordingsAPI.publish(request, caller, decision, "evaluation-decide", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		String reason = in.path("decision").asText("").trim();
		if (reason.isEmpty() || reason.length() > MAX_TEXT) {
			return bad("a decision is required, at most " + MAX_TEXT + " characters");
		}
		try {
			EvaluationStore.Evaluation e = store().get(eid);
			if (e == null || !e.conversation.equals(TranscriptView.conversationOf(id))
					|| !EvaluationStore.APPEALED.equals(e.state)) {
				return conflict("no appeal waiting on this evaluation");
			}
			if (caller.name().equals(e.evaluator) || caller.name().equals(e.agent)) {
				return conflict("an appeal is decided by someone other than its evaluator and its agent");
			}
			e.decision = reason;
			if (in.has("answers")) {
				Evaluations.Score s = Evaluations.score(e.form, in.get("answers"));
				if (!s.unanswered.isEmpty()) {
					return bad("unanswered: " + String.join(", ", s.unanswered));
				}
				e.answers = in.get("answers");
				e.score = s.percent;
			}
			if (!store().decide(e, caller.name(), Instant.now())) {
				return conflict("no appeal waiting on this evaluation");
			}
			return Response.ok(view(store().get(eid))).build();
		} catch (SQLException x) {
			return failed("decide", id, x);
		}
	}

	/// Answers from the request, scored; submitted when asked and complete. Returns
	/// what is wrong, or null.
	static String fill(EvaluationStore.Evaluation e, JsonNode in) {
		JsonNode answers = in.get("answers");
		if (answers != null && !answers.isObject()) {
			return "answers is an object of question id to answer";
		}
		if (answers != null) {
			e.answers = answers;
		}
		if (in.has("coaching")) {
			String coaching = in.path("coaching").asText("").trim();
			if (coaching.length() > MAX_TEXT) {
				return "coaching is at most " + MAX_TEXT + " characters";
			}
			e.coaching = coaching.isEmpty() ? null : coaching;
		}
		Evaluations.Score s = Evaluations.score(e.form, e.answers);
		e.score = s.percent;
		e.state = EvaluationStore.DRAFT;
		if (in.path("submit").asBoolean(false)) {
			if (!s.unanswered.isEmpty()) {
				return "unanswered: " + String.join(", ", s.unanswered);
			}
			e.state = EvaluationStore.SUBMITTED;
			e.submitted = Instant.now();
		}
		return null;
	}

	/// Whether the caller sees an evaluation. Their own always; nobody else's draft;
	/// an evaluator sees submitted scores, except in a calibration session they have
	/// not yet submitted in; the agent sees submitted scores about them outside
	/// calibration.
	static boolean visible(SubjectAttributes caller, EvaluationStore.Evaluation e, boolean canEvaluate,
			List<EvaluationStore.Evaluation> all) {
		if (caller.name().equals(e.evaluator)) {
			return true;
		}
		if (EvaluationStore.DRAFT.equals(e.state)) {
			return false;
		}
		if (e.calibration != null) {
			return canEvaluate && submittedIn(caller, e.calibration, all);
		}
		return canEvaluate || caller.name().equals(e.agent);
	}

	private static boolean submittedIn(SubjectAttributes caller, String session, List<EvaluationStore.Evaluation> all) {
		for (EvaluationStore.Evaluation o : all) {
			if (session.equals(o.calibration) && caller.name().equals(o.evaluator)
					&& !EvaluationStore.DRAFT.equals(o.state)) {
				return true;
			}
		}
		return false;
	}

	/// The calibration sessions on this call the caller has submitted in, compared.
	static List<Map<String, Object>> calibrations(SubjectAttributes caller, List<EvaluationStore.Evaluation> all) {
		Map<String, List<EvaluationStore.Evaluation>> sessions = new TreeMap<>();
		for (EvaluationStore.Evaluation e : all) {
			if (e.calibration != null && !EvaluationStore.DRAFT.equals(e.state)) {
				sessions.computeIfAbsent(e.calibration, k -> new ArrayList<>()).add(e);
			}
		}
		List<Map<String, Object>> out = new ArrayList<>();
		for (Map.Entry<String, List<EvaluationStore.Evaluation>> s : sessions.entrySet()) {
			if (submittedIn(caller, s.getKey(), all)) {
				out.add(Evaluations.calibration(s.getKey(), s.getValue()));
			}
		}
		return out;
	}

	static Map<String, Object> view(EvaluationStore.Evaluation e) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("id", e.id);
		m.put("form", e.formName);
		m.put("state", e.state);
		m.put("score", e.score);
		m.put("agent", e.agent);
		m.put("evaluator", e.evaluator);
		m.put("calibration", e.calibration);
		m.put("created", str(e.created));
		m.put("submitted", str(e.submitted));
		m.put("answers", e.answers);
		m.put("questions", e.form == null ? null : e.form.getSections());
		m.put("coaching", e.coaching);
		m.put("acknowledged", str(e.acknowledged));
		if (e.appeal != null) {
			m.put("appeal", e.appeal);
			m.put("appealed", str(e.appealed));
		}
		if (e.decision != null) {
			m.put("decision", e.decision);
			m.put("decidedBy", e.decidedBy);
			m.put("decided", str(e.decided));
		}
		return m;
	}

	private static String str(Instant t) {
		return (t == null) ? null : t.toString();
	}

	private static boolean canEvaluate(SubjectAttributes caller, Map<String, String> attributes) {
		return RecordingsAPI.evaluator().evaluate(caller, DataPermission.EVALUATE, attributes).isAllowed();
	}

	private static List<EvaluationForm> forms() {
		RecordingsSettings s = RecordingsServlet.settings();
		return (s == null || s.getForms() == null) ? List.of() : s.getForms();
	}

	private static EvaluationForm form(String name) {
		for (EvaluationForm f : forms()) {
			if (f.getName() != null && f.getName().equals(name)) {
				return f;
			}
		}
		return null;
	}

	private static String session(JsonNode in) {
		String s = in.path("calibration").asText("").trim();
		return s.isEmpty() ? null : (s.length() > 200 ? s.substring(0, 200) : s);
	}

	private EvaluationStore.Evaluation mine(String id, String eid, SubjectAttributes caller) throws SQLException {
		EvaluationStore.Evaluation e = store().get(eid);
		return (e != null && e.conversation.equals(TranscriptView.conversationOf(id)) && caller.name().equals(e.evaluator))
				? e : null;
	}

	private static JsonNode parse(String json) {
		try {
			JsonNode in = JSON.readTree(json);
			return (in != null && in.isObject()) ? in : null;
		} catch (IOException e) {
			return null;
		}
	}

	private static Map<String, String> attributes(String id) {
		RecordingArchive archive = RecordingArchive.installed();
		return (archive == null) ? null : RecordingsAPI.attributesOf(archive, id);
	}

	private static EvaluationStore store() {
		return new EvaluationStore(RecordingsServlet.settings().getCatalogDataSource());
	}

	private static Response unavailable() {
		return Response.status(Response.Status.SERVICE_UNAVAILABLE)
				.entity("{\"error\":\"no recording archive is configured\"}").type(MediaType.APPLICATION_JSON).build();
	}

	private static Response bad(String why) {
		return error(Response.Status.BAD_REQUEST, why);
	}

	private static Response conflict(String why) {
		return error(Response.Status.CONFLICT, why);
	}

	private static Response error(Response.Status status, String why) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", why);
		return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build();
	}

	private static Response failed(String what, String id, SQLException e) {
		SettingsManager.getSipLogger().warning("recordings: evaluation " + what + " failed for " + id + ": " + e);
		return Response.serverError().entity("{\"error\":\"the evaluations could not be reached\"}")
				.type(MediaType.APPLICATION_JSON).build();
	}
}
