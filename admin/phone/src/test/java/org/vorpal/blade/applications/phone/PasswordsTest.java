package org.vorpal.blade.applications.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PasswordsTest {

	/// RFC 2617 section 3.5: user Mufasa, realm testrealm@host.com, password "Circle Of Life".
	@Test
	void md5Ha1MatchesTheRfcExample() {
		assertEquals("939e7578ed9e3c518a452acee763bce9",
				Passwords.ha1("MD5", "Mufasa", "testrealm@host.com", "Circle Of Life"));
	}

	@Test
	void everyHashComesFromTheOnePassword() {
		Passwords.Hashes h = Passwords.hashes("kelly", "example.com", "correct horse battery");
		assertTrue(Passwords.matches("correct horse battery", h.pbkdf2()));
		assertEquals(Passwords.ha1("MD5", "kelly", "example.com", "correct horse battery"), h.sipHa1Md5());
		assertEquals(64, h.sipHa1Sha256().length());
		assertTrue(h.sipHa1Sha256().matches("[0-9a-f]{64}"), h.sipHa1Sha256());
	}
}
