package org.vorpal.blade.services.player;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/// Holds the demo console's JSR-309 features to what the console says about them. It shows each file
/// to a customer as standard JSR-309 code that runs on any compliant media server, so a feature may
/// import nothing beyond the JDK, the JSR-309 and SIP Servlet APIs and the BLADE framework, and may
/// name no media server.
public class FeatureTest {

	private static final String[] FILES = { "Feature", "PlayPrompt", "CollectDigits", "RecordVoice" };

	private static final String[] ALLOWED = { "java.", "javax.media.mscontrol.", "javax.servlet.",
			"org.vorpal.blade.framework." };

	private static String source(String name) throws IOException {
		return new String(Files.readAllBytes(Paths.get("src/main/java/org/vorpal/blade/services/player/" + name + ".java")),
				StandardCharsets.UTF_8);
	}

	@Test
	public void importsOnlyStandardApisAndTheFramework() throws IOException {
		for (String file : FILES) {
			Matcher m = Pattern.compile("(?m)^import\\s+(?:static\\s+)?([\\w.]+)").matcher(source(file));
			while (m.find()) {
				String imported = m.group(1);
				boolean allowed = false;
				for (String prefix : ALLOWED) {
					allowed |= imported.startsWith(prefix);
				}
				assertTrue(file + " must stay vendor-neutral, but imports " + imported, allowed);
			}
		}
	}

	@Test
	public void namesNoMediaServer() throws IOException {
		for (String file : FILES) {
			String text = source(file).toLowerCase();
			for (String vendor : new String[] { "gryphon", "kurento" }) {
				assertFalse(file + " names " + vendor, text.contains(vendor));
			}
		}
	}
}
