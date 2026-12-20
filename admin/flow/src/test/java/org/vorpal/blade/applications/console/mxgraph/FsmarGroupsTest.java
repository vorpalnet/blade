package org.vorpal.blade.applications.console.mxgraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// Groups (`diagram.groups`): composite states drawn as one box that open into
/// a page. Drawing only, so a round trip must give back the same groups and
/// the same routing, and the edge nesting must put each arrow on its page.
class FsmarGroupsTest {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	// null -> webrtc; webrtc -> meetings, gateway; gateway -> Flowroute (egress).
	// "Vorpal Phone" holds webrtc and gateway and the egress; "Media", inside
	// it, holds meetings.
	private static final String CONFIG = "{\"states\":{"
			+ "\"null\":{\"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"N-1\",\"next\":\"webrtc\"}]}}},"
			+ "\"webrtc\":{\"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"W-1\",\"when\":\"${To} == 'meet'\",\"next\":\"meetings\"},"
			+ "  {\"id\":\"W-2\",\"next\":\"gateway\"}]}}},"
			+ "\"gateway\":{\"triggers\":{\"INVITE\":{\"transitions\":["
			+ "  {\"id\":\"G-1\",\"routes\":[\"sip:flowroute.example\"],\"routeModifier\":\"ROUTE_FINAL\"}]}}},"
			+ "\"meetings\":{\"triggers\":{}}},"
			+ "\"diagram\":{"
			+ "  \"egresses\":{\"Flowroute\":{\"routes\":[\"sip:flowroute.example\"]}},"
			+ "  \"groups\":{"
			+ "    \"Vorpal Phone\":{\"members\":[\"Flowroute\",\"gateway\",\"webrtc\"]},"
			+ "    \"Media\":{\"parent\":\"Vorpal Phone\",\"members\":[\"meetings\"]}}}}";

	private static String importXml(String json) throws Exception {
		return new FsmarImportServlet().buildMxGraphXml(MAPPER.readTree(json));
	}

	private static JsonNode export(String xml) throws Exception {
		return new FsmarExportServlet().buildFsmarJson(xml);
	}

	private static Document parse(String xml) throws Exception {
		return DocumentBuilderFactory.newInstance().newDocumentBuilder()
				.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	@DisplayName("groups come back from a round trip exactly as written")
	void groupsRoundTrip() throws Exception {
		JsonNode exported = export(importXml(CONFIG));
		JsonNode expected = MAPPER.readTree(CONFIG).path("diagram").path("groups");
		assertEquals(expected, exported.path("diagram").path("groups"),
				() -> "groups changed: " + exported.path("diagram"));
	}

	@Test
	@DisplayName("groups never change routing: states match the same config without them")
	void groupsAreDrawingOnly() throws Exception {
		ObjectNode bare = (ObjectNode) MAPPER.readTree(CONFIG);
		((ObjectNode) bare.path("diagram")).remove("groups");
		JsonNode withGroups = export(importXml(CONFIG));
		JsonNode without = export(importXml(bare.toString()));
		assertEquals(without.path("states"), withGroups.path("states"));
		assertFalse(without.path("diagram").has("groups"), "no groups drawn, none written");
	}

	@Test
	@DisplayName("each arrow sits in the nearest cell that holds both of its ends")
	void edgesNestOnTheirPage() throws Exception {
		Document doc = parse(importXml(CONFIG));

		Map<String, String> cellByLabel = new HashMap<>();
		Map<String, String> parentById = new HashMap<>();
		Map<String, Element> edgeById = new HashMap<>();
		Element root = (Element) doc.getElementsByTagName("root").item(0);
		NodeList kids = root.getChildNodes();
		for (int i = 0; i < kids.getLength(); i++) {
			if (!(kids.item(i) instanceof Element)) {
				continue;
			}
			Element wrapper = (Element) kids.item(i);
			Element cell = (Element) wrapper.getElementsByTagName("mxCell").item(0);
			if (cell == null) {
				continue;
			}
			String id = wrapper.getAttribute("id");
			parentById.put(id, cell.getAttribute("parent"));
			if ("1".equals(cell.getAttribute("edge"))) {
				edgeById.put(id, cell);
			} else {
				cellByLabel.put(wrapper.getAttribute("label"), id);
			}
		}

		String phone = cellByLabel.get("Vorpal Phone");
		String media = cellByLabel.get("Media");
		assertNotNull(phone);
		assertEquals("1", parentById.get(phone), "Vorpal Phone sits on the top page");
		assertEquals(phone, parentById.get(media), "Media sits inside Vorpal Phone");
		assertEquals(phone, parentById.get(cellByLabel.get("webrtc")));
		assertEquals(phone, parentById.get(cellByLabel.get("Flowroute")));
		assertEquals(media, parentById.get(cellByLabel.get("meetings")));
		assertEquals("1", parentById.get(cellByLabel.get("default")), "the default entry never moves");

		for (Element edge : edgeById.values()) {
			String source = labelOf(cellByLabel, edge.getAttribute("source"));
			String target = labelOf(cellByLabel, edge.getAttribute("target"));
			String parent = edge.getAttribute("parent");
			switch (source + ">" + target) {
				case "default>webrtc":
					assertEquals("1", parent, "crosses into the group: drawn on the top page");
					break;
				case "webrtc>meetings":
					assertEquals(phone, parent, "crosses into Media: drawn on Vorpal Phone's page");
					break;
				case "webrtc>gateway":
				case "gateway>Flowroute":
					assertEquals(phone, parent, "both ends in Vorpal Phone");
					break;
				default:
					throw new AssertionError("unexpected edge " + source + ">" + target);
			}
		}
	}

	private static String labelOf(Map<String, String> cellByLabel, String id) {
		for (Map.Entry<String, String> e : cellByLabel.entrySet()) {
			if (e.getValue().equals(id)) {
				return e.getKey();
			}
		}
		return "?" + id;
	}

	@Test
	@DisplayName("bad group data is dropped, never fatal: unknown names, null, a loop")
	void forgivingImport() throws Exception {
		String cfg = CONFIG.replace(
				"\"Media\":{\"parent\":\"Vorpal Phone\",\"members\":[\"meetings\"]}",
				"\"Media\":{\"parent\":\"Loop\",\"members\":[\"meetings\",\"nosuch\",\"null\",\"webrtc\"]},"
						+ "\"Loop\":{\"parent\":\"Media\",\"members\":[]}");
		JsonNode groups = export(importXml(cfg)).path("diagram").path("groups");

		assertEquals("[\"meetings\"]", groups.path("Media").path("members").toString(),
				"unknown names, null, and a cell already claimed by Vorpal Phone are dropped");
		boolean mediaTop = !groups.path("Media").has("parent");
		boolean loopTop = !groups.path("Loop").has("parent");
		assertTrue(mediaTop || loopTop, () -> "a parent loop must be broken: " + groups);
	}

	@Test
	@DisplayName("stand-ins and initial dots are never saved")
	void standInsAreIgnored() throws Exception {
		// A save taken while a group page is open carries its stand-ins: a Ref
		// for a state on another page and a RefEdge copying a transition.
		String xml = importXml(CONFIG);
		Document doc = parse(xml);
		String webrtc = null;
		NodeList states = doc.getElementsByTagName("State");
		for (int i = 0; i < states.getLength(); i++) {
			Element st = (Element) states.item(i);
			if ("webrtc".equals(st.getAttribute("label"))) {
				webrtc = st.getAttribute("id");
			}
		}
		String phone = null;
		NodeList groups = doc.getElementsByTagName("Group");
		for (int i = 0; i < groups.getLength(); i++) {
			Element g = (Element) groups.item(i);
			if ("Vorpal Phone".equals(g.getAttribute("label"))) {
				phone = g.getAttribute("id");
			}
		}
		String standIns = "<Ref label=\"default\" of=\"2\" page=\"Initial requests\" id=\"900\">"
				+ "<mxCell style=\"ref\" vertex=\"1\" connectable=\"0\" parent=\"" + phone + "\">"
				+ "<mxGeometry width=\"120\" height=\"40\" as=\"geometry\"/></mxCell></Ref>"
				+ "<RefEdge label=\"INVITE\" of=\"x\" id=\"901\">"
				+ "<mxCell style=\"refEdge\" edge=\"1\" parent=\"" + phone + "\" source=\"900\" target=\"" + webrtc + "\">"
				+ "<mxGeometry relative=\"1\" as=\"geometry\"/></mxCell></RefEdge>"
				+ "<Start id=\"902\"><mxCell style=\"start\" vertex=\"1\" connectable=\"0\" parent=\"1\">"
				+ "<mxGeometry width=\"18\" height=\"18\" as=\"geometry\"/></mxCell></Start>"
				+ "<StartEdge label=\"sent by webrtc\" id=\"903\">"
				+ "<mxCell style=\"startEdge\" edge=\"1\" parent=\"1\" source=\"902\" target=\"" + webrtc + "\">"
				+ "<mxGeometry relative=\"1\" as=\"geometry\"/></mxCell></StartEdge>";
		String withStandIns = xml.replace("</root>", standIns + "</root>");

		assertEquals(export(xml), export(withStandIns));
	}

	@Test
	@DisplayName("an unnamed group is refused with a reason")
	void unnamedGroupRefused() throws Exception {
		String xml = importXml(CONFIG).replace("label=\"Media\"", "label=\"\"");
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> export(xml));
		assertTrue(e.getMessage().contains("needs a name"), e.getMessage());
	}

}
