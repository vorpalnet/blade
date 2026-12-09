/// Words the recognizer gets wrong, corrected on the media server for every
/// application that reads what a caller said.
///
/// A recognizer writes "take silents" for "take Xeljanz" and "sack ramento" for
/// "Sacramento" the same way every time. Each such pair is a row of
/// `BLADE_MISHEARD` in the analytics database, with a language (`en`, `es-MX`, or
/// `*` for every language).
///
/// - Entries come from reviewers. Each mark of misheard words on a call is a vote
///   ([MisheardVote]); enough agreeing votes from different reviewers publish the
///   entry by themselves, and votes that disagree, or everyday words, hold it for
///   a person ([MisheardTally], [MisheardStore]).
/// - The Gryphon adapter on each media server reads the published entries from
///   [MisheardSource] over EJB, at start and once a day, and writes them as
///   [MisheardFile]. The recognizer applies the file, in each party's language, to
///   every line before it leaves the media server. No application holds the list.
/// - The recognizer's own words stay in the stored transcript, with each
///   replacement noted, so the transcript page can show both ([MisheardList]).
package org.vorpal.blade.framework.v3.misheard;
