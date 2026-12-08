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

/// Legal holds, in `BLADE_HOLD` (migration `012-legal-holds`).
///
/// A hold is released, never deleted: who held a call, for which matter and until
/// when, is itself part of the record a court may ask for. [#isHeld] is the question
/// anything that deletes recordings asks first.
final class HoldStore {

	private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

	static final class Hold {
		String id;
		String conversation;
		String matter;
		String placedBy;
		Instant placed;
		String releasedBy;
		Instant released;
	}

	private final String dataSource;

	HoldStore(String dataSource) {
		this.dataSource = dataSource;
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}

	/// Every hold on a conversation, released or not, oldest first.
	List<Hold> of(String conversation) throws SQLException {
		List<Hold> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT ID, CONVERSATION, MATTER, PLACED_BY, PLACED, "
						+ "RELEASED_BY, RELEASED FROM BLADE_HOLD WHERE CONVERSATION = ? ORDER BY PLACED, ID")) {
			s.setString(1, conversation);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					Hold h = new Hold();
					h.id = rs.getString(1);
					h.conversation = rs.getString(2);
					h.matter = rs.getString(3);
					h.placedBy = rs.getString(4);
					h.placed = time(rs.getTimestamp(5, (Calendar) UTC.clone()));
					h.releasedBy = rs.getString(6);
					h.released = time(rs.getTimestamp(7, (Calendar) UTC.clone()));
					out.add(h);
				}
			}
		}
		return out;
	}

	/// Whether any hold on the conversation is still in force.
	boolean isHeld(String conversation) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"SELECT COUNT(*) FROM BLADE_HOLD WHERE CONVERSATION = ? AND RELEASED IS NULL")) {
			s.setString(1, conversation);
			try (ResultSet rs = s.executeQuery()) {
				return rs.next() && rs.getLong(1) > 0;
			}
		}
	}

	void place(Hold h) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("INSERT INTO BLADE_HOLD (ID, CONVERSATION, MATTER, PLACED_BY, "
						+ "PLACED, RELEASED_BY, RELEASED) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
			s.setString(1, h.id);
			s.setString(2, h.conversation);
			s.setString(3, h.matter);
			s.setString(4, h.placedBy);
			s.setTimestamp(5, Timestamp.from(h.placed), (Calendar) UTC.clone());
			s.setNull(6, Types.VARCHAR);
			s.setNull(7, Types.TIMESTAMP);
			s.executeUpdate();
		}
	}

	/// Release a hold still in force on this conversation; false when there is none.
	boolean release(String id, String conversation, String by, Instant when) throws SQLException {
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("UPDATE BLADE_HOLD SET RELEASED_BY = ?, RELEASED = ? "
						+ "WHERE ID = ? AND CONVERSATION = ? AND RELEASED IS NULL")) {
			s.setString(1, by);
			s.setTimestamp(2, Timestamp.from(when), (Calendar) UTC.clone());
			s.setString(3, id);
			s.setString(4, conversation);
			return s.executeUpdate() > 0;
		}
	}

	private static Instant time(Timestamp t) {
		return (t == null) ? null : t.toInstant();
	}
}
