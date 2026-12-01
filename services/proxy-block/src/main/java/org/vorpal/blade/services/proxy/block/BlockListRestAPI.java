package org.vorpal.blade.services.proxy.block;

import java.sql.Connection;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.naming.InitialContext;
import javax.sql.DataSource;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.DefaultValue;
import javax.ws.rs.GET;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;

import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.block.BlockEntry;
import org.vorpal.blade.framework.v3.block.BlockList;
import org.vorpal.blade.framework.v3.block.FeedIndex;
import org.vorpal.blade.framework.v3.block.FeedMatch;
import org.vorpal.blade.framework.v3.block.Feeds;
import org.vorpal.blade.framework.v3.configuration.connectors.Connector;
import org.vorpal.blade.framework.v3.configuration.connectors.FeedConnector;
import org.vorpal.blade.framework.v3.events.Events;
import org.vorpal.blade.framework.v3.irouter.IRouterConfig;
import org.vorpal.blade.framework.v3.irouter.IRouterServlet;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;

/// The block list over REST, for systems outside the cluster: a CRM, a
/// security team's tooling, an operator's script. Three lists share one shape:
/// `numbers` (blocked caller numbers), `sources` (blocked source addresses)
/// and `allowed` (numbers never blocked). Each has a list, an entry, a PUT that
/// writes one and a DELETE that removes it. Inside the cluster the agent
/// console and Fraud Detection write the same tables through [BlockList]
/// directly, with no HTTP hop.
///
/// A change takes effect on the next call: Call Blocking's lookup reads the
/// tables on every INVITE, with no cache between. Every entry the API writes
/// is marked `api:<user>`, the authenticated caller, and every change is
/// published as [#CHANGED] for an audit trail or any other subscriber.
///
/// Two read-only resources answer an operator's questions. `check` takes a
/// caller number, source address, dialed number and User-Agent, and returns
/// every list entry and feed indicator that matches, with the pack and version
/// of each: why a customer's call was blocked, answered in one request. The
/// fix is usually a PUT to `allowed`, which every block and feed yields to.
/// `feeds` lists the packs this engine loaded or refused, and how many calls
/// each matched. Both read this engine's copy of the packs; every engine
/// loads the same files.
@OpenAPIDefinition(info = @Info( //
		title = "BLADE - Call Blocking", //
		version = "1", //
		description = "Add, list and remove the caller numbers and source addresses Call Blocking refuses, and the numbers it"
				+ " never blocks; check why a call is blocked; list the indicator packs in use."))
@Path("v1")
public class BlockListRestAPI {

	/// How long an entry lasts when the request names no expiry and is not permanent.
	public static final int DEFAULT_DAYS = 30;

	/// The most entries one list request returns.
	public static final int MAX_LIST = 1000;

	/// The event each change raises, declared in `WEB-INF/blade-events.json`.
	static final String CHANGED = "org.vorpal.blade.services.proxy.block.blockListChanged";
	static final int CHANGED_VERSION = 1;

	private static final String LISTS = "{list: numbers|sources|allowed}";

	@Context
	private SecurityContext security;

	@GET
	@Path(LISTS)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Entries of one list (numbers, sources or allowed), newest first; all=true includes expired ones")
	public Response list(@PathParam("list") String name, @QueryParam("all") @DefaultValue("false") boolean all,
			@QueryParam("limit") @DefaultValue("100") int limit) {
		BlockList list = list(name);
		try (Connection c = connection()) {
			List<Map<String, Object>> out = new ArrayList<>();
			for (BlockEntry e : list.list(c, !all, Math.min(Math.max(1, limit), MAX_LIST), Instant.now())) {
				out.add(json(list, e));
			}
			return Response.ok(out).build();
		} catch (Exception e) {
			return unavailable(e);
		}
	}

	@GET
	@Path(LISTS + "/{key}")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "One entry, expired or not")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "OK"),
			@ApiResponse(responseCode = "400", description = "Not a phone number or IP address"),
			@ApiResponse(responseCode = "404", description = "Not on the list") })
	public Response get(@PathParam("list") String name, @PathParam("key") String raw) {
		BlockList list = list(name);
		String key = list.key(raw);
		if (key == null) {
			return bad("not a " + noun(list) + ": " + raw);
		}
		try (Connection c = connection()) {
			BlockEntry e = list.get(c, key);
			return (e != null) ? Response.ok(json(list, e)).build() : Response.status(404).build();
		} catch (Exception e) {
			return unavailable(e);
		}
	}

	@PUT
	@Path(LISTS + "/{key}")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Add an entry, or replace it: treatment (review, tarpit, decline; not for allowed), reason, and days, expires or permanent")
	@ApiResponses({ @ApiResponse(responseCode = "200", description = "The entry as stored"),
			@ApiResponse(responseCode = "400", description = "Bad key, treatment or expiry") })
	public Response put(@PathParam("list") String name, @PathParam("key") String raw, BlockRequest request) {
		BlockList list = list(name);
		String key = list.key(raw);
		if (key == null) {
			return bad("not a " + noun(list) + ": " + raw);
		}
		BlockRequest r = (request != null) ? request : new BlockRequest();
		String treatment = null;
		if (list.kind.defaultTreatment != null) {
			treatment = (r.getTreatment() == null || r.getTreatment().isBlank()) ? list.kind.defaultTreatment
					: r.getTreatment().trim().toLowerCase();
			if (!BlockList.TREATMENTS.contains(treatment)) {
				return bad("treatment must be one of " + BlockList.TREATMENTS);
			}
		} else if (r.getTreatment() != null && !r.getTreatment().isBlank()) {
			return bad("an allowed number takes no treatment");
		}
		Instant now = Instant.now();
		Instant expires;
		boolean hasExpires = r.getExpires() != null && !r.getExpires().isBlank();
		if (r.isPermanent()) {
			if (hasExpires || r.getDays() != null) {
				return bad("permanent takes no expires or days");
			}
			expires = null;
		} else if (hasExpires) {
			try {
				expires = Instant.parse(r.getExpires().trim());
			} catch (DateTimeParseException e) {
				return bad("expires is not an ISO-8601 instant, such as 2027-01-31T00:00:00Z: " + r.getExpires());
			}
			if (!expires.isAfter(now)) {
				return bad("expires is in the past: " + expires);
			}
		} else if (r.getDays() != null) {
			if (r.getDays() < 1) {
				return bad("days must be at least 1");
			}
			expires = now.plus(r.getDays(), ChronoUnit.DAYS);
		} else {
			expires = now.plus(DEFAULT_DAYS, ChronoUnit.DAYS);
		}
		BlockEntry entry = new BlockEntry(key, treatment, r.getReason(), null, markedBy(), now, expires);
		try (Connection c = connection()) {
			list.put(c, entry);
			BlockEntry stored = list.get(c, key);
			SettingsManager.getSipLogger().info("Call Blocking API: " + entry.markedBy + " put " + name + " " + key
					+ (treatment != null ? " (" + treatment + ")" : "") + (expires != null ? " until " + expires : " for good"));
			announce(name, "put", stored != null ? stored : entry);
			return Response.ok(json(list, stored != null ? stored : entry)).build();
		} catch (Exception e) {
			return unavailable(e);
		}
	}

	@DELETE
	@Path(LISTS + "/{key}")
	@Operation(summary = "Remove an entry")
	@ApiResponses({ @ApiResponse(responseCode = "204", description = "Removed"),
			@ApiResponse(responseCode = "404", description = "Not on the list") })
	public Response delete(@PathParam("list") String name, @PathParam("key") String raw) {
		BlockList list = list(name);
		String key = list.key(raw);
		if (key == null) {
			return bad("not a " + noun(list) + ": " + raw);
		}
		try (Connection c = connection()) {
			if (!list.remove(c, key)) {
				return Response.status(404).build();
			}
			String by = markedBy();
			SettingsManager.getSipLogger().info("Call Blocking API: " + by + " removed " + name + " " + key);
			announce(name, "removed", new BlockEntry(key, null, null, null, by, Instant.now(), null));
			return Response.noContent().build();
		} catch (Exception e) {
			return unavailable(e);
		}
	}

	@GET
	@Path("check")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "Why a call would be blocked: every list entry and feed indicator that matches a caller number,"
			+ " source address, dialed number or User-Agent, and which list wins")
	public Response check(@QueryParam("number") String number, @QueryParam("address") String address,
			@QueryParam("dialed") String dialed, @QueryParam("userAgent") String userAgent) {
		Map<String, Object> out = new LinkedHashMap<>();
		BlockList numbers = new BlockList(BlockList.Kind.NUMBER);
		BlockList sources = new BlockList(BlockList.Kind.SOURCE);
		BlockList allowed = new BlockList(BlockList.Kind.ALLOW);
		String tn = (number != null) ? numbers.key(number) : null;
		String ip = (address != null) ? sources.key(address) : null;
		if (number != null && tn == null) return bad("not a number: " + number);
		if (address != null && ip == null) return bad("not an address: " + address);

		// The site's own lists, in the lookup's order: allowed, then the
		// number's block, then the source's (see block-list.sql).
		Instant now = Instant.now();
		try (Connection c = connection()) {
			BlockEntry allow = (tn != null) ? allowed.get(c, tn) : null;
			BlockEntry blockedNumber = (tn != null) ? numbers.get(c, tn) : null;
			BlockEntry blockedSource = (ip != null) ? sources.get(c, ip) : null;
			String wins = null;
			if (allow != null && allow.inForce(now)) {
				wins = "allowed";
			} else if (blockedNumber != null && blockedNumber.inForce(now)) {
				wins = "numbers";
			} else if (blockedSource != null && blockedSource.inForce(now)) {
				wins = "sources";
			}
			out.put("lists", wins);
			if (allow != null) out.put("allowed", json(allowed, allow));
			if (blockedNumber != null) out.put("numbers", json(numbers, blockedNumber));
			if (blockedSource != null) out.put("sources", json(sources, blockedSource));
		} catch (Exception e) {
			SettingsManager.getSipLogger().warning("Call Blocking API: block list unavailable: " + e);
			out.put("lists", "unavailable");
		}

		// The feeds this engine has loaded, each indicator kind on its own.
		List<Map<String, Object>> feed = new ArrayList<>();
		for (FeedConnector f : feedConnectors()) {
			FeedIndex index = f.feeds().index();
			for (FeedMatch m : new FeedMatch[] { index.address(address), index.caller(number), index.dialed(dialed),
					index.userAgent(userAgent) }) {
				if (m != null) feed.add(json(m));
			}
		}
		out.put("feed", feed);
		return Response.ok(out).build();
	}

	@GET
	@Path("feeds")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(summary = "The indicator packs this engine has loaded or refused, with calls matched since start")
	public Response feeds() {
		List<Map<String, Object>> out = new ArrayList<>();
		for (FeedConnector f : feedConnectors()) {
			for (Feeds.Status st : f.feeds().status()) {
				Map<String, Object> m = new LinkedHashMap<>();
				m.put("connector", f.getId());
				m.put("file", st.file);
				if (st.pack != null) {
					m.put("pack", st.pack.name);
					m.put("version", st.pack.version);
					m.put("issued", st.pack.issued != null ? st.pack.issued.toString() : null);
					m.put("expires", st.pack.expires != null ? st.pack.expires.toString() : null);
					m.put("entries", st.pack.entries.size());
					m.put("signedBy", st.pack.signedBy);
				}
				m.put("inUse", st.error == null);
				if (st.error != null) m.put("error", st.error);
				m.put("hits", st.hits);
				out.add(m);
			}
		}
		return Response.ok(out).build();
	}

	/// The feed steps in the running configuration's pipeline.
	private static List<FeedConnector> feedConnectors() {
		List<FeedConnector> out = new ArrayList<>();
		IRouterConfig config = (IRouterServlet.settings != null) ? IRouterServlet.settings.getCurrent() : null;
		if (config != null && config.getPipeline() != null) {
			for (Connector c : config.getPipeline()) {
				if (c instanceof FeedConnector) out.add((FeedConnector) c);
			}
		}
		return out;
	}

	private static Map<String, Object> json(FeedMatch m) {
		Map<String, Object> j = new LinkedHashMap<>();
		j.put("pack", m.pack);
		j.put("version", m.version);
		j.put("kind", m.entry.kind.name());
		j.put("value", m.entry.value);
		j.put("category", m.entry.category);
		j.put("confidence", m.entry.confidence);
		j.put("expires", m.entry.expires != null ? m.entry.expires.toString() : null);
		if (m.entry.note != null) j.put("note", m.entry.note);
		return j;
	}

	/// The list a path names; the path's pattern admits only these three.
	private static BlockList list(String name) {
		switch (name) {
		case "sources":
			return new BlockList(BlockList.Kind.SOURCE);
		case "allowed":
			return new BlockList(BlockList.Kind.ALLOW);
		default:
			return new BlockList(BlockList.Kind.NUMBER);
		}
	}

	private Connection connection() throws Exception {
		IRouterConfig config = (IRouterServlet.settings != null) ? IRouterServlet.settings.getCurrent() : null;
		String name = (config instanceof CallBlockingConfig)
				? ((CallBlockingConfig) config).getBlockListDataSource() : null;
		if (name == null || name.isBlank()) {
			name = new CallBlockingConfig().getBlockListDataSource();
		}
		return ((DataSource) new InitialContext().lookup(name)).getConnection();
	}

	private String markedBy() {
		String user = (security != null && security.getUserPrincipal() != null)
				? security.getUserPrincipal().getName() : "unknown";
		return "api:" + user;
	}

	/// One [#CHANGED] event, best effort: a bus that is down does not undo the change.
	private static void announce(String list, String action, BlockEntry e) {
		try {
			Events.publish(CHANGED, CHANGED_VERSION, e.key, data -> {
				data.put("list", list);
				data.put("key", e.key);
				data.put("action", action);
				data.put("markedBy", e.markedBy);
				if (e.treatment != null) {
					data.put("treatment", e.treatment);
				}
				if (e.reason != null) {
					data.put("reason", e.reason);
				}
				if (e.expiresAt != null && !"removed".equals(action)) {
					data.put("expiresAt", e.expiresAt.toString());
				}
			});
		} catch (Exception x) {
			SettingsManager.getSipLogger().warning("Call Blocking API: change not published: " + x);
		}
	}

	private static String noun(BlockList list) {
		return list.kind.byNumber() ? "number" : "address";
	}

	private static Map<String, Object> json(BlockList list, BlockEntry e) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put(noun(list), e.key);
		if (e.treatment != null) {
			m.put("treatment", e.treatment);
		}
		m.put("reason", e.reason);
		if (e.detail != null) {
			m.put("detail", e.detail);
		}
		m.put("markedBy", e.markedBy);
		m.put("markedAt", e.markedAt != null ? e.markedAt.toString() : null);
		m.put("expires", e.expiresAt != null ? e.expiresAt.toString() : null);
		m.put("permanent", e.expiresAt == null);
		m.put("inForce", e.inForce(Instant.now()));
		return m;
	}

	private static Response bad(String message) {
		return Response.status(400).type(MediaType.APPLICATION_JSON)
				.entity(Collections.singletonMap("error", message)).build();
	}

	/// The database could not be reached, or refused the statement. The detail
	/// goes to the log, not to the caller.
	private static Response unavailable(Exception e) {
		SettingsManager.getSipLogger().warning("Call Blocking API: block list unavailable: " + e);
		return Response.status(503).type(MediaType.APPLICATION_JSON)
				.entity(Collections.singletonMap("error", "block list unavailable")).build();
	}
}
