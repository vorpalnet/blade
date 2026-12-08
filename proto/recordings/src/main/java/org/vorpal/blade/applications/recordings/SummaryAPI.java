package org.vorpal.blade.applications.recordings;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.PUT;
import javax.ws.rs.QueryParam;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.media.RecordingArchive;
import org.vorpal.blade.framework.v3.media.manifest.ConversationManifest;
import org.vorpal.blade.framework.v3.media.manifest.ManifestArchive;
import org.vorpal.blade.framework.v3.media.manifest.TranscriptArchive;
import org.vorpal.blade.framework.v3.media.manifest.TranscriptRef;
import org.vorpal.blade.framework.v3.media.manifest.Utterance;
import org.vorpal.blade.framework.v3.security.AccessDecision;
import org.vorpal.blade.framework.v3.security.DataPermission;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// A short summary of a call, written by an in-network model from the redacted
/// transcript, and editable by a person.
///
/// The model is sent the words a reader without `phi:unredact` sees, so a protected
/// value never reaches it and cannot appear in what it writes. Reading the summary
/// takes `phi:transcript`, as reading the words does, and is an access record of its
/// own.
///
/// The first read writes the model's draft and keeps it ([SummaryStore]); later
/// reads return what is kept, so the model runs once a call. A holder of
/// `phi:annotate` may rewrite it: the edit is a new version, the draft stays, and
/// `history=true` lists every version with who wrote it. A summary is a reading of
/// the call, not part of the record, and the page says so. Without the summary
/// table (migration `013-call-summaries`) a summary is written on every request and
/// cannot be edited.
@Path("recordings/{id}/summary")
public class SummaryAPI {

	static final int MAX_TOKENS = 220;

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	static final String INSTRUCTIONS = "You summarize recorded phone calls for a quality reviewer. Write three to five "
			+ "short sentences: why the caller called, what was said or agreed, and anything left unresolved. Use only "
			+ "what the transcript says. Words in square brackets, such as [number], were removed for privacy; never "
			+ "guess them.";

	@Context
	private HttpServletRequest request;

	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response summary(@PathParam("id") String id, @QueryParam("history") boolean history) {
		RecordingsSettings settings = RecordingsServlet.settings();
		RecordingArchive archive = RecordingArchive.installed();
		ManifestArchive manifests = ManifestArchive.installed();
		TranscriptArchive transcripts = TranscriptArchive.installed();
		if (archive == null || manifests == null || transcripts == null) {
			return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
		}
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = RecordingsAPI.attributesOf(archive, id);
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.TRANSCRIPT, attributes);
		RecordingsAPI.publish(request, caller, decision, "summary", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		String conversation = TranscriptView.conversationOf(id);
		boolean canEdit = RecordingsAPI.evaluator().evaluate(caller, DataPermission.ANNOTATE, attributes).isAllowed();
		SummaryStore store = new SummaryStore(settings.getCatalogDataSource());
		List<SummaryStore.Version> versions = null;
		try {
			versions = store.of(conversation);
		} catch (SQLException e) {
			SettingsManager.getSipLogger().warning("recordings: summaries are not kept (" + e.getMessage()
					+ "); is migration 013-call-summaries applied?");
		}
		if (versions != null && !versions.isEmpty()) {
			return Response.ok(body(versions, history, versions != null && canEdit, null)).build();
		}
		String url = settings.getSummaryUrl();
		if (url == null || url.isEmpty()) {
			return Response.status(Response.Status.NOT_FOUND).build();
		}
		try {
			ConversationManifest manifest = manifests.get(conversation);
			if (manifest == null) {
				return Response.status(Response.Status.NOT_FOUND).build();
			}
			Map<String, List<Utterance>> utterances = new LinkedHashMap<>();
			for (TranscriptRef ref : manifest.getTranscripts()) {
				if (ref.getObject() != null && ref.getObject().endsWith("/")) {
					utterances.put(ref.getId(), transcripts.read(conversation, ref.getId()));
				}
			}
			String text = transcript(TranscriptView.of(manifest, utterances, false, RecordingsAPI.misheard()));
			if (text.isEmpty()) {
				Map<String, Object> body = new LinkedHashMap<>();
				body.put("summary", "");
				body.put("note", "the transcript is empty");
				return Response.ok(body).build();
			}
			long start = System.nanoTime();
			JsonNode reply = ask(url, settings.getSummarySlot(), text);
			String summary = answer(reply);
			String model = modelName(reply.path("model").asText(null));
			long millis = (System.nanoTime() - start) / 1_000_000L;
			SummaryStore.Version draft = new SummaryStore.Version();
			draft.conversation = conversation;
			draft.text = summary;
			draft.source = SummaryStore.MODEL;
			draft.author = (model == null) ? "model" : model;
			draft.created = Instant.now();
			if (versions != null) {
				try {
					draft = store.add(conversation, summary, SummaryStore.MODEL, draft.author, draft.created);
				} catch (SQLException e) {
					SettingsManager.getSipLogger().warning("recordings: the summary of " + id + " was not kept: " + e);
					versions = null;
				}
			}
			List<SummaryStore.Version> one = new ArrayList<>();
			one.add(draft);
			Map<String, Object> body = body(one, history, versions != null && canEdit, millis);
			return Response.ok(body).build();
		} catch (IOException e) {
			SettingsManager.getSipLogger().warning("recordings: no summary for " + id + ": " + e);
			return Response.status(Response.Status.BAD_GATEWAY)
					.entity("{\"error\":\"the summary could not be written\"}").type(MediaType.APPLICATION_JSON).build();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
		}
	}

	/// A person rewrites the summary: `{"text": "..."}`. Takes `phi:annotate`; the
	/// model's draft and every earlier edit are kept.
	@PUT
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response edit(@PathParam("id") String id, String json) {
		JsonNode in;
		try {
			in = JSON.readTree(json);
		} catch (IOException e) {
			in = null;
		}
		RecordingsSettings settings = RecordingsServlet.settings();
		RecordingArchive archive = RecordingArchive.installed();
		if (archive == null) {
			return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
		}
		SubjectAttributes caller = RecordingsAPI.caller(request);
		Map<String, String> attributes = RecordingsAPI.attributesOf(archive, id);
		AccessDecision decision = RecordingsAPI.evaluator().evaluate(caller, DataPermission.ANNOTATE, attributes);
		RecordingsAPI.publish(request, caller, decision, "summary-edit", id);
		if (!decision.isAllowed()) {
			return Response.status(Response.Status.FORBIDDEN).build();
		}
		String text = (in == null) ? "" : in.path("text").asText("").trim();
		if (text.isEmpty() || text.length() > SummaryStore.MAX_TEXT) {
			return Response.status(Response.Status.BAD_REQUEST)
					.entity("{\"error\":\"text is required, at most " + SummaryStore.MAX_TEXT + " characters\"}")
					.type(MediaType.APPLICATION_JSON).build();
		}
		String conversation = TranscriptView.conversationOf(id);
		SummaryStore store = new SummaryStore(settings.getCatalogDataSource());
		try {
			store.add(conversation, text, SummaryStore.PERSON, caller.name(), Instant.now());
			return Response.ok(body(store.of(conversation), false, true, null)).build();
		} catch (SQLException e) {
			SettingsManager.getSipLogger().warning("recordings: the summary of " + id + " could not be saved: " + e);
			return Response.status(Response.Status.SERVICE_UNAVAILABLE)
					.entity("{\"error\":\"summaries are not kept here\"}").type(MediaType.APPLICATION_JSON).build();
		}
	}

	/// The summary is the newest version; the model's draft is named when a person
	/// changed it.
	static Map<String, Object> body(List<SummaryStore.Version> versions, boolean history, boolean canEdit, Long millis) {
		SummaryStore.Version now = versions.get(versions.size() - 1);
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("summary", now.text);
		body.put("source", now.source);
		body.put("author", now.author);
		body.put("written", now.created == null ? null : now.created.toString());
		for (SummaryStore.Version v : versions) {
			if (SummaryStore.MODEL.equals(v.source)) {
				body.put("model", v.author);
			}
		}
		if (millis != null) {
			body.put("millis", millis);
		}
		body.put("edits", versions.stream().filter(v -> SummaryStore.PERSON.equals(v.source)).count());
		body.put("canEdit", canEdit);
		if (history) {
			List<Map<String, Object>> all = new ArrayList<>();
			for (SummaryStore.Version v : versions) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("summary", v.text);
				m.put("source", v.source);
				m.put("author", v.author);
				m.put("written", v.created == null ? null : v.created.toString());
				all.add(m);
			}
			body.put("history", all);
		}
		return body;
	}

	/// The redacted lines in time order, one `party: words` per line.
	@SuppressWarnings("unchecked")
	static String transcript(Map<String, Object> view) {
		List<Map<String, Object>> lines = new ArrayList<>();
		Object ts = view.get("transcripts");
		if (ts instanceof List) {
			for (Object t : (List<Object>) ts) {
				Object us = ((Map<String, Object>) t).get("utterances");
				if (us instanceof List) {
					lines.addAll((List<Map<String, Object>>) us);
				}
			}
		}
		lines.sort((a, b) -> Long.compare(millis(a.get("startMillis")), millis(b.get("startMillis"))));
		StringBuilder out = new StringBuilder();
		for (Map<String, Object> u : lines) {
			Object words = u.get("text");
			if (words != null && !words.toString().trim().isEmpty()) {
				out.append(u.get("party")).append(": ").append(words.toString().trim()).append('\n');
			}
		}
		return out.toString();
	}

	private static long millis(Object v) {
		return (v instanceof Number) ? ((Number) v).longValue() : 0L;
	}

	/// The chat request: instructions, then the transcript, pinned to a slot when one is set.
	static ObjectNode request(String transcript, int slot) {
		ObjectNode req = JSON.createObjectNode();
		ArrayNode messages = req.putArray("messages");
		messages.addObject().put("role", "system").put("content", INSTRUCTIONS);
		messages.addObject().put("role", "user").put("content", "Transcript:\n" + transcript);
		req.put("max_tokens", MAX_TOKENS);
		req.put("temperature", 0.2);
		if (slot >= 0) {
			req.put("id_slot", slot);
		}
		return req;
	}

	/// The model's name without the server's file path or shard suffix.
	static String modelName(String reported) {
		if (reported == null) {
			return null;
		}
		String name = reported.substring(reported.lastIndexOf('/') + 1);
		return name.replaceAll("(-\\d{5}-of-\\d{5})?\\.gguf$", "");
	}

	static String answer(JsonNode reply) throws IOException {
		JsonNode content = reply.path("choices").path(0).path("message").path("content");
		if (!content.isTextual()) {
			throw new IOException("the model's reply had no text");
		}
		return content.asText().trim();
	}

	private static JsonNode ask(String url, int slot, String transcript) throws IOException, InterruptedException {
		HttpRequest req = HttpRequest.newBuilder(URI.create(url.replaceAll("/+$", "") + "/v1/chat/completions"))
				.timeout(Duration.ofSeconds(90)).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request(transcript, slot)))).build();
		HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
		if (res.statusCode() != 200) {
			throw new IOException("the model answered " + res.statusCode());
		}
		return JSON.readTree(res.body());
	}
}
