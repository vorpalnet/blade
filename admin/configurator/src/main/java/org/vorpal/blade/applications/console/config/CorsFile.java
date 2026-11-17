package org.vorpal.blade.applications.console.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.vorpal.blade.framework.cors.CorsSettings;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// The domain-wide CORS file, `blade-cors.json` ([CorsSettings]), which the
/// Configurator owns because no one application does.
///
/// **On start** ([#ensure]) the Configurator writes its schema
/// (`_schemas/blade-cors.jschema`, generated from [CorsSettings], so the
/// Configurator lists it and draws its form like any application's) and its
/// sample, and creates the file itself when the domain has none. The new file
/// carries over every origin `-Dblade.cors.allowedOrigins` names, on the
/// AdminServer and in any server's or server template's start arguments
/// ([#startArgumentOrigins]), so a domain that relied on the property keeps
/// its origins once the file decides; with none, it allows no origin. It is
/// then pending, shown on every Configurator page, until Publish copies it to
/// the servers. An existing file is never touched.
///
/// **On a save** the auto-publish watcher, or Publish with it off, copies the
/// file to every server ([TemplatePush#pushDomainFile]); each application
/// reads its server's copy within a second.
final class CorsFile {

	private static final Logger logger = Logger.getLogger(CorsFile.class.getName());
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private CorsFile() {
	}

	/// The admin's `config/custom/vorpal/`.
	static Path dir() {
		return TemplatePush.base().getParent();
	}

	/// The admin's `blade-cors.json`.
	static Path file() {
		return dir().resolve(CorsSettings.FILE_NAME);
	}

	/// True when `app` is the CORS file's name, not an application's.
	static boolean is(String app) {
		return CorsSettings.NAME.equals(app);
	}

	/// Schema and sample always (they follow this build), the file when missing.
	/// Never throws: a domain without them still runs, with the properties.
	static void ensure() {
		try {
			JsonNode schema = org.vorpal.blade.framework.v2.config.SettingsManager.generateSchemaNode(CorsSettings.class,
					MAPPER);
			write(dir().resolve("_schemas").resolve(CorsSettings.NAME + ".jschema"),
					MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(schema));
			CorsSettings seed = CorsSettings.seeded(startArgumentOrigins());
			String seeded = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(seed);
			write(dir().resolve("_samples").resolve(CorsSettings.FILE_NAME + ".SAMPLE"),
					MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(new CorsSettings()));
			if (!Files.exists(file())) {
				write(file(), seeded);
				logger.info("created " + file() + (seed.getAllowedOrigins().isEmpty() ? " (no origins allowed)"
						: " with the origins -Dblade.cors.allowedOrigins named: " + seed.getAllowedOrigins()));
				ValidationAPI.watcherMissed(CorsSettings.NAME);   // pending until Publish copies it to the servers
			}
		} catch (Exception e) {
			logger.log(Level.WARNING, "blade-cors.json, its schema or its sample could not be written", e);
		}
	}

	/// The origins `-Dblade.cors.allowedOrigins` names in any server's or server
	/// template's start arguments, read from the domain's configuration; empty
	/// when it cannot be read.
	static java.util.Set<String> startArgumentOrigins() {
		java.util.Set<String> out = new java.util.LinkedHashSet<>();
		try {
			javax.management.MBeanServer mbs = org.vorpal.blade.framework.v2.config.ConfigPublisher.domainRuntimeMBeanServer();
			for (javax.management.ObjectName n : mbs.queryNames(new javax.management.ObjectName("com.bea:Type=ServerStart,*"), null)) {
				Object args = mbs.getAttribute(n, "Arguments");
				out.addAll(originsIn(args == null ? null : args.toString()));
			}
		} catch (Exception e) {
			logger.log(Level.FINE, "server start arguments not read for CORS origins", e);
		}
		return out;
	}

	/// The origins in a start-arguments line's `-Dblade.cors.allowedOrigins=`.
	static java.util.Set<String> originsIn(String arguments) {
		java.util.Set<String> out = new java.util.LinkedHashSet<>();
		if (arguments != null) {
			java.util.regex.Matcher m = java.util.regex.Pattern
					.compile("-D" + java.util.regex.Pattern.quote(org.vorpal.blade.framework.cors.CorsFilter.ALLOWED_ORIGINS_PROPERTY)
							+ "=(\\S+)")
					.matcher(arguments);
			while (m.find()) {
				out.addAll(org.vorpal.blade.framework.cors.CorsFilter.parseOrigins(m.group(1).replaceAll("^[\"']|[\"']$", "")));
			}
		}
		return out;
	}

	/// Writes `text` to `target` through a temporary file, so a reader never
	/// sees half of it.
	private static void write(Path target, String text) throws IOException {
		Files.createDirectories(target.getParent());
		Path temp = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp");
		try {
			Files.write(temp, (text + "\n").getBytes(StandardCharsets.UTF_8));
			try {
				Files.setPosixFilePermissions(temp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
			} catch (UnsupportedOperationException noModes) {
				// no POSIX modes here
			}
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temp);
		}
	}
}
