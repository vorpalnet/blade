package org.vorpal.blade.applications.phone;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/// The ICE servers a browser is given with its token: the STUN server, and a TURN relay with a
/// credential that expires. A browser on a network that will not let two phones reach each other
/// directly (most cellular networks) needs the relay.
///
/// The credential is the TURN REST scheme coturn checks with `use-auth-secret`: the username is
/// `<expiry seconds>:<name>`, the password the base64 HMAC-SHA1 of that username under the secret
/// both sides share. The relay keeps no user list, and a credential stops working at its expiry.
final class TurnCredentials {

	/// How long a TURN credential lasts: long enough for a long call, since the browser keeps its
	/// allocation alive with the credential it started with.
	static final long LIFETIME_SECONDS = 12 * 3600;

	private TurnCredentials() {
	}

	/// The `iceServers` list for `name`, in the form RTCPeerConnection takes.
	static List<Map<String, Object>> iceServers(PhoneSettings settings, String name) {
		List<Map<String, Object>> servers = new ArrayList<>();
		if (settings.getStunServer() != null && !settings.getStunServer().isBlank()) {
			Map<String, Object> stun = new LinkedHashMap<>();
			stun.put("urls", settings.getStunServer());
			servers.add(stun);
		}
		String turn = settings.getTurnServer();
		String secret = settings.getTurnSecret();
		if (turn != null && !turn.isBlank() && secret != null && !secret.isBlank()) {
			String username = (System.currentTimeMillis() / 1000 + LIFETIME_SECONDS) + ":" + name;
			Map<String, Object> relay = new LinkedHashMap<>();
			relay.put("urls", turn);
			relay.put("username", username);
			relay.put("credential", sign(secret, username));
			servers.add(relay);
		}
		return servers;
	}

	static String sign(String secret, String username) {
		try {
			Mac mac = Mac.getInstance("HmacSHA1");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
			return Base64.getEncoder().encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
		} catch (java.security.GeneralSecurityException e) {
			throw new IllegalStateException("HmacSHA1 unavailable", e);
		}
	}
}
