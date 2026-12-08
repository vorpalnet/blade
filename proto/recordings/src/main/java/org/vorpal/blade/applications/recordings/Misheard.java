package org.vorpal.blade.applications.recordings;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// One entry in the administrator's list of words the recognizer gets wrong:
/// what it writes (`heard`) and what was said (`reads`), such as "who mira" for
/// "Humira".
///
/// The list is applied when a transcript is read, never to the record. The stored
/// utterance keeps what the recognizer wrote, so the list can change, or an entry
/// be removed, and every call reads the new way at once, with nothing rewritten and
/// nothing to re-index. A line shows both: the words as heard, and the reading
/// beside them.
///
/// Search goes the other way ([#alternatives]): the catalog indexed the words as
/// heard, so a search for "Humira" also asks for "who mira".
///
/// Matching is whole words, case ignored, punctuation at a word's edges ignored.
/// A protected value's bracketed tag (`[number]`) never matches, so the list cannot
/// reveal or replace one.
public class Misheard implements Serializable {
	private static final long serialVersionUID = 1L;

	private String heard;
	private String reads;

	public Misheard() {
	}

	public Misheard(String heard, String reads) {
		this.heard = heard;
		this.reads = reads;
	}

	@JsonPropertyDescription("What the recognizer writes, one or more words, e.g. who mira. Case is ignored.")
	public String getHeard() {
		return heard;
	}

	public void setHeard(String heard) {
		this.heard = heard;
	}

	@JsonPropertyDescription("What was said, as it should read, e.g. Humira.")
	public String getReads() {
		return reads;
	}

	public void setReads(String reads) {
		this.reads = reads;
	}

	/// The heard words, normalized; empty when the entry is unusable.
	@JsonIgnore
	List<String> heardWords() {
		List<String> out = new ArrayList<>();
		if (heard != null && reads != null && !reads.trim().isEmpty()) {
			for (String w : heard.trim().split("\\s+")) {
				String n = norm(w);
				if (!n.isEmpty()) {
					out.add(n);
				}
			}
		}
		return out;
	}

	/// A word as the list compares it: lower case, without punctuation at its edges.
	static String norm(String word) {
		return word == null ? ""
				: word.toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}\\p{N}\\[]+|[^\\p{L}\\p{N}\\]]+$", "");
	}

	/// Where an entry applies on one line: words `first` to `last` of its timed words.
	static final class Hit {
		final int first;
		final int last;
		final Misheard entry;

		Hit(int first, int last, Misheard entry) {
			this.first = first;
			this.last = last;
			this.entry = entry;
		}
	}

	/// The places the list applies in a line's timed words, left to right, none
	/// overlapping. At one place the longest heard phrase wins, so "who mira" beats
	/// an entry for "who" alone.
	static List<Hit> find(List<Misheard> list, List<String> words) {
		List<Hit> hits = new ArrayList<>();
		if (list == null || list.isEmpty() || words == null) {
			return hits;
		}
		List<String> normal = new ArrayList<>();
		for (String w : words) {
			normal.add(norm(w));
		}
		int i = 0;
		while (i < normal.size()) {
			Hit best = null;
			for (Misheard m : list) {
				List<String> h = m.heardWords();
				if (h.isEmpty() || i + h.size() > normal.size()
						|| (best != null && h.size() <= best.last - best.first + 1)) {
					continue;
				}
				if (normal.subList(i, i + h.size()).equals(h)) {
					best = new Hit(i, i + h.size() - 1, m);
				}
			}
			if (best != null) {
				hits.add(best);
				i = best.last + 1;
			} else {
				i++;
			}
		}
		return hits;
	}

	/// A line's text as it reads with the list applied.
	static String apply(List<Misheard> list, String text) {
		if (list == null || list.isEmpty() || text == null) {
			return text;
		}
		// Longest first, so a phrase is replaced before a word inside it.
		List<Misheard> ordered = new ArrayList<>(list);
		ordered.sort((a, b) -> b.heardWords().size() - a.heardWords().size());
		String out = text;
		for (Misheard m : ordered) {
			List<String> h = m.heardWords();
			if (h.isEmpty()) {
				continue;
			}
			StringBuilder re = new StringBuilder("(?iu)(?<![\\p{L}\\p{N}\\[])");
			for (int k = 0; k < h.size(); k++) {
				re.append(k == 0 ? "" : "[^\\p{L}\\p{N}\\[\\]]+").append(Pattern.quote(h.get(k)));
			}
			re.append("(?![\\p{L}\\p{N}\\]])");
			out = Pattern.compile(re.toString()).matcher(out).replaceAll(Matcher.quoteReplacement(m.reads.trim()));
		}
		return out;
	}

	/// For search: each word or phrase that some entry reads as, and what the
	/// recognizer writes for it. Keys are lower case.
	static Map<String, List<String>> alternatives(List<Misheard> list) {
		Map<String, List<String>> out = new LinkedHashMap<>();
		if (list != null) {
			for (Misheard m : list) {
				List<String> h = m.heardWords();
				if (!h.isEmpty()) {
					out.computeIfAbsent(norm(m.reads.trim()), k -> new ArrayList<>()).add(String.join(" ", h));
				}
			}
		}
		return out;
	}
}
