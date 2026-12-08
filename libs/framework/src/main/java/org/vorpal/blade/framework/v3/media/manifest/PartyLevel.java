package org.vorpal.blade.framework.v3.media.manifest;

import java.util.Collection;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// How loud one party was, measured on that party's own leg by the media server.
///
/// A recording of the mix cannot say which party it heard. A mix carried one side of a call for weeks
/// while the other leg was dead, and the recording sounded like a conversation because the live side
/// filled it. A level per party is the evidence a mix cannot give: a party whose leg delivered nothing
/// shows no speech here, whatever the mix sounds like.
///
/// The level is measured where the transcription hears the party, so it covers the time a transcription
/// was listening: not a pause, and not the last two seconds before the end, because the media server
/// reports its totals every two seconds. It reports on a clock, so a party whose leg delivered nothing
/// still has an entry, with [#getHeardMillis] zero.
///
/// ## Two levels, because silence dominates a conversation
///
/// [#getLevelDbfs] is the RMS of everything heard. A party who listened for most of the call reads low
/// even when they were perfectly audible. [#getSpeechDbfs] is the RMS of the audio above the speech
/// threshold only: how loud the party is when talking. [#getSpeechMillis] says how much of that there
/// was, and zero is the finding that matters.
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PartyLevel {

	/// The level reported for no signal at all: digital silence, never minus infinity.
	public static final double FLOOR_DBFS = -120.0;

	private String party;
	private long heardMillis;
	private double levelDbfs = FLOOR_DBFS;
	private long speechMillis;
	private double speechDbfs = FLOOR_DBFS;
	private double peakDbfs = FLOOR_DBFS;

	public PartyLevel() {
	}

	@JsonPropertyDescription("The party, as the application names it (the caller, the callee, a participant).")
	public String getParty() {
		return party;
	}

	public void setParty(String party) {
		this.party = party;
	}

	@JsonPropertyDescription("Milliseconds of this party's audio that were measured.")
	public long getHeardMillis() {
		return heardMillis;
	}

	public void setHeardMillis(long heardMillis) {
		this.heardMillis = heardMillis;
	}

	@JsonPropertyDescription("RMS level of everything heard from this party, in dBFS. -120 is digital silence.")
	public double getLevelDbfs() {
		return levelDbfs;
	}

	public void setLevelDbfs(double levelDbfs) {
		this.levelDbfs = levelDbfs;
	}

	@JsonPropertyDescription("Milliseconds heard above the speech threshold. Zero means the party never spoke, or their audio never arrived.")
	public long getSpeechMillis() {
		return speechMillis;
	}

	public void setSpeechMillis(long speechMillis) {
		this.speechMillis = speechMillis;
	}

	@JsonPropertyDescription("RMS level of this party's speech, in dBFS: how loud they are when talking. -120 when they never spoke.")
	public double getSpeechDbfs() {
		return speechDbfs;
	}

	public void setSpeechDbfs(double speechDbfs) {
		this.speechDbfs = speechDbfs;
	}

	@JsonPropertyDescription("The loudest sample heard from this party, in dBFS.")
	public double getPeakDbfs() {
		return peakDbfs;
	}

	public void setPeakDbfs(double peakDbfs) {
		this.peakDbfs = peakDbfs;
	}

	/// One party's level from several measurements of it: a pause or a rebuilt leg gives a party a
	/// fresh measurement that starts at zero. Levels add as energy, weighted by how long each
	/// measurement heard, never as decibels; the peak is the loudest of them. Null for none.
	public static PartyLevel combine(String party, Collection<PartyLevel> parts) {
		if (parts == null || parts.isEmpty()) {
			return null;
		}
		long heard = 0;
		long speech = 0;
		double energy = 0;
		double speechEnergy = 0;
		double peak = FLOOR_DBFS;
		for (PartyLevel part : parts) {
			heard += part.heardMillis;
			speech += part.speechMillis;
			energy += power(part.levelDbfs) * part.heardMillis;
			speechEnergy += power(part.speechDbfs) * part.speechMillis;
			peak = Math.max(peak, part.peakDbfs);
		}
		PartyLevel out = new PartyLevel();
		out.party = party;
		out.heardMillis = heard;
		out.speechMillis = speech;
		out.levelDbfs = decibels(energy, heard);
		out.speechDbfs = decibels(speechEnergy, speech);
		out.peakDbfs = Math.round(peak * 10.0) / 10.0;
		return out;
	}

	private static double power(double dbfs) {
		return (dbfs <= FLOOR_DBFS) ? 0.0 : Math.pow(10.0, dbfs / 10.0);
	}

	private static double decibels(double energy, long millis) {
		if (millis <= 0 || energy <= 0) {
			return FLOOR_DBFS;
		}
		double db = 10.0 * Math.log10(energy / millis);
		return Math.max(FLOOR_DBFS, Math.round(db * 10.0) / 10.0);
	}
}
