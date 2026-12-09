package org.vorpal.blade.applications.recordings;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.media.RecordingArchive;
import org.vorpal.blade.framework.v3.misheard.Misheard;
import org.vorpal.blade.framework.v3.misheard.MisheardStore;
import org.vorpal.blade.framework.v3.misheard.MisheardSuspects;
import org.vorpal.blade.framework.v3.misheard.MisheardVote;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

/// The page's editor for the misheard-word list (`BLADE_MISHEARD`), and the
/// reviewers' votes that fill it.
///
/// Anyone signed in to the review app reads the list: it is vocabulary, not call
/// content. A reviewer who may read a call's transcript votes on its misheard
/// words ([#vote]); enough agreeing votes publish the entry by themselves
/// ([org.vorpal.blade.framework.v3.misheard.MisheardTally]). Writing, changing,
/// publishing or removing an entry by hand takes `phi:misheard`, granted by a
/// rule about the caller alone. Every vote and edit is an access record.
///
/// The media servers apply the published entries to calls recognized from then
/// on: each one's Gryphon adapter reads them at start and once a day
/// ([org.vorpal.blade.framework.v3.misheard.MisheardSource]).
@Path("misheard")
public class MisheardAPI {

	static final int MAX_WORDS = 200;
	static final int MAX_NOTE = 400;
	static final int MAX_SUSPECTS = 30;
	static final int EXAMPLES_READ = 25;
	static final int EXAMPLES_SHOWN = 3;

	@Context
	private HttpServletRequest request;

	/// Every entry, and whether this caller may edit them.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response list() {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		try {
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("canEdit", decide(caller).isAllowed());
			body.put("entries", store().all());
			return Response.ok(body).build();
		} catch (SQLException e) {
			return unavailable(e);
		}
	}

	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response add(Misheard entry) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		AccessDecision decision = decide(caller);
		if (!decision.isAllowed()) {
			return forbidden();
		}
		String invalid = invalid(entry);
		if (invalid != null) {
			return error(Response.Status.BAD_REQUEST, invalid);
		}
		try {
			Misheard added = store().add(entry, caller.name());
			RecordingsAPI.publish(request, caller, decision, "misheard-add", describe(added));
			return Response.status(Response.Status.CREATED).entity(added).build();
		} catch (SQLException e) {
			return MisheardStore.duplicate(e) ? duplicate(entry) : unavailable(e);
		}
	}

	@PUT
	@Path("{eid}")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response update(@PathParam("eid") String id, Misheard entry) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		AccessDecision decision = decide(caller);
		if (!decision.isAllowed()) {
			return forbidden();
		}
		String invalid = invalid(entry);
		if (invalid != null) {
			return error(Response.Status.BAD_REQUEST, invalid);
		}
		entry.setId(id);
		try {
			if (!store().update(entry)) {
				return error(Response.Status.NOT_FOUND, "no such entry");
			}
			RecordingsAPI.publish(request, caller, decision, "misheard-change", describe(entry));
			return Response.ok(store().get(id)).build();
		} catch (SQLException e) {
			return MisheardStore.duplicate(e) ? duplicate(entry) : unavailable(e);
		}
	}

	@DELETE
	@Path("{eid}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response remove(@PathParam("eid") String id) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		AccessDecision decision = decide(caller);
		if (!decision.isAllowed()) {
			return forbidden();
		}
		try {
			Misheard gone = store().get(id);
			if (gone == null || !store().delete(id)) {
				return error(Response.Status.NOT_FOUND, "no such entry");
			}
			RecordingsAPI.publish(request, caller, decision, "misheard-remove", describe(gone));
			return Response.noContent().build();
		} catch (SQLException e) {
			return unavailable(e);
		}
	}

	/// A reviewer's vote: on call `conversation`, the words `heard` should read
	/// `reads`. Takes `phi:transcript` on that call, nothing more: a reviewer who
	/// may read the words may say what they were. Answers the tally, and the entry
	/// when this vote published or held it.
	///
	/// Body: `{"heard", "reads", "language", "conversation"}`.
	@POST
	@Path("votes")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response vote(MisheardVote vote) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		if (vote == null || vote.getConversation() == null || vote.getConversation().trim().isEmpty()) {
			return error(Response.Status.BAD_REQUEST, "a vote names the call it was heard on");
		}
		Misheard asEntry = new Misheard(vote.getHeard(), vote.getReads() == null ? "" : vote.getReads(),
				vote.getLanguage());
		String invalid = invalid(asEntry);
		if (invalid != null) {
			return error(Response.Status.BAD_REQUEST, invalid);
		}
		RecordingArchive archive = RecordingArchive.installed();
		java.util.Map<String, String> attributes = archive == null ? Collections.emptyMap()
				: RecordingsAPI.attributesOf(archive, vote.getConversation());
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.TRANSCRIPT, attributes);
		vote.setReviewer(caller.name());
		RecordingsAPI.publish(request, caller, decision, "misheard-vote",
				vote.getConversation() + " " + asEntry.heardKey() + " -> " + vote.getReads().trim());
		if (!decision.isAllowed()) {
			return error(Response.Status.FORBIDDEN, "voting on a call's words takes reading its transcript");
		}
		RecordingsSettings s = RecordingsServlet.settings();
		int votes = s == null ? 3 : s.getMisheardVotes();
		int reviewers = s == null ? 2 : s.getMisheardReviewers();
		try {
			MisheardStore.VoteResult r = store().vote(vote, votes, reviewers);
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("decision", r.tally.decision.name());
			body.put("reason", r.tally.reason);
			body.put("votes", r.tally.top() == null ? 0 : r.tally.top().votes);
			body.put("needed", Math.max(1, votes));
			body.put("reviewers", r.tally.top() == null ? 0 : r.tally.top().reviewers.size());
			body.put("reviewersNeeded", Math.max(2, reviewers));
			body.put("entry", r.entry != null ? r.entry : r.existing);
			return Response.ok(body).build();
		} catch (SQLException e) {
			return unavailable(e);
		}
	}

	/// The votes for words not on the list yet, so the page can show what is
	/// gathering support.
	@GET
	@Path("votes")
	@Produces(MediaType.APPLICATION_JSON)
	public Response pending() {
		try {
			return Response.ok(store().pendingVotes()).build();
		} catch (SQLException e) {
			return unavailable(e);
		}
	}

	/// The suspected misheard words this reviewer is asked about: words the
	/// recognizer was unsure of on several calls ([MisheardSuspects]), most calls
	/// first. Only calls whose transcript the caller may read count and are
	/// offered; a call they already voted on is not offered again. Each group
	/// carries up to three places to hear it, with the line and the words' time,
	/// so the page can play just those seconds.
	///
	/// One access record for the asking, as for a search: the words are
	/// vocabulary drawn from calls the caller may read.
	@GET
	@Path("suspects")
	@Produces(MediaType.APPLICATION_JSON)
	public Response suspects() {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		RecordingsSettings s = RecordingsServlet.settings();
		int minCalls = s == null ? 2 : s.getMisheardSuspectCalls();
		int reviewers = s == null ? 2 : s.getMisheardReviewers();
		String dataSource = RecordingsAPI.catalogDataSource();
		MisheardSuspects suspects = new MisheardSuspects(dataSource);
		List<Map<String, Object>> out = new ArrayList<>();
		try {
			List<Misheard> entries = store().all();
			List<MisheardSuspects.Dismissal> answers = suspects.dismissals();
			Map<String, java.util.Set<String>> voted = suspects.votedBy(caller.name());
			Map<String, Boolean> readable = new java.util.HashMap<>();
			for (MisheardSuspects.Group g : suspects.groups(minCalls)) {
				if (out.size() >= MAX_SUSPECTS) {
					break;
				}
				if (MisheardSuspects.covered(g.heard, g.language, entries)
						|| MisheardSuspects.dismissed(g.heard, g.language, caller.name(), reviewers, answers)) {
					continue;
				}
				// the page votes in the bare language (en for en-US): either counts
				java.util.Set<String> mine = new java.util.HashSet<>(
						voted.getOrDefault(g.heard + "\t" + g.language, Collections.emptySet()));
				mine.addAll(voted.getOrDefault(g.heard + "\t" + g.language.split("[-_]")[0].toLowerCase(java.util.Locale.ROOT),
						Collections.emptySet()));
				java.util.Set<String> calls = new java.util.HashSet<>();
				List<Map<String, Object>> places = new ArrayList<>();
				for (MisheardSuspects.Example e : suspects.examples(g.heard, g.language, EXAMPLES_READ)) {
					if (!readable.computeIfAbsent(e.conversation, conv -> mayRead(caller, dataSource, conv))) {
						continue;
					}
					calls.add(e.conversation);
					if (places.size() < EXAMPLES_SHOWN && !mine.contains(CatalogSearch.recordingIdOf(e.conversation))) {
						Map<String, Object> p = new LinkedHashMap<>();
						p.put("id", CatalogSearch.recordingIdOf(e.conversation));
						p.put("conversation", e.conversation);
						p.put("sequence", e.sequence);
						p.put("word", e.word);
						p.put("startMillis", e.startMillis);
						p.put("endMillis", e.endMillis);
						p.put("party", e.party);
						p.put("text", e.text);
						places.add(p);
					}
				}
				if (calls.size() < minCalls || places.isEmpty()) {
					continue;
				}
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("heard", g.heard);
				row.put("language", g.language);
				row.put("calls", calls.size());
				row.put("places", places);
				out.add(row);
			}
		} catch (SQLException e) {
			return unavailable(e);
		}
		RecordingsAPI.publish(request, caller, AccessDecision.permit(DataPermission.LIST, "listing"),
				"misheard-suspects", out.size() + " offered");
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("canDecide", decide(caller).isAllowed());
		body.put("suspects", out);
		return Response.ok(body).build();
	}

	/// "Not misheard": the reviewer heard the words and the recognizer had them
	/// right. Hides them from this reviewer; from everyone once
	/// `misheardReviewers` reviewers say so, or at once from a holder of
	/// `phi:misheard`. Body: `{"heard", "language"}`.
	@POST
	@Path("suspects/dismiss")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response dismiss(Map<String, String> body) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		String heard = body == null ? null : body.get("heard");
		String language = body == null ? null : body.get("language");
		if (heard == null || heard.trim().isEmpty() || language == null || language.trim().isEmpty()) {
			return error(Response.Status.BAD_REQUEST, "an answer names the words and their language");
		}
		boolean decided = decide(caller).isAllowed();
		RecordingsAPI.publish(request, caller, AccessDecision.permit(DataPermission.LIST, "listing"),
				"misheard-dismiss", language.trim() + " " + heard.trim() + (decided ? " (decided)" : ""));
		try {
			new MisheardSuspects(RecordingsAPI.catalogDataSource()).dismiss(heard, language.trim(), caller.name(),
					decided);
		} catch (SQLException e) {
			return unavailable(e);
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("decided", decided);
		return Response.ok(out).build();
	}

	/// Whether `caller` may read the transcript of `conversation`, judged on its
	/// catalog attributes, the way a search judges its hits.
	private static boolean mayRead(SubjectAttributes caller, String dataSource, String conversation) {
		try {
			Map<String, String> attributes = new LinkedHashMap<>(
					CatalogSearch.attributes(dataSource, Collections.singletonList(conversation)).get(conversation));
			String recordingId = CatalogSearch.recordingIdOf(conversation);
			attributes.put("recordingId", recordingId);
			int dot = recordingId.indexOf('.');
			if (dot > 0) {
				attributes.put("vorpalId", recordingId.substring(0, dot));
			}
			return RecordingsAPI.evaluator().evaluate(caller, DataPermission.TRANSCRIPT, attributes).isAllowed();
		} catch (SQLException e) {
			return false;
		}
	}

	/// Publish a held entry. Takes `phi:misheard`.
	@POST
	@Path("{eid}/publish")
	@Produces(MediaType.APPLICATION_JSON)
	public Response publish(@PathParam("eid") String id) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		AccessDecision decision = decide(caller);
		if (!decision.isAllowed()) {
			return forbidden();
		}
		try {
			if (!store().publish(id, caller.name())) {
				return error(Response.Status.NOT_FOUND, "no such entry");
			}
			Misheard m = store().get(id);
			RecordingsAPI.publish(request, caller, decision, "misheard-publish", describe(m));
			return Response.ok(m).build();
		} catch (SQLException e) {
			return unavailable(e);
		}
	}

	/// Why an entry cannot be saved, or null when it can.
	static String invalid(Misheard m) {
		if (m == null || m.heardKey().isEmpty()) {
			return "heard names the words the recognizer writes, and reads what was said";
		}
		String reads = m.getReads().trim();
		if (m.heardKey().length() > MAX_WORDS || reads.length() > MAX_WORDS) {
			return "heard and reads are at most " + MAX_WORDS + " characters";
		}
		if (m.heardKey().equals(String.join(" ", new Misheard(reads, "x").heardWords()))) {
			return "reads is the same as heard";
		}
		String language = m.getLanguage();
		if (language != null && !language.trim().isEmpty()
				&& !language.trim().matches("\\*|[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) {
			return "language is a tag such as en or es-MX, or * for every language";
		}
		if (m.getNote() != null && m.getNote().length() > MAX_NOTE) {
			return "the note is at most " + MAX_NOTE + " characters";
		}
		return null;
	}

	private static AccessDecision decide(SubjectAttributes caller) {
		return RecordingsAPI.evaluator().evaluate(caller, DataPermission.MISHEARD, Collections.emptyMap());
	}

	private static MisheardStore store() {
		return new MisheardStore(RecordingsAPI.catalogDataSource());
	}

	private static String describe(Misheard m) {
		return m.getId() + " " + m.heardKey() + " -> " + m.getReads().trim() + " [" + m.getLanguage()
				+ "]";
	}

	private static Response duplicate(Misheard m) {
		return error(Response.Status.CONFLICT, "\"" + m.heardKey() + "\" is already on the list for that language");
	}

	private static Response forbidden() {
		return error(Response.Status.FORBIDDEN, "editing the misheard list takes phi:misheard");
	}

	private static Response unavailable(SQLException e) {
		SettingsManager.getSipLogger().warning("recordings: the misheard list could not be reached: " + e);
		return error(Response.Status.SERVICE_UNAVAILABLE, "the misheard list could not be reached");
	}

	private static Response error(Response.Status status, String why) {
		return Response.status(status).entity(Collections.singletonMap("error", why)).type(MediaType.APPLICATION_JSON)
				.build();
	}
}
