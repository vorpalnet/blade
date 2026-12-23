package org.vorpal.blade.services.proxy.registrar.v3;

import java.io.Serializable;
import java.util.Map;

import org.vorpal.blade.framework.v3.configuration.Configuration;
import org.vorpal.blade.framework.v2.config.FormLayout;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import org.vorpal.blade.framework.v3.configuration.SchemaAbout;

@SchemaAbout(
		name = "Proxy Registrar",
		tagline = "SIP Registration & Location",
		description = "Processes SIP REGISTER requests and maintains the location database of "
				+ "contact bindings — registration, expiry, and lookups — and forwards calls to "
				+ "registered endpoints. Set session:passthru to drop out of the dialog after "
				+ "call setup (proxy behavior); leave it off to stay in the path as a B2BUA.")
public class Settings extends Configuration implements Serializable {
	private static final long serialVersionUID = -3362129920431974760L;

	/// Registrar config baseline version. The v3 shape (B2BUA fan-out; the
	/// proxy-only knobs removed) is generation 3: a config with no version
	/// reads as 3, and an explicitly-versioned file keeps its value. Stays
	/// read-only in the Configurator.
	@Override
	@JsonPropertyDescription("Config schema version (framework-managed). The v3 shape — B2BUA fan-out, no proxy knobs — is version 3.")
	@FormLayout(readOnly = true)
	public Integer getVersion() {
		return (version == null) ? 3 : version;
	}

	private String allowHeader;

	private Boolean proxyOnUnregistered;
	private String forwardUnregistered;
	private Map<String, String> outsideCallers;

	private Integer timeout;
	private Integer pushWaitSeconds;
	private String vapidPublicKey;
	private String vapidPrivateKey;
	private String vapidSubject;

	@JsonPropertyDescription("Specifies the SIP methods this container supports, used in the Allow header")
	public String getAllowHeader() {
		return allowHeader;
	}

	public void setAllowHeader(String allowHeader) {
		this.allowHeader = allowHeader;
	}

	@JsonPropertyDescription("Forward the request to its request URI instead of issuing a 404 Not Found error when no contact is registered")
	@JsonProperty(defaultValue = "false")
	public Boolean getProxyOnUnregistered() {
		return proxyOnUnregistered;
	}

	public void setProxyOnUnregistered(Boolean proxyOnUnregistered) {
		this.proxyOnUnregistered = proxyOnUnregistered;
	}

	@JsonPropertyDescription("A regular expression over the user part of the called request URI, such as \\+?1?(?!900|976)[2-9][0-9]{9} for US numbers outside the premium-rate exchanges. A call that matches, to no registered account, is forwarded to its request URI instead of answered 404, so the App Router can send it on to the PSTN gateway; only accounts listed in outsideCallers may place it, and others get 403. Blank forwards nothing.")
	public String getForwardUnregistered() {
		return forwardUnregistered;
	}

	public void setForwardUnregistered(String forwardUnregistered) {
		this.forwardUnregistered = forwardUnregistered;
	}

	/// The accounts that may call out, each with the number the far end sees. The check rests on the
	/// name the container authenticated, never on From, which the caller writes.
	@JsonPropertyDescription("The accounts that may place calls matching forwardUnregistered, by account name (the name the caller authenticated with), each mapped to the caller ID the far end sees, such as 13145550100. The number goes out in P-Asserted-Identity; the PSTN gateway presents it only when it is one of its trunk's callerIds. An account not listed gets 403.")
	public Map<String, String> getOutsideCallers() {
		return outsideCallers;
	}

	public void setOutsideCallers(Map<String, String> outsideCallers) {
		this.outsideCallers = outsideCallers;
	}

	@JsonPropertyDescription("Overall timeout in seconds for forked INVITE requests; outstanding requests are canceled and the caller receives a 408. Unset means no timer.")
	public Integer getTimeout() {
		return timeout;
	}

	public void setTimeout(Integer timeout) {
		this.timeout = timeout;
	}

	@JsonPropertyDescription("How long a call to an account whose devices are all asleep (Web Push bindings only, RFC 8599) waits while they are woken and register again. The caller hears ringing; when no device registers in time, the caller gets 480. Unset means 30; 0 turns waking off.")
	public Integer getPushWaitSeconds() {
		return pushWaitSeconds;
	}

	public void setPushWaitSeconds(Integer pushWaitSeconds) {
		this.pushWaitSeconds = pushWaitSeconds;
	}

	@JsonPropertyDescription("This registrar's Web Push (VAPID) public key: the 65-byte P-256 point, base64url. The browsers subscribed with it, so it must equal the key the web app was given.")
	public String getVapidPublicKey() {
		return vapidPublicKey;
	}

	public void setVapidPublicKey(String vapidPublicKey) {
		this.vapidPublicKey = vapidPublicKey;
	}

	@JsonPropertyDescription("The private half of vapidPublicKey: the 32-byte scalar, base64url. Signs every push. Blank turns waking off.")
	public String getVapidPrivateKey() {
		return vapidPrivateKey;
	}

	public void setVapidPrivateKey(String vapidPrivateKey) {
		this.vapidPrivateKey = vapidPrivateKey;
	}

	@JsonPropertyDescription("Who the push services may contact about these pushes: a mailto: or https: address.")
	public String getVapidSubject() {
		return vapidSubject;
	}

	public void setVapidSubject(String vapidSubject) {
		this.vapidSubject = vapidSubject;
	}

}
