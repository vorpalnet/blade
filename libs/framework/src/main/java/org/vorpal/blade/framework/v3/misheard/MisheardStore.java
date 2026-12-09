package org.vorpal.blade.framework.v3.misheard;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.logging.Logger;

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

/// The misheard-word list in `BLADE_MISHEARD` and `BLADE_MISHEARD_VOTE`
/// (analytics migration 016): the entries, and reviewers' votes on them.
///
/// [#vote] records one reviewer's mark on one call and tallies every vote for
/// the same heard words ([MisheardTally]). Enough agreeing votes publish the
/// entry; enough votes that disagree, or everyday words, hold it for a holder of
/// `phi:misheard`. The media servers apply the published entries
/// ([MisheardSource], [MisheardFile]); no application holds the list.
public final class MisheardStore {

	private static final Logger LOG = Logger.getLogger(MisheardStore.class.getName());
	private static final String COLUMNS = "ID, HEARD, READS, LANGUAGE, NOTE, CREATED, CREATED_BY, STATE, PUBLISHED, PUBLISHED_BY";
	private static final String VOTE_COLUMNS = "ID, HEARD, READS, LANGUAGE, CONVERSATION, REVIEWER, CREATED";

	private final String dataSource;

	/// The store behind a JNDI data source, such as `jdbc/BladeAnalytics`.
	public MisheardStore(String dataSource) {
		this.dataSource = dataSource;
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}

	// ------------------------------------------------------------ entries

	/// Every entry, published and held, by what it reads as.
	public List<Misheard> all() throws SQLException {
		return entries("SELECT " + COLUMNS + " FROM BLADE_MISHEARD ORDER BY READS, HEARD", null);
	}

	/// The entries servers use.
	public List<Misheard> published() throws SQLException {
		return entries("SELECT " + COLUMNS + " FROM BLADE_MISHEARD WHERE STATE = 'PUBLISHED'", null);
	}

	/// One entry, or null.
	public Misheard get(String id) throws SQLException {
		List<Misheard> one = entries("SELECT " + COLUMNS + " FROM BLADE_MISHEARD WHERE ID = ?", id);
		return one.isEmpty() ? null : one.get(0);
	}

	private List<Misheard> entries(String sql, String param) throws SQLException {
		List<Misheard> out = new ArrayList<>();
		try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
			if (param != null) {
				s.setString(1, param);
			}
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(read(rs));
				}
			}
		}
		return out;
	}

	/// Adds an entry a person wrote, published at once, and returns it as stored.
	/// An entry already present for the same heard words and language is refused
	/// with an SQLException whose state starts `23` ([#duplicate]).
	public Misheard add(Misheard m, String by) throws SQLException {
		Instant now = Instant.now();
		m.setState(Misheard.PUBLISHED);
		m.setPublished(now);
		m.setPublishedBy(by);
		insert(m, by, now);
		return m;
	}

	private void insert(Misheard m, String by, Instant now) throws SQLException {
		m.setId(UUID.randomUUID().toString());
		m.setCreated(now);
		m.setCreatedBy(by);
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("INSERT INTO BLADE_MISHEARD (" + COLUMNS
						+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
			s.setString(1, m.getId());
			bind(s, 2, m);
			s.setTimestamp(6, Timestamp.from(now), utc());
			s.setString(7, by);
			s.setString(8, m.getState());
			s.setTimestamp(9, m.getPublished() == null ? null : Timestamp.from(m.getPublished()), utc());
			s.setString(10, m.getPublishedBy());
			s.executeUpdate();
		}
	}

	/// Changes an entry's words, language and note; false when there is no such
	/// entry.
	public boolean update(Misheard m) throws SQLException {
		int n;
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"UPDATE BLADE_MISHEARD SET HEARD = ?, READS = ?, LANGUAGE = ?, NOTE = ? WHERE ID = ?")) {
			bind(s, 1, m);
			s.setString(5, m.getId());
			n = s.executeUpdate();
		}
		return n > 0;
	}

	/// Publishes a held entry; false when there is no such entry.
	public boolean publish(String id, String by) throws SQLException {
		int n;
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"UPDATE BLADE_MISHEARD SET STATE = 'PUBLISHED', PUBLISHED = ?, PUBLISHED_BY = ? WHERE ID = ?")) {
			s.setTimestamp(1, Timestamp.from(Instant.now()), utc());
			s.setString(2, by);
			s.setString(3, id);
			n = s.executeUpdate();
		}
		return n > 0;
	}

	/// Removes an entry and the votes for its words; false when there was none.
	/// The votes go too, or the next vote would tally them again and publish the
	/// entry a person just removed.
	public boolean delete(String id) throws SQLException {
		Misheard gone = get(id);
		if (gone == null) {
			return false;
		}
		try (Connection c = connect()) {
			c.setAutoCommit(false);
			try (PreparedStatement e = c.prepareStatement("DELETE FROM BLADE_MISHEARD WHERE ID = ?");
					PreparedStatement v = c.prepareStatement("DELETE FROM BLADE_MISHEARD_VOTE WHERE HEARD = ? AND LANGUAGE = ?")) {
				e.setString(1, id);
				e.executeUpdate();
				v.setString(1, gone.getHeard());
				v.setString(2, gone.getLanguage());
				v.executeUpdate();
				c.commit();
			} catch (SQLException ex) {
				c.rollback();
				throw ex;
			}
		}
		return true;
	}

	/// Whether an add or update failed because the heard words and language are
	/// already an entry.
	public static boolean duplicate(SQLException e) {
		return e.getSQLState() != null && e.getSQLState().startsWith("23");
	}

	// ------------------------------------------------------------ votes

	/// What a vote did: the tally after it, and the entry it published or held, if
	/// any. `existing` is the entry already there when the words were on the list.
	public static final class VoteResult {
		public final MisheardTally tally;
		public final Misheard entry;
		public final Misheard existing;

		VoteResult(MisheardTally tally, Misheard entry, Misheard existing) {
			this.tally = tally;
			this.entry = entry;
			this.existing = existing;
		}
	}

	/// Records one reviewer's vote on one call, replacing that reviewer's earlier
	/// vote on the same call and words, then tallies every vote for the words. When
	/// the words have no entry yet and the tally decides, the entry is written:
	/// published, or held with the reason in its note.
	///
	/// @param votes     the votes one reading needs to publish
	/// @param reviewers the different reviewers among them, at least two
	public VoteResult vote(MisheardVote v, int votes, int reviewers) throws SQLException {
		v.setHeard(String.join(" ", MisheardList.words(v.getHeard())));
		v.setReads(v.getReads().trim());
		if (v.getLanguage() == null || v.getLanguage().trim().isEmpty()) {
			v.setLanguage(Misheard.ANY_LANGUAGE);
		}
		v.setId(UUID.randomUUID().toString());
		v.setCreated(Instant.now());
		try (Connection c = connect()) {
			c.setAutoCommit(false);
			try (PreparedStatement d = c.prepareStatement("DELETE FROM BLADE_MISHEARD_VOTE WHERE HEARD = ? AND LANGUAGE = ? "
					+ "AND CONVERSATION = ? AND REVIEWER = ?");
					PreparedStatement i = c.prepareStatement("INSERT INTO BLADE_MISHEARD_VOTE (" + VOTE_COLUMNS
							+ ") VALUES (?, ?, ?, ?, ?, ?, ?)")) {
				d.setString(1, v.getHeard());
				d.setString(2, v.getLanguage());
				d.setString(3, v.getConversation());
				d.setString(4, v.getReviewer());
				d.executeUpdate();
				i.setString(1, v.getId());
				i.setString(2, v.getHeard());
				i.setString(3, v.getReads());
				i.setString(4, v.getLanguage());
				i.setString(5, v.getConversation());
				i.setString(6, v.getReviewer());
				i.setTimestamp(7, Timestamp.from(v.getCreated()), utc());
				i.executeUpdate();
				c.commit();
			} catch (SQLException e) {
				c.rollback();
				throw e;
			}
		}
		MisheardTally tally = MisheardTally.of(votes(v.getHeard(), v.getLanguage()), votes, reviewers);
		Misheard existing = entryFor(v.getHeard(), v.getLanguage());
		if (existing != null || tally.decision == MisheardTally.Decision.PENDING) {
			return new VoteResult(tally, null, existing);
		}
		Misheard m = new Misheard(tally.heard, tally.top().reads, tally.language);
		Instant now = Instant.now();
		if (tally.decision == MisheardTally.Decision.PUBLISH) {
			m.setState(Misheard.PUBLISHED);
			m.setPublished(now);
			m.setPublishedBy(tally.reason);
		} else {
			m.setState(Misheard.HELD);
			m.setNote(tally.reason);
		}
		try {
			insert(m, "reviewers", now);
		} catch (SQLException e) {
			if (!duplicate(e)) {
				throw e;
			}
			// another reviewer's vote, a moment ago, wrote it first
			return new VoteResult(tally, null, entryFor(v.getHeard(), v.getLanguage()));
		}
		LOG.info("misheard list: \"" + m.getHeard() + "\" -> \"" + m.getReads() + "\" " + m.getState().toLowerCase()
				+ " by reviewers' votes: " + tally.reason);
		return new VoteResult(tally, m, null);
	}

	/// The entry for these heard words and language, or null.
	private Misheard entryFor(String heard, String language) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM BLADE_MISHEARD WHERE HEARD = ? AND LANGUAGE = ?")) {
			s.setString(1, heard);
			s.setString(2, language);
			try (ResultSet rs = s.executeQuery()) {
				return rs.next() ? read(rs) : null;
			}
		}
	}

	/// Every vote for these heard words and language, oldest first.
	public List<MisheardVote> votes(String heard, String language) throws SQLException {
		return voteRows("SELECT " + VOTE_COLUMNS + " FROM BLADE_MISHEARD_VOTE WHERE HEARD = ? AND LANGUAGE = ? ORDER BY CREATED",
				heard, language);
	}

	/// The votes for words that are not on the list yet, grouped by heard words and
	/// language, oldest first.
	public List<MisheardVote> pendingVotes() throws SQLException {
		return voteRows("SELECT " + VOTE_COLUMNS.replaceAll("(\\w+)", "v.$1") + " FROM BLADE_MISHEARD_VOTE v WHERE NOT EXISTS "
				+ "(SELECT 1 FROM BLADE_MISHEARD m WHERE m.HEARD = v.HEARD AND m.LANGUAGE = v.LANGUAGE) "
				+ "ORDER BY v.HEARD, v.LANGUAGE, v.CREATED");
	}

	private List<MisheardVote> voteRows(String sql, String... params) throws SQLException {
		List<MisheardVote> out = new ArrayList<>();
		try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
			for (int i = 0; i < params.length; i++) {
				s.setString(i + 1, params[i]);
			}
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					MisheardVote v = new MisheardVote(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
							rs.getString(6));
					v.setId(rs.getString(1));
					Timestamp t = rs.getTimestamp(7, utc());
					v.setCreated(t == null ? null : t.toInstant());
					out.add(v);
				}
			}
		}
		return out;
	}

	// ------------------------------------------------------------ rows

	/// Heard, reads, language and note, from `at`, written back onto `m` as
	/// stored: heard normalized, reads trimmed, no language meaning every language.
	private static void bind(PreparedStatement s, int at, Misheard m) throws SQLException {
		String language = m.getLanguage();
		m.setHeard(m.heardKey());
		m.setReads(m.getReads().trim());
		m.setLanguage((language == null || language.trim().isEmpty()) ? Misheard.ANY_LANGUAGE : language.trim());
		s.setString(at, m.getHeard());
		s.setString(at + 1, m.getReads());
		s.setString(at + 2, m.getLanguage());
		s.setString(at + 3, m.getNote());
	}

	private static Misheard read(ResultSet rs) throws SQLException {
		Misheard m = new Misheard(rs.getString(2), rs.getString(3));
		m.setId(rs.getString(1));
		m.setLanguage(rs.getString(4));
		m.setNote(rs.getString(5));
		Timestamp t = rs.getTimestamp(6, utc());
		m.setCreated(t == null ? null : t.toInstant());
		m.setCreatedBy(rs.getString(7));
		m.setState(rs.getString(8));
		Timestamp p = rs.getTimestamp(9, utc());
		m.setPublished(p == null ? null : p.toInstant());
		m.setPublishedBy(rs.getString(10));
		return m;
	}

	/// A fresh calendar each time: a Calendar is not safe to share between threads.
	private static Calendar utc() {
		return Calendar.getInstance(TimeZone.getTimeZone("UTC"));
	}
}
