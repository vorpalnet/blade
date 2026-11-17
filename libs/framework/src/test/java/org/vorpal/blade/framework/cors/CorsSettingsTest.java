package org.vorpal.blade.framework.cors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// blade-cors.json decides once it exists; it is re-read when it changes; a
/// broken file keeps the last good list; with no file the old properties apply.
class CorsSettingsTest {

	@TempDir
	Path dir;

	@AfterEach
	void clear() {
		CorsSettings.reset();
	}

	private Path file(String json) throws Exception {
		Path f = dir.resolve(CorsSettings.FILE_NAME);
		Files.write(f, json.getBytes(StandardCharsets.UTF_8));
		return f;
	}

	@Test
	void theFileDecidesAndIsNormalized() throws Exception {
		Path f = file("{\"allowedOrigins\":[\"https://Portal.example.com:443/\",\"not an origin\"],"
				+ "\"exposeHeaders\":[\"Location\"],\"maxAgeSeconds\":120}");
		CorsSettings.Active a = CorsSettings.read(f, null, "https://other.example.com", null);
		assertEquals(Set.of("https://portal.example.com"), a.origins, "the property is ignored once the file exists");
		assertEquals("Location", a.exposeHeaders);
		assertEquals(120, a.maxAgeSeconds);
		assertEquals(CorsSettings.FILE_NAME, a.source);
	}

	@Test
	void withNoFileThePropertiesApply() {
		CorsSettings.Active a = CorsSettings.read(dir.resolve("absent.json"), null, "https://portal.example.com", "Location");
		assertEquals(Set.of("https://portal.example.com"), a.origins);
		assertEquals("Location", a.exposeHeaders);
		assertTrue(CorsSettings.read(dir.resolve("absent.json"), null, null, null).off());
	}

	@Test
	void aBrokenFileKeepsTheLastGoodListAndAFirstReadAllowsNothing() throws Exception {
		Path f = file("{\"allowedOrigins\":[");
		assertTrue(CorsSettings.read(f, null, "https://portal.example.com", null).off());
		CorsSettings.Active good = CorsSettings.read(file("{\"allowedOrigins\":[\"https://portal.example.com\"]}"), null, null, null);
		assertSame(good, CorsSettings.read(file("{\"allowedOrigins\":["), good, null, null));
	}

	@Test
	void aChangedFileIsReadAgainAndAnUnchangedOneIsNot() throws Exception {
		Path f = file("{\"allowedOrigins\":[\"https://a.example.com\"]}");
		CorsSettings.Active first = CorsSettings.refresh(f, null);
		assertSame(first, CorsSettings.refresh(f, first), "same time and size: not read again");
		Files.write(f, "{\"allowedOrigins\":[\"https://b.example.com\"]}".getBytes(StandardCharsets.UTF_8));
		Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 5000));
		assertEquals(Set.of("https://b.example.com"), CorsSettings.refresh(f, first).origins);
	}

	@Test
	void theSeedCarriesThePropertiesOver() {
		System.setProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY, "https://portal.example.com, https://b.example.com");
		try {
			assertEquals(2, CorsSettings.seeded().getAllowedOrigins().size());
		} finally {
			System.clearProperty(CorsFilter.ALLOWED_ORIGINS_PROPERTY);
		}
		assertTrue(CorsSettings.seeded().getAllowedOrigins().isEmpty());
		assertNull(CorsSettings.read(dir.resolve("absent.json"), null, null, null).exposeHeaders);
	}
}
