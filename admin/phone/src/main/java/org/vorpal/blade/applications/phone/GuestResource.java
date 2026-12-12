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
/// `<name>@<aorDomain>`. Both paths are public in `web.xml`; with [PhoneSettings#isAllowGuests]
/// off they answer that guests are off and mint nothing.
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
		body.put("guests", settings.isAllowGuests());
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
		if (!settings.isAllowGuests()) {
			return error(Response.Status.FORBIDDEN, "Guests are off: allowGuests is not set in blade-phone.json.");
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

	private static Response error(Response.Status status, String message) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", message);
		return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build();
	}
}
