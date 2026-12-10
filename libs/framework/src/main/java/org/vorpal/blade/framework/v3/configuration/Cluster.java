package org.vorpal.blade.framework.v3.configuration;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NamingException;

/// The servers of a WebLogic cluster, their t3 addresses, and the remote beans on them, from any
/// server of the domain. This is how one tier finds another with no address written in a config
/// file: add a server to a cluster and it appears here within [#TTL_MS].
///
/// The members come from the domain configuration that every managed server holds a copy of, so
/// this works on an engine, a media server or the AdminServer alike. It is configuration, not
/// liveness: a configured server may be down, and a caller finds that out by calling it.
///
/// ```java
/// static final Cluster.Remote<RemoteRoom> ROOMS = new Cluster.Remote<>(RemoteRoom.class, RemoteRoom.JNDI);
/// static final Cluster.Remote<RemoteDialogs> ENGINES = new Cluster.Remote<>(RemoteDialogs.class, RemoteDialogs.JNDI);
///
/// RemoteRoom room = ROOMS.at("MEDIA_TIER_CLUST", "media0");    // one server
/// RemoteDialogs dialogs = ENGINES.any("BEA_ENGINE_TIER_CLUST"); // whichever member answers
/// ```
///
/// [ClusterMembership] answers a different question, which cluster each server is in, and only on
/// the AdminServer.
public final class Cluster {

	/// How long a cluster's member list is reused before it is read again.
	public static final long TTL_MS = 30_000;

	/// One configured server: its name and its t3 address.
	public static final class Member {
		public final String name;
		public final String url;

		Member(String name, String url) {
			this.name = name;
			this.url = url;
		}

		@Override
		public String toString() {
			return name + "=" + url;
		}
	}

	private static final class Read {
		final long at;
		final List<Member> members;

		Read(long at, List<Member> members) {
			this.at = at;
			this.members = members;
		}
	}

	private static final Map<String, Read> CACHE = new ConcurrentHashMap<>();

	private static final String RUNTIME_SERVICE =
			"com.bea:Name=RuntimeService,Type=weblogic.management.mbeanservers.runtime.RuntimeServiceMBean";

	private Cluster() {
	}

	/// The servers configured in `cluster`, in [#ORDER]. Empty when the cluster does not exist or
	/// cannot be read here.
	public static List<Member> members(String cluster) {
		if (cluster == null || cluster.trim().isEmpty()) {
			return Collections.emptyList();
		}
		String name = cluster.trim();
		Read r = CACHE.get(name);
		long now = System.currentTimeMillis();
		if (r == null || now - r.at > TTL_MS) {
			List<Member> read;
			try {
				read = read(name);
			} catch (Exception e) {
				log("Cluster: cannot read " + name + " from the domain configuration: " + e);
				read = (r == null) ? Collections.emptyList() : r.members;
			}
			if (r == null || !names(read).equals(names(r.members))) {
				log("Cluster: " + name + " = " + read);
			}
			r = new Read(now, read);
			CACHE.put(name, r);
		}
		return r.members;
	}

	/// The names of the servers configured in `cluster`, in [#ORDER].
	public static List<String> names(String cluster) {
		return names(members(cluster));
	}

	/// A bootstrap address naming every server in `cluster`, `t3://a:8001,b:8001`, or null when it
	/// has none. A WebLogic context tries the addresses in turn.
	public static String url(String cluster) {
		List<Member> m = members(cluster);
		if (m.isEmpty()) {
			return null;
		}
		StringBuilder b = new StringBuilder("t3://");
		for (int i = 0; i < m.size(); i++) {
			b.append(i == 0 ? "" : ",").append(m.get(i).url.substring("t3://".length()));
		}
		return b.toString();
	}

	/// The t3 address of `server` in `cluster`, or null when it is not configured there.
	public static String url(String cluster, String server) {
		for (Member m : members(cluster)) {
			if (m.name.equals(server)) {
				return m.url;
			}
		}
		return null;
	}

	/// Server order: by name, with runs of digits compared as numbers, so `media2` comes before
	/// `media10`. A dynamic cluster shrinks from its highest-numbered server, so work packed onto
	/// the first servers in this order leaves empty the ones a scale-in removes.
	public static final Comparator<String> ORDER = (a, b) -> {
		int i = 0;
		int j = 0;
		while (i < a.length() && j < b.length()) {
			char ca = a.charAt(i);
			char cb = b.charAt(j);
			if (Character.isDigit(ca) && Character.isDigit(cb)) {
				int si = i;
				int sj = j;
				while (i < a.length() && Character.isDigit(a.charAt(i))) {
					i++;
				}
				while (j < b.length() && Character.isDigit(b.charAt(j))) {
					j++;
				}
				int c = new BigInteger(a.substring(si, i)).compareTo(new BigInteger(b.substring(sj, j)));
				if (c != 0) {
					return c;
				}
			} else {
				if (ca != cb) {
					return Character.compare(ca, cb);
				}
				i++;
				j++;
			}
		}
		return Integer.compare(a.length() - i, b.length() - j);
	};

	/// A remote bean on the servers of a cluster, looked up by its JNDI name and kept until a call
	/// to it fails. Hold one in a static field of the application, not of the framework: the stubs
	/// it keeps belong to the application's class loader, and go when the application does.
	public static final class Remote<T> {
		private final Class<T> type;
		private final String jndi;
		private final Map<String, T> stubs = new ConcurrentHashMap<>();

		public Remote(Class<T> type, String jndi) {
			this.type = type;
			this.jndi = jndi;
		}

		/// The bean on `server` of `cluster`.
		public T at(String cluster, String server) throws NamingException {
			T s = stubs.get(server);
			if (s == null) {
				String url = url(cluster, server);
				if (url == null) {
					throw new NamingException(server + " is not a server of " + cluster);
				}
				s = lookup(url);
				stubs.put(server, s);
			}
			return s;
		}

		/// The bean on whichever server of `cluster` answers; WebLogic fails over between them.
		public T any(String cluster) throws NamingException {
			String key = "*" + cluster;
			T s = stubs.get(key);
			if (s == null) {
				String url = url(cluster);
				if (url == null) {
					throw new NamingException(cluster + " has no configured servers");
				}
				s = lookup(url);
				stubs.put(key, s);
			}
			return s;
		}

		/// Drop the stub for `server` after a failed call, so the next call looks it up again. A
		/// redeploy of the remote application leaves every caller holding a stub to the old
		/// deployment.
		public void forget(String server) {
			if (server != null) {
				stubs.remove(server);
			}
		}

		/// Drop the stub [#any] returned for `cluster`.
		public void forgetAny(String cluster) {
			stubs.remove("*" + cluster);
		}

		/// Drop every stub.
		public void clear() {
			stubs.clear();
		}

		private T lookup(String url) throws NamingException {
			Hashtable<String, String> env = new Hashtable<>();
			env.put(Context.INITIAL_CONTEXT_FACTORY, "weblogic.jndi.WLInitialContextFactory");
			env.put(Context.PROVIDER_URL, url);
			// The stub is built in the context class loader: make it the one that knows `type`.
			Thread t = Thread.currentThread();
			ClassLoader before = t.getContextClassLoader();
			t.setContextClassLoader(type.getClassLoader());
			InitialContext ctx = new InitialContext(env);
			try {
				return type.cast(ctx.lookup(jndi));
			} finally {
				ctx.close();
				t.setContextClassLoader(before);
			}
		}
	}

	private static List<String> names(List<Member> members) {
		List<String> l = new ArrayList<>();
		for (Member m : members) {
			l.add(m.name);
		}
		return l;
	}

	/// WebLogic registers its runtime MBeans, the domain configuration among them, in the platform
	/// MBean server, so it is reachable from any thread. The JNDI name `java:comp/env/jmx/runtime`
	/// is not: it resolves only inside a component that declares it.
	private static List<Member> read(String cluster) throws Exception {
		MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
		ObjectName svc = new ObjectName(RUNTIME_SERVICE);
		if (!mbs.isRegistered(svc)) {
			throw new IllegalStateException("no WebLogic runtime MBeans in the platform MBean server");
		}
		ObjectName domain = (ObjectName) mbs.getAttribute(svc, "DomainConfiguration");
		List<Member> l = new ArrayList<>();
		for (ObjectName c : (ObjectName[]) mbs.getAttribute(domain, "Clusters")) {
			if (!cluster.equals(mbs.getAttribute(c, "Name"))) {
				continue;
			}
			for (ObjectName s : (ObjectName[]) mbs.getAttribute(c, "Servers")) {
				String name = (String) mbs.getAttribute(s, "Name");
				String host = (String) mbs.getAttribute(s, "ListenAddress");
				if (host == null || host.trim().isEmpty()) {
					host = machineAddress(mbs, s);
				}
				if (host == null || host.trim().isEmpty()) {
					log("Cluster: " + name + " in " + cluster + " has no listen address; left out");
					continue;
				}
				l.add(new Member(name, "t3://" + host.trim() + ":" + mbs.getAttribute(s, "ListenPort")));
			}
		}
		l.sort((x, y) -> ORDER.compare(x.name, y.name));
		return l;
	}

	/// A server that listens on every interface has no listen address of its own; its machine's
	/// Node Manager address is the host's.
	private static String machineAddress(MBeanServer mbs, ObjectName server) {
		try {
			ObjectName machine = (ObjectName) mbs.getAttribute(server, "Machine");
			if (machine == null) {
				return null;
			}
			ObjectName nm = (ObjectName) mbs.getAttribute(machine, "NodeManager");
			return (nm == null) ? null : (String) mbs.getAttribute(nm, "ListenAddress");
		} catch (Exception e) {
			return null;
		}
	}

	/// The application's SIP logger when it has one; otherwise the server log.
	private static void log(String message) {
		org.vorpal.blade.framework.v2.logging.Logger sip = org.vorpal.blade.framework.v2.config.SettingsManager.getSipLogger();
		if (sip == null) {
			java.util.logging.Logger.getLogger(Cluster.class.getName()).warning(message);
		} else {
			sip.warning(message);
		}
	}
}
