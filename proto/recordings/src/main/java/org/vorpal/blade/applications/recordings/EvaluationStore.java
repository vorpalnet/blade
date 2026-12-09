package org.vorpal.blade.applications.recordings;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Quality evaluations, in `BLADE_EVALUATION` (migration `014-evaluations`).
///
/// An evaluation keeps the form it was scored against as JSON beside the answers,
/// so a form edited later, or removed, never changes or orphans a score. It is not
/// deleted: a draft discarded by its evaluator is marked, and a submitted one is a
/// judgement of someone's work that an appeal or a dispute may need years later.
final class EvaluationStore {

	static final String DRAFT = "DRAFT";
	static final String SUBMITTED = "SUBMITTED";
	static final String APPEALED = "APPEALED";
	static final String DECIDED = "DECIDED";

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
	private static final String COLUMNS = "ID, CONVERSATION, FORM_NAME, FORM, ANSWERS, SCORE, STATE, AGENT, EVALUATOR, "
			+ "CALIBRATION, CREATED, SUBMITTED, APPEAL, APPEALED, DECISION, DECIDED_BY, DECIDED, COACHING, ACKNOWLEDGED";

	static final class Evaluation {
		String id;
		String conversation;
		String formName;
		EvaluationForm form;
		JsonNode answers;
		Double score;
		String state;
		String agent;
		String evaluator;
		String calibration;
		Instant created;
		Instant submitted;
		String appeal;
		Instant appealed;
		String decision;
		String decidedBy;
		Instant decided;
		/// What the evaluator tells the agent to do differently.
		String coaching;
		/// When the agent acknowledged the score and its coaching.
		Instant acknowledged;
	}

	private final String dataSource;

	EvaluationStore(String dataSource) {
		this.dataSource = dataSource;
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}

	/// Every evaluation of a call not discarded, oldest first.
	List<Evaluation> of(String conversation) throws SQLException {
		return query("SELECT " + COLUMNS + " FROM BLADE_EVALUATION WHERE CONVERSATION = ? AND DELETED IS NULL "
				+ "ORDER BY CREATED, ID", conversation);
	}

	/// The evaluations about one agent that are past draft, newest first.
	List<Evaluation> ofAgent(String agent) throws SQLException {
		return query("SELECT " + COLUMNS + " FROM BLADE_EVALUATION WHERE AGENT = ? AND DELETED IS NULL "
				+ "AND STATE <> 'DRAFT' ORDER BY CREATED DESC, ID", agent);
	}

	/// The scores submitted from `from` up to `to`, oldest first: past draft, not
	/// discarded, and not calibration, which measures the evaluators, not the agents.
	List<Evaluation> submittedBetween(Instant from, Instant to) throws SQLException {
		List<Evaluation> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM BLADE_EVALUATION WHERE "
						+ "DELETED IS NULL AND STATE <> 'DRAFT' AND CALIBRATION IS NULL AND SUBMITTED >= ? AND SUBMITTED < ? "
						+ "ORDER BY SUBMITTED, ID")) {
			time(s, 1, from);
			time(s, 2, to);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(read(rs));
				}
			}
		}
		return out;
	}

	/// One evaluation not discarded, or null.
	Evaluation get(String id) throws SQLException {
		List<Evaluation> one = query("SELECT " + COLUMNS + " FROM BLADE_EVALUATION WHERE ID = ? AND DELETED IS NULL", id);
		return one.isEmpty() ? null : one.get(0);
	}

	private List<Evaluation> query(String sql, String param) throws SQLException {
		List<Evaluation> out = new ArrayList<>();
		try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
			s.setString(1, param);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(read(rs));
				}
			}
		}
		return out;
	}

	void add(Evaluation e) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("INSERT INTO BLADE_EVALUATION (" + COLUMNS
						+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
			s.setString(1, e.id);
			s.setString(2, e.conversation);
			s.setString(3, e.formName);
			s.setString(4, json(e.form));
			s.setString(5, json(e.answers));
			setScore(s, 6, e.score);
			s.setString(7, e.state);
			s.setString(8, e.agent);
			s.setString(9, e.evaluator);
			s.setString(10, e.calibration);
			time(s, 11, e.created);
			time(s, 12, e.submitted);
			s.setString(13, null);
			time(s, 14, null);
			s.setString(15, null);
			s.setString(16, null);
			time(s, 17, null);
			s.setString(18, e.coaching);
			time(s, 19, null);
			s.executeUpdate();
		}
	}

	/// A draft's answers, score and state, by its evaluator only; false when it is
	/// not theirs or no longer a draft.
	boolean saveDraft(Evaluation e, String by) throws SQLException {
		return update("UPDATE BLADE_EVALUATION SET ANSWERS = ?, SCORE = ?, STATE = ?, SUBMITTED = ?, CALIBRATION = ?, "
				+ "COACHING = ? WHERE ID = ? AND EVALUATOR = ? AND STATE = 'DRAFT' AND DELETED IS NULL", s -> {
					s.setString(1, json(e.answers));
					setScore(s, 2, e.score);
					s.setString(3, e.state);
					time(s, 4, e.submitted);
					s.setString(5, e.calibration);
					s.setString(6, e.coaching);
					s.setString(7, e.id);
					s.setString(8, by);
				});
	}

	boolean discard(String id, String by, Instant when) throws SQLException {
		return update("UPDATE BLADE_EVALUATION SET DELETED = ? WHERE ID = ? AND EVALUATOR = ? AND STATE = 'DRAFT' "
				+ "AND DELETED IS NULL", s -> {
					time(s, 1, when);
					s.setString(2, id);
					s.setString(3, by);
				});
	}

	/// The agent disputes a submitted score.
	boolean appeal(String id, String agent, String text, Instant when) throws SQLException {
		return update("UPDATE BLADE_EVALUATION SET STATE = 'APPEALED', APPEAL = ?, APPEALED = ? WHERE ID = ? "
				+ "AND AGENT = ? AND STATE = 'SUBMITTED' AND DELETED IS NULL", s -> {
					s.setString(1, text);
					time(s, 2, when);
					s.setString(3, id);
					s.setString(4, agent);
				});
	}

	/// The agent acknowledges a score and its coaching, once.
	boolean acknowledge(String id, String agent, Instant when) throws SQLException {
		return update("UPDATE BLADE_EVALUATION SET ACKNOWLEDGED = ? WHERE ID = ? AND AGENT = ? AND STATE <> 'DRAFT' "
				+ "AND ACKNOWLEDGED IS NULL AND DELETED IS NULL", s -> {
					time(s, 1, when);
					s.setString(2, id);
					s.setString(3, agent);
				});
	}

	/// An appeal decided: the reason, and the answers and score as they now stand.
	boolean decide(Evaluation e, String by, Instant when) throws SQLException {
		return update("UPDATE BLADE_EVALUATION SET STATE = 'DECIDED', DECISION = ?, DECIDED_BY = ?, DECIDED = ?, "
				+ "ANSWERS = ?, SCORE = ? WHERE ID = ? AND STATE = 'APPEALED' AND DELETED IS NULL", s -> {
					s.setString(1, e.decision);
					s.setString(2, by);
					time(s, 3, when);
					s.setString(4, json(e.answers));
					setScore(s, 5, e.score);
					s.setString(6, e.id);
				});
	}

	private interface Binder {
		void bind(PreparedStatement s) throws SQLException;
	}

	private boolean update(String sql, Binder binder) throws SQLException {
		try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
			binder.bind(s);
			return s.executeUpdate() > 0;
		}
	}

	private static Evaluation read(ResultSet rs) throws SQLException {
		Evaluation e = new Evaluation();
		e.id = rs.getString(1);
		e.conversation = rs.getString(2);
		e.formName = rs.getString(3);
		try {
			String form = rs.getString(4);
			e.form = (form == null) ? null : JSON.readValue(form, EvaluationForm.class);
			String answers = rs.getString(5);
			e.answers = (answers == null) ? null : JSON.readTree(answers);
		} catch (IOException x) {
			throw new SQLException("evaluation " + e.id + " holds JSON that does not parse", x);
		}
		double score = rs.getDouble(6);
		e.score = rs.wasNull() ? null : score;
		e.state = rs.getString(7);
		e.agent = rs.getString(8);
		e.evaluator = rs.getString(9);
		e.calibration = rs.getString(10);
		e.created = instant(rs.getTimestamp(11, (Calendar) UTC.clone()));
		e.submitted = instant(rs.getTimestamp(12, (Calendar) UTC.clone()));
		e.appeal = rs.getString(13);
		e.appealed = instant(rs.getTimestamp(14, (Calendar) UTC.clone()));
		e.decision = rs.getString(15);
		e.decidedBy = rs.getString(16);
		e.decided = instant(rs.getTimestamp(17, (Calendar) UTC.clone()));
		e.coaching = rs.getString(18);
		e.acknowledged = instant(rs.getTimestamp(19, (Calendar) UTC.clone()));
		return e;
	}

	private static String json(Object o) throws SQLException {
		try {
			return (o == null) ? null : JSON.writeValueAsString(o);
		} catch (IOException x) {
			throw new SQLException("could not write JSON", x);
		}
	}

	private static void setScore(PreparedStatement s, int i, Double score) throws SQLException {
		if (score == null) {
			s.setNull(i, Types.DECIMAL);
		} else {
			s.setBigDecimal(i, java.math.BigDecimal.valueOf(score));
		}
	}

	private static void time(PreparedStatement s, int i, Instant t) throws SQLException {
		if (t == null) {
			s.setNull(i, Types.TIMESTAMP);
		} else {
			s.setTimestamp(i, Timestamp.from(t), (Calendar) UTC.clone());
		}
	}

	private static Instant instant(Timestamp t) {
		return (t == null) ? null : t.toInstant();
	}
}
