package org.vorpal.blade.services.fraud;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Reads a window of calls back out of the analytics database: each call's
/// `callStarted` (with the `source` and `requestUri` its selectors recorded)
/// and whether a `callConnected` followed.
///
/// Plain SQL that Oracle, MySQL and SQL Server all take. The analytics sink
/// stores `created` in UTC without a zone, so the window's start is bound the
/// same way. The payload is a CLOB on Oracle; `getString` reads it on every
/// driver BLADE supports.
public final class CallReader {

	static final String STARTED = "callStarted";
	static final String CONNECTED = "callConnected";

	private static final ObjectMapper MAPPER = new ObjectMapper();

	/// The calls that started at or after `since`, from `applications` (every
	/// application when empty). A call whose `callStarted` lacks `source` or
	/// `requestUri` is still returned, with those null; rules skip it.
	public List<CallRecord> read(Connection c, List<String> applications, Instant since) throws SQLException {
		StringBuilder sql = new StringBuilder("SELECT e.session_id, e.type, e.created, e.payload FROM events e");
		boolean byApp = applications != null && !applications.isEmpty();
		if (byApp) {
			sql.append(" JOIN applications a ON a.id = e.application_id");
		}
		sql.append(" WHERE e.created >= ? AND e.type IN ('").append(STARTED).append("', '").append(CONNECTED)
				.append("') AND e.session_id IS NOT NULL");
		if (byApp) {
			sql.append(" AND a.name IN (");
			for (int i = 0; i < applications.size(); i++) {
				sql.append(i == 0 ? "?" : ", ?");
			}
			sql.append(')');
		}

		Map<Long, Call> calls = new LinkedHashMap<>();
		try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
			ps.setTimestamp(1, Timestamp.valueOf(since.atOffset(ZoneOffset.UTC).toLocalDateTime()));
			if (byApp) {
				for (int i = 0; i < applications.size(); i++) {
					ps.setString(i + 2, applications.get(i));
				}
			}
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					long session = rs.getLong(1);
					Call call = calls.computeIfAbsent(session, s -> new Call());
					if (CONNECTED.equals(rs.getString(2))) {
						call.connected = true;
					} else {
						Timestamp created = rs.getTimestamp(3);
						call.at = (created == null) ? null : created.toLocalDateTime().toInstant(ZoneOffset.UTC);
						call.started = true;
						JsonNode payload = parse(rs.getString(4));
						call.source = text(payload, "source");
						call.dialed = CallRecord.userPart(text(payload, "requestUri"));
					}
				}
			}
		}

		List<CallRecord> out = new ArrayList<>(calls.size());
		for (Call call : calls.values()) {
			// A callConnected whose callStarted fell before the window: not this window's call.
			if (call.started) {
				out.add(new CallRecord(call.source, call.dialed, call.connected, call.at));
			}
		}
		return out;
	}

	private static JsonNode parse(String json) {
		if (json == null || json.isBlank()) {
			return null;
		}
		try {
			return MAPPER.readTree(json);
		} catch (Exception e) {
			return null;
		}
	}

	private static String text(JsonNode payload, String field) {
		JsonNode v = (payload == null) ? null : payload.get(field);
		return (v == null || v.isNull()) ? null : v.asText();
	}

	private static final class Call {
		boolean started;
		boolean connected;
		String source;
		String dialed;
		Instant at;
	}
}
