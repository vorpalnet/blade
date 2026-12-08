package org.vorpal.blade.framework.v3.media.retention;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;

import org.vorpal.blade.framework.v3.jdbc.DomainDataSource;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/// What a [RetentionPolicy] would delete today, read from the call catalog and the
/// legal holds. It deletes nothing.
///
/// `RetentionReport --policy <file.json> (--domain <dir> | --url <url> --user <user>) [--list]`
///
/// One row per tenant: conversations, how many are due, how many a hold keeps, and the
/// oldest. `--list` also prints each due conversation, the input a deletion would take.
/// The catalog is a cache of the archive, so this covers the conversations the catalog
/// has indexed; the archive may hold older ones it never saw.
public final class RetentionReport {

	/// One tenant's totals.
	public static final class Totals {
		public long conversations;
		public long due;
		public long keptByHold;
		public Instant oldest;

		void add(Instant epoch, boolean isDue, boolean kept) {
			conversations++;
			if (isDue) {
				due++;
			}
			if (kept) {
				keptByHold++;
			}
			if (epoch != null && (oldest == null || epoch.isBefore(oldest))) {
				oldest = epoch;
			}
		}
	}

	private RetentionReport() {
	}

	public static void main(String[] args) {
		String policyFile = null, domain = null, url = null, user = null;
		boolean list = false;
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
			case "--policy":
				policyFile = args[++i];
				break;
			case "--domain":
				domain = args[++i];
				break;
			case "--url":
				url = args[++i];
				break;
			case "--user":
				user = args[++i];
				break;
			case "--list":
				list = true;
				break;
			default:
				System.err.println("unknown argument: " + args[i]);
				System.exit(1);
			}
		}
		try {
			if (policyFile == null) {
				throw new IllegalArgumentException("--policy is required");
			}
			RetentionPolicy policy = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
					.readValue(Files.readAllBytes(Paths.get(policyFile)), RetentionPolicy.class);
			String password = System.getenv("BLADE_DB_PASSWORD");
			if (domain != null) {
				DomainDataSource ds = DomainDataSource.find(Paths.get(domain), "jdbc/BladeAnalytics");
				if (ds == null) {
					System.out.println("No jdbc/BladeAnalytics data source in " + domain + ".");
					System.exit(2);
				}
				url = ds.url;
				user = ds.user;
				password = ds.password(Paths.get(domain));
			}
			DomainDataSource.loadDrivers();
			try (Connection c = DriverManager.getConnection(url, user, password)) {
				Map<String, Totals> totals = run(c, policy, Instant.now(), list);
				System.out.printf("%-24s %8s %8s %8s  %s%n", "tenant", "days", "calls", "due", "held  oldest");
				for (Map.Entry<String, Totals> e : totals.entrySet()) {
					Totals t = e.getValue();
					String tenant = e.getKey().isEmpty() ? "(none)" : e.getKey();
					int days = policy.daysFor(e.getKey().isEmpty() ? null : e.getKey());
					System.out.printf("%-24s %8s %8d %8d %5d  %s%n", tenant, days == 0 ? "forever" : days,
							t.conversations, t.due, t.keptByHold, t.oldest);
				}
				System.out.println("Nothing was deleted.");
			}
		} catch (Exception e) {
			System.err.println("retention report failed: " + e);
			System.exit(1);
		}
	}

	/// The totals by tenant (the empty string for none); with `list`, each due
	/// conversation is printed as it is found.
	public static Map<String, Totals> run(Connection c, RetentionPolicy policy, Instant now, boolean list)
			throws SQLException {
		Set<String> held = new HashSet<>();
		try (PreparedStatement s = c.prepareStatement(
				"SELECT DISTINCT CONVERSATION FROM BLADE_HOLD WHERE RELEASED IS NULL");
				ResultSet rs = s.executeQuery()) {
			while (rs.next()) {
				held.add(rs.getString(1));
			}
		}
		Map<String, Totals> totals = new TreeMap<>();
		Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
		try (PreparedStatement s = c.prepareStatement("SELECT c.CONVERSATION, c.EPOCH_UTC, a.VALUE "
				+ "FROM BLADE_CONVERSATION c LEFT JOIN BLADE_CONVERSATION_ATTR a "
				+ "ON a.CONVERSATION = c.CONVERSATION AND a.NAME = ?")) {
			s.setString(1, policy.getAttribute());
			try (ResultSet rs = s.executeQuery()) {
				while (rs.next()) {
					String conversation = rs.getString(1);
					Timestamp t = rs.getTimestamp(2, utc);
					Instant epoch = (t == null) ? null : t.toInstant();
					String tenant = rs.getString(3);
					boolean isHeld = held.contains(conversation);
					boolean due = policy.due(epoch, tenant, isHeld, now);
					totals.computeIfAbsent(tenant == null ? "" : tenant, k -> new Totals()).add(epoch, due,
							policy.keptByHold(epoch, tenant, isHeld, now));
					if (list && due) {
						System.out.println("due " + conversation + " " + epoch + " " + (tenant == null ? "" : tenant));
					}
				}
			}
		}
		return totals;
	}
}
