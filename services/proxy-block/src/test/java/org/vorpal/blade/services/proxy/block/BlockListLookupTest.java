package org.vorpal.blade.services.proxy.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.vorpal.blade.framework.v3.block.BlockEntry;
import org.vorpal.blade.framework.v3.block.BlockList;

/// Runs the shipped `block-list.sql` against HSQLDB in each database's syntax
/// mode, with the tables written through [BlockList], as the API and the
/// agent console write them.
class BlockListLookupTest {

	private static int databases;
	private static final Pattern VAR = Pattern.compile("\\$\\{(\\w+)\\}");
	private final Instant now = Instant.now();

	private Connection open(String mode) throws Exception {
		Connection c = DriverManager.getConnection("jdbc:hsqldb:mem:lookup" + (++databases) + mode, "sa", "");
		try (Statement s = c.createStatement()) {
			s.execute("SET TIME ZONE INTERVAL '0:00' HOUR TO MINUTE");
			s.execute("CREATE TABLE spam_numbers (tn VARCHAR(15) NOT NULL PRIMARY KEY,"
					+ " treatment VARCHAR(16) DEFAULT 'tarpit' NOT NULL, reason VARCHAR(64), marked_by VARCHAR(64),"
					+ " marked TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, expires TIMESTAMP)");
			s.execute("CREATE TABLE blocked_sources (address VARCHAR(45) NOT NULL PRIMARY KEY,"
					+ " treatment VARCHAR(16) DEFAULT 'decline' NOT NULL, reason VARCHAR(64), detail VARCHAR(256),"
					+ " marked_by VARCHAR(64), marked TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,"
					+ " expires TIMESTAMP)");
			s.execute("CREATE TABLE allowed_numbers (tn VARCHAR(15) NOT NULL PRIMARY KEY, reason VARCHAR(64),"
					+ " marked_by VARCHAR(64), marked TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,"
					+ " expires TIMESTAMP)");
		}
		return c;
	}

	/// The first row's listed and treatment, as the jdbc connector reads it; null for no row.
	static String lookup(Connection c, String ani, String source) throws Exception {
		String template;
		try (InputStream in = BlockListLookupTest.class.getResourceAsStream("/_templates/block-list.sql")) {
			template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		String body = template.replaceAll("(?m)^--.*$", "");
		List<String> order = new ArrayList<>();
		Matcher m = VAR.matcher(body);
		while (m.find()) {
			order.add(m.group(1));
		}
		try (PreparedStatement ps = c.prepareStatement(VAR.matcher(body).replaceAll("?"))) {
			for (int i = 0; i < order.size(); i++) {
				ps.setString(i + 1, order.get(i).equals("ani") ? ani : source);
			}
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? rs.getString(1) + " " + rs.getString(2) : null;
			}
		}
	}

	private BlockEntry entry(String key, String treatment, Instant expires) {
		return new BlockEntry(key, treatment, "test", null, "test", now, expires);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", ";sql.syntax_ora=true", ";sql.syntax_mys=true", ";sql.syntax_mss=true" })
	void firstListWins(String mode) throws Exception {
		try (Connection c = open(mode)) {
			BlockList allowed = new BlockList(BlockList.Kind.ALLOW);
			BlockList numbers = new BlockList(BlockList.Kind.NUMBER);
			BlockList sources = new BlockList(BlockList.Kind.SOURCE);
			Instant later = now.plus(1, ChronoUnit.DAYS);

			assertNull(lookup(c, "2025550150", "203.0.113.7"));

			sources.put(c, entry("203.0.113.7", "decline", later));
			assertEquals("block decline", lookup(c, "2025550150", "203.0.113.7"));

			numbers.put(c, entry("2025550150", "tarpit", null));
			assertEquals("block tarpit", lookup(c, "2025550150", "203.0.113.7"));

			allowed.put(c, entry("2025550150", null, later));
			assertEquals("allow null", lookup(c, "2025550150", "203.0.113.7"));

			// An expired allow entry no longer shields the number.
			allowed.put(c, entry("2025550150", null, now.minus(1, ChronoUnit.DAYS)));
			assertEquals("block tarpit", lookup(c, "2025550150", "203.0.113.7"));

			// No caller number (a non-NANP caller): only the address can match.
			assertEquals("block decline", lookup(c, null, "203.0.113.7"));
		}
	}
}
