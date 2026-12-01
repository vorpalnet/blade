package org.vorpal.blade.framework.v3.block;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/// Command line for packs: make a signing key, sign a pack, check a pack file,
/// and fetch one over HTTPS into the folder Call Blocking reads.
///
/// ```
/// java -cp vorpal-blade-library-framework.jar org.vorpal.blade.framework.v3.block.FeedTool <command>
///
///   keygen <name>                     writes <name>.key (private, mode 600) and <name>.pub
///   sign   <pack.json> <name>         reads <name>.key and <name>.pub, prints the signed file
///   verify <file> <key.pub>...        prints the pack's name, version and entries
///   fetch  <https-url> <folder> <key.pub>...
/// ```
///
/// `fetch` is the scheduled update. Run it from cron on the admin server with
/// the folder set to `config/custom/vorpal/_templates/feeds`: the pack is
/// verified before it is written, the write replaces the file in one move, and
/// the Configurator's template push carries it to every engine. It refuses a
/// pack older than the one already in the folder, so a mirror replaying an old
/// signed release cannot roll a site back. Without an internet path, copy the
/// file into the folder by hand: the engines verify every pack again on load.
///
/// The private key never goes near a site; only `<name>.pub` is configured
/// there, as a `trustedKeys` entry of the `feed` connector.
public final class FeedTool {

	private FeedTool() {
	}

	public static void main(String[] args) throws Exception {
		try {
			run(args);
		} catch (IllegalArgumentException | IllegalStateException | java.io.IOException e) {
			System.err.println("FeedTool: " + e.getMessage());
			System.exit(1);
		}
	}

	private static void run(String[] args) throws Exception {
		String command = (args.length > 0) ? args[0] : "";
		switch (command) {
		case "keygen":
			if (args.length != 2) usage();
			keygen(args[1]);
			break;
		case "sign":
			if (args.length != 3) usage();
			String pack = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8);
			System.out.println(FeedPack.sign(pack, FeedPack.privateKey(read(args[2] + ".key")),
					FeedPack.publicKey(read(args[2] + ".pub"))));
			break;
		case "verify":
			if (args.length < 3) usage();
			FeedPack p = FeedPack.open(read(args[1]), keys(args, 2));
			System.out.println(p.name + " version " + p.version + ", issued " + p.issued + ", "
					+ (p.expires != null ? "expires " + p.expires : "no expiry") + ", " + p.entries.size()
					+ " entries, signed by " + p.signedBy);
			break;
		case "fetch":
			if (args.length < 4) usage();
			System.out.println(fetch(args[1], Paths.get(args[2]), keys(args, 3)));
			break;
		default:
			usage();
		}
	}

	private static void usage() {
		System.err.println("usage: FeedTool keygen <name> | sign <pack.json> <name> | verify <file> <key.pub>..."
				+ " | fetch <https-url> <folder> <key.pub>...");
		System.exit(2);
	}

	private static void keygen(String name) throws Exception {
		Path key = Paths.get(name + ".key");
		if (Files.exists(key)) throw new IllegalStateException(key + " exists; not replacing a signing key");
		KeyPair pair = FeedPack.newKeyPair();
		Files.createFile(key);
		try {
			Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException e) {
			// no POSIX modes here
		}
		Files.write(key, Base64.getEncoder().encode(pair.getPrivate().getEncoded()));
		String pub = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
		Files.write(Paths.get(name + ".pub"), (pub + "\n").getBytes(StandardCharsets.US_ASCII));
		System.out.println("key " + FeedPack.keyId(pair.getPublic()) + ": " + pub);
	}

	/// Downloads the pack at `url`, verifies it, and writes it to
	/// `<folder>/<pack name>.json` unless the folder holds that version or a
	/// newer one. Returns what it did.
	static String fetch(String url, Path folder, List<PublicKey> trusted) throws Exception {
		if (!url.startsWith("https://")) throw new IllegalArgumentException("not an https URL: " + url);
		HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
		c.setConnectTimeout(10_000);
		c.setReadTimeout(60_000);
		c.setRequestProperty("User-Agent", "BLADE FeedTool");
		if (c.getResponseCode() != 200) throw new IllegalStateException(url + " answered " + c.getResponseCode());
		String text;
		try (InputStream in = c.getInputStream()) {
			text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
		return install(text, folder, trusted);
	}

	/// Verifies `text` and writes it into `folder`, as [#fetch] does.
	static String install(String text, Path folder, List<PublicKey> trusted) throws Exception {
		FeedPack pack = FeedPack.open(text, trusted);
		Path target = folder.resolve(pack.name + ".json");
		if (Files.isRegularFile(target)) {
			try {
				FeedPack old = FeedPack.open(new String(Files.readAllBytes(target), StandardCharsets.UTF_8), trusted);
				if (old.version >= pack.version) {
					return pack.name + " version " + old.version + " already in place; offered " + pack.version;
				}
			} catch (IllegalArgumentException e) {
				// the file there does not verify; replace it
			}
		}
		Files.createDirectories(folder);
		Path temp = Files.createTempFile(folder, "." + pack.name, ".tmp");
		try {
			Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
			try {
				Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-r--r--"));
			} catch (UnsupportedOperationException e) {
				// no POSIX modes here
			}
			Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(temp);
		}
		return pack.name + " version " + pack.version + " installed, " + pack.entries.size() + " entries";
	}

	private static List<PublicKey> keys(String[] args, int from) throws Exception {
		List<PublicKey> keys = new ArrayList<>();
		for (int i = from; i < args.length; i++) keys.add(FeedPack.publicKey(read(args[i])));
		return keys;
	}

	private static String read(String file) throws Exception {
		return new String(Files.readAllBytes(Paths.get(file)), StandardCharsets.UTF_8);
	}
}
