package org.vorpal.blade.framework.v3.block;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.vorpal.blade.framework.v3.jdbc.Dialect;

/// The block list Call Blocking enforces, and the one place that writes it.
///
/// Three tables in the analytics schema, all created by `upgrade.sh`: blocked
/// caller numbers in `spam_numbers` (migration `004-block-list`), blocked
/// source addresses in `blocked_sources` (`008-blocked-sources`), and numbers
/// never to block in `allowed_numbers` (`009-allowed-numbers`). Call Blocking's
/// `block-list.sql` reads all three in one query, allowed numbers first.
///
/// A block has a treatment; an allowed number has none. An entry with no
/// expiry lasts until it is removed (`010-block-list-columns`). Numbers and
/// addresses are rotated, so the agent console and Fraud Detection always set
/// one: a block that never ended would land on whoever is handed them next.
///
/// Its writers are the agent console (an agent marks a number), Fraud
/// Detection (a source probed the dial plan) and Call Blocking's REST API (any
/// other system). They pass their own connection, so each keeps its own data
/// source and transaction; nothing here holds state between calls.
///
/// Times are kept in UTC without a zone, as every analytics table is.
public final class BlockList {

	/// What a [BlockList] holds: the table, and the column that keys it.
	public enum Kind {
		NUMBER("spam_numbers", "tn", false, "tarpit"),
		SOURCE("blocked_sources", "address", true, "decline"),
		/// Numbers never blocked. No treatment: an entry's [BlockEntry#treatment] is null.
		ALLOW("allowed_numbers", "tn", false, null);

		final String table;
		final String keyColumn;
		final boolean hasDetail;
		/// The treatment an entry gets when its writer names none, the table's own
		/// default; null for [#ALLOW], which has no treatment.
		public final String defaultTreatment;

		Kind(String table, String keyColumn, boolean hasDetail, String defaultTreatment) {
			this.table = table;
			this.keyColumn = keyColumn;
			this.hasDetail = hasDetail;
			this.defaultTreatment = defaultTreatment;
		}

		boolean hasTreatment() {
			return defaultTreatment != null;
		}

		/// True for the lists keyed by a phone number.
		public boolean byNumber() {
			return this != SOURCE;
		}
	}

	/// What Call Blocking does with a listed caller: `review` forwards to a
	/// voicemail box a person listens to, `tarpit` rings forever, `decline`
	/// answers 603.
	public static final List<String> TREATMENTS = Collections
			.unmodifiableList(Arrays.asList("review", "tarpit", "decline"));

	/// The widths of the tables' text columns. A longer value is cut, not refused.
	static final int REASON = 64, DETAIL = 256, MARKED_BY = 64;

	private static final Pattern DIGITS = Pattern.compile("\\d{1,15}");
	private static final Pattern ADDRESS = Pattern.compile("[0-9a-f:.]{2,45}");

	public final Kind kind;
	private final String table;

	public BlockList(Kind kind) {
		this(kind, null);
	}

	/// A list kept in a table other than the schema's, for a deployment that
	/// renamed it. Null or blank means the schema's own name.
	public BlockList(Kind kind, String table) {
		this.kind = kind;
		this.table = (table == null || table.isBlank()) ? kind.table : table;
	}

	/// The key this list files `raw` under, or null when it is not one.
	///
	/// A number keeps its digits only. An eleven-digit number starting with 1
	/// drops the 1, so `+1 (202) 555-0150` is filed as `2025550150`: the form
	/// Call Blocking's `ani` selector gives a North American caller, which is
	/// the form its lookup binds. An address must be an IPv4 or IPv6 literal,
	/// kept in lower case; a host name is refused, never resolved.
	public String key(String raw) {
		if (raw == null) {
			return null;
		}
		String s = raw.trim();
		if (kind.byNumber()) {
			String digits = s.replaceAll("[\\s().+-]", "");
			if (digits.length() == 11 && digits.charAt(0) == '1') {
				digits = digits.substring(1);
			}
			return DIGITS.matcher(digits).matches() ? digits : null;
		}
		s = s.toLowerCase(Locale.ROOT);
		if (s.startsWith("[") && s.endsWith("]")) {
			s = s.substring(1, s.length() - 1);
		}
		return ADDRESS.matcher(s).matches() && (s.indexOf('.') >= 0 || s.indexOf(':') >= 0) ? s : null;
	}

	/// The entry for `key`, expired or not, or null when there is none.
	public BlockEntry get(Connection c, String key) throws SQLException {
		try (PreparedStatement ps = c.prepareStatement(select() + " WHERE " + kind.keyColumn + " = ?")) {
			ps.setString(1, key);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? entry(rs) : null;
			}
		}
	}

	/// Entries newest first, at most `limit` of them. With `inForceOnly`, only
	/// those still in force at `now`: unexpired, or with no expiry.
	public List<BlockEntry> list(Connection c, boolean inForceOnly, int limit, Instant now) throws SQLException {
		String sql = select() + (inForceOnly ? " WHERE (expires IS NULL OR expires > ?)" : "") + " ORDER BY marked DESC"
				+ Dialect.of(c).firstRows("?");
		List<BlockEntry> out = new ArrayList<>();
		try (PreparedStatement ps = c.prepareStatement(sql)) {
			int i = 1;
			if (inForceOnly) {
				ps.setTimestamp(i++, utc(now));
			}
			ps.setInt(i, Math.max(1, limit));
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					out.add(entry(rs));
				}
			}
		}
		return out;
	}

	/// Write `entry` over whatever was filed under its key: the newer
	/// treatment, reason and expiry win. A second agent blocking the same
	/// caller restarts the block rather than bouncing off the primary key.
	public void put(Connection c, BlockEntry entry) throws SQLException {
		if (update(c, entry, false)) {
			return;
		}
		try {
			insert(c, entry);
		} catch (SQLException e) {
			// Another writer inserted it between the update and the insert.
			if (!duplicate(e) || !update(c, entry, false)) {
				throw e;
			}
		}
	}

	/// Take `key` off the list. True when there was an entry to remove.
	public boolean remove(Connection c, String key) throws SQLException {
		try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + table + " WHERE " + kind.keyColumn + " = ?")) {
			ps.setString(1, key);
			return ps.executeUpdate() > 0;
		}
	}

	/// Record a finding that every engine makes at once, such as Fraud
	/// Detection's. True when this call put the key on the list: a new entry,
	/// or one that had expired. False when it was listed already; its expiry is
	/// then pushed out to the entry's, never pulled in, and a permanent entry
	/// stays permanent.
	///
	/// The primary key decides which engine flags it: the insert succeeds on one
	/// and fails as a duplicate on the rest, so only one engine sees true and
	/// announces it, with no leader election. Taking over an expired entry is
	/// guarded by its expiry in the WHERE clause, and the row lock lets exactly
	/// one engine see it expired.
	public boolean flag(Connection c, BlockEntry entry) throws SQLException {
		try {
			insert(c, entry);
			return true;
		} catch (SQLException e) {
			if (!duplicate(e)) {
				throw e;
			}
		}
		if (update(c, entry, true)) {
			return true;
		}
		String extend = (entry.expiresAt == null)
				? "UPDATE " + table + " SET expires = NULL WHERE " + kind.keyColumn + " = ? AND expires IS NOT NULL"
				: "UPDATE " + table + " SET expires = ? WHERE " + kind.keyColumn + " = ? AND expires < ?";
		try (PreparedStatement ps = c.prepareStatement(extend)) {
			if (entry.expiresAt == null) {
				ps.setString(1, entry.key);
			} else {
				ps.setTimestamp(1, utc(entry.expiresAt));
				ps.setString(2, entry.key);
				ps.setTimestamp(3, utc(entry.expiresAt));
			}
			ps.executeUpdate();
		}
		return false;
	}

	private String select() {
		return "SELECT " + kind.keyColumn + ", " + (kind.hasTreatment() ? "treatment" : "NULL AS treatment")
				+ ", reason, " + (kind.hasDetail ? "detail" : "NULL AS detail")
				+ ", marked_by, marked, expires FROM " + table;
	}

	private BlockEntry entry(ResultSet rs) throws SQLException {
		return new BlockEntry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
				instant(rs.getTimestamp(6)), instant(rs.getTimestamp(7)));
	}

	private void insert(Connection c, BlockEntry e) throws SQLException {
		String columns = kind.keyColumn + (kind.hasTreatment() ? ", treatment" : "") + ", reason, "
				+ (kind.hasDetail ? "detail, " : "") + "marked_by, marked, expires";
		int count = 5 + (kind.hasTreatment() ? 1 : 0) + (kind.hasDetail ? 1 : 0);
		String marks = String.join(", ", Collections.nCopies(count, "?"));
		try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + " (" + columns + ") VALUES (" + marks + ")")) {
			int i = 1;
			ps.setString(i++, e.key);
			if (kind.hasTreatment()) {
				ps.setString(i++, treatment(e));
			}
			ps.setString(i++, cut(e.reason, REASON));
			if (kind.hasDetail) {
				ps.setString(i++, cut(e.detail, DETAIL));
			}
			ps.setString(i++, cut(e.markedBy, MARKED_BY));
			ps.setTimestamp(i++, utc(e.markedAt));
			ps.setTimestamp(i, utc(e.expiresAt));
			ps.executeUpdate();
		}
	}

	/// Overwrite the entry for `e.key`; with `onlyIfExpired`, only one whose
	/// expiry has passed by `e.markedAt` (a permanent entry never has).
	private boolean update(Connection c, BlockEntry e, boolean onlyIfExpired) throws SQLException {
		String sql = "UPDATE " + table + " SET " + (kind.hasTreatment() ? "treatment = ?, " : "") + "reason = ?, "
				+ (kind.hasDetail ? "detail = ?, " : "")
				+ "marked_by = ?, marked = ?, expires = ? WHERE " + kind.keyColumn + " = ?"
				+ (onlyIfExpired ? " AND expires <= ?" : "");
		try (PreparedStatement ps = c.prepareStatement(sql)) {
			int i = 1;
			if (kind.hasTreatment()) {
				ps.setString(i++, treatment(e));
			}
			ps.setString(i++, cut(e.reason, REASON));
			if (kind.hasDetail) {
				ps.setString(i++, cut(e.detail, DETAIL));
			}
			ps.setString(i++, cut(e.markedBy, MARKED_BY));
			ps.setTimestamp(i++, utc(e.markedAt));
			ps.setTimestamp(i++, utc(e.expiresAt));
			ps.setString(i++, e.key);
			if (onlyIfExpired) {
				ps.setTimestamp(i, utc(e.markedAt));
			}
			return ps.executeUpdate() > 0;
		}
	}

	private String treatment(BlockEntry e) {
		return (e.treatment == null || e.treatment.isBlank()) ? kind.defaultTreatment : e.treatment;
	}

	private static String cut(String s, int max) {
		return (s == null || s.length() <= max) ? s : s.substring(0, max);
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

	/// Null stays null: an entry with no expiry.
	static Timestamp utc(Instant instant) {
		return instant == null ? null : Timestamp.valueOf(instant.atOffset(ZoneOffset.UTC).toLocalDateTime());
	}

	static Instant instant(Timestamp t) {
		return t == null ? null : t.toLocalDateTime().toInstant(ZoneOffset.UTC);
	}
}
