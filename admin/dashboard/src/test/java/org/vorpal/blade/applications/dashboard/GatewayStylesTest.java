package org.vorpal.blade.applications.dashboard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// The style each gateway's settings name now, which says whether its trunk
/// registers at all.
class GatewayStylesTest {

	/// The rig's gateway.json since 2026-11-26 14:23 UTC: both trunks
	/// `digest`, so neither registers, whatever its last published state.
	@Test
	void eachGatewaysStyleByName(@TempDir Path dir) throws Exception {
		Path f = dir.resolve("gateway.json");
		Files.writeString(f, "{\"gateways\":["
				+ "{\"name\":\"flowroute-east-va\",\"style\":{\"type\":\"digest\",\"userId\":\"x\"}},"
				+ "{\"name\":\"flowroute-west-or\",\"style\":{\"type\":\"register-digest\"}},"
				+ "{\"name\":\"bare\"}]}");
		Map<String, String> s = GatewayStyles.read(f);
		assertEquals("digest", s.get("flowroute-east-va"));
		assertEquals("register-digest", s.get("flowroute-west-or"));
		assertEquals("none", s.get("bare"));
	}

	@Test
	void aMissingOrBrokenFileSaysNothing(@TempDir Path dir) throws Exception {
		assertTrue(GatewayStyles.read(dir.resolve("gateway.json")).isEmpty());
		Path f = dir.resolve("broken.json");
		Files.writeString(f, "{not json");
		assertTrue(GatewayStyles.read(f).isEmpty());
	}
}
