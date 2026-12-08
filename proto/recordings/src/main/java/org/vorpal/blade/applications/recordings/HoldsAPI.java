package org.vorpal.blade.applications.recordings;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.applications.recordings.HoldStore.Hold;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.media.RecordingArchive;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Legal holds on one recording: place, release, and see them.
///
/// Placing and releasing take `phi:hold`, and each is an access record. Seeing that a
/// call is held takes `phi:list`, as seeing the call does; the matter's name can be
/// sensitive in itself (a lawsuit names people), so only a holder of `phi:hold` reads
/// it. Writes accept only `application/json`, for the reason [AnnotationsAPI] gives.
@Path("recordings/{id}/holds")
public class HoldsAPI {

	static final int MAX_MATTER = 200;

	private static final ObjectMapper JSON = new ObjectMapper();

	@Context
	private HttpServletRequest request;

	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response list(@PathParam("id") String id) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision see = RecordingsAPI.evaluator().evaluate(caller, DataPermission.LIST, attributes);
		if (!see.isAllowed()) {
			RecordingsAPI.publish(request, caller, see, "holds", id);
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		boolean holder = RecordingsAPI.evaluator().evaluate(caller, DataPermission.HOLD, attributes).isAllowed();
		try {
			List<Hold> holds = store().of(TranscriptView.conversationOf(id));
			return Response.ok(view(holds, holder)).build();
		} catch (SQLException e) {
			return failed("read", id, e);
		}
	}

	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response place(@PathParam("id") String id, String json) {
		String matter;
		try {
			JsonNode in = JSON.readTree(json);
			JsonNode m = (in == null) ? null : in.get("matter");
			matter = (m == null || m.isNull()) ? null : m.asText().trim();
		} catch (Exception e) {
			return bad("the request is not JSON");
		}
		if (matter == null || matter.isEmpty() || matter.length() > MAX_MATTER) {
			return bad("matter is required, at most " + MAX_MATTER + " characters");
		}
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		Hold h = new Hold();
		h.id = UUID.randomUUID().toString();
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.HOLD, attributes);
		RecordingsAPI.publish(request, caller, decision, "hold-place", id + "#" + h.id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		h.conversation = TranscriptView.conversationOf(id);
		h.matter = matter;
		h.placedBy = caller.name();
		h.placed = Instant.now();
		try {
			store().place(h);
			List<Hold> one = new ArrayList<>();
			one.add(h);
			return Response.status(Response.Status.CREATED).entity(view(one, true)).build();
		} catch (SQLException e) {
			return failed("place", id, e);
		}
	}

	@POST
	@Path("{hold}/release")
	@Consumes(MediaType.APPLICATION_JSON)
	public Response release(@PathParam("id") String id, @PathParam("hold") String hold) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.HOLD, attributes);
		RecordingsAPI.publish(request, caller, decision, "hold-release", id + "#" + hold);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		try {
			return store().release(hold, TranscriptView.conversationOf(id), caller.name(), Instant.now())
					? Response.noContent().build()
					: Response.status(Response.Status.NOT_FOUND).build();
		} catch (SQLException e) {
			return failed("release", id, e);
		}
	}

	/// Whether the call is held, and the holds themselves for a holder of `phi:hold`.
	static Map<String, Object> view(List<Hold> holds, boolean holder) {
		Map<String, Object> body = new LinkedHashMap<>();
		boolean held = false;
		List<Map<String, Object>> out = new ArrayList<>();
		for (Hold h : holds) {
			held |= (h.released == null);
			if (holder) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("id", h.id);
				m.put("matter", h.matter);
				m.put("placedBy", h.placedBy);
				m.put("placed", String.valueOf(h.placed));
				if (h.released != null) {
					m.put("releasedBy", h.releasedBy);
					m.put("released", h.released.toString());
				}
				out.add(m);
			}
		}
		body.put("held", held);
		body.put("canHold", holder);
		if (holder) {
			body.put("holds", out);
		}
		return body;
	}

	private static Map<String, String> attributes(String id) {
		RecordingArchive archive = RecordingArchive.installed();
		return (archive == null) ? null : RecordingsAPI.attributesOf(archive, id);
	}

	private static HoldStore store() {
		return new HoldStore(RecordingsServlet.settings().getCatalogDataSource());
	}

	private static Response unavailable() {
		return Response.status(Response.Status.SERVICE_UNAVAILABLE)
				.entity("{\"error\":\"no recording archive is configured\"}").type(MediaType.APPLICATION_JSON).build();
	}

	private static Response bad(String why) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", why);
		return Response.status(Response.Status.BAD_REQUEST).entity(body).type(MediaType.APPLICATION_JSON).build();
	}

	private static Response failed(String what, String id, SQLException e) {
		SettingsManager.getSipLogger().warning("recordings: hold " + what + " failed for " + id + ": " + e);
		return Response.serverError().entity("{\"error\":\"the holds could not be reached\"}")
				.type(MediaType.APPLICATION_JSON).build();
	}
}
