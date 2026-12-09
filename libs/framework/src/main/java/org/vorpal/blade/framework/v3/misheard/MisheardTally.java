package org.vorpal.blade.framework.v3.misheard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.vorpal.blade.framework.v3.media.manifest.ContextBias;

/// The reviewers' votes on one heard phrase in one language, and what they
/// decide: nothing yet, publish the entry, or hold it for a person.
///
/// ## The rule
///
/// A reviewer who marks words on a call as misheard casts one vote, for what the
/// words should read. The entry publishes by itself when one reading has at
/// least `votes` votes from at least `reviewers` different reviewers, and no
/// vote reads otherwise. Two reviewers is the floor whatever is configured: one
/// person marking the same word on ten calls is one opinion.
///
/// It is held for a holder of `phi:misheard` instead when it would publish but
///
/// - another reading has votes too: the reviewers disagree on what was said, or
/// - every heard word is an everyday word ([ContextBias#isCommonWord]): "for
///   bill" read as "Vorpal" would rewrite every call that says "for bill".
///
/// A published entry is never live by itself. Correcting a call in progress is
/// a person's decision.
public final class MisheardTally {

	/// What the votes decide.
	public enum Decision {
		/// Not enough votes yet.
		PENDING,
		/// Enough agreeing votes: publish.
		PUBLISH,
		/// Enough votes, but a person must decide ([#reason]).
		HOLD
	}

	/// One reading and the votes for it.
	public static final class Reading {
		public final String reads;
		public int votes;
		public final Set<String> reviewers = new LinkedHashSet<>();
		public final Set<String> calls = new LinkedHashSet<>();

		Reading(String reads) {
			this.reads = reads;
		}
	}

	public final String heard;
	public final String language;
	/// Every reading voted for, most votes first.
	public final List<Reading> readings;
	public final Decision decision;
	/// Why it is held, or who published it.
	public final String reason;

	private MisheardTally(String heard, String language, List<Reading> readings, Decision decision, String reason) {
		this.heard = heard;
		this.language = language;
		this.readings = readings;
		this.decision = decision;
		this.reason = reason;
	}

	/// The leading reading, or null with no votes.
	public Reading top() {
		return readings.isEmpty() ? null : readings.get(0);
	}

	/// Tally `votes`, all for the same heard words and language.
	///
	/// @param votes     the votes needed for one reading
	/// @param reviewers the different reviewers needed among them, at least two
	public static MisheardTally of(List<MisheardVote> all, int votes, int reviewers) {
		String heard = all.isEmpty() ? "" : all.get(0).getHeard();
		String language = all.isEmpty() ? Misheard.ANY_LANGUAGE : all.get(0).getLanguage();
		Map<String, Reading> byReading = new LinkedHashMap<>();
		for (MisheardVote v : all) {
			String key = String.join(" ", MisheardList.words(v.getReads()));
			Reading r = byReading.computeIfAbsent(key, k -> new Reading(v.getReads().trim()));
			r.votes++;
			r.reviewers.add(v.getReviewer());
			r.calls.add(v.getConversation());
		}
		List<Reading> readings = new ArrayList<>(byReading.values());
		readings.sort((a, b) -> b.votes != a.votes ? b.votes - a.votes : b.reviewers.size() - a.reviewers.size());
		Reading top = readings.isEmpty() ? null : readings.get(0);
		int needReviewers = Math.max(2, reviewers);
		if (top == null || top.votes < Math.max(1, votes) || top.reviewers.size() < needReviewers) {
			return new MisheardTally(heard, language, readings, Decision.PENDING, null);
		}
		if (readings.size() > 1) {
			StringBuilder why = new StringBuilder("reviewers disagree:");
			for (Reading r : readings) {
				why.append(' ').append('"').append(r.reads).append("\" (").append(r.votes).append(')');
			}
			return new MisheardTally(heard, language, readings, Decision.HOLD, why.toString());
		}
		boolean everyday = true;
		for (String w : MisheardList.words(heard)) {
			everyday &= ContextBias.isCommonWord(w);
		}
		if (everyday) {
			return new MisheardTally(heard, language, readings, Decision.HOLD,
					"\"" + heard + "\" is everyday words: publishing it would change ordinary speech");
		}
		return new MisheardTally(heard, language, readings, Decision.PUBLISH,
				top.votes + " votes from " + String.join(", ", top.reviewers));
	}
}
