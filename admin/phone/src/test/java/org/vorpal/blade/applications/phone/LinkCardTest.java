package org.vorpal.blade.applications.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.List;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

/// The account photo as it is kept, and the call link's card drawn with and without one. The cards
/// are written to `target/cards/` to look at.
class LinkCardTest {

	/// A 640 by 480 stand-in for a camera frame: a head and shoulders on a grey wall, the head
	/// centred so the kept square's centre is face.
	private static byte[] frame(String format) throws Exception {
		BufferedImage img = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
		g.setColor(new Color(0x8a8f99));
		g.fillRect(0, 0, 640, 480);
		g.setColor(new Color(0x2f3a4a));
		g.fillOval(150, 360, 340, 300);
		g.setColor(new Color(0xe0b48c));
		g.fillOval(250, 140, 140, 180);
		g.setColor(new Color(0x3b2a20));
		g.fillArc(244, 124, 152, 110, 0, 180);
		g.dispose();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(img, format, out);
		return out.toByteArray();
	}

	@Test
	void photoIsTheCentredSquareAt256() throws Exception {
		byte[] jpeg = AccountResource.photo(frame("png"));
		assertNotNull(jpeg);
		BufferedImage kept = ImageIO.read(new ByteArrayInputStream(jpeg));
		assertEquals(256, kept.getWidth());
		assertEquals(256, kept.getHeight());
		assertTrue(jpeg.length < 64 * 1024, "kept small: " + jpeg.length);
		// The disc was centred, so the square's centre is face, its corner wall.
		assertTrue(new Color(kept.getRGB(128, 128)).getRed() > 200);
		assertTrue(new Color(kept.getRGB(4, 4)).getRed() < 160);
	}

	@Test
	void notAPictureIsRefused() throws Exception {
		assertNull(AccountResource.photo("not a picture".getBytes()));
	}

	@Test
	void cardsDrawWithAndWithoutAFace() throws Exception {
		BufferedImage face = ImageIO.read(new ByteArrayInputStream(AccountResource.photo(frame("jpeg"))));
		File dir = new File("target/cards");
		dir.mkdirs();
		write(LinkPage.draw(true, List.of(), null), dir, "plain.png");
		write(LinkPage.draw(true, List.of(), face), dir, "face.png");
		write(LinkPage.draw(true, List.of("Spanish captions"), face), dir, "face-captions.png");
		write(LinkPage.draw(true, List.of("Camera off", "Recorded", "Spanish captions", "AI Assisted"), face), dir, "face-all.png");
	}

	private static void write(BufferedImage img, File dir, String name) throws Exception {
		assertEquals(1200, img.getWidth());
		assertEquals(400, img.getHeight());
		ImageIO.write(img, "png", new File(dir, name));
	}
}
