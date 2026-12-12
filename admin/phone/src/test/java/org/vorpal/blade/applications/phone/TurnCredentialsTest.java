package org.vorpal.blade.applications.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/// The TURN credential must be the one coturn computes with `use-auth-secret`, or the relay refuses
/// every browser. The expected value was computed independently: base64(HMAC-SHA1(secret, username)).
class TurnCredentialsTest {

	@Test
	void signsTheWayCoturnChecks() {
		assertEquals("DdsFimPKcliZH/9hkUa7MMAq4pw=", TurnCredentials.sign("north-star", "1797000000:jeff"));
	}

	@Test
	void offersTheRelayOnlyWithASecret() {
		PhoneSettings settings = new PhoneSettings();
		settings.setTurnServer("turn:203.0.113.10:3478?transport=udp");
		assertEquals(1, TurnCredentials.iceServers(settings, "jeff").size());

		settings.setTurnSecret("north-star");
		List<Map<String, Object>> servers = TurnCredentials.iceServers(settings, "jeff");
		assertEquals(2, servers.size());
		Map<String, Object> relay = servers.get(1);
		String username = (String) relay.get("username");
		assertTrue(username.endsWith(":jeff"));
		long expiry = Long.parseLong(username.substring(0, username.indexOf(':')));
		assertTrue(expiry > System.currentTimeMillis() / 1000 + 11 * 3600);
		assertEquals(TurnCredentials.sign("north-star", username), relay.get("credential"));
	}
}
