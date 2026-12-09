package org.vorpal.blade.framework.v3.misheard;

import java.util.ArrayList;
import java.util.List;

/// The misheard-word list as the media server reads it: one entry a line,
///
/// ```
/// language <TAB> heard words <TAB> what was said
/// ```
///
/// `language` is a tag (`en`, `es-MX`) or `*`; heard words are normalized and
/// single spaced ([Misheard#heardKey]). Lines starting with `#` are comments. The
/// Gryphon adapter writes it on each media server
/// (`/var/lib/gryphon/misheard/misheard.txt`), and the recognizer applies it to
/// every line before the line leaves the media server, so no application holds
/// the list.
///
/// Entries sort by language, then heard words, so the same list is the same file
/// and a writer can tell nothing changed.
public final class MisheardFile {

	private MisheardFile() {
	}

	/// The file's text for `entries`. An entry with no usable heard words, or a
	/// tab or line break in a field, is left out: either would break the line.
	public static String text(List<Misheard> entries) {
		List<String> lines = new ArrayList<>();
		for (Misheard m : entries) {
			String heard = m.heardKey();
			String reads = m.getReads() == null ? "" : m.getReads().trim();
			String language = (m.getLanguage() == null || m.getLanguage().trim().isEmpty()) ? Misheard.ANY_LANGUAGE
					: m.getLanguage().trim();
			if (heard.isEmpty() || reads.isEmpty() || (language + reads).matches("(?s).*[\\t\\r\\n].*")) {
				continue;
			}
			lines.add(language + "\t" + heard + "\t" + reads);
		}
		lines.sort(null);
		StringBuilder out = new StringBuilder("# The misheard-word list: language, heard words, what was said.\n"
				+ "# Written by the Gryphon adapter from the published entries; edits here are replaced.\n");
		for (String l : lines) {
			out.append(l).append('\n');
		}
		return out.toString();
	}
}
