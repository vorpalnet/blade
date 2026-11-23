package org.vorpal.blade.framework.v3.configuration.selectors;

import java.io.IOException;
import java.io.Serializable;
import java.util.ListIterator;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.servlet.sip.Parameterable;
import javax.servlet.sip.SipApplicationSession;
import javax.servlet.sip.SipServletRequest;

import org.vorpal.blade.framework.TrustedPeers;
import org.vorpal.blade.framework.Callflow;
import org.vorpal.blade.framework.v2.config.SettingsManager;
import org.vorpal.blade.framework.v3.configuration.Context;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/// Pulls a value out of whatever payload its parent
/// [org.vorpal.blade.framework.v3.configuration.connectors.Connector]
/// produced and writes it to the SIP session via the [Context].
///
/// Concrete selectors choose their own extraction technique:
///
/// - [AttributeSelector] — named SIP header / Map field
/// - [JsonSelector] — JsonPath
/// - [XmlSelector] — XPath
/// - [SdpSelector] — SDP field code
/// - [RegexSelector] — regex with named groups + expression template
/// - [TableSelector] — TranslationTable lookup over already-extracted
///   values (classification/tiering as data)
/// - [IdentitySelector] — STIR/SHAKEN PASSporT claims from the `Identity` header
///
/// They are peers — none extends another. If you need regex parsing
/// on top of a JSON-extracted value, chain a [JsonSelector] (writes
/// its result into the session) followed by a [RegexSelector]
/// (reads from the session attribute by name and applies its pattern).
// NO @JsonIdentityInfo here, deliberately. The v2 config classes carry
// `@JsonIdentityInfo(PropertyGenerator, property = "id")` as a house pattern,
// and in v2 it earns its keep: a config declares selectors once and then
// references them by bare-string id elsewhere (see
// services/transfer/testing/selectors/transfer.json, whose `maps[].selectors`
// are ["Refer-To"] / ["Referred-By"]).
//
// No v3 shape does that. Every v3 selector site is an inline list — State
// .selectors, Connector.selectors, TraceRule.selector — so the annotation
// bought nothing here and cost a great deal: it promotes `id` to a
// DOCUMENT-GLOBAL Jackson object key, so two selectors sharing an id anywhere
// in the file (different states, even different subclasses) fail the whole
// config with "Already had POJO for id". Reload is fail-safe (the last-good
// config keeps routing), but a cold start leaves the config null and the App
// Router answers 500 on every initial request — so the mistake lies dormant
// until the next restart or cluster scale-up.
//
// Without it a duplicate id is simply last-writer-wins on the context
// variable, which is what an author would expect. v2's Selector keeps the
// annotation; do not "restore" it here. (v2's own AttributeSelector already
// has it commented out.)
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type",
		defaultImpl = AttributeSelector.class)
@JsonSubTypes({
		@JsonSubTypes.Type(value = AttributeSelector.class, name = "attribute"),
		@JsonSubTypes.Type(value = JsonSelector.class, name = "json"),
		@JsonSubTypes.Type(value = XmlSelector.class, name = "xml"),
		@JsonSubTypes.Type(value = SdpSelector.class, name = "sdp"),
		@JsonSubTypes.Type(value = RegexSelector.class, name = "regex"),
		@JsonSubTypes.Type(value = TableSelector.class, name = "table"),
		@JsonSubTypes.Type(value = IdentitySelector.class, name = "identity")
})
@JsonPropertyOrder({ "type", "id", "attribute" })
// Tolerate the legacy `index` and `applicationSession` fields, plus the
// retired per-selector `description` (folded into Configuration.notes): they
// all moved out of the per-selector schema. This annotation lets existing
// irouter.json / FSMAR configs keep loading without an edit pass; any OTHER
// unknown field still errors (ignoreUnknown stays false).
@JsonIgnoreProperties(value = { "index", "applicationSession", "description" }, ignoreUnknown = false)
public abstract class Selector implements Serializable {
	private static final long serialVersionUID = 1L;

	protected String id;
	protected String attribute;

	public Selector() {
	}

	@JsonPropertyDescription("Names the context variable this selector writes (${id}), and namespaces"
			+ " derived values such as regex groups (${id.group}). Optional, but a repeated id means"
			+ " whichever selector runs later overwrites the earlier value.")
	public String getId() { return id; }
	public void setId(String id) { this.id = id; }

	@JsonPropertyDescription("What to extract: header name / JsonPath / XPath / SDP field / column / source attribute")
	public String getAttribute() { return attribute; }
	public void setAttribute(String attribute) { this.attribute = attribute; }

	/// Subclasses implement this to read from `payload` (whatever the
	/// parent connector provided) and call [#store] with the resulting
	/// value. Errors are swallowed by the parent connector.
	public abstract void extract(Context ctx, Object payload);

	/// Write a value to the SIP session, as given apart from any NUL. Extracted
	/// values come from the call, so a `${...}` inside one is the caller's text,
	/// not a placeholder; see [Context]. NUL is removed because it is
	/// [Context#MULTI_VALUE_DELIMITER]: a JSON or XML body can decode to it, and
	/// a stored `basic\u0000gold` would satisfy `matches 'gold'` as if two
	/// header instances had been read.
	///
	/// Application-session storage and session-index keying are now a
	/// session-level concern — they're configured on `SessionParameters`
	/// rather than per-selector. Future work.
	protected void store(Context ctx, String name, String value) {
		if (name == null || value == null || ctx == null) return;
		ctx.put(name, value.replace(Context.MULTI_VALUE_DELIMITER, ""));
	}

	/// Read a raw string value identified by `name` from the connector
	/// payload:
	///
	/// - `Map<String,String>` payload (REST/JDBC/LDAP connectors):
	///   name is a map key.
	/// - [SipServletRequest] payload (SipConnector): name is a SIP
	///   header name, with special pseudo-headers handled directly. Each has
	///   ONE canonical spelling (lowerCamelCase, acronyms uppercase) — older
	///   hyphenated / PascalCase / short aliases are no longer accepted:
	///   - `requestURI` — request URI
	///   - `originIP` — original caller (fallback chain)
	///   - `peerIP` — immediate transport peer
	///   - `localIP` — the local SIP interface the message ARRIVED on
	///   - `localPort` — the local SIP port it arrived on
	///   - `body` — message body
	///   - `transport` — `UDP` / `TCP` / `TLS` / `WS` / `WSS`
	///   - `isSecure` — `true` if transport is `TLS` or `WSS`
	///   - `clientCertSubject` — subject DN of the client's X.509 cert
	///     (TLS/WSS with mutual auth)
	///   - `clientCertIssuer` — issuer DN of that cert
	///   - `tlsCipher` — negotiated TLS cipher suite
	///
	/// Any other `name` is treated as a real SIP header (`request.getHeader`).
	/// Returns null if `payload` isn't recognized or the name isn't present.
	@SuppressWarnings("unchecked")
	public static String readSource(Object payload, String name) {
		if (name == null) return null;

		if (payload instanceof Map) {
			Object v = ((Map<String, Object>) payload).get(name);
			return (v != null) ? v.toString() : null;
		}

		if (payload instanceof SipServletRequest) {
			SipServletRequest request = (SipServletRequest) payload;
			try {
				switch (name) {
				case "requestURI":
					return request.getRequestURI() != null ? request.getRequestURI().toString() : null;

				case "originIP":
					return resolveOriginalSourceIp(request);
				case "peerIP": {
					// Raw transport-level peer of the immediate socket —
					// whatever sent THIS hop. Only useful when you
					// specifically want to know your upstream neighbor
					// (rarely). For "who dialed the call?", use originIP.
					String peer = request.getRemoteAddr();
					return (peer != null) ? peer : "127.0.0.1";
				}

				case "localIP":
					// OUR side of the socket: which configured SIP channel the
					// message landed on. The multi-homed discriminator — a trunk
					// that advertises its own Contact IP is identified by the
					// address the far end was told to use, with no knowledge of
					// the carrier's source ranges required.
					// When the SIP channel has a public address, a request that came
					// in over it can report that public address here rather than the
					// private one the channel listens on, so match both.
					return request.getLocalAddr();

				case "localPort":
					return Integer.toString(request.getLocalPort());

				case "body":
					if (request.getContent() == null) return null;
					if (request.getContent() instanceof String) return (String) request.getContent();
					return new String((byte[]) request.getContent());

				case "transport":
					return request.getInitialTransport();

				case "isSecure": {
					String t = request.getInitialTransport();
					boolean secure = "TLS".equalsIgnoreCase(t) || "WSS".equalsIgnoreCase(t);
					return Boolean.toString(secure);
				}

				case "clientCertSubject":
					return firstClientCert(request, /*subject=*/true);

				case "clientCertIssuer":
					return firstClientCert(request, /*subject=*/false);

				case "tlsCipher": {
					Object cipher = request.getAttribute("javax.servlet.request.cipher_suite");
					return (cipher != null) ? cipher.toString() : null;
				}

				default:
					return request.getHeader(name);
				}
			} catch (IOException e) {
				SettingsManager.getSipLogger().logStackTrace(e);
				return null;
			}
		}

		return null;
	}

	/// Resolves the peer-presented client certificate (TLS/WSS mutual
	/// auth) and returns either its subject DN or its issuer DN.
	/// Returns null if the connection wasn't TLS, if no client cert was
	/// presented, or if the container didn't populate the standard
	/// `javax.servlet.request.X509Certificate` attribute.
	private static String firstClientCert(SipServletRequest request, boolean subject) {
		Object attr = request.getAttribute("javax.servlet.request.X509Certificate");
		if (!(attr instanceof java.security.cert.X509Certificate[])) return null;
		java.security.cert.X509Certificate[] chain = (java.security.cert.X509Certificate[]) attr;
		if (chain.length == 0 || chain[0] == null) return null;
		return subject
				? chain[0].getSubjectX500Principal().getName()
				: chain[0].getIssuerX500Principal().getName();
	}

	// Kept for convenience — some subclasses need to know the
	// SipApplicationSession directly (to null-check before writing
	// an "_index_*" key when the session machinery is rebuilding).
	// Most callers should use the Context API.
	protected static SipApplicationSession appSessionOf(Context ctx) {
		if (ctx == null || ctx.getRequest() == null) return null;
		return ctx.getRequest().getApplicationSession();
	}

	// ---- "originIP" resolution ----
	//
	// Goal: identify the UA that sent the ORIGINAL request even when the
	// consumer lives several proxy / B2BUA hops downstream.
	//
	// A caller writes its own headers, including an X-Vorpal-ID and Via
	// parameters, so steps 1, 3 and 4 are read only from a trusted BLADE hop
	// (see TrustedPeers). A request straight from outside is its own origin:
	// the answer is its transport peer.
	//
	// Fallback chain (first non-null wins):
	//   1. X-Vorpal-ID `origin` parameter — stamped by Callflow on the
	//      first BLADE service to see the request and propagated through
	//      every forward. This is the reliable, position-independent
	//      answer; the remaining steps are fallbacks for flows that
	//      didn't go through Callflow (e.g. iRouter uses the proxy API,
	//      not Callflow.sendRequest, so it has no X-Vorpal-ID to read
	//      when it's first-in-chain).
	//   2. SipServletRequest#getInitialRemoteAddr() — when the container
	//      can derive it. OCCAS sometimes returns null for
	//      internally-synthesized requests, so we can't rely on it.
	//   3. Bottom-most Via header's `received` parameter — per RFC 3261
	//      §18.2.1, the first proxy that received the request stamps
	//      the real source IP here when `sent-by` doesn't match. Most
	//      reliable for NAT'd external callers.
	//   4. Bottom-most Via header's `sent-by` host — what the UA
	//      claimed about itself. Works when the UA isn't NAT'd.
	//   5. SipServletRequest#getRemoteAddr() — immediate transport peer;
	//      last-ditch fallback. When iRouter is first-in-chain (reached
	//      via the proxy API without an upstream Callflow-using BLADE
	//      app), this IS the external sender, so the chain resolves
	//      correctly without any special-case code.

	// sent-by host is either a bracketed IPv6 literal `[2001:db8::1]` or
	// a plain host/IPv4 that stops at whitespace / `:` / `;` / `,`.
	private static final Pattern VIA_SENT_BY = Pattern.compile(
			"^\\s*SIP/2\\.0/[A-Za-z0-9._-]+\\s+(\\[[^\\]]+\\]|[^\\s:;,]+)"
	);
	private static final Pattern VIA_RECEIVED = Pattern.compile(
			"(?:^|;)\\s*received\\s*=\\s*([^;,\\s]+)"
	);

	static String resolveOriginalSourceIp(SipServletRequest request) {
		if (request == null) return "127.0.0.1";

		boolean trusted = TrustedPeers.isTrusted(request);

		// 1. X-Vorpal-ID;origin=<ip> — the preferred answer when present, and
		//    only from a trusted BLADE hop.
		if (trusted) {
			try {
				Parameterable xVorpalId = request.getParameterableHeader(Callflow.X_VORPAL_ID);
				if (xVorpalId != null) {
					String origin = xVorpalId.getParameter(Callflow.ORIGIN_PARAM);
					if (origin != null && !origin.isEmpty()) return origin;
				}
			} catch (Throwable ignore) {
				// Neither a malformed header nor a static-init failure
				// (ExceptionInInitializerError outside a real container) should
				// break the pipeline — fall through to the next step.
			}
		}

		// 2. Container-derived initial remote addr
		String initial = request.getInitialRemoteAddr();
		if (initial != null && !initial.isEmpty()) return initial;

		// From outside, the transport peer is the sender; its Via is its own claim.
		if (!trusted) {
			return request.getRemoteAddr();
		}

		// 3/4. Walk Via stack to the bottom; prefer received, else sent-by
		String bottomVia = bottomOfViaStack(request);
		if (bottomVia != null) {
			Matcher rcv = VIA_RECEIVED.matcher(bottomVia);
			if (rcv.find()) return rcv.group(1);
			Matcher sb = VIA_SENT_BY.matcher(bottomVia);
			if (sb.find()) return sb.group(1);
		}

		// 5. Hop-by-hop peer
		String peer = request.getRemoteAddr();
		return (peer != null && !peer.isEmpty()) ? peer : "127.0.0.1";
	}

	/// Returns the last (bottom-most) Via header value, or null if none.
	/// The bottom Via is the one added by the originating UA; every
	/// proxy prepends its own on top.
	private static String bottomOfViaStack(SipServletRequest request) {
		@SuppressWarnings("unchecked")
		ListIterator<String> vias = request.getHeaders("Via");
		if (vias == null) return null;
		String last = null;
		while (vias.hasNext()) last = vias.next();
		return last;
	}
}
