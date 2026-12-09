package org.vorpal.blade.applications.recordings;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

/// The rules of quality evaluation that need no database: scoring a form's answers,
/// and comparing evaluators in a calibration session.
final class Evaluations {

	static final String NA = "na";

	private Evaluations() {
	}

	/// A form's answers scored.
	static final class Score {
		/// Percent, one decimal; null when every question was N/A.
		Double percent;
		/// A fatal question was failed, so the score is 0.
		boolean failedFatal;
		/// Questions with no answer, or an answer the question does not take.
		final List<String> unanswered = new ArrayList<>();
	}

	/// Score answers (`{"<question id>": {"answer": "yes" | "no" | "na" | <points>, ...}}`)
	/// against a form. Each question earns its weight times the share of its
	/// points given: yes is all, no is none, a scale answer is points over the top of
	/// the scale. N/A, where the question allows it, leaves the question out. A
	/// fatal question answered no, or 0, makes the score 0. The score is earned over
	/// possible, as a percent.
	static Score score(EvaluationForm form, JsonNode answers) {
		Score s = new Score();
		double earned = 0, possible = 0;
		for (EvaluationForm.Question q : form.questions()) {
			JsonNode a = (answers == null) ? null : answers.path(q.getId()).path("answer");
			Double share = share(q, a);
			if (share == null) {
				if (!(q.isAllowNa() && a != null && NA.equalsIgnoreCase(a.asText()))) {
					s.unanswered.add(q.getId());
				}
				continue;
			}
			if (q.isFatal() && share == 0.0) {
				s.failedFatal = true;
			}
			earned += q.getWeight() * share;
			possible += q.getWeight();
		}
		if (s.failedFatal) {
			s.percent = 0.0;
		} else if (possible > 0) {
			s.percent = Math.round(1000.0 * earned / possible) / 10.0;
		}
		return s;
	}

	/// The share of a question's weight an answer earns, or null for N/A, a missing
	/// answer, or one the question does not take.
	static Double share(EvaluationForm.Question q, JsonNode a) {
		if (a == null || a.isMissingNode() || a.isNull()) {
			return null;
		}
		switch (q.getKind()) {
		case SCALE:
			if (!a.isNumber() && !a.asText().matches("\\d+")) {
				return null;
			}
			int points = a.asInt();
			int top = Math.max(1, q.getScale());
			return (points < 0 || points > top) ? null : (double) points / top;
		case YES_NO:
		default:
			switch (a.asText().toLowerCase(java.util.Locale.ROOT)) {
			case "yes":
				return 1.0;
			case "no":
				return 0.0;
			default:
				return null;
			}
		}
	}

	/// The team's quality over a period, from submitted scores (calibration left out
	/// by the caller): for each agent, how many calls were scored, the average and
	/// the lowest, how many failed a fatal question, were appealed, and were
	/// acknowledged; for each question, how often it was answered and the share of
	/// its weight earned on average, so the questions a team misses stand out; and
	/// the average week by week, so a trend shows. Weeks start on Monday, UTC.
	static Map<String, Object> report(List<EvaluationStore.Evaluation> scored) {
		Map<String, Map<String, Object>> agents = new java.util.TreeMap<>();
		Map<String, double[]> agentSums = new HashMap<>();
		Map<String, Map<String, Object>> questions = new LinkedHashMap<>();
		Map<String, double[]> questionSums = new HashMap<>();
		Map<String, double[]> weeks = new java.util.TreeMap<>();
		for (EvaluationStore.Evaluation e : scored) {
			String agent = (e.agent == null) ? "" : e.agent;
			Map<String, Object> a = agents.computeIfAbsent(agent, k -> {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("agent", k.isEmpty() ? null : k);
				m.put("scored", 0);
				m.put("average", null);
				m.put("lowest", null);
				m.put("failedFatal", 0);
				m.put("appealed", 0);
				m.put("acknowledged", 0);
				return m;
			});
			a.merge("scored", 1, (x, y) -> (Integer) x + (Integer) y);
			if (e.appeal != null) {
				a.merge("appealed", 1, (x, y) -> (Integer) x + (Integer) y);
			}
			if (e.acknowledged != null) {
				a.merge("acknowledged", 1, (x, y) -> (Integer) x + (Integer) y);
			}
			if (e.form != null && score(e.form, e.answers).failedFatal) {
				a.merge("failedFatal", 1, (x, y) -> (Integer) x + (Integer) y);
			}
			if (e.score != null) {
				double[] sum = agentSums.computeIfAbsent(agent, k -> new double[2]);
				sum[0] += e.score;
				sum[1]++;
				a.put("average", Math.round(10.0 * sum[0] / sum[1]) / 10.0);
				Double low = (Double) a.get("lowest");
				a.put("lowest", (low == null) ? e.score : Math.min(low, e.score));
				if (e.submitted != null) {
					String week = e.submitted.atZone(java.time.ZoneOffset.UTC).toLocalDate()
							.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)).toString();
					double[] w = weeks.computeIfAbsent(week, k -> new double[2]);
					w[0] += e.score;
					w[1]++;
				}
			}
			if (e.form == null) {
				continue;
			}
			for (EvaluationForm.Question q : e.form.questions()) {
				String key = e.formName + "\u0000" + q.getId();
				Map<String, Object> m = questions.computeIfAbsent(key, k -> {
					Map<String, Object> n = new LinkedHashMap<>();
					n.put("form", e.formName);
					n.put("question", q.getId());
					n.put("text", q.getText());
					n.put("answered", 0);
					n.put("missed", 0);
					n.put("earned", null);
					return n;
				});
				Double share = share(q, (e.answers == null) ? null : e.answers.path(q.getId()).path("answer"));
				if (share == null) {
					continue;
				}
				m.merge("answered", 1, (x, y) -> (Integer) x + (Integer) y);
				if (share == 0.0) {
					m.merge("missed", 1, (x, y) -> (Integer) x + (Integer) y);
				}
				double[] sum = questionSums.computeIfAbsent(key, k -> new double[2]);
				sum[0] += share;
				sum[1]++;
				m.put("earned", Math.round(1000.0 * sum[0] / sum[1]) / 10.0);
			}
		}
		List<Map<String, Object>> byWeek = new ArrayList<>();
		for (Map.Entry<String, double[]> w : weeks.entrySet()) {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("week", w.getKey());
			m.put("scored", (int) w.getValue()[1]);
			m.put("average", Math.round(10.0 * w.getValue()[0] / w.getValue()[1]) / 10.0);
			byWeek.add(m);
		}
		List<Map<String, Object>> byQuestion = new ArrayList<>(questions.values());
		// The questions earned least come first: they are where coaching goes.
		byQuestion.sort((x, y) -> Double.compare(x.get("earned") == null ? 101 : (Double) x.get("earned"),
				y.get("earned") == null ? 101 : (Double) y.get("earned")));
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("scored", scored.size());
		out.put("agents", new ArrayList<>(agents.values()));
		out.put("questions", byQuestion);
		out.put("weeks", byWeek);
		return out;
	}

	/// One calibration session on one call: the submitted scores of each evaluator,
	/// how far apart they are, and for each question how many gave the most common
	/// answer. Agreement is what calibration is for: a question evaluators answer
	/// differently is a question the form or the coaching has to make clearer.
	static Map<String, Object> calibration(String session, List<EvaluationStore.Evaluation> scored) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("session", session);
		List<Map<String, Object>> scores = new ArrayList<>();
		Double low = null, high = null;
		Map<String, Map<String, Integer>> answersByQuestion = new LinkedHashMap<>();
		for (EvaluationStore.Evaluation e : scored) {
			Map<String, Object> one = new LinkedHashMap<>();
			one.put("evaluator", e.evaluator);
			one.put("score", e.score);
			scores.add(one);
			if (e.score != null) {
				low = (low == null) ? e.score : Math.min(low, e.score);
				high = (high == null) ? e.score : Math.max(high, e.score);
			}
			if (e.answers != null) {
				e.answers.fieldNames().forEachRemaining(q -> answersByQuestion.computeIfAbsent(q, k -> new HashMap<>())
						.merge(e.answers.path(q).path("answer").asText(), 1, Integer::sum));
			}
		}
		out.put("scores", scores);
		out.put("spread", (low == null) ? null : Math.round(10.0 * (high - low)) / 10.0);
		List<Map<String, Object>> questions = new ArrayList<>();
		for (Map.Entry<String, Map<String, Integer>> q : answersByQuestion.entrySet()) {
			int total = 0, most = 0;
			String common = null;
			for (Map.Entry<String, Integer> a : q.getValue().entrySet()) {
				total += a.getValue();
				if (a.getValue() > most) {
					most = a.getValue();
					common = a.getKey();
				}
			}
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("question", q.getKey());
			m.put("mostCommon", common);
			m.put("agree", most);
			m.put("of", total);
			questions.add(m);
		}
		out.put("questions", questions);
		return out;
	}
}
