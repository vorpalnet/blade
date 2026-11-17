package org.vorpal.blade.framework.v3.net;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.vorpal.blade.framework.v3.jdbc.Dialect;

/// The network addresses the maps have seen that no configured site claims,
/// and where each one is: the analytics table `BLADE_NETWORK_ADDRESS`
/// (migration `005-network-address`).
///
/// The dashboard's sites ([NetworkSite]) are typed by hand and always claim
/// first. Everything else a map meets, a call's origin, a hop in a trace, a
/// balancer endpoint, is recorded here by [#seen], located later by the
/// dashboard (a geo-IP file for a public address, the site of the server that
/// saw it for a private one) and read back by [#located], so a map can place
/// it without anyone editing the sites.
///
/// Plain JDBC that all three databases take. A row is written by an update
/// and, when that touched nothing, an insert; two servers inserting the same
/// address at once leaves one row, and the loser's duplicate key is ignored.
/// Times are UTC.
public final class NetworkAddresses {

	/// The table.
	public static final String TABLE = "BLADE_NETWORK_ADDRESS";

	/// What [Location#from] says for an address looked up and not found, so it
	/// is not looked up again on every pass.
	public static final String NOT_FOUND = "none";

	private static final int MAX_ADDRESS = 255;
	private static final int CHUNK = 100;
	private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
	private static final String[] PRIVATE_V4 = { "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8",
			"169.254.0.0/16", "100.64.0.0/10", "0.0.0.0/8" };

	private NetworkAddresses() {
	}

	/// One address seen: what named it (`origin`, `hop`, `endpoint`,
	/// `remote`), the server that saw it, and when (epoch ms), when known. A
	/// sighting with a time counts only when it is newer than the last one
	/// recorded, so reading the same call twice counts it once; one without a
	/// time (a balancer endpoint, pinged all day) only makes sure the address
	/// has a row.
	public static final class Seen {
		public final String address;
		public final String as;
		public final String by;
		public final Long at;

		public Seen(String address, String as, String by) {
			this(address, as, by, null);
		}

		public Seen(String address, String as, String by, Long at) {
			this.address = normal(address);
			this.as = as;
			this.by = by;
			this.at = at;
		}
	}

	/// Where an address is, and whose it is. `from` names the source of the
	/// place: the geo-IP file and its edition (`db-ip 2026-11`), or the site
	/// whose location a private address took (`site Ashburn`). `asNumber` and
	/// `asName` are the network that owns the address (its autonomous system,
	/// from the ASN file); `hostName` is its reverse DNS name. The `seen`
	/// fields are read back, never written through [#locate].
	public static final class Location {
		public String city;
		public String region;
		public String country;
		public Double lat;
		public Double lon;
		public String from;
		public Long asNumber;
		public String asName;
		public String hostName;
		public Long firstSeen;
		public Long lastSeen;
		public Long seenCount;

		public boolean placed() {
			return lat != null && lon != null;
		}
	}

	/// A row still to be located.
	public static final class Unlocated {
		public final String address;
		public final String seenBy;

		Unlocated(String address, String seenBy) {
			this.address = address;
			this.seenBy = seenBy;
		}
	}

	/// The form an address is kept in: trimmed, lower case, without IPv6
	/// brackets; null for nothing or a value too long to be an address.
	public static String normal(String address) {
		if (address == null) {
			return null;
		}
		String a = address.trim().toLowerCase(Locale.ROOT);
		if (a.startsWith("[") && a.endsWith("]")) {
			a = a.substring(1, a.length() - 1);
		}
		return a.isEmpty() || a.length() > MAX_ADDRESS ? null : a;
	}

	/// Whether an address literal is one no geo-IP file can place: private
	/// (RFC 1918), shared (100.64/10), loopback, link-local, or an IPv6 unique
	/// local or link-local address. A host name is not a literal, so false.
	public static boolean isPrivate(String address) {
		String a = normal(address);
		if (a == null) {
			return false;
		}
		if (IPV4.matcher(a).matches()) {
			for (String block : PRIVATE_V4) {
				if (SiteAddresses.inCidr(a, block)) {
					return true;
				}
			}
			return false;
		}
		if (a.indexOf(':') < 0 || !a.matches("^[0-9a-f:.%a-z]+$")) {
			return false;
		}
		try {
			// a literal with a colon is parsed, never looked up
			InetAddress ip = InetAddress.getByName(a);
			byte[] b = ip.getAddress();
			return ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isSiteLocalAddress()
					|| (b.length == 16 && (b[0] & 0xFE) == 0xFC);
		} catch (Exception e) {
			return false;
		}
	}

	/// Record addresses seen: a new address gets a row; a known one, seen
	/// later than its `LAST_SEEN`, gets that time and one more to its count,
	/// and seen earlier than its `FIRST_SEEN` (an older call read now), that
	/// time. A sighting already counted changes nothing.
	public static void seen(DataSource ds, Collection<Seen> seen) throws SQLException {
		Map<String, Seen> unique = new LinkedHashMap<>();
		for (Seen s : seen) {
			if (s.address == null) {
				continue;
			}
			Seen had = unique.get(s.address);
			if (had == null || (s.at != null && (had.at == null || s.at > had.at))) {
				unique.put(s.address, s);
			}
		}
		if (unique.isEmpty()) {
			return;
		}
		long now = System.currentTimeMillis();
		Calendar utc = utc();
		try (Connection c = ds.getConnection();
				PreparedStatement get = c.prepareStatement("SELECT FIRST_SEEN, LAST_SEEN FROM " + TABLE + " WHERE ADDRESS = ?");
				PreparedStatement later = c.prepareStatement("UPDATE " + TABLE
						+ " SET LAST_SEEN = ?, SEEN_COUNT = SEEN_COUNT + 1 WHERE ADDRESS = ? AND LAST_SEEN < ?");
				PreparedStatement earlier = c.prepareStatement("UPDATE " + TABLE
						+ " SET FIRST_SEEN = ? WHERE ADDRESS = ? AND FIRST_SEEN > ?");
				PreparedStatement in = c.prepareStatement("INSERT INTO " + TABLE
						+ " (ADDRESS, SEEN_AS, SEEN_BY, FIRST_SEEN, LAST_SEEN, SEEN_COUNT) VALUES (?, ?, ?, ?, ?, 1)")) {
			for (Seen s : unique.values()) {
				Timestamp first = null, last = null;
				get.setString(1, s.address);
				try (ResultSet rs = get.executeQuery()) {
					if (rs.next()) {
						first = rs.getTimestamp(1, utc);
						last = rs.getTimestamp(2, utc);
					}
				}
				if (last != null) {
					if (s.at == null) {
						continue;
					}
					Timestamp at = new Timestamp(s.at);
					if (s.at > last.getTime()) {
						later.setTimestamp(1, at, utc);
						later.setString(2, s.address);
						later.setTimestamp(3, at, utc);
						later.executeUpdate();
					} else if (first != null && s.at < first.getTime()) {
						earlier.setTimestamp(1, at, utc);
						earlier.setString(2, s.address);
						earlier.setTimestamp(3, at, utc);
						earlier.executeUpdate();
					}
					continue;
				}
				Timestamp at = new Timestamp(s.at == null ? now : s.at);
				in.setString(1, s.address);
				in.setString(2, cut(s.as, 16));
				in.setString(3, cut(s.by, 64));
				in.setTimestamp(4, at, utc);
				in.setTimestamp(5, at, utc);
				try {
					in.executeUpdate();
				} catch (SQLException e) {
					if (!duplicate(e)) {
						throw e;
					}
				}
			}
		}
	}

	/// The placed locations of those of `addresses` that have one.
	public static Map<String, Location> located(DataSource ds, Collection<String> addresses) throws SQLException {
		Set<String> wanted = new LinkedHashSet<>();
		for (String a : addresses) {
			String n = normal(a);
			if (n != null) {
				wanted.add(n);
			}
		}
		Map<String, Location> out = new LinkedHashMap<>();
		if (wanted.isEmpty()) {
			return out;
		}
		List<String> all = new ArrayList<>(wanted);
		try (Connection c = ds.getConnection()) {
			for (int i = 0; i < all.size(); i += CHUNK) {
				List<String> part = all.subList(i, Math.min(all.size(), i + CHUNK));
				StringBuilder sql = new StringBuilder("SELECT ADDRESS, CITY, REGION, COUNTRY, LAT, LON, LOCATED_FROM, "
						+ "AS_NUMBER, AS_NAME, HOST_NAME, FIRST_SEEN, LAST_SEEN, SEEN_COUNT FROM ")
						.append(TABLE).append(" WHERE LAT IS NOT NULL AND LON IS NOT NULL AND ADDRESS IN (");
				for (int k = 0; k < part.size(); k++) {
					sql.append(k == 0 ? "?" : ", ?");
				}
				sql.append(')');
				try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
					for (int k = 0; k < part.size(); k++) {
						ps.setString(k + 1, part.get(k));
					}
					try (ResultSet rs = ps.executeQuery()) {
						while (rs.next()) {
							Location l = new Location();
							l.city = rs.getString(2);
							l.region = rs.getString(3);
							l.country = rs.getString(4);
							l.lat = number(rs.getBigDecimal(5));
							l.lon = number(rs.getBigDecimal(6));
							l.from = rs.getString(7);
							long as = rs.getLong(8);
							l.asNumber = rs.wasNull() ? null : as;
							l.asName = rs.getString(9);
							l.hostName = rs.getString(10);
							Timestamp first = rs.getTimestamp(11, utc()), last = rs.getTimestamp(12, utc());
							l.firstSeen = first == null ? null : first.getTime();
							l.lastSeen = last == null ? null : last.getTime();
							l.seenCount = rs.getLong(13);
							out.put(rs.getString(1), l);
						}
					}
				}
			}
		}
		return out;
	}

	/// Up to `limit` rows not yet located, most recently seen first.
	public static List<Unlocated> unlocated(DataSource ds, int limit) throws SQLException {
		List<Unlocated> out = new ArrayList<>();
		try (Connection c = ds.getConnection()) {
			String sql = "SELECT ADDRESS, SEEN_BY FROM " + TABLE + " WHERE LOCATED_AT IS NULL ORDER BY LAST_SEEN DESC"
					+ Dialect.of(c).firstRows(String.valueOf(Math.max(1, limit)));
			try (PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					out.add(new Unlocated(rs.getString(1), rs.getString(2)));
				}
			}
		}
		return out;
	}

	/// Write where an address is; null for looked up and not found
	/// ([#NOT_FOUND]).
	public static void locate(DataSource ds, String address, Location where) throws SQLException {
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE + " SET CITY = ?, REGION = ?, COUNTRY = ?, "
						+ "LAT = ?, LON = ?, LOCATED_FROM = ?, LOCATED_AT = ?, AS_NUMBER = ?, AS_NAME = ?, HOST_NAME = ? "
						+ "WHERE ADDRESS = ?")) {
			Location l = where == null ? new Location() : where;
			ps.setString(1, cut(l.city, 128));
			ps.setString(2, cut(l.region, 128));
			ps.setString(3, l.country == null || l.country.length() != 2 ? null : l.country.toUpperCase(Locale.ROOT));
			ps.setBigDecimal(4, l.placed() ? BigDecimal.valueOf(l.lat).setScale(6, java.math.RoundingMode.HALF_UP) : null);
			ps.setBigDecimal(5, l.placed() ? BigDecimal.valueOf(l.lon).setScale(6, java.math.RoundingMode.HALF_UP) : null);
			ps.setString(6, cut(where == null ? NOT_FOUND : l.from, 64));
			ps.setTimestamp(7, new Timestamp(System.currentTimeMillis()), utc());
			if (l.asNumber == null) {
				ps.setNull(8, java.sql.Types.BIGINT);
			} else {
				ps.setLong(8, l.asNumber);
			}
			ps.setString(9, cut(l.asName, 128));
			ps.setString(10, cut(l.hostName, 255));
			ps.setString(11, normal(address));
			ps.executeUpdate();
		}
	}

	private static Double number(BigDecimal d) {
		return d == null ? null : d.doubleValue();
	}

	private static String cut(String s, int max) {
		return s == null ? null : s.length() > max ? s.substring(0, max) : s;
	}

	private static Calendar utc() {
		return Calendar.getInstance(TimeZone.getTimeZone("UTC"));
	}

	/// A unique-key violation, by SQLSTATE class 23 or the vendor codes for it
	/// (Oracle ORA-00001, MySQL 1062, SQL Server 2627 and 2601).
	private static boolean duplicate(SQLException e) {
		String state = e.getSQLState();
		int code = e.getErrorCode();
		return (state != null && state.startsWith("23")) || code == 1 || code == 1062 || code == 2627 || code == 2601;
	}
}
