package org.vorpal.blade.applications.phone;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Accounts for the browser phones: people sign in with an email address and a password, and are
/// called at `<handle>@<aorDomain>` ([AccountResource]).
public class AccountSettings implements Serializable {
	private static final long serialVersionUID = 1L;

	private boolean enabled = false;
	private String dataSource = "jdbc/BladeAnalytics";
	private int sessionDays = 30;
	private int linkHours = 24;
	private List<String> linkRooms = new ArrayList<>(Arrays.asList("room-call-*"));
	private boolean requireVerifiedEmail = false;
	private int loginAttempts = 5;
	private int lockMinutes = 15;
	private int addressLimit = Throttle.LIMIT;
	private List<String> reservedHandles = new ArrayList<>(Arrays.asList(
			"admin.*", "root", "postmaster", "abuse", "security", "support", "help", "info", "no-?reply",
			"operator", "emergency", "911", "voicemail", "mailbox", "room.*", "meet.*", "player", "agent.*",
			"record.*", "transfer.*", "conference.*", "loadtest.*", "test-.*", "edge-.*", "bal-.*", "echo",
			"\\+?[0-9]+"));
	private List<String> emailDomains = new ArrayList<>();
	private String appUrl;
	private String smtpHost;
	private int smtpPort = 587;
	private boolean smtpStartTls = true;
	private String smtpUser;
	private String smtpPassword;
	private String mailFrom;
	private String digestRealm;

	@JsonPropertyDescription("Sign in with an email address and a password. Off by default: the phones then take only guests (allowGuests) or the container's own sign-in.")
	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	@JsonPropertyDescription("The SIP digest realm a device answers to when it registers or calls as an account (a softphone signs in with its handle and the account's password). It must equal the DigestRealmName of the security realm's DBMS Digest Identity Asserter: every password is hashed with it, so a change makes every account's SIP sign-in stale until its password is set again. Blank means aorDomain.")
	public String getDigestRealm() {
		return digestRealm;
	}

	public void setDigestRealm(String digestRealm) {
		this.digestRealm = digestRealm;
	}

	@JsonPropertyDescription("The data source holding the accounts (tables BLADE_PHONE_*, made by upgrade.sh). The analytics database by default; it must be targeted at the AdminServer.")
	public String getDataSource() {
		return dataSource;
	}

	public void setDataSource(String dataSource) {
		this.dataSource = dataSource;
	}

	@JsonPropertyDescription("How long a sign-in lasts on one browser, in days, before the person signs in again. Signing out, or changing the password, ends it sooner.")
	public int getSessionDays() {
		return sessionDays;
	}

	public void setSessionDays(int sessionDays) {
		this.sessionDays = sessionDays;
	}

	@JsonPropertyDescription("How long a call link works, in hours. Anyone holding the link can call the account that made it until then, as often as they tap it.")
	public int getLinkHours() {
		return linkHours;
	}

	public void setLinkHours(int linkHours) {
		this.linkHours = linkHours;
	}

	@JsonPropertyDescription("Rooms a call link's caller may dial besides the person who sent the link: the private rooms a call moves into when a feature (recording, captions) needs the media server. A user name on this phone's domain; * stands for any letters, digits, dots, dashes or underscores. The gateway refuses the caller every other address.")
	public List<String> getLinkRooms() {
		return linkRooms;
	}

	public void setLinkRooms(List<String> linkRooms) {
		this.linkRooms = linkRooms;
	}

	@JsonPropertyDescription("Issue no phone token until the person has opened the link mailed to them, proving the address is theirs. Needs the mail settings below: without an smtpHost, sign-up is refused, since no one could confirm.")
	public boolean isRequireVerifiedEmail() {
		return requireVerifiedEmail;
	}

	public void setRequireVerifiedEmail(boolean requireVerifiedEmail) {
		this.requireVerifiedEmail = requireVerifiedEmail;
	}

	@JsonPropertyDescription("Wrong passwords in a row before an account is locked for lockMinutes.")
	public int getLoginAttempts() {
		return loginAttempts;
	}

	public void setLoginAttempts(int loginAttempts) {
		this.loginAttempts = loginAttempts;
	}

	@JsonPropertyDescription("How long an account stays locked after loginAttempts wrong passwords, in minutes.")
	public int getLockMinutes() {
		return lockMinutes;
	}

	public void setLockMinutes(int lockMinutes) {
		this.lockMinutes = lockMinutes;
	}

	@JsonPropertyDescription("Tries at signing in, signing up, resetting a password or making a call link from one network address in ten minutes, across every account; 0 turns the limit off. Many people behind one office or VPN address share it, so a busy office reaches it; the per-account lock (loginAttempts) still stops guessing one person's password.")
	public int getAddressLimit() {
		return addressLimit;
	}

	public void setAddressLimit(int addressLimit) {
		this.addressLimit = addressLimit;
	}

	@JsonPropertyDescription("Names no one may register (regular expressions, matching the whole name): the ones the App Router sends to an application (room..., meet..., player), mail role names, and numbers. Taking one would take that application's calls.")
	public List<String> getReservedHandles() {
		return reservedHandles;
	}

	public void setReservedHandles(List<String> reservedHandles) {
		this.reservedHandles = (reservedHandles == null) ? new ArrayList<>() : reservedHandles;
	}

	@JsonPropertyDescription("Email domains that may register (vorpal.net). Empty lets any address register.")
	public List<String> getEmailDomains() {
		return emailDomains;
	}

	public void setEmailDomains(List<String> emailDomains) {
		this.emailDomains = (emailDomains == null) ? new ArrayList<>() : emailDomains;
	}

	@JsonPropertyDescription("The phone page's public address, for the links in verification and password-reset mail: https://example.com/blade/videophone/")
	public String getAppUrl() {
		return appUrl;
	}

	public void setAppUrl(String appUrl) {
		this.appUrl = appUrl;
	}

	@JsonPropertyDescription("The SMTP server that sends verification and password-reset mail. Blank sends none.")
	public String getSmtpHost() {
		return smtpHost;
	}

	public void setSmtpHost(String smtpHost) {
		this.smtpHost = smtpHost;
	}

	@JsonPropertyDescription("The SMTP server's port: 587 with STARTTLS, or 465.")
	public int getSmtpPort() {
		return smtpPort;
	}

	public void setSmtpPort(int smtpPort) {
		this.smtpPort = smtpPort;
	}

	@JsonPropertyDescription("Upgrade the SMTP connection with STARTTLS.")
	public boolean isSmtpStartTls() {
		return smtpStartTls;
	}

	public void setSmtpStartTls(boolean smtpStartTls) {
		this.smtpStartTls = smtpStartTls;
	}

	@JsonPropertyDescription("The SMTP account's user name. Blank sends without signing in.")
	public String getSmtpUser() {
		return smtpUser;
	}

	public void setSmtpUser(String smtpUser) {
		this.smtpUser = smtpUser;
	}

	@JsonPropertyDescription("The SMTP account's password. Type it as {CLEARTEXT}password; the Configurator saves it encrypted ({AES256}...) and the app decrypts it on load.")
	public String getSmtpPassword() {
		return smtpPassword;
	}

	public void setSmtpPassword(String smtpPassword) {
		this.smtpPassword = smtpPassword;
	}

	@JsonPropertyDescription("The From address on the mail: Vorpal Phone <phone@example.com>.")
	public String getMailFrom() {
		return mailFrom;
	}

	public void setMailFrom(String mailFrom) {
		this.mailFrom = mailFrom;
	}

	/// Whether mail can be sent: a server and a From address.
	boolean canMail() {
		return smtpHost != null && !smtpHost.isBlank() && mailFrom != null && !mailFrom.isBlank();
	}
}
