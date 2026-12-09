package org.vorpal.blade.framework.v3.misheard;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// A set of [Misheard] entries indexed by their first heard word, for finding
/// where they apply in a line's words.
///
/// The media server applies the published list to each line as it recognizes it,
/// and notes each replacement in the line's recognizer result (`misheard`: heard,
/// reads). The transcript page uses this class to find which of the line's timed
/// words a replacement covered ([#find]), so it can show the reading over the
/// words as heard.
///
/// ## Matching
///
/// The media server's rule: a line splits into words at anything that is not a
/// letter, a mark, a digit or a bracket, so "who-mira's" is the words `who`,
/// `mira`, `s`. Words compare in lower case. At each word the longest heard phrase
/// wins, and matches never overlap. A protected value's bracketed tag (`[number]`)
/// is one word with its brackets, so no entry matches it.
public final class MisheardList implements Serializable {
	private static final long serialVersionUID = 1L;

	/// Between two words of a line, or of an entry's heard phrase.
	static final String SEPARATOR = "[^\\p{L}\\p{M}\\p{N}\\[\\]]+";
	private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}\\[\\]]+");

	/// The list with no entries.
	public static final MisheardList EMPTY = new MisheardList(Collections.emptyList());

	private final List<Misheard> entries;
	/// First heard word to the entries starting with it, longest phrase first.
	private final Map<String, List<Compiled>> byFirst = new HashMap<>();

	private static final class Compiled implements Serializable {
		private static final long serialVersionUID = 1L;
		final List<String> words;
		final Misheard entry;

		Compiled(List<String> words, Misheard entry) {
			this.words = words;
			this.entry = entry;
		}
	}

	/// Where an entry applies in a line's words: words `first` to `last`.
	public static final class Hit {
		public final int first;
		public final int last;
		public final Misheard entry;

		Hit(int first, int last, Misheard entry) {
			this.first = first;
			this.last = last;
			this.entry = entry;
		}
	}

	public MisheardList(List<Misheard> entries) {
		List<Misheard> usable = new ArrayList<>();
		if (entries != null) {
			for (Misheard m : entries) {
				List<String> words = m.heardWords();
				if (!words.isEmpty()) {
					usable.add(m);
					byFirst.computeIfAbsent(words.get(0), k -> new ArrayList<>()).add(new Compiled(words, m));
				}
			}
		}
		for (List<Compiled> l : byFirst.values()) {
			l.sort((a, b) -> b.words.size() - a.words.size());
		}
		this.entries = Collections.unmodifiableList(usable);
	}

	/// Every usable entry.
	public List<Misheard> entries() {
		return entries;
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public int size() {
		return entries.size();
	}

	/// The places the list applies in a sequence of words, left to right, none
	/// overlapping, as indexes into `words`. A word may hold several matchable
	/// words ("mira's"); a hit names the words it starts and ends in.
	public List<Hit> find(List<String> words) {
		List<Hit> hits = new ArrayList<>();
		if (entries.isEmpty() || words == null || words.isEmpty()) {
			return hits;
		}
		List<String> tokens = new ArrayList<>();
		List<Integer> owner = new ArrayList<>();
		for (int i = 0; i < words.size(); i++) {
			Matcher m = WORD.matcher(String.valueOf(words.get(i)));
			while (m.find()) {
				tokens.add(Misheard.norm(m.group()));
				owner.add(i);
			}
		}
		for (int[] h : match(tokens)) {
			hits.add(new Hit(owner.get(h[0]), owner.get(h[1]), compiledAt(tokens, h).entry));
		}
		return hits;
	}

	/// A phrase's words as the list compares them.
	static List<String> words(String phrase) {
		List<String> out = new ArrayList<>();
		if (phrase != null) {
			Matcher m = WORD.matcher(phrase);
			while (m.find()) {
				String n = Misheard.norm(m.group());
				if (!n.isEmpty()) {
					out.add(n);
				}
			}
		}
		return out;
	}

	/// Token ranges `{first, last}`: at each token the longest phrase that starts
	/// there, then on past it.
	private List<int[]> match(List<String> tokens) {
		List<int[]> out = new ArrayList<>();
		int i = 0;
		while (i < tokens.size()) {
			int len = longestAt(tokens, i);
			if (len > 0) {
				out.add(new int[] { i, i + len - 1 });
				i += len;
			} else {
				i++;
			}
		}
		return out;
	}

	private int longestAt(List<String> tokens, int i) {
		List<Compiled> candidates = byFirst.get(tokens.get(i));
		if (candidates != null) {
			for (Compiled c : candidates) {
				if (i + c.words.size() <= tokens.size() && tokens.subList(i, i + c.words.size()).equals(c.words)) {
					return c.words.size();
				}
			}
		}
		return 0;
	}

	private Compiled compiledAt(List<String> tokens, int[] h) {
		List<String> span = tokens.subList(h[0], h[1] + 1);
		for (Compiled c : byFirst.get(tokens.get(h[0]))) {
			if (c.words.equals(span)) {
				return c;
			}
		}
		throw new IllegalStateException("no entry for a match");
	}
}
