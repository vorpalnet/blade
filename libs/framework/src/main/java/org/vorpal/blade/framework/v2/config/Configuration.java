package org.vorpal.blade.framework.v2.config;

import java.io.Serializable;
import java.text.ParseException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.vorpal.blade.framework.v2.analytics.Analytics;
import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v2.logging.LogParameters;
import org.vorpal.blade.framework.v2.logging.LogParametersDefault;
import org.vorpal.blade.framework.v3.configuration.Context;
import org.vorpal.blade.framework.v3.events.EventBusSettings;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/**
 * Base configuration class with logging, session parameters, and utility
 * methods.
 */
@JsonPropertyOrder({ "version", "notes", "logging", "session", "analytics", "events" })
public class Configuration implements Serializable {
	private static final long serialVersionUID = 1L;
	/// A SIP name-addr or addr-spec, with named groups `name`, `proto`, `user`,
	/// `host`, `port`, `uriparams` and `addrparams`.
	///
	/// A leading `+` on the user part is matched but left out of `user`, so a
	/// carrier's E.164 `sip:+14155550100@…` yields `14155550100`, the same digits
	/// a request-URI usually carries. A `when` comparing the bare number then
	/// fires for both. A template that rebuilds a URI from `${user}` sends the
	/// number without its `+`.
	///
	/// The caller writes the display name, so the pattern must stay linear in its
	/// length. The display name is a run of words separated by whitespace, matched
	/// possessively and only when a `<` follows it; the earlier form
	/// (`"?(?<name>.*?)"?\s*[<]*`) backtracked over every split of the name, and a
	/// 16 KB name of spaces took a second per match.
	///
	/// `user` stops at the first `@` or `>`, so an `@` in a header parameter
	/// (`<sip:alice@a.com>;x-ref=abc@def`) stays in `addrparams`. `host` accepts a
	/// bracketed IPv6 reference (`[2001:db8::1]`), so its port and parameters still
	/// parse. User parameters stay in `user`: `sip:+15551234567;npdi@…` yields
	/// `15551234567;npdi`.
	public static final String SIP_ADDRESS_PATTERN = "^\\s*+\"?(?<name>(?:[^\"<\\s]++(?:\\s++[^\"<\\s]++)*+(?=\"?\\s*+<))?+)\"?\\s*+<?(?<proto>sips?):(?:\\+?(?<user>[^@>]*)@)?(?<host>\\[[^\\]]*]|[^:;>]*)(?::(?<port>\\d+))?(?:;(?<uriparams>[^>]*))?>?;?(?<addrparams>.*)$";

	protected Integer version;
	protected String notes;
	protected LogParameters logging = new LogParametersDefault();
	protected SessionParameters session = new SessionParameters();

	protected Analytics analytics;

	/// Whether and how this application publishes to the v3 event bus. Beside
	/// `analytics` because they are the same kind of thing — a per-app decision
	/// to open a JMS connection — and because the two pipelines are converging.
	protected EventBusSettings events;

	private final static long SECONDS_FACTOR = 1;
	private final static long MINUTES_FACTOR = 60 * SECONDS_FACTOR;
	private final static long HOURS_FACTOR = 60 * MINUTES_FACTOR;
	private final static long DAYS_FACTOR = 24 * HOURS_FACTOR;

	public static int parseHRDurationAsSeconds(String humanReadable) throws ParseException {
		float value, ret;
		String factor;

		try {

			Pattern pattern = Pattern.compile("([0-9\\.]+)[ ]*((?i)[smhd])*(.*)");
			Matcher match = pattern.matcher(humanReadable);

			if (!match.matches()) {

				throw new ParseException("Wrong format", 0);

			} else {

				ret = Float.parseFloat(match.group(1));
				factor = match.group(2);
				if (factor == null) {
					value = ret;
				} else {
					switch (factor) {
					case "s":
					case "S":
						value = ret;
						break;
					case "m":
					case "M":
						value = ret * MINUTES_FACTOR;
						break;
					case "h":
					case "H":
						value = ret * HOURS_FACTOR;
						break;
					case "d":
					case "D":
						value = ret * DAYS_FACTOR;
						break;
					default:
						value = ret;
						break;
					}
				}
			}

			return Math.round(value);
		} catch (Exception e) {
			// Log exception details for debugging configuration issues
			Callflow.getSipLogger().severe(e);
			throw new ParseException("Wrong number format in configuration. Example formats include: 1, 2s, 3m, 4h", 0);
		}
	}

	private final static long KB_FACTOR = 1000;
	private final static long KIB_FACTOR = 1024;
	private final static long MB_FACTOR = 1000 * KB_FACTOR;
	private final static long MIB_FACTOR = 1024 * KIB_FACTOR;
	private final static long GB_FACTOR = 1000 * MB_FACTOR;
	private final static long GIB_FACTOR = 1024 * MIB_FACTOR;

	public static int parseHRNumberAsInt(String humanReadable) throws ParseException {
		float value, ret;
		String factor;

		try {

			Pattern pattern = Pattern.compile("([0-9\\.]+)(([KMG])i?B)*");
			Matcher match = pattern.matcher(humanReadable);

			if (!match.matches() || match.groupCount() != 3) {
				throw new ParseException("Wrong format", 0);
			} else {

				ret = Float.parseFloat(match.group(1));
				factor = match.group(2);
				if (factor == null) {
					value = ret;
				} else {
					switch (factor) {
					case "GB":
						value = ret * GB_FACTOR;
						break;
					case "GiB":
						value = ret * GIB_FACTOR;
						break;
					case "MB":
						value = ret * MB_FACTOR;
						break;
					case "MiB":
						value = ret * MIB_FACTOR;
						break;
					case "KB":
						value = ret * KB_FACTOR;
						break;
					case "KiB":
						value = ret * KIB_FACTOR;
						break;
					default:
						value = ret;
						break;

					}
				}
			}

			return Math.round(value);
		} catch (Exception e) {
			// Log exception details for debugging configuration issues
			Callflow.getSipLogger().severe(e);
			throw new ParseException(
					"Wrong number format in configuration. Example formats include: 1, 2KiB, 3KB, 4MiB, 5MB, 6GiB, or 7.5GB",
					0);
		}

	}

	/// Config file schema version. 0 means a pre-versioning file. Managed by
	/// the framework — not operator-editable.
	@JsonPropertyDescription("Config schema version (framework-managed)")
	@FormLayout(readOnly = true)
	public Integer getVersion() {
		return (version == null) ? 0 : version;
	}

	public Configuration setVersion(Integer version) {
		this.version = version;
		return this;
	}

	/// Free-form operator notes about this configuration. The one place to
	/// describe anything that needs describing — the per-element `description`
	/// fields were removed from the v3 model in favor of this single field.
	@JsonPropertyDescription("Free-form notes about this configuration")
	@FormLayout(wide = true, multiline = true)
	public String getNotes() {
		return notes;
	}

	public Configuration setNotes(String notes) {
		this.notes = notes;
		return this;
	}

	@JsonPropertyDescription("Logging parameters")
	public LogParameters getLogging() {
		return logging;
	}

	public Configuration setLogging(LogParameters logging) {
		this.logging = logging;
		return this;
	}

	@JsonPropertyDescription("Session parameters")
	public SessionParameters getSession() {
		return session;
	}

	public Configuration setSession(SessionParameters session) {
		this.session = session;
		return this;
	}

	/// `${var}` substitution against an arbitrary attribute map.
	///
	/// Delegates to [Context#substitute], which iteratively re-resolves
	/// up to its configured cap, honours the reserved meta-variables
	/// (`${now}`, `${now:fmt}`, `${uuid}`), and falls back to environment
	/// variables and system properties before leaving a placeholder
	/// literal. Behaviour for the simple "lookup a name in `attributes`"
	/// case is unchanged from the historical implementation.
	public static String resolveVariables(Map<String, String> attributes, String expression) {
		return Context.substitute(expression, attributes);
	}

	@JsonPropertyDescription("Analytics parameters")
	public Analytics getAnalytics() {
		return analytics;
	}

	public Configuration setAnalytics(Analytics analytics) {
		this.analytics = analytics;
		return this;
	}

	@JsonPropertyDescription("Event bus parameters — whether this application publishes CloudEvents, and to which destination")
	public EventBusSettings getEvents() {
		return events;
	}

	public Configuration setEvents(EventBusSettings events) {
		this.events = events;
		return this;
	}

}
