# Call Blocking

Javadocs: `/blade/javadoc/proxy-block/` on the Admin Portal

Call Blocking screens a call on its INVITE: an inbound call before it reaches an IVR or an agent, and an outbound call before it reaches the carrier. It passes the call, tags it with a header, sends it to a challenge IVR, or blocks it without telling the caller. It has no code of its own. It is the [iRouter](../irouter/README.md) shipped with a call-screening configuration, so every rule below is a row or a clause an operator edits in the [Configurator](../../admin/configurator/README.md), and a policy change needs no rebuild.

## What it checks

A number blocklist alone loses to spoofing: a robocaller shows a different real person's number on every call. The sample policy leans on signals a spoofer cannot rotate away.

| Rule | Signal | Outcome |
|---|---|---|
| Allow list | Known customers' numbers | Pass. This rule runs first, so a spoofed or mistyped block entry never stops a customer. |
| Block list | Numbers and prefixes, each with a treatment | Review voicemail, tarpit, or `603 Decline` |
| Feed | The source address, caller, dialed number or User-Agent is in a signed indicator pack (tags only, until switched on) | By the pack's confidence: tarpit, challenge IVR, or `603 Decline` for a toll-fraud destination |
| Own number | Caller ID is one of your own numbers, which never call in | Tarpit |
| Invalid number | Caller ID is not an assignable North American number | `603 Decline` |
| Carrier verification failed | `verstat=TN-Validation-Failed` from a STIR/SHAKEN verifying carrier (off by default) | Challenge IVR |
| Call rate | More than 10 calls a minute from one number, counted on each engine | Challenge IVR |
| Caller is callee | Caller ID equals the dialed number | Challenge IVR |
| Watch | Anonymous caller; with STIR/SHAKEN on, also attestation C or a PASSporT older than 60 seconds | Pass with `X-Call-Screen: watch` |

Every outcome carries `X-Call-Screen: <verdict>;reason=<rule>`, so the IVR, the agent desktop, and call records all see why. The caller number comes from P-Asserted-Identity when the carrier sends one, and from From otherwise. Numbers outside the North American Numbering Plan pass the number rules untouched; only a feed matches them.

## Block-list treatments

A blocked caller is not always a machine. Some are people harassing someone at the company, and a rejection tells them they have been found out, which can push them to new numbers or other channels. Each block entry names what happens to its caller:

| Treatment | For | What happens |
|---|---|---|
| `review` | A person who must not reach anyone, such as a harasser | Forwarded to a voicemail box a review team listens to. The caller hears an ordinary greeting and the message is kept as evidence. |
| `tarpit` | Robocall numbers and prefixes | Forwarded to an endpoint that rings and never answers. The dialer learns nothing and holds a port until it gives up. |
| `decline` | Anything to end at once | `603 Decline`: final, no reason given, and not retried by a dialer. |

An entry with no treatment is declined. The review forward carries `Diversion` and `X-Original-Request-URI` with the number that was dialed, so the voicemail system can file the message against the person targeted; check which of the two your voicemail platform reads. The tarpit endpoint must never answer: an answered robocall bills a toll-free minute, and a tarpit that answers pays for every one. Set both URIs, `sip:review@voicemail.example.com` and `sip:tarpit@media.example.com` in the sample, to real endpoints before going live.

The challenge route forwards to an IVR that asks the caller to press a key, with the original request URI in `X-Original-Request-URI`. Autodialers fail it; a real person whose number was borrowed passes.

## STIR/SHAKEN

The STIR/SHAKEN rules ship turned off. The `sip` connector's first selector, `stirShaken`, sets a switch whose expression is `false`, and every rule that reads carrier verification requires `${stirShaken} == true`. Change that expression to `true` in the Configurator to turn them on. None of it needs a signing certificate or service-provider approval: it reads what the customer's carrier already sends.

Two levels of support are in the configuration:

- **The carrier's verdict.** A verifying carrier marks the caller's URI with `verstat`. The pipeline reads it from From and P-Asserted-Identity and routes on it.
- **The PASSporT itself.** The `identity` selector decodes the `Identity` header into `${stir}` (attestation `A`, `B` or `C`), `${stir.origTn}`, `${stir.origid}` and `${stir.age}`. It does not check the signature, so trust those claims when `verstat` says `TN-Validation-Passed`.

Carriers that verify in their own network often strip `Identity` and send only `verstat`. Check a trace before writing rules on `${stir}`.

## Lists in the database

The `lists` table in the configuration suits a few dozen entries an operator edits by hand. Longer lists, and lists other systems keep, live in three tables of the analytics schema, which `./upgrade.sh <env>` creates:

| Table | Holds | Written by |
|---|---|---|
| `allowed_numbers` | Numbers never blocked: customers, partners | The API |
| `spam_numbers` | Blocked caller numbers, each with a treatment | An agent marking a spam call, the API |
| `blocked_sources` | Blocked source addresses, each with a treatment | [Fraud Detection](../fraud/README.md), the API |

Every entry has an expiry, or none for an entry that lasts until it is removed. Spammers rotate numbers, so an agent's mark and Fraud Detection's listing always expire rather than blocking whoever is given the number or address next.

`_templates/block-list.sql` reads all three in one query, so a call costs one round trip to the database. An allowed number comes first, so a spoofed or mistyped block entry never stops a customer; then the number's block, then the address's. The template is bundled in the WAR and copied to the domain's `_templates/` on first use. Add a selector to the `sip` connector that reads the `originIP` attribute into `source`, then a `jdbc` connector **before** `lists`, so the configuration's own allow list still overrides the database:

```json
{
  "type": "jdbc",
  "id": "blockList",
  "dataSource": "jdbc/BladeAnalytics",
  "queryTemplate": "block-list.sql",
  "circuitBreakerCooldownSeconds": 30,
  "selectors": [
    { "type": "attribute", "id": "listed", "attribute": "LISTED" },
    { "type": "attribute", "id": "treatment", "attribute": "TREATMENT" }
  ]
}
```

Oracle reports the columns as `LISTED` and `TREATMENT`; on MySQL or PostgreSQL use lower case. The circuit breaker skips the lookup for 30 seconds after a database failure, so an outage passes calls unscreened instead of holding each one for a connection timeout. The caller's number and address are bound as query parameters, never pasted into the SQL. A number can be rotated on every call; the address the INVITE comes from cannot.

`spam-numbers.sql` and `blocked-sources.sql`, one table each, still ship for configurations built on them. A domain that already has copies of the templates keeps its copies: an upgrade does not replace them. Copy the new ones over, or entries with no expiry are never matched.

## The block-list API

Systems outside the cluster, such as a CRM or a security team's tooling, manage the three tables over REST at `/proxy-block/api/v1`, as `numbers`, `sources` and `allowed`. The agent console and Fraud Detection write the same tables directly through the same framework code, so every writer files a number the way the lookup reads it.

| Method and path | Does |
|---|---|
| `GET {list}` | Entries in force, newest first. `?all=true` adds expired ones; `?limit=` caps the count (100, at most 1000). |
| `GET {list}/{key}` | One entry, expired or not, or `404`. |
| `PUT {list}/{key}` | Add or replace the entry. Body: `{"treatment": "tarpit", "reason": "crm:fraud-ring-7", "days": 90}`. `expires` (an ISO-8601 instant) instead of `days` sets an exact end, and `"permanent": true` sets none. With none of the three, 30 days. Answers the entry as stored. |
| `DELETE {list}/{key}` | Remove it: `204`, or `404` when it was not listed. |
| `GET check` | Why a call is blocked. `?number=`, `?address=`, `?dialed=` and `?userAgent=` return every list entry and feed indicator that matches, which list wins, and the pack and version of each indicator. |
| `GET feeds` | The packs this engine loaded or refused, with the reason for a refusal and the calls each pack has matched. |

A number is filed by its digits, and a North American number without its leading `1`, so `+1 (202) 555-0150` and `2025550150` are the same entry. An address must be an IPv4 or IPv6 literal. A block's treatment is `review`, `tarpit` or `decline`; with none, a number is tarpitted and an address declined, as the tables' defaults are. An allowed number takes no treatment. A change applies to the next call, since the lookup reads the tables on every INVITE.

The API asks for HTTP Basic credentials of a WebLogic user in the `Admin` or `Operator` group, for reads as well as writes: an entry is a caller's number and why it was blocked. Each entry it writes is marked `api:<user>`, and each change is published on the BLADE event bus as `org.vorpal.blade.services.proxy.block.blockListChanged`, with the list, the key, the action, who made it, and the entry's treatment and expiry. The API writes the data source named by `blockListDataSource` in the configuration, `jdbc/BladeAnalytics` by default; point the lookup at the same one.

## Indicator feeds

A feed is the block list's antivirus update: a pack of indicators someone else collected, signed by its publisher and loaded by every site that trusts the publisher's key. A pack can list four kinds of indicator, each with a category, a confidence from 0 to 100, and an optional expiry:

| Kind | Example | Matched against |
|---|---|---|
| `address` | `198.51.100.7` or `198.51.100.0/24` | the call's source address |
| `caller` | `1202555`, any prefix of an E.164 number | the calling number |
| `dialed` | `972505550100` | the dialed number |
| `userAgent` | `friendly-scanner` | the User-Agent header |

`dialed` entries are what make a feed worth more than a blocklist. Toll fraud runs outbound: someone takes over a trunk or a PBX and calls numbers that pay per minute. Before they sell a route they test it by dialing their own monitor phones. A honeypot sees those test calls, so a pack can list the monitor numbers, and Call Blocking can decline the next call to one before it reaches the carrier.

Each engine matches packs in memory: a lookup is a few hash probes, with no database round trip. Packs never touch the site's own tables, and an update replaces only its own pack.

A pack is signed with ECDSA P-256. The `feed` connector loads only packs signed by a key listed in its `trustedKeys`, and refuses an unsigned or altered file whole. A pack also carries its own expiry, so a site whose updates stopped arriving stops blocking on old data.

Packs live in `config/custom/vorpal/_templates/feeds/` on the admin server, and the Configurator pushes them to every engine as it pushes SQL templates. To fetch on a schedule, run the framework JAR's feed tool from cron on the admin server:

```
java -cp vorpal-blade-library-framework.jar:<jackson jars> org.vorpal.blade.framework.v3.block.FeedTool \
    fetch https://feeds.example.com/scanners.json config/custom/vorpal/_templates/feeds publisher.pub
```

It verifies the pack before writing it, and it refuses a version older than the one in place, so a mirror cannot replay an old release. A site with no internet path copies the file into the folder by hand; every engine verifies it again on load. The same tool makes a key pair (`keygen`), signs a pack (`sign`) and checks one (`verify`), so a security team can publish its own.

Run a new pack in shadow first. In the sample, every feed clause also requires `${feedBlocking} == true`, and the switch ships `false`. Until it is turned on, a matching call passes with `X-Call-Screen: watch;reason=feed-<category>` and `X-Call-Screen-Feed` naming the pack, version, kind and confidence. Count what a pack would have blocked, then set the `feedBlocking` selector's expression to `true`. With it on, the sample declines a dialed toll-fraud destination at confidence 80, tarpits other matches at 90, and challenges them at 60. The allow list is checked first either way, so a customer on it is never blocked by a feed.

## Reporting

Every decision is an analytics event: `callRouted` when the call passes or is forwarded to the challenge, the review mailbox or the tarpit, `callDeclined` when it is declined. The sample defines both with the caller, the dialed number and the `X-Call-Screen` verdict. With the event bus on (`events.enabled`, which is on wherever the domain's JMS bus is provisioned unless set to `false`) each call puts one event on the BLADE event bus, where the analytics service stores it and any other subscriber can count blocks by reason.

## Feeding the call risk score

`X-Call-Screen` is not only for people. On a call this app passes downstream, the header is the
SIP-layer read a fraud risk score wants: a screening app has already checked the caller against the
same signals (spoofed own number, invalid number, carrier verification, anonymity, call rate) that
a downstream signaling probe would otherwise re-derive. A media-tier consumer that fuses signals
(acoustic, provenance, signaling, behaviour) reads this verdict as its signaling input instead of
re-deriving it, so the two are not double-counted and the earlier, richer read wins:

- `clear` lowers signaling concern (a trusted edge looked and found nothing);
- `watch` raises it a little;
- a blocking verdict that still arrived reads as strong.

The consumer honours the header only from a trusted BLADE hop (see `blade.trustedPeers`), never
from a caller, so the verdict cannot be forged from outside. Nothing extra to configure here: the
header this app already stamps is the contract.

A passed call also carries `X-Call-Rate`, this number's per-node call rate, so the same score can
weigh call velocity as behaviour even for a call that stayed under the challenge threshold. It is
honoured under the same trust rule.

## Deploying

Build and deploy it like any other SIP service. The WAR is `proxy-block.war`, its context root is `proxy-block`, and its SIP application name is `block`, which is the name an FSMAR `next` must use. On first deploy the sample lands in `_samples/proxy-block.json.SAMPLE`. Copy it to a live config in the Configurator, then replace the sample numbers, your own numbers, and the challenge IVR's URI.

For lists too long to edit by hand, such as a CRM's customer numbers, replace the `lists` table connector with a `jdbc` or `rest` connector that sets `${listed}`. The routing does not change.

## Upgrading from the original proxy-block

The original module was a translate-and-forward proxy configured with `callingNumbers`, `fromSelector` and `defaultRoute`. That configuration does not load in this version, and a node with no loadable configuration answers `503` to every call. Rewrite it before deploying:

- A calling-number rule becomes a `table` connector keyed on `${ani}` that sets a destination variable, plus a routing clause that forwards to it.
- A dialed-number override becomes a table keyed on `${ani}:${dnis}`, placed ahead of the calling-number table.
- A rule with several `forwardTo` targets, picked at random, has no direct equivalent. Point it at a load balancer instead.

## Related modules

- [services/irouter](../irouter/README.md): the engine this app configures
- [proto/acl](../../proto/acl/README.md): IP-level allow and deny, the network-edge complement
- [BLADE](../../README.md): project home

## Maven Coordinates

```xml
<groupId>org.vorpal.blade</groupId>
<artifactId>vorpal-blade-services-proxy-block</artifactId>
```
