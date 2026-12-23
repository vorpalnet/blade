# Security Providers

WebLogic security realm providers for BLADE. Today there is one: the SIP digest identity
asserter, which lets a SIP phone register and place calls with a username and password.

## SIP digest identity asserter

A SIP application asks for digest login in `sip.xml` (BLADE's `@SipSecurity` and `@SipLogin`
annotations write it). The container then asks the realm to check each covered request, and
this provider answers: a challenge (401, or 407 for a proxy constraint), a verified username,
or a refusal (403).

What it does differently from the digest asserters that ship with the server:

- **Stateless nonces.** A nonce is a timestamp signed with HMAC-SHA256, so the server stores
  nothing between the challenge and the retry. A nonce verifies on any server that holds the
  same key, and an expired one draws `stale=true`, which phones answer without asking their
  users again.
- **Replay refused.** Each server remembers the highest nonce count (`nc`) it has accepted for a
  nonce until the nonce expires. The same response sent twice is refused.
- **The credential source is configuration.** HA1 comes from a SQL query you write, on any
  WebLogic data source, or from a properties file. No table or column name is in the code.
- **MD5, SHA-256 and SHA-512-256** (RFC 8760). A SIP challenge carries one algorithm, so pick
  the one your phones support and store HA1 for it.

The provider returns only the username. Groups, and so the roles a `sip.xml` constraint
checks, come from the realm's authenticators as for any asserted identity.

### Settings

| Attribute | Meaning |
|---|---|
| `DigestRealmName` | The realm in every challenge, usually the SIP domain. HA1 is computed over it. |
| `DigestAlgorithm` | `MD5` (default), `SHA-256` or `SHA-512-256`. |
| `NonceLifetime` | Seconds a nonce stays valid (default 300). |
| `NonceSecret` | Key that signs nonces, stored encrypted. Set it when a retry can reach another server; blank makes a key per server at start. |
| `DataSourceJndiName` | JNDI name of the data source for `SQLGetHA1`. |
| `SQLGetHA1` | Returns HA1 in its first column; the username is its only `?`. |
| `PropertiesFile` | A `username=HA1` file, read after the SQL store. For labs and tests. |

### Install

The jar goes in every server's `<occas>/wlserver/server/lib/mbeantypes`, the AdminServer's
included, then:

1. Restart every server so it loads the provider type. Until a running server knows the
   type, the realm change below fails to activate.
2. Add the provider to the realm (console: Security Realms → myrealm → Providers →
   Authentication → New, type `BladeDigestIdentityAsserter`), or with WLST:

   ```python
   realm = cmo.getSecurityConfiguration().getDefaultRealm()
   p = realm.createAuthenticationProvider('BladeSipDigest',
           'org.vorpal.blade.security.digest.BladeDigestIdentityAsserter')
   p.setDigestRealmName('example.com')
   p.setDataSourceJndiName('jdbc/BladeAnalytics')
   p.setSQLGetHA1("SELECT SIP_HA1_MD5 FROM BLADE_PHONE_ACCOUNT WHERE HANDLE = ? AND STATE = 'ACTIVE'")
   p.setNonceSecret('<random base64>')
   ```

   Only one provider in a realm may handle `Authorization.DIGEST`: remove any other digest
   asserter first.
3. Add an authenticator that knows the users, with control flag `OPTIONAL` or `SUFFICIENT`,
   to supply their groups. For Vorpal Phone accounts that is a read-only SQL authenticator over
   `BLADE_PHONE_ACCOUNT` that maps every active account to `sip-user`.
4. Restart every server again: realm provider changes take effect at start.

### Security notes

- HA1 is password-equivalent within its realm. Keep the table or file readable by the server
  only.
- Use a SIP password of its own, never a user's directory (Active Directory) password. Anyone
  who records a digest exchange can test password guesses offline; with a separate password
  that exposes calling, not the domain.
- Offer SIP over TLS to phones outside your network, so the exchange is not on the wire in
  the clear.

## Building

`./build.sh` builds it with everything else. The build runs WebLogic's MBeanMaker from the
OCCAS install at `$MW_HOME`, on the JDK that install records, and writes
`blade-security-providers.jar` to `dist/lib/`.
