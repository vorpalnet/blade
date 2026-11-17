package org.vorpal.blade.applications.callflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.vorpal.blade.framework.v3.net.NetworkSite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// A call's route, from the headers its steps recorded, on the sites.
class TraceRouteTest {

	private static final ObjectMapper mapper = new ObjectMapper();

	private static final String CARRIER_INVITE = String.join("\r\n",
			"INVITE sip:+15550100@192.0.2.10:5060 SIP/2.0",
			"Via: SIP/2.0/UDP 192.0.2.10:5060;branch=z9hG4bK-sbc;received=198.51.100.20",
			"Via: SIP/2.0/UDP 203.0.113.5:5060;branch=z9hG4bK-edge, SIP/2.0/UDP 203.0.113.9;branch=z9hG4bK-origin",
			"From: <sip:+15550199@203.0.113.9>;tag=1",
			"To: <sip:+15550100@192.0.2.10>",
			"Call-ID: a@b",
			"CSeq: 1 INVITE",
			"Content-Length: 0", "", "");

	private static final String SENT_INVITE = String.join("\r\n",
			"INVITE sip:bob@pbx.example.net SIP/2.0",
			"Route: <sip:proxy.example.net;lr>, <sip:edge.example.net;lr>",
			"Via: SIP/2.0/TCP 10.0.0.5:5060;branch=z9hG4bK-us",
			"Content-Length: 0", "", "");

	private static final String ANSWER = String.join("\r\n",
			"SIP/2.0 200 OK",
			"Via: SIP/2.0/TCP 10.0.0.5:5060;branch=z9hG4bK-us",
			"Record-Route: <sip:edge.example.net;lr>, <sip:proxy.example.net;lr>",
			"Contact: <sip:bob@pbx.example.net:5070>",
			"Content-Length: 0", "", "");

	private static ObjectNode step(String server, String direction, String kind, String message) {
		ObjectNode s = mapper.createObjectNode();
		s.put("server", server);
		s.put("direction", direction);
		s.put("kind", kind);
		s.put("message", message);
		return s;
	}

	private static NetworkSite site(String name, List<String> servers, String... addresses) {
		NetworkSite s = new NetworkSite(name, "somewhere", 39.0, -77.0, Arrays.asList("cluster"));
		s.setServers(new ArrayList<>(servers));
		s.setAddresses(new ArrayList<>(Arrays.asList(addresses)));
		return s;
	}

	private static List<String> addresses(JsonNode route) {
		List<String> out = new ArrayList<>();
		route.path("hops").forEach(h -> out.add(h.path("address").asText()));
		return out;
	}

	private static String leg(JsonNode route, int k) {
		JsonNode l = route.path("legs").get(k), hops = route.path("hops");
		return hops.get(l.path("from").asInt()).path("address").asText() + " > "
				+ hops.get(l.path("to").asInt()).path("address").asText() + " @" + l.path("step").asInt();
	}

	@Test
	void aReceivedRequestCameUpItsViaStack() {
		ArrayNode steps = mapper.createArrayNode().add(step("engine0", "in", "request", CARRIER_INVITE));
		JsonNode route = TraceRoute.of(steps, new ArrayList<>(), mapper);
		assertEquals(Arrays.asList("203.0.113.9", "203.0.113.5", "198.51.100.20", "engine0"), addresses(route),
				"bottom Via first, received= over sent-by, this server last");
		assertEquals("203.0.113.9 > 203.0.113.5 @0", leg(route, 0));
		assertEquals("198.51.100.20 > engine0 @0", leg(route, 2));
		assertFalse(route.path("configured").asBoolean());
	}

	@Test
	void aSentRequestGoesToItsFirstRouteAndTheAnswerAddsTheRecordRouteSet() {
		ArrayNode steps = mapper.createArrayNode()
				.add(step("engine1", "out", "request", SENT_INVITE))
				.add(step("engine1", "in", "response", ANSWER));
		JsonNode route = TraceRoute.of(steps, new ArrayList<>(), mapper);
		assertEquals(Arrays.asList("engine1", "proxy.example.net", "edge.example.net", "pbx.example.net"), addresses(route));
		assertEquals("engine1 > proxy.example.net @0", leg(route, 0));
		assertEquals("proxy.example.net > edge.example.net @1", leg(route, 1), "the leg the request took is not listed twice");
		assertEquals(3, route.path("legs").size());
	}

	@Test
	void withoutARouteTheRequestUriNamesTheNextHop() {
		String plain = SENT_INVITE.replaceAll("Route: [^\r]*\r\n", "");
		JsonNode route = TraceRoute.of(mapper.createArrayNode().add(step("engine1", "out", "request", plain)),
				new ArrayList<>(), mapper);
		assertEquals(Arrays.asList("engine1", "pbx.example.net"), addresses(route));
	}

	@Test
	void httpCalloutsAndTheClientThatPlacedTheCall() {
		ArrayNode steps = mapper.createArrayNode()
				.add(step("engine0", "in", "http-request",
						"POST /tpcc/api/v1/call HTTP/1.1\r\nX-Forwarded-For: 198.51.100.77, 10.0.0.1\r\n\r\n{}"))
				.add(step("engine0", "out", "http-request", "GET https://lookup.example.com/v1/caller?n=1 HTTP/1.1\r\n\r\n"))
				.add(step("engine0", "in", "http-response", "HTTP/1.1 200\r\n\r\n"));
		JsonNode route = TraceRoute.of(steps, new ArrayList<>(), mapper);
		assertEquals(Arrays.asList("198.51.100.77", "engine0", "lookup.example.com"), addresses(route));
		assertEquals("http", route.path("hops").get(2).path("kind").asText());
	}

	@Test
	void aStepWithoutItsTextStandsOnItsPeer() {
		ObjectNode recorded = step("engine2", "in", "request", null);
		recorded.putNull("message");
		recorded.put("peer", "sip:192.0.2.44:5060");
		ObjectNode leg = step("engine2", "out", "request", null);
		leg.putNull("message");
		leg.put("peer", "leg 2");
		JsonNode route = TraceRoute.of(mapper.createArrayNode().add(recorded).add(leg), new ArrayList<>(), mapper);
		assertEquals(Arrays.asList("192.0.2.44", "engine2"), addresses(route), "a leg number names no place");
	}

	@Test
	void hopsArePlacedOnTheSitesThatClaimThem() {
		List<NetworkSite> sites = Arrays.asList(
				site("dc", Arrays.asList("engine0"), "10.0.0.0/24"),
				site("carrier", new ArrayList<>(), "203.0.113.0/28"));
		JsonNode route = TraceRoute.of(mapper.createArrayNode().add(step("engine0", "in", "request", CARRIER_INVITE)),
				sites, mapper);
		JsonNode hops = route.path("hops");
		assertEquals("carrier", hops.get(0).path("site").asText());
		assertEquals("carrier", hops.get(1).path("site").asText());
		assertTrue(hops.get(2).path("site").isNull(), "an address no site claims is not placed");
		assertEquals("dc", hops.get(3).path("site").asText(), "a server is placed by name");
		assertEquals(2, route.path("sites").size(), "only the sites the route touches");
		assertTrue(route.path("configured").asBoolean());
	}

	@Test
	void viaAddresses() {
		assertEquals("192.0.2.1", TraceRoute.viaAddress("SIP/2.0/UDP 192.0.2.1:5060;branch=z9"));
		assertEquals("sbc.example.net", TraceRoute.viaAddress("SIP/2.0/TLS SBC.example.net;branch=z9;rport"));
		assertEquals("198.51.100.3", TraceRoute.viaAddress("SIP / 2.0 / TCP 10.0.0.1;received=198.51.100.3;rport=5062"));
		assertEquals("2001:db8::1", TraceRoute.viaAddress("SIP/2.0/UDP [2001:db8::1]:5060;branch=z9"));
	}

	@Test
	void hopsNoSiteClaimsArePlacedWhereTheDashboardLocatedThem() {
		List<NetworkSite> sites = Arrays.asList(site("dc", Arrays.asList("engine0"), "192.0.2.0/24"));
		ObjectNode route = TraceRoute.of(mapper.createArrayNode().add(step("engine0", "in", "request", CARRIER_INVITE)),
				sites, mapper);
		List<org.vorpal.blade.framework.v3.net.NetworkAddresses.Seen> unplaced = TraceRoute.unplaced(route);
		assertEquals(3, unplaced.size(), "the three Via addresses, not the server");
		assertEquals("engine0", unplaced.get(0).by, "seen by the server whose step named it");

		java.util.Map<String, org.vorpal.blade.framework.v3.net.NetworkAddresses.Location> located = new java.util.HashMap<>();
		org.vorpal.blade.framework.v3.net.NetworkAddresses.Location portland = new org.vorpal.blade.framework.v3.net.NetworkAddresses.Location();
		portland.city = "Portland";
		portland.country = "US";
		portland.lat = 45.5;
		portland.lon = -122.7;
		portland.from = "db-ip 2026-11";
		portland.asNumber = 64500L;
		portland.asName = "Example Networks";
		located.put("203.0.113.9", portland);
		located.put("203.0.113.5", portland);
		org.vorpal.blade.framework.v3.net.NetworkAddresses.Location atDc = new org.vorpal.blade.framework.v3.net.NetworkAddresses.Location();
		atDc.lat = 39.0;
		atDc.lon = -77.0;
		atDc.from = "site dc";
		located.put("198.51.100.20", atDc);
		TraceRoute.placeLocated(route, located, sites);

		JsonNode hops = route.path("hops");
		assertEquals("Portland (located)", hops.get(0).path("site").asText());
		assertEquals("Example Networks", hops.get(0).path("detail").path("asName").asText(), "the hop carries its row");
		assertEquals("Portland (located)", hops.get(1).path("site").asText(), "one place per city");
		assertEquals("dc", hops.get(2).path("site").asText(), "placed at a site, it joins the site");
		assertEquals(2, route.path("sites").size());
		assertTrue(route.path("sites").get(1).path("located").asBoolean());
		assertTrue(route.path("sites").get(1).path("city").asText().endsWith("located by db-ip 2026-11"));
	}

	@Test
	void theVoiceGoesWhereTheSdpSays() {
		String offer = String.join("\r\n", "INVITE sip:+15551234567@carrier.example.net SIP/2.0",
				"Via: SIP/2.0/UDP 198.51.100.7:5060;branch=z9hG4bK1", "Call-ID: leg-a@example", "CSeq: 1 INVITE",
				"Content-Type: application/sdp", "", "v=0", "o=- 1 1 IN IP4 198.51.100.7", "s=-",
				"c=IN IP4 198.51.100.20", "t=0 0", "m=audio 20000 RTP/AVP 0", "");
		String answer = String.join("\r\n", "SIP/2.0 200 OK", "Via: SIP/2.0/UDP 198.51.100.7:5060;branch=z9hG4bK1",
				"Call-ID: leg-a@example", "CSeq: 1 INVITE", "Content-Type: application/sdp", "", "v=0",
				"o=- 2 2 IN IP4 203.0.113.9", "s=-", "c=IN IP4 203.0.113.30", "t=0 0", "m=audio 30000 RTP/AVP 0", "");
		String hold = answer.replace("c=IN IP4 203.0.113.30", "c=IN IP4 0.0.0.0");
		ArrayNode steps = mapper.createArrayNode().add(step("engine0", "in", "request", offer))
				.add(step("engine0", "out", "response", answer)).add(step("engine0", "out", "response", hold));
		JsonNode route = TraceRoute.of(steps, null, mapper);
		JsonNode media = null;
		for (JsonNode l : route.path("legs")) {
			if (l.path("media").asBoolean()) media = l;
		}
		assertEquals("198.51.100.20", route.path("hops").get(media.path("from").asInt()).path("address").asText());
		assertEquals("203.0.113.30", route.path("hops").get(media.path("to").asInt()).path("address").asText());
		assertEquals("media", route.path("hops").get(media.path("to").asInt()).path("kind").asText());
		assertEquals(1, media.path("step").asInt(), "the answer completes the leg");
		assertEquals(null, TraceRoute.sdpAddress(hold), "hold names no media address");

		ArrayNode hidden = mapper.createArrayNode().add(step("engine0", "in", "request", null))
				.add(step("engine0", "out", "response", null));
		for (JsonNode l : TraceRoute.of(hidden, null, mapper).path("legs")) {
			assertFalse(l.path("media").asBoolean(), "no text, no voice path");
		}
	}
}
