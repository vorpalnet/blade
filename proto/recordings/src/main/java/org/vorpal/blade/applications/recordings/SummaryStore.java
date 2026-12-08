package org.vorpal.blade.applications.recordings;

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

import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

/// A call's summary and every version of it, in `BLADE_SUMMARY` (migration
/// `013-call-summaries`).
///
/// The model's draft is the first version; each edit by a person is another. The
/// newest is the summary. Nothing is overwritten, so who wrote which words, and
/// what the model said before a person changed it, stays answerable.
final class SummaryStore {

	static final String MODEL = "MODEL";
	static final String PERSON = "PERSON";
	static final int MAX_TEXT = 4000;

	private static final Calendar UTC = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

	static final class Version {
		String id;
		String conversation;
		String text;
		String source;
		/// The model's name for a draft, the person's for an edit.
		String author;
		Instant created;
	}

	private final String dataSource;

	SummaryStore(String dataSource) {
		this.dataSource = dataSource;
	}

	private Connection connect() throws SQLException {
		try {
			return ((DataSource) new InitialContext().lookup(dataSource)).getConnection();
		} catch (NamingException e) {
			throw new SQLException("no data source " + dataSource, e);
		}
	}

	/// Every version, oldest first; the last is the summary.
	List<Version> of(String conversation) throws SQLException {
		List<Version> out = new ArrayList<>();
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement("SELECT ID, CONVERSATION, TEXT, SOURCE, AUTHOR, CREATED "
						+ "FROM BLADE_SUMMARY WHERE CONVERSATION = ? ORDER BY CREATED, ID")) {
			s.setString(1, conversation);
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					Version v = new Version();
					v.id = rs.getString(1);
					v.conversation = rs.getString(2);
					v.text = rs.getString(3);
					v.source = rs.getString(4);
					v.author = rs.getString(5);
					Timestamp t = rs.getTimestamp(6, (Calendar) UTC.clone());
					v.created = (t == null) ? null : t.toInstant();
					out.add(v);
				}
			}
		}
		return out;
	}

	/// Add a version and return it.
	Version add(String conversation, String text, String source, String author, Instant when) throws SQLException {
		Version v = new Version();
		v.id = UUID.randomUUID().toString();
		v.conversation = conversation;
		v.text = (text.length() > MAX_TEXT) ? text.substring(0, MAX_TEXT) : text;
		v.source = source;
		v.author = author;
		v.created = when;
		try (Connection c = connect();
				PreparedStatement s = c.prepareStatement(
						"INSERT INTO BLADE_SUMMARY (ID, CONVERSATION, TEXT, SOURCE, AUTHOR, CREATED) VALUES (?, ?, ?, ?, ?, ?)")) {
			s.setString(1, v.id);
			s.setString(2, v.conversation);
			s.setString(3, v.text);
			s.setString(4, v.source);
			s.setString(5, v.author);
			s.setTimestamp(6, Timestamp.from(when), (Calendar) UTC.clone());
			s.executeUpdate();
		}
		return v;
	}
}
