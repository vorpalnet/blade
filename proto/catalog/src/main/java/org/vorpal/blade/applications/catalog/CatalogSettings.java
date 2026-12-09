package org.vorpal.blade.applications.catalog;

import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Configuration;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// What the catalog needs to know, which is little: where the rows go and the
/// key that lets a protected value be searched for without being stored.
public class CatalogSettings extends Configuration implements Serializable {
	private static final long serialVersionUID = 1L;

	private String dataSource = "jdbc/BladeAnalytics";
	private String protectedValueKey = "";
	private boolean fullText = true;
	private int rebuildDays = 0;
	private String verificationPattern = "";
	private long verificationMillis = 20_000L;
	private double misheardSuspectScore = org.vorpal.blade.framework.v3.misheard.MisheardSuspect.THRESHOLD;

	@JsonPropertyDescription("JNDI name of the datasource the catalog writes to. The review application reads the same "
			+ "tables through the same name, so the datasource must be targeted at the admin server as well as the "
			+ "engine tier.")
	public String getDataSource() {
		return dataSource;
	}

	public void setDataSource(String dataSource) {
		this.dataSource = dataSource;
	}

	@JsonPropertyDescription("Secret key for the keyed hash of every protected value the redactor found (card, member "
			+ "id, phone, ...). The catalog stores the hash and never the value, so a reviewer holding phi:unredact can "
			+ "ask for the calls in which a given member id was spoken, and a copy of the catalog yields nothing. "
			+ "The review application must be configured with the same key. Empty disables protected-value search.")
	public String getProtectedValueKey() {
		return protectedValueKey;
	}

	public void setProtectedValueKey(String protectedValueKey) {
		this.protectedValueKey = (protectedValueKey == null) ? "" : protectedValueKey;
	}

	@JsonPropertyDescription("Build a full-text index on the utterance text (Oracle Text on Oracle, a FULLTEXT index on "
			+ "MySQL) so a search for words is an index lookup. On SQL Server, or when the database cannot create one, "
			+ "the catalog says so in the log and the review application falls back to a scan, which is correct and slow.")
	public boolean isFullText() {
		return fullText;
	}

	public void setFullText(boolean fullText) {
		this.fullText = fullText;
	}

	@JsonPropertyDescription("On start, re-index the conversations of the last N days from the archive, oldest first, "
			+ "in the background. The catalog is a cache of the archive, and this is how it is filled for the calls "
			+ "that closed before it existed, or after a schema change. 0 leaves the catalog to the events alone.")
	public int getRebuildDays() {
		return rebuildDays;
	}

	public void setRebuildDays(int rebuildDays) {
		this.rebuildDays = Math.max(0, rebuildDays);
	}

	@JsonPropertyDescription("A regular expression for the called numbers of scheduled test calls, e.g. record-verify.*. "
			+ "Each such call is judged when it is indexed: it passes when the record is complete, lasts at least "
			+ "verificationMillis, and every party was heard speaking. The verdict is stored as the attribute "
			+ "verification (PASS or FAIL) and logged, a failure as SEVERE. Empty judges nothing.")
	public String getVerificationPattern() {
		return verificationPattern;
	}

	public void setVerificationPattern(String verificationPattern) {
		this.verificationPattern = (verificationPattern == null) ? "" : verificationPattern.trim();
	}

	@JsonPropertyDescription("The shortest a verification call may last and still pass, in milliseconds.")
	public long getVerificationMillis() {
		return verificationMillis;
	}

	public void setVerificationMillis(long verificationMillis) {
		this.verificationMillis = Math.max(0L, verificationMillis);
	}

	@JsonPropertyDescription("A word the recognizer scored below this is one it was unsure of, and goes on the "
			+ "reviewers' list of suspected misheard words once it is unsure on enough calls. The score is the natural "
			+ "log of the recognizer's probability for the word's least likely piece: -0.7 is about one chance in two. "
			+ "Lower finds fewer suspects.")
	public double getMisheardSuspectScore() {
		return misheardSuspectScore;
	}

	public void setMisheardSuspectScore(double misheardSuspectScore) {
		this.misheardSuspectScore = Math.min(0.0, misheardSuspectScore);
	}
}
