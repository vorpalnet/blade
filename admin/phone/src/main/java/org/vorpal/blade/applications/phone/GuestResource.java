package org.vorpal.blade.applications.phone;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v3.security.JwtAuthException;
import org.vorpal.blade.framework.v3.security.JwtIssuer;

/// Gateway tokens for people with no account: a guest picks a name and gets a token for
/// `<name>@<aorDomain>`. Both paths are public in `web.xml`; unless [PhoneSettings#takesGuests]
/// (guests allowed and accounts off) they answer that guests are off and mint nothing. A call link
/// ([#link]) is the exception: it carries its own permission, a token that reaches only the
/// person who sent it and the private rooms a call moves into.
///
/// What a guest token grants is what [TokenResource] grants a participant: one address, and the
/// first of the deployment's participant roles, which the gateway must admit (its `browserRoles`).
/// The token's subject is `guest:<name>`, so the gateway's log tells a guest from an account.
///
/// Nothing checks who a guest is: while guests are on, anyone may take any free name. A name that
/// belongs to an account ([AccountResource]) or is reserved is refused. Turn guests off when the
/// testing is done.
@Path("/guest")
public class GuestResource {

	private static final Logger log = Logger.getLogger(GuestResource.class.getName());

	/// A name a guest may take: lower case letters, digits, dots, dashes and underscores, starting
	/// with a letter or digit; the address's user part as it is.
	private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,31}");

	/// Whether guests are on, and where the page connects: read before anyone has a token.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response info() {
		PhoneSettings settings = PhoneStartupListener.current();
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("guests", settings.takesGuests());
		body.put("domain", settings.getAorDomain());
		body.put("gateway", settings.getGateway());
		body.put("stunServer", settings.getStunServer());
		body.put("vapidPublicKey", settings.getVapidPublicKey());
		return Response.ok(body).header("Cache-Control", "no-store").build();
	}

	/// Mint a token for a guest: `{"name": "..."}`.
	@POST
	@Path("token")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response token(Map<String, String> request) {
		PhoneSettings settings = PhoneStartupListener.current();
		if (!settings.takesGuests()) {
			return error(Response.Status.FORBIDDEN, settings.isAllowGuests() ? "Guests are off while accounts are on: sign up, or open a call link." : "Guests are off: allowGuests is not set in blade-phone.json.");
		}
		String name = (request == null || request.get("name") == null) ? "" : request.get("name").trim().toLowerCase();
		if (!NAME.matcher(name).matches()) {
			return error(Response.Status.BAD_REQUEST,
					"A name is up to 32 lower-case letters, digits, dots, dashes or underscores.");
		}
		if (AccountResource.ownedOrReserved(settings, name)) {
			return error(Response.Status.CONFLICT, "The name " + name + " belongs to an account or is reserved. Pick another.");
		}
		List<String> participant = settings.getParticipantRoles();
		if (participant.isEmpty() || participant.get(0) == null) {
			return error(Response.Status.SERVICE_UNAVAILABLE,
					"Guests need a participant role to carry, and participantRoles is empty.");
		}
		JwtIssuer issuer = PhoneStartupListener.issuer;
		if (issuer == null) {
			return error(Response.Status.SERVICE_UNAVAILABLE,
					"The phone's token issuer did not start. Check the server log for the failure at deployment.");
		}
		String aor = name + "@" + settings.getAorDomain();
		Map<String, String> claims = new LinkedHashMap<>();
		claims.put("aor", aor);
		try {
			String token = issuer.mint("guest:" + name, List.of(participant.get(0)), claims);
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("token", token);
			body.put("aor", aor);
			body.put("user", name);
			body.put("expiresIn", issuer.ttlSeconds());
			body.put("iceServers", TurnCredentials.iceServers(settings, name));
			return Response.ok(body).header("Cache-Control", "no-store").build();
		} catch (JwtAuthException e) {
			log.log(Level.WARNING, "could not mint a guest token for '" + name + "'", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "Could not mint a token: " + e.getMessage());
		}
	}

	/// Open a call link: `{"token": "...", "name": "..."}` from the link's `call=` and `name=`. A gateway token for the
	/// link's guest ([AccountResource#linkHandle]), who that guest is calling (the account that made
	/// the link), and the link's conference room ([#linkRoom]). Works with guests off, because the link is the permission; with accounts off
	/// there are no links.
	@POST
	@Path("link")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	@SuppressWarnings("unchecked")
	public Response link(Map<String, String> request) {
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		if (!cfg.isEnabled()) {
			return error(Response.Status.FORBIDDEN, "This phone service has no accounts, so no call links.");
		}
		String token = (request == null || request.get("token") == null) ? "" : request.get("token").trim();
		Accounts.Account owner;
		try {
			owner = new Accounts(cfg.getDataSource()).linkOwner(token, AccountResource.LINK);
		} catch (Exception e) {
			log.log(Level.WARNING, "call link: could not read the link", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
		if (owner == null) {
			return error(Response.Status.NOT_FOUND, "This link has expired. Ask for a new one.");
		}
		// Everyone who opens the link is someone else in its conference, though the link carries one
		// name: `--` and four hex digits tell them apart (`rosa--3f2a.afb1cd`). A typed name never
		// holds `--` (linkName), so the page can drop it again for the name it shows. The digits come
		// from the browser's own id when the page sends one: every tab of one browser is then the
		// same address, so the room takes a second tab as the same person coming back and hangs up
		// the tab left behind. Without one (a private window keeps nothing), each opening is new.
		String browser = (request == null) ? null : request.get("browser");
		String who = (browser != null && browser.matches("[A-Za-z0-9-]{8,64}")) ? browser + token : Secrets.random();
		String handle = AccountResource.linkName(request.get("name")) + "--" + Secrets.digest(who).substring(0, 4)
				+ "." + Secrets.digest(token).substring(0, 6);
		// The link reaches its sender and nobody else: the gateway refuses this token any other
		// address but the rooms the call may move into.
		String domain = settings.getAorDomain();
		StringBuilder callee = new StringBuilder(owner.handle + "@" + domain);
		for (String room : cfg.getLinkRooms()) {
			if (room != null && room.trim().matches("[A-Za-z0-9._*-]+")) {
				callee.append(' ').append(room.trim().toLowerCase()).append('@').append(domain);
			}
		}
		Response minted = AccountResource.mint(settings, "link:" + owner.id, handle, callee.toString());
		if (minted.getStatus() != 200) {
			return minted;
		}
		Map<String, Object> body = (Map<String, Object>) minted.getEntity();
		body.put("callee", owner.handle + "@" + domain);
		body.put("calleeName", (owner.displayName == null || owner.displayName.isBlank()) ? owner.handle : owner.displayName);
		body.put("room", linkRoom(token));
		body.put("domain", settings.getAorDomain());
		body.put("gateway", settings.getGateway());
		body.put("stunServer", settings.getStunServer());
		log.info("call link: " + handle + " opened a link to " + owner.handle);
		return Response.ok(body).header("Cache-Control", "no-store").build();
	}

	/// The link's conference room: everyone who opens the link meets in it, and the sender's phones
	/// are rung into it. Named for the link's digest, past the six hex digits its callers carry, so
	/// it takes the token to find it; `room-call-*` is in the default `linkRooms`, so the link's
	/// token may dial it.
	static String linkRoom(String token) {
		return "room-call-" + Secrets.digest(token).substring(6, 22);
	}

	private static Response error(Response.Status status, String message) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", message);
		return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build();
	}
}
