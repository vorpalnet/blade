# Proxy Registrar Service

Javadocs: `/blade/javadoc/proxy-registrar/` on the Admin Portal

A SIP registrar with call forwarding: REGISTER requests maintain an in-memory
location database, and initial INVITEs are forwarded to the registered contact.

## How it works

- **REGISTER** — `RegisterCallflow` maintains one `SipApplicationSession` per
  account (keyed by the From account name via `@SipApplicationKey`), holding a
  `Registrar` object that tracks contact bindings and their expirations. The
  app session's own expiration is tied to the longest contact expiry, so
  bindings age out with the session.
- **INVITE** — `InviteCallflow` forks the call to **every** registered
  contact with `sendRequestsInParallel`: the first 2xx wins and the framework
  CANCELs the losing dialogs; if all dialogs fail, the last error is relayed; the
  `timeout` setting cancels everything and answers 408. Unregistered accounts
  get a 404 unless `proxyOnUnregistered` is set, in which case the INVITE is
  forwarded to its request URI unchanged. In-dialog requests are relayed by
  the b2bua callflows inherited from the v3 `B2buaServlet`.

## Waking sleeping devices (RFC 8599)

A contact whose URI carries `pn-provider=webpush` is a push binding: a device asleep that left a
Web Push subscription in `pn-prid`. It is never called. An INVITE that finds an account with no
live contact but push bindings waits instead of answering 404: every such device gets a push
naming the caller, and once a second the call looks again for a live contact, which the woken app
registers. The first one found gets the call. After `pushWaitSeconds` (default 30) the caller gets
480 and the devices a second push, a missed call. Waking needs a VAPID key pair in the config
(`vapidPublicKey`, `vapidPrivateKey`, `vapidSubject`); the push itself is the framework's `WebPush`.
Under passthru the waiting call gets no 180, since the container proxies only a request the
application has not answered.

## B2BUA vs. proxy drop-out

Whether the service stays in the signaling path is configuration, not code:

- `session:passthru = true` (the sample default): the caller's INVITE is
  proxied, without Record-Route, to every registered contact at once. One
  dialog runs from caller to callee, and the ACK and all in-dialog traffic
  flow directly between them.
- `session:passthru = false`: the service remains in the dialog as a full
  B2BUA, relaying in-dialog requests (re-INVITE, BYE, etc.).

As a B2BUA, the service sends its own 180 Ringing as soon as the fork starts
(so the caller hears local ringback immediately), and real 18x from the
dialogs, including 183 early media, is relayed upstream. As a proxy, the
caller hears each contact's own ringing, and if two contacts answer at once
the caller gets both answers and ends the second.

## Configuration

| Setting | Description |
|---|---|
| `allowHeader` | Value for the `Allow` header on REGISTER responses |
| `proxyOnUnregistered` | Forward to the request URI instead of answering 404 when no contact is registered |
| `timeout` | Overall timeout in seconds for the forked INVITEs; on expiry all dialogs are canceled and the caller gets a 408 |
| `session:passthru` | Drop out of the dialog after setup (see above) |

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-services-proxy-registrar</artifactId>
```
