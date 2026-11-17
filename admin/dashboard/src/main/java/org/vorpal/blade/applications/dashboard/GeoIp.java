package org.vorpal.blade.applications.dashboard;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.vorpal.blade.framework.v3.net.NetworkAddresses;

import com.maxmind.db.Reader;

/// Where a public IP address is and whose it is, from two geo-IP files on the
/// AdminServer's disk: DB-IP's IP to City Lite (city, region, country,
/// coordinates) and IP to ASN Lite (the network that owns the address), both
/// CC BY 4.0, a new edition monthly, in MaxMind's `.mmdb` format, read with
/// MaxMind's reader (Apache 2.0). Nothing leaves the domain but reverse DNS,
/// which names the host ([#hostName]).
///
/// The files are `DashboardSettings.geoIpFile` and `geoAsnFile`, relative to
/// the domain root and kept out of `config/`, which WebLogic copies to every
/// server (`install.sh <env> geoip` fetches both). Each is opened
/// memory-mapped on first use and again whenever it changes on disk. A
/// missing file only means fewer details.
final class GeoIp implements Closeable {

	private static final Logger logger = Logger.getLogger(GeoIp.class.getName());
	private static final Pattern IP_LITERAL = Pattern.compile("^(\\d{1,3}(\\.\\d{1,3}){3}|[0-9a-fA-F:]*:[0-9a-fA-F:.]*)$");

	/// One `.mmdb` file, reopened when it changes.
	private static final class Db {
		final File file;
		Reader reader;
		long modified = -1;
		String edition;

		Db(String path) {
			this.file = path == null ? null : new File(path);
		}

		Reader open() {
			long m = file != null && file.isFile() ? file.lastModified() : -1;
			if (m != modified) {
				close();
				modified = m;
				if (m >= 0) {
					try {
						reader = new Reader(file, Reader.FileMode.MEMORY_MAPPED);
						SimpleDateFormat month = new SimpleDateFormat("yyyy-MM");
						month.setTimeZone(TimeZone.getTimeZone("UTC"));
						String type = reader.getMetadata().getDatabaseType();
						edition = (type != null && type.toLowerCase().contains("dbip") ? "db-ip " : "geo-ip ")
								+ month.format(reader.getMetadata().getBuildDate());
						logger.info("geo-ip file " + file + ": " + type + ", " + edition);
					} catch (IOException | RuntimeException e) {
						logger.log(Level.WARNING, "geo-ip file " + file + " could not be read", e);
						reader = null;
					}
				}
			}
			return reader;
		}

		void close() {
			if (reader != null) {
				try {
					reader.close();
				} catch (IOException e) {
					// the next open replaces it
				}
				reader = null;
				edition = null;
			}
		}
	}

	private final Db city;
	private final Db asn;

	GeoIp(String cityPath) {
		this(cityPath, null);
	}

	GeoIp(String cityPath, String asnPath) {
		this.city = new Db(cityPath);
		this.asn = new Db(asnPath);
	}

	/// Whether there is a file to read.
	synchronized boolean available() {
		return city.open() != null || asn.open() != null;
	}

	/// Where `address` is and whose it is, or null when no file knows it and
	/// it has no host name. A location without coordinates still carries the
	/// network and host name; it is recorded, and not placed.
	@SuppressWarnings("unchecked")
	synchronized NetworkAddresses.Location locate(String address) {
		InetAddress ip;
		try {
			ip = InetAddress.getByName(address);
		} catch (Exception e) {
			return null;
		}
		NetworkAddresses.Location l = null;
		Reader c = city.open();
		if (c != null) {
			try {
				l = from(c.get(ip, Map.class), city.edition);
			} catch (Exception e) {
				logger.log(Level.FINE, "geo-ip lookup failed for " + address, e);
			}
		}
		Reader a = asn.open();
		if (a != null) {
			try {
				Map<String, Object> record = a.get(ip, Map.class);
				if (record != null) {
					if (l == null) {
						l = new NetworkAddresses.Location();
						l.from = asn.edition;
					}
					network(record, l);
				}
			} catch (Exception e) {
				logger.log(Level.FINE, "asn lookup failed for " + address, e);
			}
		}
		String host = hostName(address);
		if (host != null) {
			if (l == null) {
				l = new NetworkAddresses.Location();
				l.from = "dns";
			}
			l.hostName = host;
		}
		return l;
	}

	/// The reverse DNS name of an address literal, or null when it has none
	/// (or is a host name already).
	static String hostName(String address) {
		if (address == null || !IP_LITERAL.matcher(address).matches()) {
			return null;
		}
		try {
			String name = InetAddress.getByName(address).getCanonicalHostName();
			return name == null || name.equals(address) || IP_LITERAL.matcher(name).matches() ? null
					: name.replaceAll("\\.$", "").toLowerCase();
		} catch (Exception e) {
			return null;
		}
	}

	/// A city record (the GeoIP2 City layout DB-IP's file uses) as a location;
	/// null when it has no coordinates.
	@SuppressWarnings("unchecked")
	static NetworkAddresses.Location from(Map<String, Object> record, String edition) {
		if (record == null) {
			return null;
		}
		Map<String, Object> location = map(record.get("location"));
		Object lat = location.get("latitude"), lon = location.get("longitude");
		if (!(lat instanceof Number) || !(lon instanceof Number)) {
			return null;
		}
		NetworkAddresses.Location l = new NetworkAddresses.Location();
		l.lat = ((Number) lat).doubleValue();
		l.lon = ((Number) lon).doubleValue();
		l.city = name(record.get("city"));
		Object subdivisions = record.get("subdivisions");
		if (subdivisions instanceof List && !((List<Object>) subdivisions).isEmpty()) {
			l.region = name(((List<Object>) subdivisions).get(0));
		}
		Object iso = map(record.get("country")).get("iso_code");
		l.country = iso == null ? null : iso.toString();
		l.from = edition;
		return l;
	}

	/// An ASN record (the GeoLite2 ASN layout DB-IP's file uses) onto a
	/// location: the owning network's number and name.
	static void network(Map<String, Object> record, NetworkAddresses.Location l) {
		Object number = record.get("autonomous_system_number"), name = record.get("autonomous_system_organization");
		if (number instanceof Number) {
			l.asNumber = ((Number) number).longValue();
		}
		if (name != null) {
			l.asName = name.toString();
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(Object o) {
		return o instanceof Map ? (Map<String, Object>) o : java.util.Collections.emptyMap();
	}

	private static String name(Object o) {
		Object en = map(map(o).get("names")).get("en");
		return en == null ? null : en.toString();
	}

	@Override
	public synchronized void close() {
		city.close();
		asn.close();
	}
}
