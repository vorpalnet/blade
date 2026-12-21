package org.vorpal.blade.applications.phone;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import org.vorpal.blade.framework.v3.security.JwtIssuer;

/// Accounts for the browser phones: an email address and a password to sign in with, a name to be
/// called at (`<handle>@<aorDomain>`), and a sign-in that lasts on the browser.
///
/// ## The sign-in cookie
///
/// `blade_phone` holds 256 random bits; the database keeps only their SHA-256
/// ([Accounts#newSession]), so a copy of the tables signs no one in. It is `HttpOnly` (no script
/// reads it), `Secure`, `SameSite=Lax`, and sent only to this resource's path. It lasts
/// `sessionDays`; Sign out ends it, and a new password ends every one the account has.
///
/// ## Requests from other sites
///
/// Every change is a POST with a JSON body, which a page on another site cannot send without the
/// browser asking this server first, and an `Origin` that names another host is refused outright.
///
/// ## What a token grants
///
/// [#token] mints the gateway token for the signed-in account's own address and nothing else: the
/// same one participant role and claims a guest gets, subject `account:<id>`. With
/// `requireVerifiedEmail` on, only once the person has opened the link mailed to them.
///
/// ## Guessing
///
/// `loginAttempts` wrong passwords in a row lock the account for `lockMinutes`, and one address
/// gets `addressLimit` tries (default [Throttle#LIMIT], 0 for no limit) at signing in, registering
/// or resetting per ten minutes. A wrong email and a wrong password get the same answer, so the
/// form does not say who has an account.
///
/// All paths are public in `web.xml`; with `accounts.enabled` off they answer that accounts are off.
@Path("/account")
public class AccountResource {

	private static final Logger log = Logger.getLogger(AccountResource.class.getName());

	static final String COOKIE = "blade_phone";
	static final String VERIFY = "VERIFY";
	static final String RESET = "RESET";
	/// A call link's purpose in the mailed-link table.
	static final String LINK = "CALL_LINK";

	/// A name to be called by: lower case letters, digits, dots, dashes and underscores.
	static final Pattern HANDLE = Pattern.compile("[a-z0-9][a-z0-9._-]{1,31}");
	/// Enough of an email address to mail it: something, an at sign, a domain with a dot.
	static final Pattern EMAIL = Pattern.compile("[^\\s@]{1,64}@[^\\s@]{1,190}\\.[^\\s@]{2,}");

	@Context
	private HttpServletRequest http;

	/// Who is signed in on this browser, and what the page needs before anyone is.
	@GET
	@Produces(MediaType.APPLICATION_JSON)
	public Response me() {
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("accounts", cfg.isEnabled());
		body.put("guests", settings.takesGuests());
		body.put("domain", settings.getAorDomain());
		body.put("gateway", settings.getGateway());
		body.put("stunServer", settings.getStunServer());
		body.put("vapidPublicKey", settings.getVapidPublicKey());
		body.put("requireVerifiedEmail", cfg.isRequireVerifiedEmail());
		body.put("mail", cfg.canMail());
		if (cfg.isEnabled()) {
			try {
				Accounts.Account a = store(cfg).bySession(cookie());
				if (a != null) {
					body.put("account", view(a, settings));
				}
			} catch (Exception e) {
				log.log(Level.WARNING, "accounts: could not read the sign-in", e);
				return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
			}
		}
		return Response.ok(body).header("Cache-Control", "no-store").build();
	}

	/// `{email, password, handle, displayName}`: a new account, signed in on this browser.
	@POST
	@Path("register")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response register(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		// An account that must confirm its address, on a server that cannot mail the link, could never
		// be used: refuse it rather than make it.
		if (cfg.isRequireVerifiedEmail() && !cfg.canMail()) {
			log.warning("accounts: sign-up refused: requireVerifiedEmail is on but no smtpHost is set");
			return error(Response.Status.SERVICE_UNAVAILABLE, "Sign-up is closed: this server cannot send the confirmation mail.");
		}
		String email = field(req, "email").toLowerCase();
		String handle = field(req, "handle").toLowerCase();
		String displayName = field(req, "displayName");
		String password = req == null ? null : req.get("password");
		if (!EMAIL.matcher(email).matches()) {
			return error(Response.Status.BAD_REQUEST, "That does not look like an email address.");
		}
		if (!cfg.getEmailDomains().isEmpty()
				&& cfg.getEmailDomains().stream().noneMatch((d) -> email.endsWith("@" + d.trim().toLowerCase()))) {
			return error(Response.Status.FORBIDDEN, "Accounts here are for " + String.join(", ", cfg.getEmailDomains()) + " addresses.");
		}
		if (!HANDLE.matcher(handle).matches()) {
			return error(Response.Status.BAD_REQUEST,
					"A name is 2 to 32 lower-case letters, digits, dots, dashes or underscores.");
		}
		if (reserved(cfg, handle)) {
			return error(Response.Status.CONFLICT, "The name " + handle + " is reserved. Pick another.");
		}
		String weak = Passwords.weakness(password);
		if (weak != null) {
			return error(Response.Status.BAD_REQUEST, weak);
		}
		if (displayName.length() > 64) {
			displayName = displayName.substring(0, 64);
		}
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.create(email, handle, displayName.isEmpty() ? handle : displayName,
					Passwords.hashes(handle, digestRealm(settings), password));
			log.info("accounts: " + handle + " registered");
			mailVerification(cfg, store, a);
			return signedIn(settings, store, a);
		} catch (Accounts.Taken t) {
			return error(Response.Status.CONFLICT, "email".equals(t.what)
					? "That email address already has an account. Sign in, or reset the password."
					: "The name " + handle + " is taken. Pick another.");
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not register " + handle, e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// `{email, password}`: sign in on this browser.
	@POST
	@Path("login")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response login(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		String email = field(req, "email").toLowerCase();
		String password = req == null ? null : req.get("password");
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.byEmail(email);
			if (a == null || !a.active()) {
				Passwords.matches(password == null ? "" : password, DUMMY); // the same time as a real check
				return error(Response.Status.UNAUTHORIZED, "That email and password do not match an account.");
			}
			if (a.locked()) {
				return error(Response.Status.TOO_MANY_REQUESTS,
						"Too many wrong passwords. Try again in a few minutes, or reset the password.");
			}
			if (!Passwords.matches(password, a.passwordHash)) {
				store.failed(a, Math.max(1, cfg.getLoginAttempts()), Math.max(1, cfg.getLockMinutes()));
				log.info("accounts: wrong password for " + a.handle);
				return error(Response.Status.UNAUTHORIZED, "That email and password do not match an account.");
			}
			store.succeeded(a);
			// The password is in hand only here: renew a hash made with less work, and give an account
			// made before SIP digest its HA1s so its devices can register.
			if (Passwords.stale(a.passwordHash) || a.sipHa1Md5 == null) {
				store.setPassword(a.id, Passwords.hashes(a.handle, digestRealm(settings), password));
			}
			return signedIn(settings, store, a);
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not sign in", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// Sign out on this browser; `{"everywhere": true}` on every browser.
	@POST
	@Path("logout")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response logout(Map<String, Object> req) {
		Response refused = guard(false);
		if (refused != null) {
			return refused;
		}
		AccountSettings cfg = PhoneStartupListener.current().getAccounts();
		try {
			Accounts store = store(cfg);
			String token = cookie();
			if (req != null && Boolean.TRUE.equals(req.get("everywhere"))) {
				Accounts.Account a = store.bySession(token);
				if (a != null) {
					store.endSessions(a.id);
				}
			} else {
				store.endSession(token);
			}
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not end a sign-in", e);
		}
		return Response.ok(Map.of("signedIn", false)).header("Set-Cookie", cookieHeader("", 0))
				.header("Cache-Control", "no-store").build();
	}

	/// The gateway token for the signed-in account's own address.
	@POST
	@Path("token")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response token(Map<String, String> ignored) {
		Response refused = guard(false);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		Accounts.Account a;
		try {
			a = store(cfg).bySession(cookie());
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not read the sign-in", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
		if (a == null) {
			return error(Response.Status.UNAUTHORIZED, "Sign in first.");
		}
		if (cfg.isRequireVerifiedEmail() && a.verified == null) {
			return error(Response.Status.FORBIDDEN, "Open the link we mailed to " + a.email + " first.");
		}
		return mint(settings, "account:" + a.id, a.handle);
	}

	/// A call link: whoever opens it calls the signed-in account, with no account or name of their
	/// own. Sent by text message, so the page opens and the call starts at one tap.
	///
	/// The link's secret is stored as a one-time link is ([#LINK] in the mailed-link table, digest
	/// only), but it is not used up: it works until `linkHours` pass, as often as it is tapped. The
	/// caller it makes is the guest [#linkHandle] names, which the answer carries so the sender's
	/// page knows the call when it rings and answers it.
	@POST
	@Path("link")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response link(Map<String, String> ignored) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		AccountSettings cfg = settings.getAccounts();
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			if (cfg.isRequireVerifiedEmail() && a.verified == null) {
				return error(Response.Status.FORBIDDEN, "Open the link we mailed to " + a.email + " first.");
			}
			int hours = Math.max(1, cfg.getLinkHours());
			String token = store.newEmailToken(a.id, LINK, hours * 60);
			String handle = linkHandle(token, null);
			Map<String, Object> body = new LinkedHashMap<>();
			// The link page (LinkPage), which titles the link for messaging apps, then opens the phone.
			body.put("url", origin() + "/blade/phone/api/v1/c/" + token);
			body.put("caller", handle + "@" + settings.getAorDomain());
			body.put("expires", System.currentTimeMillis() + hours * 3_600_000L);
			log.info("accounts: " + a.handle + " made a call link for " + hours + " h, caller " + handle);
			return Response.ok(body).header("Cache-Control", "no-store").build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not make a call link", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// Whether `caller` (`<name>.<hex>`, with or without the domain) comes from a call link the
	/// signed-in account made and is still in date: `{"mine": true|false}`. The page that sent a
	/// link remembers it; the account's other phones ask here when such a caller rings, so they
	/// answer it too.
	@GET
	@Path("link/{caller}")
	@Produces(MediaType.APPLICATION_JSON)
	public Response linkMine(@PathParam("caller") String caller) {
		AccountSettings cfg = PhoneStartupListener.current().getAccounts();
		if (!cfg.isEnabled()) {
			return error(Response.Status.FORBIDDEN, "Accounts are off: accounts.enabled is not set in blade-phone.json.");
		}
		String user = (caller == null) ? "" : caller.split("@", 2)[0].toLowerCase();
		java.util.regex.Matcher shape = LINK_CALLER.matcher(user);
		if (!shape.matches()) {
			return Response.ok(Map.of("mine", false)).header("Cache-Control", "no-store").build();
		}
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			boolean mine = store.hasLink(a.id, LINK, shape.group(1));
			return Response.ok(Map.of("mine", mine)).header("Cache-Control", "no-store").build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not look up a call link", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// `{photo}`: the signed-in person's face, a JPEG or PNG as base64 (a `data:` URL is fine). The
	/// page takes it at sign-up, or before the first call link, and the link's card shows it
	/// ([LinkPage#draw]). It is stored as [#photo(byte[])] redraws it: a centred square, 256 px, so
	/// what the camera wrote into the file (place, time, device) is not kept.
	@POST
	@Path("photo")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response setPhoto(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		String b64 = field(req, "photo");
		b64 = b64.substring(b64.indexOf(',') + 1); // a data: URL's header, when there is one
		byte[] jpeg;
		try {
			byte[] raw = Base64.getMimeDecoder().decode(b64);
			jpeg = (raw.length > PHOTO_BYTES) ? null : photo(raw);
		} catch (IllegalArgumentException | IOException e) {
			jpeg = null;
		}
		if (jpeg == null) {
			return error(Response.Status.BAD_REQUEST, "That is not a picture this server can read. Try another.");
		}
		try {
			Accounts store = store(settings.getAccounts());
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			store.setPhoto(a.id, jpeg);
			a.hasPhoto = true;
			log.info("accounts: " + a.handle + " set a photo, " + jpeg.length + " bytes");
			return Response.ok(Map.of("account", view(a, settings))).header("Cache-Control", "no-store").build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not save a photo", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// The signed-in person's own photo, for the page's Account panel. 404 when there is none.
	@GET
	@Path("photo")
	@Produces("image/jpeg")
	public Response photo() {
		Response refused = guard(false);
		if (refused != null) {
			return refused;
		}
		try {
			Accounts store = store(PhoneStartupListener.current().getAccounts());
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			byte[] jpeg = a.hasPhoto ? store.photo(a.id) : null;
			return (jpeg == null) ? Response.status(Response.Status.NOT_FOUND).build()
					: Response.ok(jpeg).header("Cache-Control", "private, no-cache").build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not read a photo", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// The most a sent picture may weigh before it is redrawn: a phone photo from the library, not
	/// only the page's own 512 px snapshot.
	private static final int PHOTO_BYTES = 12 * 1024 * 1024;

	/// A picture redrawn as it is kept: its centred square at 256 px, a JPEG. Null when it is not one
	/// ImageIO reads.
	static byte[] photo(byte[] raw) throws IOException {
		BufferedImage in = ImageIO.read(new ByteArrayInputStream(raw));
		if (in == null || in.getWidth() < 32 || in.getHeight() < 32) {
			return null;
		}
		int side = Math.min(in.getWidth(), in.getHeight());
		int x = (in.getWidth() - side) / 2, y = (in.getHeight() - side) / 2;
		BufferedImage out = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		try {
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
			g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
			g.drawImage(in, 0, 0, 256, 256, x, y, x + side, y + side, Color.WHITE, null);
		} finally {
			g.dispose();
		}
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		ImageWriter w = ImageIO.getImageWritersByFormatName("jpeg").next();
		try (ImageOutputStream ios = ImageIO.createImageOutputStream(bytes)) {
			w.setOutput(ios);
			ImageWriteParam p = w.getDefaultWriteParam();
			p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			p.setCompressionQuality(0.85f);
			w.write(null, new IIOImage(out, null, null), p);
		} finally {
			w.dispose();
		}
		return bytes.toByteArray();
	}

	/// `{token}` from the link mailed at registration: the address is the person's.
	@POST
	@Path("verify")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response verify(Map<String, String> req) {
		Response refused = guard(false);
		if (refused != null) {
			return refused;
		}
		try {
			Accounts store = store(PhoneStartupListener.current().getAccounts());
			Accounts.Account a = store.useEmailToken(field(req, "token"), VERIFY);
			if (a == null) {
				return error(Response.Status.BAD_REQUEST, "That link has expired or was used already. Sign in to send a new one.");
			}
			store.setVerified(a.id);
			log.info("accounts: " + a.handle + " verified their email");
			return Response.ok(Map.of("verified", true, "email", a.email)).build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not verify", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// Mail the signed-in person a new verification link.
	@POST
	@Path("resend")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response resend(Map<String, String> ignored) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		AccountSettings cfg = PhoneStartupListener.current().getAccounts();
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			if (a.verified != null) {
				return Response.ok(Map.of("sent", false, "verified", true)).build();
			}
			return Response.ok(Map.of("sent", mailVerification(cfg, store, a))).build();
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not resend", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// `{email}`: mail a password-reset link, if the address has an account. Answers the same
	/// either way, so the form does not say who has one.
	@POST
	@Path("forgot")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response forgot(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		AccountSettings cfg = PhoneStartupListener.current().getAccounts();
		if (!cfg.canMail()) {
			return error(Response.Status.SERVICE_UNAVAILABLE, "This server sends no mail yet, so a password cannot be reset here.");
		}
		try {
			Accounts store = store(cfg);
			Accounts.Account a = store.byEmail(field(req, "email").toLowerCase());
			if (a != null && a.active()) {
				String token = store.newEmailToken(a.id, RESET, 60);
				Mailer.send(cfg, a.email, "Reset your Vorpal Phone password",
						"Someone, probably you, asked to reset the password for " + a.email + ".\n\n"
								+ "Choose a new one here (the link works once, for an hour):\n" + link(cfg, "reset", token)
								+ "\n\nIf it was not you, ignore this mail: the password stays as it is.\n");
				log.info("accounts: reset link mailed for " + a.handle);
			}
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not mail a reset link", e);
		}
		return Response.ok(Map.of("sent", true)).build();
	}

	/// `{token, password}` from the reset link: a new password, every other sign-in ended, and this
	/// browser signed in.
	@POST
	@Path("reset")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response reset(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		String password = req == null ? null : req.get("password");
		String weak = Passwords.weakness(password);
		if (weak != null) {
			return error(Response.Status.BAD_REQUEST, weak);
		}
		try {
			Accounts store = store(settings.getAccounts());
			Accounts.Account a = store.useEmailToken(field(req, "token"), RESET);
			if (a == null) {
				return error(Response.Status.BAD_REQUEST, "That link has expired or was used already. Ask for a new one.");
			}
			store.setPassword(a.id, Passwords.hashes(a.handle, digestRealm(settings), password));
			store.endSessions(a.id);
			store.setVerified(a.id); // the link came to that mailbox, so the address is theirs
			log.info("accounts: " + a.handle + " reset their password");
			return signedIn(settings, store, store.byId(a.id));
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not reset a password", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	/// `{current, password}`: change the password while signed in; other browsers are signed out.
	@POST
	@Path("password")
	@Consumes(MediaType.APPLICATION_JSON)
	@Produces(MediaType.APPLICATION_JSON)
	public Response password(Map<String, String> req) {
		Response refused = guard(true);
		if (refused != null) {
			return refused;
		}
		PhoneSettings settings = PhoneStartupListener.current();
		String password = req == null ? null : req.get("password");
		String weak = Passwords.weakness(password);
		if (weak != null) {
			return error(Response.Status.BAD_REQUEST, weak);
		}
		try {
			Accounts store = store(settings.getAccounts());
			Accounts.Account a = store.bySession(cookie());
			if (a == null) {
				return error(Response.Status.UNAUTHORIZED, "Sign in first.");
			}
			if (!Passwords.matches(req.get("current"), a.passwordHash)) {
				return error(Response.Status.UNAUTHORIZED, "The current password is not right.");
			}
			store.setPassword(a.id, Passwords.hashes(a.handle, digestRealm(settings), password));
			store.endSessions(a.id);
			return signedIn(settings, store, a);
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not change a password", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "The account database is not answering.");
		}
	}

	// ---- shared by GuestResource ---------------------------------------------------------------

	/// Whether a name belongs to the system (reservedHandles) or, with accounts on, to an account:
	/// a guest may not take either.
	static boolean ownedOrReserved(PhoneSettings settings, String handle) {
		AccountSettings cfg = settings.getAccounts();
		if (reserved(cfg, handle)) {
			return true;
		}
		if (!cfg.isEnabled()) {
			return false;
		}
		try {
			return store(cfg).byHandle(handle) != null;
		} catch (Exception e) {
			return true; // cannot tell, so not handed out
		}
	}

	/// A gateway token for `handle`, carrying the first participant role.
	static Response mint(PhoneSettings settings, String subject, String handle) {
		return mint(settings, subject, handle, null);
	}

	/// A gateway token for `handle`; with `callee` (the gateway's `callee` claim: space-separated
	/// `user@host`, `*` for any run of name characters), the gateway lets it call or ring only those.
	static Response mint(PhoneSettings settings, String subject, String handle, String callee) {
		List<String> participant = settings.getParticipantRoles();
		if (participant.isEmpty() || participant.get(0) == null) {
			return error(Response.Status.SERVICE_UNAVAILABLE, "There is no participant role to carry: participantRoles is empty.");
		}
		JwtIssuer issuer = PhoneStartupListener.issuer;
		if (issuer == null) {
			return error(Response.Status.SERVICE_UNAVAILABLE,
					"The phone's token issuer did not start. Check the server log for the failure at deployment.");
		}
		String aor = handle + "@" + settings.getAorDomain();
		Map<String, String> claims = new LinkedHashMap<>();
		claims.put("aor", aor);
		if (callee != null) {
			claims.put("callee", callee);
		}
		try {
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("token", issuer.mint(subject, List.of(participant.get(0)), claims));
			body.put("aor", aor);
			body.put("user", handle);
			body.put("expiresIn", issuer.ttlSeconds());
			body.put("iceServers", TurnCredentials.iceServers(settings, handle));
			return Response.ok(body).header("Cache-Control", "no-store").build();
		} catch (Exception e) {
			log.log(Level.WARNING, "could not mint a token for '" + handle + "'", e);
			return error(Response.Status.SERVICE_UNAVAILABLE, "Could not mint a token: " + e.getMessage());
		}
	}

	// ---- plumbing ------------------------------------------------------------------------------

	/// A stored hash of a password no one has, so an unknown email costs the same time as a known one.
	private static final String DUMMY = Passwords.hash(Secrets.random());

	/// The SIP digest realm passwords are hashed for: `accounts.digestRealm`, else the AOR domain.
	static String digestRealm(PhoneSettings settings) {
		String realm = settings.getAccounts().getDigestRealm();
		return (realm == null || realm.isBlank()) ? settings.getAorDomain() : realm.trim();
	}

	/// Refuse when accounts are off, a change comes from another site, or (`throttled`) this
	/// address has tried too often. Null lets it through.
	private Response guard(boolean throttled) {
		if (!PhoneStartupListener.current().getAccounts().isEnabled()) {
			return error(Response.Status.FORBIDDEN, "Accounts are off: accounts.enabled is not set in blade-phone.json.");
		}
		String origin = http.getHeader("Origin");
		if (origin != null && !origin.isEmpty()) {
			String host = http.getHeader("Host");
			URI o;
			try {
				o = URI.create(origin);
			} catch (IllegalArgumentException e) {
				o = null;
			}
			String originHost = (o == null || o.getHost() == null) ? "" : o.getHost() + (o.getPort() > 0 ? ":" + o.getPort() : "");
			if (host == null || !originHost.equalsIgnoreCase(host)) {
				return error(Response.Status.FORBIDDEN, "Requests from another site are refused.");
			}
		}
		if (throttled && !Throttle.allow(clientAddress(), PhoneStartupListener.current().getAccounts().getAddressLimit())) {
			return error(Response.Status.TOO_MANY_REQUESTS, "Too many tries from here. Wait a few minutes.");
		}
		return null;
	}

	/// The browser's address: the last X-Forwarded-For hop when the request came through the
	/// front proxy on a private address, else the connection's own.
	private String clientAddress() {
		String peer = http.getRemoteAddr();
		String forwarded = http.getHeader("X-Forwarded-For");
		if (forwarded != null && !forwarded.isEmpty() && peer != null
				&& (peer.startsWith("10.") || peer.startsWith("127.") || peer.startsWith("192.168.") || peer.equals("::1"))) {
			// The last hop is the one the front proxy wrote: the address that connected to it. Hops
			// before it came from the browser, which can write anything there to dodge the limit.
			String[] hops = forwarded.split(",");
			return hops[hops.length - 1].trim();
		}
		return peer;
	}

	private String cookie() {
		javax.servlet.http.Cookie[] cookies = http.getCookies();
		if (cookies != null) {
			for (javax.servlet.http.Cookie c : cookies) {
				if (COOKIE.equals(c.getName())) {
					return c.getValue();
				}
			}
		}
		return null;
	}

	/// The cookie, by hand: the servlet and JAX-RS cookie classes here cannot say SameSite.
	private String cookieHeader(String value, long maxAgeSeconds) {
		String path = http.getContextPath() + "/api/v1/account";
		return COOKIE + "=" + value + "; Path=" + path + "; Max-Age=" + maxAgeSeconds + "; HttpOnly; Secure; SameSite=Lax";
	}

	private Response signedIn(PhoneSettings settings, Accounts store, Accounts.Account a) throws Exception {
		int days = Math.max(1, settings.getAccounts().getSessionDays());
		String device = http.getHeader("User-Agent");
		String token = store.newSession(a.id, days, device);
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("account", view(a, settings));
		return Response.ok(body).header("Set-Cookie", cookieHeader(token, days * 86400L))
				.header("Cache-Control", "no-store").build();
	}

	private static Map<String, Object> view(Accounts.Account a, PhoneSettings settings) {
		Map<String, Object> v = new LinkedHashMap<>();
		v.put("email", a.email);
		v.put("handle", a.handle);
		v.put("displayName", a.displayName);
		v.put("aor", a.handle + "@" + settings.getAorDomain());
		v.put("verified", a.verified != null);
		v.put("photo", a.hasPhoto);
		return v;
	}

	/// Mail a verification link, if this server sends mail. True when sent.
	private boolean mailVerification(AccountSettings cfg, Accounts store, Accounts.Account a) {
		if (!cfg.canMail()) {
			return false;
		}
		try {
			String token = store.newEmailToken(a.id, VERIFY, 7 * 24 * 60);
			Mailer.send(cfg, a.email, "Confirm your Vorpal Phone address",
					"Welcome to Vorpal Phone. People call you at " + a.handle + ".\n\n"
							+ "Confirm that this address is yours (the link works once, for a week):\n"
							+ link(cfg, "verify", token) + "\n\nIf you did not sign up, ignore this mail.\n");
			log.info("accounts: verification mailed to " + a.handle);
			return true;
		} catch (Exception e) {
			log.log(Level.WARNING, "accounts: could not mail " + a.handle + " a verification link", e);
			return false;
		}
	}

	private static String link(AccountSettings cfg, String what, String token) {
		String base = (cfg.getAppUrl() == null || cfg.getAppUrl().isBlank()) ? "/blade/videophone/" : cfg.getAppUrl().trim();
		return base + (base.contains("?") ? "&" : "?") + what + "=" + token;
	}

	/// The page's own origin, which the browser names on every POST, else this request's host.
	private String origin() {
		String origin = http.getHeader("Origin");
		if (origin == null || origin.isEmpty() || "null".equals(origin)) {
			origin = "https://" + http.getHeader("Host");
		}
		return origin;
	}

	/// The caller a call link makes: the name its sender gave the person (`&name=` in the link),
	/// a dot, and six hex digits of the link's digest, as `yolanda.afb1cd`; `guest` stands in for a
	/// link sent with no name. The digits name the same caller each time the link is tapped, without
	/// storing it, and tie the caller to its link ([#linkMine]). No account or chosen guest name can
	/// end that way ([#reserved]), so a call from one is a link's: the sender's page answers it on
	/// that shape. The name rides in the link, so its holder could change it; the token still
	/// reaches only the sender, who sees the digits. Each person who opens the link calls as that
	/// name with `--` and four hex digits of their own before the dot ([GuestResource#link]), so the
	/// people on one link are told apart.
	static String linkHandle(String token, String name) {
		return linkName(name) + "." + Secrets.digest(token).substring(0, 6);
	}

	/// A link's name as an address: lower case, accents dropped, anything else between letters and
	/// digits a single `-`, at most 24 characters so the handle stays within 32.
	static String linkName(String name) {
		String plain = java.text.Normalizer.normalize(name == null ? "" : name, java.text.Normalizer.Form.NFD)
				.replaceAll("\\p{M}", "").toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
		if (plain.length() > 24) {
			plain = plain.substring(0, 24).replaceAll("-+$", "");
		}
		return plain.isEmpty() ? "guest" : plain;
	}

	/// A call link's caller: any name, a dot and six hex digits ([#linkHandle]).
	static final Pattern LINK_CALLER = Pattern.compile("[a-z0-9-]+\\.([0-9a-f]{6})");

	static boolean reserved(AccountSettings cfg, String handle) {
		if (handle.startsWith("guest.") || LINK_CALLER.matcher(handle.toLowerCase()).matches()) {
			return true; // call links' callers (linkHandle), whatever reservedHandles says
		}
		for (String pattern : cfg.getReservedHandles()) {
			try {
				if (Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(handle).matches()) {
					return true;
				}
			} catch (RuntimeException e) {
				log.warning("accounts: reservedHandles entry '" + pattern + "' is not a regular expression");
			}
		}
		return false;
	}

	private static Accounts store(AccountSettings cfg) throws Exception {
		return new Accounts(cfg.getDataSource());
	}

	private static String field(Map<String, String> req, String name) {
		String v = (req == null) ? null : req.get(name);
		return (v == null) ? "" : v.trim();
	}

	private static Response error(Response.Status status, String message) {
		Map<String, String> body = new LinkedHashMap<>();
		body.put("error", message);
		return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").build();
	}
}
