package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.media.manifest.Utterance;
import org.vorpal.blade.framework.v3.misheard.Misheard;

import com.fasterxml.jackson.databind.ObjectMapper;

/// The recordings app's part of the misheard list: a transcript line shows the
/// replacements the media server noted, and the editor refuses bad entries.
class MisheardTest {

	@Test
	void aLineMarksTheWordsTheMediaServerReplaced() throws Exception {
		Utterance u = new Utterance("caller", 0, 2000, "Take Xeljanz every morning.");
		u.setWords(new ObjectMapper().readTree(
				"{\"misheard\":[{\"heard\":\"Take silents\",\"reads\":\"take Xeljanz\"}],\"text\":\" Take silents every morning.\"}"));
		Map<String, Object> line = new LinkedHashMap<>();
		line.put("text", u.getText());
		line.put("words", Arrays.asList(word("Take"), word("silents"), word("every"), word("morning.")));
		TranscriptView.noted(line, u);
		assertEquals("Take Xeljanz every morning.", line.get("text"));
		@SuppressWarnings("unchecked")
		Map<String, Object> m = ((List<Map<String, Object>>) line.get("misheard")).get(0);
		assertEquals(0, m.get("firstWord"));
		assertEquals(1, m.get("lastWord"));
		assertEquals("Take silents", m.get("heard"));
		assertEquals("take Xeljanz", m.get("reads"));
	}

	@Test
	void aLineWithNothingReplacedIsLeftAlone() throws Exception {
		Utterance u = new Utterance("caller", 0, 2000, "hello");
		u.setWords(new ObjectMapper().readTree("{\"text\":\" hello\"}"));
		Map<String, Object> line = new LinkedHashMap<>();
		line.put("words", Arrays.asList(word("hello")));
		assertFalse(TranscriptView.noted(line, u).containsKey("misheard"));
	}

	@Test
	void theEditorRefusesWhatCannotBeAnEntry() {
		assertNull(MisheardAPI.invalid(new Misheard("sack ramento", "Sacramento", "en-US")));
		assertTrue(MisheardAPI.invalid(new Misheard("  ,", "x")).startsWith("heard names"));
		assertTrue(MisheardAPI.invalid(new Misheard("Sacramento", "sacramento")).startsWith("reads is the same"));
		assertTrue(MisheardAPI.invalid(new Misheard("a", "b", "english!")).startsWith("language"));
		assertNull(MisheardAPI.invalid(new Misheard("a", "b", "*")));
	}

	private static Map<String, Object> word(String w) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("text", w);
		return m;
	}
}
