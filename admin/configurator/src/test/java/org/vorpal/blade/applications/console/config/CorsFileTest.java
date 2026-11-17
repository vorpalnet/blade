package org.vorpal.blade.applications.console.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashSet;

import org.junit.jupiter.api.Test;

/// The default blade-cors.json carries over the origins a server's start
/// arguments name, so an engine-only property is not lost.
class CorsFileTest {

	@Test
	void startArgumentsNameTheirOrigins() {
		assertEquals(new LinkedHashSet<>(Arrays.asList("https://admin.example.com", "https://b.example.com:8443")),
				CorsFile.originsIn("-Xmx2g -Dblade.cors.allowedOrigins=https://admin.example.com,https://b.example.com:8443 -da"));
		assertEquals(new LinkedHashSet<>(Arrays.asList("https://admin.example.com")),
				CorsFile.originsIn("-Dblade.cors.allowedOrigins=\"https://admin.example.com\""));
		assertTrue(CorsFile.originsIn("-Xmx2g -Dblade.cors.exposeHeaders=Location").isEmpty());
		assertTrue(CorsFile.originsIn(null).isEmpty());
		assertTrue(CorsFile.is("blade-cors") && !CorsFile.is("tpcc"));
	}
}
