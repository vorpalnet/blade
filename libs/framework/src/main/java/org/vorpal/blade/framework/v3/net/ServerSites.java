package org.vorpal.blade.framework.v3.net;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.sql.DataSource;

/// This domain's servers placed on the map without anyone typing them in.
///
/// The `sites` the dashboard's settings list are what an administrator wrote:
/// a server appears on the Network map, and Trace places a call's hop on it,
/// only when a site names it in `servers`. A domain with no sites had no home
/// on its own map, and a server added later had none until someone edited the
/// list. [#complete] adds the servers no site names:
///
/// 1. Each server's addresses come from its configuration: its listen
///    address, each network channel's listen and public address (a SIP
///    channel's public address is usually the one the world can see), and its
///    machine's Node Manager. A running dynamic server adds its runtime listen
///    address.
/// 2. Its public addresses are recorded in [NetworkAddresses] (as `server`),
///    and the dashboard's locator places them from its geo-IP files like any
///    other address. Host names come from the domain's own configuration, so
///    resolving them here is safe.
/// 3. A located server joins a written site within [#NEAR_KM] of where it
///    was located, else a site of its own named for the domain, one per place.
///    A server with only private addresses, or not yet located, joins that
///    site, else the first written `cluster` site, else waits for one.
///
/// A written site always wins: a server it names is never moved. Nothing is
/// placed until the locator has run once with a geo-IP file.
public final class ServerSites {

	private static final Logger LOG = Logger.getLogger(ServerSites.class.getName());
	private static final String DRS = "com.bea:Name=DomainRuntimeService,Type=weblogic.management.mbeanservers.domainruntime.DomainRuntimeServiceMBean";

	/// How close a located server must be to a written site to join it.
	static final double NEAR_KM = 50;
	/// What [NetworkAddresses] records a server's address as.
	public static final String AS = "server";
	private static final long CACHE_MS = 30_000L;

	private static volatile List<NetworkSite> cached;
	/// The written sites the cache was built from, by name and servers: Trace
	/// reads them fresh from the file on every call.
	private static volatile String cachedFor;
	private static volatile long cachedAt;

	private ServerSites() {
	}

	/// The written sites with this domain's unnamed servers added, read at most
	/// every 30 seconds. On any failure, the written sites unchanged.
	public static List<NetworkSite> complete(List<NetworkSite> written, MBeanServer domainRuntime, DataSource ds,
			String domain) {
		List<NetworkSite> sites = written == null ? new ArrayList<>() : written;
		long now = System.currentTimeMillis();
		StringBuilder key = new StringBuilder();
		for (NetworkSite s : sites) {
			key.append(s.getName()).append(s.getServers()).append(s.getLat()).append(s.getLon()).append('|');
		}
		List<NetworkSite> hit = cached;
		if (hit != null && key.toString().equals(cachedFor) && now - cachedAt < CACHE_MS) {
			return hit;
		}
		List<NetworkSite> out = sites;
		try {
			Map<String, List<String>> addresses = addresses(domainRuntime);
			Set<String> claimed = claimed(sites);
			List<NetworkAddresses.Seen> seen = new ArrayList<>();
			Set<String> lookup = new LinkedHashSet<>();
			for (Map.Entry<String, List<String>> e : addresses.entrySet()) {
				if (claimed.contains(e.getKey())) {
					continue;
				}
				for (String a : e.getValue()) {
					if (isPublicLiteral(a)) {
						seen.add(new NetworkAddresses.Seen(a, AS, e.getKey()));
						lookup.add(a);
					}
				}
			}
			Map<String, NetworkAddresses.Location> located = new LinkedHashMap<>();
			if (ds != null && !lookup.isEmpty()) {
				NetworkAddresses.seen(ds, seen);
				located = NetworkAddresses.located(ds, lookup);
			}
			out = place(sites, addresses, located, domain);
		} catch (Exception e) {
			LOG.log(Level.FINE, "servers not placed", e);
		}
		cached = out;
		cachedFor = key.toString();
		cachedAt = now;
		return out;
	}

	/// The written sites (copied, never changed) plus where the unnamed servers
	/// go: `addresses` is each server's addresses, `located` where the public
	/// ones were found.
	static List<NetworkSite> place(List<NetworkSite> written, Map<String, List<String>> addresses,
			Map<String, NetworkAddresses.Location> located, String domain) {
		List<NetworkSite> out = new ArrayList<>();
		for (NetworkSite s : written) {
			out.add(copy(s));
		}
		Set<String> claimed = claimed(written);
		Map<String, Group> groups = new LinkedHashMap<>();
		List<String> waiting = new ArrayList<>();
		for (Map.Entry<String, List<String>> e : new TreeMap<>(addresses).entrySet()) {
			String server = e.getKey();
			if (claimed.contains(server)) {
				continue;
			}
			NetworkAddresses.Location where = null;
			for (String a : e.getValue()) {
				NetworkAddresses.Location l = located.get(NetworkAddresses.normal(a));
				if (l != null && l.placed()) {
					where = l;
					break;
				}
			}
			if (where == null) {
				waiting.add(server);
				continue;
			}
			NetworkSite near = nearest(out, where.lat, where.lon);
			if (near != null) {
				join(near, server, e.getValue());
				continue;
			}
			String key = Math.round(where.lat * 10) + "," + Math.round(where.lon * 10);
			NetworkAddresses.Location place = where;
			groups.computeIfAbsent(key, k -> new Group(place)).add(server, e.getValue());
		}
		List<NetworkSite> made = new ArrayList<>();
		for (Group g : groups.values()) {
			NetworkSite s = new NetworkSite(groups.size() == 1 ? domain : domain + " · " + g.where.city, g.place(),
					g.where.lat, g.where.lon, java.util.Collections.singletonList("cluster"));
			s.setServers(new ArrayList<>(g.servers));
			s.setAddresses(new ArrayList<>(g.addresses));
			made.add(s);
		}
		NetworkSite home = !made.isEmpty() ? made.get(0) : firstCluster(out);
		if (home != null) {
			for (String server : waiting) {
				join(home, server, addresses.get(server));
			}
		}
		out.addAll(made);
		return out;
	}

	/// Each server the domain defines, dynamic ones included, with the
	/// addresses its configuration and runtime name, host names resolved.
	static Map<String, List<String>> addresses(MBeanServer dr) throws Exception {
		Map<String, Set<String>> found = new TreeMap<>();
		ObjectName drs = new ObjectName(DRS);
		ObjectName domainRuntime = (ObjectName) dr.getAttribute(drs, "DomainRuntime");
		for (ObjectName lc : (ObjectName[]) dr.getAttribute(domainRuntime, "ServerLifeCycleRuntimes")) {
			String name = (String) get(dr, lc, "Name");
			if (name != null) {
				found.computeIfAbsent(name, k -> new LinkedHashSet<>());
			}
		}
		ObjectName config = (ObjectName) dr.getAttribute(drs, "DomainConfiguration");
		for (ObjectName s : (ObjectName[]) dr.getAttribute(config, "Servers")) {
			Set<String> a = found.computeIfAbsent((String) get(dr, s, "Name"), k -> new LinkedHashSet<>());
			add(a, get(dr, s, "ListenAddress"));
			Object naps = get(dr, s, "NetworkAccessPoints");
			if (naps instanceof ObjectName[]) {
				for (ObjectName nap : (ObjectName[]) naps) {
					add(a, get(dr, nap, "PublicAddress"));
					add(a, get(dr, nap, "ListenAddress"));
				}
			}
			Object machine = get(dr, s, "Machine");
			if (machine instanceof ObjectName) {
				Object nm = get(dr, (ObjectName) machine, "NodeManager");
				if (nm instanceof ObjectName) {
					add(a, get(dr, (ObjectName) nm, "ListenAddress"));
				}
			}
		}
		Object runtimes = dr.getAttribute(drs, "ServerRuntimes");
		if (runtimes instanceof ObjectName[]) {
			for (ObjectName r : (ObjectName[]) runtimes) {
				Set<String> a = found.computeIfAbsent((String) get(dr, r, "Name"), k -> new LinkedHashSet<>());
				Object listen = get(dr, r, "ListenAddress"); // "host/ip"
				if (listen != null) {
					for (String part : listen.toString().split("/")) {
						add(a, part);
					}
				}
			}
		}
		Map<String, List<String>> out = new TreeMap<>();
		for (Map.Entry<String, Set<String>> e : found.entrySet()) {
			Set<String> all = new LinkedHashSet<>(e.getValue());
			for (String a : e.getValue()) {
				if (!isLiteral(a)) {
					try {
						for (InetAddress ip : InetAddress.getAllByName(a)) {
							all.add(ip.getHostAddress());
						}
					} catch (Exception unresolved) {
						// Kept by name; a site may still match it.
					}
				}
			}
			out.put(e.getKey(), new ArrayList<>(all));
		}
		return out;
	}

	private static final class Group {
		final NetworkAddresses.Location where;
		final Set<String> servers = new LinkedHashSet<>();
		final Set<String> addresses = new LinkedHashSet<>();

		Group(NetworkAddresses.Location where) {
			this.where = where;
		}

		void add(String server, Collection<String> a) {
			servers.add(server);
			addresses.addAll(a);
		}

		String place() {
			StringBuilder b = new StringBuilder();
			for (String part : new String[] { where.city, where.region, where.country }) {
				if (part != null && !part.isEmpty()) {
					b.append(b.length() == 0 ? "" : ", ").append(part);
				}
			}
			return (b.length() == 0 ? "located" : b) + (where.from == null ? "" : " · located by " + where.from);
		}
	}

	private static Set<String> claimed(List<NetworkSite> sites) {
		Set<String> claimed = new LinkedHashSet<>();
		for (NetworkSite s : sites) {
			if (s.getServers() != null) {
				claimed.addAll(s.getServers());
			}
		}
		return claimed;
	}

	private static NetworkSite nearest(List<NetworkSite> sites, double lat, double lon) {
		NetworkSite best = null;
		double bestKm = NEAR_KM;
		for (NetworkSite s : sites) {
			if (s.getLat() == null || s.getLon() == null) {
				continue;
			}
			double km = km(lat, lon, s.getLat(), s.getLon());
			if (km <= bestKm) {
				best = s;
				bestKm = km;
			}
		}
		return best;
	}

	private static NetworkSite firstCluster(List<NetworkSite> sites) {
		for (NetworkSite s : sites) {
			if (s.has("cluster")) {
				return s;
			}
		}
		return null;
	}

	private static void join(NetworkSite site, String server, List<String> addresses) {
		List<String> servers = new ArrayList<>(site.getServers() == null ? new ArrayList<>() : site.getServers());
		servers.add(server);
		site.setServers(servers);
		if (addresses != null && !addresses.isEmpty()) {
			Set<String> a = new LinkedHashSet<>(site.getAddresses() == null ? new ArrayList<>() : site.getAddresses());
			a.addAll(addresses);
			site.setAddresses(new ArrayList<>(a));
		}
	}

	private static NetworkSite copy(NetworkSite s) {
		NetworkSite c = new NetworkSite();
		c.setName(s.getName());
		c.setCity(s.getCity());
		c.setLat(s.getLat());
		c.setLon(s.getLon());
		c.setRoles(s.getRoles() == null ? null : new ArrayList<>(s.getRoles()));
		c.setServers(s.getServers() == null ? null : new ArrayList<>(s.getServers()));
		c.setAddresses(s.getAddresses() == null ? null : new ArrayList<>(s.getAddresses()));
		c.setDatasources(s.getDatasources() == null ? null : new ArrayList<>(s.getDatasources()));
		c.setQuietMinutes(s.getQuietMinutes());
		return c;
	}

	/// Great-circle distance in kilometres.
	static double km(double lat1, double lon1, double lat2, double lon2) {
		double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
		double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
				+ Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
		return 6371 * 2 * Math.asin(Math.min(1, Math.sqrt(h)));
	}

	private static boolean isLiteral(String a) {
		return a.indexOf(':') >= 0 || a.matches("\\d{1,3}(\\.\\d{1,3}){3}");
	}

	private static boolean isPublicLiteral(String a) {
		return isLiteral(a) && !NetworkAddresses.isPrivate(a);
	}

	private static void add(Set<String> to, Object address) {
		String a = address == null ? null : NetworkAddresses.normal(address.toString());
		if (a != null && !a.equals("0.0.0.0") && !a.equals("localhost") && !a.startsWith("127.")) {
			to.add(a);
		}
	}

	private static Object get(MBeanServer dr, ObjectName on, String attr) {
		try {
			return dr.getAttribute(on, attr);
		} catch (Exception e) {
			return null;
		}
	}
}
