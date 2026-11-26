package org.vorpal.blade.services.gateway;

import org.vorpal.blade.framework.v2.config.FormLayout;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

/// `type: "digest"`: the trunk holds the carrier account's credentials and answers its
/// 401/407 digest challenge on outbound calls, yet sends no REGISTER. Inbound calls reach
/// it however the carrier routes the number without a registration (a host route to the
/// engine's address).
///
/// Use it when a registration would do harm: a carrier delivers each inbound call to every
/// binding it holds for the account, and every engine that runs the gateway, and every
/// registrar of the same account, adds one, so a single call arrives several times.
/// [RegisterDigestStyle] is this style plus the REGISTER.
@JsonPropertyOrder({ "type", "userId", "authName", "password" })
public class DigestStyle extends RegistrationStyle {
	private static final long serialVersionUID = 1L;

	private String userId;
	private String authName;
	private String password;

	@Override
	public TrunkRegistrar newRegistrar(VirtualGateway gateway) {
		return null; // credentials for outbound challenges only
	}

	@Override
	public String outboundIdentity() {
		return userId; // present the account/DID on outbound calls
	}

	@JsonPropertyDescription("SIP account / DID: the From user of an outbound call, and the address-of-record of a REGISTER.")
	public String getUserId() {
		return userId;
	}

	public void setUserId(String userId) {
		this.userId = userId;
	}

	@JsonPropertyDescription("Digest authentication username (often differs from the userId / DID).")
	public String getAuthName() {
		return authName;
	}

	public void setAuthName(String authName) {
		this.authName = authName;
	}

	@JsonPropertyDescription("Trunk password. Encrypted at rest by the Configurator ({CLEARTEXT}→{AES}); never store plaintext.")
	@FormLayout(password = true)
	public String getPassword() {
		return password;
	}

	public void setPassword(String password) {
		this.password = password;
	}
}
