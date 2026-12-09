package org.vorpal.blade.applications.recordings;

import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Configuration;
import org.vorpal.blade.framework.v3.configuration.SchemaAbout;
import org.vorpal.blade.framework.v3.security.AccessPolicy;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Settings for the recordings review app: who may see and hear what.
///
/// The policy lives here rather than being read from the `security` app because
/// nothing yet distributes one policy across the admin tier. That is a known
/// gap, not a design: two apps enforcing two copies of a rule is exactly how
/// they come to disagree. `SECURITY.md` open item 3 is the same problem for the
/// JWT config, and both want the same answer.
@SchemaAbout(
		name = "Recordings",
		tagline = "Review & Access Control",
		description = "Who may list, hear, read or export call recordings. Every request is decided by the "
				+ "access policy below and recorded on the event bus, whichever way it goes. There is no "
				+ "'allow' default: an empty rule list refuses everything.")
public class RecordingsSettings extends Configuration implements Serializable, org.vorpal.blade.framework.v3.access.AccessSettings {
	private static final long serialVersionUID = 1L;

	private AccessPolicy access = new AccessPolicy();
	private String catalogDataSource = "jdbc/BladeAnalytics";
	private int misheardVotes = 3;
	private int misheardReviewers = 2;
	private int misheardSuspectCalls = 2;
	private String protectedValueKey = "";
	private String summaryUrl = "";
	private int summarySlot = -1;
	private java.util.List<EvaluationForm> forms = new java.util.ArrayList<>();

	@JsonPropertyDescription("Who may see, hear, export or unredact recordings. An ordered list; the first rule that is about this caller, about this recording, and grants the permission asked for decides. An empty list refuses everything; leaving access out keeps these rules, and access set to null leaves it to the WebLogic administrators.")
	public AccessPolicy getAccess() {
		return access;
	}

	@JsonPropertyDescription("JNDI name of the datasource holding the call catalog the blade-catalog application writes. "
			+ "Search reads it; listing and playback do not need it.")
	public String getCatalogDataSource() {
		return catalogDataSource;
	}

	public void setCatalogDataSource(String catalogDataSource) {
		this.catalogDataSource = catalogDataSource;
	}

	@JsonPropertyDescription("Reviewers' marks of the same misheard words, all reading the same, that put the "
			+ "entry on the misheard list by themselves. Default 3.")
	public int getMisheardVotes() {
		return misheardVotes;
	}

	public void setMisheardVotes(int misheardVotes) {
		this.misheardVotes = misheardVotes;
	}

	@JsonPropertyDescription("Different reviewers among those marks. Never fewer than 2, whatever is set: one person "
			+ "marking the same words on many calls is one opinion. Default 2.")
	public int getMisheardReviewers() {
		return misheardReviewers;
	}

	public void setMisheardReviewers(int misheardReviewers) {
		this.misheardReviewers = misheardReviewers;
	}

	@JsonPropertyDescription("The calls the recognizer must have been unsure of the same words on before reviewers "
			+ "are asked whether they are misheard. One call is a cough or an accent; the same words on several calls "
			+ "is a word the recognizer gets wrong. Counted among the calls the reviewer may read. Default 2.")
	public int getMisheardSuspectCalls() {
		return misheardSuspectCalls;
	}

	public void setMisheardSuspectCalls(int misheardSuspectCalls) {
		this.misheardSuspectCalls = Math.max(1, misheardSuspectCalls);
	}

	@JsonPropertyDescription("The same secret key blade-catalog uses to hash protected values. A search for a member "
			+ "id or card number hashes it here and matches the catalog's hashes; the value itself is stored nowhere. "
			+ "Empty disables that search.")
	public String getProtectedValueKey() {
		return protectedValueKey;
	}

	public void setProtectedValueKey(String protectedValueKey) {
		this.protectedValueKey = (protectedValueKey == null) ? "" : protectedValueKey;
	}

	public void setAccess(AccessPolicy access) {
		this.access = access; // null: no policy, the administrators' default (Access.defaultPolicy) (AccessSettings)
	}

	@JsonPropertyDescription("Base URL of an in-network llama.cpp server that writes the summary on a call's record "
			+ "view, e.g. http://10.1.1.211:8081. It is sent the redacted transcript only. Empty turns summaries off.")
	public String getSummaryUrl() {
		return summaryUrl;
	}

	public void setSummaryUrl(String summaryUrl) {
		this.summaryUrl = (summaryUrl == null) ? "" : summaryUrl.trim();
	}

	@JsonPropertyDescription("The llama.cpp slot the summary uses, so it never evicts a prompt another client keeps "
			+ "warm in a slot of its own. -1 lets the server choose, which is only safe on a server nothing else uses.")
	public int getSummarySlot() {
		return summarySlot;
	}

	public void setSummarySlot(int summarySlot) {
		this.summarySlot = summarySlot;
	}

	@JsonPropertyDescription("Quality forms evaluators score calls against: sections of weighted questions. An "
			+ "evaluation keeps a copy of the form it was scored on, so editing a form here changes no score given. "
			+ "Scoring takes phi:evaluate.")
	public java.util.List<EvaluationForm> getForms() {
		return forms;
	}

	public void setForms(java.util.List<EvaluationForm> forms) {
		this.forms = (forms == null) ? new java.util.ArrayList<>() : forms;
	}
}
