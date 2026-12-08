package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class SummaryAPITest {

	private static Map<String, Object> line(String party, long start, String text) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("party", party);
		m.put("startMillis", start);
		m.put("text", text);
		return m;
	}

	@Test
	void theTranscriptIsSentInTimeOrderAcrossTracks() {
		Map<String, Object> a = new LinkedHashMap<>();
		a.put("utterances", Arrays.asList(line("callee", 9_000L, "My card number is [number].")));
		Map<String, Object> b = new LinkedHashMap<>();
		b.put("utterances", Arrays.asList(line("caller", 2_000L, "Hi, I need help."), line("caller", 5_000L, " ")));
		Map<String, Object> view = new LinkedHashMap<>();
		view.put("transcripts", Arrays.asList(a, b));
		assertEquals("caller: Hi, I need help.\ncallee: My card number is [number].\n", SummaryAPI.transcript(view));
	}

	@Test
	void theRequestPinsItsSlotOnlyWhenOneIsSet() {
		assertEquals(5, SummaryAPI.request("x", 5).path("id_slot").asInt());
		assertFalse(SummaryAPI.request("x", -1).has("id_slot"));
		assertTrue(SummaryAPI.request("caller: hi\n", 5).toString().contains("never guess them"));
	}

	@Test
	void aReplyWithoutTextIsAnError() throws Exception {
		ObjectMapper json = new ObjectMapper();
		assertEquals("A call.", SummaryAPI.answer(json.readTree("{\"choices\":[{\"message\":{\"content\":\" A call. \"}}]}")));
		assertThrows(IOException.class, () -> SummaryAPI.answer(json.readTree("{\"error\":\"busy\"}")));
	}

	@Test
	void theModelIsNamedWithoutItsPath() {
		assertEquals("qwen2.5-7b-instruct-q4_0",
				SummaryAPI.modelName("/home/ubuntu/models/qwen2.5-7b-instruct-q4_0-00001-of-00002.gguf"));
		assertEquals("m", SummaryAPI.modelName("m"));
	}
}
