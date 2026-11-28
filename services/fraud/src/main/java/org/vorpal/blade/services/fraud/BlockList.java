package org.vorpal.blade.services.fraud;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/// Writes `blocked_sources`, the table Call Blocking's `blocked-sources.sql`
/// reads by the address a call came from.
///
/// Every engine runs Fraud Detection and reads the same calls, so every engine
/// finds the same source. The table's primary key decides which engine flagged
/// it: the insert succeeds on one and fails as a duplicate on the rest. Only a
/// call to [#flag] that returns true publishes the event, so one source is
/// announced once, with no leader election and no shared state between engines.
///
/// An entry that has expired is taken over by the next finding, and that counts
/// as flagged again. An entry still in force only has its expiry pushed out, so
/// a source that keeps probing stays blocked.
public final class BlockList {

	static final String MARKED_BY = "fraud";

	/// Record `finding`. True when this call put the source on the list (a new
	/// entry, or one that had expired); false when it was already listed.
	public boolean flag(Connection c, Finding finding, String treatment, int days, Instant now) throws SQLException {
		Timestamp at = utc(now);
		Timestamp expires = utc(now.plus(days, ChronoUnit.DAYS));
		String detail = finding.detail(256);
		try (PreparedStatement ps = c.prepareStatement("INSERT INTO blocked_sources"
				+ " (address, treatment, reason, detail, marked_by, marked_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
			ps.setString(1, finding.source);
			ps.setString(2, treatment);
			ps.setString(3, finding.reason);
			ps.setString(4, detail);
			ps.setString(5, MARKED_BY);
			ps.setTimestamp(6, at);
			ps.setTimestamp(7, expires);
			ps.executeUpdate();
			return true;
		} catch (SQLException e) {
			if (!duplicate(e)) {
				throw e;
			}
		}
		// Listed already. Take the entry over if it expired: the row lock lets
		// exactly one engine see it expired.
		try (PreparedStatement ps = c.prepareStatement("UPDATE blocked_sources SET treatment = ?, reason = ?,"
				+ " detail = ?, marked_by = ?, marked_at = ?, expires_at = ? WHERE address = ? AND expires_at <= ?")) {
			ps.setString(1, treatment);
			ps.setString(2, finding.reason);
			ps.setString(3, detail);
			ps.setString(4, MARKED_BY);
			ps.setTimestamp(5, at);
			ps.setTimestamp(6, expires);
			ps.setString(7, finding.source);
			ps.setTimestamp(8, at);
			if (ps.executeUpdate() > 0) {
				return true;
			}
		}
		// Still in force: keep it in force while the probing goes on.
		try (PreparedStatement ps = c.prepareStatement(
				"UPDATE blocked_sources SET expires_at = ? WHERE address = ? AND expires_at < ?")) {
			ps.setTimestamp(1, expires);
			ps.setString(2, finding.source);
			ps.setTimestamp(3, expires);
			ps.executeUpdate();
		}
		return false;
	}

	/// A primary-key violation: SQLState class 23 on every driver BLADE supports.
	static boolean duplicate(SQLException e) {
		for (SQLException x = e; x != null; x = x.getNextException()) {
			String state = x.getSQLState();
			if (state != null && state.startsWith("23")) {
				return true;
			}
		}
		return false;
	}

	/// The analytics tables keep UTC without a zone.
	static Timestamp utc(Instant instant) {
		return Timestamp.valueOf(instant.atOffset(ZoneOffset.UTC).toLocalDateTime());
	}
}
