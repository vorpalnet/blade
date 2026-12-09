package org.vorpal.blade.framework.v3.misheard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.vorpal.blade.framework.v3.media.manifest.ContextBias;
import org.vorpal.blade.framework.v3.media.manifest.Utterance;

import com.fasterxml.jackson.databind.JsonNode;

/// Words in one line the recognizer was unsure of: a run of words each scored
/// below a threshold in the recognizer's own per-token result (`ys_log_probs`,
/// the natural log of each token's probability). One such run is noise, a
/// cough or an accent; the same words unsure on many calls is a word the
/// recognizer gets wrong, which is what a reviewer is then asked about.
///
/// A word's score is its lowest token's. The words are the recognizer's own,
/// as it heard them, before the media server's misheard-word list corrected
/// them. Left out, so a reviewer is never asked about them:
/// - a run of everyday words or sounds only ("no", "yes", "mm"), which a
///   recognizer is unsure of on any call and are never misheard names;
/// - a run with a digit or a protected tag;
/// - a run longer than [#MAX_WORDS] words, which is speech the recognizer lost,
///   not a misheard word;
/// - a run that overlaps a protected value (card, member number), and every
///   run of a line with a protected value the recognizer could not time.
public final class MisheardSuspect {

	/// The longest run kept.
	public static final int MAX_WORDS = 4;

	/// The default threshold: a word scored below it is unsure. On the rig's
	/// calls (2026-12-09) about 2% of words fell below it, almost all of them
	/// one-word replies.
	public static final double THRESHOLD = -0.7;

	private static final java.util.Set<String> SOUNDS = new java.util.HashSet<>(java.util.Arrays.asList("mm", "mmm",
			"hmm", "hm", "mhm", "uh", "um", "uhm", "ah", "er", "erm", "oh", "huh", "uh-huh", "mm-hmm", "ooh", "eh"));

	/// Index of the run's first word among the line's words.
	public final int word;
	/// The words as heard, folded ([Misheard#norm]) and single spaced.
	public final String heard;
	public final long startMillis;
	public final long endMillis;
	/// The run's lowest token score.
	public final double score;

	MisheardSuspect(int word, String heard, long startMillis, long endMillis, double score) {
		this.word = word;
		this.heard = heard;
		this.startMillis = startMillis;
		this.endMillis = endMillis;
		this.score = score;
	}

	/// The suspect runs of `u`, in order; empty when its result carries no scores.
	public static List<MisheardSuspect> find(Utterance u, double threshold) {
		JsonNode w = u.getWords();
		if (w == null) {
			return Collections.emptyList();
		}
		JsonNode tokens = w.path("tokens");
		JsonNode probs = w.path("ys_log_probs");
		JsonNode stamps = w.path("timestamps");
		JsonNode durations = w.path("durations");
		int n = tokens.size();
		if (!tokens.isArray() || n == 0 || probs.size() != n || stamps.size() != n) {
			return Collections.emptyList();
		}
		if (u.getRedactions() != null) {
			for (Utterance.Redaction r : u.getRedactions()) {
				if (r.getStartMillis() == null || r.getEndMillis() == null) {
					return Collections.emptyList();
				}
			}
		}

		// words, as Utterance.wordTimes groups tokens, each with its lowest score
		List<String> texts = new ArrayList<>();
		List<long[]> times = new ArrayList<>();
		List<Double> scores = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			String token = tokens.get(i).asText();
			long at = u.getStartMillis() + Math.round(stamps.get(i).asDouble() * 1000.0);
			long duration = (durations.isArray() && durations.size() > i)
					? Math.round(durations.get(i).asDouble() * 1000.0) : 0L;
			double p = probs.get(i).asDouble();
			boolean starts = token.startsWith(" ") || token.startsWith("▁") || texts.isEmpty();
			String piece = token.startsWith("▁") ? token.substring(1).strip() : token.strip();
			if (starts) {
				texts.add(piece);
				times.add(new long[] { at, at + duration });
				scores.add(p);
			} else {
				int last = texts.size() - 1;
				texts.set(last, texts.get(last) + piece);
				times.get(last)[1] = Math.max(times.get(last)[1], at + duration);
				scores.set(last, Math.min(scores.get(last), p));
			}
		}

		List<MisheardSuspect> out = new ArrayList<>();
		int i = 0;
		while (i < texts.size()) {
			if (scores.get(i) >= threshold) {
				i++;
				continue;
			}
			int first = i;
			while (i < texts.size() && scores.get(i) < threshold) {
				i++;
			}
			MisheardSuspect s = run(u, texts, times, scores, first, i);
			if (s != null) {
				out.add(s);
			}
		}
		return out;
	}

	private static MisheardSuspect run(Utterance u, List<String> texts, List<long[]> times, List<Double> scores,
			int first, int end) {
		if (end - first > MAX_WORDS) {
			return null;
		}
		StringBuilder heard = new StringBuilder();
		boolean everyday = true;
		double score = 0;
		for (int k = first; k < end; k++) {
			String word = Misheard.norm(texts.get(k));
			if (word.isEmpty()) {
				continue;
			}
			if (word.matches(".*[\\p{N}\\[\\]].*")) {
				return null;
			}
			everyday &= ContextBias.isCommonWord(word) || SOUNDS.contains(word);
			if (heard.length() > 0) {
				heard.append(' ');
			}
			heard.append(word);
			score = Math.min(score, scores.get(k));
		}
		if (heard.length() == 0 || everyday) {
			return null;
		}
		long start = times.get(first)[0];
		long stop = times.get(end - 1)[1];
		if (u.getRedactions() != null) {
			for (Utterance.Redaction r : u.getRedactions()) {
				if (start < r.getEndMillis() && stop > r.getStartMillis()) {
					return null;
				}
			}
		}
		return new MisheardSuspect(first, heard.toString(), start, stop, score);
	}
}
