package org.vorpal.blade.security.digest;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.auth.login.AppConfigurationEntry;

import weblogic.management.security.ProviderMBean;
import weblogic.security.service.ContextHandler;
import weblogic.security.spi.AuthenticationProviderV2;
import weblogic.security.spi.ChallengeIdentityAsserterV2;
import weblogic.security.spi.IdentityAsserterV2;
import weblogic.security.spi.IdentityAssertionException;
import weblogic.security.spi.PrincipalValidator;
import weblogic.security.spi.ProviderChallengeContext;
import weblogic.security.spi.SecurityServices;

/// The WebLogic side of the BLADE SIP digest identity asserter: reads the provider's realm
/// settings and hands each request to [DigestAuthenticator].
///
/// The SIP container asks the realm to assert the `Authorization.DIGEST` token for any request
/// that a `sip.xml` security constraint with DIGEST login covers. The token is the request's
/// `Authorization` values (`Proxy-Authorization` for a proxy constraint) with the scheme name
/// removed and `,digest-method=<METHOD>` appended. The container sends the challenge this
/// provider returns as a 401 or 407, and answers 403 when the provider refuses.
///
/// This provider returns only the username. Groups, and so roles, come from the realm's
/// authenticators, the same as for any asserted identity: for Vorpal Phone accounts a SQL
/// authenticator over the same table, in an Active Directory shop the AD authenticator.
public final class BladeDigestIdentityAsserterProviderImpl
		implements AuthenticationProviderV2, ChallengeIdentityAsserterV2, IdentityAsserterV2 {

	private static final Logger log = Logger.getLogger(BladeDigestIdentityAsserterProviderImpl.class.getName());
	private static final String METHOD_PARAM = ",digest-method=";

	private String description;
	private DigestAuthenticator authenticator;

	@Override
	public void initialize(ProviderMBean mbean, SecurityServices services) {
		BladeDigestIdentityAsserterMBean m = (BladeDigestIdentityAsserterMBean) mbean;
		description = m.getDescription() + " " + m.getVersion();

		DigestAlgorithm algorithm = DigestAlgorithm.of(m.getDigestAlgorithm());
		if (algorithm == null) {
			throw new IllegalArgumentException("unknown DigestAlgorithm " + m.getDigestAlgorithm());
		}

		List<CredentialStore> stores = new ArrayList<>();
		if (notBlank(m.getDataSourceJndiName()) && notBlank(m.getSQLGetHA1())) {
			stores.add(new SqlCredentialStore(m.getDataSourceJndiName(), m.getSQLGetHA1()));
		}
		if (notBlank(m.getPropertiesFile())) {
			stores.add(new PropertiesCredentialStore(Path.of(m.getPropertiesFile())));
		}
		if (stores.isEmpty()) {
			throw new IllegalArgumentException(
					"no credential store: set DataSourceJndiName and SQLGetHA1, or PropertiesFile");
		}

		byte[] secret;
		if (notBlank(m.getNonceSecret())) {
			secret = m.getNonceSecret().getBytes(StandardCharsets.UTF_8);
		} else {
			// No shared secret: this server's nonces verify on this server only, and a restart
			// turns outstanding nonces stale (clients retry without asking their users).
			secret = new byte[32];
			new SecureRandom().nextBytes(secret);
		}

		authenticator = new DigestAuthenticator(m.getDigestRealmName(), algorithm, m.getNonceLifetime(), secret,
				stores);
		log.info("BLADE digest asserter: realm " + m.getDigestRealmName() + ", " + algorithm.token() + ", "
				+ stores.size() + " store(s), nonce secret " + (notBlank(m.getNonceSecret()) ? "shared" : "per server"));
	}

	@Override
	public ProviderChallengeContext assertChallengeIdentity(String type, Object token, ContextHandler context)
			throws IdentityAssertionException {
		String[] headers = token instanceof String[] a ? a : new String[0];
		String method = null;
		String[] stripped = new String[headers.length];
		for (int i = 0; i < headers.length; i++) {
			String h = headers[i] == null ? "" : headers[i];
			// The container appends the method last. Take the last occurrence, so a client
			// cannot name a different method inside its own header.
			int at = h.lastIndexOf(METHOD_PARAM);
			if (at >= 0) {
				method = h.substring(at + METHOD_PARAM.length()).strip();
				h = h.substring(0, at);
			}
			stripped[i] = h;
		}
		if (method == null && headers.length > 0) {
			throw new IdentityAssertionException("digest token carries no method");
		}

		DigestAuthenticator.Outcome outcome = headers.length == 0
				? authenticator.challenge(false)
				: authenticator.authenticate(stripped, method);
		return switch (outcome) {
			case DigestAuthenticator.Authenticated a -> Context.done(a.username());
			case DigestAuthenticator.Challenge c -> Context.challenge(c.value());
			case DigestAuthenticator.Refused r -> {
				log.info("BLADE digest asserter refused a " + method + ": " + r.reason());
				throw new IdentityAssertionException("digest authentication refused");
			}
		};
	}

	@Override
	public void continueChallengeIdentity(ProviderChallengeContext context, String type, Object token,
			ContextHandler handler) throws IdentityAssertionException {
		// Never called: every challenge here is one round, a new request per retry.
	}

	@Override
	public Object getChallengeToken(String type, ContextHandler context) {
		return authenticator.challenge(false).value();
	}

	@Override
	public CallbackHandler assertIdentity(String type, Object token, ContextHandler context)
			throws IdentityAssertionException {
		throw new IdentityAssertionException("SIP digest needs a challenge; it cannot be asserted in one step");
	}

	@Override
	public String getDescription() {
		return description;
	}

	@Override
	public void shutdown() {
	}

	@Override
	public IdentityAsserterV2 getIdentityAsserter() {
		return this;
	}

	@Override
	public AppConfigurationEntry getLoginModuleConfiguration() {
		return null;
	}

	@Override
	public AppConfigurationEntry getAssertionModuleConfiguration() {
		return null;
	}

	@Override
	public PrincipalValidator getPrincipalValidator() {
		return null;
	}

	private static boolean notBlank(String s) {
		return s != null && !s.isBlank();
	}

	/// One challenge round: either a challenge to send, or a finished identity.
	private static final class Context implements ProviderChallengeContext, Serializable {
		private static final long serialVersionUID = 1L;
		private final String challenge;
		private final Name handler;

		private Context(String challenge, Name handler) {
			this.challenge = challenge;
			this.handler = handler;
		}

		static Context challenge(String value) {
			return new Context(value, null);
		}

		static Context done(String username) {
			return new Context(null, new Name(username));
		}

		@Override
		public boolean hasChallengeIdentityCompleted() {
			return handler != null;
		}

		@Override
		public CallbackHandler getCallbackHandler() {
			return handler;
		}

		@Override
		public Object getChallengeToken() {
			return challenge;
		}
	}

	/// Answers the authenticators' name callback with the asserted username.
	private record Name(String username) implements CallbackHandler, Serializable {
		@Override
		public void handle(Callback[] callbacks) throws UnsupportedCallbackException {
			for (Callback c : callbacks) {
				if (c instanceof NameCallback n) {
					n.setName(username);
				} else {
					throw new UnsupportedCallbackException(c);
				}
			}
		}
	}
}
