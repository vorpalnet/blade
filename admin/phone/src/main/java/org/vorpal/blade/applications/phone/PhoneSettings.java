package org.vorpal.blade.applications.phone;

import java.io.Serializable;

import org.vorpal.blade.framework.v2.config.Configuration;
import org.vorpal.blade.framework.v3.configuration.SchemaAbout;
import org.vorpal.blade.framework.v3.security.JwtIssuerConfig;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/// Settings for the WebRTC Phone admin app.
///
/// `@SchemaAbout` is what puts the card on the Admin Portal deck.
///
/// The app is a browser softphone served from the admin tier, but every call it
/// places is negotiated against the `webrtc` service on the **engine** tier. Two
/// tiers, two hosts, and a WebSocket in between — which is what the settings
/// here are about. The page's own login proves who the user is to *this* server
/// and no further; [#getGateway] says where the socket goes, and [#getJwt] and
/// [#getAorDomain] decide what the user is allowed to do once it gets there.
@SchemaAbout(
		name = "Phone",
		tagline = "Browser Softphone",
		description = "Place and receive real SIP calls from the browser, against the WebRTC gateway on the engine tier. "
				+ "Dial another signed-in browser and the audio runs peer-to-peer with no media server; dial a phone number "
				+ "and the call is anchored, because a phone cannot speak ICE or DTLS. The page mints a short-lived signed "
				+ "token for the signed-in user, which is what lets the gateway trust a socket arriving from another host.")
public class PhoneSettings extends Configuration implements Serializable {
	private static final long serialVersionUID = 1L;

	private String gateway;
	private String aorDomain = "vorpal.net";
	private boolean allowChosenAddress = true;
	private String stunServer = "stun:stun.l.google.com:19302";
	private JwtIssuerConfig jwt = defaultIssuer();
	private java.util.List<String> participantRoles = new java.util.ArrayList<>();
	private boolean allowGuests = false;
	private AccountSettings accounts = new AccountSettings();
	private String turnServer;
	private String turnSecret;
	private String vapidPublicKey;

	private static JwtIssuerConfig defaultIssuer() {
		JwtIssuerConfig cfg = new JwtIssuerConfig();
		cfg.setIssuer("urn:blade:phone");
		cfg.setAudience("urn:blade:webrtc");
		return cfg;
	}

	@JsonPropertyDescription("WebSocket URL of the webrtc service on the engine tier, e.g. wss://engine1.example.com:8002/webrtc/signal. Leave blank and the page guesses from its own address, which is right for a single-box install and wrong for every clustered one.")
	public String getGateway() {
		return gateway;
	}

	public void setGateway(String gateway) {
		this.gateway = gateway;
	}

	@JsonPropertyDescription("Domain appended to the signed-in username to form the default address other people dial. A user signed in as 'alice' becomes 'alice@<this>'.")
	public String getAorDomain() {
		return aorDomain;
	}

	public void setAorDomain(String aorDomain) {
		this.aorDomain = (aorDomain == null || aorDomain.trim().isEmpty()) ? "vorpal.net" : aorDomain.trim();
	}

	@JsonPropertyDescription("Whether a signed-in user may be issued a token for an address other than their default. On (the default) because a browser-to-browser call needs two addresses and most deployments have one operator account, so demos and testing need it. Turn it off to bind each person to exactly one address. Either way the caller must be signed in and hold a BLADE role, the token still names the one address the gateway will honour, and the token's subject is always the real username — so a registration is attributable whichever address it took.")
	public boolean isAllowChosenAddress() {
		return allowChosenAddress;
	}

	public void setAllowChosenAddress(boolean allowChosenAddress) {
		this.allowChosenAddress = allowChosenAddress;
	}

	@JsonPropertyDescription("STUN (or TURN) server offered to the browser. Browsers publish <uuid>.local mDNS candidates instead of private addresses, so a reachable server here is required, not optional.")
	public String getStunServer() {
		return stunServer;
	}

	public void setStunServer(String stunServer) {
		this.stunServer = stunServer;
	}

	@JsonPropertyDescription("TURN relay offered to the browser beside the STUN server, e.g. turn:203.0.113.10:3478?transport=udp. Two browsers on networks that will not let them reach each other directly (most cellular networks) need it. Blank offers none.")
	public String getTurnServer() {
		return turnServer;
	}

	public void setTurnServer(String turnServer) {
		this.turnServer = (turnServer == null || turnServer.trim().isEmpty()) ? null : turnServer.trim();
	}

	@JsonPropertyDescription("The secret shared with the TURN relay (coturn's static-auth-secret, with use-auth-secret). Each token comes with a TURN credential signed with it that expires in 12 hours; the relay keeps no user list.")
	public String getTurnSecret() {
		return turnSecret;
	}

	public void setTurnSecret(String turnSecret) {
		this.turnSecret = (turnSecret == null || turnSecret.trim().isEmpty()) ? null : turnSecret.trim();
	}

	@JsonPropertyDescription("The registrar's Web Push (VAPID) public key, base64url: the same value as vapidPublicKey in proxy-registrar.json. A browser subscribes to call alerts with it. Blank offers none.")
	public String getVapidPublicKey() {
		return vapidPublicKey;
	}

	public void setVapidPublicKey(String vapidPublicKey) {
		this.vapidPublicKey = (vapidPublicKey == null || vapidPublicKey.trim().isEmpty()) ? null : vapidPublicKey.trim();
	}

	@JsonPropertyDescription("Roles or directory groups, beyond the four admin roles, whose members may be issued a token: a meeting participant who is not an administrator, such as 'Participant'. A holder gets their own address only. List the same names in the webrtc service's browserRoles, or the gateway refuses them.")
	public java.util.List<String> getParticipantRoles() {
		return participantRoles;
	}

	public void setParticipantRoles(java.util.List<String> participantRoles) {
		this.participantRoles = (participantRoles == null) ? new java.util.ArrayList<>() : participantRoles;
	}

	@JsonPropertyDescription("Lets people with no account use the browser phones: anyone who reaches the page may pick a name and be issued a token for <name>@<aorDomain>, carrying the first participant role, that may call or add anyone. Off by default, and ignored while accounts are on: then the only way in without an account is a call link, whose token reaches only the person who sent it.")
	public boolean isAllowGuests() {
		return allowGuests;
	}

	public void setAllowGuests(boolean allowGuests) {
		this.allowGuests = allowGuests;
	}

	/// Whether a person may pick a name and get a token with no account: [#isAllowGuests], and only
	/// while accounts are off. With accounts on, a name-only guest would be the one way to call or add
	/// anyone without a confirmed address, so the only token without an account is a call link's.
	@com.fasterxml.jackson.annotation.JsonIgnore
	public boolean takesGuests() {
		return allowGuests && (accounts == null || !accounts.isEnabled());
	}

	@JsonPropertyDescription("Accounts for the browser phones: an email address and a password, a name to be called at, and a sign-in that lasts on the browser.")
	public AccountSettings getAccounts() {
		return accounts;
	}

	public void setAccounts(AccountSettings accounts) {
		this.accounts = (accounts == null) ? new AccountSettings() : accounts;
	}

	@JsonPropertyDescription("How this app mints the short-lived token a browser presents to the gateway. The issuer and audience values must match the corresponding settings on the webrtc service, or the gateway will reject every browser.")
	public JwtIssuerConfig getJwt() {
		return jwt;
	}

	public void setJwt(JwtIssuerConfig jwt) {
		this.jwt = (jwt == null) ? defaultIssuer() : jwt;
	}
}
