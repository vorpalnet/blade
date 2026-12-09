package org.vorpal.blade.framework.v3.misheard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

class MisheardFileTest {

	@Test
	void oneSortedLinePerEntryInTheMediaServersFormat() {
		String text = MisheardFile.text(Arrays.asList(
				new Misheard("Sakramento", "Sacramento", "es"),
				new Misheard("Take  Silents", " take Xeljanz ", "en"),
				new Misheard("is he mirror", "Humira", null),
				new Misheard("bad", "two\tfields", "en"),
				new Misheard("...", "nothing heard", "*")));
		String[] lines = text.split("\n");
		assertEquals("*\tis he mirror\tHumira", lines[2]);
		assertEquals("en\ttake silents\ttake Xeljanz", lines[3]);
		assertEquals("es\tsakramento\tSacramento", lines[4]);
		assertEquals(5, lines.length);
	}
}
