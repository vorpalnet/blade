package org.vorpal.blade.applications.dashboard;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.vorpal.blade.framework.v3.net.NetworkAddresses;
import org.vorpal.blade.framework.v3.net.NetworkSite;
import org.vorpal.blade.framework.v3.net.SiteAddresses;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/// The network map's addresses that no site claims, recorded and located
/// ([NetworkAddresses]) so the map can place them without anyone typing them
/// into the sites.
///
/// One pass, on the network map's analytics refresh (no timer of its own):
///
/// 1. Record every address in the map's `unplaced` lists: call origins,
///    servers that refused legs, failing remotes, balancer endpoints.
/// 2. Locate up to [#BATCH] rows not yet located: a private address takes
///    the location of the site whose servers saw it, else of the first
///    `cluster` site, since a private address can only be reached from
///    inside; any other address is looked up in the geo-IP files ([GeoIp]):
///    its city, the network that owns it, and its host name.
///    With no file, public addresses wait, unlocated, for one.
/// 3. Read back where the unplaced addresses are, for the map.
final class AddressLocator {

	/// Rows located per pass: each is one update, and a pass runs inside a
	/// map request.
	static final int BATCH = 20;

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private AddressLocator() {
	}

	/// The addresses in a map's `unplaced` lists, each with what named it.
	static List<NetworkAddresses.Seen> unplaced(JsonNode unplaced) {
		List<NetworkAddresses.Seen> out = new ArrayList<>();
		unplaced.path("origins").forEach(o -> add(out, o.path("origin").asText(null), "origin", null, time(o)));
		unplaced.path("failures").forEach(f -> add(out, f.path("server").asText(null), "refusal", null, time(f)));
		unplaced.path("remotes").forEach(r -> add(out, r.path("remote").asText(null), "remote", r.path("server").asText(null), null));
		unplaced.path("endpoints").forEach(e -> add(out, e.path("uri").asText(e.path("name").asText(null)), "endpoint",
				e.path("node").asText(null), null));
		return out;
	}

	/// When an unplaced entry last happened (its `last`, epoch ms): the last
	/// call from an origin, the last refusal from a server. Null for an entry
	/// with no time, which is only ever recorded once.
	private static Long time(JsonNode n) {
		return n.path("last").canConvertToLong() && n.path("last").asLong() > 0 ? n.path("last").asLong() : null;
	}

	private static void add(List<NetworkAddresses.Seen> out, String raw, String as, String by, Long at) {
		String host = SiteAddresses.host(raw);
		if (host != null && !host.startsWith("jdbc/")) {
			out.add(new NetworkAddresses.Seen(host, as, by, at));
		}
	}

	/// Where a private address is: at the site whose servers include the
	/// server that saw it, else the first `cluster` site; null with neither.
	static NetworkAddresses.Location privateLocation(String seenBy, List<NetworkSite> sites) {
		NetworkSite at = null;
		for (NetworkSite s : sites) {
			if (s.getLat() == null || s.getLon() == null) {
				continue;
			}
			if (seenBy != null && s.getServers().contains(seenBy)) {
				at = s;
				break;
			}
			if (at == null && s.has("cluster")) {
				at = s;
			}
		}
		if (at == null) {
			return null;
		}
		NetworkAddresses.Location l = new NetworkAddresses.Location();
		l.city = at.getCity();
		l.lat = at.getLat();
		l.lon = at.getLon();
		l.from = "site " + at.getName();
		return l;
	}

	/// Record, locate, and read back: `{address: {city, region, country,
	/// lat, lon, from}}` for the unplaced addresses that have a place.
	static ObjectNode pass(DataSource ds, JsonNode unplaced, List<NetworkSite> sites, GeoIp geo) throws SQLException {
		List<NetworkAddresses.Seen> seen = unplaced(unplaced);
		NetworkAddresses.seen(ds, seen);
		boolean file = geo != null && geo.available();
		for (NetworkAddresses.Unlocated u : NetworkAddresses.unlocated(ds, BATCH)) {
			if (NetworkAddresses.isPrivate(u.address)) {
				NetworkAddresses.Location l = privateLocation(u.seenBy, sites);
				if (l != null) {
					l.hostName = GeoIp.hostName(u.address);
					NetworkAddresses.locate(ds, u.address, l);
				}
			} else if (file) {
				NetworkAddresses.locate(ds, u.address, geo.locate(u.address));
			}
		}
		List<String> addresses = new ArrayList<>();
		seen.forEach(s -> addresses.add(s.address));
		Map<String, NetworkAddresses.Location> found = new LinkedHashMap<>(NetworkAddresses.located(ds, addresses));
		ObjectNode out = MAPPER.createObjectNode();
		found.forEach((address, l) -> {
			ObjectNode o = out.putObject(address);
			o.put("city", l.city);
			o.put("region", l.region);
			o.put("country", l.country);
			o.put("lat", l.lat);
			o.put("lon", l.lon);
			o.put("from", l.from);
			if (l.asNumber != null) o.put("asNumber", l.asNumber);
			if (l.asName != null) o.put("asName", l.asName);
			if (l.hostName != null) o.put("hostName", l.hostName);
		});
		return out;
	}
}
