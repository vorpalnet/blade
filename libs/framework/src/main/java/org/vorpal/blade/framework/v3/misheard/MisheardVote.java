package org.vorpal.blade.framework.v3.misheard;

import java.io.Serializable;
import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/// One reviewer's mark on one call: these words, as the recognizer wrote them,
/// were misheard, and should read so. A row of `BLADE_MISHEARD_VOTE`; a reviewer
/// has one vote per call and heard words, and marking again changes it.
@JsonIgnoreProperties(ignoreUnknown = true)
public class MisheardVote implements Serializable {
	private static final long serialVersionUID = 1L;

	private String id;
	private String heard;
	private String reads;
	private String language = Misheard.ANY_LANGUAGE;
	private String conversation;
	private String reviewer;
	private Instant created;

	public MisheardVote() {
	}

	public MisheardVote(String heard, String reads, String language, String conversation, String reviewer) {
		this.heard = heard;
		this.reads = reads;
		this.language = language;
		this.conversation = conversation;
		this.reviewer = reviewer;
	}

	public String getId() {
		return id;
	}

	public void setId(String id) {
		this.id = id;
	}

	public String getHeard() {
		return heard;
	}

	public void setHeard(String heard) {
		this.heard = heard;
	}

	public String getReads() {
		return reads;
	}

	public void setReads(String reads) {
		this.reads = reads;
	}

	public String getLanguage() {
		return language;
	}

	public void setLanguage(String language) {
		this.language = language;
	}

	public String getConversation() {
		return conversation;
	}

	public void setConversation(String conversation) {
		this.conversation = conversation;
	}

	public String getReviewer() {
		return reviewer;
	}

	public void setReviewer(String reviewer) {
		this.reviewer = reviewer;
	}

	@JsonIgnore
	public Instant getCreated() {
		return created;
	}

	@JsonIgnore
	public void setCreated(Instant created) {
		this.created = created;
	}

	public String getCreatedUtc() {
		return created == null ? null : created.toString();
	}
}
