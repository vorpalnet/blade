package org.vorpal.blade.applications.phone;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.imageio.ImageIO;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MultivaluedMap;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.UriInfo;

/// The page a call link names, `c/{token}`: what a messaging app shows of the link, then the phone.
///
/// Messages (and WhatsApp, Slack, Android's RCS) fetch a link once, on the sender's phone, with no
/// cookies and no script, and send the card they make to the recipient. So the card can say only
/// what this server writes into the HTML for that URL: the title (`Conference with Jeff`), and a
/// picture drawn for the link's choices and the sender's face ([#draw]). A person's browser runs the page's one line of script
/// and lands on the Vorpal Phone page with the link's `call=` and choices, as the link used to name it
/// directly.
///
/// The choices are read from the query as the phone page reads them (`cam`, `rec`, `cc`, `alice`);
/// they only label the card here. An expired or unknown token gets the plain Vorpal Phone card and
/// the same hop: the phone page says the link has expired.
@Path("c")
public class LinkPage {

	private static final Logger log = Logger.getLogger(LinkPage.class.getName());

	/// Vorpal's dark purple (brand-600), flat: Messages tints the bubble from the picture, so the
	/// card stays purple.
	private static final Color PURPLE = new Color(0x602671);
	private static final int W = 1200, H = 400;

	@Context
	private HttpServletRequest http;

	@Context
	private UriInfo uri;

	@GET
	@Path("{token}")
	@Produces("text/html; charset=utf-8")
	public Response page(@PathParam("token") String token) {
		String who = name(owner(token));
		MultivaluedMap<String, String> q = uri.getQueryParameters();
		String title = (who == null) ? "Vorpal Phone" : title(who);
		String query = query(q);
		String host = origin();
		String image = host + "/blade/phone/api/v1/c/" + enc(token) + "/card.png" + (query.isEmpty() ? "" : "?" + query);
		String target = appBase() + "?call=" + enc(token) + (query.isEmpty() ? "" : "&" + query);
		String description = (who == null) ? "Video calls in the browser." : "Tap to join. No app or account needed.";
		String html = "<!DOCTYPE html>\n<html lang=\"en\"><head>\n<meta charset=\"UTF-8\">\n"
				+ "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n"
				+ "<title>" + esc(title) + "</title>\n"
				+ "<meta property=\"og:title\" content=\"" + esc(title) + "\">\n"
				+ "<meta property=\"og:description\" content=\"" + esc(description) + "\">\n"
				+ "<meta property=\"og:site_name\" content=\"Vorpal Phone\">\n"
				+ "<meta property=\"og:type\" content=\"website\">\n"
				+ "<meta property=\"og:image\" content=\"" + esc(image) + "\">\n"
				+ "<meta property=\"og:image:type\" content=\"image/png\">\n"
				+ "<meta property=\"og:image:width\" content=\"" + W + "\">\n"
				+ "<meta property=\"og:image:height\" content=\"" + H + "\">\n"
				+ "<meta name=\"twitter:card\" content=\"summary_large_image\">\n"
				+ "<link rel=\"icon\" type=\"image/svg+xml\" href=\"" + esc(host) + "/blade/videophone/icons/icon.svg\">\n"
				+ "<link rel=\"apple-touch-icon\" href=\"" + esc(host) + "/blade/videophone/icons/icon-180.png\">\n"
				+ "<meta name=\"theme-color\" content=\"#111015\">\n"
				+ "</head><body style=\"background:#111015;color:#fff;font:17px -apple-system,system-ui,sans-serif;"
				+ "text-align:center;padding-top:30vh\">\n"
				+ "<a id=\"go\" style=\"color:#fff\" href=\"" + esc(target) + "\">Open " + esc(title) + "</a>\n"
				+ "<script>location.replace(document.getElementById('go').href)</script>\n"
				+ "</body></html>\n";
		return Response.ok(html).header("Cache-Control", "no-store").build();
	}

	/// The card's picture ([#draw]), on the icon's purple. Shapes and words carry the choices, never
	/// colour alone. Each link has its own token, so a photo taken later never meets a card a
	/// messaging app already holds: the day-long cache cannot show an old face on a new link.
	@GET
	@Path("{token}/card.png")
	@Produces("image/png")
	public Response card(@PathParam("token") String token) {
		Accounts.Account a = owner(token);
		List<String> extras = (a == null) ? List.of() : extras(uri.getQueryParameters());
		try {
			BufferedImage img = draw(a != null, extras, face(a));
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(img, "png", out);
			return Response.ok(out.toByteArray()).header("Cache-Control", "public, max-age=86400").build();
		} catch (Exception | Error e) {
			log.log(Level.WARNING, "call link: could not draw the card", e);
			return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
		}
	}

	/// The link's owner, or null when the link is unknown or expired.
	private static Accounts.Account owner(String token) {
		AccountSettings cfg = PhoneStartupListener.current().getAccounts();
		if (!cfg.isEnabled() || token == null || !token.matches("[A-Za-z0-9_-]{1,100}")) {
			return null;
		}
		try {
			return new Accounts(cfg.getDataSource()).linkOwner(token, AccountResource.LINK);
		} catch (Exception e) {
			log.log(Level.WARNING, "call link: could not read the link", e);
			return null;
		}
	}

	/// The owner as people see them, or null with no owner.
	private static String name(Accounts.Account a) {
		if (a == null) {
			return null;
		}
		return (a.displayName == null || a.displayName.isBlank()) ? a.handle : a.displayName.trim();
	}

	/// The owner's photo, or null when they have none: the card then draws the camera.
	private static BufferedImage face(Accounts.Account a) {
		if (a == null || !a.hasPhoto) {
			return null;
		}
		try {
			byte[] jpeg = new Accounts(PhoneStartupListener.current().getAccounts().getDataSource()).photo(a.id);
			return (jpeg == null) ? null : ImageIO.read(new ByteArrayInputStream(jpeg));
		} catch (Exception e) {
			log.log(Level.WARNING, "call link: could not read " + a.handle + "'s photo", e);
			return null;
		}
	}

	/// The card's bar: who the call is with. The choices are the picture's, not repeated here.
	static String title(String who) {
		return "Conference with " + who;
	}

	/// The link's choices in words, in the order the setup lists them.
	static List<String> extras(MultivaluedMap<String, String> q) {
		List<String> out = new ArrayList<>();
		if ("off".equals(q.getFirst("cam"))) {
			out.add("Camera off");
		}
		if (q.getFirst("rec") != null && !q.getFirst("rec").isEmpty()) {
			out.add("Recorded");
		}
		String cc = q.getFirst("cc");
		if (cc != null && !cc.isEmpty()) {
			String language = cc.matches("[a-z]{2,3}") ? Locale.forLanguageTag(cc).getDisplayLanguage(Locale.ENGLISH) : "";
			out.add(language.isEmpty() || language.equals(cc) ? "Captions" : language + " captions");
		}
		if (q.getFirst("alice") != null && !q.getFirst("alice").isEmpty()) {
			out.add("AI Assisted");
		}
		return out;
	}

	/// The query as it came, for the phone page and the picture.
	private static String query(MultivaluedMap<String, String> q) {
		StringBuilder s = new StringBuilder();
		for (var e : q.entrySet()) {
			for (String v : e.getValue()) {
				s.append(s.length() == 0 ? "" : "&").append(enc(e.getKey())).append('=').append(enc(v));
			}
		}
		return s.toString();
	}

	/// The card's picture, 3 to 1, so Messages draws a short card. It leaves the title to the
	/// card's own bar beneath it ("Conference with Jeff"): the sender's face in a circle with the
	/// icon's camera as a badge (or the camera alone, with no photo), a label for each choice, and
	/// "Vorpal Phone · tap to join".
	static BufferedImage draw(boolean live, List<String> extras, BufferedImage face) {
		BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		try {
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
			g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
			g.setColor(PURPLE);
			g.fillRect(0, 0, W, H);

			int x;
			if (face == null) {
				// The icon's camera, 200 px across, on the left.
				g.setColor(Color.WHITE);
				camera(g, 30, (H - 200) / 2.0, 200);
				x = 260;
			} else {
				// The face, 300 px across in a white ring, and the camera on a white disc at its lower right.
				int d = 300, fx = 40, fy = (H - d) / 2;
				g.setColor(Color.WHITE);
				g.fillOval(fx - 6, fy - 6, d + 12, d + 12);
				Shape clip = g.getClip();
				g.clip(new Ellipse2D.Double(fx, fy, d, d));
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
				g.drawImage(face, fx, fy, d, d, null);
				g.setClip(clip);
				int b = 104, bx = fx + d - b + 8, by = fy + d - b + 8;
				g.setColor(Color.WHITE);
				g.fillOval(bx, by, b, b);
				g.setColor(PURPLE);
				camera(g, bx + 6, by + 4, b - 12);
				g.setColor(Color.WHITE);
				x = fx + d + 50;
			}

			int right = W - 40;
			String footer = live ? "Vorpal Phone · tap to join" : "Vorpal Phone";
			if (extras.isEmpty()) {
				g.setFont(font(true, 58));
				while (g.getFontMetrics().stringWidth(footer) > right - x && g.getFont().getSize() > 30) {
					g.setFont(font(true, g.getFont().getSize() - 2));
				}
				FontMetrics fm = g.getFontMetrics();
				g.drawString(footer, x, (H + fm.getAscent() - fm.getDescent()) / 2);
				return img;
			}

			// One label per choice: an outline, a marker shape, and the word. Laid out first, to centre
			// the labels and the footer as one block.
			g.setFont(font(true, 44));
			FontMetrics fm = g.getFontMetrics();
			int ph = 74, gap = 14;
			List<int[]> at = new ArrayList<>();
			int px = x, row = 0;
			for (String e : extras) {
				int pw = 24 + 36 + fm.stringWidth(e) + 24;
				if (px + pw > right && px > x) {
					px = x;
					row++;
				}
				at.add(new int[] { px, row, pw });
				px += pw + gap;
			}
			int block = (row + 1) * ph + row * gap + 24 + 46;
			int top = (H - block) / 2;
			g.setStroke(new BasicStroke(3f));
			for (int i = 0; i < extras.size(); i++) {
				int[] p = at.get(i);
				int py = top + p[1] * (ph + gap);
				g.draw(new RoundRectangle2D.Double(p[0], py, p[2], ph, ph, ph));
				marker(g, extras.get(i), p[0] + 24, py + ph / 2);
				g.drawString(extras.get(i), p[0] + 24 + 36, py + (ph + fm.getAscent() - fm.getDescent()) / 2);
			}
			g.setFont(font(false, 46));
			g.setColor(new Color(255, 255, 255, 220));
			g.drawString(footer, x, top + block - 8);
			return img;
		} finally {
			g.dispose();
		}
	}

	/// The icon's camera (icon.svg's 512 grid), `size` px across from (`cx`, `cy`), in the current colour.
	private static void camera(Graphics2D g, double cx, double cy, double size) {
		double s = size / 512;
		g.fill(new RoundRectangle2D.Double(cx + 120 * s, cy + 176 * s, 196 * s, 160 * s, 68 * s, 68 * s));
		Path2D lens = new Path2D.Double();
		lens.moveTo(cx + 332 * s, cy + 232 * s);
		lens.lineTo(cx + 396 * s, cy + 192 * s);
		lens.quadTo(cx + 408 * s, cy + 185 * s, cx + 408 * s, cy + 199 * s);
		lens.lineTo(cx + 408 * s, cy + 313 * s);
		lens.quadTo(cx + 408 * s, cy + 327 * s, cx + 396 * s, cy + 320 * s);
		lens.lineTo(cx + 332 * s, cy + 280 * s);
		lens.closePath();
		g.fill(lens);
	}

	/// A small shape before a choice's word: a dot to record, a slashed circle for camera off, two
	/// bars for captions, a star for the AI assistant.
	private static void marker(Graphics2D g, String extra, int x, int y) {
		int r = 13;
		if (extra.equals("Recorded")) {
			g.fillOval(x, y - r, 2 * r, 2 * r);
		} else if (extra.equals("Camera off")) {
			g.drawOval(x, y - r, 2 * r, 2 * r);
			g.drawLine(x + 3, y + r - 3, x + 2 * r - 3, y - r + 3);
		} else if (extra.equals("AI Assisted")) {
			Path2D star = new Path2D.Double();
			for (int i = 0; i < 10; i++) {
				double a = Math.PI / 2 + i * Math.PI / 5, rr = (i % 2 == 0) ? 16 : 7;
				double sx = x + r + rr * Math.cos(a), sy = y - rr * Math.sin(a);
				if (i == 0) {
					star.moveTo(sx, sy);
				} else {
					star.lineTo(sx, sy);
				}
			}
			star.closePath();
			g.fill(star);
		} else {
			g.fillRect(x, y - 9, 26, 5);
			g.fillRect(x, y + 4, 17, 5);
		}
	}

	/// DejaVu Sans, carried in the WAR (`fonts/`, with its licence): a server may have no
	/// proportional font at all, and Java's logical `SansSerif` then draws in a typewriter face.
	private static final Font REGULAR = load("fonts/DejaVuSans.ttf");
	private static final Font BOLD = load("fonts/DejaVuSans-Bold.ttf");

	private static Font load(String name) {
		try (var in = LinkPage.class.getResourceAsStream(name)) {
			return Font.createFont(Font.TRUETYPE_FONT, in);
		} catch (Exception e) {
			log.log(Level.WARNING, "call link: no " + name + ", the card uses the server's own font", e);
			return new Font(Font.SANS_SERIF, Font.PLAIN, 12);
		}
	}

	private static Font font(boolean bold, int size) {
		return (bold ? BOLD : REGULAR).deriveFont((float) size);
	}

	/// This server as the browser named it: a messaging app wants absolute addresses.
	private String origin() {
		String host = http.getHeader("Host");
		return "https://" + ((host == null || host.isBlank()) ? http.getServerName() : host);
	}

	/// The phone page: `appUrl` when set, else `/blade/videophone/` on this server.
	private String appBase() {
		String app = PhoneStartupListener.current().getAccounts().getAppUrl();
		if (app != null && !app.isBlank()) {
			int query = app.trim().indexOf('?');
			return (query < 0) ? app.trim() : app.trim().substring(0, query);
		}
		return origin() + "/blade/videophone/";
	}

	private static String enc(String s) {
		return URLEncoder.encode(s, StandardCharsets.UTF_8);
	}

	private static String esc(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}
}
