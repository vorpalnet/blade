package org.vorpal.blade.framework.v3.misheard;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

/// The suspected misheard words: runs of words the recognizer was unsure of
/// ([MisheardSuspect], `BLADE_MISHEARD_SUSPECT`, written by the catalog),
/// grouped across calls, less those a reviewer already settled.
///
/// A group is the same heard words in the same language. It is offered while it
/// is unsure on enough calls and none of these settled it:
/// - the misheard-word list has an entry whose heard words contain it, in a
///   language that applies ([#covered]);
/// - a reviewer with `phi:misheard` answered "not misheard" (FINAL);
/// - enough other reviewers answered "not misheard"
///   (`BLADE_MISHEARD_DISMISSAL`), or this reviewer did.
///
/// Who may hear which call is the application's to judge: this class only
/// reads the rows.
public final class MisheardSuspects {

	/// Most groups read before filtering.
	static final int GROUPS_READ = 500;

	private final String dataSource;

	public MisheardSuspects(String dataSource) {
		this.dataSource = dataSource;
	}

	/// One group: heard words, language, the calls it was unsure on, its lowest score.
	public static final class Group {
		public final String heard;
		public final String language;
		public final int calls;
		public final double score;

		public Group(String heard, String language, int calls, double score) {
			this.heard = heard;
			this.language = language;
			this.calls = calls;
			this.score = score;
		}
	}

	/// One place a group was heard: the call, the line, the time, and the line
	/// as the catalog stores it (redacted).
	public static final class Example {
		public final String conversation;
		public final String transcript;
		public final int sequence;
		public final int word;
		public final long startMillis;
		public final long endMillis;
		public final double score;
		public final String party;
		public final String text;

		Example(String conversation, String transcript, int sequence, int word, long startMillis, long endMillis,
				double score, String party, String text) {
			this.conversation = conversation;
			this.transcript = transcript;
			this.sequence = sequence;
			this.word = word;
			this.startMillis = startMillis;
			this.endMillis = endMillis;
			this.score = score;
			this.party = party;
			this.text = text;
		}
	}

	/// A reviewer's "not misheard".
	public static final class Dismissal {
		public final String heard;
		public final String language;
		public final String reviewer;
		public final boolean decided;

		public Dismissal(String heard, String language, String reviewer, boolean decided) {
			this.heard = heard;
			this.language = language;
			this.reviewer = reviewer;
			this.decided = decided;
		}
	}

	/// Groups unsure on at least `minCalls` calls, most calls first, before any
	/// filtering.
	public List<Group> groups(int minCalls) throws SQLException {
		List<Group> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT HEARD, LANGUAGE, COUNT(DISTINCT CONVERSATION) CALLS, "
						+ "MIN(SCORE) FROM BLADE_MISHEARD_SUSPECT GROUP BY HEARD, LANGUAGE "
						+ "HAVING COUNT(DISTINCT CONVERSATION) >= ? ORDER BY CALLS DESC, HEARD")) {
			s.setInt(1, Math.max(1, minCalls));
			s.setMaxRows(GROUPS_READ);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(new Group(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getDouble(4)));
				}
			}
		}
		return out;
	}

	/// Where a group was heard, least sure first, at most `max`.
	public List<Example> examples(String heard, String language, int max) throws SQLException {
		List<Example> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT s.CONVERSATION, s.TRANSCRIPT, s.SEQUENCE, s.WORD, "
						+ "s.START_MS, s.END_MS, s.SCORE, u.PARTY, u.TEXT FROM BLADE_MISHEARD_SUSPECT s "
						+ "LEFT JOIN BLADE_UTTERANCE u ON u.CONVERSATION = s.CONVERSATION AND u.TRANSCRIPT = s.TRANSCRIPT "
						+ "AND u.SEQUENCE = s.SEQUENCE WHERE s.HEARD = ? AND s.LANGUAGE = ? ORDER BY s.SCORE, s.CONVERSATION")) {
			s.setString(1, heard);
			s.setString(2, language);
			s.setMaxRows(Math.max(1, max));
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(new Example(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getLong(5),
							rs.getLong(6), rs.getDouble(7), rs.getString(8), rs.getString(9)));
				}
			}
		}
		return out;
	}

	/// Every "not misheard" answer.
	public List<Dismissal> dismissals() throws SQLException {
		List<Dismissal> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"SELECT HEARD, LANGUAGE, REVIEWER, FINAL FROM BLADE_MISHEARD_DISMISSAL");
				ResultSet rs = s.executeQuery()) {
			while (rs.next()) {
				out.add(new Dismissal(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4) != 0));
			}
		}
		return out;
	}

	/// Record `reviewer`'s "not misheard"; `decided` when they hold `phi:misheard`,
	/// which settles it for everyone. Answering again replaces the answer.
	public void dismiss(String heard, String language, String reviewer, boolean decided) throws SQLException {
		String h = Misheard.norm(heard).replaceAll("\\s+", " ");
		try (Connection c = connect()) {
			c.setAutoCommit(false);
			try {
				try (PreparedStatement d = c.prepareStatement(
						"DELETE FROM BLADE_MISHEARD_DISMISSAL WHERE HEARD = ? AND LANGUAGE = ? AND REVIEWER = ?")) {
					d.setString(1, h);
					d.setString(2, language);
					d.setString(3, reviewer);
					d.executeUpdate();
				}
				try (PreparedStatement p = c.prepareStatement("INSERT INTO BLADE_MISHEARD_DISMISSAL "
						+ "(HEARD, LANGUAGE, REVIEWER, FINAL, CREATED) VALUES (?,?,?,?,?)")) {
					p.setString(1, h);
					p.setString(2, language);
					p.setString(3, reviewer);
					p.setInt(4, decided ? 1 : 0);
					p.setTimestamp(5, Timestamp.from(Instant.now()), Calendar.getInstance(TimeZone.getTimeZone("UTC")));
					p.executeUpdate();
				}
				c.commit();
			} catch (SQLException e) {
				c.rollback();
				throw e;
			}
		}
	}

	/// The calls `reviewer` already voted on for each heard words: `heard + "\t" + language`
	/// to conversations.
	public Map<String, Set<String>> votedBy(String reviewer) throws SQLException {
		Map<String, Set<String>> out = new HashMap<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"SELECT HEARD, LANGUAGE, CONVERSATION FROM BLADE_MISHEARD_VOTE WHERE REVIEWER = ?")) {
			s.setString(1, reviewer);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.computeIfAbsent(rs.getString(1) + "\t" + rs.getString(2), k -> new HashSet<>()).add(rs.getString(3));
				}
			}
		}
		return out;
	}

	/// Whether a list entry already deals with `heard` in `language`: the entry's
	/// heard words contain it, whole words, and the entry applies to the language
	/// (`*`, the same tag, or the bare language of a regional one). An entry
	/// "take silents" covers the suspect "silents": the media server corrects it
	/// on calls from then on, so asking about it again is noise.
	public static boolean covered(String heard, String language, List<Misheard> entries) {
		String needle = " " + heard + " ";
		for (Misheard m : entries) {
			String lang = m.getLanguage() == null ? "*" : m.getLanguage();
			boolean applies = "*".equals(lang) || lang.equalsIgnoreCase(language)
					|| (language != null && language.toLowerCase().startsWith(lang.toLowerCase() + "-"));
			if (applies && (" " + m.heardKey() + " ").contains(needle)) {
				return true;
			}
		}
		return false;
	}

	/// Whether the answers settle `heard` in `language` for `reviewer`: one
	/// decided answer, their own answer, or `reviewers` different reviewers'.
	public static boolean dismissed(String heard, String language, String reviewer, int reviewers,
			List<Dismissal> answers) {
		Set<String> who = new HashSet<>();
		for (Dismissal d : answers) {
			if (!d.heard.equals(heard) || !d.language.equals(language)) {
				continue;
			}
			if (d.decided || d.reviewer.equals(reviewer)) {
				return true;
			}
			who.add(d.reviewer);
		}
		return who.size() >= Math.max(2, reviewers);
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}
}
