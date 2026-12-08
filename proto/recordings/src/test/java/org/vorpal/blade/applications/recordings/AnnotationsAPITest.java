package org.vorpal.blade.applications.recordings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.applications.recordings.AnnotationStore.Annotation;
import org.vorpal.blade.framework.v3.media.manifest.Redactor;
import org.vorpal.blade.framework.v3.security.SubjectAttributes;

import com.fasterxml.jackson.databind.ObjectMapper;

class AnnotationsAPITest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private static SubjectAttributes who(String name, String... groups) {
		return SubjectAttributes.of(name, new HashSet<>(Arrays.asList(groups)));
	}

	private static Annotation root(String id, String author, String visibility, String group) {
		Annotation a = new Annotation();
		a.id = id;
		a.author = author;
		a.visibility = visibility;
		a.group = group;
		a.kind = AnnotationStore.COMMENT;
		a.body = "note";
		a.created = Instant.EPOCH;
		return a;
	}

	private static Annotation reply(String id, Annotation root) {
		Annotation a = root(id, "someone", root.visibility, root.group);
		a.thread = root.id;
		return a;
	}

	@Test
	void aPrivateCommentIsSeenByItsAuthorOnly() {
		Annotation a = root("1", "rita", AnnotationStore.PRIVATE, null);
		assertTrue(AnnotationsAPI.visible(who("rita"), a));
		assertFalse(AnnotationsAPI.visible(who("sam", "Reviewer"), a));
	}

	@Test
	void aGroupCommentIsSeenByThatGroupOnly() {
		Annotation a = root("1", "rita", AnnotationStore.GROUP, "QA");
		assertTrue(AnnotationsAPI.visible(who("sam", "QA"), a));
		assertFalse(AnnotationsAPI.visible(who("sam", "Reviewer"), a));
	}

	@Test
	void aReplyIsHiddenWithItsThread() {
		Annotation open = root("1", "rita", AnnotationStore.PUBLIC, null);
		Annotation mine = root("2", "rita", AnnotationStore.PRIVATE, null);
		List<Annotation> all = Arrays.asList(open, reply("1a", open), mine, reply("2a", mine));
		List<String> seen = AnnotationsAPI.visibleTo(who("sam"), all).stream().map(a -> a.id)
				.collect(Collectors.toList());
		assertEquals(Arrays.asList("1", "1a"), seen);
	}

	@Test
	void aNewCorrectionIsAnchoredToItsWords() throws Exception {
		Annotation a = new Annotation();
		String problem = AnnotationsAPI.fill(a, JSON.readTree("{\"kind\":\"correction\",\"transcript\":\"live\","
				+ "\"sequence\":2,\"firstWord\":3,\"lastWord\":4,\"quote\":\"card number\",\"body\":\"account number\","
				+ "\"visibility\":\"public\"}"), null, who("rita"));
		assertNull(problem);
		assertEquals(AnnotationStore.CORRECTION, a.kind);
		assertEquals(2L, a.sequence);
		assertEquals(Integer.valueOf(3), a.firstWord);
		assertEquals(AnnotationStore.PUBLIC, a.visibility);
	}

	@Test
	void aReplyTakesItsThreadsAnchorAndVisibilityWhateverItAsks() throws Exception {
		Annotation root = root("1", "rita", AnnotationStore.GROUP, "QA");
		root.transcript = "live";
		root.sequence = 7;
		Annotation a = new Annotation();
		assertNull(AnnotationsAPI.fill(a,
				JSON.readTree("{\"body\":\"agreed\",\"visibility\":\"PUBLIC\",\"sequence\":1}"), root, who("sam", "QA")));
		assertEquals("1", a.thread);
		assertEquals(7L, a.sequence);
		assertEquals(AnnotationStore.GROUP, a.visibility);
		assertEquals("QA", a.group);
	}

	@Test
	void aGroupTheAuthorIsNotInIsRefused() throws Exception {
		assertNotNull(AnnotationsAPI.fill(new Annotation(), JSON.readTree("{\"transcript\":\"live\",\"sequence\":1,"
				+ "\"body\":\"x\",\"visibility\":\"GROUP\",\"group\":\"Legal\"}"), null, who("rita", "QA")));
	}

	@Test
	void aHalfWordRangeIsRefused() throws Exception {
		assertNotNull(AnnotationsAPI.fill(new Annotation(),
				JSON.readTree("{\"transcript\":\"live\",\"sequence\":1,\"body\":\"x\",\"firstWord\":2}"), null,
				who("rita")));
	}

	@Test
	void aCardNumberInACommentIsMaskedForAReaderWithoutUnredact() {
		Annotation a = root("1", "rita", AnnotationStore.PUBLIC, null);
		a.body = "caller read 4111 1111 1111 1111 aloud";
		a.quote = "4111 1111 1111 1111";
		Map<String, Object> masked = AnnotationsAPI.view(a, Redactor.defaults());
		assertFalse(((String) masked.get("body")).contains("4111"), masked.toString());
		assertFalse(((String) masked.get("quote")).contains("4111"), masked.toString());
		assertTrue(((String) AnnotationsAPI.view(a, Redactor.none()).get("body")).contains("4111"));
	}

	@Test
	void noGroupsMeansNoGroupComments() {
		Annotation a = root("1", "rita", AnnotationStore.GROUP, "QA");
		assertFalse(AnnotationsAPI.visible(SubjectAttributes.of("sam", Collections.emptySet()), a));
	}
	@Test
	void tagsAreWholeAndLowerCase() {
		Annotation a = root("1", "rita", AnnotationStore.PUBLIC, null);
		a.body = "#Billing dispute, see #refund-2 (not C# or rita@x.com#frag or ##)";
		Annotation b = root("2", "rita", AnnotationStore.PUBLIC, null);
		b.body = "also #billing_error.";
		assertEquals(Arrays.asList("billing", "billing_error", "refund-2"),
				new java.util.ArrayList<>(AnnotationsAPI.tags(Arrays.asList(a, b))));
	}

	@Test
	void hiddenCommentsCarryNoTags() {
		Annotation mine = root("1", "rita", AnnotationStore.PRIVATE, null);
		mine.body = "#escalate";
		Annotation qa = root("2", "rita", AnnotationStore.GROUP, "QA");
		qa.body = "#coaching";
		List<Annotation> all = Arrays.asList(mine, qa);
		assertEquals(Collections.singleton("coaching"), AnnotationsAPI.tags(AnnotationsAPI.visibleTo(who("sam", "QA"), all)));
		assertTrue(AnnotationsAPI.tags(AnnotationsAPI.visibleTo(who("sam"), all)).isEmpty());
	}
}
