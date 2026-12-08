package org.vorpal.blade.applications.recordings;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.DefaultValue;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.applications.recordings.AnnotationStore.Annotation;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.media.RecordingArchive;
import org.vorpal.blade.framework.v3.media.manifest.Redactor;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// Comments and suggested corrections on a recording's transcript, as a word
/// processor keeps them: anchored to words, threaded, resolved and reopened.
///
/// Reading them takes `phi:transcript`, the permission the words they sit on take.
/// Writing takes `phi:annotate`. The author alone edits or deletes their own; anyone
/// who may annotate may reply, resolve and reopen. Every write is an access record,
/// as a listen is.
///
/// Visibility is the author's choice per thread: private (the author), a group the
/// author belongs to, or everyone who may read the transcript. A reply takes its
/// thread's. A comment can quote a card number, so the quote and the text are
/// masked for a reader without `phi:unredact`, as the transcript is.
///
/// Writes accept only `application/json`. A page on another site can post a form to
/// this one with the reviewer's session; it cannot post JSON without a preflight the
/// browser refuses.
@Path("recordings/{id}/annotations")
public class AnnotationsAPI {

	static final int MAX_BODY = 4000;
	static final int MAX_QUOTE = 1000;

	private static final ObjectMapper JSON = new ObjectMapper();

	@Context
	private HttpServletRequest request;

	/// The annotations this caller may see on one recording, with what they may do.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response list(@PathParam("id") String id,
			@QueryParam("verbatim") @DefaultValue("false") boolean verbatim) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		AccessDecision read = RecordingsAPI.evaluator().evaluate(caller, DataPermission.TRANSCRIPT, attributes);
		RecordingsAPI.publish(request, caller, read, "annotations", id);
		if (!read.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		if (verbatim) {
			AccessDecision reveal = RecordingsAPI.evaluator().evaluate(caller, DataPermission.UNREDACT, attributes);
			RecordingsAPI.publish(request, caller, reveal, "annotations-verbatim", id);
			if (!reveal.isAllowed()) {
				return Response.status(Response.Status.FORBIDDEN).build();
			}
		}
		try {
			List<Annotation> all = store().of(TranscriptView.conversationOf(id));
			Redactor redactor = verbatim ? Redactor.none() : Redactor.defaults();
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("me", caller.name());
			body.put("groups", caller.groups());
			body.put("canAnnotate",
					RecordingsAPI.evaluator().evaluate(caller, DataPermission.ANNOTATE, attributes).isAllowed());
			List<Map<String, Object>> out = new ArrayList<>();
			for (Annotation a : visibleTo(caller, all)) {
				out.add(view(a, redactor));
			}
			body.put("annotations", out);
			return Response.ok(body).build();
		} catch (SQLException e) {
			return failed("read", id, e);
		}
	}

	/// A new comment or correction, or a reply when `thread` names one.
	@POST
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response create(@PathParam("id") String id, String json) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		JsonNode in;
		try {
			in = JSON.readTree(json);
		} catch (Exception e) {
			return bad("the request is not JSON");
		}
		if (in == null || !in.isObject()) {
			return bad("the request is not a JSON object");
		}
		try {
			AnnotationStore store = store();
			String conversation = TranscriptView.conversationOf(id);
			Annotation root = null;
			String thread = text(in, "thread");
			if (thread != null) {
				root = store.get(thread);
				if (root == null || root.deleted != null || !root.conversation.equals(conversation)
						|| root.thread != null || !visible(caller, root)) {
					return Response.status(Response.Status.NOT_FOUND).build();
				}
			}
			Annotation a = new Annotation();
			String problem = fill(a, in, root, caller);
			if (problem != null) {
				return bad(problem);
			}
			AccessDecision write = RecordingsAPI.evaluator().evaluate(caller, DataPermission.ANNOTATE, attributes);
			a.id = UUID.randomUUID().toString();
			RecordingsAPI.publish(request, caller, write, (root == null) ? "annotate-create" : "annotate-reply",
					id + "#" + a.id);
			if (!write.isAllowed()) {
				return Response.status(Response.Status.FORBIDDEN).build();
			}
			a.conversation = conversation;
			a.author = caller.name();
			a.created = Instant.now();
			store.insert(a);
			return Response.status(Response.Status.CREATED).entity(view(a, Redactor.none())).build();
		} catch (SQLException e) {
			return failed("write", id, e);
		}
	}

	/// The author changes their own text.
	@PUT
	@Path("{annotation}")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response edit(@PathParam("id") String id, @PathParam("annotation") String annotation, String json) {
		String body;
		try {
			JsonNode in = JSON.readTree(json);
			body = (in == null) ? null : text(in, "body");
		} catch (Exception e) {
			return bad("the request is not JSON");
		}
		if (body == null || body.length() > MAX_BODY) {
			return bad("body is required, at most " + MAX_BODY + " characters");
		}
		String text = body;
		return act(id, annotation, "annotate-edit", true, (store, a, who) -> store.edit(a.id, text, Instant.now()));
	}

	/// Mark a thread done. It stays, shown as resolved, until it is reopened.
	@POST
	@Path("{annotation}/resolve")
	@Consumes(MediaType.APPLICATION_JSON)
	public Response resolve(@PathParam("id") String id, @PathParam("annotation") String annotation) {
		return act(id, annotation, "annotate-resolve", false,
				(store, a, who) -> a.thread == null && store.resolve(a.id, who, Instant.now()));
	}

	@POST
	@Path("{annotation}/reopen")
	@Consumes(MediaType.APPLICATION_JSON)
	public Response reopen(@PathParam("id") String id, @PathParam("annotation") String annotation) {
		return act(id, annotation, "annotate-reopen", false, (store, a, who) -> a.thread == null && store.reopen(a.id));
	}

	/// The author removes their own; removing a thread's first comment removes its replies.
	@DELETE
	@Path("{annotation}")
	public Response delete(@PathParam("id") String id, @PathParam("annotation") String annotation) {
		return act(id, annotation, "annotate-delete", true, (store, a, who) -> store.delete(a.id, Instant.now()));
	}

	private interface Change {
		boolean apply(AnnotationStore store, Annotation a, String who) throws SQLException;
	}

	/// The checks every change to an existing annotation shares: it is on this
	/// recording, the caller can see it, holds `phi:annotate`, and for an edit or a
	/// delete wrote it. A refusal on authorship is recorded as a denial.
	private Response act(String id, String annotationId, String kind, boolean authorOnly, Change change) {
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = attributes(id);
		if (attributes == null) {
			return unavailable();
		}
		try {
			AnnotationStore store = store();
			Annotation a = store.get(annotationId);
			if (a == null || a.deleted != null || !a.conversation.equals(TranscriptView.conversationOf(id))) {
				return Response.status(Response.Status.NOT_FOUND).build();
			}
			Annotation root = (a.thread == null) ? a : store.get(a.thread);
			if (root == null || !visible(caller, root)) {
				return Response.status(Response.Status.NOT_FOUND).build();
			}
			AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.ANNOTATE, attributes);
			if (decision.isAllowed() && authorOnly && !a.author.equals(caller.name())) {
				decision = AccessDecision.deny(DataPermission.ANNOTATE, "only the author may change it");
			}
			RecordingsAPI.publish(request, caller, decision, kind, id + "#" + a.id);
			if (!decision.isAllowed()) {
				return Response.status(Response.Status.FORBIDDEN).build();
			}
			if (!change.apply(store, a, caller.name())) {
				return Response.status(Response.Status.CONFLICT).build();
			}
			return Response.noContent().build();
		} catch (SQLException e) {
			return failed(kind, id, e);
		}
	}

	/// Whether a thread's root is one this caller may see.
	static boolean visible(SubjectAttributes caller, Annotation root) {
		if (root.author != null && root.author.equals(caller.name())) {
			return true;
		}
		switch (root.visibility == null ? "" : root.visibility) {
		case AnnotationStore.PUBLIC:
			return true;
		case AnnotationStore.GROUP:
			return root.group != null && caller.groups().contains(root.group);
		default:
			return false;
		}
	}

	/// A tag: `#` and a run of letters, digits, `_` or `-`, not inside a word, so an
	/// address or `C#` is not one.
	private static final java.util.regex.Pattern TAG = java.util.regex.Pattern
			.compile("(?<![\\p{L}\\p{N}_#])#([\\p{L}\\p{N}_][\\p{L}\\p{N}_-]*)");

	/// The tags written in some annotations' bodies, lower case, without the `#`.
	static java.util.Set<String> tags(List<Annotation> annotations) {
		java.util.Set<String> out = new java.util.TreeSet<>();
		for (Annotation a : annotations) {
			if (a.body != null) {
				java.util.regex.Matcher m = TAG.matcher(a.body);
				while (m.find()) {
					out.add(m.group(1).toLowerCase(java.util.Locale.ROOT));
				}
			}
		}
		return out;
	}

	/// The tags on a call this caller may see: in the comments [#visibleTo] lets through.
	static java.util.Set<String> tagsVisibleTo(SubjectAttributes caller, String conversation) throws SQLException {
		return tags(visibleTo(caller, store().of(conversation)));
	}

	/// The roots the caller may see and the replies under them; a reply whose root is
	/// hidden or gone is hidden with it.
	static List<Annotation> visibleTo(SubjectAttributes caller, List<Annotation> all) {
		Map<String, Annotation> roots = new HashMap<>();
		for (Annotation a : all) {
			if (a.thread == null && visible(caller, a)) {
				roots.put(a.id, a);
			}
		}
		List<Annotation> out = new ArrayList<>();
		for (Annotation a : all) {
			if (roots.containsKey(a.thread == null ? a.id : a.thread)) {
				out.add(a);
			}
		}
		return out;
	}

	/// Fill a new annotation from the request. A reply copies its root's anchor and
	/// visibility, whatever the request says. Returns what is wrong, or null.
	static String fill(Annotation a, JsonNode in, Annotation root, SubjectAttributes caller) {
		a.body = text(in, "body");
		if (a.body == null || a.body.trim().isEmpty()) {
			return "body is required";
		}
		if (a.body.length() > MAX_BODY) {
			return "body is at most " + MAX_BODY + " characters";
		}
		if (root != null) {
			a.thread = root.id;
			a.kind = AnnotationStore.COMMENT;
			a.transcript = root.transcript;
			a.sequence = root.sequence;
			a.firstWord = root.firstWord;
			a.lastWord = root.lastWord;
			a.quote = root.quote;
			a.visibility = root.visibility;
			a.group = root.group;
			return null;
		}
		a.kind = upper(text(in, "kind"), AnnotationStore.COMMENT);
		if (!a.kind.equals(AnnotationStore.COMMENT) && !a.kind.equals(AnnotationStore.CORRECTION)) {
			return "kind is COMMENT or CORRECTION";
		}
		a.transcript = text(in, "transcript");
		if (a.transcript == null || !in.path("sequence").canConvertToLong()) {
			return "transcript and sequence name the line";
		}
		a.sequence = in.path("sequence").asLong();
		a.firstWord = in.path("firstWord").isInt() ? in.path("firstWord").asInt() : null;
		a.lastWord = in.path("lastWord").isInt() ? in.path("lastWord").asInt() : null;
		if ((a.firstWord == null) != (a.lastWord == null)
				|| (a.firstWord != null && (a.firstWord < 0 || a.lastWord < a.firstWord))) {
			return "firstWord and lastWord are both given, in order, or neither";
		}
		String quote = text(in, "quote");
		a.quote = (quote == null || quote.length() <= MAX_QUOTE) ? quote : quote.substring(0, MAX_QUOTE);
		a.visibility = upper(text(in, "visibility"), AnnotationStore.PRIVATE);
		switch (a.visibility) {
		case AnnotationStore.PRIVATE:
		case AnnotationStore.PUBLIC:
			a.group = null;
			return null;
		case AnnotationStore.GROUP:
			a.group = text(in, "group");
			return (a.group != null && caller.groups().contains(a.group)) ? null
					: "a group annotation names a group you belong to";
		default:
			return "visibility is PRIVATE, GROUP or PUBLIC";
		}
	}

	/// The wire form, with the quote and text masked as the transcript is.
	static Map<String, Object> view(Annotation a, Redactor redactor) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("id", a.id);
		m.put("transcript", a.transcript);
		m.put("sequence", a.sequence);
		if (a.firstWord != null) {
			m.put("firstWord", a.firstWord);
			m.put("lastWord", a.lastWord);
		}
		if (a.quote != null) {
			m.put("quote", Redactor.mask(a.quote, redactor.find(a.quote)));
		}
		m.put("kind", a.kind);
		m.put("body", Redactor.mask(a.body, redactor.find(a.body)));
		if (a.thread != null) {
			m.put("thread", a.thread);
		}
		m.put("author", a.author);
		m.put("visibility", a.visibility);
		if (a.group != null) {
			m.put("group", a.group);
		}
		m.put("created", String.valueOf(a.created));
		if (a.edited != null) {
			m.put("edited", a.edited.toString());
		}
		if (a.resolved != null) {
			m.put("resolved", a.resolved.toString());
			m.put("resolvedBy", a.resolvedBy);
		}
		return m;
	}

	private static String text(JsonNode in, String field) {
		JsonNode v = in.get(field);
		return (v == null || v.isNull()) ? null : v.asText();
	}

	private static String upper(String v, String otherwise) {
		return (v == null || v.trim().isEmpty()) ? otherwise : v.trim().toUpperCase(java.util.Locale.ROOT);
	}

	/// The recording's attributes, or null when no archive is configured to say
	/// whose it is: without them no rule can be evaluated.
	private static Map<String, String> attributes(String id) {
		RecordingArchive archive = RecordingArchive.installed();
		return (archive == null) ? null : RecordingsAPI.attributesOf(archive, id);
	}

	private static AnnotationStore store() {
		return new AnnotationStore(RecordingsServlet.settings().getCatalogDataSource());
	}

	private static Response unavailable() {
		return Response.status(Response.Status.SERVICE_UNAVAILABLE)
				.entity("{\"error\":\"no recording archive is configured\"}").type(MediaType.APPLICATION_JSON).build();
	}

	private static Response bad(String why) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", why);
		return Response.status(Response.Status.BAD_REQUEST).entity(body).type(MediaType.APPLICATION_JSON).build();
	}

	private static Response failed(String what, String id, SQLException e) {
		SettingsManager.getSipLogger().warning("recordings: annotations " + what + " failed for " + id + ": " + e);
		return Response.serverError().entity("{\"error\":\"the annotations could not be reached\"}")
				.type(MediaType.APPLICATION_JSON).build();
	}
}
