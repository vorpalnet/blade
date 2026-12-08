package org.vorpal.blade.applications.catalog;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.vorpal.blade.framework.v3.media.manifest.ConversationManifest;
import org.vorpal.blade.framework.v3.media.manifest.PartyLevel;

/// Whether a test call was recorded properly, judged from what the media server heard.
///
/// A verification call is an ordinary call to a number the catalog is told is a test
/// (`verificationPattern`), placed on a schedule by something outside BLADE: a SIPp
/// scenario, a test dialer. Each one that closes is judged here when it is indexed.
/// It passes when the record is complete, lasts at least the expected time, and every
/// party was heard speaking. File size proves nothing (a silent leg still fills a file),
/// so the judgement rests on the per-party levels.
///
/// The verdict is stored with the call as the attribute `verification` (`PASS` or
/// `FAIL`), so the review page shows it and finds the failures, and it is logged, a
/// failure as SEVERE, which is what a log alert watches for.
final class RecordingVerification {

	private RecordingVerification() {
	}

	/// The verdict and the reasons a failure failed.
	static final class Verdict {
		final boolean pass;
		final List<String> reasons;

		Verdict(List<String> reasons) {
			this.pass = reasons.isEmpty();
			this.reasons = reasons;
		}

		@Override
		public String toString() {
			return pass ? "PASS" : "FAIL: " + String.join("; ", reasons);
		}
	}

	/// The verdict for a call to `to`, or null when `to` is not a verification number.
	static Verdict of(ConversationManifest m, String to, String pattern, long minMillis) {
		if (to == null || pattern == null || pattern.isEmpty() || !Pattern.matches(pattern, to)) {
			return null;
		}
		List<String> reasons = new ArrayList<>();
		if (!m.isComplete()) {
			reasons.add("incomplete: " + m.getIncompleteReason());
		}
		long lasted = (m.getDurationMillis() == null) ? 0L : m.getDurationMillis();
		if (lasted < minMillis) {
			reasons.add("lasted " + lasted + " ms, expected at least " + minMillis);
		}
		List<PartyLevel> heard = m.getHeard();
		if (heard == null || heard.isEmpty()) {
			reasons.add("no party was measured");
		} else {
			for (PartyLevel p : heard) {
				if (p.getSpeechMillis() <= 0) {
					reasons.add(p.getParty() + " was never heard speaking (" + p.getHeardMillis() + " ms of audio, peak "
							+ p.getPeakDbfs() + " dBFS)");
				}
			}
		}
		return new Verdict(reasons);
	}

	/// One line for the log: the verdict and each party's speech.
	static String describe(ConversationManifest m, Verdict v) {
		StringBuilder s = new StringBuilder("recording verification ").append(v.pass ? "PASS " : "FAIL ")
				.append(m.getConversation()).append(" (").append(m.getDurationMillis()).append(" ms");
		if (m.getHeard() != null) {
			for (PartyLevel p : m.getHeard()) {
				s.append(", ").append(p.getParty()).append(' ').append(p.getSpeechMillis()).append(" ms speech at ")
						.append(p.getSpeechDbfs()).append(" dBFS");
			}
		}
		s.append(')');
		if (!v.pass) {
			s.append(": ").append(String.join("; ", v.reasons));
		}
		return s.toString();
	}
}
