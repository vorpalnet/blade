package org.vorpal.blade.applications.callflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/// A tester types a number; the rule matches it anywhere in the header.
class ArmPatternTest {

	@Test
	void digitsMatchAnywhereAndARegexIsKept() {
		String p = TracesAPI.armPattern(" +15551234 ");
		assertTrue(Pattern.compile(p).matcher("\"Alice\" <sip:+15551234@carrier.example.net>;tag=1").matches());
		assertTrue(Pattern.compile(TracesAPI.armPattern("5551234")).matcher("<tel:+1-555-1234>").matches() == false,
				"digits are matched as typed, not across punctuation");
		assertEquals(".*555.*1234.*", TracesAPI.armPattern(".*555.*1234.*"));
	}
}
