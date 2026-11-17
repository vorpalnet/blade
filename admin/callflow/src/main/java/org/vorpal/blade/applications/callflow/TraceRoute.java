package org.vorpal.blade.applications.callflow;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.vorpal.blade.framework.v3.net.NetworkAddresses;
import org.vorpal.blade.framework.v3.net.NetworkSite;
import org.vorpal.blade.framework.v3.net.SiteAddresses;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// One call's route through the network, read from the messages its trace
/// recorded, and placed on the dashboard's sites ([NetworkSite]).
///
/// Each step adds the hops its message names, in the order the message
/// travelled:
///
/// | Step | Hops |
/// |---|---|
/// | SIP request received | the Via stack, bottom (where it began) to top, then this server |
/// | SIP request sent | this server, then the topmost Route, else the Request-URI's host |
/// | SIP response received | this server, then the Record-Route set as the sender sees it (the list reversed), then the Contact |
/// | HTTP request received | the client (`X-Forwarded-For`, `X-Real-IP`), then this server |
/// | HTTP request sent | this server, then the URL's host |
///
/// A Via names the address the hop sent from; `received` replaces it when the
/// next hop saw the packet arrive from somewhere else (a NAT). A response sent
/// adds nothing: it retraces its request's Vias. Steps whose text the viewer
/// may not read have only `peer` (a recorded call's far end), which stands in
/// as the one hop beyond this server. The hops are as far as the headers go:
/// an SBC that hides the topology shows as the only hop upstream, and past a
/// B2BUA only its own leg is visible, yet every traced BLADE app adds its own
/// legs, so the chain joins at this domain's servers.
///
/// **The voice** goes where the SDP says, often not where the signalling
/// went. Each SDP offer (a request's body: INVITE, ACK, UPDATE, PRACK) and the
/// answer to it (a 1xx or 2xx response's body on the same Call-ID) names the
/// two media addresses (`c=`) of one call leg; that pair is a `media` leg
/// between two `media` hops. An SDP whose address is `0.0.0.0` (hold) names
/// none. A viewer who may not read a step's text gets no media from it.
///
/// A hop is placed on the site that claims it: a server by
/// [NetworkSite#getServers], any other address by
/// [SiteAddresses#matches]. Nothing here looks an address up: only the sites'
/// own host names are resolved, so a request cannot make the server resolve
/// a name it chose.
final class TraceRoute {

	private static final Pattern URL_HOST = Pattern.compile("^\\S+\\s+\\w+://\\[?([^\\]/:\\s?#]+)");
	private static final Pattern REQUEST_LINE = Pattern.compile("^[A-Z]+\\s+(\\S+)\\s+SIP/2\\.0");
	private static final Pattern VIA_SENT_BY = Pattern.compile("^SIP\\s*/\\s*2\\.0\\s*/\\s*\\w+\\s+(?:\\[([^\\]]+)\\]|([^\\s;:]+))",
			Pattern.CASE_INSENSITIVE);
	private static final Pattern RECEIVED = Pattern.compile(";\\s*received\\s*=\\s*\\[?([^\\];\\s,]+)", Pattern.CASE_INSENSITIVE);
	private static final Pattern SDP_CONNECTION = Pattern.compile("^c=IN\\s+IP[46]\\s+(\\S+)", Pattern.MULTILINE);
	private static final Pattern STATUS_LINE = Pattern.compile("^SIP/2\\.0\\s+(\\d{3})");

	private TraceRoute() {
	}

	/// One place a message passed through.
	static final class Hop {
		final String address;
		/// One of this domain's servers, by its WebLogic name.
		final boolean server;
		final String kind;

		Hop(String address, boolean server, String kind) {
			this.address = address;
			this.server = server;
			this.kind = kind;
		}
	}

	/// The route of the steps, in the shape the Route tab draws:
	///
	/// ```
	/// { "configured": true,
	///   "hops":  [{"address","kind":"server|sip|http|media","site"}],
	///   "legs":  [{"n","from","to","step","media"}],
	///   "sites": [{"name","city","lat","lon","roles"}] }
	/// ```
	///
	/// `from` and `to` index `hops`; `step` indexes `steps`; `n` numbers the
	/// legs in the order the call first used them. A leg is listed once, by
	/// its first use, whichever way it was crossed. `media` is true on a leg
	/// the voice took (the SDP's addresses), absent on a signalling leg. `sites` holds the sites the
	/// hops are on, placed or not; `site` is null for a hop no site claims.
	static ObjectNode of(JsonNode steps, List<NetworkSite> sites, ObjectMapper mapper) {
		Map<String, Hop> hops = new LinkedHashMap<>();
		List<String> order = new ArrayList<>();
		List<int[]> legs = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		Map<String, String> seenBy = new HashMap<>();
		Map<String, Long> seenAt = new HashMap<>();
		Map<String, String> offers = new HashMap<>();
		int i = 0;
		for (JsonNode s : steps == null ? mapper.createArrayNode() : steps) {
			List<Hop> chain = chain(s);
			for (Hop h : chain) {
				if (!h.server && text(s, "server") != null) seenBy.putIfAbsent(h.address, text(s, "server"));
				if (!h.server && s.hasNonNull("epochMillis")) seenAt.putIfAbsent(h.address, s.get("epochMillis").asLong());
			}
			for (int k = 0; k + 1 < chain.size(); k++) {
				int a = index(chain.get(k), hops, order), b = index(chain.get(k + 1), hops, order);
				if (a == b) continue;
				String key = Math.min(a, b) + "-" + Math.max(a, b);
				if (seen.add(key)) legs.add(new int[] { a, b, i, 0 });
			}
			if (chain.size() == 1) index(chain.get(0), hops, order);
			String[] media = media(s, offers);
			if (media != null) {
				Hop x = new Hop(media[0], false, "media"), y = new Hop(media[1], false, "media");
				for (Hop h : new Hop[] { x, y }) {
					if (text(s, "server") != null) seenBy.putIfAbsent(h.address, text(s, "server"));
					if (s.hasNonNull("epochMillis")) seenAt.putIfAbsent(h.address, s.get("epochMillis").asLong());
				}
				int a = index(x, hops, order), b = index(y, hops, order);
				if (a != b && seen.add("media " + Math.min(a, b) + "-" + Math.max(a, b))) legs.add(new int[] { a, b, i, 1 });
			}
			i++;
		}

		ObjectNode out = mapper.createObjectNode();
		out.put("configured", sites != null && !sites.isEmpty());
		ArrayNode hopsOut = out.putArray("hops");
		Map<String, NetworkSite> used = new LinkedHashMap<>();
		for (String address : order) {
			Hop h = hops.get(address);
			NetworkSite site = siteOf(h, sites);
			ObjectNode o = hopsOut.addObject();
			o.put("address", h.address);
			o.put("kind", h.kind);
			if (site != null) {
				o.put("site", site.getName());
				used.putIfAbsent(site.getName(), site);
			} else {
				o.putNull("site");
				if (seenBy.containsKey(h.address)) o.put("seenBy", seenBy.get(h.address));
				if (seenAt.containsKey(h.address)) o.put("seenAt", seenAt.get(h.address));
			}
		}
		ArrayNode legsOut = out.putArray("legs");
		int n = 1;
		for (int[] l : legs) {
			ObjectNode leg = legsOut.addObject().put("n", n++).put("from", l[0]).put("to", l[1]).put("step", l[2]);
			if (l[3] == 1) leg.put("media", true);
		}
		ArrayNode sitesOut = out.putArray("sites");
		for (NetworkSite s : used.values()) {
			ObjectNode o = sitesOut.addObject();
			o.put("name", s.getName());
			o.put("city", s.getCity());
			if (s.getLat() != null) o.put("lat", s.getLat());
			if (s.getLon() != null) o.put("lon", s.getLon());
			ArrayNode roles = o.putArray("roles");
			for (String r : s.getRoles()) roles.add(r);
		}
		return out;
	}

	/// The hops no site claims, for [NetworkAddresses#seen]: each with the
	/// server whose step named it.
	static List<NetworkAddresses.Seen> unplaced(ObjectNode route) {
		List<NetworkAddresses.Seen> out = new ArrayList<>();
		for (JsonNode h : route.path("hops")) {
			if (h.path("site").isNull() && !"server".equals(h.path("kind").asText())) {
				out.add(new NetworkAddresses.Seen(h.path("address").asText(),
						"media".equals(h.path("kind").asText()) ? "media" : "hop", h.path("seenBy").asText(null),
						h.hasNonNull("seenAt") ? h.get("seenAt").asLong() : null));
			}
		}
		return out;
	}

	/// Place the hops no site claims where the dashboard located them
	/// ([NetworkAddresses]): a private address placed at a site joins that
	/// site; any other joins a place named for its city, `located` and with
	/// its source in its description. The hop says `located` too, and carries
	/// the row as `detail`: its city, region, country and coordinates, the
	/// network that owns it, its host name, and when it was seen.
	static void placeLocated(ObjectNode route, Map<String, NetworkAddresses.Location> located, List<NetworkSite> sites) {
		if (located == null || located.isEmpty()) return;
		ArrayNode out = (ArrayNode) route.path("sites");
		Set<String> listed = new HashSet<>();
		out.forEach(s -> listed.add(s.path("name").asText()));
		for (JsonNode hop : route.path("hops")) {
			NetworkAddresses.Location l = hop.path("site").isNull() ? located.get(hop.path("address").asText()) : null;
			if (l == null || !l.placed()) continue;
			ObjectNode h = (ObjectNode) hop;
			h.put("located", l.from);
			ObjectNode d = h.putObject("detail");
			d.put("city", l.city).put("region", l.region).put("country", l.country).put("lat", l.lat).put("lon", l.lon);
			if (l.asNumber != null) d.put("asNumber", l.asNumber);
			if (l.asName != null) d.put("asName", l.asName);
			if (l.hostName != null) d.put("hostName", l.hostName);
			if (l.firstSeen != null) d.put("firstSeen", l.firstSeen);
			if (l.lastSeen != null) d.put("lastSeen", l.lastSeen);
			if (l.seenCount != null) d.put("seenCount", l.seenCount);
			String at = l.from != null && l.from.startsWith("site ") ? l.from.substring(5) : null;
			NetworkSite site = null;
			for (NetworkSite s : sites == null ? new ArrayList<NetworkSite>() : sites) {
				if (s.getName().equals(at)) site = s;
			}
			String name;
			ObjectNode o = null;
			if (site != null) {
				name = site.getName();
				if (listed.add(name)) {
					o = out.addObject().put("name", name).put("city", site.getCity());
					if (site.getLat() != null) o.put("lat", site.getLat());
					if (site.getLon() != null) o.put("lon", site.getLon());
					ArrayNode roles = o.putArray("roles");
					site.getRoles().forEach(roles::add);
				}
			} else {
				StringBuilder where = new StringBuilder();
				for (String part : new String[] { l.city, l.region, l.country }) {
					if (part != null && !part.isEmpty()) where.append(where.length() == 0 ? "" : ", ").append(part);
				}
				name = (l.city != null ? l.city : hop.path("address").asText()) + " (located)";
				if (listed.add(name)) {
					out.addObject().put("name", name)
							.put("city", (where.length() == 0 ? hop.path("address").asText() : where) + " · located by " + l.from)
							.put("lat", l.lat).put("lon", l.lon).put("located", true).putArray("roles");
				}
			}
			h.put("site", name);
		}
	}

	/// The media leg a step completes, `{offer address, answer address}`, or
	/// null: a request's SDP is remembered as its Call-ID's offer, and a 1xx or
	/// 2xx response's SDP on that Call-ID answers it.
	static String[] media(JsonNode s, Map<String, String> offers) {
		String message = text(s, "message");
		if (message == null) return null;
		String address = sdpAddress(message);
		if (address == null) return null;
		String callId = first(headers(message, "call-id", "i"));
		if (callId == null) return null;
		String kind = String.valueOf(text(s, "kind"));
		if ("request".equals(kind)) {
			offers.put(callId, address);
			return null;
		}
		Matcher status = STATUS_LINE.matcher(message);
		if (!"response".equals(kind) || !status.find() || status.group(1).charAt(0) > '2') return null;
		String offer = offers.get(callId);
		return offer == null || offer.equals(address) ? null : new String[] { offer, address };
	}

	/// The media address an SDP body names: its session `c=` line, else its
	/// first media's; null with no SDP, or for `0.0.0.0` (hold).
	static String sdpAddress(String message) {
		int body = message.indexOf("\r\n\r\n");
		body = body >= 0 ? body + 4 : message.indexOf("\n\n") >= 0 ? message.indexOf("\n\n") + 2 : -1;
		if (body < 0) return null;
		Matcher c = SDP_CONNECTION.matcher(message.substring(body).replace("\r", ""));
		if (!c.find()) return null;
		String address = c.group(1).toLowerCase(Locale.ROOT).replaceAll("/\\d+$", "");
		return address.equals("0.0.0.0") || address.equals("::") ? null : address;
	}

	private static int index(Hop h, Map<String, Hop> hops, List<String> order) {
		String key = (h.server ? "server:" : "media".equals(h.kind) ? "media:" : "") + h.address;
		if (!hops.containsKey(key)) {
			hops.put(key, h);
			order.add(key);
		}
		return order.indexOf(key);
	}

	/// The site that claims a hop, the first in the list; null for none.
	static NetworkSite siteOf(Hop h, List<NetworkSite> sites) {
		if (sites == null) return null;
		for (NetworkSite s : sites) {
			if (h.server ? s.getServers().contains(h.address) : SiteAddresses.matches(s.getAddresses(), h.address)) {
				return s;
			}
		}
		return null;
	}

	/// The hops one step's message names, in the order it travelled.
	static List<Hop> chain(JsonNode s) {
		String server = text(s, "server");
		Hop self = server == null ? null : new Hop(server, true, "server");
		String message = text(s, "message");
		String kind = String.valueOf(text(s, "kind"));
		boolean in = "in".equals(text(s, "direction"));
		List<Hop> out = new ArrayList<>();
		if (message == null) {
			// text withheld, or a recorded step: the leg's far end only
			String peer = text(s, "peer");
			if (peer == null || peer.startsWith("leg ")) return Collections.emptyList();
			Hop far = new Hop(SiteAddresses.host(peer), false, kind.startsWith("http") ? "http" : "sip");
			if (far.address == null) return Collections.emptyList();
			add(out, in ? far : self, in ? self : far);
			return out;
		}
		switch (kind) {
		case "request":
			if (in) {
				List<String> vias = headers(message, "via", "v");
				for (int k = vias.size() - 1; k >= 0; k--) add(out, sip(viaAddress(vias.get(k))));
				add(out, self);
			} else {
				add(out, self);
				List<String> route = headers(message, "route", null);
				add(out, sip(route.isEmpty() ? requestUriHost(message) : SiteAddresses.host(route.get(0))));
			}
			break;
		case "response":
			if (in) {
				add(out, self);
				List<String> rr = headers(message, "record-route", null);
				for (int k = rr.size() - 1; k >= 0; k--) add(out, sip(SiteAddresses.host(rr.get(k))));
				List<String> contact = headers(message, "contact", "m");
				if (!contact.isEmpty()) add(out, sip(SiteAddresses.host(contact.get(0))));
				if (out.size() == 1) out.clear();
			}
			break;
		case "http-request":
			if (in) {
				List<String> fwd = headers(message, "x-forwarded-for", null);
				String client = fwd.isEmpty() ? first(headers(message, "x-real-ip", null)) : fwd.get(0);
				if (client != null) add(out, new Hop(client.trim().toLowerCase(Locale.ROOT), false, "http"));
				if (!out.isEmpty()) add(out, self);
			} else {
				Matcher m = URL_HOST.matcher(message);
				if (m.find()) {
					add(out, self);
					add(out, new Hop(m.group(1).toLowerCase(Locale.ROOT), false, "http"));
				}
			}
			break;
		default:
			// a response sent retraces its request; an HTTP response names no host
		}
		return out;
	}

	private static void add(List<Hop> chain, Hop... hops) {
		for (Hop h : hops) {
			if (h == null || h.address == null || h.address.isEmpty()) continue;
			Hop last = chain.isEmpty() ? null : chain.get(chain.size() - 1);
			if (last != null && last.server == h.server && last.address.equals(h.address)) continue;
			chain.add(h);
		}
	}

	private static Hop sip(String address) {
		return address == null ? null : new Hop(address, false, "sip");
	}

	/// The address a Via names: `received` when the next hop recorded one,
	/// else its sent-by host.
	static String viaAddress(String via) {
		Matcher r = RECEIVED.matcher(via);
		if (r.find()) return r.group(1).toLowerCase(Locale.ROOT);
		Matcher m = VIA_SENT_BY.matcher(via.trim());
		if (!m.find()) return null;
		return (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
	}

	private static String requestUriHost(String message) {
		Matcher m = REQUEST_LINE.matcher(message);
		return m.find() ? SiteAddresses.host(m.group(1)) : null;
	}

	/// Every value of a header, in message order: each line of it, split at
	/// the commas between values (not those inside `<>` or quotes). Headers end
	/// at the blank line.
	static List<String> headers(String message, String name, String compact) {
		List<String> out = new ArrayList<>();
		for (String line : message.split("\\r?\\n")) {
			if (line.isEmpty()) break;
			int c = line.indexOf(':');
			if (c < 0) continue;
			String h = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
			if (h.equals(name) || h.equals(compact)) out.addAll(split(line.substring(c + 1)));
		}
		return out;
	}

	private static List<String> split(String value) {
		List<String> out = new ArrayList<>();
		int depth = 0, start = 0;
		boolean quoted = false;
		for (int k = 0; k < value.length(); k++) {
			char ch = value.charAt(k);
			if (ch == '"') quoted = !quoted;
			else if (!quoted && ch == '<') depth++;
			else if (!quoted && ch == '>') depth = Math.max(0, depth - 1);
			else if (!quoted && depth == 0 && ch == ',') {
				out.add(value.substring(start, k).trim());
				start = k + 1;
			}
		}
		String last = value.substring(start).trim();
		if (!last.isEmpty()) out.add(last);
		return out;
	}

	private static String first(List<String> values) {
		return values.isEmpty() ? null : values.get(0);
	}

	private static String text(JsonNode s, String field) {
		JsonNode v = s.get(field);
		return v == null || v.isNull() ? null : v.asText();
	}
}
