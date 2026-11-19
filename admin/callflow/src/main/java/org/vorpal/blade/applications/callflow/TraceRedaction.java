package org.vorpal.blade.applications.callflow;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// The troubleshooting view of a message: what a viewer without
/// `phi:transcript` sees instead of no text at all. It keeps everything that
/// explains how a call went and masks who it was about.
///
/// | Kept | Masked |
/// |---|---|
/// | the request line's method, the status line | the user part of every SIP and tel URI (`sip:•••@host`) |
/// | every header's name, hosts, ports, tags, parameters | display names (`"Alice" <…>` becomes `<…>`) |
/// | Via, Call-ID, CSeq and the timers as they are | `Identity` (STIR, which signs both numbers), `Subject`, and the headers the `maskHeaders` setting names, whole |
/// | SDP bodies, inside multipart too | runs of 7 or more digits anywhere else: member IDs, account numbers, numbers in a REST URL |
/// | | every other body, replaced by its type and size |
///
/// IP addresses stay: NAT and routing problems are read from them, and a
/// troubleshooting view without them would not troubleshoot. A header that
/// carries a person in a form none of this catches (letters, not digits) is
/// named in `maskHeaders`.
final class TraceRedaction {

	static final String MASK = "•••";

	/// Masked whole: they carry a person in a form the URI rule cannot see.
	private static final Set<String> WHOLE = names("identity", "y", "subject", "s");

	/// Never hold a person, and hold long numbers worth reading (Call-ID,
	/// branch IDs, timers): their digits are left alone.
	private static final Set<String> DIGITS_KEPT = names("via", "v", "call-id", "i", "cseq", "content-length", "l",
			"max-forwards", "expires", "session-expires", "x", "min-se", "rseq", "rack", "timestamp", "date",
			"user-agent", "server", "content-type", "c", "allow", "supported", "k", "require", "accept",
			"x-vorpal-id", "x-vorpal-session");

	private static final Pattern SIP_USER = Pattern.compile("(?i)\\b(sips?):[^@\\s;>,\"]+@");
	private static final Pattern TEL = Pattern.compile("(?i)\\btel:[^;>,\\s\"]+");
	private static final Pattern QUOTED_NAME = Pattern.compile("\"[^\"]*\"\\s*(?=<)");
	private static final Pattern TOKEN_NAME = Pattern.compile("(^|,)\\s*[^\",<]+?\\s*(?=<)");
	/// A number standing on its own: 7 or more digits not inside a longer
	/// token, so a hexadecimal ID (`wlsscid=-229f47197322266c`) is left alone.
	private static final Pattern DIGITS = Pattern.compile("(?<![0-9A-Za-z])\\+?\\d{7,}(?![0-9A-Za-z])");
	private static final Pattern BOUNDARY = Pattern.compile("(?i)boundary\\s*=\\s*\"?([^\";]+)\"?");

	private TraceRedaction() {
	}

	private static Set<String> names(String... n) {
		return new HashSet<>(Arrays.asList(n));
	}

	/// `message` in the troubleshooting view; `extra` names more headers to
	/// mask whole (the `maskHeaders` setting). Null stays null.
	static String message(String message, Collection<String> extra) {
		if (message == null) {
			return null;
		}
		Set<String> whole = new HashSet<>(WHOLE);
		if (extra != null) {
			for (String h : extra) {
				if (h != null && !h.trim().isEmpty()) whole.add(h.trim().toLowerCase(Locale.ROOT));
			}
		}
		String eol = message.contains("\r\n") ? "\r\n" : "\n";
		int split = message.indexOf(eol + eol);
		String head = split < 0 ? message : message.substring(0, split);
		String body = split < 0 ? "" : message.substring(split + 2 * eol.length());

		StringBuilder out = new StringBuilder();
		String[] lines = head.split("\\r?\\n", -1);
		String current = null; // the header a folded line continues
		String contentType = null;
		for (int k = 0; k < lines.length; k++) {
			String line = lines[k];
			if (k > 0) out.append(eol);
			if (k == 0) {
				out.append(DIGITS.matcher(uris(line)).replaceAll(MASK));
				continue;
			}
			boolean folded = !line.isEmpty() && Character.isWhitespace(line.charAt(0));
			int c = line.indexOf(':');
			if (!folded && c > 0) {
				current = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
				String value = line.substring(c + 1);
				if ("content-type".equals(current) || "c".equals(current)) contentType = value.trim();
				out.append(line, 0, c + 1).append(value(current, value, whole));
			} else {
				out.append(current == null ? line : value(current, line, whole));
			}
		}
		if (split >= 0) {
			out.append(eol).append(eol).append(body(body, contentType, eol));
		}
		return out.toString();
	}

	private static String value(String header, String value, Set<String> whole) {
		if (whole.contains(header)) {
			return " " + MASK;
		}
		String v = displayNames(uris(value));
		return DIGITS_KEPT.contains(header) ? v : DIGITS.matcher(v).replaceAll(MASK);
	}

	private static String uris(String s) {
		return TEL.matcher(SIP_USER.matcher(s).replaceAll("$1:" + MASK + "@")).replaceAll("tel:" + MASK);
	}

	private static String displayNames(String s) {
		return TOKEN_NAME.matcher(QUOTED_NAME.matcher(s).replaceAll("")).replaceAll("$1 ");
	}

	/// SDP kept; a multipart body keeps its SDP parts; anything else is its
	/// type and size.
	private static String body(String body, String contentType, String eol) {
		if (body.isEmpty()) {
			return body;
		}
		String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
		if (type.startsWith("application/sdp")) {
			return body;
		}
		if (type.startsWith("multipart/")) {
			Matcher b = BOUNDARY.matcher(contentType);
			if (b.find()) {
				return multipart(body, "--" + b.group(1).trim(), eol);
			}
		}
		return note(contentType, body);
	}

	private static String multipart(String body, String delimiter, String eol) {
		String[] parts = body.split(Pattern.quote(delimiter), -1);
		StringBuilder out = new StringBuilder(parts[0]);
		for (int p = 1; p < parts.length; p++) {
			out.append(delimiter);
			String part = parts[p];
			int split = part.indexOf(eol + eol);
			if (part.startsWith("--") || split < 0) {
				out.append(part);
				continue;
			}
			String headers = part.substring(0, split);
			Matcher t = Pattern.compile("(?im)^\\s*content-type\\s*:\\s*(.+)$").matcher(headers);
			String type = t.find() ? t.group(1).trim() : "";
			String content = part.substring(split + 2 * eol.length());
			out.append(headers).append(eol).append(eol);
			out.append(type.toLowerCase(Locale.ROOT).startsWith("application/sdp") ? content : note(type, content) + eol);
		}
		return out.toString();
	}

	private static String note(String type, String content) {
		return "(" + (type == null || type.isEmpty() ? "body" : type) + ", " + content.length()
				+ " characters, not shown in the troubleshooting view)";
	}
}
