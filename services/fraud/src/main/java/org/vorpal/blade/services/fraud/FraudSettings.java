package org.vorpal.blade.services.fraud;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import org.vorpal.blade.framework.v3.configuration.Configuration;
import org.vorpal.blade.framework.v3.configuration.SchemaAbout;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

@SchemaAbout(
		name = "Fraud Detection",
		tagline = "Finds toll-fraud probing across calls",
		description = "Reads the calls the analytics database recorded, finds sources probing the dial plan "
				+ "for a route to paid international numbers, and lists them for Call Blocking to refuse.")
public class FraudSettings extends Configuration implements Serializable {
	private static final long serialVersionUID = 1L;

	protected String dataSource;
	protected Integer intervalSeconds;
	protected Integer windowMinutes;
	protected List<String> applications = new ArrayList<>();
	protected List<String> exempt = new ArrayList<>();
	protected Boolean block;
	protected String treatment;
	protected Integer blockDays;
	protected Integer suffixDigits;
	protected Integer minPrefixes;
	protected Integer minCalls;

	@JsonPropertyDescription("JNDI name of the data source holding the analytics tables and blocked_sources, e.g. jdbc/BladeAnalytics.")
	public String getDataSource() {
		return dataSource;
	}

	public void setDataSource(String dataSource) {
		this.dataSource = dataSource;
	}

	@JsonPropertyDescription("Seconds between passes over the analytics database. Default 300.")
	public Integer getIntervalSeconds() {
		return intervalSeconds;
	}

	public void setIntervalSeconds(Integer intervalSeconds) {
		this.intervalSeconds = intervalSeconds;
	}

	@JsonPropertyDescription("How far back each pass reads, in minutes. Probes are slow (one seen at one call every seven minutes), so this spans hours, not minutes. Default 180.")
	public Integer getWindowMinutes() {
		return windowMinutes;
	}

	public void setWindowMinutes(Integer windowMinutes) {
		this.windowMinutes = windowMinutes;
	}

	@JsonPropertyDescription("Applications whose calls are read, by the name the analytics database files them under (e.g. honeypot, gateway). Empty reads every application. Each needs callStarted selectors that set source (originIP) and requestUri (RequestURI).")
	public List<String> getApplications() {
		return applications;
	}

	public void setApplications(List<String> applications) {
		this.applications = applications;
	}

	@JsonPropertyDescription("Addresses and CIDR blocks never flagged: your own test hosts, carriers, SBCs. e.g. 10.0.0.0/8")
	public List<String> getExempt() {
		return exempt;
	}

	public void setExempt(List<String> exempt) {
		this.exempt = exempt;
	}

	@JsonPropertyDescription("Write a blocked_sources entry for each source flagged. Off, sources are only reported (log and sourceFlagged event). Default on.")
	public Boolean getBlock() {
		return block;
	}

	public void setBlock(Boolean block) {
		this.block = block;
	}

	@JsonPropertyDescription("Treatment on the block entry, as Call Blocking reads it: decline, tarpit or review. Default decline.")
	public String getTreatment() {
		return treatment;
	}

	public void setTreatment(String treatment) {
		this.treatment = treatment;
	}

	@JsonPropertyDescription("Days a block entry lasts. A source still probing when it expires is flagged again. Default 7.")
	public Integer getBlockDays() {
		return blockDays;
	}

	public void setBlockDays(Integer blockDays) {
		this.blockDays = blockDays;
	}

	@JsonPropertyDescription("Dial-plan probe: how many trailing digits identify the number a source is after. Default 8.")
	public Integer getSuffixDigits() {
		return suffixDigits;
	}

	public void setSuffixDigits(Integer suffixDigits) {
		this.suffixDigits = suffixDigits;
	}

	@JsonPropertyDescription("Dial-plan probe: distinct prefixes in front of one number before a source is flagged. Default 3.")
	public Integer getMinPrefixes() {
		return minPrefixes;
	}

	public void setMinPrefixes(Integer minPrefixes) {
		this.minPrefixes = minPrefixes;
	}

	@JsonPropertyDescription("Dial-plan probe: unconnected calls to that number before a source is flagged. Default 3.")
	public Integer getMinCalls() {
		return minCalls;
	}

	public void setMinCalls(Integer minCalls) {
		this.minCalls = minCalls;
	}

	// The values in force, with the defaults filled in.

	int interval() {
		return positive(intervalSeconds, 300);
	}

	int window() {
		return positive(windowMinutes, 180);
	}

	boolean blocking() {
		return block == null || block;
	}

	String treatmentOrDefault() {
		return (treatment == null || treatment.isBlank()) ? "decline" : treatment.trim();
	}

	int days() {
		return positive(blockDays, 7);
	}

	ProbeRule probeRule() {
		return new ProbeRule(positive(suffixDigits, 8), positive(minPrefixes, 3), positive(minCalls, 3));
	}

	private static int positive(Integer value, int dflt) {
		return (value == null || value <= 0) ? dflt : value;
	}
}
