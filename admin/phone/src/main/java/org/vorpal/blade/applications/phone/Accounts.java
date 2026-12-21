package org.vorpal.blade.applications.phone;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import javax.naming.InitialContext;
import javax.sql.DataSource;

/// The account tables (`BLADE_PHONE_ACCOUNT`, `_SESSION`, `_EMAIL_TOKEN`; analytics migration 017),
/// over the data source [AccountSettings#getDataSource] names. Plain SQL every supported database
/// takes: no dialect-specific syntax, times passed in as timestamps.
final class Accounts {

	/// One account. `passwordHash` never leaves the server.
	static final class Account {
		String id;
		String email;
		String handle;
		String displayName;
		String passwordHash;
		/// The account's MD5 digest HA1, null when none was made yet (an account older than SIP digest).
		String sipHa1Md5;
		/// Whether the person has taken a photo ([#photo]); the bytes are read only when drawn.
		boolean hasPhoto;
		Timestamp verified;
		int failedLogins;
		Timestamp lockedUntil;
		String state;

		boolean locked() {
			return lockedUntil != null && lockedUntil.toInstant().isAfter(Instant.now());
		}

		boolean active() {
			return "ACTIVE".equals(state);
		}
	}

	/// A unique column (email or name) already holds the value: someone has it.
	static final class Taken extends Exception {
		private static final long serialVersionUID = 1L;
		final String what;

		Taken(String what) {
			super(what + " is taken");
			this.what = what;
		}
	}

	private static final String COLUMNS = "ID, EMAIL, HANDLE, DISPLAY_NAME, PASSWORD_HASH, VERIFIED, FAILED_LOGINS, LOCKED_UNTIL, STATE, SIP_HA1_MD5,"
			+ " CASE WHEN PHOTO IS NULL THEN 0 ELSE 1 END";

	private final DataSource ds;

	Accounts(String jndiName) throws Exception {
		this.ds = (DataSource) new InitialContext().lookup(jndiName);
	}

	// ---- accounts ------------------------------------------------------------------------------

	Account byEmail(String email) throws SQLException {
		return one("SELECT " + COLUMNS + " FROM BLADE_PHONE_ACCOUNT WHERE EMAIL = ?", email);
	}

	Account byHandle(String handle) throws SQLException {
		return one("SELECT " + COLUMNS + " FROM BLADE_PHONE_ACCOUNT WHERE HANDLE = ?", handle);
	}

	Account byId(String id) throws SQLException {
		return one("SELECT " + COLUMNS + " FROM BLADE_PHONE_ACCOUNT WHERE ID = ?", id);
	}

	/// A new account; `Taken` names the column ("email" or "name") someone already has.
	Account create(String email, String handle, String displayName, Passwords.Hashes hashes) throws SQLException, Taken {
		if (byEmail(email) != null) {
			throw new Taken("email");
		}
		if (byHandle(handle) != null) {
			throw new Taken("name");
		}
		Account a = new Account();
		a.id = UUID.randomUUID().toString();
		a.email = email;
		a.handle = handle;
		a.displayName = displayName;
		a.passwordHash = hashes.pbkdf2();
		a.sipHa1Md5 = hashes.sipHa1Md5();
		a.state = "ACTIVE";
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("INSERT INTO BLADE_PHONE_ACCOUNT (ID, EMAIL, HANDLE, DISPLAY_NAME,"
						+ " PASSWORD_HASH, SIP_HA1_MD5, SIP_HA1_SHA256, CREATED, FAILED_LOGINS, STATE) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'ACTIVE')")) {
			ps.setString(1, a.id);
			ps.setString(2, email);
			ps.setString(3, handle);
			ps.setString(4, displayName);
			ps.setString(5, hashes.pbkdf2());
			ps.setString(6, hashes.sipHa1Md5());
			ps.setString(7, hashes.sipHa1Sha256());
			ps.setTimestamp(8, now());
			ps.executeUpdate();
		} catch (java.sql.SQLIntegrityConstraintViolationException e) {
			// Two people registering the same email or name at once: the unique index decides.
			throw new Taken(byEmail(email) != null ? "email" : "name");
		}
		return a;
	}

	/// A wrong password: count it, and lock the account once `attempts` have failed in a row.
	void failed(Account a, int attempts, int lockMinutes) throws SQLException {
		int failures = a.failedLogins + 1;
		if (failures < attempts) {
			update("UPDATE BLADE_PHONE_ACCOUNT SET FAILED_LOGINS = ? WHERE ID = ?", failures, a.id);
			return;
		}
		update("UPDATE BLADE_PHONE_ACCOUNT SET FAILED_LOGINS = 0, LOCKED_UNTIL = ? WHERE ID = ?",
				Timestamp.from(Instant.now().plus(lockMinutes, ChronoUnit.MINUTES)), a.id);
	}

	/// A right password: the count starts again.
	void succeeded(Account a) throws SQLException {
		if (a.failedLogins != 0 || a.lockedUntil != null) {
			update("UPDATE BLADE_PHONE_ACCOUNT SET FAILED_LOGINS = 0, LOCKED_UNTIL = NULL WHERE ID = ?", a.id);
		}
	}

	/// A new password, every hash of it at once, so the SIP digest columns never disagree with the
	/// password the person signs in with.
	void setPassword(String accountId, Passwords.Hashes hashes) throws SQLException {
		update("UPDATE BLADE_PHONE_ACCOUNT SET PASSWORD_HASH = ?, SIP_HA1_MD5 = ?, SIP_HA1_SHA256 = ?,"
				+ " FAILED_LOGINS = 0, LOCKED_UNTIL = NULL WHERE ID = ?",
				hashes.pbkdf2(), hashes.sipHa1Md5(), hashes.sipHa1Sha256(), accountId);
	}

	void setVerified(String accountId) throws SQLException {
		update("UPDATE BLADE_PHONE_ACCOUNT SET VERIFIED = ? WHERE ID = ? AND VERIFIED IS NULL", now(), accountId);
	}

	/// The account's photo, a JPEG, or null when it has none (migration 019).
	byte[] photo(String accountId) throws SQLException {
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("SELECT PHOTO FROM BLADE_PHONE_ACCOUNT WHERE ID = ?")) {
			ps.setString(1, accountId);
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next() ? rs.getBytes(1) : null;
			}
		}
	}

	void setPhoto(String accountId, byte[] jpeg) throws SQLException {
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("UPDATE BLADE_PHONE_ACCOUNT SET PHOTO = ? WHERE ID = ?")) {
			ps.setBytes(1, jpeg);
			ps.setString(2, accountId);
			ps.executeUpdate();
		}
	}

	// ---- sessions (the browser's cookie) -------------------------------------------------------

	/// A sign-in that lasts `days`: the cookie's value, of which only the digest is stored.
	String newSession(String accountId, int days, String device) throws SQLException {
		String token = Secrets.random();
		update("INSERT INTO BLADE_PHONE_SESSION (TOKEN_HASH, ACCOUNT_ID, CREATED, EXPIRES, LAST_SEEN, DEVICE)"
				+ " VALUES (?, ?, ?, ?, ?, ?)", Secrets.digest(token), accountId, now(),
				Timestamp.from(Instant.now().plus(days, ChronoUnit.DAYS)), now(), clip(device, 200));
		return token;
	}

	/// The account a cookie signs in, or null when it is unknown, ended or expired.
	Account bySession(String token) throws SQLException {
		if (token == null || token.isEmpty()) {
			return null;
		}
		String digest = Secrets.digest(token);
		String accountId = null;
		Timestamp lastSeen = null;
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement(
						"SELECT ACCOUNT_ID, LAST_SEEN FROM BLADE_PHONE_SESSION WHERE TOKEN_HASH = ? AND EXPIRES > ?")) {
			ps.setString(1, digest);
			ps.setTimestamp(2, now());
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					accountId = rs.getString(1);
					lastSeen = rs.getTimestamp(2);
				}
			}
		}
		if (accountId == null) {
			return null;
		}
		// When this browser was last seen, to the hour: enough to list one's sign-ins later, and
		// no write on every request.
		if (lastSeen == null || lastSeen.toInstant().isBefore(Instant.now().minus(1, ChronoUnit.HOURS))) {
			update("UPDATE BLADE_PHONE_SESSION SET LAST_SEEN = ? WHERE TOKEN_HASH = ?", now(), digest);
		}
		Account a = byId(accountId);
		return (a != null && a.active()) ? a : null;
	}

	void endSession(String token) throws SQLException {
		if (token != null && !token.isEmpty()) {
			update("DELETE FROM BLADE_PHONE_SESSION WHERE TOKEN_HASH = ?", Secrets.digest(token));
		}
	}

	/// Sign out on every browser: a lost phone, or a changed password.
	void endSessions(String accountId) throws SQLException {
		update("DELETE FROM BLADE_PHONE_SESSION WHERE ACCOUNT_ID = ?", accountId);
	}

	// ---- links mailed to the person ------------------------------------------------------------

	/// A one-time link's secret for `purpose` (VERIFY or RESET), good for `minutes`.
	String newEmailToken(String accountId, String purpose, int minutes) throws SQLException {
		String token = Secrets.random();
		update("INSERT INTO BLADE_PHONE_EMAIL_TOKEN (TOKEN_HASH, ACCOUNT_ID, PURPOSE, CREATED, EXPIRES) VALUES (?, ?, ?, ?, ?)",
				Secrets.digest(token), accountId, purpose, now(), Timestamp.from(Instant.now().plus(minutes, ChronoUnit.MINUTES)));
		return token;
	}

	/// Use a link once: the account it was for, or null when it is unknown, used, expired, or for
	/// another purpose.
	Account useEmailToken(String token, String purpose) throws SQLException {
		if (token == null || token.isEmpty()) {
			return null;
		}
		String digest = Secrets.digest(token);
		String accountId = null;
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("SELECT ACCOUNT_ID FROM BLADE_PHONE_EMAIL_TOKEN"
						+ " WHERE TOKEN_HASH = ? AND PURPOSE = ? AND USED IS NULL AND EXPIRES > ?")) {
			ps.setString(1, digest);
			ps.setString(2, purpose);
			ps.setTimestamp(3, now());
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					accountId = rs.getString(1);
				}
			}
		}
		if (accountId == null) {
			return null;
		}
		// Used once: the update that marks it is also the check, so two clicks cannot both count.
		if (update("UPDATE BLADE_PHONE_EMAIL_TOKEN SET USED = ? WHERE TOKEN_HASH = ? AND USED IS NULL", now(), digest) != 1) {
			return null;
		}
		return byId(accountId);
	}

	/// The account a call link belongs to, or null when the link is unknown, expired, or its
	/// account is no longer active. Unlike [#useEmailToken] it is not used up: the person who got
	/// the link may tap it again until it expires.
	Account linkOwner(String token, String purpose) throws SQLException {
		if (token == null || token.isEmpty()) {
			return null;
		}
		String accountId = null;
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("SELECT ACCOUNT_ID FROM BLADE_PHONE_EMAIL_TOKEN"
						+ " WHERE TOKEN_HASH = ? AND PURPOSE = ? AND EXPIRES > ?")) {
			ps.setString(1, Secrets.digest(token));
			ps.setString(2, purpose);
			ps.setTimestamp(3, now());
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					accountId = rs.getString(1);
				}
			}
		}
		Account a = (accountId == null) ? null : byId(accountId);
		return (a != null && a.active()) ? a : null;
	}

	/// Whether the account has a link of `purpose`, still in date, whose digest starts with
	/// `hashPrefix`: the hex a call link's caller is named for. Six hex digits among one account's
	/// links leave a collision at about one in sixteen million per pair.
	boolean hasLink(String accountId, String purpose, String hashPrefix) throws SQLException {
		try (Connection c = ds.getConnection();
				PreparedStatement ps = c.prepareStatement("SELECT 1 FROM BLADE_PHONE_EMAIL_TOKEN"
						+ " WHERE ACCOUNT_ID = ? AND PURPOSE = ? AND EXPIRES > ? AND TOKEN_HASH LIKE ?")) {
			ps.setString(1, accountId);
			ps.setString(2, purpose);
			ps.setTimestamp(3, now());
			ps.setString(4, hashPrefix + "%");
			try (ResultSet rs = ps.executeQuery()) {
				return rs.next();
			}
		}
	}

	// ---- plumbing ------------------------------------------------------------------------------

	private Account one(String sql, String key) throws SQLException {
		try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
			ps.setString(1, key);
			try (ResultSet rs = ps.executeQuery()) {
				if (!rs.next()) {
					return null;
				}
				Account a = new Account();
				a.id = rs.getString(1);
				a.email = rs.getString(2);
				a.handle = rs.getString(3);
				a.displayName = rs.getString(4);
				a.passwordHash = rs.getString(5);
				a.verified = rs.getTimestamp(6);
				a.failedLogins = rs.getInt(7);
				a.lockedUntil = rs.getTimestamp(8);
				a.state = rs.getString(9);
				a.sipHa1Md5 = rs.getString(10);
				a.hasPhoto = rs.getInt(11) == 1;
				return a;
			}
		}
	}

	private int update(String sql, Object... values) throws SQLException {
		try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
			for (int i = 0; i < values.length; i++) {
				Object v = values[i];
				if (v == null) {
					ps.setNull(i + 1, java.sql.Types.VARCHAR); // only ever a text column here
				} else if (v instanceof Timestamp) {
					ps.setTimestamp(i + 1, (Timestamp) v);
				} else if (v instanceof Integer) {
					ps.setInt(i + 1, (Integer) v);
				} else {
					ps.setString(i + 1, v.toString());
				}
			}
			return ps.executeUpdate();
		}
	}

	private static Timestamp now() {
		return Timestamp.from(Instant.now());
	}

	private static String clip(String s, int max) {
		return (s == null || s.length() <= max) ? s : s.substring(0, max);
	}
}
