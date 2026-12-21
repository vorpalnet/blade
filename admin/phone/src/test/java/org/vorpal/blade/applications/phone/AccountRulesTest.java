package org.vorpal.blade.applications.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AccountRulesTest {

	@Test
	void aPasswordMatchesOnlyItsOwnHash() {
		String stored = Passwords.hash("correct horse battery");
		assertTrue(stored.startsWith("pbkdf2-sha256$" + Passwords.ITERATIONS + "$"));
		assertTrue(Passwords.matches("correct horse battery", stored));
		assertFalse(Passwords.matches("correct horse batterY", stored));
		assertFalse(Passwords.matches(null, stored));
		assertFalse(Passwords.matches("anything", "not-a-hash"));
	}

	@Test
	void theSamePasswordHashesDifferentlyEachTime() {
		assertNotEquals(Passwords.hash("same password!"), Passwords.hash("same password!"));
	}

	@Test
	void aHashMadeWithLessWorkIsStale() {
		String stored = Passwords.hash("correct horse battery");
		assertFalse(Passwords.stale(stored));
		String older = stored.replace("$" + Passwords.ITERATIONS + "$", "$1000$");
		assertTrue(Passwords.stale(older));
		assertFalse(Passwords.matches("correct horse battery", older), "the count is part of the hash");
	}

	@Test
	void shortPasswordsAreRefused() {
		assertNotNull(Passwords.weakness("short"));
		assertNotNull(Passwords.weakness(null));
		assertNull(Passwords.weakness("ten chars!"));
	}

	@Test
	void secretsAreRandomAndOnlyTheirDigestIsKept() {
		String a = Secrets.random();
		assertEquals(43, a.length());
		assertNotEquals(a, Secrets.random());
		assertEquals(64, Secrets.digest(a).length());
		assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Secrets.digest("abc"));
	}

	@Test
	void namesTheAppRouterSendsToAnApplicationAreReserved() {
		AccountSettings cfg = new AccountSettings();
		for (String taken : new String[] { "room1", "meet-sales", "player", "admin", "Administrator", "911", "+14155550100",
				"voicemail", "record-me" }) {
			assertTrue(AccountResource.reserved(cfg, taken), taken);
		}
		for (String free : new String[] { "jeff", "kelly", "guest-a", "jeff.test" }) {
			assertFalse(AccountResource.reserved(cfg, free), free);
		}
	}

	@Test
	void namesAndAddressesHaveAShape() {
		assertTrue(AccountResource.HANDLE.matcher("jeff").matches());
		assertFalse(AccountResource.HANDLE.matcher("j").matches());
		assertFalse(AccountResource.HANDLE.matcher("Jeff").matches());
		assertFalse(AccountResource.HANDLE.matcher("jeff smith").matches());
		assertTrue(AccountResource.EMAIL.matcher("jeff@vorpal.net").matches());
		assertFalse(AccountResource.EMAIL.matcher("jeff@vorpal").matches());
		assertFalse(AccountResource.EMAIL.matcher("jeff vorpal.net").matches());
	}

	@Test
	void oneAddressGetsALimitedNumberOfTries() {
		String address = "203.0.113." + System.nanoTime() % 200;
		for (int i = 0; i < Throttle.LIMIT; i++) {
			assertTrue(Throttle.allow(address, Throttle.LIMIT));
		}
		assertFalse(Throttle.allow(address, Throttle.LIMIT));
		assertTrue(Throttle.allow(address + "1", Throttle.LIMIT), "another address is counted on its own");
	}

	@Test
	void aLimitOfZeroAllowsEveryTry() {
		String address = "198.51.100." + System.nanoTime() % 200;
		for (int i = 0; i < Throttle.LIMIT * 3; i++) {
			assertTrue(Throttle.allow(address, 0));
		}
	}
}
