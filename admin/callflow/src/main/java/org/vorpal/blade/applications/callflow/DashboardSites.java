package org.vorpal.blade.applications.callflow;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.vorpal.blade.framework.v3.configuration.ClusterMembership;
import org.vorpal.blade.framework.v3.configuration.ConfigFiles;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.net.NetworkSite;
import org.vorpal.blade.framework.v3.net.ServerSites;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/// The dashboard's sites (its settings' `sites`), read from its own
/// configuration files as its loader merges them for this server. Trace
/// keeps no list of its own, so the route map and the dashboard's Network
/// map always place an address on the same site. Read, never written:
/// the sites are edited where the dashboard's other settings are.
final class DashboardSites {

	/// The dashboard's configuration, by its deployment name.
	static final String APP = "blade-dashboard";

	private static final ObjectMapper mapper = new ObjectMapper()
			.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	private DashboardSites() {
	}

	/// The sites, empty when the dashboard has none or its file is not
	/// written.
	static List<NetworkSite> read() throws IOException {
		String server = System.getProperty("weblogic.Name", "AdminServer");
		// Only a cluster or server file makes membership matter; most domains have none.
		Map<String, String> membership = ConfigFiles.of(APP, new HashMap<>()).size() <= 1 ? new HashMap<>()
				: ClusterMembership.read();
		List<JsonNode> layers = new ArrayList<>();
		for (ConfigFiles.Entry e : ConfigFiles.serverChain(APP, server, membership)) {
			layers.add(ConfigFiles.read(e, mapper));
		}
		JsonNode merged = ConfigFiles.merge(layers, mapper);
		JsonNode sites = merged == null ? null : merged.get("sites");
		if (sites == null || !sites.isArray()) return new ArrayList<>();
		return mapper.convertValue(sites, new TypeReference<List<NetworkSite>>() {
		});
	}

	/// The sites with this domain's servers that none names added where they
	/// were located ([ServerSites]), the same places the dashboard's map
	/// draws them.
	static List<NetworkSite> withServers(String analyticsDataSource) throws IOException {
		List<NetworkSite> sites = read();
		try {
			javax.naming.InitialContext ctx = new javax.naming.InitialContext();
			try {
				javax.management.MBeanServer dr = (javax.management.MBeanServer) ctx.lookup("java:comp/env/jmx/domainRuntime");
				javax.sql.DataSource ds = null;
				try {
					ds = (javax.sql.DataSource) ctx.lookup(analyticsDataSource);
				} catch (javax.naming.NamingException noAnalytics) {
					// Servers are placed only once their addresses are located.
				}
				return ServerSites.complete(sites, dr, ds, SettingsManager.getDomainName());
			} finally {
				ctx.close();
			}
		} catch (javax.naming.NamingException e) {
			return sites;
		}
	}
}
