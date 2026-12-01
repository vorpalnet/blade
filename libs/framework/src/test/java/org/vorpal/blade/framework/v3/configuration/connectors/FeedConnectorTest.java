package org.vorpal.blade.framework.v3.configuration.connectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Collections;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vorpal.blade.framework.v3.block.FeedPack;
import org.vorpal.blade.framework.v3.block.Feeds;
import org.vorpal.blade.framework.v3.configuration.MemoryContext;

import com.fasterxml.jackson.databind.ObjectMapper;

class FeedConnectorTest {

	@Test
	void aMatchIsWrittenForRoutingToRead(@TempDir Path dir) throws Exception {
		KeyPair key = FeedPack.newKeyPair();
		String pack = "{\"name\":\"honeypot\",\"version\":7,\"entries\":["
				+ "{\"kind\":\"dialed\",\"value\":\"972505550100\",\"category\":\"monitor\",\"confidence\":95},"
				+ "{\"kind\":\"userAgent\",\"value\":\"friendly-scanner\",\"category\":\"scanner\",\"confidence\":99}]}";
		Files.write(dir.resolve("honeypot.json"),
				FeedPack.sign(pack, key.getPrivate(), key.getPublic()).getBytes(StandardCharsets.UTF_8));

		FeedConnector feed = new FeedConnector();
		feed.useFeeds(new Feeds(dir, Collections.singletonList(key.getPublic())));

		MemoryContext outbound = new MemoryContext();
		outbound.put("ani", "8165550100");
		outbound.put("dnis", "011972505550100");
		feed.invoke(outbound).get();
		assertEquals("monitor", outbound.get("feed"));
		assertEquals("95", outbound.get("feed.confidence"));
		assertEquals("dialed", outbound.get("feed.kind"));
		assertEquals("972505550100", outbound.get("feed.value"));
		assertEquals("honeypot@7", outbound.get("feed.pack"));

		MemoryContext scanner = new MemoryContext();
		scanner.put("userAgent", "friendly-scanner");
		feed.invoke(scanner).get();
		assertEquals("scanner", scanner.get("feed"));

		MemoryContext clean = new MemoryContext();
		clean.put("ani", "8165550100");
		feed.invoke(clean).get();
		assertNull(clean.get("feed"));

		assertEquals(2, feed.feeds().status().get(0).hits);
	}

	@Test
	void itReadsAsTypeFeed() throws Exception {
		Connector c = new ObjectMapper().readValue(
				"{\"type\":\"feed\",\"id\":\"feed\",\"trustedKeys\":[\"abc\"],\"dialed\":\"\"}", Connector.class);
		assertEquals(FeedConnector.class, c.getClass());
		assertEquals("", ((FeedConnector) c).getDialed());
		assertEquals("${ani}", ((FeedConnector) c).getCaller());
	}
}
