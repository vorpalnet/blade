package org.vorpal.blade.services.gateway;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonSetter;

/// `type: "register-digest"` — keep the trunk alive with an outbound SIP REGISTER and
/// HTTP‑digest authentication on the 401/407 challenge (most credentialed
/// SIP trunks). Refreshed by a SIP servlet timer before {@link #getExpires()} lapses.
///
/// The credentials are [DigestStyle]'s, which also answer outbound challenges; a trunk that
/// must not register is a `digest` trunk. A `register` flag here once said that, and is
/// refused now ([#setRegister]) so that an old file cannot start registering unnoticed.
@JsonPropertyOrder({ "type", "userId", "authName", "password", "expires", "contact", "allow", "userAgent" })
public class RegisterDigestStyle extends DigestStyle {
	private static final long serialVersionUID = 1L;

	private int expires = 300;
	private String contact;
	private String allow = "INVITE, ACK, CANCEL, BYE, OPTIONS, INFO, REFER, NOTIFY, MESSAGE, SUBSCRIBE";
	private String userAgent = "BLADE Gateway";

	@Override
	public TrunkRegistrar newRegistrar(VirtualGateway gateway) {
		return new RegisterCallflow(gateway, this);
	}

	/// The retired `register` flag, read so it is not ignored: the settings mapper skips
	/// unknown properties, and a skipped `false` would register a trunk meant to stay quiet,
	/// so each inbound call would arrive once per binding again. `true` was the default and
	/// changes nothing.
	@JsonSetter("register")
	void setRegister(boolean register) {
		if (!register) {
			throw new IllegalArgumentException("\"register\": false is retired; give this trunk \"type\": \"digest\" instead");
		}
	}

	@JsonPropertyDescription("Registration lifetime in seconds; the gateway re‑REGISTERs shortly before this lapses.")
	public int getExpires() {
		return expires;
	}

	public void setExpires(int expires) {
		this.expires = expires;
	}

	@JsonPropertyDescription("Optional: the Contact URI the REGISTER binds, where the carrier sends this trunk's "
			+ "inbound calls, e.g. sip:12345678@203.0.113.10:5060;transport=tcp. Use the engine's public address when "
			+ "it sits behind NAT. Unset sends the container's own Contact, which carries its listen address and a "
			+ "placeholder user.")
	public String getContact() {
		return contact;
	}

	public void setContact(String contact) {
		this.contact = contact;
	}

	@JsonPropertyDescription("Value of the Allow header advertised in the REGISTER.")
	public String getAllow() {
		return allow;
	}

	public void setAllow(String allow) {
		this.allow = allow;
	}

	@JsonPropertyDescription("Value of the User-Agent header advertised in the REGISTER.")
	public String getUserAgent() {
		return userAgent;
	}

	public void setUserAgent(String userAgent) {
		this.userAgent = userAgent;
	}
}
