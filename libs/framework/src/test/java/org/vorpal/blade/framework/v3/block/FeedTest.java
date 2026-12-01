package org.vorpal.blade.framework.v3.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeedTest {

	private static KeyPair vorpal;
	private static KeyPair stranger;
	private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");

	@BeforeAll
	static void keys() throws Exception {
		vorpal = FeedPack.newKeyPair();
		stranger = FeedPack.newKeyPair();
	}

	private static List<PublicKey> trusted() {
		return Collections.singletonList(vorpal.getPublic());
	}

	static String pack(String name, long version, String expires, String... entries) {
		return "{\"name\":\"" + name + "\",\"version\":" + version + ",\"issued\":\"2026-11-29T00:00:00Z\""
				+ (expires != null ? ",\"expires\":\"" + expires + "\"" : "") + ",\"entries\":["
				+ String.join(",", entries) + "]}";
	}

	static String entry(String kind, String value, String category, int confidence) {
		return "{\"kind\":\"" + kind + "\",\"value\":\"" + value + "\",\"category\":\"" + category
				+ "\",\"confidence\":" + confidence + "}";
	}

	private static String signed(String pack) throws Exception {
		return FeedPack.sign(pack, vorpal.getPrivate(), vorpal.getPublic());
	}

	private static FeedIndex index(String... entries) throws Exception {
		return FeedIndex.build(Collections.singletonList(FeedPack.open(signed(pack("t", 1, null, entries)), trusted())), NOW);
	}

	// ----- the signed file -----

	@Test
	void aSignedPackOpens() throws Exception {
		FeedPack p = FeedPack.open(signed(pack("scanners", 42, null, entry("address", "198.51.100.7", "scanner", 90))),
				trusted());
		assertEquals("scanners", p.name);
		assertEquals(42, p.version);
		assertEquals(FeedPack.keyId(vorpal.getPublic()), p.signedBy);
		assertEquals(1, p.entries.size());
	}

	@Test
	void aChangedPackIsRefused() throws Exception {
		String file = signed(pack("scanners", 1, null, entry("address", "198.51.100.7", "scanner", 90)));
		String tampered = file.replace("198.51.100.7", "198.51.100.8");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> FeedPack.open(tampered, trusted()));
		assertEquals("bad signature", e.getMessage());
	}

	@Test
	void anUntrustedKeyIsRefused() throws Exception {
		String file = FeedPack.sign(pack("x", 1, null), stranger.getPrivate(), stranger.getPublic());
		assertTrue(assertThrows(IllegalArgumentException.class, () -> FeedPack.open(file, trusted())).getMessage()
				.startsWith("signed by a key this site does not trust"));
	}

	@Test
	void aSignatureMovedToAnotherKeyIdIsRefused() throws Exception {
		String file = FeedPack.sign(pack("x", 1, null), stranger.getPrivate(), vorpal.getPublic());
		assertEquals("bad signature",
				assertThrows(IllegalArgumentException.class, () -> FeedPack.open(file, trusted())).getMessage());
	}

	@Test
	void oneBadEntryRefusesThePack() {
		assertThrows(IllegalArgumentException.class,
				() -> signed(pack("x", 1, null, entry("address", "scanner.example.com", "scanner", 90))));
		assertThrows(IllegalArgumentException.class,
				() -> signed(pack("x", 1, null, entry("caller", "1202", "robocall", 101))));
		assertThrows(IllegalArgumentException.class, () -> FeedPack.open("{\"format\":1}", trusted()));
	}

	// ----- matching -----

	@Test
	void addressesMatchExactlyOrByTheNarrowestRange() throws Exception {
		FeedIndex i = index(entry("address", "198.51.100.0/24", "hosting", 40),
				entry("address", "198.51.100.128/25", "scanner", 70), entry("address", "198.51.100.7", "scanner", 95),
				entry("address", "2001:DB8::/32", "scanner", 80));
		assertEquals(95, i.address("198.51.100.7").entry.confidence);
		assertEquals(70, i.address("198.51.100.200").entry.confidence);
		assertEquals(40, i.address("198.51.100.9").entry.confidence);
		assertNull(i.address("198.51.101.9"));
		assertEquals(80, i.address("[2001:db8:0:0:0:0:0:1]").entry.confidence);
		assertNull(i.address("2001:db9::1"));
		assertNull(i.address("scanner.example.com"), "a name is never looked up");
	}

	@Test
	void numbersMatchByTheLongestPrefix() throws Exception {
		FeedIndex i = index(entry("dialed", "972", "monitor-country", 30), entry("dialed", "+972 50 555 0100", "monitor", 95),
				entry("caller", "1202555", "robocall", 60));
		assertEquals("monitor", i.dialed("011972505550100").entry.category);
		assertEquals("monitor", i.dialed("+972505550100").entry.category);
		assertEquals("monitor-country", i.dialed("00972505550199").entry.category);
		assertEquals("robocall", i.caller("2025550150").entry.category, "ten digits are NANP");
		assertNull(i.caller("8165550100"));
		assertNull(i.caller("sip:2025550150@example.com"));
	}

	@Test
	void numbersReachE164() {
		assertEquals("12025550150", FeedIndex.number("(202) 555-0150"));
		assertEquals("12025550150", FeedIndex.number("+1 202 555 0150"));
		assertEquals("442038076919", FeedIndex.number("011442038076919"));
		assertEquals("442038076919", FeedIndex.number("00442038076919"));
		assertNull(FeedIndex.number("anonymous"));
	}

	@Test
	void userAgentsMatchAsTextWithoutCase() throws Exception {
		FeedIndex i = index(entry("userAgent", "friendly-scanner", "scanner", 99), entry("userAgent", "sipvicious", "scanner", 90));
		assertEquals(99, i.userAgent("Friendly-Scanner").entry.confidence);
		assertEquals(90, i.userAgent("SIPVicious 0.3.4").entry.confidence);
		assertNull(i.userAgent("PolycomVVX"));
	}

	@Test
	void theMostConfidentKindWins() throws Exception {
		FeedIndex i = index(entry("address", "198.51.100.7", "hosting", 50), entry("caller", "1202555", "robocall", 60));
		FeedMatch m = i.match("198.51.100.7", "2025550150", null, null);
		assertEquals("robocall", m.entry.category);
		assertEquals("t", m.pack);
		assertNull(i.match(null, null, null, null));
	}

	@Test
	void theMoreConfidentOfTwoPacksIsKept() throws Exception {
		FeedPack a = FeedPack.open(signed(pack("a", 1, null, entry("address", "198.51.100.7", "scanner", 50))), trusted());
		FeedPack b = FeedPack.open(signed(pack("b", 1, null, entry("address", "198.51.100.7", "scanner", 80))), trusted());
		assertEquals("b", FeedIndex.build(Arrays.asList(a, b), NOW).address("198.51.100.7").pack);
		assertEquals("b", FeedIndex.build(Arrays.asList(b, a), NOW).address("198.51.100.7").pack);
	}

	@Test
	void expiredEntriesAndPacksAreLeftOut() throws Exception {
		String soon = "{\"kind\":\"address\",\"value\":\"198.51.100.8\",\"category\":\"scanner\",\"confidence\":90,"
				+ "\"expires\":\"2026-12-01T00:00:00Z\"}";
		String gone = "{\"kind\":\"address\",\"value\":\"198.51.100.9\",\"category\":\"scanner\",\"confidence\":90,"
				+ "\"expires\":\"2026-11-01T00:00:00Z\"}";
		FeedIndex i = index(entry("address", "198.51.100.7", "scanner", 90), soon, gone);
		assertEquals(2, i.size());
		assertNull(i.address("198.51.100.9"));
		assertEquals(Instant.parse("2026-12-01T00:00:00Z"), i.validUntil());

		FeedPack stale = FeedPack.open(signed(pack("old", 1, "2026-11-15T00:00:00Z",
				entry("address", "198.51.100.7", "scanner", 90))), trusted());
		assertEquals(0, FeedIndex.build(Collections.singletonList(stale), NOW).size());
	}

	// ----- the folder -----

	@Test
	void aFolderLoadsWhatVerifiesAndReportsTheRest(@TempDir Path dir) throws Exception {
		write(dir, "scanners.json", signed(pack("scanners", 1, null, entry("address", "198.51.100.7", "scanner", 90))));
		write(dir, "scanners-new.json", signed(pack("scanners", 2, null, entry("address", "198.51.100.8", "scanner", 90))));
		write(dir, "forged.json", FeedPack.sign(pack("forged", 1, null), stranger.getPrivate(), stranger.getPublic()));
		write(dir, "notes.txt", "not a pack");
		Feeds feeds = new Feeds(dir, trusted());

		FeedIndex i = feeds.index();
		assertNull(i.address("198.51.100.7"), "version 1 is superseded");
		FeedMatch m = i.address("198.51.100.8");
		assertNotNull(m);
		feeds.hit(m);

		List<Feeds.Status> status = feeds.status();
		assertEquals(3, status.size());
		assertTrue(status.get(0).error.startsWith("signed by a key"));
		assertEquals("scanners-new.json", status.get(1).file);
		assertNull(status.get(1).error);
		assertEquals(1, status.get(1).hits);
		assertEquals("superseded by version 2", status.get(2).error);
	}

	@Test
	void installRefusesAnOlderVersion(@TempDir Path dir) throws Exception {
		String v2 = signed(pack("scanners", 2, null, entry("address", "198.51.100.7", "scanner", 90)));
		String v1 = signed(pack("scanners", 1, null, entry("address", "198.51.100.7", "scanner", 90)));
		assertEquals("scanners version 2 installed, 1 entries", FeedTool.install(v2, dir, trusted()));
		assertEquals("scanners version 2 already in place; offered 1", FeedTool.install(v1, dir, trusted()));
		assertThrows(IllegalArgumentException.class, () -> FeedTool.install(v2.replace("198.51", "198.52"), dir, trusted()));
		assertEquals(1, Files.list(dir).count());
	}

	private static void write(Path dir, String name, String text) throws Exception {
		Files.write(dir.resolve(name), text.getBytes(StandardCharsets.UTF_8));
	}
}
