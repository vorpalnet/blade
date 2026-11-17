package org.vorpal.blade.applications.callflow;

import org.vorpal.blade.framework.v3.configuration.SchemaAbout;

import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Configuration;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Settings for the Trace admin app: which engine node serves the source reads,
/// where recorded calls are read from, and where saved calls are kept.
@SchemaAbout(
		name = "Trace",
		tagline = "Which app in the chain misbehaved?",
		description = "Record a live SIP call across the whole BLADE app chain: arm a rule, place the "
				+ "call, and read the recording — every message each app sent and received, drawn as a "
				+ "sequence diagram and pinned to the exact source line that emitted it, the lambda-based "
				+ "callflow code that runs in this domain. The answer to \"which app in the chain "
				+ "misbehaved,\" down to the line — and shareable as a self-contained snapshot.")
public class CallflowSettings extends Configuration implements Serializable, org.vorpal.blade.framework.v3.access.GrantSettings {
	private static final long serialVersionUID = 1L;

	protected String sourceServer = null;
	protected String analyticsDataSource = "jdbc/BladeAnalytics";
	protected String savedTracesDirectory = SavedCalls.DEFAULT_DIRECTORY;
	protected java.util.List<org.vorpal.blade.framework.v3.access.Grant> grants = org.vorpal.blade.framework.v3.access.Access
			.defaultGrants(org.vorpal.blade.framework.v3.access.Grant::new);
	protected org.vorpal.blade.framework.v3.security.AccessPolicy access = org.vorpal.blade.framework.v3.access.Access
			.defaultPolicy();

	public CallflowSettings() {
	}

	@JsonPropertyDescription("Name of the server whose Source MBeans serve the gallery (e.g. 'engine0' — "
			+ "a node that carries no call traffic, so browsing never touches the busy engines). "
			+ "Unset: the first server name in lexicographic order is used.")
	public String getSourceServer() {
		return sourceServer;
	}

	public CallflowSettings setSourceServer(String sourceServer) {
		this.sourceServer = sourceServer;
		return this;
	}

	@JsonPropertyDescription("JNDI name of the analytics datasource holding recorded calls (the framework's "
			+ "callTraced events). Must be targeted at the AdminServer so this admin app can look it up.")
	public String getAnalyticsDataSource() {
		return analyticsDataSource;
	}

	public CallflowSettings setAnalyticsDataSource(String analyticsDataSource) {
		this.analyticsDataSource = (analyticsDataSource == null || analyticsDataSource.isEmpty())
				? "jdbc/BladeAnalytics" : analyticsDataSource;
		return this;
	}

	@JsonPropertyDescription("Who sees which calls: one entry per group, the same grants the dashboard takes. "
			+ "A viewer sees the union of their groups' grants, and a viewer in none sees nothing. Calls are shown "
			+ "by domain, tenant and department. 'platform' does not apply here. It starts with the WebLogic admin "
			+ "roles seeing every call; an empty list shows no one any call, and null shows every call to everyone "
			+ "signed in. What may be read in a call is 'access', not a grant.")
	public java.util.List<org.vorpal.blade.framework.v3.access.Grant> getGrants() {
		return grants;
	}

	public CallflowSettings setGrants(java.util.List<org.vorpal.blade.framework.v3.access.Grant> grants) {
		this.grants = grants; // null: no grants, every call shows (GrantSettings)
		return this;
	}

	@JsonPropertyDescription("Who may read what was said in the calls they see: SIP message text, and the "
			+ "parties of recorded calls. Rules grant phi:transcript, and may match a call's domain, tenant and "
			+ "department. Searching recorded calls by number needs a rule with no match. The first rule that is "
			+ "about this viewer, about this call, and grants it decides; with none, the viewer sees each "
			+ "message's shape without its text.")
	public org.vorpal.blade.framework.v3.security.AccessPolicy getAccess() {
		return access;
	}

	public CallflowSettings setAccess(org.vorpal.blade.framework.v3.security.AccessPolicy access) {
		this.access = access; // null: no policy, which is open (AccessSettings)
		return this;
	}

	@JsonPropertyDescription("Directory on the AdminServer's host where saved calls are kept, one folder per "
			+ "call named for its Vorpal-ID. A leading ~ is the home of the user WebLogic runs as. "
			+ "Unset: ~/.blade/traces.")
	public String getSavedTracesDirectory() {
		return savedTracesDirectory;
	}

	public CallflowSettings setSavedTracesDirectory(String savedTracesDirectory) {
		this.savedTracesDirectory = (savedTracesDirectory == null || savedTracesDirectory.isEmpty())
				? SavedCalls.DEFAULT_DIRECTORY : savedTracesDirectory;
		return this;
	}
}
