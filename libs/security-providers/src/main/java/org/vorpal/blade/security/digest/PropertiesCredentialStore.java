package org.vorpal.blade.security.digest;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Properties;

/// Reads HA1 from a properties file of `username=ha1` lines, for labs and tests. The file is
/// read again when its modification time changes, so an edit needs no restart.
public final class PropertiesCredentialStore implements CredentialStore {

	private final Path file;
	private volatile Properties users = new Properties();
	private volatile FileTime loaded;

	public PropertiesCredentialStore(Path file) {
		this.file = file;
	}

	@Override
	public String ha1(String username) throws IOException {
		FileTime modified = Files.getLastModifiedTime(file);
		if (!modified.equals(loaded)) {
			Properties p = new Properties();
			try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
				p.load(r);
			}
			users = p;
			loaded = modified;
		}
		return users.getProperty(username);
	}
}
