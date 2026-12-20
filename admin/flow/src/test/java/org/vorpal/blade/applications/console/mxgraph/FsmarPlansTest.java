package org.vorpal.blade.applications.console.mxgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// Plans (`diagram.plans`): names written on transitions. Drawing only, so a
/// round trip gives back the same names on the same transitions and the same
/// routing; the Route Simulator can pin a plan's variables for a walk.
class FsmarPlansTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static final String GOLD = "${gucid} == '1234' || ${subscriberUuid} == 'abcd'";

	// screening sorts callers: Gold to premium, Spanish-speaking Gold on to a
	// desk, anyone else to b2bua, and premium leaves through the carrier exit.
	private static final String CONFIG = "{\"states\":{"
			+ "\"null\":{\"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"N-1\",\"next\":\"screening\"}]}}},"
			+ "\"screening\":{\"selectors\":[{\"type\":\"attribute\",\"id\":\"gucid\",\"attribute\":\"X-GUCID\"}],"
			+ "  \"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"S-1\",\"when\":\"" + GOLD + "\",\"next\":\"premium\"},"
			+ "  {\"id\":\"S-2\",\"next\":\"b2bua\"}]}}},"
			+ "\"premium\":{\"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"P-1\",\"when\":\"${language} == 'es'\",\"next\":\"spanish\"},"
			+ "  {\"id\":\"P-2\",\"routes\":[\"sip:carrier.example.com\"],\"routeModifier\":\"ROUTE_FINAL\"}]}}},"
			+ "\"spanish\":{\"triggers\":{}},"
			+ "\"b2bua\":{\"triggers\":{}}},"
			+ "\"diagram\":{"
			+ "  \"egresses\":{\"carrier\":{\"routes\":[\"sip:carrier.example.com\"]}},"
			+ "  \"plans\":{"
			+ "    \"Gold\":{\"transitions\":["
			+ "      {\"state\":\"screening\",\"method\":\"INVITE\",\"next\":\"premium\",\"when\":\"" + GOLD + "\"},"
			+ "      {\"state\":\"premium\",\"method\":\"INVITE\",\"next\":\"carrier\"}]},"
			+ "    \"Spanish\":{\"transitions\":["
			+ "      {\"state\":\"premium\",\"method\":\"INVITE\",\"next\":\"spanish\",\"when\":\"${language} == 'es'\"}]}}}}";

	private static String importXml(String json) throws Exception {
		return new FsmarImportServlet().buildMxGraphXml(MAPPER.readTree(json));
	}

	private static JsonNode export(String xml) throws Exception {
		return new FsmarExportServlet().buildFsmarJson(xml);
	}

	@Test
	@DisplayName("plan names come back on the same transitions, exits included")
	void plansRoundTrip() throws Exception {
		JsonNode exported = export(importXml(CONFIG));
		JsonNode expected = MAPPER.readTree(CONFIG).path("diagram").path("plans");
		assertEquals(expected, exported.path("diagram").path("plans"),
				() -> "plans changed: " + exported.path("diagram"));
	}

	@Test
	@DisplayName("plans never change routing: states match the same config without them")
	void plansAreDrawingOnly() throws Exception {
		ObjectNode bare = (ObjectNode) MAPPER.readTree(CONFIG);
		((ObjectNode) bare.path("diagram")).remove("plans");
		JsonNode withPlans = export(importXml(CONFIG));
		JsonNode without = export(importXml(bare.toString()));
		assertEquals(without.path("states"), withPlans.path("states"));
		assertFalse(without.path("diagram").has("plans"), "no names written, none saved");
	}

	@Test
	@DisplayName("a name stays on its transition when the trigger is reordered by hand")
	void namesFollowTransitionsNotPositions() throws Exception {
		ObjectNode config = (ObjectNode) MAPPER.readTree(CONFIG);
		ArrayNode list = (ArrayNode) config.path("states").path("screening").path("triggers")
				.path("INVITE").path("transitions");
		JsonNode first = list.remove(0);
		list.add(first);
		JsonNode exported = export(importXml(config.toString()));
		JsonNode gold = exported.path("diagram").path("plans").path("Gold").path("transitions");
		assertEquals(2, gold.size(), () -> gold.toString());
		assertTrue(gold.toString().contains("\"next\":\"premium\""), () -> gold.toString());
	}

	@Test
	@DisplayName("an earlier build's list of named conditions is ignored, not an error")
	void oldShapeIgnored() throws Exception {
		ObjectNode config = (ObjectNode) MAPPER.readTree(CONFIG);
		((ObjectNode) config.path("diagram")).putArray("plans").addObject()
				.put("name", "Gold").put("when", GOLD);
		JsonNode exported = export(importXml(config.toString()));
		assertFalse(exported.path("diagram").has("plans"), () -> exported.path("diagram").toString());
	}

	@Test
	@DisplayName("a pinned variable survives the selector that writes the same name")
	void pinnedVariablesHold() throws Exception {
		ObjectNode simReq = MAPPER.createObjectNode();
		simReq.set("config", MAPPER.readTree(CONFIG));
		ObjectNode request = simReq.putObject("request");
		request.put("method", "INVITE");
		request.put("requestURI", "sip:bob@example.com");
		// The request carries a GUCID that is not on the gold list; the pin wins.
		request.putObject("headers").put("X-GUCID", "9999");
		simReq.putObject("pinned").put("gucid", "1234");
		JsonNode trace = RouteSimulator.simulate(simReq, MAPPER);
		assertTrue(trace.toString().contains("premium"), () -> "expected premium: " + trace);

		simReq.remove("pinned");
		JsonNode unpinned = RouteSimulator.simulate(simReq, MAPPER);
		assertFalse(unpinned.toString().contains("premium"), () -> "expected b2bua: " + unpinned);
	}

}
