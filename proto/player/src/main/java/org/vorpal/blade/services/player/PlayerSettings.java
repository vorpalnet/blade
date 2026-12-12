package org.vorpal.blade.services.player;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import org.vorpal.blade.framework.v3.configuration.Configuration;
import org.vorpal.blade.framework.v3.configuration.SchemaAbout;

/// Configuration for the player/recorder app.
///
/// The app is **vendor-neutral JSR-309**: it names a 309 driver and hands it a bag of driver
/// properties, but knows nothing about which media server sits behind it. In a typical deployment
/// the one property that matters is the media server's WebSocket URL, but this app runs unchanged
/// against any registered 309 driver.
@SchemaAbout(
		name = "Player",
		tagline = "Media Player / Recorder",
		description = "Answers an inbound call, anchors its media on a JSR-309 media server, and plays "
				+ "a prompt or music to the caller (optionally recording the caller's audio). "
				+ "Vendor-neutral: the media server is reached through whichever 309 driver is named.")
public class PlayerSettings extends Configuration implements Serializable {
	private static final long serialVersionUID = 1L;

	private String driverName;
	private Map<String, String> driverProperties = new LinkedHashMap<>();
	private String mediaUri;
	private Map<String, String> prompts = new LinkedHashMap<>();
	private boolean loop = false;
	private boolean record = false;
	private String recordUri;
	private LinkedList<String> recordAttributes = new LinkedList<>();
	private boolean conference = false;
	private String demoPrompts;
	private String demoRecordings = "file:///tmp/";

	@JsonPropertyDescription("JSR-309 driver name to obtain the media-server factory from "
			+ "(the registered Driver SPI). Leave blank to use the single registered driver.")
	public String getDriverName() {
		return driverName;
	}

	public void setDriverName(String driverName) {
		this.driverName = driverName;
	}

	@JsonPropertyDescription("Driver-specific factory properties passed verbatim to the 309 driver "
			+ "(e.g. the media server's WebSocket URL).")
	public Map<String, String> getDriverProperties() {
		return driverProperties;
	}

	public void setDriverProperties(Map<String, String> driverProperties) {
		this.driverProperties = driverProperties;
	}

	@JsonPropertyDescription("Media to play to the caller — any URI the media server can fetch "
			+ "(file://, http://, rtsp://). A music file or a pre-rendered TTS prompt.")
	public String getMediaUri() {
		return mediaUri;
	}

	public void setMediaUri(String mediaUri) {
		this.mediaUri = mediaUri;
	}

	@JsonPropertyDescription("Named prompts a call can ask for instead of mediaUri: a Request-URI "
			+ "parameter play=<name> plays prompts[name]. Only names listed here can be played, so a "
			+ "caller can never make the media server fetch a URI of its choosing. An unknown or "
			+ "missing name plays mediaUri.")
	public Map<String, String> getPrompts() {
		return prompts;
	}

	public void setPrompts(Map<String, String> prompts) {
		this.prompts = prompts;
	}

	/// The media to play for a call that asked for `name` (its `play` URI parameter, or null).
	public String mediaUriFor(String name) {
		String named = (name == null || prompts == null) ? null : prompts.get(name);
		return (named != null && !named.isEmpty()) ? named : mediaUri;
	}

	@JsonPropertyDescription("Where the demo console's prompts are: a URL ending in a slash, under "
			+ "which the media server fetches play.wav, digit-0.wav and the rest (the demo WAR's "
			+ "prompts/ folder). Blank turns the console's features off: their calls reach the ordinary player.")
	public String getDemoPrompts() {
		return demoPrompts;
	}

	public void setDemoPrompts(String demoPrompts) {
		this.demoPrompts = demoPrompts;
	}

	@JsonPropertyDescription("Where the console's record feature records the caller, ending in a slash: "
			+ "a location the media server can write and then play back from. The files reuse 16 "
			+ "names per engine, demo-<engine>-<n>.webm, so they never pile up.")
	public String getDemoRecordings() {
		return demoRecordings;
	}

	public void setDemoRecordings(String demoRecordings) {
		this.demoRecordings = demoRecordings;
	}

	@JsonPropertyDescription("Replay the media when it finishes (music-on-answer). When false, the "
			+ "call is released after one play.")
	public boolean isLoop() {
		return loop;
	}

	public void setLoop(boolean loop) {
		this.loop = loop;
	}

	@JsonPropertyDescription("Record the caller's audio while the prompt plays.")
	public boolean isRecord() {
		return record;
	}

	public void setRecord(boolean record) {
		this.record = record;
	}

	@JsonPropertyDescription("Where the caller's audio is recorded when recording is on. Two forms. "
			+ "A path, e.g. file:///var/recordings/{id}.webm, where {id} becomes the call's session id "
			+ "so concurrent calls record to separate files. Or the single word {recording}, which "
			+ "records to whatever destination the deployment installed: for object storage that is a "
			+ "capability minted for this recording alone and revoked when the call ends, and the "
			+ "application never names a path. Braces only; ${...} is reserved by the config layer.")
	public String getRecordUri() {
		return recordUri;
	}

	public void setRecordUri(String recordUri) {
		this.recordUri = recordUri;
	}

	@JsonPropertyDescription("Session attribute names to carry onto the recording as the attributes an "
			+ "access rule matches on, such as department or queue. A Selector writes the value into "
			+ "session state during the call; this copies the named ones onto the recording before any "
			+ "audio, because session state dies with the call and the access decision happens later. "
			+ "Names absent from the session are left out. Empty means the recording carries no "
			+ "attributes, so only a rule with an empty match will reach it.")
	public LinkedList<String> getRecordAttributes() {
		return recordAttributes;
	}

	public void setRecordAttributes(LinkedList<String> recordAttributes) {
		this.recordAttributes = recordAttributes;
	}

	@JsonPropertyDescription("Conference mode: callers to the same dialed user (the To user part) share "
			+ "one audio mix on the media server instead of each hearing the prompt. The room opens "
			+ "with the first caller and closes when the last one leaves. mediaUri/loop/record do not "
			+ "apply in this mode.")
	public boolean isConference() {
		return conference;
	}

	public void setConference(boolean conference) {
		this.conference = conference;
	}
}
