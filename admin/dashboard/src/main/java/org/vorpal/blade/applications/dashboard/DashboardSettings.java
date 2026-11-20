package org.vorpal.blade.applications.dashboard;

import org.vorpal.blade.framework.v3.net.NetworkSite;
import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Configuration;
import org.vorpal.blade.framework.v3.configuration.SchemaAbout;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Settings for the Dashboard.
///
/// `@SchemaAbout` puts the launcher card on the Admin Portal deck; the portal
/// reads `title` / `x-tagline` / `description` from this class's generated
/// schema.
@SchemaAbout(
		name = "Dashboard",
		tagline = "Live cluster health and call analytics",
		description = "One pane of glass for OCCAS and BLADE: node state, sessions and throughput read from the runtime MBeans, and call trends drawn from the analytics reporting views. The operational view the Remote Console never gave you.")
public class DashboardSettings extends Configuration implements Serializable, org.vorpal.blade.framework.v3.access.GrantSettings {

	private static final long serialVersionUID = 1L;

	private int defaultDays = 7;
	private java.util.List<Integer> ranges = new java.util.ArrayList<>(java.util.Arrays.asList(1, 7, 30));
	private String analyticsDataSource = "jdbc/BladeAnalytics";
	private int heapHighPercent = 85;
	private int metaspaceGrowthPercent = 25;
	private int metaspaceCeilingPercent = 75;
	private int certificateWarningDays = 30;
	private int capacityCallsPerSecond;
	private int capacitySessions;
	private String engineBaseUrl;
	private NotifySettings notify = new NotifySettings();
	private int healthyPercent = 90;
	private int unhealthyPercent = 60;
	private int leakHours = 24;
	private int flapDowns = 3;
	private int flapWindowMinutes = 60;
	private int splitCallSeconds = 60;
	private int sampleFreshMinutes = 3;
	private int liveRefreshSeconds = 5;
	private int analyticsRefreshSeconds = 60;
	private int cacheMinutes = 5;
	private java.util.List<DashboardGrant> grants = org.vorpal.blade.framework.v3.access.Access
			.defaultGrants(DashboardGrant::new);
	private org.vorpal.blade.framework.v3.security.AccessPolicy access = org.vorpal.blade.framework.v3.access.Access
			.defaultPolicy();
	private java.util.List<NetworkSite> sites = new java.util.ArrayList<>();
	private int networkWindowMinutes = 15;
	private int networkFailingCalls = 3;
	private String geoIpFile = "geoip/dbip-city-lite.mmdb";
	private String geoAsnFile = "geoip/dbip-asn-lite.mmdb";

	/// The longest range a request may ask for, in days.
	static final int MAX_RANGE_DAYS = 400;

	@JsonPropertyDescription("The range, in days, a viewer starts on: the board's first range button, the report pages' first choice, and what a data request covers when it names none. A viewer's own last choice, kept in their browser, overrides it while it is still one of the ranges. Default 7.")
	public int getDefaultDays() {
		return defaultDays;
	}

	public void setDefaultDays(int defaultDays) {
		this.defaultDays = Math.max(1, Math.min(MAX_RANGE_DAYS, defaultDays));
	}

	@JsonPropertyDescription("The ranges a viewer can choose, in days, shortest first: one button each on the board, labelled \"Last day\" for 1 and \"N days\" otherwise. The default range is always among them. Default [1, 7, 30].")
	public java.util.List<Integer> getRanges() {
		java.util.TreeSet<Integer> set = new java.util.TreeSet<>();
		if (ranges != null) {
			for (Integer d : ranges) {
				if (d != null && d >= 1 && d <= MAX_RANGE_DAYS) {
					set.add(d);
				}
			}
		}
		set.add(defaultDays);
		return new java.util.ArrayList<>(set);
	}

	public void setRanges(java.util.List<Integer> ranges) {
		this.ranges = ranges;
	}

	@JsonPropertyDescription("JNDI name of the analytics datasource the charts query. Must be targeted at the AdminServer as well as the engine tier so this admin app can look it up.")
	public String getAnalyticsDataSource() {
		return analyticsDataSource;
	}

	public void setAnalyticsDataSource(String analyticsDataSource) {
		this.analyticsDataSource = (analyticsDataSource == null || analyticsDataSource.isEmpty())
				? "jdbc/BladeAnalytics" : analyticsDataSource;
	}

	@JsonPropertyDescription("Heap use, in percent, at which a server's heap reads \"high\" on the board.")
	public int getHeapHighPercent() {
		return heapHighPercent;
	}

	public void setHeapHighPercent(int heapHighPercent) {
		this.heapHighPercent = clamp(heapHighPercent, 1, 100);
	}

	@JsonPropertyDescription("Who hears about trouble without watching the board: webhooks and email, and which kinds.")
	public NotifySettings getNotify() {
		return notify;
	}

	public void setNotify(NotifySettings notify) {
		this.notify = notify == null ? new NotifySettings() : notify;
	}

	@JsonPropertyDescription("New calls per second one engine was measured to carry in a load test (TODO: the event-bus load tests). Servers › Headroom sets each engine's busiest minute against it; 0 until measured.")
	public int getCapacityCallsPerSecond() {
		return capacityCallsPerSecond;
	}

	public void setCapacityCallsPerSecond(int capacityCallsPerSecond) {
		this.capacityCallsPerSecond = Math.max(0, capacityCallsPerSecond);
	}

	@JsonPropertyDescription("Calls one engine was measured to hold at once. Servers › Headroom sets each engine's most against it; 0 until measured.")
	public int getCapacitySessions() {
		return capacitySessions;
	}

	public void setCapacitySessions(int capacitySessions) {
		this.capacitySessions = Math.max(0, capacitySessions);
	}

	@JsonPropertyDescription("The engine tier's address as a browser reaches it, e.g. \"https://apps.example_co.net\": a proxy or load balancer in front of the engines, or an engine's own HTTPS port. The rail opens an application that runs on the engines, not on this server, at <engineBaseUrl>/<context root>. Unset, such an application opens on this server's address, where nothing serves it. The API Explorer has the same setting.")
	public String getEngineBaseUrl() {
		return engineBaseUrl;
	}

	public void setEngineBaseUrl(String engineBaseUrl) {
		String url = engineBaseUrl == null ? null : engineBaseUrl.trim();
		while (url != null && url.endsWith("/")) {
			url = url.substring(0, url.length() - 1);
		}
		this.engineBaseUrl = url == null || url.isEmpty() ? null : url;
	}

	@JsonPropertyDescription("How many times an endpoint or trunk must go down on one server, within flapWindowMinutes, to be raised as flapping under Operations › Issues. Unlike a down, which clears when it comes back, flapping stays until an admin clears it. Three, so one planned restart is not taken for flapping.")
	public int getFlapDowns() {
		return flapDowns;
	}

	public void setFlapDowns(int flapDowns) {
		this.flapDowns = clamp(flapDowns, 2, 100);
	}

	@JsonPropertyDescription("The window, in minutes, in which flapDowns downs make an endpoint or trunk flapping.")
	public int getFlapWindowMinutes() {
		return flapWindowMinutes;
	}

	public void setFlapWindowMinutes(int flapWindowMinutes) {
		this.flapWindowMinutes = clamp(flapWindowMinutes, 1, 24 * 60);
	}

	@JsonPropertyDescription("Days before a TLS certificate expires at which it is raised as a problem under Operations › Issues. The dashboard reads the certificate every HTTPS and SIP-TLS listener presents, once an hour.")
	public int getCertificateWarningDays() {
		return certificateWarningDays;
	}

	public void setCertificateWarningDays(int certificateWarningDays) {
		this.certificateWarningDays = clamp(certificateWarningDays, 1, 365);
	}

	@JsonPropertyDescription("Growth of a server's metaspace, in percent, since the dashboard first saw it after its start, at which Servers › Apps recommends restarting it. Every redeploy loads an application's classes again, and copies an old deployment still holds are freed only by a restart.")
	public int getMetaspaceGrowthPercent() {
		return metaspaceGrowthPercent;
	}

	public void setMetaspaceGrowthPercent(int metaspaceGrowthPercent) {
		this.metaspaceGrowthPercent = clamp(metaspaceGrowthPercent, 1, 1000);
	}

	@JsonPropertyDescription("Share of a server's metaspace ceiling (-XX:MaxMetaspaceSize), in percent, at which Servers › Apps recommends restarting it. At the ceiling the server stops loading classes: deploys and applications fail with OutOfMemoryError: Metaspace. A server with no ceiling is judged by growth alone.")
	public int getMetaspaceCeilingPercent() {
		return metaspaceCeilingPercent;
	}

	public void setMetaspaceCeilingPercent(int metaspaceCeilingPercent) {
		this.metaspaceCeilingPercent = clamp(metaspaceCeilingPercent, 1, 100);
	}

	@JsonPropertyDescription("Share of calls, in percent, that must end completed for a place on the map to read healthy. Between this and unhealthyPercent the colour runs from healthy to unhealthy.")
	public int getHealthyPercent() {
		return healthyPercent;
	}

	public void setHealthyPercent(int healthyPercent) {
		this.healthyPercent = clamp(healthyPercent, 1, 100);
	}

	@JsonPropertyDescription("Share of calls, in percent, ending completed at or below which a place on the map reads unhealthy.")
	public int getUnhealthyPercent() {
		return unhealthyPercent;
	}

	public void setUnhealthyPercent(int unhealthyPercent) {
		this.unhealthyPercent = clamp(unhealthyPercent, 0, 99);
	}

	@JsonPropertyDescription("Hours a session may stay open before it counts as leaked rather than as a call in progress.")
	public int getLeakHours() {
		return leakHours;
	}

	public void setLeakHours(int leakHours) {
		this.leakHours = clamp(leakHours, 1, 24 * 30);
	}

	@JsonPropertyDescription("Seconds within which two calls with one Vorpal-ID are one call split in two, not the ID reused.")
	public int getSplitCallSeconds() {
		return splitCallSeconds;
	}

	public void setSplitCallSeconds(int splitCallSeconds) {
		this.splitCallSeconds = clamp(splitCallSeconds, 1, 3600);
	}

	@JsonPropertyDescription("Minutes a server's last sample stands for it. Past that, a domain read from its samples shows the server as gone quiet.")
	public int getSampleFreshMinutes() {
		return sampleFreshMinutes;
	}

	public void setSampleFreshMinutes(int sampleFreshMinutes) {
		this.sampleFreshMinutes = clamp(sampleFreshMinutes, 1, 60);
	}

	@JsonPropertyDescription("Seconds between the board's reads of this domain's servers and operations.")
	public int getLiveRefreshSeconds() {
		return liveRefreshSeconds;
	}

	public void setLiveRefreshSeconds(int liveRefreshSeconds) {
		this.liveRefreshSeconds = clamp(liveRefreshSeconds, 2, 300);
	}

	@JsonPropertyDescription("Seconds between the board's reads of the call analytics.")
	public int getAnalyticsRefreshSeconds() {
		return analyticsRefreshSeconds;
	}

	public void setAnalyticsRefreshSeconds(int analyticsRefreshSeconds) {
		this.analyticsRefreshSeconds = clamp(analyticsRefreshSeconds, 10, 3600);
	}

	@JsonPropertyDescription("Minutes a report's result is reused before the database is asked again. Every open board shares it.")
	public int getCacheMinutes() {
		return cacheMinutes;
	}

	public void setCacheMinutes(int cacheMinutes) {
		this.cacheMinutes = clamp(cacheMinutes, 0, 60);
	}

	@JsonPropertyDescription("Who sees which calls and servers: one entry per group. A viewer sees the union of their groups' grants, and a viewer in none sees nothing. It starts with the WebLogic admin roles seeing every call and server; an empty list shows no one anything, and null leaves them to the WebLogic admin roles. What may be read in a call is 'access', not a grant.")
	public java.util.List<DashboardGrant> getGrants() {
		return grants;
	}

	public void setGrants(java.util.List<DashboardGrant> grants) {
		this.grants = grants; // null: no grants, the WebLogic admin roles see everything (GrantSettings)
	}

	@JsonPropertyDescription("Who may read what was said in the calls they see: transcripts, caller numbers and identities, and accounts. Rules grant phi:transcript. The board asks it of every call a viewer sees at once, so only a rule with no match gives it here. Without it, a viewer sees counts, durations, outcomes and the shape of a call.")
	public org.vorpal.blade.framework.v3.security.AccessPolicy getAccess() {
		return access;
	}

	public void setAccess(org.vorpal.blade.framework.v3.security.AccessPolicy access) {
		this.access = access; // null: no policy, the administrators' default (Access.defaultPolicy) (AccessSettings)
	}

	@JsonPropertyDescription("The places on the network map: where this domain's servers run, where calls arrive from, and where they are sent. A balancer site with coordinates is added for it.")
	public java.util.List<NetworkSite> getSites() {
		return sites;
	}

	public void setSites(java.util.List<NetworkSite> sites) {
		this.sites = sites == null ? new java.util.ArrayList<>() : sites;
	}

	@JsonPropertyDescription("Minutes of refused calls the network map counts against a downstream site.")
	public int getNetworkWindowMinutes() {
		return networkWindowMinutes;
	}

	public void setNetworkWindowMinutes(int networkWindowMinutes) {
		this.networkWindowMinutes = clamp(networkWindowMinutes, 1, 24 * 60);
	}

	@JsonPropertyDescription("Calls a site's servers failed (408, 5xx) within networkWindowMinutes at which the site reads down rather than in trouble.")
	public int getNetworkFailingCalls() {
		return networkFailingCalls;
	}

	public void setNetworkFailingCalls(int networkFailingCalls) {
		this.networkFailingCalls = clamp(networkFailingCalls, 1, 100000);
	}

	@JsonPropertyDescription("The geo-IP file the network map locates addresses no site claims with: DB-IP's IP to City Lite, .mmdb format, a new edition monthly. Relative to the domain root; keep it out of config/, which WebLogic copies to every server. With no file, addresses are recorded and located once one appears.")
	public String getGeoIpFile() {
		return geoIpFile;
	}

	public void setGeoIpFile(String geoIpFile) {
		this.geoIpFile = (geoIpFile == null || geoIpFile.trim().isEmpty()) ? "geoip/dbip-city-lite.mmdb" : geoIpFile.trim();
	}

	@JsonPropertyDescription("The geo-IP file that names the network owning each located address (its autonomous system): DB-IP's IP to ASN Lite, .mmdb format, monthly. Relative to the domain root, beside geoIpFile.")
	public String getGeoAsnFile() {
		return geoAsnFile;
	}

	public void setGeoAsnFile(String geoAsnFile) {
		this.geoAsnFile = (geoAsnFile == null || geoAsnFile.trim().isEmpty()) ? "geoip/dbip-asn-lite.mmdb" : geoAsnFile.trim();
	}

	private static int clamp(int v, int min, int max) {
		return Math.max(min, Math.min(max, v));
	}
}
