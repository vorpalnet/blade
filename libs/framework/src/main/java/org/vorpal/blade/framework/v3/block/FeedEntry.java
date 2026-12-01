package org.vorpal.blade.framework.v3.block;

import java.io.Serializable;
import java.net.InetAddress;
import java.time.Instant;
import java.util.regex.Pattern;

/// One indicator in a [FeedPack]: what to look for in a call, how sure the
/// pack's author is, and until when it applies.
///
/// ## Kinds
///
/// | Kind | Value | Matches |
/// |---|---|---|
/// | `address` | an IP address, or a range such as `198.51.100.0/24` | the call's source address |
/// | `caller` | E.164 digits, no `+`: a whole number or a prefix | the calling number |
/// | `dialed` | E.164 digits, no `+`: a whole number or a prefix | the dialed number |
/// | `userAgent` | text, compared without case | anywhere in the User-Agent header |
///
/// A number is always a prefix: `44` matches every UK number and
/// `12025550150` one number. The longest prefix that matches wins, so a pack
/// can list a range and an exception inside it. `dialed` is how a pack carries
/// toll-fraud destinations: the numbers attackers call to test a stolen route,
/// and ranges that pay out per minute. No inbound blocklist has them, because
/// those numbers never call anyone.
///
/// ## Confidence and category
///
/// `confidence` (0 to 100) is the author's certainty, and `category` names
/// what was seen (`scanner`, `monitor`, `revenue-share`, ...). Neither decides
/// anything here: routing rules read them from the call's context and pick a
/// treatment, so one operator can decline at 90 while another only tags.
public final class FeedEntry implements Serializable {
	private static final long serialVersionUID = 1L;

	public enum Kind {
		address, caller, dialed, userAgent
	}

	public final Kind kind;
	/// Normalized: a lowercased address or range, E.164 digits, or lowercased text.
	public final String value;
	public final String category;
	public final int confidence;
	/// Null when the entry lasts as long as its pack.
	public final Instant expires;
	public final String note;

	private static final Pattern DIGITS = Pattern.compile("\\d{1,15}");
	private static final Pattern LITERAL = Pattern.compile("[0-9a-f:.]{2,45}");

	public FeedEntry(Kind kind, String value, String category, int confidence, Instant expires, String note) {
		if (kind == null) throw new IllegalArgumentException("no kind");
		this.kind = kind;
		this.value = normalize(kind, value);
		if (this.value == null) throw new IllegalArgumentException("not a valid " + kind + ": " + value);
		if (category == null || category.isBlank()) throw new IllegalArgumentException("no category for " + value);
		if (confidence < 0 || confidence > 100) throw new IllegalArgumentException("confidence is 0 to 100: " + confidence);
		this.category = category.trim();
		this.confidence = confidence;
		this.expires = expires;
		this.note = note;
	}

	/// A pack's value in the form the index keys it by, or null when it is not one.
	static String normalize(Kind kind, String raw) {
		if (raw == null) return null;
		String v = raw.trim();
		switch (kind) {
		case address: {
			v = v.toLowerCase();
			int slash = v.indexOf('/');
			String host = (slash < 0) ? v : v.substring(0, slash);
			byte[] bytes = literal(host);
			if (bytes == null) return null;
			if (slash < 0) return text(bytes);
			int bits;
			try {
				bits = Integer.parseInt(v.substring(slash + 1));
			} catch (NumberFormatException e) {
				return null;
			}
			if (bits < 0 || bits > bytes.length * 8) return null;
			return text(mask(bytes, bits)) + "/" + bits;
		}
		case caller:
		case dialed: {
			String digits = v.replaceAll("[\\s().+-]", "");
			return DIGITS.matcher(digits).matches() ? digits : null;
		}
		default: {
			v = v.toLowerCase();
			return v.isEmpty() ? null : v;
		}
		}
	}

	/// The address's bytes when `text` is an IP literal; null otherwise. Never
	/// looks a name up.
	static byte[] literal(String text) {
		if (text == null) return null;
		String t = text.trim().toLowerCase();
		if (t.startsWith("[") && t.endsWith("]")) t = t.substring(1, t.length() - 1);
		if (!LITERAL.matcher(t).matches()) return null;
		if (t.indexOf(':') < 0 && !t.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return null;
		try {
			return InetAddress.getByName(t).getAddress();
		} catch (Exception e) {
			return null;
		}
	}

	/// `bytes` with every bit after the first `bits` cleared.
	static byte[] mask(byte[] bytes, int bits) {
		byte[] out = bytes.clone();
		for (int i = 0; i < out.length; i++) {
			int keep = Math.max(0, Math.min(8, bits - i * 8));
			out[i] &= (byte) (0xff << (8 - keep));
		}
		return out;
	}

	/// True until the entry's own expiry; the pack's is applied by [FeedIndex].
	public boolean inForce(Instant now) {
		return expires == null || expires.isAfter(now);
	}

	/// The address text both a pack and a call's address reduce to: the
	/// JDK's own form, so `2001:DB8::1` and `2001:db8:0:0:0:0:0:1` are one key.
	static String text(byte[] bytes) {
		try {
			return InetAddress.getByAddress(bytes).getHostAddress().toLowerCase();
		} catch (Exception e) {
			return null;
		}
	}
}
