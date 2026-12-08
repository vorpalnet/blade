package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class EvaluationsTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final EvaluationForm FORM = new RecordingsSettingsSample().getForms().get(0);

	private static JsonNode answers(String json) throws Exception {
		return JSON.readTree(json.replace('\'', '"'));
	}

	@Test
	void weightedShareOfWhatWasPossible() throws Exception {
		// greeting yes (1 of 1), disclosure yes (1 of 1), resolved 3 of 5 on weight 3 (1.8 of 3), hold no (0 of 1)
		Evaluations.Score s = Evaluations.score(FORM, answers(
				"{'greeting':{'answer':'yes'},'disclosure':{'answer':'yes'},'resolved':{'answer':3},'hold':{'answer':'no'}}"));
		assertTrue(s.unanswered.isEmpty());
		assertEquals(63.3, s.percent); // 3.8 of 6
	}

	@Test
	void notApplicableLeavesTheQuestionOut() throws Exception {
		Evaluations.Score s = Evaluations.score(FORM, answers(
				"{'greeting':{'answer':'yes'},'disclosure':{'answer':'yes'},'resolved':{'answer':5},'hold':{'answer':'na'}}"));
		assertEquals(100.0, s.percent);
		assertTrue(s.unanswered.isEmpty());
	}

	@Test
	void aMissedComplianceStatementFailsTheCall() throws Exception {
		Evaluations.Score s = Evaluations.score(FORM, answers(
				"{'greeting':{'answer':'yes'},'disclosure':{'answer':'no'},'resolved':{'answer':5},'hold':{'answer':'yes'}}"));
		assertTrue(s.failedFatal);
		assertEquals(0.0, s.percent);
	}

	@Test
	void naIsRefusedWhereNotAllowedAndOutOfRangeIsUnanswered() throws Exception {
		Evaluations.Score s = Evaluations.score(FORM, answers("{'greeting':{'answer':'na'},'resolved':{'answer':9}}"));
		assertEquals(Arrays.asList("greeting", "disclosure", "resolved", "hold"), s.unanswered);
		assertNull(s.percent);
	}

	@Test
	void submittingNeedsEveryAnswer() throws Exception {
		EvaluationStore.Evaluation e = new EvaluationStore.Evaluation();
		e.form = FORM;
		assertEquals("unanswered: disclosure, resolved, hold",
				EvaluationsAPI.fill(e, answers("{'submit':true,'answers':{'greeting':{'answer':'yes'}}}")));
		assertNull(EvaluationsAPI.fill(e, answers("{'answers':{'greeting':{'answer':'yes'}}}")));
		assertEquals(EvaluationStore.DRAFT, e.state);
	}

	@Test
	void whoSeesWhat() {
		EvaluationStore.Evaluation draft = eval("rita", "DRAFT", null);
		EvaluationStore.Evaluation scored = eval("rita", "SUBMITTED", null);
		EvaluationStore.Evaluation calib = eval("rita", "SUBMITTED", "week 49");
		List<EvaluationStore.Evaluation> all = Arrays.asList(draft, scored, calib);
		assertTrue(EvaluationsAPI.visible(who("rita"), draft, true, all));
		assertFalse(EvaluationsAPI.visible(who("sam"), draft, true, all));
		assertTrue(EvaluationsAPI.visible(who("sam"), scored, true, all));
		assertTrue(EvaluationsAPI.visible(who("alice"), scored, false, all)); // the agent
		assertFalse(EvaluationsAPI.visible(who("bob"), scored, false, all));
		assertFalse(EvaluationsAPI.visible(who("alice"), calib, false, all)); // not the agent's
		assertFalse(EvaluationsAPI.visible(who("sam"), calib, true, all)); // sam has not scored it yet
		EvaluationStore.Evaluation samCalib = eval("sam", "SUBMITTED", "week 49");
		assertTrue(EvaluationsAPI.visible(who("sam"), calib, true, Arrays.asList(calib, samCalib)));
	}

	@Test
	void calibrationComparesEvaluators() throws Exception {
		EvaluationStore.Evaluation a = eval("rita", "SUBMITTED", "week 49");
		a.score = 80.0;
		a.answers = answers("{'greeting':{'answer':'yes'},'hold':{'answer':'no'}}");
		EvaluationStore.Evaluation b = eval("sam", "SUBMITTED", "week 49");
		b.score = 62.5;
		b.answers = answers("{'greeting':{'answer':'yes'},'hold':{'answer':'yes'}}");
		Map<String, Object> c = Evaluations.calibration("week 49", Arrays.asList(a, b));
		assertEquals(17.5, c.get("spread"));
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> q = (List<Map<String, Object>>) c.get("questions");
		assertEquals(2, q.get(0).get("agree"));
		assertEquals(1, q.get(1).get("agree"));
		assertEquals(2, q.get(1).get("of"));
	}

	@Test
	void summaryNamesTheEditorAndTheDraft() {
		SummaryStore.Version draft = version(SummaryStore.MODEL, "qwen", "The caller asked about a refill.");
		SummaryStore.Version edit = version(SummaryStore.PERSON, "reviewer1", "The caller asked about a Humira refill.");
		Map<String, Object> b = SummaryAPI.body(Arrays.asList(draft, edit), true, true, null);
		assertEquals("The caller asked about a Humira refill.", b.get("summary"));
		assertEquals("reviewer1", b.get("author"));
		assertEquals("qwen", b.get("model"));
		assertEquals(1L, b.get("edits"));
		assertEquals(2, ((List<?>) b.get("history")).size());
	}

	private static SummaryStore.Version version(String source, String author, String text) {
		SummaryStore.Version v = new SummaryStore.Version();
		v.source = source;
		v.author = author;
		v.text = text;
		v.created = Instant.EPOCH;
		return v;
	}

	private static EvaluationStore.Evaluation eval(String evaluator, String state, String calibration) {
		EvaluationStore.Evaluation e = new EvaluationStore.Evaluation();
		e.evaluator = evaluator;
		e.state = state;
		e.calibration = calibration;
		e.agent = "alice";
		return e;
	}

	private static SubjectAttributes who(String name) {
		return SubjectAttributes.of(name, new HashSet<>());
	}
}
