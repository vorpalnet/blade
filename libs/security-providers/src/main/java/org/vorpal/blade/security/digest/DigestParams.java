package org.vorpal.blade.security.digest;

import java.util.LinkedHashMap;
import java.util.Map;

/// Parses the parameter list of a Digest `Authorization` or `Proxy-Authorization` value.
///
/// Handles quoted strings with commas and backslash escapes inside them, which a naive
/// split on commas does not.
final class DigestParams {

	private DigestParams() {
	}

	/// @param value the header value, with or without the leading `Digest` scheme
	/// @return parameter names, lowercased, mapped to unquoted values
	static Map<String, String> parse(String value) {
		Map<String, String> params = new LinkedHashMap<>();
		if (value == null) {
			return params;
		}
		String s = value.strip();
		if (s.regionMatches(true, 0, "Digest ", 0, 7)) {
			s = s.substring(7);
		}
		int i = 0;
		int n = s.length();
		while (i < n) {
			while (i < n && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
				i++;
			}
			int nameStart = i;
			while (i < n && s.charAt(i) != '=' && s.charAt(i) != ',') {
				i++;
			}
			String name = s.substring(nameStart, i).strip().toLowerCase();
			if (i >= n || s.charAt(i) == ',') {
				continue; // a bare token with no value: not part of digest syntax
			}
			i++; // '='
			while (i < n && Character.isWhitespace(s.charAt(i))) {
				i++;
			}
			StringBuilder v = new StringBuilder();
			if (i < n && s.charAt(i) == '"') {
				i++;
				while (i < n && s.charAt(i) != '"') {
					char c = s.charAt(i++);
					if (c == '\\' && i < n) {
						c = s.charAt(i++);
					}
					v.append(c);
				}
				i++; // closing quote
			} else {
				while (i < n && s.charAt(i) != ',') {
					v.append(s.charAt(i++));
				}
			}
			if (!name.isEmpty()) {
				params.putIfAbsent(name, v.toString().strip());
			}
		}
		return params;
	}
}
