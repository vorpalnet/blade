package org.vorpal.blade.applications.dashboard;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

import org.vorpal.blade.framework.v3.events.Problems;

/// A server near its `-XX:MaxMetaspaceSize`, raised under Issues until a
/// restart brings it back under.
///
/// Every redeploy loads an application's classes again, and the copies an old
/// deployment still holds are freed only by a restart. A server at its ceiling
/// fails the next class it loads with `OutOfMemoryError: Metaspace`: on ashburn
/// on 2026-11-22, 34 redeploys took engine0 from 922 to 1018 MB of 1024, and the
/// next meetings call, 26 minutes later, failed every INVITE until engine0 was
/// restarted. Servers › Apps already said "restart would pay"; nothing under
/// Issues did, so nothing told an admin before callers found it.
///
/// Raised at `metaspaceCeilingPercent` of the maximum, restated when the whole
/// percent changes, cleared below it. A server with no maximum is never raised:
/// it grows until the machine's memory runs out, which heap and the OS report.
final class MetaspaceCeiling {

	private static final Logger logger = Logger.getLogger(MetaspaceCeiling.class.getName());

	/// Server → the percent last raised for it.
	private static final Map<String, Long> RAISED = new ConcurrentHashMap<>();

	private MetaspaceCeiling() {
	}

	/// What the issue says, or null when `used` is under `ceilingPercent` of
	/// `max` or there is no maximum.
	static String summary(String server, long used, long max, int ceilingPercent) {
		if (max <= 0 || used * 100 < max * ceilingPercent) {
			return null;
		}
		return server + " has used " + used / 1048576 + " of its " + max / 1048576 + " MB of metaspace ("
				+ used * 100 / max + "%): the next deploy, or a class an application loads for the first time,"
				+ " fails with OutOfMemoryError: Metaspace. Redeploys leave their old classes behind until a"
				+ " restart; restart " + server + " when it is quiet.";
	}

	/// Read each running server's metaspace, raise the ones at the ceiling and
	/// clear the ones back under it.
	static void check(MBeanServer dr, int ceilingPercent) {
		try {
			for (ObjectName sr : dr.queryNames(new ObjectName("com.bea:Type=ServerRuntime,*"), null)) {
				String server = HealthServlet.str(dr, sr, "Name");
				Object usage = HealthServlet.get(dr,
						new ObjectName("java.lang:Location=" + server + ",name=Metaspace,type=MemoryPool"), "Usage");
				if (!(usage instanceof CompositeData)) {
					continue;
				}
				long used = ((Number) ((CompositeData) usage).get("used")).longValue();
				long max = ((Number) ((CompositeData) usage).get("max")).longValue();
				String key = "metaspace:" + server;
				String said = summary(server, used, max, ceilingPercent);
				if (said != null) {
					long pct = used * 100 / max;
					Long was = RAISED.put(server, pct);
					if (was == null || was != pct) {
						Problems.raise(key, said, null);
					}
				} else if (RAISED.remove(server) != null) {
					Problems.clear(key);
				}
			}
		} catch (Exception e) {
			logger.log(Level.FINE, "metaspace unread", e);
		}
	}
}
