# Phone

A browser softphone for the BLADE WebRTC gateway, served at `/blade/phone`. Sign in and
place or receive calls from a browser tab — no desk phone, no SIP client install.

## How it works

The page serves the UI and the client library (`assets/blade-webrtc.js`), which speaks JSON
events over a WebSocket to the WebRTC gateway service on the **engine** tier. Nothing here
talks to SIP or to a media server. Browser-to-browser calls run media peer-to-peer; calls to
a phone number are anchored at the gateway. Ringback, DTMF tones, and the level meters are
synthesized with Web Audio, so no audio assets ship.

## Identity

The app's only server side is identity, and it exists because the page and the gateway are
not on the same server. The container's FORM login establishes who the user is *here*; the
gateway is on another host and port, so neither the `JSESSIONID` cookie nor an
`Authorization` header (which the browser WebSocket API cannot set) reaches it.

So the app mints a short-lived signed token instead:

| Endpoint | Auth | Purpose |
|---|---|---|
| `GET api/v1/session` | signed in | Who you are and what this deployment allows |
| `POST api/v1/token[?aor=]` | signed in, an admin or participant role | Mint a token for the signed-in user |
| `GET api/v1/jwks.json` | **none** | Public signing keys, fetched by the engine tier |
| `GET api/v1/guest` | **none** | Whether guests are on, and the gateway and STUN server |
| `POST api/v1/guest/token` | **none**, while `allowGuests` is on | `{name}`: a token for `<name>@<aorDomain>` with the first participant role |
| `GET api/v1/account` | **none** | Who is signed in on this browser, and what the page needs before anyone is |
| `POST api/v1/account/register`, `login`, `logout` | **none**, while `accounts.enabled` is on | Create an account, sign in, sign out (`{"everywhere": true}` on every browser) |
| `GET api/v1/c/<secret>`, `…/card.png` | **none** | A call link's page: its title and picture for messaging apps, then the Vorpal Phone page |
| `POST api/v1/account/token` | the account's sign-in cookie | A token for the account's own address, `<handle>@<aorDomain>` |
| `POST api/v1/account/verify`, `resend`, `forgot`, `reset`, `password` | as the name says | The emailed links (confirm the address, reset the password) and a password change |

Signing in is WebLogic's, like every admin application: the login form, or SAML 2.0 where
the AdminServer is a service provider. A person with an identity-domain account and no
WebLogic account can get a token wherever the realm has the Oracle Identity Cloud Integrator.

The JWKS is deliberately open. The gateway fetches it from a host where it has no admin
session, exactly as it would fetch an IdP's. It is public by exact path in `web.xml`, not as a
prefix, so `api/v1/token` stays behind the sign-in.

**The token names the address, and the gateway honors nothing else.** Whatever address is
registered, the browser cannot claim one it was not issued — that is fixed regardless of the
settings below.

Whether you may *ask* for a particular address is a separate question, and `allowChosenAddress`
answers it. It defaults to **on**, because a browser-to-browser call needs two addresses and
most deployments have exactly one operator account: with it off, the app cannot be tested or
demonstrated without creating realm users. With it on, an authenticated administrator can be
issued a token for any `user@host`. What survives either way is that the caller must be signed
in and hold a BLADE role or one of the `participantRoles`, and that the token's subject is always the real username — so
`webrtc` logs who actually registered even when the address they took is someone else's name.

Turn it off to bind each person to exactly one address, `<username>@<aorDomain>`; the page's
address field then goes read-only to match.

## Accounts

The browser phones need no WebLogic account. With `accounts.enabled` on, a person registers with
an email address, a password and a name, and is called at `<name>@<aorDomain>`. The accounts live
in the analytics database (tables `BLADE_PHONE_*`, migration 017, made by `upgrade.sh`).

- **Passwords** are stored as PBKDF2-HMAC-SHA256 with a salt each, 600,000 iterations, at least
  10 characters long.
- **The sign-in** is a cookie of 256 random bits, of which the database keeps only the SHA-256.
  It is HttpOnly, Secure and SameSite=Lax, goes only to `api/v1/account`, and lasts
  `sessionDays`. A new password signs out every other browser.
- **Guessing:** `loginAttempts` wrong passwords lock the account for `lockMinutes`, and one
  address gets 20 tries in ten minutes. A wrong email and a wrong password read the same.
- **Names:** `reservedHandles` keeps the names the App Router sends to applications (`room...`,
  `meet...`, `player`), role mail names and numbers. A guest cannot take an account's name.
- **Mail:** with `smtpHost` and `mailFrom` set, registration mails a link that confirms the
  address, and "Forgot the password?" mails a reset link (one use, one hour). Until then, turn
  `requireVerifiedEmail` off, and passwords cannot be reset.

## Configuration

Edited in the [Configurator](../configurator/README.md) like any other app
(`blade-phone.json`).

| Setting | Meaning |
|---|---|
| `gateway` | WebSocket URL of the `webrtc` service. Blank means the page guesses the single-box lab case. |
| `aorDomain` | Appended to the username to form the default address others dial. |
| `allowChosenAddress` | Whether a user may be issued a token for an address other than their default. On by default — see above. |
| `stunServer` | Offered to the browser. Required, not optional — browsers publish `<uuid>.local` mDNS candidates rather than private addresses. |
| `turnServer` / `turnSecret` | A TURN relay offered beside the STUN server, and the secret it shares with this app (coturn `use-auth-secret`). Each token comes with a TURN credential that expires in 12 hours. Blank offers no relay. |
| `vapidPublicKey` | The registrar's Web Push public key (`vapidPublicKey` in `proxy-registrar.json`): a browser subscribes to call alerts with it. |
| `allowGuests` | Lets people with no account use the browser phones under a name they pick. Off by default; while it is on, anyone may take any name that is not reserved or an account's. |
| `accounts.*` | Email-and-password accounts for the browser phones: `enabled`, `dataSource`, `sessionDays`, `requireVerifiedEmail`, `loginAttempts`, `lockMinutes`, `reservedHandles`, `emailDomains` (empty: any), `appUrl` (for the mailed links), and the SMTP settings. See Accounts above. |
| `jwt.issuer` / `jwt.audience` | Must match the same fields in the gateway's `webrtc.json`, or every browser is refused. |
| `jwt.ttlSeconds` | Token lifetime. It is presented once, immediately; keep it short. |

The signing key is generated at startup and never persisted — see `JwtIssuerConfig` for why
that is sufficient rather than a shortcut.

## Related modules

- [services/webrtc](../../services/webrtc/README.md) — the gateway this phone authenticates to
- [Portal](../portal/README.md) — the launcher deck this app's card appears on
- [SECURITY.md](../../SECURITY.md) §2a — the token design in full
- [BLADE](../../README.md) — project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-admin-phone</artifactId>
```
