package org.vorpal.blade.applications.recordings;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.DefaultValue;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

/// The team's quality over a period ([Evaluations#report]): per agent, per
/// question, and week by week, from the scores submitted in it.
///
/// A score counts only when the caller may evaluate its call (`phi:evaluate` under
/// the access rules, judged on the call's catalog attributes, the way search judges
/// a hit), so a supervisor's report covers the calls their rules reach and no
/// others. The report names agents and scores, not what was said. Reading it is
/// one access record.
@Path("evaluations/report")
public class QualityReportAPI {

	/// The longest period one report covers.
	static final int MAX_DAYS = 366;

	@Context
	private HttpServletRequest request;

	/// `?from=yyyy-MM-dd&to=yyyy-MM-dd`, both UTC days and both included; by default
	/// the last 90 days.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response report(@QueryParam("from") String from, @QueryParam("to") String to,
			@QueryParam("days") @DefaultValue("90") int days) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		LocalDate first, last;
		try {
			last = (to == null || to.isEmpty()) ? LocalDate.now(ZoneOffset.UTC) : LocalDate.parse(to);
			first = (from == null || from.isEmpty()) ? last.minusDays(Math.max(1, Math.min(days, MAX_DAYS)) - 1)
					: LocalDate.parse(from);
		} catch (DateTimeParseException e) {
			return bad("from and to are yyyy-MM-dd");
		}
		if (first.isAfter(last) || first.plusDays(MAX_DAYS).isBefore(last)) {
			return bad("from comes before to, at most " + MAX_DAYS + " days apart");
		}
		RecordingsAPI.publish(request, caller, AccessDecision.permit(DataPermission.LIST, "quality report"),
				"evaluations-report", first + ".." + last);
		String dataSource = RecordingsServlet.settings().getCatalogDataSource();
		try {
			List<EvaluationStore.Evaluation> all = new EvaluationStore(dataSource).submittedBetween(
					first.atStartOfDay(ZoneOffset.UTC).toInstant(), last.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
			Map<String, Map<String, String>> attributes = CatalogSearch.attributes(dataSource,
					all.stream().map(e -> e.conversation).distinct().collect(java.util.stream.Collectors.toList()));
			Map<String, Boolean> allowed = new HashMap<>();
			List<EvaluationStore.Evaluation> counted = new ArrayList<>();
			for (EvaluationStore.Evaluation e : all) {
				if (allowed.computeIfAbsent(e.conversation, c -> RecordingsAPI.evaluator()
						.evaluate(caller, DataPermission.EVALUATE, gateAttributes(c, attributes.get(c))).isAllowed())) {
					counted.add(e);
				}
			}
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("from", first.toString());
			body.put("to", last.toString());
			body.putAll(Evaluations.report(counted));
			return Response.ok(body).build();
		} catch (SQLException e) {
			SettingsManager.getSipLogger().warning("recordings: the quality report could not be read: " + e);
			return Response.serverError().entity("{\"error\":\"the evaluations could not be reached\"}")
					.type(MediaType.APPLICATION_JSON).build();
		}
	}

	/// The attributes a rule is judged on, as search builds them for a hit.
	private static Map<String, String> gateAttributes(String conversation, Map<String, String> catalog) {
		Map<String, String> a = new LinkedHashMap<>();
		if (catalog != null) {
			a.putAll(catalog);
		}
		String recordingId = CatalogSearch.recordingIdOf(conversation);
		a.put("recordingId", recordingId);
		int dot = recordingId.indexOf('.');
		if (dot > 0) {
			a.put("vorpalId", recordingId.substring(0, dot));
		}
		return a;
	}

	private static Response bad(String why) {
		return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Collections.singletonMap("error", why))
				.type(MediaType.APPLICATION_JSON).build();
	}
}
