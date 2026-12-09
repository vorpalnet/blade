package org.vorpal.blade.framework.v3.misheard;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// One word or phrase the recognizer gets wrong: what it writes (`heard`) and
/// what was said (`reads`), such as "who mira" for "Humira". A row of
/// `BLADE_MISHEARD`. The media server applies the published entries to every
/// line it recognizes ([MisheardFile]).
///
/// `language` is a language tag (`en`, `es`, `es-MX`) or `*` for every language.
/// An entry for a bare language applies to every region of it; one with a region
/// only to that region.
@JsonIgnoreProperties(ignoreUnknown = true)
public class Misheard implements Serializable {
	private static final long serialVersionUID = 1L;

	/// The language of an entry that applies to every language.
	public static final String ANY_LANGUAGE = "*";
	/// In use: servers load it.
	public static final String PUBLISHED = "PUBLISHED";
	/// Reviewers voted for it, yet it did not publish by itself (their readings
	/// disagree, or the words are everyday words): it waits for a person.
	public static final String HELD = "HELD";

	private String id;
	private String heard;
	private String reads;
	private String language = ANY_LANGUAGE;
	private String note;
	private Instant created;
	private String createdBy;
	private String state = PUBLISHED;
	private Instant published;
	private String publishedBy;

	public Misheard() {
	}

	public Misheard(String heard, String reads) {
		this.heard = heard;
		this.reads = reads;
	}

	public Misheard(String heard, String reads, String language) {
		this(heard, reads);
		this.language = language;
	}

	public String getId() {
		return id;
	}

	public void setId(String id) {
		this.id = id;
	}

	@JsonPropertyDescription("What the recognizer writes, one or more words, e.g. who mira. Case and punctuation are ignored.")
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

	@JsonPropertyDescription("A language tag such as en or es, or * for every language.")
	public String getLanguage() {
		return language;
	}

	public void setLanguage(String language) {
		this.language = language;
	}

	public String getNote() {
		return note;
	}

	public void setNote(String note) {
		this.note = note;
	}

	/// When the entry was added. Not a JSON property: a BLADE API's mapper writes
	/// no java.time types; [#getCreatedUtc] is the JSON form.
	@JsonIgnore
	public Instant getCreated() {
		return created;
	}

	@JsonIgnore
	public void setCreated(Instant created) {
		this.created = created;
	}

	/// When the entry was added, ISO-8601 UTC, for JSON.
	public String getCreatedUtc() {
		return created == null ? null : created.toString();
	}

	public String getCreatedBy() {
		return createdBy;
	}

	public void setCreatedBy(String createdBy) {
		this.createdBy = createdBy;
	}

	@JsonPropertyDescription("PUBLISHED (servers use it) or HELD (waiting for a person).")
	public String getState() {
		return state;
	}

	public void setState(String state) {
		this.state = state;
	}

	@JsonIgnore
	public Instant getPublished() {
		return published;
	}

	@JsonIgnore
	public void setPublished(Instant published) {
		this.published = published;
	}

	/// When the entry was published, ISO-8601 UTC, for JSON.
	public String getPublishedUtc() {
		return published == null ? null : published.toString();
	}

	/// Who published it: a person, or the reviewers whose votes did.
	public String getPublishedBy() {
		return publishedBy;
	}

	public void setPublishedBy(String publishedBy) {
		this.publishedBy = publishedBy;
	}

	/// The heard words as the list compares them; empty when the entry is unusable
	/// (no heard words, or nothing it reads as).
	@JsonIgnore
	public List<String> heardWords() {
		List<String> out = new ArrayList<>();
		if (heard != null && reads != null && !reads.trim().isEmpty()) {
			for (String w : heard.trim().split(MisheardList.SEPARATOR)) {
				String n = norm(w);
				if (!n.isEmpty()) {
					out.add(n);
				}
			}
		}
		return out;
	}

	/// The heard words as stored: normalized and single spaced, so "Who  Mira," and
	/// "who mira" are the same entry. Words split where [MisheardList] splits a line,
	/// so "doc's" is the two words "doc s" and matches "doc's" in a transcript.
	@JsonIgnore
	public String heardKey() {
		return String.join(" ", heardWords());
	}

	/// A word as the list compares it: lower case, without punctuation at its edges.
	/// A protected value's bracketed tag keeps its brackets, so `[number]` never
	/// equals `number`.
	public static String norm(String word) {
		return word == null ? ""
				: word.toLowerCase(Locale.ROOT).replaceAll("^[^\\p{L}\\p{M}\\p{N}\\[]+|[^\\p{L}\\p{M}\\p{N}\\]]+$", "");
	}
}
