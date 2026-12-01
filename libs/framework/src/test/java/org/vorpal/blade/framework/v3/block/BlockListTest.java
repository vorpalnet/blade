package org.vorpal.blade.framework.v3.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BlockListTest {

	private static int databases;
	private Connection c;
	private final Instant now = Instant.parse("2026-11-30T12:00:00Z");
	private final BlockList numbers = new BlockList(BlockList.Kind.NUMBER);
	private final BlockList sources = new BlockList(BlockList.Kind.SOURCE);

	@BeforeEach
	void open() throws Exception {
		c = DriverManager.getConnection("jdbc:hsqldb:mem:block" + (++databases), "sa", "");
		try (Statement s = c.createStatement()) {
			// The schema's tables, as the schema scripts create them.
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
	}

	@AfterEach
	void close() throws Exception {
		c.close();
	}

	private BlockEntry number(String tn, String treatment, String by, Instant at, int days) {
		return new BlockEntry(tn, treatment, "test", null, by, at, at.plus(days, ChronoUnit.DAYS));
	}

	private BlockEntry source(String address, Instant at, int days) {
		return new BlockEntry(address, "decline", "fraud:dial-plan-probe", "102 prefixes", "fraud", at,
				at.plus(days, ChronoUnit.DAYS));
	}

	@Test
	void numbersAreFiledAsTheLookupBindsThem() {
		assertEquals("2025550150", numbers.key("+1 (202) 555-0150"));
		assertEquals("2025550150", numbers.key("12025550150"));
		assertEquals("2025550150", numbers.key("202-555-0150"));
		assertEquals("442038076919", numbers.key("+44 20 3807 6919"));
		assertNull(numbers.key("sip:2025550150@example.com"));
		assertNull(numbers.key("1234567890123456"));
		assertNull(numbers.key(""));
	}

	@Test
	void addressesMustBeLiterals() {
		assertEquals("203.0.113.7", sources.key(" 203.0.113.7 "));
		assertEquals("2001:db8::1", sources.key("[2001:DB8::1]"));
		assertNull(sources.key("evil.example.com"));
		assertNull(sources.key("203.0.113.7; DROP TABLE x"));
	}

	@Test
	void putThenGetRoundTrips() throws Exception {
		numbers.put(c, number("2025550150", "review", "ops", now, 30));
		BlockEntry e = numbers.get(c, "2025550150");
		assertEquals("review", e.treatment);
		assertEquals("ops", e.markedBy);
		assertEquals(now, e.markedAt);
		assertEquals(now.plus(30, ChronoUnit.DAYS), e.expiresAt);
		assertNull(e.detail);
		assertTrue(e.inForce(now));
	}

	@Test
	void putOverwritesAnEarlierEntry() throws Exception {
		numbers.put(c, number("2025550150", "decline", "agent1", now, 30));
		numbers.put(c, number("2025550150", "tarpit", "agent2", now.plusSeconds(60), 7));
		BlockEntry e = numbers.get(c, "2025550150");
		assertEquals("tarpit", e.treatment);
		assertEquals("agent2", e.markedBy);
		assertEquals(now.plusSeconds(60).plus(7, ChronoUnit.DAYS), e.expiresAt);
	}

	@Test
	void noTreatmentTakesTheTablesDefault() throws Exception {
		numbers.put(c, number("2025550150", null, "ops", now, 1));
		sources.put(c, new BlockEntry("203.0.113.7", "", null, null, "ops", now, now.plusSeconds(60)));
		assertEquals("tarpit", numbers.get(c, "2025550150").treatment);
		assertEquals("decline", sources.get(c, "203.0.113.7").treatment);
	}

	@Test
	void removeReportsWhetherThereWasAnEntry() throws Exception {
		numbers.put(c, number("2025550150", "decline", "ops", now, 1));
		assertTrue(numbers.remove(c, "2025550150"));
		assertFalse(numbers.remove(c, "2025550150"));
		assertNull(numbers.get(c, "2025550150"));
	}

	@Test
	void listIsNewestFirstAndCanSkipExpired() throws Exception {
		numbers.put(c, number("2025550001", "decline", "ops", now.minus(10, ChronoUnit.DAYS), 1)); // expired
		numbers.put(c, number("2025550002", "decline", "ops", now.minusSeconds(120), 1));
		numbers.put(c, number("2025550003", "decline", "ops", now.minusSeconds(60), 1));
		List<BlockEntry> all = numbers.list(c, false, 10, now);
		assertEquals(3, all.size());
		assertEquals("2025550003", all.get(0).key);
		List<BlockEntry> inForce = numbers.list(c, true, 10, now);
		assertEquals(2, inForce.size());
		assertEquals(1, numbers.list(c, false, 1, now).size());
	}

	@Test
	void sourcesKeepTheirDetail() throws Exception {
		sources.put(c, source("203.0.113.7", now, 7));
		assertEquals("102 prefixes", sources.get(c, "203.0.113.7").detail);
	}

	@Test
	void flagIsTrueOnlyForTheEngineThatListedIt() throws Exception {
		assertTrue(sources.flag(c, source("203.0.113.7", now, 7)));
		// The same finding on a second engine: listed already.
		assertFalse(sources.flag(c, source("203.0.113.7", now, 7)));
	}

	@Test
	void flagExtendsButNeverShortensAnEntryInForce() throws Exception {
		sources.flag(c, source("203.0.113.7", now, 7));
		assertFalse(sources.flag(c, source("203.0.113.7", now.plusSeconds(3600), 7)));
		assertEquals(now.plusSeconds(3600).plus(7, ChronoUnit.DAYS), sources.get(c, "203.0.113.7").expiresAt);
		assertFalse(sources.flag(c, source("203.0.113.7", now, 1)));
		assertEquals(now.plusSeconds(3600).plus(7, ChronoUnit.DAYS), sources.get(c, "203.0.113.7").expiresAt);
	}

	@Test
	void flagTakesOverAnExpiredEntry() throws Exception {
		sources.flag(c, source("203.0.113.7", now, 1));
		Instant later = now.plus(2, ChronoUnit.DAYS);
		assertTrue(sources.flag(c, source("203.0.113.7", later, 7)));
		BlockEntry e = sources.get(c, "203.0.113.7");
		assertEquals(later, e.markedAt);
		assertEquals(later.plus(7, ChronoUnit.DAYS), e.expiresAt);
	}

	@Test
	void longTextIsCutToTheColumn() throws Exception {
		String reason = "x".repeat(100);
		numbers.put(c, new BlockEntry("2025550150", "decline", reason, null, "ops", now, now.plusSeconds(60)));
		assertEquals(64, numbers.get(c, "2025550150").reason.length());
	}

	@Test
	void aRenamedTableIsUsed() throws Exception {
		try (Statement s = c.createStatement()) {
			s.execute("CREATE TABLE my_spam (tn VARCHAR(15) NOT NULL PRIMARY KEY, treatment VARCHAR(16) NOT NULL,"
					+ " reason VARCHAR(64), marked_by VARCHAR(64), marked TIMESTAMP NOT NULL,"
					+ " expires TIMESTAMP NOT NULL)");
		}
		BlockList renamed = new BlockList(BlockList.Kind.NUMBER, "my_spam");
		renamed.put(c, number("2025550150", "decline", "ops", now, 1));
		assertEquals("decline", renamed.get(c, "2025550150").treatment);
		assertNull(numbers.get(c, "2025550150"));
	}

	private final BlockList allowed = new BlockList(BlockList.Kind.ALLOW);

	@Test
	void anAllowedNumberHasNoTreatment() throws Exception {
		assertEquals("8165550100", allowed.key("+1 816 555 0100"));
		allowed.put(c, new BlockEntry("8165550100", "decline", "customer", null, "crm", now, null));
		BlockEntry e = allowed.get(c, "8165550100");
		assertNull(e.treatment);
		assertEquals("customer", e.reason);
		assertNull(e.expiresAt);
		assertTrue(e.inForce(now.plus(3650, ChronoUnit.DAYS)));
		assertEquals(1, allowed.list(c, true, 10, now).size());
		assertTrue(allowed.remove(c, "8165550100"));
	}

	@Test
	void aPermanentEntryNeverExpires() throws Exception {
		numbers.put(c, new BlockEntry("2025550150", "decline", "ops", null, "ops", now, null));
		assertNull(numbers.get(c, "2025550150").expiresAt);
		assertEquals(1, numbers.list(c, true, 10, now.plus(3650, ChronoUnit.DAYS)).size());
	}

	@Test
	void flagLeavesAPermanentEntryPermanent() throws Exception {
		sources.put(c, new BlockEntry("203.0.113.7", "decline", "ops", null, "ops", now, null));
		assertFalse(sources.flag(c, source("203.0.113.7", now.plus(400, ChronoUnit.DAYS), 7)));
		BlockEntry e = sources.get(c, "203.0.113.7");
		assertNull(e.expiresAt);
		assertEquals("ops", e.markedBy);
	}

	@Test
	void flagCanMakeAnEntryPermanent() throws Exception {
		sources.flag(c, source("203.0.113.7", now, 7));
		assertFalse(sources.flag(c, new BlockEntry("203.0.113.7", "decline", "r", null, "fraud", now, null)));
		assertNull(sources.get(c, "203.0.113.7").expiresAt);
	}
}
