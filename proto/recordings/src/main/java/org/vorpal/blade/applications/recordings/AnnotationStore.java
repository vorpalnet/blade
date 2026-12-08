package org.vorpal.blade.applications.recordings;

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

/// Comments and suggested corrections on a call's transcript, in `BLADE_ANNOTATION`
/// (migration `011-annotations`), beside the catalog's copy of the words.
///
/// Not in the recordings bucket. The bucket holds the record, written once; an
/// annotation is edited, replied to, resolved and reopened. Keeping the two apart is
/// what lets a reviewer say the transcript is wrong without anything that was
/// recorded changing.
///
/// Plain SQL that all three databases accept; times are written and read in UTC so
/// the server's zone never shifts them.
final class AnnotationStore {

	static final String COMMENT = "COMMENT";
	static final String CORRECTION = "CORRECTION";

	static final String PRIVATE = "PRIVATE";
	static final String GROUP = "GROUP";
	static final String PUBLIC = "PUBLIC";

	private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

	private static final String COLUMNS = "ID, CONVERSATION, TRANSCRIPT, SEQUENCE, FIRST_WORD, LAST_WORD, QUOTE, KIND, "
			+ "BODY, THREAD, AUTHOR, VISIBILITY, VIS_GROUP, CREATED, EDITED, RESOLVED, RESOLVED_BY, DELETED";

	/// One row. A reply has [#thread] set and carries its root's anchor and visibility.
	static final class Annotation {
		String id;
		String conversation;
		String transcript;
		long sequence;
		/// The first and last word of the line it is anchored to; both null for the whole line.
		Integer firstWord;
		Integer lastWord;
		/// The words selected when it was made, so a reader sees what it was about.
		String quote;
		String kind;
		/// The comment, or for a correction the words as they should read.
		String body;
		String thread;
		String author;
		String visibility;
		String group;
		Instant created;
		Instant edited;
		Instant resolved;
		String resolvedBy;
		Instant deleted;
	}

	private final String dataSource;

	AnnotationStore(String dataSource) {
		this.dataSource = dataSource;
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}

	/// Every annotation on a conversation that has not been deleted, oldest first.
	List<Annotation> of(String conversation) throws SQLException {
		List<Annotation> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS
						+ " FROM BLADE_ANNOTATION WHERE CONVERSATION = ? AND DELETED IS NULL ORDER BY CREATED, ID")) {
			s.setString(1, conversation);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					out.add(read(rs));
				}
			}
		}
		return out;
	}

	/// One annotation, deleted or not; null if there is none.
	Annotation get(String id) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT " + COLUMNS + " FROM BLADE_ANNOTATION WHERE ID = ?")) {
			s.setString(1, id);
			try (ResultSet rs = s.executeQuery()) {
				return rs.next() ? read(rs) : null;
			}
		}
	}

	void insert(Annotation a) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("INSERT INTO BLADE_ANNOTATION (" + COLUMNS
						+ ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
			s.setString(1, a.id);
			s.setString(2, a.conversation);
			s.setString(3, a.transcript);
			s.setLong(4, a.sequence);
			setInt(s, 5, a.firstWord);
			setInt(s, 6, a.lastWord);
			s.setString(7, a.quote);
			s.setString(8, a.kind);
			s.setString(9, a.body);
			s.setString(10, a.thread);
			s.setString(11, a.author);
			s.setString(12, a.visibility);
			s.setString(13, a.group);
			setTime(s, 14, a.created);
			setTime(s, 15, a.edited);
			setTime(s, 16, a.resolved);
			s.setString(17, a.resolvedBy);
			setTime(s, 18, a.deleted);
			s.executeUpdate();
		}
	}

	boolean edit(String id, String body, Instant when) throws SQLException {
		return update("UPDATE BLADE_ANNOTATION SET BODY = ?, EDITED = ? WHERE ID = ? AND DELETED IS NULL", body, when, id);
	}

	boolean resolve(String id, String by, Instant when) throws SQLException {
		return update("UPDATE BLADE_ANNOTATION SET RESOLVED_BY = ?, RESOLVED = ? WHERE ID = ? AND DELETED IS NULL", by,
				when, id);
	}

	boolean reopen(String id) throws SQLException {
		return update("UPDATE BLADE_ANNOTATION SET RESOLVED_BY = ?, RESOLVED = ? WHERE ID = ? AND DELETED IS NULL", null,
				null, id);
	}

	/// Marks a root and its replies deleted. The rows stay, so the access records that
	/// name them still point at something.
	boolean delete(String id, Instant when) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"UPDATE BLADE_ANNOTATION SET DELETED = ? WHERE (ID = ? OR THREAD = ?) AND DELETED IS NULL")) {
			setTime(s, 1, when);
			s.setString(2, id);
			s.setString(3, id);
			return s.executeUpdate() > 0;
		}
	}

	private boolean update(String sql, String text, Instant when, String id) throws SQLException {
		try (Connection c = connect(); PreparedStatement s = c.prepareStatement(sql)) {
			s.setString(1, text);
			setTime(s, 2, when);
			s.setString(3, id);
			return s.executeUpdate() > 0;
		}
	}

	private static Annotation read(ResultSet rs) throws SQLException {
		Annotation a = new Annotation();
		a.id = rs.getString(1);
		a.conversation = rs.getString(2);
		a.transcript = rs.getString(3);
		a.sequence = rs.getLong(4);
		a.firstWord = getInt(rs, 5);
		a.lastWord = getInt(rs, 6);
		a.quote = rs.getString(7);
		a.kind = rs.getString(8);
		a.body = rs.getString(9);
		a.thread = rs.getString(10);
		a.author = rs.getString(11);
		a.visibility = rs.getString(12);
		a.group = rs.getString(13);
		a.created = getTime(rs, 14);
		a.edited = getTime(rs, 15);
		a.resolved = getTime(rs, 16);
		a.resolvedBy = rs.getString(17);
		a.deleted = getTime(rs, 18);
		return a;
	}

	private static void setInt(PreparedStatement s, int i, Integer v) throws SQLException {
		if (v == null) {
			s.setNull(i, Types.BIGINT);
		} else {
			s.setLong(i, v);
		}
	}

	private static Integer getInt(ResultSet rs, int i) throws SQLException {
		long v = rs.getLong(i);
		return rs.wasNull() ? null : (int) v;
	}

	private static void setTime(PreparedStatement s, int i, Instant t) throws SQLException {
		if (t == null) {
			s.setNull(i, Types.TIMESTAMP);
		} else {
			s.setTimestamp(i, Timestamp.from(t), (Calendar) UTC.clone());
		}
	}

	private static Instant getTime(ResultSet rs, int i) throws SQLException {
		Timestamp t = rs.getTimestamp(i, (Calendar) UTC.clone());
		return (t == null) ? null : t.toInstant();
	}
}
