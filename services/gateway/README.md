# services/gateway — SIP trunk gateway

A BLADE v3 service that **registers with upstream SIP trunks and originates outbound calls
onto them** — the PSTN front door out of BLADE.

It runs on the v3 framework, with a pluggable per-carrier registration technique,
timer-driven refresh, encrypted credentials, and multiple trunks per servlet.

## Model

One `GatewaySipServlet` hosts **N `VirtualGateway`s** — one per outbound trunk. Each trunk:

- points at a carrier `registrarDomain` (with `transport`);
- carries a **`RegistrationStyle`** — the pluggable technique (Jackson-polymorphic, `type`
  discriminator; the same idiom as `v3.configuration.Selector`/`Connector`):
  - **`register-digest`** (`RegisterDigestStyle`) — REGISTER + digest auth on the 401/407
    challenge, kept alive by a recurring SIP servlet timer at `expires − margin`. The
    `password` getter is `@FormLayout(password=true)` and stored encrypted
    (`{CLEARTEXT}`→`{AES}`) by the Configurator. Runtime: `RegisterCallflow`.
  - **`digest`** (`DigestStyle`) — the same credentials, answering the carrier's 401/407 on
    outbound calls, with no REGISTER. Inbound calls come by the carrier's own route for the
    number (a host route to the engine), not by registration.
  - **`ip-auth`** (`IpAuthStyle`) — IP-allowlisted carriers that need no
    REGISTER; `newRegistrar()` returns null.
  - **new carriers** = one `@JsonSubTypes.Type` line + a subclass.
- a `register-digest` trunk that should take inbound calls by registration sets `contact`
  to an address the carrier can reach (the engine's public address behind NAT). Some carriers
  send inbound calls back over the REGISTER's own TCP connection instead of opening a new one
  to the Contact; for those, keep `expires` under the carrier's idle-connection timeout and
  the engine channel's `IdleConnectionTimeout` above the refresh period, so a live connection
  always exists.
- a carrier holding several bindings for one account delivers each inbound call to every one,
  so it arrives several times. Every engine that runs the gateway registers its trunks, and
  each registrar of one account adds a binding: register one trunk on a one-engine domain, or
  make every trunk `digest` and route the number to the engines without registration.
- optionally carries a `dialPrefix`, which goes in front of the dialed number when the carrier
  wants an account tech prefix there (`12345678*18165551234`), and a `callerId`, the number
  presented as the From user instead of the registration identity.
- optionally names an **`outboundInterface`** — multi-homed engines only, to originate that
  trunk's REGISTER and INVITEs from a specific local SIP channel. Leave it unset on a
  single-interface engine: the container's own interface is used, and the channel's
  `public-address` sets the Contact.

## Outbound only

The gateway app sits on the **outbound** path. Inbound carrier INVITEs never reach it: the
carrier's INVITE lands on the engine's SIP channel and FSMAR routes it straight to the
answering app, so a trunk needs no inbound arrival-interface or source matching here. The
registration's job for the inbound direction is just to give the carrier a reachable Contact
(the SIP channel `public-address`); FSMAR sorts inbound calls by the called number.

- **Outbound** (BLADE → PSTN): **FSMAR owns the policy** — it picks the trunk (dial-plan /
  conditions) and routes the INVITE here, naming the trunk in the **Route URI**
  (`;vgw=<name>`, since FSMAR can only push Route headers). This app owns the **mechanism**:
  rewrite the Request-URI to the carrier, From to the trunk identity, and (multi-homed only)
  pin the outbound interface, then forward to the carrier.

### Routing convention (how FSMAR names the trunk)

FSMAR routes an outbound call here by targeting a **state whose app is the gateway** and pushing a
**Route** whose URI carries `;vgw=<name>`; the gateway reads it via `getPoppedRoute()`. Builder form:

```java
b2buaCallee.getTrigger("INVITE").createTransition("gateway")   // next = a state with app "gateway"
    .setId("offnet-via-gateway")
    .setWhen("${To.user} matches '\\+?1[2-9]\\d{9}'")
    .setSubscriber("To")
    .setRoutes(new String[] { "sip:${To.user}@10.0.0.5:5060;transport=tcp;lr;vgw=carrier-primary" });
```

The Route's host is the engine's own SIP address (`10.0.0.5:5060` here), never the app name. The
container pops a Route that points at itself and invokes the next app; a Route to any other host is
an external destination, so the request leaves OCCAS and the gateway never runs (`BEA-330638 Unable
to resolve route to destination : gateway` when the host is `gateway`).

The Route's user part is the number dialed out the trunk, so a transition can forward a call to a
number other than the one in its Request-URI (`sip:18165551234@10.0.0.5:5060;lr;vgw=carrier-primary`).
A Route with no user dials the Request-URI's user.

In the Flow editor this is the **transition into the gateway state**, whose *Virtual gateway*
dropdown writes the `;vgw=` param onto the pushed Route. It belongs on the arrow, not on a cloud:
a cloud is where the call leaves OCCAS with no further application invoked, so a `;vgw=` there
would reach nothing. `<name>` must match a `VirtualGateway.name` in this app's config (the
dropdown is populated from it via `/gatewayVgws`, which the editor queries for whichever app the
transition targets).

## Digest-authenticated outbound calls

A carrier that authenticates outbound calls by digest instead of an IP allow-list answers the
first INVITE with a 407. The gateway answers it with the credentials of the trunk the call went
out on (the same `authName` and `password` its REGISTER uses) and resends the INVITE; the caller
sees only the outcome. A second challenge is relayed, so wrong credentials end the call instead
of looping. Such a carrier usually wants the plain E.164 number, so leave `dialPrefix` unset;
a tech prefix is the IP-authentication convention.

## Build / test

```bash
./mvnw -pl services/gateway -o test       # unit tests
./mvnw -pl services/gateway -o package    # skinny WAR: target/gateway.war
```

Discovered and built with the other services by `build.sh`. Context-root `gateway`; deploy unit
`gateway.war`. Deploy it with the REST or wlst engine via `deploy.sh` (see the repo `DEPLOYING.md`).

Deploy-time only (OCCAS): REGISTER/digest/timer behavior and the outbound path end-to-end
(`callStarted` rewrite, `setOutboundInterface`, the `getPoppedRoute` `vgw` read) need the
container's `SipFactory`/channels and a live FSMAR route.
