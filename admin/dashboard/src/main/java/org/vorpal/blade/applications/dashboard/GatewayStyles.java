package org.vorpal.blade.applications.dashboard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Each gateway's registration style, as the domain's gateway settings name
/// it now (`register-digest`, `digest`, `ip-auth`), by gateway name.
///
/// A gateway publishes a trunk's state only when it changes, so Operations ›
/// Trunks shows the last state it published. A trunk moved to a style that
/// sends no REGISTER may never publish again. The rig, 2026-11-26:
/// flowroute-east-va registered at 14:03:24 UTC, and 26 s later the gateway
/// was redeployed with east-va set to `digest`. Nothing de-registered it, so
/// its last state on record stayed "registered", and the board went on
/// showing it up after the carrier dropped the binding. The style says
/// whether a trunk registers at all.
final class GatewayStyles {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private GatewayStyles() {
	}

	/// The styles in `file` (the domain's `gateway.json`); empty when it is
	/// missing or unreadable.
	static Map<String, String> read(Path file) {
		Map<String, String> out = new LinkedHashMap<>();
		try {
			if (!Files.isRegularFile(file)) {
				return out;
			}
			JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
			for (JsonNode g : root.path("gateways")) {
				String name = g.path("name").asText(null);
				if (name != null) {
					out.put(name, g.path("style").path("type").asText("none"));
				}
			}
		} catch (Exception unreadable) {
			// an unreadable file says nothing about the trunks
		}
		return out;
	}
}
