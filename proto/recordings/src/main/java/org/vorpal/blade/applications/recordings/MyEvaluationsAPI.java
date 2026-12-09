package org.vorpal.blade.applications.recordings;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

/// An agent's own quality scores, across every call: the form, the score, where it
/// stands, and the call it is on. Only the caller's own, so it takes no permission
/// beyond being signed in; the calls themselves still take theirs. Calibration
/// scores are about the evaluators and are left out. Reading it is an access record.
@Path("evaluations")
public class MyEvaluationsAPI {

	@Context
	private HttpServletRequest request;

	@GET
	@Path("mine")
	@Produces(MediaType.APPLICATION_JSON)
	public Response mine() {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		RecordingsAPI.publish(request, caller, AccessDecision.permit(DataPermission.LIST, "own scores"), "evaluations-mine",
				caller.name());
		try {
			List<Map<String, Object>> out = new ArrayList<>();
			double total = 0;
			int counted = 0;
			for (EvaluationStore.Evaluation e : new EvaluationStore(RecordingsServlet.settings().getCatalogDataSource())
					.ofAgent(caller.name())) {
				if (e.calibration != null) {
					continue;
				}
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("id", e.id);
				m.put("recording", CatalogSearch.recordingIdOf(e.conversation));
				m.put("conversation", e.conversation);
				m.put("form", e.formName);
				m.put("score", e.score);
				m.put("state", e.state);
				m.put("submitted", e.submitted == null ? null : e.submitted.toString());
				m.put("coaching", e.coaching);
				m.put("acknowledged", e.acknowledged == null ? null : e.acknowledged.toString());
				out.add(m);
				if (e.score != null) {
					total += e.score;
					counted++;
				}
			}
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("agent", caller.name());
			body.put("average", counted == 0 ? null : Math.round(10.0 * total / counted) / 10.0);
			body.put("evaluations", out);
			return Response.ok(body).build();
		} catch (SQLException e) {
			SettingsManager.getSipLogger().warning("recordings: scores for " + caller.name() + " unreadable: " + e);
			return Response.serverError().entity("{\"error\":\"the evaluations could not be reached\"}")
					.type(MediaType.APPLICATION_JSON).build();
		}
	}
}
