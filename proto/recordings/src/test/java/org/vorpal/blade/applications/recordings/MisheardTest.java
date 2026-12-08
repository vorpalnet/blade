package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.jdbc.Dialect;

class MisheardTest {

	private static final List<Misheard> LIST = Arrays.asList(new Misheard("who mira", "Humira"),
			new Misheard("who", "WHO"), new Misheard("met formin", "metformin"), new Misheard("number", "NUMBER"));

	@Test
	void textReadsCorrectedWholeWordsOnly() {
		assertEquals("Is Humira covered, and metformin?", Misheard.apply(LIST, "Is who mira covered, and Met formin?"));
		assertEquals("whom, whoever", Misheard.apply(LIST, "whom, whoever"));
		// a protected value's tag is never touched
		assertEquals("my [number] is", Misheard.apply(LIST, "my [number] is"));
	}

	@Test
	void longestPhraseWinsInTheWords() {
		List<Misheard.Hit> hits = Misheard.find(LIST, Arrays.asList("so", "Who", "mira,", "or", "who", "else"));
		assertEquals(2, hits.size());
		assertEquals(1, hits.get(0).first);
		assertEquals(2, hits.get(0).last);
		assertEquals("Humira", hits.get(0).entry.getReads());
		assertEquals(4, hits.get(1).first);
		assertEquals("WHO", hits.get(1).entry.getReads());
	}

	@Test
	void lineCarriesBothReadings() {
		Map<String, Object> line = new LinkedHashMap<>();
		line.put("text", "who mira please");
		line.put("words", Arrays.asList(word("who"), word("mira"), word("please")));
		TranscriptView.reread(line, LIST);
		assertEquals("Humira please", line.get("text"));
		@SuppressWarnings("unchecked")
		Map<String, Object> m = ((List<Map<String, Object>>) line.get("misheard")).get(0);
		assertEquals(0, m.get("firstWord"));
		assertEquals(1, m.get("lastWord"));
		assertEquals("who mira", m.get("heard"));
	}

	@Test
	void searchForTheReadingFindsWhatWasHeard() {
		CatalogSearch.Query q = new CatalogSearch.Query();
		q.words = "humira refill";
		q.alternatives.putAll(Misheard.alternatives(LIST));
		assertEquals("({humira} OR {who mira}) AND {refill}", CatalogSearch.textQuery(Dialect.ORACLE, q.words, q.alternatives));
		assertEquals("+(\"humira\" \"who mira\") +\"refill\"", CatalogSearch.textQuery(Dialect.MYSQL, q.words, q.alternatives));
		CatalogSearch.Prepared p = CatalogSearch.prepare(q, Dialect.SQLSERVER, false);
		assertTrue(p.sql.contains("(UPPER(u.TEXT) LIKE ? OR UPPER(u.TEXT) LIKE ?)"));
		assertEquals("%WHO MIRA%", p.params.get(1));
	}

	private static Map<String, Object> word(String w) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("text", w);
		return m;
	}
}
