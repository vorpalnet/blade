package org.vorpal.blade.services.proxy.registrar.v3;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import org.vorpal.blade.framework.v3.configuration.SettingsManager;
import org.vorpal.blade.framework.v3.push.WebPush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// Wakes an account's sleeping devices: one Web Push per push binding, sent off the SIP thread.
///
/// A push binding's handle (`pn-prid`) is the device's push subscription as its browser gave it,
/// the JSON `{endpoint, keys: {p256dh, auth}}`, base64url-encoded so it fits in a URI parameter.
/// The message tells the device's service worker who is calling and which call it is, so the
/// notification can name the caller and a second push (`missed`) can replace it.
final class Wake {

	private static final ObjectMapper JSON = new ObjectMapper();

	/// The sender, rebuilt when the keys in the configuration change.
	private static volatile WebPush sender;
	private static volatile String senderKeys;

	private Wake() {
	}

	/// Whether waking is configured: a key pair to sign with.
	static boolean configured(Settings settings) {
		return settings.getVapidPublicKey() != null && !settings.getVapidPublicKey().isBlank()
				&& settings.getVapidPrivateKey() != null && !settings.getVapidPrivateKey().isBlank();
	}

	/// Ring every device: "`from` is calling" for the call `id`. The push service may hold the
	/// message `ttlSeconds` for a phone that is offline, about as long as the caller waits.
	/// `address` is the caller's `user@host`, so the woken app can answer exactly that call.
	static void ring(Settings settings, List<String> handles, String from, String address, String id, int ttlSeconds) {
		send(settings, handles, message("call", from, address, id), ttlSeconds);
	}

	/// Replace the ringing notification: the call `id` from `from` ended unanswered.
	static void missed(Settings settings, List<String> handles, String from, String address, String id) {
		send(settings, handles, message("missed", from, address, id), 3600);
	}

	private static String message(String type, String from, String address, String id) {
		ObjectNode m = JSON.createObjectNode().put("type", type).put("from", from).put("addr", address).put("id", id);
		return m.toString();
	}

	private static void send(Settings settings, List<String> handles, String payload, int ttlSeconds) {
		WebPush push;
		try {
			push = sender(settings);
		} catch (Exception e) {
			SettingsManager.getSipLogger().severe("proxy-registrar: the Web Push keys are not usable: " + e);
			return;
		}
		for (String handle : handles) {
			try {
				JsonNode sub = JSON.readTree(new String(Base64.getUrlDecoder().decode(handle), StandardCharsets.UTF_8));
				String endpoint = sub.path("endpoint").asText();
				String host = java.net.URI.create(endpoint).getHost();
				push.send(endpoint, sub.path("keys").path("p256dh").asText(), sub.path("keys").path("auth").asText(),
						payload, ttlSeconds).whenComplete((status, failure) -> {
							if (failure != null) {
								SettingsManager.getSipLogger().warning("proxy-registrar: push to " + host + " failed: " + failure);
							} else if (status == 404 || status == 410) {
								// The browser dropped this subscription; the binding ages out on its own.
								SettingsManager.getSipLogger().info("proxy-registrar: push to " + host + " -> " + status
										+ " (subscription gone)");
							} else {
								SettingsManager.getSipLogger().info("proxy-registrar: push to " + host + " -> " + status);
							}
						});
			} catch (Exception e) {
				SettingsManager.getSipLogger().warning("proxy-registrar: unusable push binding: " + e);
			}
		}
	}

	private static WebPush sender(Settings settings) throws Exception {
		String keys = settings.getVapidPublicKey() + "/" + settings.getVapidPrivateKey() + "/" + settings.getVapidSubject();
		if (sender == null || !keys.equals(senderKeys)) {
			String subject = (settings.getVapidSubject() == null || settings.getVapidSubject().isBlank())
					? "mailto:postmaster@localhost" : settings.getVapidSubject();
			sender = new WebPush(settings.getVapidPublicKey(), settings.getVapidPrivateKey(), subject);
			senderKeys = keys;
		}
		return sender;
	}
}
