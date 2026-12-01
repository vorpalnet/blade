package org.vorpal.blade.services.proxy.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.vorpal.blade.framework.v3.block.BlockEntry;
import org.vorpal.blade.framework.v3.block.BlockList;

/// The shipped `block-list.sql` and [BlockList] against a real analytics
/// database built by `SchemaUpgrade`: Oracle, MySQL or SQL Server. Skipped
/// unless `BLADE_BLOCKLIST_URL` is set; the user is `BLADE_BLOCKLIST_USER` and
/// the password `BLADE_DB_PASSWORD`. The driver goes on the test classpath with
/// `-Dmaven.test.additionalClasspath`. It writes entries under documentation
/// numbers and addresses and removes them again.
@EnabledIfEnvironmentVariable(named = "BLADE_BLOCKLIST_URL", matches = ".+")
class BlockListOnDatabaseTest {

	private static final String NUMBER = "2025550199";
	private static final String ADDRESS = "203.0.113.199";

	private Connection open() throws Exception {
		return DriverManager.getConnection(System.getenv("BLADE_BLOCKLIST_URL"), System.getenv("BLADE_BLOCKLIST_USER"),
				System.getenv("BLADE_DB_PASSWORD"));
	}

	@Test
	void listsAndLookupAgree() throws Exception {
		BlockList allowed = new BlockList(BlockList.Kind.ALLOW);
		BlockList numbers = new BlockList(BlockList.Kind.NUMBER);
		BlockList sources = new BlockList(BlockList.Kind.SOURCE);
		Instant now = Instant.now();
		try (Connection c = open()) {
			allowed.remove(c, NUMBER);
			numbers.remove(c, NUMBER);
			sources.remove(c, ADDRESS);
			try {
				assertNull(BlockListLookupTest.lookup(c, NUMBER, ADDRESS));

				assertTrue(sources.flag(c, new BlockEntry(ADDRESS, "decline", "test", "detail", "test", now,
						now.plus(1, ChronoUnit.DAYS))));
				assertFalse(sources.flag(c, new BlockEntry(ADDRESS, "decline", "test", "detail", "test", now,
						now.plus(2, ChronoUnit.DAYS))));
				assertEquals("detail", sources.get(c, ADDRESS).detail);
				assertEquals(listed("block", "decline"), BlockListLookupTest.lookup(c, NUMBER, ADDRESS));

				numbers.put(c, new BlockEntry(NUMBER, "tarpit", "test", null, "test", now, null));
				assertNull(numbers.get(c, NUMBER).expiresAt);
				assertEquals(listed("block", "tarpit"), BlockListLookupTest.lookup(c, NUMBER, ADDRESS));
				assertTrue(numbers.list(c, true, 1000, now.plus(3650, ChronoUnit.DAYS)).stream()
						.anyMatch(e -> e.key.equals(NUMBER)));

				allowed.put(c, new BlockEntry(NUMBER, null, "test", null, "test", now, now.plus(1, ChronoUnit.DAYS)));
				assertEquals(listed("allow", null), BlockListLookupTest.lookup(c, NUMBER, ADDRESS));
				assertNull(allowed.get(c, NUMBER).treatment);

				allowed.put(c, new BlockEntry(NUMBER, null, "test", null, "test", now, now.minus(1, ChronoUnit.DAYS)));
				assertEquals(listed("block", "tarpit"), BlockListLookupTest.lookup(c, NUMBER, ADDRESS));
			} finally {
				allowed.remove(c, NUMBER);
				numbers.remove(c, NUMBER);
				sources.remove(c, ADDRESS);
			}
		}
	}

	/// The lookup's first row as [BlockListLookupTest#lookup] prints it.
	private static String listed(String listed, String treatment) {
		return listed + " " + treatment;
	}
}
