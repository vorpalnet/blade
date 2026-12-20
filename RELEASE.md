# BLADE Release Notes

## Unreleased (branch analytics2)

### deploy.sh refuses a versioned/unversioned swap

A dev build carries no application version; a `--prod` or customer build carries `<rev>-<build>`
(`WebLogic-Application-Version`). WebLogic cannot redeploy an unversioned application from a
versioned archive, or the reverse. `deploy.sh` (WLST engine) now checks the archive against the
running application and stops with `VERSION_MISMATCH`, naming both, before WebLogic is asked;
nothing changes. Keep each domain to one kind of build.

### The CRUD service is retired

`services/crud` moved to `retired/crud` and is no longer built or bundled in the services EAR.
Every v3 application runs the same rules from a `crud` section of its own configuration, on each
message it sends, so a CRUD service chained between two applications in FSMAR is no longer
needed. Author those sections in the CRUD editor (`/blade/crud-editor`, *Rules for* picker).

- **Before undeploying `crud` from a domain**, move its rules into the `crud` section of the
  application that sends the message, and point the FSMAR transitions that led to `crud` at
  the next application. The rule engine and `crud.json` format are unchanged, so the rules
  copy over as they are.
- Applications whose callflows still extend the v2 `Callflow` (player, test-uac, conference,
  meetings) do not run the section on what they send; a rule for those hops has to live in
  the application on the other side.
- The CRUD editor edits only an application's `crud` section now. Its `crud.json` mode,
  `CrudConfigServlet` and the preview's `/ruleSets` endpoint are gone, and the preview runs
  on the unsaved draft alone. Opened with no `?app=`, it goes to the application last edited.
- The editor's preview now has the pasted message's Request-URI. The AdminServer has no SIP
  container, so the URI came back null and every rule reading `requestURI` failed in the preview,
  though it ran on live calls.
- A customer's own `crud` service is a separate application and is not affected.

### The framework ships in the shared library: `blade-shared-3`

Application WARs no longer carry `vorpal-blade-library-framework.jar`. The framework now ships
in the WebLogic shared library beside the third-party JARs, so a framework fix reaches every
application when the library is deployed and the application next restarts or redeploys. No
application needs a rebuild to get it.

- **The library is renamed `blade-shared-3`.** The name carries the compatibility line; a
  release that breaks 3.x applications would be `blade-shared-4`, so no application binds to
  it by accident. The old `blade-shared` stays deployed for WARs built before this change,
  which still carry their own framework, until the last of them is rebuilt.
- **An application states a floor, not a version.** Its `weblogic.xml` names
  `blade-shared-3` with `specification-version` `3.1.0` and `exact-match` false. WebLogic
  binds it to the newest deployed version at or above the floor, and refuses to deploy it
  when none is, so a missing framework shows up at deploy time and not in the middle of a call.
- **Every library build is its own version.** `blade.shared.version` in the parent pom is the
  `Specification-Version`, the floor applications state; it moves only when applications need
  something a newer framework added. The `Implementation-Version` adds the UTC build time
  (`3.1.0.20261202125012`), so a library deploy never collides with one already deployed: it
  goes in beside it, and each application binds to the newest version when next deployed.
- **Unchanged contents are not deployed twice.** The build fingerprints the library's contents
  (every entry of every bundled JAR, not timestamps) into `META-INF/blade-shared.digest`.
  `deploy.sh` records the digest on each library it deploys, skips a build whose contents are
  already deployed, and after a deploy keeps the newest two versions for rollback, undeploying
  older ones that no application references.
- **`upgrade.sh`** deploys the new library version beside the old one and lists the
  applications as waiting for a restart: a framework fix changes no WAR, so step 7 has
  nothing to redeploy for it.

### upgrade.sh: a new BLADE onto a running domain, in one command

`git pull && ./upgrade.sh <env>` builds, reconciles the event bus and the analytics data
source, brings the analytics database current, and redeploys every deployed application this
build has a changed copy of, on its current targets and in its current shape. It adds
nothing, undeploys nothing and restarts nothing; what waits for a restart (a new application
router) is listed at the end. See [UPGRADING.md](UPGRADING.md).

- **The analytics database upgrades itself.** `SchemaUpgrade` (framework, `v3.jdbc`)
  connects through the domain's own `jdbc/BladeAnalytics` data source and builds the schema
  on an empty database, applies the numbered changes in `services/analytics/sql/migrations/`
  a database has not had (recorded in `blade_schema_migrations`), and replaces the views
  when their script changed. The two changes this file used to ask you to run by hand, the
  call scope columns and the UTC defaults, are migrations 001 and 002; a database that
  already has them is recognized and they are recorded, not run again.
- **It asks first.** When the database needs a change, `upgrade.sh` lists it, warns
  (live database, no undo, take a backup, a large table can hold up writes) and asks.
  `--yes` answers for an unattended run; without a terminal and without `--yes` it stops.
- **For a DBA, optionally,** `--sql FILE` writes exactly those changes in the database's own syntax
  and stops; the next run finds them applied.
- **Unchanged applications are left alone.** "Changed" is by content (`ArchiveDigest`):
  every build differs in its timestamps, and every redeploy grows an engine's metaspace.
- **`update.sh` is now `patch.sh`** (and `UPDATING.md` is `PATCHING.md`): it patches the
  OCCAS binaries, and "update" beside "upgrade" said the same thing twice.

### Call Blocking: block-list API, allowed numbers, one lookup

The block list has one writer, `BlockList` (framework, `v3.block`), shared by the agent
console, Fraud Detection and a new REST API in proxy-block.

- **REST API** at `/proxy-block/api/v1/{numbers|sources|allowed}[/{key}]`: list, read, add or
  replace (`PUT`), remove (`DELETE`). HTTP Basic, `Admin` or `Operator`, reads included. Each
  change is marked `api:<user>` and published as `blockListChanged` on the event bus.
- **Allowed numbers in the database:** `allowed_numbers` (migration 009), checked before any block.
- **Permanent entries:** `expires` may be empty (migration 010, which also renames the block
  tables' `expires_at` and `marked_at` to `expires` and `marked`, as the schema names its other
  times). The agent console and Fraud
  Detection still always set an expiry.
- **One query per call:** `_templates/block-list.sql` reads all three tables, allowed first. A
  domain that already has `spam-numbers.sql` or `blocked-sources.sql` keeps its old copies,
  which name the old columns and fail after migration 010 (the circuit breaker then passes
  calls unscreened); copy the new ones over.
- The agent console now writes expiry times in UTC, as the tables keep them; it used the
  server's own zone.

### Call Blocking: signed indicator feeds, outbound toll-fraud screening

- **Feeds:** a new `feed` pipeline connector matches the source address, caller, dialed number
  and User-Agent against signed indicator packs in `_templates/feeds/`, in memory, and writes
  `${feed}` (the category), `${feed.confidence}`, `${feed.kind}`, `${feed.value}` and
  `${feed.pack}`. Packs are signed with ECDSA P-256 and load only from keys in `trustedKeys`.
  The format, verifier and matcher are in the framework (`v3.block`).
- **FeedTool** (framework JAR): `keygen`, `sign`, `verify`, and `fetch`, which verifies a pack
  over HTTPS, refuses an older version, and writes it for the template push.
- **Sample:** the feed runs in shadow (`feedBlocking` false), tagging matches
  `X-Call-Screen: watch;reason=feed-<category>`. Switched on, it declines a dialed toll-fraud
  destination and tarpits or challenges other matches by confidence. The sample also reads
  `${source}`, `${userAgent}`, and `${caller}` and `${dialed}` in international form.
- **REST:** `GET /proxy-block/api/v1/check` says why a call is blocked; `GET .../feeds` lists
  the packs in use, refused ones with the reason, and the calls each matched.

### Admin sign-in: the session cookie is JSESSIONID

The admin applications keep their shared sign-in in WebLogic's `JSESSIONID` cookie (path `/`),
no longer `BLADEADMINSESSION`. WebLogic's SAML 2.0 service provider stores the signed-in user
under `JSESSIONID` with no setting to change it, so SAML sign-in through an identity domain
looped forever under the old name. One sign-in still covers every admin application, with
the weblogic login or the identity domain. Where the AdminServer and an engine share a host
name, signing in to one tier signs the other out; see [SECURITY.md](SECURITY.md).

Sign out after a SAML sign-in goes through WebLogic's single logout (`/saml2/sp/slo/init`),
which ends the session at the identity provider too, then back to the portal's sign-out page.
List `/blade/portal/logout` in the AdminServer's Single Sign-On Services "Service Provider
Single Logout Redirect URIs"; without it WebLogic sends the browser to its default URL instead.

`./install.sh <env> sso` (STEP 8) sets all of this up: Oracle's Identity Cloud Integrator and
the SAML 2.0 identity asserter in the realm, the AdminServer's service provider, the
single-logout return, and the identity domain as partner for `/blade/*`. Run it twice, with a
restart between. `misc/oci-weblogic-integrator.sh` registers the Integrator's client in the
identity domain. The Dashboard, Trace and the Phone now protect their pages in `web.xml` and no
longer name `OidcLoginFilter`, so they sign in the way every other admin application does.

### Trace: who sees which calls

Trace takes the dashboard's two access settings. Its `grants` say, per group, the domains,
tenants and departments whose calls it sees. Its `access` policy says who may read what was
said in them (SIP message text, a recorded call's parties, armed rules' patterns). The server
applies both to live captures, recorded calls and saved calls before anything reaches the
browser. A department sees only its own parts of a call. The grants start out as the
WebLogic admin roles seeing every call, as before. The grant model moved to the framework (`v3.access`), and
the dashboard uses it from there.

- **One access model, two jobs.** Grants decide which calls a viewer sees; the access policy
  that Recordings and Audit already read (`v3.security.AccessPolicy`) decides what may be
  read in them, as `phi:transcript`. A grant's `content` flag is gone, and a saved grant
  that still has one loads with it ignored. The dashboard and Trace policies start out
  granting `phi:transcript` to the WebLogic `Administrators`, `Operators`, `Deployers` and
  `Monitors` groups, which is what those roles saw before. That rule says `signIn: weblogic`:
  an identity domain has an `Administrators` group of its own, the cloud account's
  administrators, and a group name alone does not say which one a sign-in carries. A rule
  with no `signIn` admits either. With the Identity Cloud Integrator in the realm, an
  identity-domain user signs in through the realm too, so `signIn: weblogic` admits the
  identity domain's `Administrators` as WebLogic administrators, which they then are. A
  second default rule grants `phi:transcript` to the group `Admin` however it signed in, so an
  identity domain's `Admin` group, which the default grants already show every call, can read
  them too. A settings file that already has an `access` section keeps its own rules: add the
  rule there. A configuration that gave content
  to another group needs a rule for it: a grant naming `radiology-supervisors` with `content: true`
  becomes a rule with `groups: [radiology-supervisors]` and `permit: [phi:transcript]`. A rule may
  match a call's `domain`, `tenant` and `department`; Trace applies that per message, and
  the dashboard, which reads calls in bulk, honors only rules with no `match`.
- **Trace's troubleshooting view.** A viewer without `phi:transcript` now sees every message
  with who it was about masked instead of no text: SIP and tel user parts, display names,
  `Identity`, `Subject`, runs of 7 or more digits outside Via, Call-ID and CSeq, and every
  non-SDP body (`•••`), plus any header named in the new `maskHeaders` setting. Methods,
  status codes, hosts, ports, tags, timers and SDP stay. Trace's `access` now starts with no
  rules, so admins troubleshoot without seeing callers; a rule granting `phi:transcript` to a
  named group shows full messages. A file with its own `access` section keeps it.
- **A saved call keeps troubleshooting details only.** Timing, method or status, application
  and source line, the verdict, and the route as built when it was saved (`route.json`);
  never message text or callers' numbers. Calls saved before are trimmed when read; their
  files still hold the full text until they are saved again or deleted.
- **Every export is logged.** Trace's Download and Print each write `export:trace` in the
  access log, one event per call, before the file or page is made, and make neither when
  that fails.
- **`requireSignIn`: an app's HTTP callers must sign in, whatever its `web.xml` leaves
  open.** A new v3 `Configuration` setting, off unless `true`, applied on Publish. The
  framework's `RequireSignInFilter` asks the container to authenticate an unsigned caller
  (`request.authenticate`), so the app's own BASIC challenge answers 401. `OPTIONS` (CORS
  preflights) and the OpenAPI document still pass. For an app whose constraints leave its
  API open: proved on WebLogic with an open constraint beside a role constraint, an
  unauthenticated GET went from 200 to 401. v2 `RouterConfig` now extends the v3
  `Configuration`, so router apps gain the v3 sections (`crud`, `requireSignIn`) with their
  files unchanged.
- **Trace arms by number, for a few minutes.** Arm From or To with a number (digits match
  anywhere) for 1, 5, 15 or 60 minutes; the arm ends by itself and the calls it caught stay
  in the list. Max Calls, Call-ID, Origin-IP and other-header matches are gone, and a pattern
  that matches every call is refused. `TraceMXBean.arm` keeps its signature, its last argument
  now minutes: an app built before this reads it as a call count until it is redeployed. The
  top bar is a Live · Recorded · Saved switch and the arm strip; Print and Download sit with
  the selected call, Clear and Open file with the list; the list updates itself every 5
  seconds.
- **Trace's route is the server's, and goes everywhere the call does.** `GET
  /traces/route?call=&from=live|recorded|saved` builds the route from the server's own copy
  of the call (the page no longer posts message text), as the viewer may see it, so a
  viewer without message text gets only the far ends the timeline already shows. A GET, so
  a read-only Monitor can open it; it records the addresses the call named at the call's own
  time, so opening it again changes nothing. A line labelled RTP is the voice, from each SDP
  offer and its answer. The printable report has the route (and now opens recorded calls),
  and a snapshot carries each call's route and the map, so its Route tab works offline.
- **CORS is one live file: `blade-cors.json`.** The pages on other sites allowed to call
  BLADE's HTTP APIs are listed in `config/custom/vorpal/blade-cors.json`, edited in the
  Configurator (its own form) and copied to every server on save or Publish; each
  application reads its copy within a second, so no restart. On first start the
  Configurator creates the file, carrying over every origin `-Dblade.cors.allowedOrigins`
  named on any server, and leaves it pending until Publish. The property still works on a
  server without the file and is ignored, with a log line, once the file is there. See
  [CORS.md](CORS.md).
- **Cross-origin REST clients work.** tpcc, transfer and context open `OPTIONS` alone on
  their API paths, so a browser's preflight (sent without credentials) is no longer
  answered 401 by the container before the CORS filter sees it; every other method still
  needs sign-in. Origins match however they are spelled (case, default port, trailing
  slash), every reply carries `Vary: Origin`, only an `OPTIONS` carrying
  `Access-Control-Request-Method` is treated as a preflight, and Chrome's private-network
  preflight is granted.
- **A missing access section is the administrators'.** Each app with a policy declares it
  through one framework interface (`v3.access.AccessSettings`, and `GrantSettings` for
  grants). Settings with no `access`, or a null one, get the built-in rule: the WebLogic
  admin groups, signed in through WebLogic, may read; null `grants` show every call to the
  WebLogic admin roles and none to anyone else. A section cleared by accident never opens
  an app. An empty rule list or grant list allows nothing, and settings that never loaded
  refuse everything. Each load logs a section left to the default and any permit name that
  grants nothing (`phi:transcripts`).
- **Grants also match a sign-in's groups,** not only its roles, so a grant and a policy rule
  can name the same group the same way (`Administrators`, or an identity-domain group).
- **Trace takes the identity-domain sign-in,** as the dashboard does: `deploy.sh` adds the
  environment's `oidc.properties`, and the WebLogic login still works beside it. Trace no
  longer has a container `auth-constraint`, so arming, disarming and clearing, saving or
  deleting a call, the armed-rules list and the Source tab each check for a WebLogic admin
  role on the server, and the page leaves them out for anyone else. Register
  `<host>:443/blade/callflow/oidc/callback` on the identity-domain client
  (`misc/oci-identity-domain.sh` now includes it).
- **Logs reads the same policy.** A log line can hold a caller's number, so reading one is
  `phi:transcript` under `blade-logs.json`'s new `access`, which starts out as the dashboard's
  and Trace's default. Nothing changes until an operator narrows it: take `Monitors` out of
  the rule and a Monitor still sees the servers and file names, but each read of the lines
  is refused (`403`) and recorded in the access log.
- **The agent console scopes supervisors by grant.** `agent.json` takes the dashboard's
  `grants`: a supervisor's console shows the calls of the tenants and departments their
  identity-provider groups are granted, and a call popped to an agent by name still reaches
  that agent. With no grants every console sees every call, as before; an empty list shows
  each console only the calls popped to it. Grants are read when a
  console opens.
- **One frame for every admin application.** Each page loads the portal's `brand/shell.js`:
  the dashboard's rail of applications and services down the left (the current one marked
  with a filled tile and a bar), and the account menu at the right of the top bar with who
  is signed in, what they see, About and Sign out. Each application answers for itself
  through the framework's `blade-shell/me` and `blade-shell/cards`, under its own sign-in;
  the list goes to the WebLogic admin roles on the AdminServer only, as the dashboard's
  does. Recordings, Audit and the agent console take the shared top bar and theme too,
  without a rail. Page titles read "Page · App · BLADE", every application has an icon,
  controls an application has not styled take the shared look, and a printed page drops
  the frame. The dashboard's About moved from its pill into the account menu.
- **One set of controls in every application.** `brand.css` now carries the dashboard's
  controls at its scale (buttons in primary, secondary, danger, ghost and icon forms;
  segmented controls and tabs, chosen ones filled and bold; fields, panels, toolbars, tables,
  badges that state their word; empty, note, warning and error messages; a code block), and
  every admin application, Recordings, Audit and the agent console use them in place of
  their own. What each application keeps is its layout and the visuals only it has (Trace's
  ladder, the phone's handset, Flow's canvas, the agent console's risk scale). Tuning keeps
  Bootstrap only for its grid, switches and tooltips. Colours come from the theme tokens
  throughout, so every page follows light and dark.
- **Menus, lists, dialogs, switches and tips are shared too.** `brand.css` adds a dropdown
  menu, a pick-one list (the chosen item filled, bold and barred, as the rail marks its
  application), a dialog with its scrim (native `<dialog>` included), an on/off switch, a tip,
  a popover and its round "?", a collapsible section and a stat tile, and the applications
  use them in place of their own. Tuning no longer uses Bootstrap's form controls. Flow's
  toolbar icons follow the dark theme.
- **The Configurator no longer holds an AdminServer-only application as unpublished** when its
  configuration file is deleted: the AdminServer reads the file where it lies, so the deletion
  is already live. A deletion is pending only for an application another server runs.
- **Trace draws each call's route on a map.** A Route tab places the hops a call's headers
  name (the Via stack, Route, Request-URI, Record-Route, Contact, the API client and the REST
  hosts it called) on the dashboard's network sites, with numbered lines in the order the call
  took them. The sites stay the dashboard's: `NetworkSite` and `SiteAddresses` moved to the
  framework (`v3.net`), and the map base, D3 and the atlases moved to the portal
  (`/blade/portal/lib/`), which now serves `/lib/*` without sign-in like `/brand/*`.
- **The maps locate addresses no site claims.** Every address the Network map or Trace's
  Route tab meets that no configured site claims is recorded in a new analytics table,
  `BLADE_NETWORK_ADDRESS` (migration 005, run by `upgrade.sh`), and located: a private
  address at the site of the server that saw it, a public one from DB-IP's free geo-IP
  file (`geoIpFile`, downloaded into `<domain>/geoip/`). Both maps draw them at their city,
  named "(located)"; configured sites still claim first.
  Each located address also records the network that owns it (DB-IP's ASN file) and its
  reverse DNS name (migration 006), and a place in Trace's Route tab opens a card with
  them. `install.sh <env> geoip` fetches both geo-IP files; `upgrade.sh` refreshes them
  monthly.
- **Recordings is one screen.** A compact search (words said, the days, a number; the rarer
  filters folded under "More filters", opened when one is in use), the latest calls on arrival
  as a list to pick from, and the record beside it with its transcript filling the panel.
  Audit shows a refusal or a failed read in place of the log, and says when a day is empty.
- **A sign-in that lost its session starts again.** When the application was redeployed or
  sat idle while the browser was at the identity domain, the return used to stop on "login
  state does not match"; it now starts the sign-in again, once, and lands where it was going.
- **Sign out of every admin application at once.** The dashboard's "Sign out" now ends at
  the portal's `/logout`, which ends every session the browser holds on the AdminServer
  (WebLogic's `ServletAuthentication.invalidateAll`): the admin applications share one
  session cookie, so ending one application's session used to leave the rest signed in.
  An identity-domain sign-in goes by way of `/oidc/logout?then=/blade/portal/logout`, which
  ends the identity domain's session with the ID token first, so the next visit asks for a
  password. `then` takes only a path on the same host. Engine-tier applications
  (Recordings, Audit, the agent console) keep their own sign-out.
- **The shared login page shows its mark again.** It linked the retired white VorpalBoy,
  which every server answered with a 404; it now uses the light purple one. Each admin
  application picks this up when it is next built and deployed.
- **Pages revalidate after a redeploy.** Every admin and proto application that serves pages
  declares `RevalidateFilter` (`Cache-Control: no-cache`), so a browser asks before reusing
  a cached page or script and never pairs a new page with an old one.
- **Traced messages carry their call's scope.** Each step records the call's tenant and
  department, or the server's `blade.tenant`. Live steps need applications built on this
  framework.
- **The flight recorder keeps the call's parties.** From, To and P-Asserted-Identity, once,
  from the first INVITE. `v_call_traced` gains `call_from`, `call_to` and `asserted` in all
  three dialects; `upgrade.sh` replaces the views. Recorded calls can be searched by number,
  by a viewer the policy lets read every call they see.
- **Recorded calls are searched on the server,** by time, finding, fault, application, far
  end, number or Vorpal-ID, 50 records a page.

### Requests that overlap on a call each get their own answer

- **Each relayed request gets its own answer.** A B2BUA kept the callback for a relayed request
  under its method alone, so two NOTIFYs open at once on one dialog shared it: the answer to the
  first went upstream as the answer to the second, and the first was never answered. A transfer
  whose target failed at once lost its final NOTIFY this way. Callbacks are now kept by method
  and CSeq (`Callflow.responseCallbackKey`); an INVITE keeps one per dialog.
- **Only an INVITE or UPDATE waits for another transaction.** The glare guard answered 491 to
  any in-dialog request that arrived while another was open, so a relay dropped the second of
  two DTMF INFOs sent back to back, and an INFO sent during a re-INVITE. RFC 3261 holds only
  INVITEs to one at a time. Now only an INVITE or UPDATE waits or opens protection
  (`Callflow.carriesOffer`); INFO, MESSAGE, OPTIONS and the rest pass. A request that arrives
  between our 2xx and its ACK is still parked and replayed in order.
- **Answering an INFO no longer releases an open re-INVITE.** Any final response cleared the
  dialog, so a 200 to an INFO or a keep-alive OPTIONS let a crossing re-INVITE through while
  ours was still open. Only a final response to INVITE, UPDATE, REFER, NOTIFY or BYE clears it
  now (`Callflow.releasesGlare`).

All three were shown on a running domain through a B2BUA with SIPp, before and after.

### Telling one 503 from another

A 503 now says why, as far as BLADE can know:
- **The options app's "Busy" names the queue and how full it is,** `503 Busy (transport 86%)`, and
  the app publishes both SIP work-manager queues as a `SipQueues` MBean.
- **The dashboard's Servers panel has a queue column:** the fuller queue's share of the depth at
  which OCCAS answers every request 503 itself, marked busy at the options app's line and full at
  100%. A server whose queue is full is down on the Traffic map, with the reason.
- **Requests OCCAS refused itself are counted.** The column also reads the SIP transport's own
  `MessagesRejected`; when it rises between reads it shows "N refused", because the queue was
  full a moment ago even if it has drained since.
- **Refusals keep the reason phrase the server wrote.** The map's "server failures" and the
  refusals no site claims show `503 server unavailable "Server Busy"`, not only the dashboard's
  own meaning of the code.

### Engines refuse new calls before the SIP queue fills

When a SIP queue fills, OCCAS refuses every request, including the BYEs that would drain it. The
options service now refuses new calls first, through OCCAS overload protection, while calls
already up carry on:
- **One number decides: how slow the engine may get.** The container times every SIP message from
  socket to finish, queue wait included. When 90% of the last second's took `refuseMillis` (100 ms)
  or more, the engine refuses new calls for at least 10 seconds, and takes them again below half of
  it. One problem is raised per episode, cleared after 30 seconds of taking calls. Nothing to tune to
  the hardware, since a faster engine works the same queue off sooner. It lives in `options.json`
  under `overload` and changes in the Configurator without a restart.
- **Pings turn load balancers away first.** At half of `refuseMillis` the options ping answers
  `503 Busy (latency 60 ms)`, so a pinging load balancer moves new calls elsewhere and OCCAS never
  has to refuse an INVITE. That needs a ping interval of seconds, not proxy-balancer's default 60.
- **`blade-overload.jar` hands the verdict to OCCAS.** It goes in `<domain>/lib`
  (`./deploy.sh <env> blade-overload.jar --domain-lib`), and `./install.sh <env> overload` names
  its collector in `sipserver.xml`; a new domain gets that part already. A verdict lasts seconds
  unless renewed, so a stopped options service never leaves an engine refusing.
- **Warnings before the queue fills.** Garbage collection over a quarter of the time, an old
  generation still full after collection, and call-state lock failures raise warnings. They never
  refuse a call.
- **The dashboard shows each change.** A refusal is a problem and a cause a warning under Issues,
  both stored by analytics with the other operations events; the Servers panel reads `refusing`,
  and an engine over the line without the JAR or the `sipserver.xml` part says so.
- **Framework: `Problems.warn`** raises a warning the way `Problems.raise` raises a problem.

### proxy-balancer retries only what another endpoint could fix

- **`health.failoverOn`** (default 408, 502, 503, 504) decides which INVITE responses move a call
  to the tier's next endpoint and then the next tier. A 404, 486, 500 or a challenge goes straight
  back to the caller instead of being asked of every endpoint in turn. The hunt inside a tier used
  to move on for any 4xx or worse.
- **`health.markDownOn`** (default 503, 408) decides which take the endpoint out of service. A 408
  counts only when nothing came back and the container made it, so a dead endpoint is out after
  its first silent call instead of at the next ping, while one that answered 408 stays in.
- **Parallel tiers race properly.** A 2xx that arrives after the winner (two branches answering
  together, or one answering as our CANCEL reached it) is ACKed and ended with a BYE instead of
  leaving that callee on a silent call. A 6xx ends the race. When every branch fails, a definite
  failure answers over a retryable one, instead of whichever arrived last. Only the first branch's
  early-media SDP reaches the caller. A cancelled branch's 487 no longer counts as a failed attempt.
- **A 503 goes upstream as a 500,** without the endpoint's Retry-After, and nothing routable is a
  500, so the caller's load balancer does not back off a healthy engine for a route's refusal.
- **Framework:** the v3 `Callflow.sendRequestsInSerial` takes an `Advance` rule for which final
  responses move the hunt on, and the new v3 `sendRequestsInParallel` race takes one for which
  failures are retryable; the v2 versions are unchanged.

### A second callee answering is ended, not left hanging

When a forking proxy downstream (a carrier, an SBC, or a passthru parallel tier) sends one INVITE to
several callees, every B2BUA application now handles the early dialogs it gets back. Each one
reports to the callflow; the first 2xx is the call, and any later 2xx is acknowledged and ended with
a BYE (RFC 3261 section 13.2.2.4). Before, the second early dialog took over the INVITE's callback
and the first was discarded, so a callee answering on it was never acknowledged and kept resending
its 200, while the application logged two NullPointerExceptions. Proven on the rig with two callees
answering at once. Applications get it when rebuilt.

### Passthru really leaves the call: it is a proxy now

`session.passthru` used to keep the application as a B2BUA and copy each end's Contact onto the
other. It never worked: the servlet API refuses both Contacts, and the container puts its own host
and port on every 2xx a dialog's end sends, so the caller's ACK and BYE always came back to an
application that had already let go, and the far leg hung until its no-ACK timer. Now, for an
initial INVITE, the v3 `sendRequest`, `sendRequestsInSerial` and `sendRequestsInParallel` proxy the
caller's INVITE without Record-Route, one branch per request, and the container does the forking.
Proven on the rig: the ACK and BYE go caller to callee directly, through a serial hunt, a definite
failure that stops it, a next tier, a parallel race, a caller's CANCEL, and between two B2BUA
applications.

- **The callbacks are the same.** The per-branch observer sees every response, the completion
  callback gets the 2xx or the failure the caller would get, and a next tier started from inside
  it joins the same proxy before the caller hears anything.
- **The container answers the caller,** so a callflow checks `isPassthru()` before relaying or
  answering itself: a response the application makes for a proxied request joins the proxy as a
  branch of its own. `proxy-balancer` does.
- **Proxy rules apply to a parallel tier:** every 2xx is forwarded and the caller ends the extra
  one, and every branch's early media reaches the caller. A 503 still reaches the caller as a 500:
  the container converts it, as RFC 3261 section 16.7 asks of a proxy.
- **A passthru call gets the right outcome on the dashboard.** The call record sees the responses the
  container forwards to the caller, so the flight recorder no longer judges a passthru call one this
  application never answered. The framework reports what the proxy sees: an answer is `callAnswered`
  and `callCompleted` (the application's part ends there, and it never sees the hang-up), a caller's
  CANCEL is `callAbandoned`, and each refused leg is recorded as for any other application. So a
  passthru call reads completed, declined, failed or abandoned. Its length is still the application
  session's, not the call's, as for any proxy.
- **The baseline fan-out signatures take the same path.** A v3 callflow calling the four-argument
  `sendRequestsInSerial` or `sendRequestsInParallel` proxies too under passthru; without passthru
  they behave exactly as before. `proxy-registrar`, whose sample turns passthru on, now checks
  `isPassthru()` like `proxy-balancer`, and leaves the call after forking to the registered
  contacts.
- **A serial hunt under passthru behaves as it does as a B2BUA.** The container's own sequential
  proxy ended a destination that rang past its timeout with the callee's 487: the hunt's last
  destination timing out gave the caller a 487 it never asked for, and a next tier never started.
  BLADE now hunts one destination per batch, times each one itself, and treats a timeout as a
  408, so it fails over and the caller hears a 408.
- **A callee that answers as the hunt gives up on it is ended.** When a serial hunt's timer
  cancels a destination and its callee answers anyway, the 2xx is ACKed and ended with a BYE.
  Both hunts, v3 and baseline, used to ignore it, leaving that callee on a dead call.
- **Each parallel batch gets its own timeout.** The container times a parallel proxy once, as a
  whole, so a second batch would have had only what the first left. BLADE times each batch and
  cancels only its branches; a next tier then starts at once, while they finish.

### The balancer's health page is retired; the dashboard shows it

`proto/balancer` (`blade-balancer.war`, `/blade/balancer`) moved to `retired/`. `proxy-balancer`
now keeps the 503 an endpoint answered, reason phrase and all (`refused` in its health MBean),
instead of folding it into a plain down. It was never a
balancer: it showed `proxy-balancer`'s `EndpointHealth` MBeans, which the dashboard already reads
for its Traffic map. What the dashboard lacked it now has: an endpoint that answered 503 is a
warning that says so, with the reason phrase it gave ("refused: 503 Draining"), and how long until
calls go back to it, not a failed ping; each endpoint carries the
calls the engines offered it and how many failed over; and an endpoint no site claims is listed
under the map instead of vanishing. Undeploy `blade-balancer` from a domain that has it.

### The dashboard is an admin application

`proto/dashboard` moved to `admin/dashboard` and into `blade-admin.ear`
(`vorpal-blade-admin-dashboard`). The WAR, its context root `/blade/dashboard` and its target,
the AdminServer, are unchanged; a domain that deploys it loose keeps deploying it loose, from
`dist/admin/`.

### Every table in the analytics database comes from upgrade.sh

The call catalog's tables and the block list (`spam_numbers`, written by the agent console and
read by proxy-block) used to be created by the applications themselves, or for the block list by
hand from `proxy-block/sql/spam-numbers.sql`, now gone. They are now in the analytics schema and
migrations `003-call-catalog` and `004-block-list`, for Oracle, MySQL and SQL Server. A database
where the applications already made them is recognized and the migrations are recorded, not run.
The applications only check the tables are there; the catalog still makes its optional full-text
index. `SchemaUpgrade` takes `--module <dir>` for applications built outside BLADE, and
`upgrade.sh` passes each directory named in the profile's `upgrade.sql.modules`.

### The call catalog starts idle without an archive reader

`blade-catalog.war` used to refuse to start when no recording archive reader was installed,
which the public WAR never has; deployed in an EAR, that failed every application beside it.
It now logs one warning, does not subscribe, and indexes nothing. It has a README.

### A development domain on Windows, through WSL2

`install.sh` runs unchanged in WSL2, which is Linux. `./install.sh <name> wsl` sets up the
three things that differ: systemd on, mirrored networking so softphones on the PC and the LAN
reach the engine at the PC's own address (WSL's NAT forwards no UDP), and Hyper-V firewall
rules for SIP and the consoles. The scan and preflight warn about a checkout under `/mnt`,
systemd off, NAT, and too little memory. See [INSTALLING.md](INSTALLING.md#windows-for-development).

### Oracle, MySQL and SQL Server, everywhere

Every part of BLADE that keeps data in a database now runs on all three. Analytics and the
dashboard already did; the call catalog, the recordings search, the agent console's caller
history and block list, and the meetings' caller memory were written in Oracle's SQL and now
use plain SQL, with the few real differences (paging, column types, the full-text index)
taken from the framework's `v3.jdbc.Dialect`, which reads the database from the connection.

- **The catalog's full-text search** uses Oracle Text on Oracle and a FULLTEXT index on
  MySQL. SQL Server's full-text search is a separate server component, so there a search for
  words scans, which is correct and slower; the log says which it is.
- **The dashboard on MySQL** failed every report that reads a time through an aggregate:
  MySQL's driver returns a `DATETIME` as a `LocalDateTime`, which the UTC converter did not
  accept. It does now.
- **The dashboard's database size** (Health) now reads MySQL's and SQL Server's catalogs as
  well as Oracle's.
- **`Oracle-database-schema.sql` runs in SQL*Plus.** Blank lines inside three CREATE TABLE
  statements ended them early there; they are comment lines now.
- **`retention.sql`** has the SQL Server deletes.
- **The SQL Server data source** (`install.sh`, `notes/configure-mssql.py`) uses DataDirect's
  non-XA driver, `weblogic.jdbc.sqlserver.SQLServerDriver`: the data source commits in one
  phase, and the XA class it named before contradicted that. `configure-mssql.py` and
  `configure-mysql.py` now target the AdminServer as well as the engine cluster, as
  `install.sh` and the Oracle script already did; the dashboard reads the data source there.

Proven against Oracle Database 23ai, MySQL 8.4 and SQL Server 2022 (with Microsoft's driver
and with WebLogic's own DataDirect driver), each built from the shipped scripts: every
dashboard report in four scopes gives the same output on all four, and the analytics write
path passes on all three. Both checks are opt-in tests anyone can repeat:
`ReportsOnDatabaseTest` (dashboard, `BLADE_REPORTS_URL`) and `AnalyticsWritePathTest`
(analytics, `BLADE_ANALYTICS_URL`, which replaces `BLADE_MSSQL_URL`).

### Analytics: a call ends when the application holding it is gone

A call row ended only when an application sent its stop, so an application that was
undeployed, crashed, or went down with its server left its calls open for good, and every
"never closed" count carried them. The analytics service now ends them itself: when an
application instance stops, at its stop; when a new instance of the same application starts
on the same server, every earlier instance's open calls end at the earlier one's stop, or at
the new start if it never sent one. A call a later application still holds is corrected
when that application sends its own stop.

### Outcomes: declined, failed, and dropped calls

A call now ends one of five ways on the dashboard, good to bad: completed, abandoned, declined,
failed or dropped.

- **Declined and failed are told apart** by the leg the call was refused on, which the framework
  already records (`branchFailed`, with the status and the address that answered). Failed is a call
  that could not be put through: nothing answered the INVITE (the container's own 408 or 503, or an
  INVITE never sent), a server error (5xx), or a refusal on credentials (401, 403, 407). Every other
  refusal is the callee declining. A call from before those records reads as declined.
- **Dropped is a call whose signaling a bug stopped relaying.** A new framework event,
  `org.vorpal.blade.call.dropped` (`callDropped`), is published when a B2BUA's application session
  expires with its legs in a state no ordinary ending leaves: an INVITE still without a final
  response, or one leg up after the other hung up. It carries each leg's role, dialog state and
  whether an INVITE on it is still open, so the event names what went missing. No timer is added:
  the container's own expiry is the clock, so a dropped call is reported when its session expires.
  A call the caller abandoned after the same application had seen the callee answer, or refuse
  with anything but the 487 a cancel causes, is dropped too: the answer never reached the caller.
- **Operations "Recent" lists each dropped call** with its legs as they stood.

Applications publish `callDropped` once they are rebuilt with this framework; the analytics service
persists it once it is redeployed with it.

### Framework: a flight recorder for every call

Every call's SIP messages are now recorded from its first INVITE, small and in memory: the time,
direction, leg, method or status, CSeq and the far end's host and port (never a phone number or a
header). A call that ends well is let go without a trace. A call that went wrong is written out as
one event, `org.vorpal.blade.call.traced` (`callTraced`), with its messages and a verdict, so a
complaint about a call that "disappeared" days ago has its evidence already in the database.

The verdict says which side let the call down. Downstream: a request sent that never got a final
response (`silent`); the container answering for a server that never did (`timeout`); `forgot`
(481, the server no longer knew the dialog); `error` (5xx); `credentials` (401, 403, 407). This
application: a request received that it never answered (`unanswered`, which also catches a caller
who gave up on an answer that never reached them), or a BYE it never passed on (`unrelayed`). A
refused leg the call recovered from is no fault; a callee declining is no fault. A dropped call is
written out whatever its verdict.

**Trace shows them.** The Trace app's **Recorded Calls** reads them from the analytics database
and draws each on its usual timeline and sequence diagram, with the verdict on top;
`traces.html?call=<Vorpal-ID>` opens one. The dashboard's dropped calls (Operations "Recent") and
its Failed and Dropped outcome bars open Trace in one reused window: the first of the dashboard's
links to the app that can explain a problem.

The recorder holds at most 20,000 calls per application per server, in that server's memory: a
call that fails over starts a new record. It hooks where every message is drawn on the log's
sequence diagram, so every callflow, v2 or v3, is recorded at any log level.

### Dashboard: detail left to right, Live, and a look back at any time

The board reads left to right from "does it work" to "what went wrong", and a click narrows
what is to its right. A server narrows Traffic and Operations; an hour on a Traffic chart, or a
cell of the weekday grid, narrows Operations to that time; an outcome narrows Applications and
Calls; an application narrows Calls. Each narrowed panel shows a chip with a ✕, the headline
numbers never narrow, and the choices live in the page's address, so Back undoes a step and a
link reproduces the view. Domains are chosen in Servers; the domain list in the top bar is gone.

The range is Live (the last hour, by the minute, the default), a number of days, or a custom
start and end. Charts cut it into minutes, quarter-hours, hours or days by its length. Servers
over a past range shows each server's peaks and restarts from the minute samples. The lower
right panel is now Calls: the calls themselves, newest first, each opening in Trace, with risk
as a tab.

Operations has a past now. The operations events (an endpoint, remote service or trunk down
and back, a problem raised and cleared, a queue's busy minute) are persisted, with short names
of their own (`endpointDown`, `trunkFailed`, `queueDepth`, ...), and read through a new view,
`v_ops_events`, in all three dialects. The analytics sink stores an operations type when the
framework marks it persisted, without a domain having to declare it in `events.json`; this also
makes the configuration events of the last release reach the database. Registrations, presence
and SIP refusals stay on the bus only.

### Dashboard: why the calls went wrong

Applications has a Causes tab: what the flight recorder found on the range's bad calls, grouped
into causes, most calls first. A cause says whose fault it was (DOWNSTREAM, a server the call was
sent to, or the application's name) and what went wrong, in Trace's words: "10.20.1.7:5060
failed: 503 to the INVITE". It follows the outcome chosen in Outcomes, and clicking a cause
narrows Calls to its calls. Read through a new view, `v_call_traced`, in all three dialects,
and a new report, `calls.causes`. It needs the SIP applications built on the flight recorder.
A proxy such as iRouter reports where it sent a call, never how the call ended; Outcomes now
counts such a call by the flight recorder's verdict, as failed (or dropped), instead of leaving it out.

### Dashboard: can the board be trusted?

Servers has a Bus tab: how fresh the newest stored event is (BEHIND after five quiet minutes, while
every server samples itself each minute), each durable subscription with its consumer and what
waits for it, and every event parked on the error queue, with its type, subject, server and time.
An operator with the WebLogic Admin or Operator role deletes them there. Parked events are never
replayed: one does not say which subscriber failed it, and a replay reaches every subscriber. The
analytics service raises a problem, under Operations › Issues, the moment it cannot store a type,
naming the types and the database's own message; it clears when that type stores again.

### Dashboard: is every application deployed and current?

Servers has an Apps tab, read live from the domain runtime: each application's WebLogic state on
each server (ACTIVE, or stuck PREPARED, or FAILED), and the framework build it carries, from a new
`FrameworkVersion` on its Metrics MBean (version, build mode and build time, so two dev builds
differ). An application not ACTIVE, or built with another framework than most on its server, is
listed first and marked. Each server shows its metaspace and classes loaded, and RESTART
RECOMMENDED once metaspace has grown past `metaspaceGrowthPercent` (25 by default) from its first
minute sample after the server started: every redeploy loads an application's classes again, and
what old deployments hold is freed only by a restart. The minute samples now record metaspace and
classes loaded (`metaspaceMb`, `classesLoaded`), and every artifact's manifest carries
`Implementation-Version`.

### The dashboard replaces the portal

The server's bare address and `/blade/portal/` now land on the dashboard. A rail down its left
lists every other admin app and every service deployed, names always under the icons, with a
hover that says what each does. Nothing is hidden by grants: knowing an app exists is how a
person asks for access. An admin app that refuses someone signed in now shows a page naming
the WebLogic roles that open it, with links back to the dashboard and to sign in as someone
else, instead of a bare "Forbidden" (`denied.jsp`, single-sourced beside the master login
page). A service opens in the Configurator. The dashboard is not in its own rail: its brand
pill opens an About panel instead (version and build date from the WAR's manifest, the server,
WebLogic and Java versions, copyright and license). Every icon is drawn in the rail's own ink, so none relies on colour; an app without
an icon shows a plain window and a service a plug. Trace, Phone and the dashboard have new
outline icons. The portal application stays deployed: it serves the login page, the brand
assets, the editor kit, the card list, the deployment inventory and the service pages.


### Every admin app takes the dashboard's look, light or dark

Every admin app now uses the dashboard's top bar: the splotch and the app's name in one
brand pill, then the app's pages as a segmented row. A switch at the right of the top bar
picks light or dark, and the choice holds in every admin app on that browser. Until someone
picks, the theme follows the computer's own setting. The purple photograph behind the apps
is gone; it stays only behind the login page, whose glossy black panel is unchanged. Printed
reports always come out light. The Configurator's own theme picker (Light, Dark, Midnight
Blue, Warm Sand) gave way to the shared switch, and its editors follow it. The splotch
returns to the dashboard rather than the retired portal page.

The admin apps' overview pages (a hero and a deck of cards that only pointed onward) are
gone. Each app's address now opens its working page (the Configurator opens its editor, Logs
its viewer, Trace its traces), and the pages the cards led to are tabs in that page's top
row: Documentation, Feature Reference, API Contract, Troubleshooting and the like.

The rail opens an application that runs on the engine tier (Audit, Catalog, Recordings) at the
engine tier's own address, from the dashboard's new `engineBaseUrl` setting (the API Explorer
has the same one). Before, those links went to the admin address, where nothing serves them,
and landed back on the dashboard. The server's default application now redirects only the bare
address (`/`, `/blade`) to the dashboard; any other unowned path answers 404 with a page that
says so.
### Dashboard: notices, finding a call, headroom, the database, and the diagnosis path

- **Notices.** A problem raised or cleared (an application's, a certificate near expiry, events
  parked on the bus), an endpoint, trunk or remote going down or coming back: POSTed as JSON to
  each webhook and emailed to each address in the dashboard settings (`notify`), on the change
  only. SMTP is set in the settings, its password encrypted at rest.
- **Find a number.** Calls takes a phone number as the complaint gives it and lists that number's
  calls in the range (caller, callee, ANI or DNIS, matched on the last ten digits), each opening
  in Trace. Needs the content grant. The number travels in a header, never the address, and the
  audit records that a search happened, not the number.
- **Servers › Headroom.** Each server's busiest minute in the range (new calls a second, calls
  held, heap, CPU) against what one engine was measured to carry (`capacityCallsPerSecond`,
  `capacitySessions`, set after a load test). NEAR CAPACITY past 80%.
- **The database.** Servers › Bus says how big it is, how many events it holds, how many more a
  day, and how far back it reaches; nothing deletes old rows yet.
- **Usual rates.** Each outcome's share beside its usual one: the same hours of the same weekday
  over the four weeks before (windows of a week or less). A bad outcome at twice its usual share
  and five points over reads UNUSUAL.
- **The onset.** Operations › Changes opens with when the range's calls began going wrong and the
  change just before it, within the hour.
- **Refusals before any application.** Applications › Causes lists, from the servers' samples,
  what the container refused and what the App Router could not route; no call record exists for
  these, so they are counted, not listed.
- **Stuck threads.** While a server counts any, the dashboard reads its thread dump and raises
  each stuck thread under Issues with how long, its state and the first frames of its own code.
- **Trace: Copy as text.** A recorded call's verdict, steps and surroundings as plain text, for
  a ticket or a carrier.

### Dashboard: trunks, downstream servers, sends, configuration and certificates

- **Operations › Trunks.** Each trunk a gateway registers, per server: its state at the end of the
  range and since when, how often it registered and failed, and its last failure in words (401 is
  credentials refused, 403 the account, 404 an account the registrar does not know). Down, or
  failing and coming back, is marked FLAPPING and listed first. Registering again with no failure
  is the gateway restarting, not a flap.
- **Applications › Downstream.** Each server the calls were sent to that the flight recorder found
  failing them: how many calls, what went wrong (`error 3`), the statuses it answered. A click
  narrows Calls to its calls (`peer=` in the address, like `cause=`).
- **Servers › Bus, publishing.** Events published in the last hour, sends the bus refused, and how
  long a send held the publishing thread (the framework now times `MessageProducer.send` as
  `events.publish.time`). An application refused or averaging a millisecond or more is listed.
- **Servers › Apps, configuration.** Whether each application runs the AdminServer's file for it:
  every value the file sets must be the value it runs (its defaults do not count, a list matches
  by `id` or `name`, a hidden secret agrees). `differs at <path>` is a push that failed, a file
  edited by hand or an application that never reloaded; `does not know <path>` is a setting the
  application has no field for.
- **Servers › Apps, certificates.** The certificate every HTTPS and SIP-TLS listener presents,
  read from a handshake once an hour (no keystore opened), with the days left. Inside
  `certificateWarningDays` (30) it is raised under Operations › Issues, cleared once renewed.

### Events about no call now name their publisher

An event that is not about one call (a configuration saved or pushed, a trunk registering, an
endpoint or remote going down, a problem raised, a queue's minute) now carries the publishing
application, domain, server and start time beside its own fields, as a call's events always have.
The analytics service files every event under the application that published it; without a name
the insert failed and the bus parked the event on its error queue, so none of these had ever been
stored, and the dashboard's Changes showed restarts only. Subscribers see four more fields; the
generated payload classes ignore fields they do not know.

### Trace: around a recorded call

A call opened from the dashboard shows, under its verdict, what surrounded it: the server that
minute (state, heap, CPU, stuck threads, requests refused), how many calls went wrong the same
way in the 12 hours either side (a link opens the dashboard narrowed to them), the changes in the
hour before, and the application's log at that moment with the Vorpal-ID searched for. It reads
the dashboard's reports; without the dashboard only the log link shows. A proxied call's ladder
now keeps both far ends: iRouter's caller and callee share one SIP session, and the callee's
side used to be drawn at the caller's address.

### Dashboard: every problem opens the app that fixes it

The board only shows problems; now each one opens, in a window of its own, the admin app that can
explain or fix it, already at the call, log, file or minute:
- a dropped call opens Trace at that call; the Failed and Dropped bars, the calls recorded in the
  board's range;
- a remote cut off or a failing trunk opens Logs on that server, at that minute, with the remote or
  gateway searched for; a server's name opens its server log, and its stuck threads the
  container's stuck-thread warnings (BEA-000337);
- a configuration saved or pushed opens the Configurator at its application.

Each app declares what it opens in an `opens.json` beside its pages, and the board finds the apps
from the portal's card list, so an app that is not deployed gives no link. Logs and the
Configurator, which can show themselves embedded, also get a **peek** button: a drawer beside the
board, with "Open in its own window" at the top. An app opened from the board links back to it.

**What changed, day by day.** A Changes tab in Operations lists each day of the range, newest
first: which servers and applications restarted, which configuration files were pushed or saved.
Hovering a day lists every change with its time. Configuration changes are now
persisted (`configSaved`, `configPublished`) and read through a new view, `v_config_changes`, in
all three dialects.

**Applications can raise problems.** `Problems.raise(key, summary, open)` in the framework puts a
problem under the dashboard's Issues with a link to the page that fixes it, until
`Problems.clear(key)`; the dashboard needs no change for a new kind of problem.

**Logs opens at a moment** (`?server=&app=&at=&q=`), choosing the rotated file that holds it and
marking the line, and reads log times in the servers' zone, whatever zone the browser is in.
**Trace** fills in a rule for "the next call like this" from a recorded call, or from a link; you
press Arm.

### Listener: a refused call reaches the caller

A call the listener anchored that the callee refused (busy, not found, no answer) never
reached the caller: the listener holds its callflow while the media server prepares an offer,
and the hold was still in place when the refusal came back, so the caller kept its 100 Trying
and every application upstream waited too. The listener now sends the refusal itself.

### Player: the call lifecycle

The player now publishes `call.started`, `call.answered` and one end (`call.completed`,
`call.abandoned`, `call.declined`). It answers calls itself rather than through the B2BUA
callflow, so it never had them, and analytics counted its calls without a start, an answer
or an end.

### Dashboard: the network map

Traffic has a **Network** tab: the sites in the new `sites` setting placed where they are,
with a line from every inbound site (an SBC or carrier edge calls arrive from) to the
cluster, and from the cluster to every downstream site (servers calls are sent to). Each
site and line takes green, amber or red, and a shape that says the same:
- a downstream site's health is the proxy balancer's OPTIONS pings to its endpoints (live,
  from every engine), a gateway's trunk registration failing, and the legs its servers
  refused within `networkWindowMinutes` (15), sorted by who has to act: equipment failing
  (408, 500, 502, 503, 504; amber, red at `networkFailingCalls`, 3), configuration refused
  (404, 403, 484, 488, routing loops, identity and STIR/SHAKEN refusals, 607 and 608; amber),
  and callees saying no (480, 486, 600, 603; shown, never coloured). Challenges, cancels,
  glare and session-timer renegotiation are part of a working call and left out;
- an inbound site's is when it last sent a call; with `quietMinutes` set, a site silent that
  long turns amber;
- this domain's servers are read live, as on the Servers panel.

A site's addresses are host names, IPv4 addresses or CIDR blocks; a host name also matches
what it resolves to. Sites that overlap on the map share one mark, and clicking it zooms in
on every server there. A balancer site with coordinates is added for it. Addresses no site
claims are listed under the map, so an unknown peer shows up.

Two facts are new in the framework. The first application a call reaches records the
address its INVITE came from as an `origin` call key, beside the caller's area code as an
`area` key (never the number, `P-Asserted-Identity` first, then the From). A new event,
`branchFailed`, records every final failure on a leg a call was sent down, whatever sent it:
a proxy's branch, an endpoint the balancer tried, a B2BUA's callee leg, or the response the
container gives for a server that never answered. It carries `status`, `reason`,
`destination`, `responder` and `retryAfter`; an INVITE the transport could not send at all
(a refused TCP connection) is recorded too, as the 500 the framework answers, with the reason
`not sent`, and the map reads it as the server unreachable. `v_call_routing` gains `reason`,
`responder` and `retry_after` for it: re-create that view before upgrading the dashboard.
Calls reach the map once the applications they pass through run this framework. It is all v3:
`v3.net.CallOrigin` (the two keys), `v3.net.Legs` (the failed legs), `v3.net.Remotes`.

The area-code map moved off the board to the Call volume report ("Where callers are"),
coloured by `healthyPercent` (90) and `unhealthyPercent` (60). The area-code table
(`vorpal/geo.js`) moved from the agent console into the framework JAR, which serves it to
every application at `<context-root>/vorpal/geo.js`.

### Dashboard: databases, the event bus and outbound services on the network map

The network map now shows the equipment a call depends on besides SIP:
- **Connection pools.** A site can name the datasources whose database is there
  (`datasources`; a datasource whose JDBC URL names a host is matched by address). Each pool
  is read live from every server: down when suspended, unhealthy or shut down; amber when
  overloaded, when requests wait for a connection, or when a reserve or reconnect failed in
  the last `networkWindowMinutes`. The Servers panel's JDBC tab gains the pool's state,
  failures and last failure.
- **The event bus,** as the broker sees it: a durable subscription with no consumer
  (receiving nothing) is down, a backlog of a thousand or anything on the error queue is
  amber. Shown on the cluster site.
- **Outbound services.** A new framework class, `Remotes`, records every call an application
  makes off the SIP path: the iRouter REST, JDBC and LDAP connectors, OAuth token fetches,
  the sign-in provider and a lost media session, per remote (calls, failures, failures in a
  row, the last failure). Each application exposes it as the MBean
  `vorpal.blade:Type=Remotes,Name=<application>`; a site claims a remote by its host or its
  datasource. A circuit breaker opening or closing publishes `remote.down` / `remote.up`;
  Operations "Issues" lists the breakers open now, read live from the applications so a
  redeploy cannot leave one listed for good.

Every dashboard panel that reads the analytics database (Traffic, Outcomes, Applications, Call
risk) names the range it covers beside its title, such as `last 7 days`. The range buttons in the
top bar set it for the whole board. Live views (Servers, Operations, the network map) carry none.

### Network agent: failures in code that does not use the framework

`blade-agent.jar` (`libs/network-agent`, in `dist/lib`) is a Java agent, loaded with
`-javaagent` in a managed server's start arguments. It records the TCP connects and HTTP
exchanges an application's own code makes, whichever library it uses, credits each to the
application, and serves them through the framework's `Remotes` MBean beside what the framework
records, so they reach the network map and Operations "Issues". The container's own connections are
left out. Connections that Vorpal code makes for no application, such as the media driver's
control channel to each media server, are shown once per server as `platform`'s. ByteBuddy is shaded inside it. See its README for how to run it. Applications need this
framework (their `RemotesControl` registers with the agent); a server without the agent is
unaffected.

### Dashboard: CPU beside heap

Each server's per-minute sample now carries `cpuPct`: the CPU its JVM used over the minute,
as a share of all its processors, from the change in `ProcessCpuTime` (the JVM's platform
MBeans, which WebLogic federates into the domain runtime). The Servers panel shows it live
beside heap, and Traffic has a CPU tab beside Heap, each server's busiest minute per hour
or day over the board's range. Applying it means re-creating `v_server_samples`, which gains
`cpu_pct`, before the dashboard is upgraded.

### Dashboard: calls now, and calls queued now

Two live tiles, refreshed every five seconds. **Calls now** counts the calls some
application still holds (a Vorpal-ID whose call row has not ended), with the last hour's
peak. **Queued now** sums the queue application's new `queued` gauge across nodes, with
the longest wait from `queuedLongestMs`; it replaces the old "Wrong now" tile, whose endpoints and
trunks remain on the Operations panel. The queue's once-a-minute `queue.depth` event is
now also published for the first empty minute after a busy one, so a drained queue no
longer reads as still holding its last depth.

The Data gaps tile is gone from the top row: a count of applications that never send some
lifecycle event is for whoever owns the code, and it stays on the Applications panel's Gaps
tab. **Outcomes** now shows how calls ended, the three ways a B2BUA reports it (completed,
declined, abandoned), each call once, with its share; per day and per application likewise.
The started/answered funnel is gone. A missing answer is now a gap
only where one was owed: an application whose calls were all declined or abandoned had none
to send.

### Dashboard: the date ranges are a setting

The board's range buttons and the report pages' range list come from two settings in
`blade-dashboard.json`: `ranges`, the choices in days (default `[1, 7, 30]`), and
`defaultDays`, the one a viewer starts on (default 7). `defaultDays` replaces
`historyDays`; an old `historyDays` in a deployed file is ignored. A viewer's last choice is
still remembered in their browser while it remains one of the ranges.

### Framework: Sign out works behind a proxy

Signing out of an OpenID application left the browser on the identity domain's
"Invalid logout request" page. The return address was built from the request,
which behind a proxy names the server, not the address registered on the client.
It now comes from the configured `redirectUrl`, and the sign-in's ID token goes
with it as `id_token_hint`, which an identity domain requires. Every OpenID
application gets the fix when rebuilt against this framework.

### Framework: a redeploy no longer leaves the old copy of an app in memory

An application that never unregistered its settings MBean at shutdown left the bean
registered, and the bean held that deployment's whole classloader for the life of the server.
The container does not refuse a later registration under the same name: the new deployment
registered without an error and the old bean stayed behind it. `SettingsManager.register()`
now replaces a bean already registered under its name. Applications no longer need to
unregister at all: a listener in the framework's `web-fragment.xml` unregisters every
`SettingsManager` an application built when its context is destroyed, and `unregister()` is
now harmless to call twice.

### Events: a publisher survives a restart of the server hosting the bus

A publisher opens one JMS connection and shares it. When the server hosting the event bus
restarted, that connection died and stayed dead, so every event published through it was
dropped until the application was redeployed. The AdminServer, whose bus lives on an engine,
hit this on every engine restart: the dashboard's samples stopped. A failed send now closes
the connection, and the next publish opens a new one, at most once every five seconds while
the bus is unreachable.

### Dashboard: who sees what, and a record of who looked

The dashboard signs people in with the deployment's OpenID Connect provider (`OidcLoginFilter`,
as recordings and the phone do) when `blade-oidc.properties` is deployed with it, and falls
back to the WebLogic login otherwise. What a person then sees is set by grants in the
dashboard's settings, one per group:

- `platform`: domains whose servers, operations and data health the group sees.
- `domains`, `tenants`, `departments`: whose calls. A department sees only its own parts of a
  call, and a caller's account only on calls it took part in.
- `content`: whether the group sees individual calls, transcripts, caller identities and
  accounts. Without it, counts, durations, outcomes and risk bands only.

A person's access is the union of their groups' grants, enforced inside every query on the
server. The hosting operator, for one, can hold `platform: ["*"]` and no tenants: every
server, no call. With no grants configured, the WebLogic admin roles see everything, as
before, and anyone else signed in sees nothing.

Every request that shows individual calls or what was said, or that is refused, publishes a
persisted `org.vorpal.blade.dashboard.viewed` event: who, which reports, the scope and access,
and the account searched. That is the record an audit asks for. Report pages gain an Account
filter: one caller's calls, by the `account` key an application filed them under with
`Analytics.sessionKey(appSession, "account", id)`.

### Analytics: a call carries its tenant and department

Who may see a call is now a property of the call, not of the server it ran on. X-Vorpal-ID
gains two parameters, `tn` (tenant) and `dp` (department), carried to every later hop like
`ts` and believed only from a trusted peer. A routing table sets them: an iRouter translation
row whose extras name `blade.tenant` and `blade.department`, typically keyed on the dialed
number. Code sets them with `Callflow.setTenant` and `Callflow.setDepartment`. A later hop
may change the department, and from there on the call's events carry the new one, so each
part of a call is filed under the department that handled it.

Every call event carries the scope it was published under (`CallScope`); a producer cannot
overwrite it. A deployment's `-Dblade.tenant` remains the fallback for calls that carry
none.

Schema change, additive and nullable: `sessions.tenant` (the tenant the call opened under),
`events.tenant` and `events.department`, and an index on them. Upgrade an existing database
before deploying the new analytics service:

```sql
-- Oracle
ALTER TABLE sessions ADD (tenant VARCHAR2(64 CHAR));
ALTER TABLE events ADD (tenant VARCHAR2(64 CHAR), department VARCHAR2(64 CHAR));
CREATE INDEX idx_event_scope ON events(tenant, department, created);
-- MySQL
ALTER TABLE sessions ADD COLUMN tenant VARCHAR(64) NULL;
ALTER TABLE events ADD COLUMN tenant VARCHAR(64) NULL, ADD COLUMN department VARCHAR(64) NULL,
   ADD INDEX idx_event_scope (tenant, department, created);
-- SQL Server
ALTER TABLE sessions ADD tenant NVARCHAR(64) NULL;
ALTER TABLE events ADD tenant NVARCHAR(64) NULL, department NVARCHAR(64) NULL;
CREATE INDEX idx_event_scope ON events(tenant, department, created);
```

Then re-run `<Dialect>-analytics-views.sql`: every view's `tenant` is now the call's own,
falling back to the deployment's, and every view over events gains `department`.

### Dashboard: every domain on one board

The data's "cluster" is now called what it is, the domain: each call row names the WebLogic
domain that handled it, unless `analytics.json` sets `domainId`. The sample configuration no
longer sets one, so a deployment without its own file stops filing calls under a placeholder.
An application on an unclustered server, the AdminServer among them, now records its domain
too; it used to record none.

A picker in the board's top bar shows every domain or one. This domain's servers are read
live; another domain's come from the minute samples its own dashboard writes, marked with
their age. The sample views gain a `domain` column, so re-run `<Dialect>-analytics-views.sql`.
The data endpoint's `cluster` parameter is now `domain`, and `calls.clusters` is `calls.domains`.

The board's thresholds moved into the dashboard's settings, editable in the Configurator:
when heap reads high, how long a session stays open before it counts as leaked, the
split-call window, how long a server's last sample stands, the refresh intervals and the
report cache.

### Analytics: a call ends when its last application lets go

A session is the call through the whole system: one `sessions` row per Vorpal-ID and `ts`,
however many applications it passes through. Every application on the call sends its own
session stop, and the row now keeps the latest of them, so `destroyed` is when the call
ended. It used to keep the first, which ended a call when its shortest-lived application
let go. A stop that arrives late with an earlier time does not move the end back. No schema
change.

### Analytics: UTC throughout, shown in the viewer's zone

The analytics database now holds UTC wall-clock time whatever zone the servers run in. Its
timestamp columns carry no zone, and JDBC used to write and read them in each JVM's default
zone, so an engine on local time stored local time and engines in two zones stored two
clocks in one column. The analytics service and the dashboard now convert to and from UTC
themselves. On servers that already run in UTC (the usual OCCAS setup) nothing moves; rows
written by a server on local time keep that offset.

The column defaults now read the database's UTC clock as well (SQL Server's already did).
Nothing relies on them, since the analytics service always supplies the time, so an existing
database can change them at leisure:

```sql
-- Oracle
ALTER TABLE applications MODIFY (created DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP));
ALTER TABLE sessions     MODIFY (created DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP));
ALTER TABLE events       MODIFY (created DEFAULT SYS_EXTRACT_UTC(SYSTIMESTAMP));
-- MySQL 8.0.13+
ALTER TABLE applications ALTER created SET DEFAULT (UTC_TIMESTAMP(3));
ALTER TABLE sessions     ALTER created SET DEFAULT (UTC_TIMESTAMP(3));
ALTER TABLE events       ALTER created SET DEFAULT (UTC_TIMESTAMP(3));
```

The dashboard cuts days and hours, and prints every time, in the viewer's zone: the
browser's own, or one chosen beside the board's clock and on each report page,
remembered per browser. The data endpoint takes it as `tz` (an IANA name such as
`America/Chicago`) and answers in UTC without it. A range longer than a day is that many whole days in
the viewer's zone, today included, so the first day is never a partial one.

### Analytics: application and server history, sampled by the dashboard

Once a minute the dashboard reads every application's metrics MBean and every running
server's runtime MBeans across the domain and publishes what changed as two new persisted
events. The MBeans reset on every deploy; these rows are their history.

- `application.sampled`: events published, publishes the bus refused (each one a dropped
  event), INVITEs received, SIP errors, the application sessions the container holds for it,
  and every other counter and timing the application declares.
- `server.sampled`: SIP messages the container received and refused under overload, App
  Router requests routed, routed to the default application, and routed past an undeployed
  application, with heap, thread and session readings at the sample.

A minute in which an application counted nothing is not published. The dashboard now
publishes its own `application.started`/`stopped`.

New reporting views `v_app_samples`, `v_server_samples`, `v_app_counters`,
`v_app_timings` and `v_call_disposition` (agent verdicts from the Agent Console). Re-run `<Dialect>-analytics-views.sql` after upgrading;
`notes/run-oracle-schema.py` with `BLADE_VIEWS_ONLY=yes` does it on Oracle ADB. Until the
views exist the dashboard's new reports say so and the rest work.

### Dashboard: Data health and Application metrics

- Data health: what each application reports about its calls and what it never sends,
  events dropped, messages the container refused, requests routed
  past an undeployed application, which applications share a call, and calls recorded twice.
- Application metrics: every counter and timing each application keeps, as history.
- Platform activity gains each server's traffic, refusals, sessions, heap and threads.
- Call risk gains the agents' verdicts and, per worst band a call's risk reached, what the
  agents decided: whether the score was right.
- Calls by application counts every application a call reached; a call through two counts
  for both. It used to credit the whole call to whichever application was heard first.

## 3.0.7 (2026-09-28)

### Event bus: an application's events need no catalog edit

- The analytics sink stores every call event, declared or not. The publisher marks an event
  about one call with a JMS property (`eventCall`), and the sink's broker selector takes the
  framework's types, the types `events.json` marks `persist`, and every call event except a
  type the catalog marks `"persist": false`. An event about no call is still stored only when
  declared. Before this, an application's new call event reached the bus and was never written
  until someone added it to `events.json`. The mark comes from the framework in each WAR, so
  an application built against an earlier framework does not carry it.
- An application declares its own types in its WAR as `WEB-INF/blade-events.json`, in the
  catalog's shape. The framework publishes the file when the application deploys, as the
  MBean `vorpal.blade:Type=EventDeclarations,Name=<application>`, and the Events console lists
  the types under the application that declares them. `events.json` still wins for a type it
  also declares.


### Event bus: publishes where it is provisioned, silent where it is not

`events.enabled` has three settings. Unset, the default, an application publishes when the
domain's JMS bus resolves and logs one INFO line when it does not; `true` requires the bus
and an unreachable one is an error; `false` publishes nothing. `analytics.enabled` no longer
switches publishing on by itself; set, it counts as asking for the bus. Samples no longer set
`events` at all.

- The analytics service subscribes only once `jdbc/BladeAnalytics` exists and has its `events`
  table. A domain with no analytics database logs one INFO line and nothing else.
- Applications on the AdminServer find the bus on the running engines by themselves. Its topic
  lives on the engine cluster and is not bound on the AdminServer, whatever the JMS module's
  targets say, so the framework asks the domain which running servers host it and looks it up
  through them, failing over among them. `events.providerUrl` (a t3 URL list) overrides that.
- `Events.publish` replaces `AnalyticsEvent`/`EventBus.publish` in application code, and
  `SubscriptionRegistrar.named(...)` replaces its `start(...)` overloads, which are removed.
- Call events carry their facts as typed fields beside the correlator (payload version 2)
  instead of an `attributes` array of strings. `CloudEvent.fields()` reads both shapes; the
  analytics database's `type` names and `payload` keys are unchanged.
- Every SIP application opens and closes its analytics session, proxies and media anchors
  included; a call that ends without a BYE is closed when its session goes.
- New events: queue entered, released, abandoned and depth; balancer routing and endpoint
  up/down; registrations; trunk registration; presence; hold; third-party calls; SIP access
  refusals; played prompts; and configuration saved and published. The dashboard shows the
  operations events live.
- New reporting views `v_queue`, `v_queue_wait`, `v_call_routing`, `v_call_hold` and
  `v_call_origination`. Re-run `<Dialect>-analytics-views.sql` after upgrading;
  `notes/run-oracle-schema.py` with `BLADE_VIEWS_ONLY=yes` does it on Oracle ADB.

### Configurator: auto-publish on every tab; one push per save

- Auto-publish is on by default, as it has been since the sample started setting it; the
  3.0.x note calling it off is superseded. Its switch sits in the bar above the editor tabs,
  so the JSON Editor has it too; it used to live in the Form Editor's toolbar only.
- A save arrived as two file events and was pushed to every server, and reloaded, twice. It is
  pushed once. A newly created configuration file is pushed as well; only changes used to be.

### deploy.sh: the REST engine refuses at WebLogic's job limit

The AdminServer's REST API keeps every finished deployment job and, at 20, refuses the next
with "Max count reached". Refused as a redeploy, that removes the existing application and
never puts it back. `misc/deploy-rest.sh` counts the jobs first and refuses before WebLogic
can; deploy on the admin box with the wlst engine meanwhile.

### Options: queue-pressure health signal replaces the overload mirror

OPTIONS now answers `503 Busy` when the `wlss.transport` or `wlss.timer`
work-manager queue reaches `queuePressurePercent` of its capacity (absent =
80, `0` = off). At 100% OCCAS answers every request `503 Server Busy` itself,
calls included; the early 503 moves new calls elsewhere first.

The `unavailableWhenOverloaded` / `overloadRetryAfter` settings and
`EngineOverload` are removed. OCCAS overload protection rejects new requests
before any application sees them, so the health ping was refused along with
everything else and the mirror never answered. Existing `options.json` files
that still carry the two fields load unchanged; the fields are ignored.

### Framework: a non-durable subscriber hears every engine

`EventSubscriber` attaches a non-durable subscription to every member of the distributed bus
topic, as it already did for a durable one. The topic is partitioned, so a message lives on the
member it was published to, and one consumer on the logical topic heard only its own engine's
share. The agent console had this gap on any cluster of more than one engine.

### Framework: three callbacks that never fired

- `ProxyListener.proxyResponse` is now called. `ProxyInvite` passes it every response before
  offering the call to the next tier; before, a v2 `ProxyServlet` never saw the callee's answer.
- `SettingsManager.createEvent(name, message)` no longer replaces a pending event. `InitialInvite`
  and `Terminate` hold `callStarted` and `callCompleted` pending while their listener runs, and an
  application creating its own event on the same message from that listener lost the framework's.
  A nested create now sets the pending event aside, and the matching send restores it.
- `getAppSessionHashKey` detects collisions. It compared the hash with the hash that found the
  session, which always matched; it now stores and compares the key.

`Events.publish(vorpalId, startedAt, type, version, fields)` is public, for an application's own
type published from a thread that holds the correlator but not the application session.

### Framework media: when a party starts speaking

- A transcription can report the moment a party starts speaking, well before their words are
  decoded: `TranscriberEvent.Type.SPEECH_STARTED`, and `Hearing.Ear.speaking(party)`. A driver
  sends it as `"pass":"onset"`. `MediaCallflow.transcribe(group, listener, true)` asks for it; the
  two-argument form never delivers it, so a listener that stores every event it receives is
  unchanged. `Hearing` asks for it when it has an `Ear`, whose new method defaults to doing nothing.

### WebRTC: mid-call events on the bus; browsers sign in with a directory account

- An application sends a browser events mid-call on the event bus, addressed to the call's
  Vorpal-ID; the gateway node holding that browser pushes them down the socket
  (`relayedEventTypes`, `meeting.` namespace only). The `blade-event` SIP `INFO` relay, its
  `Recv-Info` advertisement and its sequencing rule are removed.
- `browserRoles` admits tokens carrying a non-admin role, such as a meeting participant's; the
  gateway asserts the token's roles on each call in `X-Asserted-Roles`, trusted only from
  `blade.trustedPeers`.
- The phone signs people in with the deployment's OpenID Connect provider when its WAR carries
  `blade-oidc.properties` (falling back to the WebLogic login), and mints tokens for
  `participantRoles`. `OidcLoginFilter` takes a `publicPaths` init parameter.
- The gateway pings every browser socket every 25 seconds. A proxy in front of it (nginx, OCI's
  load balancer) closes a socket idle for 60 seconds, and a quiet call lost its socket and ended.
- A socket that closes without a hangup (a dropped network, a proxy timeout) now hangs up its
  calls; they used to stay up with no browser behind them.
- A browser can send `meeting.*` requests for its call (a chat message, a raised hand); the gateway
  publishes them on the event bus under the call's Vorpal-ID, source `/webrtc/browser`, and never
  relays that source back. Needs `events.enabled` in `webrtc.json`. The default `relayedEventTypes`
  now includes the meeting's features, chat, reactions, recording, lobby, info, muted, spotlight,
  answer and waiting events.
- One account may be signed in on several devices at once. A second socket for an address joins
  the first instead of closing it; an incoming call rings every device and the first to answer
  takes it; a device's calls and their events stay on that device.

## 3.0.6 (2026-09-14)

### Framework SIP: keep-alive keeps no SDP

The keep-alive refreshes a call with one offerless re-INVITE, chained through
it: the armed dialog's endpoint offers its own SDP in the 2xx, the offer goes to
the other leg, and the answer returns in the first leg's ACK. The SDP cache
(`Callflow.LAST_SDP`) and `AsyncSipServlet.captureRemoteSdp` are removed.

- A 491 on the relay leg is retried after 2.1 to 4 s (RFC 3261 14.1) while the
  first leg's 2xx waits for its ACK. Any other failure there is acknowledged
  with every stream rejected and the call ended (RFC 3261 13.2.2.4).
- Only responses that end the dialog or its usage (RFC 5057), or a timeout,
  count as a lost call. Any other refusal is tried once from the other leg.
- A leg the container already ended after a 481 or 408 is not sent a BYE.
- The expiration probe runs the same chain once, from the called party's
  dialog; a call whose endpoints are alive keeps its lifetime.
- `Callflow.declineKeepAlive` leaves a call's refresh to the next application
  downstream and skips the probe. The listener declines when it anchors media.

### Framework SIP: glare

- A PRACK passes the guard and leaves the state alone (RFC 3262).
- NOTIFY is never refused. A REFER marks a transfer in progress until its final
  NOTIFY; a second REFER meanwhile is answered 491, over SIP or the REST API.
- A BYE answers every parked request 487 instead of replaying it (RFC 3261 15.1.2).
- Our own INVITE or UPDATE on a dialog with a transaction open is not sent; its
  callback gets a local 491 (RFC 3261 14.1, RFC 3311 5.2).
- `AsyncSipServlet` implements `SipErrorListener`: no ACK ends the call (RFC 3261
  13.3.1.4), no PRACK answers the INVITE 500 (RFC 3262).
- An answer sent later, from a callback, replays the next parked request, and a
  new request waits behind parked ones.

### Upgrade notes

- **v3 `SettingsManager` is abstract.** Subclasses must implement `sample()`
  and `refreshed(T)`, which replaces `onRefresh(T)`. `initialize()` and
  `getConfigName()` are final.
- **Session listener hooks moved.** `AsyncSipServlet.sessionCreated`,
  `sessionExpired`, `sessionDestroyed` and `sessionReadyToInvalidate` are final.
  Override `onSessionCreated`, `onSessionExpired`, `onSessionDestroyed` and
  `onSessionReadyToInvalidate` instead.
- **Keep-alive style `UPDATE` is removed.** Only `DISABLED` and `REINVITE` remain.
- **Analytics schema is new.** `event_types`, `attributes` and `attribute_names`
  are gone and the migration script is deleted: recreate the schema. The event
  consumers are no longer MDBs, and their durable subscriptions have new names
  (`<subscription>@<member>`). The old `analytics-db` and `transfer`
  subscriptions are not reused; remove them from the topic.
- **JSR-309 driver contract changed.** `DtmfSink` and `MediaSessionRecovery`
  are deleted. A driver now needs only `javax.media.mscontrol` plus string
  names (see Media below).
- **`services/context` REST** moved to `/context/api/v1`, and its three
  call-rewriting methods require the `Admin` or `Operator` role. It previously
  answered unauthenticated under `/resources`.
- **The installer is `install.sh`.** `blade.sh` remains as a shim that warns
  and forwards.
- **Environment profiles moved** to one folder per environment,
  `~/.blade/<env>/` (see Installer). Existing files migrate on first use; the
  password key is now `admin.password`.

### Recording, transcription and review (`proto/`)

A recording path built from JSR-309 and SIP, in four incubator apps:

- `recorder` (`/recorder`), a B2BUA that FSMAR routes calls through. It
  anchors both dialogs at setup and joins them in an audio mixer, so one
  recorder captures the conversation. Hold (`sendonly`/`inactive`) pauses the
  recording; a new initial INVITE starts a new conversation under the same
  call. Re-INVITEs are answered with the media server's SDP. Every failure lets
  the call through unrecorded. `proto/recorder/ROUTING.md` covers the FSMAR
  wiring.
- `blade-recordings` (`/blade/recordings`), the review app: list, play,
  transcript, export and search by day, number, call or attribute. Media and
  transcripts are redacted unless the caller holds `phi:unredact`. Every permit
  and refusal publishes an access event.
- `blade-catalog` (`/blade/catalog`), a searchable index rebuilt from the
  archive. It consumes the new `org.vorpal.blade.conversation.closed` event.
- `blade-audit` (`/blade/audit`), which keeps access events through an
  `AuditSink` and serves them back under `phi:audit`.

Supporting framework:

- `v3.media.manifest` stores a recording as call → conversation → track →
  segment.
- `RecordingDestinations` and `RecordingArchive` are ServiceLoader SPIs for
  where recordings go and how they are read back. No implementation ships in
  this repository.
- Transcription runs over the standard SignalDetector (`MediaCallflow.transcribe`,
  `expectInTranscript`, `stopTranscribing`); `pauseRecording` pauses it too.
  `ContextBias` corrects decoded text toward expected phrases.
- `Redactor` finds cards (Luhn-checked), SSNs, phone numbers, member ids and
  dates, and keeps both renditions with timed spans. `MutingOutputStream`
  silences redacted spans in streamed AAC and refuses audio it cannot mute.
- `recordingAttributes(sas, names)` stamps the attributes access rules match
  on (department, queue, agent) when recording starts.

### Access control and SSO

- `v3.security` gains attribute-based access: `DataPermission` (`phi:list`,
  `phi:transcript`, `phi:play`, `phi:export`, `phi:unredact`, `phi:audit`,
  `phi:breakglass`), `AccessPolicy`, `AccessRule` and `AccessEvaluator`.
  Decisions publish `org.vorpal.blade.access.permitted` / `.denied`. IAM.md
  describes the model.
- `OidcLoginFilter` adds OIDC login (authorization code with PKCE, bearer
  tokens, group claims mapped to roles, `/oidc/logout`), falling back to the
  container login when a WAR carries no `WEB-INF/blade-oidc.properties`.
  `deploy.sh` injects `~/.blade/<env>/oidc/<app>.properties` into the WAR.
- `OciSignatureAuthentication` (`oci-signature`) signs OCI REST requests
  without an SDK.
- `JwtValidator` accepts keys published without `use`; `blade-trust.p12` is
  seeded with the JDK's public roots.

### Media (JSR-309)

- Conference: `MediaCallflow.bindMediaObject` lets dialogs that share one
  mixer continue under their own SipApplicationSession. The player's
  `conference=true` puts callers to the same user in one room on each node.
- Failover: a `MediaRefresh` EJB (one-line `@Stateless` subclass per media WAR)
  reattaches media sessions after an engine is lost. When the media server is
  lost, the player re-anchors a conference room on a new mixer and re-INVITEs
  its members.
- Driver contract: the driver publishes the MediaSession attribute
  `org.vorpal.blade.v3.media.recovery`, and loss arrives as
  `AllocationEvent.IRRECOVERABLE_FAILURE`. Out-of-band DTMF (INFO) completes a
  pending prompt in the framework, with no driver involved.
- `MediaCallflow.sendInfoDtmf` sends a digit as `application/dtmf-relay`.
- Player: `recordUri` accepts `{id}` and `{recording}` tokens;
  `recordAttributes` is new.

### WebRTC gateway

- Moved from `proto/` to `services/webrtc` and into `blade-services.ear`.
- Protocol: `call.accept` and `call.record` are removed, `error` is now
  `signal.error`, and `call.dtmf` is sent as an INFO.
- Re-INVITEs work on both paths: anchored calls are answered from the media
  server, pass-through calls reach the browser as `call.update`.
- REGISTER refreshes at the expiry the registrar granted.
- The outbound INVITE carries `P-Asserted-Identity` from the token's address.
- Call events (`callStarted` … `callConnected`) are published, keyed `dialog`.
- Deck at `services/webrtc/webrtc.html`.

### Event bus and analytics

- `EventSubscriber` replaces the MDB consumers: one durable subscriber per
  member of the distributed topic, batched (64 messages or 250 ms), rolled
  back for redelivery on failure. A failing batch drops to size 1 until a
  clean pass. A member that fails to attach is retried, so a surviving node
  takes over a departed peer's partition.
- `SubscriptionRegistrar` re-reads the catalog (`events.json`) every 10 s and
  rebuilds the selector, so a catalog edit reaches running consumers without a
  redeploy. The publisher follows config reloads too.
- Undeliverable events go to `jms/BladeEventBusErrorQueue` after 5 attempts.
- `vorpal.blade:Type=EventBus,Name=<app>` reports destinations, subscriptions,
  consumer counts and error-queue depth; `selfTest()` runs a publish-and-receive
  round trip.
- Analytics rows are keyed by a hash of their natural key, and writes are
  idempotent, so redelivery never fails. The sink pauses its subscription while
  the database is down instead of discarding. Only catalog types marked
  `persist` are stored.
- SQL Server joins MySQL and Oracle (`MSSQL-database-schema.sql`,
  `notes/configure-mssql.py`). Reporting views for all three: `v_calls`,
  `v_events`, `v_call_risk`, `v_conversation` and others.

### Admin apps

- Dashboard (`proto/dashboard`): a `/health` endpoint with per-server state,
  heap, threads, JDBC pools, SIP sessions and drain flag, plus new charts. The
  chart queries are Oracle SQL only.
- Configurator: a value with any `{SCHEME}` prefix, including WebLogic's
  `{AES256}`, is treated as already encrypted.
- test-b2bua rewritten on the v3 API, with a six-step tutorial
  (`TUTORIAL.md`) and the new `docs/tutorial-template.html`.
- `Expression` `when` evaluation and regex selector misses trace at FINEST.

### Framework SIP

- Keep-alive: only `refresher=uac` makes a hop stand down, Min-SE has a floor
  of 90, and expirations are staggered along a B2BUA chain. A session that
  expires is probed (`session.expirationProbe`, default on), up to
  `session.maxSessionMinutes` (default 720). The refresh itself is described
  under "keep-alive keeps no SDP" above.
- Glare: any final response releases glare. Parked requests replay in order,
  one transaction at a time, once the dialog is clear.
- A response to a CANCEL is dropped with a warning.
- `OriginateCallflow` resolves its dialogs from the timer's own session.
- Per-app logging: a redeploy reuses `<app>.0.log` instead of rotating.
- `v3.Callflow.createCancel` added.

### Installer (`install.sh`)

- Profiles: each environment is `~/.blade/<env>/` holding `profile.conf`,
  `certs/`, a log and a URL list. Secrets are stored as `key=ENC(value)` in a
  mode-600 file. The dashboard can clone, rename and delete profiles.
- Dashboard: a banner and breadcrumb on every page, only the current step
  expanded, keys 1–8 jump to a step, and Esc then Enter leaves a page unsaved.
  Preflight shows pass or fail and raises a low open-files limit itself.
  `install.sh <env> configure` and `provision` run without the dashboard.
- Patching applies OPatch in place to the registered Oracle home, lowest patch
  first, OPatch updates before patches. It refuses while any server or Node
  Manager runs, and rolls back with `opatch rollback -id`.
- JDK: the runtime is the OCCAS-certified major (21 for 8.3) at
  `<java.dir>/current`; a build JDK (default 25) is linked at
  `<java.dir>/build`. OPatch always runs on the certified JDK. An unchanged
  JDK is not downloaded again.
- Certificates: domain keystores live in `<domain>/config/certs`. Configure
  refuses a domain on WebLogic's demo certificates. Each TLS passphrase is
  generated once and never overwritten. The Verify step opens the identity
  keystore with the passphrase in config.xml, catching a mismatch before boot.
  Supplied certificates can be PKCS12 or PEM, including root-only sources such
  as `/etc/letsencrypt`.
- Node Manager has its own certificate: a self-signed `blade-nm` identity good
  for about 100 years (`nm-identity.p12`, `nm-trust.p12`). Replacing or
  renewing the domain identity can never take down the control plane. Node
  Manager always listens on SSL (`nm.type=plain` is gone), its properties file
  is mode 600, and it logs to `/var/log/weblogic/nodemanager`.
- Servers start in MBean mode again: Node Manager builds each java line from
  the ServerStart ClassPath and Arguments in config.xml, so Tuning's JVM
  arguments apply. Metaspace is left unbounded.
- The AdminServer stops through a graceful WLST shutdown, with a signal only
  after 40 s.
- Cluster: a static `engine0` on the admin machine plus dynamic `engine1..N`,
  one per engine machine. Resize and machine changes are idempotent, and an
  online resize that would move a running member is refused.
- Boot services never run as root, prefer the `current` JDK link, and
  `Want` Node Manager rather than `Require` it. SELinux labels are restored
  on freshly formatted volumes (fixes `203/EXEC`).
- Optional nginx front end: an admin host to the AdminServer and an apps host
  to engine0 over SSL, WebSocket forwarded, config validated and rolled
  back on failure.
- FSMAR deploys to the AdminServer only; engines fetch it from there.

### Build and deploy

- Two build modes. Dev (the default) writes a flat `dist/` and stamps no
  application version, so a redeploy replaces an app in place. `--prod`
  writes `dist/<rev>-<build>/`, stamps `<revision>-<build>`, and builds the
  Javadoc.
- `./build.sh` builds the whole shippable set. Narrow it with `--apps=`,
  `--no-ears`, a selection file (`--conf=`, or `./build.conf`), or the
  `--edit` checkbox editor. `--libs` builds only the parent POM and libraries
  for consumer repositories. Builds never read `~/.blade`.
- Proto apps ship as loose WARs in `dist/proto/`; the proto EAR is gone.
- `deploy.sh <env>` deploys the whole build in order (shared library, admin,
  services, test) and undeploys in reverse; `deploy.sh <env> <file>` deploys
  one artifact. A tier deploys as its EAR when the EAR is in the build,
  otherwise as loose WARs, and a guard refuses to deploy one form over the
  other. It uses WLST when an OCCAS home is present, REST when the admin URL
  is http(s), and Maven otherwise.

### Documentation

- New BUILDING.md and INSTALLING.md (written for the Sales Engineer);
  DEPLOYMENT.md is now DEPLOYING.md. Each has a presentation deck.
- `docs/deck-template.html` and `docs/tutorial-template.html` are the shared
  shells for app decks and tutorials.
- Light purple is the official logo color; the white logos are retired.
- `.githooks/pre-commit` refuses commits that publish container internals
  (install with `git config core.hooksPath .githooks`).

## 3.0.5 (2026-08-12)

### Framework: detached SIP objects; version faces deprecated

The nine `Dummy*` classes left `v2.testing` for `org.vorpal.blade.framework.sip`
as `Detached*` (`DetachedRequest`, `DetachedResponse`, `DetachedSipFactory`, …).
They were never test-only: `Callflow.sendRequest` returns a `DetachedResponse`
carrying 500 when a callflow throws, the v3 CRUD parser and serializer render
SIP text through them, and `TransferAPI` builds the request a REST caller asks
for. "Detached" says what they are: no transaction, no dialog, no socket. No
compatibility name remains, so code importing `v2.testing.Dummy*` must switch to
the new names.

Five version faces are deprecated in favor of the baseline names:
`v2.AsyncSipServlet`, `v2.callflow.Callback`, `v3.Callback`, `v3.sdp.Sdp` and
`v3.analytics.Analytics`. They still compile, and serialized session state still
deserializes across a rolling upgrade. BLADE's own modules moved to the baseline
imports first, so the build adds no deprecation warnings.
`CorsFilter` moved to `org.vorpal.blade.framework.cors` (the `v2` class remains,
deprecated) and `VersionedFileStore` to `org.vorpal.blade.framework.io`.

### Phone: signed tokens carry the login to the WebRTC gateway

The gateway runs on the engine tier, so neither the admin session cookie nor an
`Authorization` header (which the browser WebSocket API cannot set) reaches it.
`admin/phone` now mints a short-lived RS256 JWT for the signed-in user:
`GET api/v1/session`, `POST api/v1/token[?aor=]` behind the FORM login, and an
open `GET api/v1/jwks.json` the gateway fetches like an IdP's. The token names
the address and the gateway honors nothing else. `allowChosenAddress` (default
on) decides whether a user may ask for an address other than
`<username>@<aorDomain>`. Settings live in `blade-phone.json`; `jwt.issuer` and
`jwt.audience` must match the gateway's `webrtc.json`. The framework gained
`v3.security.JwtIssuer`, and SECURITY.md a section on first-party tokens.

The vendored JSR-SDP reference sources (`javax.sdp`, `gov.nist`) are removed
from the framework JAR; nothing used them.

### Installer and build

- `blade.sh` hands the install to `install.user`: every step that writes into
  the install runs as that user, while the invoker stays whatever account the
  cloud image logs in as. Secrets are written with the mode applied first, so
  they never exist world-readable.
- Patching covers the JDK: Oracle's NFTC JDK is downloaded, verified and
  unpacked, and switching JDKs is a symlink flip that rolls back with one flip.
- Privileged engine transfers (`misc/xfer.sh`) are shared by `blade.sh`,
  `sync-occas.sh` and `tls/install-ssl.sh`.
- `blade.sh` runs under the bash 3.2 that macOS ships.
- `build.sh` writes the full build console to `dist/<ver>-<build>/build.log`
  beside `DEPLOYMENT.txt`; `./build.sh cleanAll` deletes the whole `dist/` tree.
- `blade-shared` adds the Apache Oltu OAuth2 client, which OpenAPI-generated
  clients need at runtime.
- DEVELOPING.md rewritten.

## 3.0.4 (2026-08-05)

### Framework baseline refactor: version-neutral `org.vorpal.blade.framework`

The framework root package is now a small version-neutral baseline
(`AsyncSipServlet`, `Callflow`, `Callback`) that both API generations extend:
`v2` is frozen, `v3` is where new work happens, and the two live side by side
in one JAR. Servlets were re-parented accordingly; a v2 application migrates
to the traced v3 dispatch with a one-line base-class swap and inherits
everything else unchanged.

### JSR-309 media: `v3.media` lambda verbs, DTMF; new proto/player and proto/webrtc

The v3 media package now drives standard JSR-309 (`javax.media.mscontrol`)
media servers with the same lambda style as the SIP side (`MediaCallflow`),
including a DTMF sink. The media server stays behind the JSR-309 SPI driver —
the applications carry no vendor dependency. Two new incubator apps ride on
it: `proto/player` (media player/recorder service) and `proto/webrtc`
(WebRTC-to-SIP gateway). Both joined the `full` build profile.

### New admin app: Phone (`blade/phone`) — browser softphone

A static admin WAR (no Java, no server-side state) serving a browser
softphone for the WebRTC gateway: JSON over a WebSocket to the engine-tier
`webrtc` service, peer-to-peer media browser-to-browser, anchored media for
calls to phone numbers, Web Audio for ringback/DTMF/level meters. Bundled
into `blade-admin.ear` (`ear-phone`), with its roles and context-root
corrected shortly after.

### New service: Gateway (`services/gateway`) — SIP trunk gateway

Begun as `proto/gateway` and promoted to `services/` in the same cycle:
registration styles, virtual gateways, and a `TrunkRegistrar` for
carrier-trunk registration, with the FSMAR routing convention naming the
trunk. See `services/gateway/README.md`.

### Event bus: catalog-driven event sources; transfer events end-to-end

The events upgrade landed the catalog → code-generation path: event types
declared in the catalog generate their producer/consumer sources
(`org.vorpal.blade.events.*`). The transfer service is the first full
producer — `requested` / `initiated` / `completed` / `declined` / `abandoned`
lifecycle events — and ships its own durable subscriber (subscription
`transfer`) as the worked example of two applications each getting their own
copy of one event: the same events land in analytics under its separate
`analytics-db` subscription.

### FSMAR: default-application fallback re-gated on "any match"

The default-application fallback now applies only when **no transition
matched at all**. A matched transition that deliberately selects no
application — a stop/downstream exit, an egress, a route-back, an empty
trigger's implicit match — is a decision, not a miss, and no longer falls
through to the default application. The fallback is also keyed on the FSM's
start state rather than the bypass-advanced previous state, so app-originated
sends (e.g. an unmatched health ping) egress instead of landing on the
default application. Covered by a new `AppRouterFallbackTest` suite.

### Flow editor: config diff, metadata, and deploy-target endpoints

Flow gained server-side endpoints for diffing an edited FSMAR config against
the published one (`/fsmarDiff`), reading config metadata (`/fsmarMeta`), and
listing deploy targets (`/fsmarTargets`), plus reworked state/transition/task
editing panels and a dispatch-fidelity test suite for the round-trip.

### Installer and operations

- `install-occas.sh`: servers are configured for MBean-mode start so
  Tuning-driven JVM arguments actually apply; production-mode hardening
  (domain file permissions, internal servlets); a new `console` step deploys
  the hosted WebLogic Remote Console; `boot.properties` is written for each
  engine before `nmStart`; a no-arg run re-syncs engines idempotently and
  detects an already-running AdminServer by its real bind address.
- `certs.sh` auto-derives machine hostnames and reverse-DNS FQDNs as SANs.
- `deploy.sh` deploys `blade-shared` as a shared library via `-Dlibrary`
  (not `-DlibraryModule`).
- Tuning: creating a new JVM profile extends the selected profile instead of
  resetting to defaults.
- Analytics WLST notes: an Oracle schema runner that needs no sqlplus, and
  JMS provisioning fixes (the topic must be Partitioned; scripts survive
  their own failures and declare utf-8).

## 3.0.3 (2026-07-19)

### install-occas.sh: download OCCAS media from Oracle eDelivery

New `prep` step, **auto-invoked via sudo** the first time a step needs it (at
most one sudo password prompt; none on OCI's passwordless `opc`): creates the
`install.user` (`oracle`) and `inventory.group` (`oinstall`), plus the
`oracle.home` / installer / inventory / `java.dir` directories — owned by the
invoking admin user and group-shared with `oracle` via setgid, so there is no
logout/login and no later sudo. Re-runs do no repeated work: an
already-extracted `occas_generic.jar` is adopted from the download (or
fallback) directory wherever the media unzipped it, skipping the zip
verify/unpack entirely; media parked in the `~/occas-media` fallback by a
pre-prep run is reclaimed instead of re-downloaded; and JDKs left under the
old `~/java` default are moved into `java.dir` instead of re-fetched.
`install` pre-checks `oracle.home` and `inventory.loc` writability and names
`prep` in the error instead of surfacing the installer's "Invalid Central
Inventory location". Prep also writes `/etc/profile.d/blade-occas.sh` so new
logins get `$MW_HOME` (blade's build convention) and a `JAVA_HOME`/`PATH`
(preferring the javadoc JDK; the OCCAS runtime uses the JAVA_HOME recorded in
the domain, not the login env). The `configure`/`secure` WLST subshells export
`MW_HOME` and relax `set -u` before sourcing `setWLSEnv.sh` — Oracle's env
scripts (`commEnv.sh`, `commBaseEnv.sh`) read unset variables and die under
strict mode. The full zero-to-domain walkthrough (including the
eDelivery browser clicks) lives in `build-profiles/occas/README.md`.

New `download` step fetches the installer media headlessly with curl — same
auth model as Oracle's generated wget.sh (2026 token flavor): each
`softwareDownload` URL embeds a license-acceptance token (valid ~8 hours) and
the request carries the WGET-Options-dialog access token as an
`Authorization: Bearer` header (valid ~1 hour; pasted at the prompt or via
`$BLADE_EDELIVERY_TOKEN`). Browser step: accept the license, download the
generated wget.sh (the script asks for its path and stashes it as
`build-profiles/occas/<env>.urls`, gitignored), and Generate Token → Copy.
Expired tokens are detected and reported as such, not as a corrupt file. The
requests send a wget-style `User-Agent` — Akamai in front of eDelivery rejects
curl's default UA (and arbitrary custom strings) with 403. Zips
are unpacked recursively — Oracle nests the real media zip (e.g.
`OCCAS8.3GA.zip`) inside the V-numbered download — next to `installer.jar`
(falling back to `~/occas-media` when
that directory isn't writable, and using the downloaded `occas_generic.jar`
for the run), the step is a no-op once the installer is present, and `install`
auto-runs it when the installer is missing.

The download step also fetches the official Oracle JDKs from
`download.oracle.com` permalinks (NFTC — no login), sha256-verified, unpacked
side by side under `java.dir` (default `~/java`): `java.runtime` (the
OCCAS-certified JDK, which the silent install is launched with) and
`java.javadoc` (JDK 23+ for the Markdown `///` javadoc builds). `install` no
longer assumes a `java` on the PATH.

Environment confs no longer ship in the repo: `build-profiles/occas/oci.conf`
and `build-profiles/deploy/oci.conf` are untracked (they carried real site
hostnames/IPs — the deploy conf even public ones in `tls.san`), and
`deploy/production.conf` became the `production.conf.example` template. Both
directories now gitignore `*.conf` (keeping `*.conf.example`), so a customer
install starts from the `init` interview — which now also asks the Java
questions (`java.runtime` / `java.javadoc` / `java.dir`) and defaults the
installer/inventory paths to the prep-managed `/opt/oracle` layout. The
`get_admin_pw`/`get_store_pw` prompts sent their cosmetic post-`read` newline
to stdout, which the `$(…)` capture kept as a LEADING newline in the password —
splitting the generated `.properties` line so WLST saw an empty password and
rejected domain creation with error 60455. The newline now goes to stderr.

WebLogic's demo certificates are never used: `all` now runs `secure` between
configure and start, and `secure` auto-generates the env PKI when missing
(`certs.sh generate` — self-signed CA + server identity whose SAN covers every
machine in the conf; keystore password auto-minted into `<env>.secret`).
`secure` also re-points **NodeManager** at the env identity — its keystore
config lives in `nodemanager.properties`, outside the domain config, and its
default is the demo cert whose private key ships in every WebLogic download
(NM encrypts the passphrases in-place on next start). The `start` step passes
WLST a CustomTrust pointing at the env trust store so `nmConnect` works
against the non-demo NM. Customers replace the generated PKI via
`./certs.sh <env> import` + re-run `secure`.

Cluster firewall handling: OCI/OEL images ship firewalld allowing only ssh,
which silently blocks NodeManager (5556), t3 (7001), SIP, and coherence
traffic between the machines (nmConnect from the admin box just times out).
`prep` and the `engines` step now add the cluster subnet
(`firewall.trusted.source`, default machine0's /24, `none` to opt out) to
firewalld's trusted zone on every box — public interfaces stay filtered.
Engine servers are started with `AdminURL` passed through `nmStart`
(`NM_ADMINURL` in `misc/start-admin-nm.sh`) so they register with the
AdminServer instead of booting into independence mode. `uninstall` refuses to
run if `installer.jar` lives inside `oracle.home`, where it would delete the
eDelivery media along with the product.

New `uninstall` step for repeatable end-to-end testing: stops every process of
the domain (the `[d]omains/<name>` pkill trick keeps it from matching itself),
empties `oracle.home` and the inventory (the dirs themselves stay — their
root-owned parents make them non-recreatable as the admin user), deletes the
env certs, and cleans the engine boxes' synced copies over ssh. It keeps the
eDelivery media (re-downloading needs a browser trip), the JDKs, the env
conf/secret, and prep's users/dirs/profile, so the next no-arg run reinstalls
the whole environment unattended. Confirmation = typing the env name (or
`--yes` for automation); `--dry-run` prints the plan.

New `engines` step (the true finale of `all`): engine boxes are node-local in
this layout (per `sync-occas.sh` — nothing mounts the admin box's disks), so
each engine gets everything rsync'd to the same absolute paths over key-based
ssh: the OCCAS home with the domain inside it (server logs/tmp/cache
excluded), the runtime JDK, and the env certs (the domain config and
`nodemanager.properties` bake those paths in). Then its NodeManager is
started over ssh and its engine server brought up via `nmStart` (dynamic
servers map 1:1 onto `machine1..N`). Unreachable or sudo-less boxes are
skipped with a loud warning and the step resumes on re-run. The no-arg flow
picks `engines` when the AdminServer is up but an engine box's NodeManager
isn't reachable.

New `start` step (and the finale of `all`): writes AdminServer
`boot.properties` (mode 600; WebLogic encrypts it on first boot), starts the
per-domain NodeManager if its port isn't listening, drives
`nmStart(AdminServer)` through `misc/start-admin-nm.sh`, waits for the console
port and prints the console URL — plus a copy-paste `ssh … startNodeManager.sh`
one-liner for each engine box. The no-arg flow picks `start` when the domain
exists but the AdminServer is down, and "nothing to do" now means everything
is actually up. The admin password is asked once per run (a shared
`ensure_admin_pw` global serves both configure and start).

The init interview was cut to a handful of answers (the static test engine
`engine0` on the admin box is always written — no longer asked): the
environment name IS the
WebLogic domain name (one concept — no more everyone-picks-`replicated`, no
more "Domain name" reading as DNS); machines are auto-named `machine0` (the
admin box, whose address defaults to the box's own IP) and `machine1..N` (one
per engine server); `machine.match.expression` is emitted as the explicit
machine list so no engine can land on the admin box; NM port/type, engine
prefix, max cluster size (99), and the installer/inventory/java paths (derived
from ORACLE_HOME) are assumed and remain conf-editable. On OCI the environment
name defaults to the region from the instance metadata service
(`us-phoenix-1` → `phoenix`; 2-second probe, falls back to `prod` elsewhere).
After a no-arg init, the script continues straight into the full install
instead of stopping.

`./install-occas.sh` with no arguments now just does the next thing — no menu:
env auto-selected when only one conf exists (prompted otherwise, `init`
interview when none); then `init` if the conf is missing, `all` if OCCAS isn't
installed, `configure` if the domain is missing, and a clean "nothing to do"
(with the configure/secure follow-ups spelled out) when both exist — it never
overwrites an existing domain unless you name `configure` explicitly. When the
installer media is missing and there's no `.urls` file, it prints the browser
steps and asks for the path to the downloaded wget.sh instead of dying on
`installer.jar not found`.

## 3.0.2 (2026-07-13)

### iRouter: printable Dial Plan report

The iRouter's routing policy on paper (`blade/portal/report-irouter.html`,
reached from the iRouter service card's new **Printable Report** button):
Phase 1 prints every pipeline connector in order — its selectors (`${var}` ←
extracted from), source settings, and each translation table with its lookup
key, match strategy spelled out in words (exact / longest-prefix-wins /
integer-range), and key → sets-in-context rows; Phase 2 prints the routing
decision — routing tables (key → destination, including answer-with-status
rejects, stamped headers, and conditional headers with their `when`), or the
conditional clauses, or the direct route — plus the default route (or a
called-out warning that none exists). Backed by a new portal endpoint,
`GET /blade/portal/api/v1/config/{name}` (`PortalConfigResource`), which
returns any app or service's RUNNING configuration read from its
Configuration MXBean's `CurrentJson` over federated JMX — the running truth,
not the file on disk — preferring the Cluster-keyed (service) registration
and listing the engine nodes carrying it. The service detail page grew a
domain-keyed report registry, so future service reports plug in with one line.

### Flow: printable FSMAR Routing Plan + real SVG export

The Flow editor joins the report family (`blade/flow/report.html`): the callflow
diagram rendered exactly as the canvas draws it — the config is converted by the
same import servlet, re-rendered through the editor's own stylesheet and stencil
registry on a headless graph, and captured as standalone SVG via
`mxImageExport`/`mxSvgCanvas2D` (`flowUtils.graphToSvgString`) — followed by the
routing detail as tables: every state's triggers and ordered transitions
(when → next / routes / modifier), ingress source-matches, selectors, and the
egress exits. A **Print Report** toolbar button exports the *current* diagram
(unsaved edits included) and opens the report on it; the Report nav link renders
the live config instead. The **Export image** button now downloads a scalable
standalone SVG — the stock mxEditor action expected a server-side image servlet
and fell back to a bare `mxUtils.show` popup.

### Printable reports: Balancer, Trace, and Portal join Tuning

Three more admin apps grew a management-facing, print-to-PDF report page in the
same self-contained skin as the Tuning report (no CDN, no brand.css; status by
symbols and words, never color alone), each fed by the app's existing REST API:

- **Balancer — Site Health & Capacity** (`blade/balancer/report.html`):
  executive summary (endpoints up / impaired / call dialogs answered), per-site
  rollup, plans & failover tiers with per-endpoint state, RTT, and counters,
  a Node Agreement section calling out endpoints the engine nodes disagree on,
  and the health-checking config. The derived-state logic (`stateOf`,
  `buildIndex`, `worstState`, `siteRollup`) moved into a shared
  `balancer-model.js` consumed by both the live console and the report.
  **Bug fix found in the move:** `worstState` seeded its scan from `unknown`,
  so an endpoint every node saw as `up` could never rank better than unknown —
  the map's site markers read "0/N UP" and topology headlines "? unknown" even
  when everything was healthy. It now seeds from `up` (empty = still unknown).
- **Trace — SIP Call Trace Report** (`blade/callflow/report.html?session=…`):
  one captured call as a printable incident document — call summary
  (session, duration, From/To, apps, servers), the sequence-diagram ladder in
  print ink, and every SIP message in step order with its source reference.
  Reached from a "Print Report" button beside Save Snapshot or the new Report
  nav link (which lists captured calls when no session is given). The
  aggregation and ladder geometry moved into a shared `trace-model.js` used by
  the live viewer, the snapshot export (which now bundles it), and the report.
- **Portal — BLADE Deployment Inventory** (`blade/portal/report.html`):
  what is actually running, discovered live — admin applications and SIP
  services with name/URL/where-active, server lifecycle states, platform
  versions and applied patches (the latter two fetched same-origin from the
  Tuning console's API, degrading to a note when it isn't deployed). The
  cards API now emits a `servers` array per card: the JMX walk already visited
  every ServerRuntime for apps, and service MBeans carry their engine node in
  the federated `Location` key — both previously discarded.

### Tuning: printable OCCAS Performance Tuning Report

New Report page (`blade/tuning/report.html`, linked from the app nav): a
management-facing, print-to-PDF document — deployment identity and patches,
environment table, a tuning scorecard comparing every managed setting against the
recommended values with a headline "N of M at recommended", the Health Check
findings, and each node's JVM profile with its rationale. The recommended values
and findings logic moved into a shared `recommendations.js` consumed by both the
dashboard's Recommended buttons and the report, so the two can never disagree.
The report page is fully self-contained (no CDN assets) and status is conveyed
with symbols and words, not color alone.

The report opens with an **Executive Summary** written for a reader who won't
scroll into flag-level detail: environment scale (servers/CPUs/RAM), three stat
tiles (settings at recommended, critical risks, advisory findings), a per-area
rollup table, and a one-line recommended action. Findings now carry a severity:
**critical** is reserved for boot-blockers — flag/JDK combinations where the JVM
will refuse to start on its next restart (`-XX:+ZGenerational` below JDK 21,
CMS/ParNew on JDK 14+) — and both the report and the dashboard's Health Check
panel list critical findings first, labeled, ahead of advisory ones.

### Tuning: Recommended buttons on every editable panel

SIP Protocol (enables the engine call state cache — the panel's one universal
recommendation) and Domain (config archive on, 20 kept, config-change logging;
never touches production/development mode) join Server Tuning, JDBC Pools, OCCAS
Threads, and the two JVM templates. No global tuning profile by design: the domain
config itself is the global state and Config Archive already snapshots it.

### Tuning: Health Check panel — server state and restart

The OS & Limits table now leads the panel (findings below it), seeds a row per
configured server from the lifecycle runtimes — so a down engine shows as SHUTDOWN
instead of vanishing — and adds a State column plus a per-server Restart button.
Engines restart via force-shutdown + Node Manager start with the State column
polling the progress; restarting the AdminServer works wifi-router style: the page
counts down 90 seconds and reloads while Node Manager auto-restart brings the
server back (the server must be NM-started, as install.sh's boot service does). Also
fixed a JS name collision that rendered every RAM/swap value as "0m", and added a
boot-blocker finding for -XX:+ZGenerational on a pre-21 JDK.

### Tuning: Domain section (was "Domain Mode")

The domain card now covers more than production/development mode — all saved by one
Save button, with `*` marking restart-required settings (mode only). New, verified
against the DomainMBean: **Config Archive** (`ConfigBackupEnabled` +
`ArchiveConfigurationCount` — WebLogic jars the whole `config/` tree, BLADE JSON
configs included, to `configArchive/config-<n>.jar` on every activation; count 0
means keep-all, so enabling the archive pre-fills a bounded 20) and **Config Audit**
(`ConfigurationAuditType`: none/log/audit/logaudit, with a warning when an audit
option is selected but the security realm has no Auditing provider to receive the
records). Production mode is a single checkbox, per the WLS console convention.

### Tuning: JVM profile templates hardened

The two shipped JVM templates were re-audited. The G1 profile is now honestly named
"G1GC - Java 11+" (its `-Xlog:gc*` argument is fatal on Java 8); both templates add
`-XX:+ExitOnOutOfMemoryError` (heap dump, then fast exit so Node Manager restarts
the server and calls fail over) with a matching "Exit on OOM" checkbox in the
Performance flags; About texts now document each choice, including that IHOP 35 only
seeds G1's adaptive marking trigger and that ZGC's sub-millisecond pauses are a
design goal, not a guarantee. The template buttons are fixed points of their own
templates (clicking Deterministic (G1GC) on the shipped G1 profile changes nothing),
and the health check now flags contradictory explicit-GC flags and missing GC
logging on live servers.

### Tuning: per-server "Min Severity to Log"

Server Tuning now exposes WebLogic's server-level minimum log severity
(Emergency–Trace, recommended: Warning) as a runtime-effective dropdown per
server — no restart, no WLST/console access needed to quiet chatty subsystem
log noise.

### proxy-registrar and proxy-balancer upgraded to v3 (Proxy API → B2BUA fan-out)

Both services drop the v2 `Proxy` API and forward calls as forking B2BUAs on the v3
framework — the first users of `sendRequestsInParallel`/`sendRequestsInSerial`. Whether
they stay in the signaling path is now configuration, not code: with `session:passthru`
set (both samples default to true), the framework stitches the endpoints' Contacts and
drops out of the dialog after setup; without it they stay in the path as full B2BUAs,
relaying in-dialog traffic via the b2bua callflows inherited from the v3 `B2buaServlet`.
Because the fan-out primitives don't surface the dialogs' provisional responses, both
services send an immediate 180 Ringing when the fork starts (local ringback; a callee's
183 early media is not relayed).

- **proxy-registrar**: initial INVITEs fork to *every* registered contact — first 2xx
  wins, losers are CANCELed. Config: the proxy-only knobs (`addToPath`, `parallel`,
  `recordRoute`, `proxyTimeout`, `supervised`, outbound interfaces) are gone; a single
  `timeout` (seconds; sample 180) cancels all dialogs and answers 408. `proxyOnUnregistered`
  and `allowHeader` survive.
- **proxy-balancer**: the `plans` config model (`ProxyPlan`/`ProxyTier`) is unchanged —
  a `parallel` tier races its endpoints with `sendRequestsInParallel`, a `serial` tier
  hunts with `sendRequestsInSerial`, and a failed tier fails over to the next. Tier
  timeout 0/unset now defaults to 180s (a serial tier's timer drives the hunt and must
  never be 0). No plan for the request-URI host → 404. The `doResponse` branch-response
  hack is deleted.

### Proxy Balancer: selection strategies, endpoint health, admin dashboard

The balancer is now an actual load balancer, not just a failover router:

- **Tier strategies** — `ProxyTier.Mode` (v2 config model; freeze relaxed) gains
  `random` (equal-cost shuffled hunt — the LCR-style randomization) and `roundrobin`
  (per-node rotating offset) alongside `parallel` and `serial`. All hunt strategies
  order the list and reuse the serial machinery. The sample's tier 1 is now `random`.
  Round-robin state is per node by design. (A `hash` sticky-affinity strategy was
  built and then removed on review: stateless hashing cannot give correctness-grade
  affinity once health filtering re-homes keys, and real resource affinity belongs
  in the owning app via @SipApplicationKey — not in a stateless balancer.)
- **Endpoint health, wired both ways** — per-node `EndpointHealth` map (no shared
  cluster state), keyed by full endpoint URI (was host-only, which collided). Writers:
  the OPTIONS ping cycle (finally scheduled — self-rescheduling per node from
  `servletCreated`, re-reads `pingInterval` each cycle; 200 → up, else → down) and
  live dialogs (2xx → up, 503 → down honoring Retry-After as timed backoff; user
  responses like 486/603 deliberately ignored). Routing skips down endpoints, skips
  empty tiers, answers 503 when nothing is routable. Health resets on config publish.
- **Fan-out primitives (v2, freeze relaxed)** — both `sendRequestsInSerial` and
  `sendRequestsInParallel` gain an optional per-dialog observer overload (every dialog
  response, provisional + final: powers passive health marking and real 18x/183
  relay upstream in both proxy-registrar and proxy-balancer). Two serial-hunt bug
  fixes: provisionals no longer stop the dialog timer or get delivered to the final
  callback as if they were finals (a 100 Trying used to end the hunt), and a late
  487 after a timer CANCEL no longer double-advances the hunt.
- **Balancer admin app** (`proto/balancer`, context root `blade/balancer`, new
  `balancer` build profile in full.conf) — endpoint-health dashboard: plan/tier/
  endpoint rows × engine-node columns, each node's independent view side by side
  (disagreement between nodes is itself a network diagnostic). Status is shape+text
  (● UP / ■ DOWN / ◆ BACKOFF n s), color only reinforces. Reads the per-node
  `vorpal.blade:Name=proxy-balancer,Type=EndpointHealth` MBeans (explicit
  StandardMBean) over federated DomainRuntime JMX. Standard admin chrome: FORM auth,
  BLADEADMINSESSION, injected portal login.jsp, brand.css.
- Plan selection hardening: `"*"` default plan for unmatched hosts; non-SIP request
  URIs (tel:) no longer ClassCastException — they fall to the default plan.

### Configurator: single-line simple fields; required fields lose the [-] button

Simple fields (text, number, enum, password) now render on one line — label,
control, delete button — matching the checkbox layout, instead of stacking the
control on a second row. Multi-line editors (`format=textarea`) keep the stacked
layout. Validation errors wrap onto their own line below the control.

The `?` help badges are gone: a label or section title with a schema description is
now itself the hover target (dotted underline + help cursor as the cue), showing one
shared fixed-position tooltip. Fixed the
`@FormLayoutColumn` cell sizing (`flex-basis: 100%` in a column container is a
*height*, which Safari ballooned to hundreds of pixels per one-line tile).

Properties listed in their parent schema's `required` array no longer render a [-]
remove button — anywhere: top-level fields, nested objects, map entry values,
array items, and polymorphic variants (the last four render paths previously
ignored `required` entirely). The `*` required marker is gone — with removal
structurally impossible and defaults filling the value, it prompted no action.

Schema generation (v2 `SettingsManager.generateSchemaNode`, so v3 inherits it) now
reorders the root `properties` per the config class's effective `@JsonPropertyOrder`
(nearest annotation up the hierarchy), pinning the framework header — `version`,
`notes`, `logging`, `session`, `analytics` — to the top of every schema. victools'
sorter loses a property's order index when a subclass overrides the annotated getter
(e.g. `BalancerConfig.getVersion()`), which had let app properties render above
`version`. Schemas regenerate on next deploy.

### FSMAR3: app-originated requests egress again (regression vs FSMAR2)

OCCAS consults the AR at SEND time for application-originated initial requests; if
the AR names an app, the request is INTERNALLY DISPATCHED to it and
never reaches DNS or the wire. FSMAR3 treated every fresh composition as chain-top
(`previous="null"` → defaultApplication), so e.g. proxy-balancer's OPTIONS health
pings were delivered to the default application instead of egressing — FSMAR2 never
had this problem (it read `previous` off the request's session, always).

Fix: on a fresh composition, a CLIENT-transaction request (`isServer() == false` —
an app-originated send; the SIPREC @SipApplicationKey join case is a server
transaction, so the 8.3 fix is untouched) takes `previous` from its session's
application name, FSMAR2-style. The originating app's state typically has no
forward transition, the default-application fallback stays gated on
`previous == "null"`, FSMAR returns null, and OCCAS sends the request out. The
FSMAR log line now shows the true originator (`previous=proxy-balancer`).

### Proxy Balancer: v3 configuration model (BREAKING for existing balancer configs)

`ProxyBalancerConfig` (v2 `ProxyPlan`/`ProxyTier` shape) is replaced by
`config.BalancerConfig` in the service. Existing `proxy-balancer.json` files must be
rewritten — the regenerated `_samples` shows the new shape. What changed and why:

- **Named endpoint registry** — endpoints defined once at top level (name → `{uri,
  weight, enabled, ping}`), referenced by name from tiers. The name is the stable
  health/dashboard identity (URI edits no longer reset health); no duplication when
  the same box appears in several tiers/plans. Dangling references are warned at
  publish and shown as `! UNDEFINED` on the dashboard.
- **`weighted` strategy** — per-endpoint `weight` + smooth weighted round-robin hunt
  order (deterministic, nginx-style, same per-node counter as roundrobin: over any
  totalWeight consecutive calls each endpoint gets exactly weight first attempts);
  the strategy the flat `List<URI>` shape couldn't support.
- **Drain and ping opt-out** — `enabled: false` = no new calls, still monitored
  (shown `▢ DRAINED`); `ping: false` = health from live traffic only.
- **Plans are bare tier arrays** — the `ProxyPlan` wrapper held only `id`/
  `description` (per-element descriptions are banned in v3; `notes` covers it).
  Plan keys support `*.suffix` wildcards (longest wins) plus `"*"`.
- **`health` block** — `pingEnabled` (live toggle), `pingInterval`, and
  `defaultBackoff` for 503s without Retry-After (recovery when pings are off).
- **Ping verdict fix** — ANY final response except 408/503 now marks an endpoint
  alive: a 405 Method Not Allowed proves the box is up; the old 200-only rule would
  have marked OPTIONS-hostile endpoints permanently down.
- Tier `timeout` default (180s) is now explicit in the schema instead of a hidden
  constant. v2 `ProxyPlan`/`ProxyTier` remain in the framework untouched.
- **LCR-grade failover classification** — tier order is priority order (cheapest
  first = least-cost routing). Route-level failures (408/timeout, 480, 404, 5xx,
  3xx) escalate to the next tier; user-state and auth responses are relayed and
  NEVER escalate: 486 (called party busy, not a broken route), 401/407 (auth must
  reach the caller), 487, and all 6xx (RFC 3261 §16.7: no further branches after a
  global failure). Also fixes a real bug: a caller who CANCELed mid-hunt used to
  trigger tier failover from the losing dialog's 487 — new INVITEs up the cost ladder
  for a caller who was gone. Failover now also requires the caller dialog uncommitted.

### Proxy Balancer: geo map + live operations console (sites, RTT, history, counters)

The balancer dashboard grows from a status table into a three-view console
(`blade/balancer` → Endpoint Health: Map / Topology / Grid tabs), fed by new
instrumentation in the service. All config additions are optional — schema stays v3.

- **Sites** — new top-level `sites` registry (`name → {label, lat, lon}`), an optional
  `site` reference per endpoint, and `clusterSite` naming where the OCCAS cluster runs.
  Dangling site references warn at publish like dangling endpoint refs.
- **Map view** — sites placed geographically: Albers USA projection (with the AK/HI
  insets) when every placed site is US-bound, else a world projection. Site glyphs
  carry rollups by shape (solid circle all-up / diamond degraded / square down) plus an
  always-printed `n/m UP` count; traffic arcs from the cluster site animate when calls
  flowed to a site since the last poll; coordinate-less sites land in an "Unplaced"
  tray. Projection math via locally-vendored `d3-geo` + `topojson-client` + Natural
  Earth atlases (`webapp/map/`, licenses included, no CDN — the flow-editor precedent);
  all rendering stays hand-built SVG on brand.css.
- **Topology view** — per-plan pipeline (engines → tier → tier with failover arrows);
  endpoint cards show per-node status glyphs, an OPTIONS RTT sparkline, a heartbeat
  strip of recent observations (short bar up / full-height bar down — shape first),
  a traffic-share bar (watch the weighted 3:1 split prove itself), and counters; cards
  flash when they took calls since the last poll. Tiers over 12 endpoints render as a
  one-card summary (counts by state + active endpoints) that expands on demand —
  call-center-sized tiers don't dump hundreds of cards. Clicking a map site jumps here
  filtered to that site. Clicking any endpoint opens a detail panel: per-node RTT
  comparison, counters, and a time-stamped observation log.
- **OPTIONS RTT measured** — the ping cycle timestamps each send and records the
  round trip per verdict (the locally-generated 408 is not a round trip and is
  excluded). Divergent RTT on one engine fingers that network path, not the endpoint.
- **Observation ring + traffic counters** — `EndpointHealth` keeps a bounded ring
  (120 entries) of ping and passive observations and counts attempts/successes/
  failovers per INVITE dialog-final; all published through the health MBean JSON
  (`endpointDetails` carries the ring once per endpoint, not per tier row).
- **Health survives config publishes** — a node-level registry keyed by endpoint name
  carries `EndpointHealth` objects across publishes; a surviving name keeps status,
  history, and counters (previously everything reset to UP). Removed names drop; new
  names start fresh.
- **Fix: stale backoff neutralized DOWN** — `markDown` without a Retry-After used to
  leave an old, already-expired `downUntil` in place, so `isRoutable()` stayed true
  for an endpoint the ping cycle had just marked down. A plain down now clears the
  backoff window.

## 3.0.1 (2026-07-04)

### New: Trace (admin call-trace tool — display name; earlier notes call it "Callflow Viewer")

A new admin tool — `admin/callflow` (context-root `blade/callflow`, finalName
`blade-callflow`) — that surfaces BLADE's signature feature in the admin tier: it shows the
real lambda-based callflow source as a browsable, syntax-highlighted gallery, so "your call
logic reads top-to-bottom" stops being a claim on a slide and becomes something you can point at.
(Started in `proto/`, promoted to `admin/` 2026-07-03: module moved, `callflow` added to the
default/full build profiles, and an `ear-callflow` profile added to `apps/admin` — it now ships
in `blade-admin.ear` like every other admin app.)

- **Source is read LIVE from the deployed apps — nothing is bundled in the viewer.** (Replaces
  the first cut's build-time harvest.) Every WAR already packages its `.java` next to its
  `.class` (parent-pom resource include); the framework JAR now does too (its `-sources.jar`
  opt-out was reverted), so framework callflows ride inside every app. A new
  `framework.v3.source.SourceMXBean`/`Source` inventories those files per app —
  `vorpal.blade:Name=<app>,Type=Source[,Cluster=…]`, callflow classes flagged by a no-init
  `Class.forName` probe — and `SourceRegistrar`, a `@WebListener` **inside the framework JAR**
  (Servlet 3.0 scans `WEB-INF/lib`), registers it for every app automatically: zero app code,
  zero v2 changes, and customer-built apps appear in the gallery the moment they deploy.
- `CallflowsAPI` walks the Source MBeans over federated DomainRuntime JMX and pins all reads to
  ONE node — `CallflowSettings.sourceServer` (e.g. `engine0`, the sample-generation node that
  carries no traffic), or the lexicographically first `Location` when unset — so browsing never
  touches the busy engines. The per-app manifest is the whitelist (an MBean only answers for a
  class its own scan inventoried). Curated titles/blurbs for the eight flagship callflows now
  live as a display-side annotation map in `callflow.js`, keyed by simple class name; unknown
  (e.g. customer) callflows still appear, titled by class name.
- **Services-first gallery + self-registering callflows.** The sidebar lists the RUNNING
  SERVICES; open one (accordion) and see only the callflows that service *implements* — not
  the ~20 framework flows every WAR happens to carry. "Implements" is the union of the app's
  own callflow classes (scan provenance: `.java` from `WEB-INF/classes`) and the framework
  flows the app has actually instantiated. The latter comes from a new v3 mechanism:
  `v3.Callflow`'s no-arg constructor records the concrete class in a per-app
  `v3.source.CallflowRegistry` (one set-add per construction), so `B2buaServlet`'s
  `new InitialInvite(this)` marks `InitialInvite` as b2bua's callflow with zero app code.
  `chooseCallflow` is untouched — dispatch stays imperative; the registry is observation, not
  routing. The Source manifest gains a live `used` flag per class. Trade-off: the observed
  half fills with traffic, so a framework-only app appears in the gallery after its first
  handled call (own-code callflows always show); v2-only proxy flows never self-register.
  Verified by `CallflowRegistrySmokeTest` (5/5).
- **Trace transport + Traces page — the chain-tracing loop is closed.**
  Node side (all `framework.v3.diagnostics`, zero v2 edits): `TraceLog` holds per-app statics —
  a bounded ring buffer (2000 steps) of armed calls' `CallStep`s plus the live `Diagnostics`
  arming rules; `v3.Callflow` consults the rules ONCE per `SipApplicationSession` (first
  outbound send, one-boolean hot path when disarmed, decision cached in `TRACE_DECIDED_ATTR`)
  and publishes every recorded step to the buffer. `Trace`/`TraceMXBean`
  (`vorpal.blade:Name=<app>,Type=Trace[,Cluster=…]`) exposes read (`StepsJson`/`RulesJson`) and
  control (`arm`/`disarm`/`clearSteps`); registered per app by `TraceRegistrar`, a second
  framework-JAR `@WebListener`. Rules are in-memory only — a trace session is "arm, reproduce,
  disarm"; nothing persists across restarts. Viewer side: `TracesAPI` sweeps EVERY node's Trace
  MBeans (traffic lands anywhere — unlike Source reads, which pin to one idle node) and fans
  `arm`/`disarm`/`clear` out to all of them, so one operator action arms the whole app chain;
  `traces.html`/`traces.js` merge all steps into per-call timelines by `X-Vorpal-Session` —
  call list (time · chain `analytics ▸ proxy ▸ hold` · step count), per-step rows
  (`#3 proxy ← 200 · ProxyInvite.lambda$process$1:43`), and clicking a step opens the LIVE
  source (Source MBean) with the emitting line marked (▶ gutter + border, line-numbered, not
  color-only). Arming strip: attribute/regex/max-captures form, armed-rule counts, disarm/clear/
  refresh + optional 5s auto-refresh. Verified: `TraceLogSmokeTest` 13/13 (ring eviction,
  arm/disarm, JSON round-trip incl. escaping), prior smoke tests still 9/9 + 16/16, full build
  green.
- **Trace eventing rebuilt on the sequence-diagram spine (supersedes the two entries below).**
  The right recording spots are the exact places v2 draws its ASCII
  sequence-diagram arrows (`Logger.superArrow` call sites) — message, direction, AND handling
  callflow all in scope, under the SAS lock — killing the dispatch-time capture + handler
  back-fill scaffolding. Implementation, with v2's logic untouched:
  - **v2: access widening ONLY** (18 members, binary-compatible, zero logic): the private
    helpers the dispatch bodies call became `protected static` (`captureAllowHeader`,
    `saveCallerInfo`, `applyOrigin/DestinationSelectors`, `log*Diagnostics`,
    `logCallflowDispatch`, `mergeEarlyDialogSession`, `applySessionExpiration`,
    `applyKeepAlive`) or `protected final` for the instance ones (`recoverFromRequest/
    ResponseError`, `followRedirect` — final so a same-signature customer method is a loud
    compile error, never a silent override), plus four constants and
    `initialSipServletContextEvent`.
  - **v3.AsyncSipServlet / v3.Callflow carry COPIES of the v2 bodies** (`doRequest`,
    `doResponse`, servlet `sendResponse`; callflow `sendRequest`/`sendResponse`) with
    `Callflow.traceEvent(...)` beside each superArrow — the only diff vs the originals
    (verified by normalize-diff). Each copy names its v2 source range for manual sync.
    `v3.B2buaServlet` re-parents onto `v3.AsyncSipServlet` and copies
    v2.B2buaServlet's small layer (chooseCallflow + doNotProcess + getIncomingRequest +
    listener hooks), so the dispatch copy exists once.
  - **traceEvent** is the single recording spine (exactly one caller per message per app — no
    dedup markers): RECEIVE pins the handler FQN (`chooseCallflow` result at dispatch, callback
    owner via `$$Lambda` trim, or servlet) with method hint `process`; SEND pins the exact
    emitting line via `captureStep`, and — being at the arrow spots — records the message
    AFTER v2 stamps Vorpal-ID/session-expiration/keep-alive headers: true as-sent wire content.
    Arming + header-aware session-id resolution ride along. Send arrows fire before
    `response.send()` for the same session-invalidation reason v2's arrows do; the
    reliable-provisional branch gets a traceEvent even though v2 draws no arrow there (a v2
    diagram gap the trace shouldn't share). Proxy arrows record as `proxy`, which gives
    partial proxy visibility.
  - **Deleted:** `recordArrival`, `assignArrivalHandler`, `TRACE_IN_RECORDED_ATTR`,
    `wrapReceiving`/`recordIn`, `recordInboundRequest`; `CallStep` is immutable again.
  - **Viewer:** an in-step (no line pin) now highlights the handling method's DECLARATION —
    `traces.js` finds `process(` in the loaded source client-side. Received rows read
    "received by <Class>".
  - **Callback receives resolve to the enclosing method** (a received
    180 showed InitialInvite source with no highlight). Every `Callback` is a serializable
    lambda — `writeReplace` → `SerializedLambda` reveals the declaring class and
    `implMethodName` (`lambda$processContinue$…`), so the in-step pins
    `InitialInvite.processContinue` and the viewer highlights that declaration. Introspection
    runs on ARMED calls only; falls back to the `$$Lambda` class-name trim.
  - **Inheritance-aware pins** (TransferInitialInvite sent a 180 with
    `?:-1`). Thin subclasses send from INHERITED code, so the emitting frame carries the base
    class's name — `captureStep` now matches any ancestor frame (stopping before the v3/v2
    Callflow plumbing) and records the FRAME's class, keeping the line aligned with the file
    shown (`InitialInvite.processContinue:215`, not an unmatchable `TransferInitialInvite`).
    Receive mirror: a dispatched callflow pins the class that DECLARES `process`
    (`processDeclarer` reflection walk) — highlighting a 17-line subclass shell marks nothing.
  - Verified: `TraceEventSmokeTest` 26/26 (handler pin, status labeling, captureStep line
    pin, inherited-send base-frame pin, process-declarer pin, servlet-level sends, disarmed
    no-op, header id resolution, lambda owner + enclosing method resolution); prior suites
    12/15/16; viewer harness incl. declaration-highlight; copies normalize-diff clean; full
    build green. Live: same transfer-test checklist as below.
- **Arrival tracing at the servlet dispatch point (v3 servlet bases).** The strongest form of
  "coming": new `v3.AsyncSipServlet` and `v3.B2buaServlet` shims (~15 lines each, extending the
  frozen v2 classes — v2 untouched) override `doRequest`/`doResponse` to record every inbound
  request AND response via the new static `v3.Callflow.recordArrival` BEFORE any app code can
  touch the message — so an armed trace shows the message as received next to the message as
  sent, the diff that catches in-app garbling. True arrival order (fixes the B2BUA
  received-after-forwarded ordering), covers responses with no registered callback (fixes the
  fire-and-forget gap), and the arming decision now happens at dispatch. Deduped against the
  callflow-level fallback per message object (`TRACE_IN_RECORDED_ATTR`), so both hooks coexist;
  a disarmed pass leaves the message unmarked so later capture isn't blocked (glare-queue
  redispatch also deduped). Opt-in is the Group-1 pattern — a one-line base-class swap:
  framework v3 servlets re-parented (`BladeServlet`, `TesterServlet`, `IRouterServlet` — the
  latter records arrivals now even though its proxy sends stay untraceable until the proxy
  rework), plus ten app servlets (tpcc, options, proxy-registrar, context, transfer, presence,
  crud, queue, hold, analytics, test-b2bua). Still v2-based: the proxy family (ProxyServlet)
  and the inert legacy test-client. Disarmed cost: one attribute read per message. Verified:
  new `ArrivalSmokeTest` (reflect-proxy SIP messages: armed capture with raw text, per-message
  dedup, disarmed-doesn't-mark, response labeling), all prior suites still green, full build
  green.
  **Live-verify fix (2026-07-04, first real run):** arrival steps landed in a "(no session id)"
  bucket — dispatch runs BEFORE v2 populates the `VORPAL_SESSION` attribute, so the read-only
  `getVorpalSessionId(appSession)` overload came up empty on each app's first message even
  though the inbound `X-Vorpal-ID` header named the call. `recordArrival` now resolves like v2
  does moments later — the header-aware `getVorpalSessionId(request)` overload (mints only at
  the true chain head; wrapped so a resolver failure still records the step id-less).
  `ArrivalSmokeTest` grew to 16/16 incl. header resolution + attr store-back.
  **Handler back-fill (same day):** arrival steps showed the servlet with
  no source highlight — the handler genuinely isn't known at dispatch (`chooseCallflow` hasn't
  run). Since SIP dispatch is synchronous, the v3 servlet bases now back-fill after
  `super.do*` returns: `recordArrival` returns the arrival `CallStep`, and
  `Callflow.assignArrivalHandler` finds the first `out` step of the same call recorded after it
  in the ring — that step's class/method/line IS the handler acting (ground truth, e.g.
  `BlindTransfer.process:<its first send>`), and the arrival adopts the pin (`CallStep`'s pin
  fields became back-fillable; ring-based scan so it works after BYE invalidates the session).
  A handler that sends nothing synchronously honestly keeps the servlet pin. Viewer shows
  back-filled in-steps as `Class.method:line · received` with the line highlighted.
  `ArrivalSmokeTest` 19/19 (back-fill, quiet handler, other-call sends never claimed). Same run also
  taught a non-bug: softphone-driven transfers (Bria acting on the REFER itself) arrive as new
  external dialogs and correctly get a NEW Vorpal id — route transfers through the `transfer`
  service (FSMAR) to keep the chain inside BLADE. The transfer stack needed no code for that:
  `Transfer` + all four flavors, `TransferInitialInvite`, `TransferAPI`/`CallflowAckBye`/
  `KeepAlive` (via `ClientCallflow`) and `TransferServlet` were already on v3.
- **Traces carry the raw SIP messages, coming AND going.** Every recorded step now embeds the
  wire message (`CallStep.message` — the container renders the message as UTF-8 text;
  capped at 16KiB with a truncation marker) plus a `direction` field.
  Outbound (`out`) steps are the existing send-override capture, message attached. Inbound
  (`in`) steps come from the only seams v3 owns without touching frozen v2: the response/ACK
  callbacks of `sendRequest`/`sendResponse` are WRAPPED on armed calls (recording each arrival
  at its true moment before the app lambda runs — wrapper captures only `this` + the original
  callback, both serializable, so continuations still failover), and an inbound request
  (INVITE/BYE/re-INVITE) is recorded when the callflow first responds to it
  (`response.getRequest()`, deduped by a request attribute). Two documented gaps:
  fire-and-forget sends (null lambda) never get a wrapper — substituting a callback where the
  app registered none would change v2 response dispatch — so their responses aren't recorded;
  and in a forward-before-answer B2BUA the received INVITE records after the forwarded one
  (arrival time isn't observable from v3). Viewer: timeline arrows are now direction-based
  (sent →, received ←; legacy data falls back to the old kind convention), received rows read
  "received by <Class>", and the step detail shows the raw message in a bordered monospace
  pane above the source view — in live mode AND inside saved snapshots (the message rides the
  embedded JSON automatically; expect larger snapshot files). `Trace` MBean JSON gained the
  two fields; `TracesAPI` passes them through untouched. Ring stays 2000 steps/app — with
  messages that's a few MB per armed app, ceiling ~32MB if every step hit the cap. Verified:
  CallStepSmokeTest 12/12, TraceLogSmokeTest 15/15 (CRLF + escaped-quote message round-trip),
  CallTraceSmokeTest 16/16, viewer harness 31/31 (arrows, message pane live + snapshot,
  legacy-step fallback). Live check: arm, one call, expect `← INVITE` / `→ 180` rows with
  message text.
- **Trace snapshots — share a trace with people who have no OCCAS access.** "Save Snapshot" on
  the Traces page downloads the captured calls as ONE self-contained `.html`: the raw trace data
  (embedded as a `<script type="application/json">` block, `</` JSON-escaped so source text can't
  terminate it), the source file behind every step (fetched once per unique `app|className` via
  the existing `api/source`), `traces.js` itself, and both stylesheets — `brand.css` with the
  `blurred.jpg` backdrop swapped to a data URI, so the glass look survives offline. Recipients
  double-click and get the same call list → timeline → marked-source-line experience with zero
  server. Assembly is entirely client-side in `traces.js` (`saveSnapshot`/`buildSnapshotHtml`);
  `TracesAPI` learned nothing new. The same script powers both pages: with
  `window.BLADE_TRACE_SNAPSHOT` set it renders embedded data and skips all fetches/arming
  controls (element lookups guarded). "Load Snapshot" reads a saved file (or raw JSON) back into
  the live viewer for side-by-side use; Refresh returns to live. The embedded JSON doubles as the
  machine-readable format. Note: a snapshot carries application source — share with the same
  care as the code. Docs page gained Traces + Snapshots sections.
- **Renamed to "Trace".** The admin app's display identity is now **Trace** — topbar appmark,
  page titles, portal-deck card (`CallflowSettings` `@SchemaAbout name="Trace"` + repointed
  tagline/description), and docs. More concise; conveys purpose at a glance. Deliberately NOT
  changed: the deployment identifiers keep the historical `callflow` name (context-root
  `blade/callflow`, WAR `blade-callflow`, Java package/classes, config-file name) — so the rename
  needs no redeploy and no config-file migration.
- **Gallery removed — the Source tab supersedes it.** The standalone Gallery page
  (`callflows.html` + `callflow.js`, the services-first source browser) and its nav link are
  gone; the **Source** tab in Traces now shows the real code, pinned to the emitting line. The
  backend is untouched — `CallflowsAPI /source` and the `v3.source` MBeans still serve source for
  the Source tab (only the unused `/apps` gallery feed is now dead but harmless). Overview + docs
  reworded; dead Gallery-only CSS (`cf-layout`/`cf-list`/`cf-service*`/`cf-chip`/…) trimmed.
- **Traces page fills the window; panes scroll, not the page.** The arming bar is one compact
  control row (form + actions on the same line, armed-rule status as a thin line below); the
  captured-calls/timeline pane and the tabbed detail pane grow to the bottom of the viewport and
  scroll internally — up, down, and (for the wide sequence diagram) left/right — rather than
  making the whole page taller. All viewport-derived, so it rescales with the browser window
  (`.tr-app` scoping in `callflow.css`; narrow screens fall back to normal page scroll).
- **Sequence (ladder) diagram — the "who talks to what" view.** The Traces detail panel is now
  three tabs — **Sequence · Message · Source** (so the diagram, raw SIP, and code no longer stack
  and shove each other off-screen); picking a call opens Sequence, picking a timeline step reveals
  Source, and clicking a ladder arrow stays on Sequence. The Sequence tab draws the selected call's
  steps as a UML sequence diagram: one lifeline per party, one arrow per message HOP, in time order. Built from scratch as inline SVG in `traces.js`
  (`buildLadder`/`renderLadder`) — deliberately NOT mxGraph: the Flow app's mxGraph is a ~2.4 MB
  `document.write` loader built for interactive editing with no sequence layout, and inlining it
  would bloat/break the self-contained snapshots. The from-scratch SVG adds a few KB of vanilla
  JS and rides into snapshots for free (a `<section id="tr-ladder">` was added to both the page
  and `buildSnapshotHtml`). No framework/JMX/API change — it consumes the same in-memory
  `call.steps` the timeline already builds. **Correlate by Call-ID, don't parse addresses** (this
  is the correctness fix after the first cut mislabeled hops): in a routed chain a message is
  logged twice — app N sends (`out`), app N+1 receives (`in`) — and its `From`/`To` are END-TO-END
  (they name the ultimate caller/callee, not the next hop), while co-located BLADE apps share one
  host so SIP addressing can't tell them apart. So `buildLadder` pairs an `out` with the `in` that
  received THE SAME wire message, keyed by **Call-ID + CSeq** (a message keeps its Call-ID hop to
  hop; a B2BUA gives each dialog its own, so `test-uas → bob` — a dialog no traced app receives — stays
  an egress to bob and is never mis-paired with an unrelated INVITE some other app happened to
  receive next; the first cut keyed on method+time and drew `test-uas → proxy-registrar`). One
  arrow per hop, between the two app lanes. `From`/`To` name only the leftover boundary steps — the
  first receive (real caller) and an `out` nobody received (real external callee) — via
  `Logger.from/to` (URI user, else host; Contact/Via fallback; `(network)` when unparseable).
  **Lane order**: BLADE apps form the spine in first-hop order; external endpoints pin to the edges
  (a party that first *sends* into the chain = caller, left; one that first *receives* = callee,
  right) — so an app reached by a side branch lands in the app spine, never wedged between the
  caller and the first app. Responses flow back leftward. Lifelines: apps boxed + solid, peers
  dashed. **Timeline and diagram are linked both ways**: selecting a timeline step highlights the
  hop it belongs to (a hop carries both its `out` and `in` step indices); clicking a hop (delegated
  handler on the SVG) selects its `out` step, driving the source/message panes. Selection is shown
  by a heavy line + band + bold label, never color alone (colorblind-safe). Viewer harness (35/35)
  plus a B2BUA chain fixture (distinct per-dialog Call-IDs) confirm `alice | transfer | test-uac |
  test-uas | proxy-registrar | bob` with `test-uas → bob` correct and the responses paired back.
  Method+time is the fallback only when a step carries no message. Docs page updated.
- Registered on the portal deck via `CallflowSettings` `@SchemaAbout`. Ships in
  `blade-admin.ear` (promoted from `proto/` — see above).
- **Tier-3 foundation landed (v3.Callflow instrumentation).** The previously-empty
  `org.vorpal.blade.framework.v3.Callflow` now carries its first real behavior: it overrides the
  two `send*` lambda overloads to record a `CallStep` (new) pinning the EXACT source line that
  emitted each outbound message — the correlation the v2 sequence-diagram log can't give (it logs
  only the callflow class name). Captured into an ordered `List<CallStep>` on the
  `SipApplicationSession` (`getTrace(...)` reads it back). **v2 is untouched/frozen** — a callflow
  opts in by extending v3 instead of v2; only the 2-arg overloads are overridden (the no-arg ones
  delegate to them, so overriding both would double-count). Verified by `CallStepSmokeTest`
  (9/9, container-free) — including the key case: a `sendRequest` inside a response lambda
  captures the lambda's own line.
- **Chain-aware call tracing core (the "which app in the string misbehaved" engine).** Built on
  the above: `CallStep` now carries the `X-Vorpal-Session` id (stable across the whole routed app
  chain) and a timestamp; `framework.v3.diagnostics.CallTrace` + `CallTraceAggregator` merge the
  per-app steps of one logical call into a single ordered timeline that names the app behind every
  message. Tracing is **gated per call** — `Callflow.enableTrace(appSession)` arms it; unarmed
  calls cost one boolean and record nothing, so it's safe to leave in production. Arming policy is
  `Selector`-gated and count-capped: `diagnostics.Diagnostics` (framework-level, Configurator-
  editable) holds `TraceRule`s (a `Selector` on From/any header + `maxCaptures` self-disarm) and
  `armFor(request)` decides once at the initial request. Verified by `CallTraceSmokeTest` (16/16,
  container-free) — including a 3-app chain merged from scrambled input, culprit located by name,
  and the capture cap. (The arming hook, trace delivery, and the viewer's chain-timeline UI landed
  the next day; see "Trace transport + Traces page".)
- **Service migration to v3.Callflow — Group 1 done.** Nine leaf service callflows that extend
  `Callflow` directly (options, queue, proxy-registrar Register/Invite, proxy-balancer ping,
  presence Publish/Subscribe, hold's not-allowed, tpcc DialogAPI) were swapped to `v3.Callflow`
  (one-line import change; behaviour identical, tracing dormant). QueueCallflow needed a one-token
  fix (a `Callflow`-typed local held a v2 `Terminate` — retyped to `Terminate`). Then the NON-proxy
  framework callflow bases were migrated too — 19 roots across b2bua (InitialInvite, Reinvite,
  Passthru, Terminate, ByeOld and CancelOld — both since deleted), transfer, 3PCC (AbstractCallflow3PCC,
  ClientCallflow),
  the callflow package (CallflowHold, …), and the v3 tester flows; their subclasses inherit it. To
  avoid the entanglement class-wide, the framework roots use a fully-qualified `extends
  …v3.Callflow` and keep their import, so the simple name `Callflow` still means v2 for any
  polymorphic local. **Proxy flows (`ProxyInvite`, `ProxyCancel`, `IRouterInvite`) are deliberately
  left on v2** — the SipServlet Proxy API bypasses `Callflow.sendRequest()`, so it's untraceable and
  misses the accumulated sendRequest fixes. Framework + all 13 services compile clean; the v3 diagnostics smoke tests still pass.

### New: `v3.CallflowResponse` — one configurable response, any shape

Replaces the hard-coded `Callflow481` (deleted; it was unused — see the callflow usage audit)
and supersedes the v2 `CallflowResponseCode` (code + phrase only; still present, still used by
the transfer service). Fluent: any status code, optional reason phrase, optional headers
(`addHeader` semantics), optional body — `setContent(body, contentType)` requires both, since
a body without a Content-Type is malformed — and an optional `onAck(...)` lambda for the one
case that needs more than fire-and-forget: a 2xx to an INVITE forms a dialog and the far end
ACKs. Designed for final responses; system-header edits throw per JSR-289 (coding error, not
hidden). Being v3, it self-registers in the gallery and traces like any other callflow.
`ByeOld` and `CancelOld` were also deleted (unused, "not supposed to be there"); dangling
javadoc references to `Callflow481` in the v2 package-info files now point at
`CallflowResponse`.

### New: `framework.v3.media` — RFC 3264 hold/mute/resume, blackhole retired

The v2 hold/mute family audit found the 2543-era patterns
and several outright bugs; the whole family is rebuilt in a new `v3.media` package and the v2
classes are DELETED (`CallflowHold`, `CallflowHoldRelease`, `CallflowMute`, `CallflowUnmute`,
`CallflowResume`, `AbstractCallflow3PCC`, `SdpDirection` + their smoke tests). What was wrong
and is now right:

- **Perspective bug (v2 CallflowMute muted the wrong dialog).** Direction attributes read from
  the SDP sender's perspective; forcing `recvonly` into the offer makes the *target* the
  sender. v3 `MediaDirection.reverse()` owns the flip: `CallflowMute` drives the target to
  `recvonly` by offering `sendonly`, per RFC 3264 §6.1's answer rules.
- **No failure handling (v2 threw on 486/491).** `createAck()` was called on any response.
  v3 `CallflowMediaDirection` guards provisionals and non-2xx on both dialogs; when the target
  rejects the rewritten offer, the peer's open offer is still answered (`a=inactive`, media
  parked, logged severe) instead of leaving its 200 retransmitting.
- **Blanket `sendrecv` wiped per-stream state.** v3 captures pre-change directions on the
  target `SipSession`; `CallflowResume` restores them per m-line (a video stream that was
  inactive stays inactive); `CallflowUnmute` remains the deliberate blanket-`sendrecv`.
- **Session-level direction attrs were left to contradict m-lines** (v2 `SdpDirection`); v3
  `SdpMedia.forceDirection` strips them.
- **The blackhole is gone.** v3 `CallflowHold` (answer-side; `services/hold` + the tester
  migrated) builds a PROPER answer via `SdpMedia.buildInactiveAnswer`: our own `o=` line
  (stable per-dialog session id, version incremented per answer, RFC 3264 §8), our real
  address (the interface the INVITE arrived on) — never `c=0.0.0.0` (RFC 2543 hold; RFC 3264
  §8.4 keeps it only for backward-compat receiving; breaks RTCP/ICE) — discard-port (9)
  m-lines with the offer's formats/rtpmap, `a=inactive` (legal against any offered
  direction), offered port-0 streams stay rejected. Offerless-refresh replay cache retained.
  Multipart SIPREC in, plain `application/sdp` out. `CallflowHoldRelease` (bare 200, no SDP —
  an offer/answer violation, never a media operation) has no successor; `CallflowResume` is
  the real "release hold". The v2 `Callflow.hold()`/`buildHoldAnswerSdp` helpers remain
  (frozen v2 surface) but nothing in the tree calls them.

Verified: `SdpMediaSmokeTest` 26/26 (perspective, capture/restore, idempotence, mixed-case,
answer-builder incl. IPv6 + port-0, multipart SIPREC round-trip); all prior smoke tests pass;
full build + javadocs green. Known
limits, deliberate: no automatic 491 retry timer (caller retries; parked-inactive recovery
applies) and `CallflowHold` answers echo the full offered format list rather than picking one.

### Blackhole sweep — every remaining 2543-era SDP site fixed or ruled

Audit of blade for the same diseases the v3.media rebuild fixed. Fixed:

- **tpcc create-dialog is now OFFERLESS**. `DialogAPI.createDialog` no longer sends the static blackhole offer
  (constant deleted, along with a 50-line commented-out duplicate and the TODO `process()`
  stub, now fail-loud); `CreateDialog` answers the party's offer in the ACK via
  `v3.media.CallflowHold.inactiveAnswerFor(...)` — RFC 3725 Flow I create-and-park, media
  recoverable until `connectDialogs` bridges. Bodiless ACK only if the party's 200 itself
  carried no offer (logged).
- **`v3.tester.ScriptedAnswer`** (the engine behind test-uas scenario answers) now answers
  with the same RFC 3264 inactive SDP instead of the v2 blackhole helper — so the test tier
  no longer speaks the deprecated pattern at the thing being tested. `inactiveAnswerFor` was
  extracted from `v3.media.CallflowHold` as a public static (message-typed: works on requests
  AND on the 200-carrying-offer case) and is now the single shared implementation.
- **Deleted** the unfinished `test-uac` `tpcc/Simple.java` stub (empty lambdas, never
  referenced). Docs de-blackholed: tpcc v1 + test-uas + test-uac tpcc package-infos, and the
  hold service package-info (which described `HoldInvite`/`HoldBye` classes that don't exist)
  rewritten to the real HoldServlet → v3.media architecture.

### v3 proxy drop-out (`session.passthru`) — foundation

First cut of the config-driven proxy replacement: a forwarding v3 callflow (initial INVITE in,
initial INVITE out) can leave the dialog after setup so caller and callee exchange ACK/BYE/media
directly, with OCCAS out of the route set — no SipServlet Proxy API, so it's a traceable Callflow
that inherits every `sendRequest` fix. New `SessionParameters.passthru` (default false, forwarder-
apps-only) flips the *same* callflow between B2BUA and proxy per network. Logic lives in the
`v3.Callflow` `sendRequest`/`sendResponse` overrides, deduced from `request.isInitial()`. On the
outbound 2xx it disables Record-Route (`LooseRoutingHelper`) and manually invalidates both dialogs +
the app session (no ACK/BYE returns, so OCCAS won't auto-invalidate). The symmetric Contact-stitch
(`peerContact`) is wired via the peer DIALOG's remote target: once a dialog is up, OCCAS holds
the peer's Contact as that dialog's remote target (it IS the in-dialog request-URI), read
through new `LooseRoutingHelper.remoteTarget(SipSession)`. Framework + all services compile; smoke tests pass.

### Files app: restart the AdminServer to apply a hand-edit

The Files editor edits the WebLogic-owned descriptors (`config.xml`, `coherence.xml`,
`lifecycle-config.xml`, …) that the running AdminServer holds in memory and can flush back over
a hand-edit. The editor now offers a **Restart AdminServer** action so a saved edit actually
takes effect (and is not clobbered).

- **Tier-aware.** Each registry entry (`EditableFile`) carries a `consumer` tier
  (`ADMIN`/`ENGINE`/`BOTH`/`NONE`). The restart button only appears for `ADMIN`/`BOTH` files;
  for `ENGINE` files (approuter.xml, sipserver.xml, coherence) the editor says plainly that an
  AdminServer restart won't apply them — they need the file pushed to the engine nodes and
  those bounced, which this action does not do.
- **Forced, via Node Manager, from a detached process.** A webapp hosted on the AdminServer
  can't restart its own JVM, so `ServerControlAPI` launches `misc/start-admin-nm.sh` **detached**
  (new session via `setsid`/`nohup`) with `NM_ACTION=restart`; the script runs outside the
  dying JVM and drives `nmConnect → nmKill → nmStart`. It's a *forced* stop on purpose — a
  graceful shutdown would flush in-memory config over the edit. The browser polls
  `api/server/health` and reloads when the server returns.
- **Off by default, fail-loud.** `FilesSettings.serverControl.scriptPath` is empty until the
  operator sets it (absolute path to `start-admin-nm.sh`, with `.nmsecret` beside it); the
  endpoint reports "not configured" rather than guess. The webapp never handles the NM password.
- New: `ConsumerTier`, `ServerControlConfig`, `ServerControlAPI`; `start-admin-nm.sh` gains
  `NM_ACTION=restart`. **Existing `files.json` keeps working** (new fields default), but to see
  the button, set `consumer` on the AdminServer-owned entries and configure `serverControl`.

### Portal: SIP service cards

The admin portal launcher now shows a second **SIP Services** tier below the administration
tools. SIP services have no console of their own, so each card is a documentation/configure
entry: it carries the service's name, tagline, and description, and opens that service's
configuration in the Configurator. The cards are discovered the same way the admin deck is —
`PortalCardsResource` keeps the Cluster-keyed `vorpal.blade …Type=Configuration` MBeans the
admin pass discards, and reads each card's text from the service's `@SchemaAbout` schema
identity. Service config classes were given `@SchemaAbout` (replacing the older
`@SchemaTitle`) to supply that text.

A service appears on the deck **only once it carries authored `@SchemaAbout` identity** — the
curation gate that keeps the test tier (`test-uac`/`uas`/`b2bua`) and assorted internal config
MBeans off the customer-facing deck. The crud service gets its identity from a new
`CrudSettings` subclass (between `CrudConfiguration` and `CrudConfigurationSample`) rather than
from `CrudConfiguration` directly, so the `@Inherited` `@SchemaAbout` does not leak onto the
test-suite's `TesterConfiguration` hierarchy, which extends `CrudConfiguration`.

### Retired: `proxy-router`

The `proxy-router` service (the "Reductive Reasoning Router") was moved to `retired/` — the
**iRouter** universal config-driven proxy supersedes it. It is no longer discovered or built
by the standard build; build by hand with `./mvnw -f retired/proxy-router/pom.xml package` if
ever needed for reference.

### Tuning app: "About this deployment" panel

The Tuning dashboard now opens with an **About this deployment** card that reads back, at a
glance, what BLADE is running on:

- **BLADE** — version (`WebLogic-Application-Version`, i.e. `<revision>-<build>`), build
  date, license, and copyright, read from the bundled framework JAR's `MANIFEST.MF`.
- **Platform** — OCCAS / WebLogic / Coherence product versions parsed from the Oracle-home
  install inventory (`inventory/ContentsXML/comps.xml`), plus the live domain name, config
  version, JVM, and OS. The Oracle home is resolved from `oracle.home`/`bea.home`/env, falling
  back to `platform.home`'s parent.
- **Applied patches** — the one-off patches from the OPatch inventory
  (`inventory/patches/*.xml`: each file's `patch-id` + `description`).

(Deployed-app inventory stays in the portal launcher, not here.) New REST endpoint
`GET /blade/tuning/api/v1/about`. Every source degrades to an empty value rather than failing
the panel.

### `deploy.sh`: one env file drives the whole deploy

`deploy.sh` was reworked so a single command deploys an entire environment from its
`build-profiles/deploy/<env>.conf` profile. **`./deploy.sh <env>`** (no tier) now deploys
all four tiers in dependency-safe order — **shared → fsmar → admin → services** — so the
shared library is always in place (≥ spec-version 3.0) before any WAR that references it;
`undeploy` walks the reverse order (library last). `./deploy.sh <env> <tier>` still does a
single tier for dev loops.

- **The `<target>` positional argument is gone.** Each tier's WebLogic target is read from
  the conf (`wls.targets.admin` / `wls.targets.cluster` / `wls.targets.both`) instead of
  being retyped on the command line. **Migration:** drop the target from any scripted
  `./deploy.sh <env> <tier> <target>` calls → `./deploy.sh <env> <tier>`.
- **`engine.nodes`** (new conf key): the FSMAR fat JAR is `scp`'d to every listed engine
  host's `approuter/`, not just one. Back-compat: falls back to a single `ssh.host`, then to
  a local `cp` into `approuter.dir`. This is an operator-time push.
- **`deploy.services`** (new conf key): optional CSV allowlist narrowing which service WARs
  deploy (`*`/empty = all built). Admin ships as one EAR, so it stays all-or-nothing.
- `<env>` may now be a profile **name** or a **path** to a conf file.
- Fixed a latent fragility: `read_prop` no longer aborts the script (via `set -o pipefail`)
  when an optional conf key is absent.

### Library deploy artifacts renamed `vorpal-blade-library-*` → `blade-*`

The three deployable library filenames lost the `vorpal-` company prefix and the redundant
`-library` segment: `blade-framework.jar`, `blade-fsmar.jar`, `blade-shared.war` (was
`vorpal-blade-library-framework.jar` / `-fsmar.jar` / `-shared.war`). *Vorpal* is the
company, *BLADE* is the project — the deploy units now read as the project's. **Only the
Maven `<finalName>` (build output) changed.** The Maven coordinates / `artifactId`s are
unchanged (`org.vorpal.blade:vorpal-blade-library-framework`, …), so the framework jar still
lands in each skinny WAR's `WEB-INF/lib` as `vorpal-blade-library-framework-<ver>.jar` (named
by artifactId) and the `packagingExcludes` skinny-WAR filter is untouched. `build.sh`/`deploy.sh`
reference the new `blade-*` filenames; the admin EAR is `blade-admin.ear`.

### WebLogic shared library renamed `vorpal-blade` → `blade-shared` (spec-version 3.0)

The shared library's `Extension-Name` (the identity WebLogic matches `<library-ref>` against)
changed from `vorpal-blade` to `blade-shared`, and its `Specification-Version` from `2.0` to
`3.0` (aligning the shared library with the framework's 3.0 line). This is a **coordinated**
change — the `Extension-Name` in `libs/shared`'s manifest, the `<library-name>` +
`<specification-version>` in **all 30 referring WARs'** `weblogic.xml`, and
`deploy.sh`'s `SHARED_LIB_NAME` (the `-Dname` of the library deployment) all moved together.
A WAR whose `<library-name>` doesn't match the deployed library's `Extension-Name` fails to
deploy (unresolved library reference), so they must stay in lockstep.

**Deploy order:** `<exact-match>` is `false`, so a WAR requires the library version to be
**≥** its referenced version. Deploy the new `blade-shared` 3.0 library **before** redeploying
any WAR that now references 3.0 — an old `vorpal-blade` 2.0 library still on the server would
fail the `≥3.0` check. (The shared library's `<context-root>` — a fixed deploy id — is
unchanged.)

### Services tier: dropped `blade-cluster.ear` — deploy service WARs individually

The services/cluster EAR (`blade-cluster.ear`) is gone. OCCAS 8.3 gives no visibility into
what's deployed inside an EAR, and the services tier has no equivalent of the admin portal to
enumerate its apps — so a bundled services EAR was an opaque blob. Each service now deploys as
its own WAR (`hold.war`, `proxy-router.war`, …), visible individually in WebLogic. The build
already emits these WARs to `dist/<ver>/services/`, and `deploy.sh <env> services` already
loops them when no EAR is present — so no deploy.sh code change was needed. The EAR aggregator (`services/cluster`) was deleted; its `cluster` Maven profile and build-profile entries were
removed. **The admin EAR (`blade-admin.ear`) stays** — the portal makes it self-describing.

### `admin/watcher` retired

The headless config auto-publish shim moved to `retired/watcher/` (excluded from the build,
not shipped). It was already standalone-only (never in `blade-admin.ear`); the Configurator's
auto-publish covers the same need. Its `pom.xml` profile, build-profile entries, `build.sh`
classifier line, and javadoc-collection entry were removed.

### New `proto/` incubator; `admin/security` + `admin/test-console` moved there

Apps that aren't ready to ship now live under **`proto/`** instead of `admin/`. They still
build — `build.sh` discovers `libs/admin/services/test/proto`, and they compile under the
`full` profile — but are **excluded from the everyday `default`/`production` builds and are
never bundled in `blade-admin.ear`**. `proto/security` and `proto/test-console` moved there
(removed from `default.conf`/`production.conf` and from the `ear-security`/`ear-test-console`
EAR profiles). **All new apps start in `proto/`**; promote one by moving it to `admin/` (or
`services/`) and re-adding its `ear-<name>` profile. Mirror of `retired/` at the other end of
the lifecycle. (The proto poms' `login.jsp` web-resource path was repointed from `../portal`
to `../../admin/portal` for the deeper directory.)

### FSMAR config is un-versioned by filename, with auto-upgrade on load

The FSMAR App Router now reads `config/custom/vorpal/fsmar.json` (was `fsmar3.json`) — the
**version lives inside the config** (the framework `version` field), not in the filename.
On load it version-dispatches:

- a current (v3) `fsmar.json` loads as-is;
- a pre-3 / FSMAR 2-shaped config (a `version` < 3, or a `previous` map with no `states`) is
  **auto-upgraded to FSMAR 3 in memory** via `Fsmar2Converter` before deserialization;
- if `fsmar.json` is absent, it falls back to the legacy `fsmar2.json` filename and upgrades
  that — so an existing FSMAR 2 domain keeps routing after the jar swap, no file rename needed.

Every auto-upgrade logs loudly (SEVERE + the converter's REVIEW/NOTE items). Because the
converter **fails closed** (unconvertible conditions become `when:"false"`), a forgotten
migration under-routes and logs rather than mis-routing — but the intended path is still to
open the config in the Flow editor, review the conversion, and re-save it. The Flow editor's
publish/load targets moved to `fsmar.json` to match.

Mechanism: new `Settings.domainFile()` seam (framework) for the legacy-filename fallback, and
`FsmarSettings`/`FsmarSettingsManager` (in `libs/fsmar`) overriding the `readConfigTree` /
`createSettings` seams. Upgraders stay typed Java; no executable upgrade rules in the schema.

### FSMAR 2 retired; FSMAR 3 is now the un-versioned canonical FSMAR

FSMAR 3 is now *the* FSMAR. The module `libs/fsmar3/` was renamed to `libs/fsmar/` and its
artifact de-versioned from `vorpal-blade-library-fsmar3.jar` to `blade-fsmar.jar` (version
belongs in MANIFEST.MF, not the filename; the `vorpal-`/`-library` strip is noted above). The
legacy **FSMAR 2** module moved to `retired/fsmar2/` and is **excluded from the standard
build** — no Maven profile references it, and `build.sh` only discovers modules under
`libs/`, `admin/`, `services/`, `test/`. It can still be built by hand
(`./mvnw -f retired/fsmar2/pom.xml package`).

Internals are unchanged this pass (least churn): the runtime package stays
`org.vorpal.blade.library.fsmar3`, the SPI provider stays
`…library.fsmar3.AppRouterProvider`, and the config file stays `fsmar3.json`. Only the
build *output* (jar) and module *directory* lost the version number.

**Deploy note:** the FSMAR fat jar (now `blade-fsmar.jar`) previously meant FSMAR 2; it now
means FSMAR 3. A domain that drops in the new jar over an existing `fsmar2.json` keeps routing
— the engine auto-upgrades the legacy config on load (see the un-versioned-by-filename note
above), logging loudly. No simultaneous file swap is required; the recommended path is still to
open the config in the Flow editor, review the FSMAR 2 → 3 conversion, and re-save as
`fsmar.json`.

### FSMAR config model moved into the framework JAR

The FSMAR 2 and FSMAR 3 **configuration/data model** classes now live in the
framework, leaving only the App Router runtime in the two FSMAR fat JARs:

| Was (`libs/fsmar`, `libs/fsmar3`) | Now |
|---|---|
| `org.vorpal.blade.library.fsmar2.{AppRouterConfiguration, State, Trigger, Transition, Action, AppRouterConfigurationSample}` | `org.vorpal.blade.framework.v2.fsmar.*` |
| `org.vorpal.blade.library.fsmar3.{AppRouterConfiguration, State, Trigger, Transition, Ingress, Egress, Placement, Diagram, AppRouterConfigurationSample, Fsmar2Converter}` | `org.vorpal.blade.framework.v3.fsmar.*` |

The runtime stays in `org.vorpal.blade.library.fsmar2`/`fsmar3` (`AppRouter`,
`AppRouterProvider`, FSMAR 3's `Fsmar3Metrics`/`RouteTrace`/`RoutingState`), so
the `META-INF/services` SPI registration is unchanged and the fat JARs still
drop into `approuter/` as before. Because the framework JAR is bundled in every
WAR (and shaded into the fat JARs), admin-tier tools — the Flow editor in
particular — can now use the FSMAR model and `Fsmar2Converter` directly without
linking the engine fat JAR. Existing `fsmar2.json`/`fsmar3.json` files load
unchanged (configs key on logical Jackson type names, not class FQNs).

### Flow editor opens FSMAR 2 configs and saves them as FSMAR 3

Opening a legacy FSMAR 2 configuration in the Flow editor (file, paste, or
"Load live") now converts it to FSMAR 3 on import via the framework
`Fsmar2Converter` (new `/fsmarConvert` servlet). The editor shows a conversion
summary — state/transition/selector counts plus any REVIEW/NOTE items — and a
read-only preview before loading; the editor only ever saves FSMAR 3. Anything
that cannot be converted faithfully becomes `when:"false"` (fail closed) with a
REVIEW warning, so a conversion gap narrows routing rather than widening it.

### FSMAR 2 → 3 conversion is now lossless

Three FSMAR 3 capabilities were added so the conversion no longer loses
behavior:

- **Repeating headers.** `AttributeSelector` gained an opt-in `allInstances`
  mode that reads *every* instance of a repeating header (joined), and the
  Expression `matches` operator is existential over those instances ("any
  instance matches"). This restores FSMAR 2's scan-every-instance behavior for
  `contains`, `value`, and parameter operators (e.g. matching any `Via`,
  `Route`, or `Diversion`). Single-valued conditions are unchanged.
- **`${regionLabel}`.** A new pseudo-variable exposes the JSR-289 routing region
  label; FSMAR 2's `Region-Label` condition maps to it.
- **Quoted values.** Expression string literals accept a `\'` escape, so a match
  value containing an apostrophe (e.g. a display name) is representable.

### Flow round-trip preserves retired fields

The Flow import/export round-trip no longer silently drops a retired
`description` field (on selectors and egress nodes); like any unknown field it
is preserved verbatim, while the engine continues to ignore it.

### Admin-tier WARs renamed `blade-<app>.war`

Every admin webapp's output WAR is now prefixed `blade-` so its WebLogic app
name can't collide with the like-named services-tier WAR (e.g. admin
`blade-crud.war` vs. a service `crud.war`). The `<finalName>` in each
`admin/*/pom.xml` and the matching `<bundleFileName>` in `admin/ear/pom.xml`
were updated together; the generated `application.xml` web-uris follow.

| Source module | Old WAR | New WAR | Context root (unchanged) |
|---|---|---|---|
| `admin/portal` | `portal.war` | `blade-portal.war` | `/blade/portal` |
| `admin/redirect` | `blade-redirect.war` | `blade-redirect.war` | `/` |
| `admin/api` | `api.war` | `blade-api.war` | `/blade/api` |
| `admin/configurator` | `configurator.war` | `blade-configurator.war` | `/blade/configurator` |
| `admin/files` | `files.war` | `blade-files.war` | `/blade/files` |
| `admin/crud-editor` | `crud-editor.war` | `blade-crud.war` | `/blade/crud-editor` |
| `admin/flow` | `flow.war` | `blade-flow.war` | `/blade/flow` |
| `admin/tuning` | `tuning.war` | `blade-tuning.war` | `/blade/tuning` |
| `admin/security` | `security.war` | `blade-security.war` | `/blade/security` |
| `admin/logs` | `logs.war` | `blade-logs.war` | `/blade/logs` |
| `admin/analytics-console` | `analytics-console.war` | `blade-analytics.war` | `/blade/analytics` |
| `admin/test-console` | `test-console.war` | `blade-test.war` | `/blade/test-console` |
| `admin/javadoc` | `javadoc.war` | `blade-javadoc.war` | `/blade/javadoc` |
| `admin/watcher` | `watcher.war` | `blade-watcher.war` | `/blade/watcher` (standalone) |

The three "console/editor" apps got short names — `blade-analytics`,
`blade-crud`, `blade-test` — instead of mechanical `blade-analytics-console`
etc. **Context-roots did not change**, so bookmarks, portal cards, SSO cookies,
and config-file names (`blade-tuning.json`, derived from the context path) are
all unaffected. Only the standalone deploy path changes the registered app name
(`deploy.sh` uses `basename(war)`): a domain that previously deployed, say,
`configurator` standalone must **undeploy the old `configurator` app** before
deploying `blade-configurator` — the EAR path (`blade-admin.ear`, one app) is
clean. `build.sh`'s manifest classifier, `DEPLOYMENT.md`, and `README.md` were
updated to match.

### FSMAR 3: route-back egress (detour out, resume the flow)

An egress can now **return**. Draw a line from an egress node back to a state
and it becomes a `ROUTE_BACK` exit: the call goes out to the egress's routes
(an external media server, transcoder, SBC), and when it comes back the flow
**resumes at that state**. No line out = `ROUTE_FINAL` as before (the call
leaves OCCAS for good). The exit kind is inferred from the diagram topology —
there's no modifier dropdown anymore.

This works because OCCAS already round-trips our routing state: on `ROUTE_BACK`
the container BASE64-encodes the App Router's `stateInfo` into the route it
pushes back to itself, and re-invokes the AR (directive CONTINUE) with that
exact `stateInfo` when the call returns. So FSMAR needs no special detection — it sets the
return state as its `currentStateId` when issuing the `ROUTE_BACK`, and resumes
there on the continuation hop. In the config a route-back egress is a transition
with `routeModifier: ROUTE_BACK` whose `next` is the resume state; `diagram`
records the egress's `returnState`.

**`RoutingState` slimmed for the wire.** Because `ROUTE_BACK` serializes
`stateInfo` into a SIP Route URI, `RoutingState.config` is now **transient** —
the whole configuration is no longer carried on the wire (it was). The engine
re-binds the current config snapshot on each invocation. Trade-off: a config
reload mid-call now applies to that call's later hops instead of being pinned —
acceptable, and it keeps the route-back Route header small at 1000+ CPS.

The sample shows it: anonymous callers detour through a media server
(`media-greeting`) and resume at `b2bua`.

### FSMAR 3: a state's id is now separate from its application

A state used to be keyed by the application that runs there — the states-map key
*was* the app name. That made it impossible to invoke one application **twice**
on a call-path (e.g. a B2BUA once per subscriber dialog): on each continuation hop
the engine recomputed "where am I" from the SIP session's last application name,
so two states sharing an app name were indistinguishable.

Now a state has an **id** (its unique map key) distinct from its **`app`** (the
application it invokes). Two states can share an `app` under different ids:

```json
"b2bua-caller": { "app": "b2bua", … },
"b2bua-callee": { "app": "b2bua", … }
```

- `app` is optional and defaults to the id, so the common one-instance-per-app
  case is unchanged (no `app` field). A transition's `next` is a **state id**.
- The engine (`AppRouter`) carries the current **state id** in its `stateInfo`
  (`RoutingState.currentStateId`) and resumes from it rather than re-deriving it
  from the session — which is what lets the two states be told apart. The
  application to invoke is resolved through the target state's `app`.
- New pseudo-variable `${previousState}` (the state id); `${previousApp}` remains
  the application name.
- Flow editor: a **State ID** field (defaults to the name); a node whose id
  differs from its app shows the id as a qualifier so duplicate-app boxes read
  distinctly. The Route Simulator visits each instance as its own hop.
- The sample demonstrates a two-dialog B2BUA (`b2bua` → `b2bua-callee`, both running
  `b2bua`).

This is a config-shape change with no migration.

### FSMAR 3: egress exits (the mirror of ingresses)

Ingresses made each SBC a real entry state classified by source IP. Egress is
the symmetric idea at the *other* end of the callpath: where a call **leaves
OCCAS**. Routes are pointless on a transition between two apps inside OCCAS (the
next app routes itself) — they only matter on the final hop, which is an egress:
either an explicit external destination (carrier, PBX) or a return toward the
origin SBC.

- **Engine fix (`libs/fsmar3` `AppRouter`)** — a matched *terminal* transition
  (no `next`) that carries `routes` now produces a real JSR-289 routing decision
  (`createRouterInfo` with a null application name), applying the routes and
  `routeModifier`. Previously such routes were silently dropped — the one place
  they make sense was the one place the engine ignored them. The
  default-application fallback is guarded so an egress hung off the entry state
  isn't clobbered.
- **Editor** — a new **Egress** node (the mirror of the ingress gateway). Draw a
  transition into it; set the exit's route URIs and kind (**to destination** =
  `ROUTE_FINAL`, **back to origin** = `ROUTE_BACK`) on the node. The transition's
  own route editor is hidden for app-to-app hops (routes belong at the egress).
  Egress nodes round-trip through `diagram.egresses`, matched to their terminal
  transitions by (routes, routeModifier).
- **Route Simulator** — shows the egress as the final outcome ("the call left
  OCCAS via its routes") rather than a downstream fall-through.
- **Sample config** — adds a `to-carrier` (`ROUTE_FINAL`) off-net exit and a
  `back-to-origin` (`ROUTE_BACK`) blocklist exit.

### Flow editor: graceful recovery from an expired admin session

When the admin session (`BLADEADMINSESSION`, 1h idle) expired mid-edit, the
Flow editor's next call to a FORM-auth-protected `/fsmar*` endpoint surfaced
raw HTML in the UI — usually `Export failed: 500 …
MaxPostSizeExceededException: MaxSavePostSize [4096] exceeded`. That 500 comes
from WebLogic's FORM-auth save-post buffer: it tries to stash the POST body to
replay after re-login, but the multi-KB mxGraph XML overruns the fixed 4096
cap. (That cap is *not* a `weblogic.xml` web-app knob — `max-save-post-size`
belongs to the `weblogic-application-client` descriptor — so there's nothing to
raise per-WAR.)

Now all editor calls route through a single wrapper (`js/flowSession.js`,
`window.flowRequest`). On a response that is actually the auth layer talking
(401/403, a login page, or the save-post 500), it shows a "Your admin session
expired — Log in" banner instead of dumping HTML into the editor, and parks the
request. Clicking **Log in** opens the portal (`/blade/portal/`) in a popup;
after you authenticate and close it, the shared session cookie is refreshed and
the parked request retries automatically — now with a valid session, so it
completes normally (no save-post, no 500). The diagram lives in the mxGraph
model the whole time, so nothing is lost. No background keep-alive; idle
sessions still time out per policy. The portal popup also closes itself the
moment login completes (it's same-origin, so the editor watches it land back on
the portal), so the parked action retries without the user closing it by hand.

The editor also now warns before you leave the page (close tab / refresh /
navigate away) when the diagram has edits that were never published — the work
lives only in the in-memory model, so this guards against losing it. The flag
is cleared on publish and on load/import.

### One spelling for pseudo-headers/variables (lowerCamelCase)

The v3 selector layer used to accept every spelling of each synthetic name
(`Origin-IP`/`OriginIP`/`originIP`, `Request-URI`/`requestURI`/`RequestURI`/`ruri`,
`Peer-IP`/`peerIP`, `Transport`, `IsSecure`, …). Standardized to ONE spelling
each — lowerCamelCase with acronyms uppercase: `originIP`, `peerIP`,
`requestURI`, `transport`, `isSecure`, `clientCertSubject`, `clientCertIssuer`,
`tlsCipher`, `reasonPhrase`, `body`. The alias spellings are gone from
`Selector.readSource` and `MessageHelper`; a config still using an old spelling
falls through to a real-header lookup (→ null). Real SIP header names
(`From`, `To`, `Call-ID`, …) are untouched. Also fixed an inconsistency: the
router published the context var as `requestUri` but read it as `requestURI` —
now `requestURI` everywhere (engine, RouteSimulator, RouteTrace JSON, the
FSMAR2→3 converter, sample, docs). FSMAR2 config files keep their own
`Request-URI` spelling — the converter maps it to the v3 canonical.

### `insubnet` operator + sample with two SBC ingresses

The v3 expression engine gains an `insubnet` operator for **real CIDR
matching**, backed by the already-bundled `ipaddress` library:
`${originIP} insubnet '10.20.0.0/16'`. True subnet math at any boundary
(/18, /26, …), IPv4 and IPv6; a bare IP on the right means exact match;
unparseable input evaluates to false (never throws mid-routing). This is the
honest answer to source-IP matching — the old string `matches` regex only
worked at octet boundaries and couldn't do arbitrary CIDR.

The FSMAR3 sample now demonstrates it: two ingress SBC entry states,
**Atlanta** (`10.20.0.0/16`) and **Dallas** (`10.30.0.0/16`), classified by
`${originIP}` via `insubnet`. Each is a real entry state routing its calls
out its own site gateway; the default ingress (`null`) catches everything
else. The sample sets `diagram.ingresses` so it renders as ingress clouds
in Flow.

### Flow editor: ingresses are real FSMAR entry states

Multiple ingress clouds (SBCs) are now honest, not decoration. An ingress box
is a genuine FSMAR state with its OWN selectors and arrows; the `"null"` state
became a thin **dispatch layer** that classifies inbound traffic by a
per-ingress **Source match** (`when` expression, e.g.
`${originIP} insubnet '10.20.0.0/16'`) and bypasses it into the matching
ingress state — using the existing bypass loop, no engine change. The
**default ingress = the `"null"` state** ("any source"); with no named
ingresses it's exactly the old single-entry model. Per-ingress selectors are
real now (different SBCs, different header conventions), fixing the old
all-gateways-collapse-to-null selector asymmetry.

- `Diagram` reshaped: `states` (positions, incl `"null"`) + `ingresses`
  (state name → `{match}`). `Gateway`/`from`/`to` retired — an ingress is a
  state, so edges connect to it directly.
- Export emits each ingress as a real state and generates its source-dispatch
  transition on `"null"` (`dispatch-<name>`, leading the trigger so
  classified traffic wins first-match). Import absorbs those dispatch
  transitions (re-derived from each ingress's match, not drawn as arrows).
- Editor: ingress node panel gains a **Source match** field; selectors are
  per-ingress. Validator warns on a matchless named ingress / a missing state.
- Egress unchanged this round (a transition `next:"null"` + routes, drawn into
  the default box).
- **Breaking:** the `diagram` shape changed again
  (gateways/from/to → ingresses). Old-shape diagrams don't round-trip; re-save
  from Flow.

### Config cleanup: drop `about`/notes; FSMAR3 declares version 3

- **`about` removed framework-wide.** The `About` class (operator `notes`) is
  deleted and the `about` field is gone from the base `Configuration` — app
  identity already lives developer-side in `@SchemaAbout`, `notes` had no
  readers, and the empty `"about": {}` cluttered every config. Backward
  compatible: the SettingsManager mapper ignores unknown keys, so existing
  customer files with an `about` block still load (the key is dropped on next
  save). The Flow validator still tolerates a stray legacy `about` without a
  typo warning.
- **FSMAR3 config baseline version is 3.** `AppRouterConfiguration.getVersion()`
  defaults a missing version to 3, and the generated sample emits
  `"version": 3`. The framework `version` field now encodes the FSMAR
  *generation* for this config lineage, which lets the loader spot a pre-3
  fsmar file and run the `Fsmar2Converter` transform. Other services' version
  counters are independent and unchanged.

### One login page: portal master injected into every admin WAR at build time

The ten per-app login pages (rewritten lookalikes of the portal's hand-built
`login.jsp` — three drifted variants, missing the backdrop, remember-me, and
footer) are deleted from source. Each admin WAR's pom now injects the portal
master byte-identically at packaging time via maven-war-plugin
`webResources`, at whichever path that app's `form-login-page` expects. One
source file; drift is structurally impossible. Runtime assets were already
centralized (unauthenticated `/blade/portal/brand/*` + `/blade/portal/assets/*`);
JSTL comes from the `vorpal-blade` shared library, so the master runs in
every WAR. See SECURITY.md.

### Flow editor: Gateways replace Ingress/Egress clouds

One cloud type — **Gateway** (SBC, trunk, carrier) — where direction lives
on the arrows: an edge OUT of a gateway is ingress traffic (a transition in
the `"null"` state), an edge INTO one is egress (`next: "null"`). The same
SBC no longer has to be drawn twice, and an administrator's multi-SBC
topology now survives reload: the `diagram` section is restructured
(`states` placements, `gateways` list, `from`/`to` attachment maps keyed by
transition id — or `state/METHOD/index` for id-less transitions, which
degrade to first-gateway attachment if reordered). The neutral gateway
shape carries direction as drawn arrows, not color-coding (the old
purple-in/orange-out scheme). Legacy Ingress/Egress elements in saved XML
diagrams still open and export as gateways. Null-state selectors
concatenate from all gateways on export and land on the first on reload
(known v1 asymmetry). The validator warns on duplicate gateway labels
(duplicates merge on reload).

**Breaking:** the `diagram` schema changed from the earlier flat placement
map to the structured `Diagram` class. Re-save from Flow to regain a stored
layout.

### Flow editor: hand-tool panning + auto-position; Configurator form hints

- **Hand tool pans the canvas**: dragging the background with the pan tool
  slides the view (explicit view-translate drag — tracks client coordinates
  and consumes the gesture, so the rubberband can't fight it; clicking a
  cell still selects). Grab cursor while active. Ctrl+Shift-drag panning
  still works in any mode.
- **Auto-position toolbar button** re-runs the hierarchical left-to-right
  layout on the whole diagram and centers it. Imports also center the view.
- **Live JSON view** (curly-braces toolbar button): a read-only window
  showing the FSMAR 3 JSON for the diagram being edited, refreshed
  (debounced 400 ms) on every model change — drag a box or draw an edge and
  watch the config update. Mid-edit unexportable states (e.g. a dangling
  edge) display the named reason instead of going blank.
- **`@FormLayout(collapsed = true)`** — new framework form hint (emitted as
  `x-collapsed`): the Configurator renders the property's section minimized
  even when it has data. `readOnly = true` now also works on complex
  properties (object/map/array): the whole subtree renders disabled.
- The fsmar3 `diagram` property is annotated collapsed + read-only, so the
  Configurator shows it as a minimized, non-editable section — visible,
  but clearly owned by the Flow editor.

### Flow editor: single-artifact workflow — FSMAR JSON carries its own layout

The two-file workspace (mxGraph XML for layout + FSMAR JSON for routing) is
gone. `AppRouterConfiguration` gains an optional `diagram` section — a map of
state name → `Placement{x,y}` (reserved keys `(ingress)`/`(egress)` for the
clouds) — so one JSON file holds both the routing semantics and the editor
layout. Only geometry is stored, never duplicated semantics, so a Configurator
edit can't make the diagram lie; states without a stored position are
auto-laid-out. The field had to be typed into the config class: the
SettingsManager mapper fails on unknown properties, so a bare `diagram` key
would have broken the engine's config load.

- Export emits `diagram` from live cell geometry; import honors stored
  positions (grid fallback per state). Round-trip covered by new smoke tests.
- Importing a config with no diagram runs the bundled mxHierarchicalLayout
  left-to-right — a bare hand-written config renders as a readable callflow.
- The editor's Save/Open buttons now use FSMAR JSON as the native file
  format (legacy mxGraph XML files still open, sniffed by leading `<`).
- The import dialog gains **Load live fsmar3** (GET on the publish servlet),
  completing the no-files loop: Load live → edit → Save to fsmar3.
- **Load sample** (was "Load example") now serves the canonical generated
  sample `_samples/fsmar3.json.SAMPLE` instead of a hardcoded JS copy that
  had drifted from `AppRouterConfigurationSample` — one source of truth.

**Deploy order matters**: engines must get the new FSMAR jar (now `blade-fsmar.jar`)
before any diagram-bearing config is published, or the old class rejects the
unknown `diagram` field on load.

### Flow editor: publish straight to the live fsmar3 config

The FSMAR Export dialog gains a **Save to fsmar3** button. A new
`FsmarPublishServlet` writes `config/custom/vorpal/fsmar3.json` on
AdminServer — the same file and mechanism as a Configurator save — and the
engine-tier SettingsManager reloads it live. The JSON is re-parsed through
Jackson before writing, so malformed edits are rejected instead of
clobbering a working config. Download / Copy remain for source control and
lab transfers. Also: the export/import dialogs now size to the viewport and
are resizable (the fixed 600×500 window clipped the validation findings),
and the property panels' CSS actually loads now — panel styles moved to a
shared `css/panels.css` linked from flow.html, because jQuery's
fragment-load discards the fragment pages' `<head>` styles.

### Fix: Flow editor toolbar icons

`config/wftoolbar-commons.xml` references 24 toolbar icons under `svg/`, but
only three (simulate, server-in, server-out) ever existed — every other
toolbar button rendered as a broken image and 404'd in the console. Authored
the 21 missing SVGs in the same hand-drawn `currentColor` style.

### Fix: 403 Forbidden on Flow and Test Console admin apps

`admin/flow` had its `<security-role-assignment>` blocks commented out
("temporarily disabled for development") and `admin/test-console` never had
them. With no assignment, WebLogic maps each declared role to a same-named
principal — no group is literally named `Admin`, so every user landed in zero
roles and got 403 after a successful FORM login. Both weblogic.xml files now
carry the standard four `<externally-defined/>` assignments
(Admin/Operator/Monitor/Deployer), matching the rest of the admin tier. All
other admin apps, services, and test WARs audited — no other mismatches.

## 3.0.0 (2026-06-12)

### iRouter: routing decision re-dispatched onto a container thread

`IRouterInvite` now wraps `applyRouting` in a 0-ms ServletTimer. When the
pipeline contains an async connector (REST), the connector chain completes on
the HttpClient executor thread, where the container has no call context —
`request.getProxy()` in `executeRoute` threw an NPE. The timer fires the routing
decision on a container thread with appSession context regardless of which
thread completed the chain; sync-only pipelines just take one extra 0-ms hop.

## 2.9.9 (2026-06-10)

### Enterprise SIP test suite: scenario-driven test-uac / test-uas + Test Console

The test pair grows from "load script + parameter tricks" into one
scenario-driven testing toolkit — BLADE's SIPp replacement. Core insight:
simulated tests and real-call manipulation are the same thing with two call
sources, and the message-transformation engine already existed (v3 CRUD).

**New framework subsystem `framework.v3.tester`** (shared by both WARs):

- `TesterConfiguration extends CrudConfiguration` — adds a `scenarios` map
  (+ `defaultScenario`, `originate` load defaults) on top of the CRUD
  `ruleSets`/selectors/maps/plan machinery, so scenario selection and message
  transformation reuse the proven engine and the Configurator edits all of it
  schema-validated.
- `Scenario` — role (`originate` / `answer` / `b2bua`), optional template,
  referenced ruleSet and/or inline rules, `ResponseScript`, assertions.
- `ScriptedAnswer` — generalizes TestInvite/TestRefer: ordered status steps
  with per-step delay/reason/SDP control, REFER transfer (NOTIFY handshake),
  auto-BYE. The `status=`/`delay=`/`refer=` URI shorthands still work
  unchanged (they synthesize an ephemeral scenario) — existing SIPp scripts
  keep passing.
- `LoadEngine` / `OriginateCallflow` — the test-uac load generator, moved to
  the framework and made scenario-aware (CPS + concurrent pacing preserved
  verbatim). Originated calls apply rules to requests AND responses, validate
  the final status against `expectFinal` (`2xx`, `!5xx`, … — the Rule
  statusRange syntax), and evaluate **assertions**: v3 `Expression`
  predicates over per-call variables (`${lastStatus}`, `${statusSequence}`,
  `${setupMs}`, `${index}`, plus anything a rule `read` captured).
- `SipMessageTemplate` / `TemplateLoader` — the template engine, extracted
  and hardened: mtime-based hot reload (no more cache invalidation hack),
  MimeHelper-backed multipart merge (template SDP wins, softphone SDP
  preserved otherwise), Contact param-merge via the framework.
- `TesterMetrics` / `ScenarioStats` / `ScenarioReport` — per-node,
  per-scenario lock-free counters: status distribution, latency buckets with
  p50/p90/p99/avg/max, expectation mismatches, assertion pass/fail/warn.
- `TesterControl` / `TesterMXBean` — per-node JMX control surface
  (`vorpal.blade:Name=<app>,Type=TesterControl`): startLoad/stopLoad/
  status/report as JSON, registered via the explicit-StandardMBean pattern.
- `TesterServlet` — abstract base both WARs extend: scenario resolution
  (URI param → translation plan → shorthands → configured default → built-in
  default), endpoint vs B2BUA routing, lifecycle rule application.

**CRUD engine additions**: `KeepOnlyPartOperation` (`keepPart`) collapses a
multipart body to the part(s) matching a content type — the SIPREC-strip as
one operation; `MimeHelper` gains string-based `parseParts`, `compose`,
`keepOnlyPart`, public `extractBoundary`; `MessageHelper` now guards the
`Contact` system header (merges parameters like `+sip.src` instead of
throwing); `Rule.matchesStatus` is public (reused by `expectFinal`).

**test-uac / test-uas** shrink to thin leaves. Both hand-rolled multipart
parsers are gone (replaced by MimeHelper); the four test-uas callflows fold
into `ScriptedAnswer`. REST API gains `GET /api/v1/loadtest/report` and
`POST /reset`; `start` accepts `scenario`. The single-call
`POST /api/v1/connect` now honors its request fields (the hardcoded
`siprecInvite.txt` body-stuffing debug leftover is gone) and accepts
`template`/`scenario`. Legacy config fields still load: test-uac's top-level
`template` remains functional, and `fromAddressPattern`/`toAddressPattern`/
`requestUriTemplate`/`duration` feed into the new `originate` block.
test-uas keeps strip-multipart-to-SDP as its built-in default scenario.

**New admin app `admin/test-console`** (`blade/test-console`, in
blade-admin.ear, portal card via SettingsManager metadata): discovers every
tester node's `TesterControl` MBean over federated JMX, starts/stops runs on
all nodes at once, and renders per-node status cards plus an aggregated
per-scenario metrics table (counters summed across nodes; latency shows the
worst node — percentiles don't merge). State conveyed by text/shape, not
color alone.

### FSMAR 3 Route Simulator, call replay, and live heat overlay (Flow editor)

The Flow editor (`blade/flow`) gains a **Route Simulator** window (toolbar
button, three tabs) built on one shared routing-trace JSON format:

- **Simulate** — runs a synthetic request (form fields or a pasted raw SIP
  message) through the diagram *being edited* and animates the routing path
  hop by hop on the canvas: per-hop extracted values, every transition
  evaluated with FIRED/no-match and its `when`, resolved `${}` routes,
  subscriber URI, region. Pseudo-variables (`${hour}`, `${dayOfWeek}`,
  `${hash100}`) are overridable, and any application can be marked
  *undeployed* to explore bypass / cycle-detection / default-fallback
  behavior before deploying anything. New `FsmarSimulateServlet` +
  `RouteSimulator` (flow-side mirror of `AppRouter.getNextApplication`,
  chained across invocations so one run traces the whole call path; the hard
  semantics — selectors, `Expression`, tables, `${}` resolution — run through
  the same framework v3 classes the engine bundles). A **Validate diagram**
  button runs the semantic validator and outlines named states on the canvas.
- **Replay** — `Fsmar3Metrics` gains opt-in trace capture: MBean ops
  `captureNextCalls(n)` / `getCaptureRemaining` / `getCapturedTraces` /
  `clearCapturedTraces` (new `RouteTrace` record, max 100 calls, disarmed
  cost = one atomic read per request; multi-hop calls correlate by Call-ID).
  The Replay tab arms capture across every engine over federated JMX and
  replays captured production calls through the same diagram animation.
- **Live** — polls per-transition hit counters across all engines every 5 s
  and overlays them on the edges: count appended to the edge label, stroke
  width scaled by traffic share (width + text carry the meaning, not color).
  Plus domain-wide totals and a reset button.

New `FsmarMetricsServlet` bridges the browser to
`org.vorpal.blade:type=Fsmar3,name=metrics` on every engine via the
DomainRuntime MBeanServer (the admin tier's JMX convention). All canvas
effects are mxCellHighlight overlays — cell styles, the model, and undo
history are untouched.

Verified: `Fsmar3CaptureSmokeTest` 52/52 (arm/claim/extend, trace shape,
bypass/cycle/fallback flags, per-hop diffs, clamp/bounds/order),
`SimulateSmokeTest` 50/50 (full call-path chaining, tier table + `matches`,
bypass, cycle, fallback, pseudo overrides, engine-parity selector handling),
existing fsmar3 suites still green. JMX reachability of the engine MBeans
follows the proven SettingsMXBean pattern (same platform-MBeanServer
registration, same federated walk the portal uses).

### Build: fixed shade-plugin double-shading on incremental builds

Incremental (no-`clean`) builds of the fsmar fat-jar modules re-shaded the
previous build's already-shaded jar: shade overwrites
`target/<finalName>.jar` with the uber-jar, and maven-jar-plugin's default
`forceCreation=false` then skipped recreating the thin jar on the next run.
Symptoms were thousands of bogus "overlapping classes" warnings — and a real
risk of stale classes from removed/upgraded dependencies surviving in the
shipped jar. Parent pom now sets `forceCreation=true` on maven-jar-plugin.
Both fsmar shade configs also set `createDependencyReducedPom=false`
(nothing consumes these artifacts via Maven; the reduced POM was source-tree
clutter).

Verified: fsmar and fsmar3 rebuilt twice without `clean` — zero overlap
warnings, no `dependency-reduced-pom.xml` generated.

### Context-path-derived config names (BREAKING for admin-app config files)

The canonical per-app name — JMX MBean (`vorpal.blade:Name=…`), config file
(`<name>.json` + cluster/server overlays), `_schemas`/`_samples` files, and
log files — is now derived from the webapp's **context path**, flattened
(strip leading `/`, then `/` → `-`), via new `SettingsManager.flatten()` /
`deriveName()`. Previously it came from the web.xml display-name, which
forced every admin app to pick a flat name differing from its context-root.

- **Services unchanged**: `/crud` → `crud` — same names as before.
- **Admin apps change**: `/blade/crud` → `blade-crud`. MBeans, config files,
  and log files for the whole admin tier are now `blade-*`.
- Portal launcher join simplified to the same flatten; the
  `analytics`→`analytics-console` special-case map is gone.
- Configurator auto-publish self-reference updated to `blade-configurator`.
- LogManager shares the same single name derivation (log files match MBean
  and config names byte-for-byte).

**Migration**: existing domain config files for admin apps must be renamed
(`configurator.json` → `blade-configurator.json`, `portal.json` →
`blade-portal.json`, `files.json` → `blade-files.json`, `logs.json` →
`blade-logs.json`, `flow.json` → `blade-flow.json`, `tuning.json` →
`blade-tuning.json`, `watcher.json` → `blade-watcher.json`, `api.json` →
`blade-api.json`, `javadoc.json` → `blade-javadoc.json`, `crud-editor.json`
→ `blade-crud-editor.json`, `analytics-console.json` → `blade-analytics.json`),
including any `_clusters/`/`_servers/` overlays. Un-renamed files are ignored
(app falls back to its sample config). `_schemas`/`_samples` regenerate on
deploy. Service config files need no changes. External JMX scripts using old
admin MBean names must update.

Verified: new FlattenSmokeTest 7/7; full build green (framework, portal,
configurator, watcher, all services).

### Config schema version field (groundwork for automatic config upgrades)

`Configuration` (v2 base class, so every service/admin config) now carries an
`Integer version` — the config file's schema version, serialized first in
every config file and SAMPLE. Absent/null reads as 0, meaning "pre-versioning
file". Rendered read-only in the Configurator form (`@FormLayout(readOnly)`),
deliberately NOT Jackson read-only so the value still binds from files.

Verified: new ConfigurationVersionSmokeTest 6/6 (absent⇒0, explicit binds,
serialized first, schema `x-readonly`).

Follow-up: `SettingsManager`/`Settings` refactored for extensibility: six duplicated event-constructor bodies collapsed
into `initContext()`; `build()` decomposed into `initConfigPaths()` /
`createSettings()` (Settings factory) / `configureMapper()`, all protected
overridable seams; `Settings.reload()` now reads each overlay file through a
protected `readConfigTree(file, configType)` hook (the per-file
upgrade point); Settings fields widened to protected. No behavior change —
all constructors and public methods unchanged, full build + existing
subclasses (queue, acl, proxy-block, proxy-balancer, configurator) compile
as-is, smoke tests green.

### FSMAR 3: razzle-dazzle round — tiering as data, pseudo-variables, observability

Five features landed together (framework + fsmar3), closing every remaining
FSMAR 2 gap worth closing and adding capabilities v2 never had:

- **`matches` / `contains` operators** in the v3 `Expression` grammar
  (framework — iRouter gets them too). `matches` is full-string regex with a
  cached compiled pattern; `contains` is literal substring; malformed
  patterns evaluate false rather than throwing.
- **`TableSelector`** (framework, selector type `table`): looks up
  already-extracted context values in an embedded `TranslationTable`
  (hash/prefix/range keys) and spreads the matched extras into the context —
  classification/tiering as data. Gold/silver/bronze is one config plus a
  table operators edit; conditions just test `${tier} == 'gold'`.
- **Pseudo-variables** published each hop before the state's selectors:
  `${method}`, `${requestURI}`, `${directive}`, `${region}`,
  `${previousApp}`, `${hour}`, `${dayOfWeek}`, `${hash100}` (stable per-call
  0–99 bucket from the Call-ID — `${hash100} < 5` canaries ~5% of calls).
- **Trace + metrics**: FINER trace of every transition evaluated with its
  outcome (the Route Simulator's raw material); JMX MBean
  `org.vorpal.blade:type=Fsmar3,name=metrics` (explicit StandardMBean) with
  per-transition hit counts, requests routed, default-app fallbacks,
  undeployed bypasses, cycle detections, and a reset operation.
- **Config validation** on each loaded config's first routing use: malformed
  `when` → SEVERE (it would silently never match); `next`/defaultApplication
  naming an undeployed app → WARNING. Plus an optional per-transition
  **`region`** field (ORIGINATING/TERMINATING/NEUTRAL, default NEUTRAL) —
  the last JSR-289 feature v2 had that v3 lacked.

The sample config now demonstrates the tier table, a `matches` toll-free
rule, and documents the pseudo-variables. README updated.

Verified: ExpressionSmokeTest 71/71, new TableSelectorSmokeTest 13/13,
FsmarRoutingSmokeTest 46/46 (pseudo-vars incl. hash stability, tier
classification end-to-end, matches in `when`, region round-trip, metrics);
full production build + javadocs green. Wire-level behavior (trace in
live logs, JMX metrics in a real engine) is deploy-only.

### Javadoc site: every module card now has a tagline

Seven modules on the javadoc landing page (`/blade/javadoc`) showed a bare
title with no description. Three fixes:

- **Six missing `package-info.java` files written** — services/crud,
  services/irouter, admin/files, admin/logs, admin/analytics-console, and
  admin/flow (its real root package is `applications.console.mxgraph`). Each
  has a card-sized first sentence plus a real package overview.
- **Stale-docroot fix in `collect-javadocs.sh`**: the collected docroot
  persists across builds by design (modules absent from a trimmed build keep
  their docs), but a module's own directory is now `rm -rf`'d before copy.
  The analytics service's card was blank because its docroot still carried
  the console's old `applications.analytics` classes (May 29 layout), which
  won the root-package tie-break over the real `services.analytics` package
  and its description.
- **Display names**: the index generator now special-cases names that naive
  Title-Casing mangles — ACL, API, CRUD, CRUD Editor, iRouter, TPCC, FSMAR,
  FSMAR 3, Test UAC/UAS/B2BUA. Also shortened the analytics package-info
  first sentence, which was being truncated mid-word at the card's 200-char
  limit.

Verified: `./build.sh production` regenerates the index with all 31 cards
carrying descriptions; browser check of `/blade/javadoc` after deploy.

### Javadoc site matches the build profile; test apps promoted to production

- **javadoc.war now contains exactly the active profile's modules.** build.sh
  passes the profile's module list to `collect-javadocs.sh`
  (`-Dblade.included.modules` → 4th script argument): only listed modules are
  collected (a leftover `target/` from another profile's build no longer
  leaks in) and previously collected modules not in the list are pruned.
  A plain `mvn -Pjavadocs` without build.sh keeps the legacy
  accumulate-everything behavior (empty list).
- **Test apps promoted to production** (2026-06-05): `test-b2bua`,
  `test-uac`, `test-uas` added to production.conf and to the cluster EAR via
  their own `ear-test-*` profiles — they now deploy with the services tier as
  live-diagnostics tools. `context.war` remains
  the only standalone services-tier WAR.

Verified: production build → blade-cluster.ear contains the 3 test WARs;
javadoc docroot contains exactly the profile's modules (`context` pruned with
a log line, test-app docs present, 30 index cards).

### Context service promoted to full/production

The `context` service (REST lookup of raw inbound SIP headers, captured
before a cloud-provider trunk scrubs them) is now a featured BLADE service:
added to production.conf and bundled into blade-cluster.ear via its own
`ear-context` profile. Every services-tier WAR now rides the EAR; the only
standalone deployable left anywhere is the admin tier's `watcher.war`.

With this, the `default`, `full`, and `production` profiles select identical
module sets (verified by diff). They remain separate files on purpose —
production is the customer-facing anchor.

Verified: production build → blade-cluster.ear contains context.war (18
WARs); javadoc index back to 31 cards with the Context tagline.

### Build: profile-driven tier EARs — blade-admin.ear + blade-cluster.ear

Both tiers now package as one EAR each, with contents that track the active
`build-profiles/*.conf`:

- **`blade-cluster.ear`** (`services/cluster`, conf name `cluster`) — all
  service WARs in one cluster deployable, mirror of the admin EAR. Test apps
  and `context.war` are deliberately standalone (deploy manually, like
  `watcher.war` on the admin side).
- **`blade-admin.ear`** (`admin/ear`) converted from a fixed WAR list to the
  same profile-driven pattern: every app rides an `ear-<name>` profile
  activated by `!skip.<name>` — the flags build.sh derives from the conf — so
  dropping an app from the conf drops it from the EAR with no dangling
  references.
- **javadoc.war rides the `javadocs` profile id**: the admin EAR carries it
  exactly when docs are generated. `--no-javadoc` (or an old build JDK) no
  longer skips the whole admin EAR — it just assembles without javadoc.war.
- `deploy.sh` already prefers an EAR in a tier dir as the deploy unit, so
  `deploy.sh <env> services <target>` now deploys `blade-cluster.ear`.
- Cleanup: stale "EAR is disabled" text and the TODO(EAR) marker removed from
  build.sh; DEPLOYMENT.txt manifest now classifies both EARs and shows the
  real `/blade/<app>` context-roots (several were stale, e.g. `/configurator`);
  dead `blade.war`/`explorer.war` classifier cases dropped; DEPLOYMENT.md
  services-tier section rewritten.

Verified: `./build.sh production` → both EARs with the full production set
(11 admin WARs incl. javadoc.war; 14 service WARs, correct context-roots in
application.xml); `./build.sh production --no-javadoc -Dskip.queue -Dskip.flow`
→ admin EAR builds *without* javadoc.war/flow.war, cluster EAR without
queue.war; dist run → EARs land in `dist/<ver>/{admin,services}/` beside the
individual WARs, manifest correct.

### Framework: keep-alive `style: UPDATE` actually implemented

`session.keepAlive.style: UPDATE` previously behaved identically to `REINVITE`
— the enum value was accepted by the schema but never checked (the only style
comparison was `!DISABLED.equals(style)`), and every refresh sent re-INVITEs
with full SDP shuttling. Now UPDATE sends lightweight, bodiless RFC 3311
UPDATEs — **but only when both endpoints are known to support UPDATE**;
otherwise each refresh falls back to the re-INVITE behavior, unchanged.

- **Capability detection**: `AsyncSipServlet` passively sniffs `Allow:`
  headers on every inbound request/response and records
  `Callflow.ALLOW_UPDATE` (Boolean) on that dialog's SipSession. No Allow header
  → flag untouched; unknown counts as unsupported (conservative).
- **Refresh dispatch** (`keepalive.KeepAlive.handle`): style is read from
  config at refresh time (a republish flips live calls on their next cycle).
  UPDATE style + both dialogs flagged TRUE → sequential bodiless UPDATE on each
  dialog (dialog B only after dialog A's 2xx, so at most one fallback can fire). Any
  non-2xx final → that cycle completes via re-INVITE (refreshes both dialogs, so
  a half-refreshed pair self-corrects); 405/501 additionally latches the
  failing dialog to non-supporting so future cycles skip UPDATE entirely.
- B2BUA chains relay the refresh end-to-end — UPDATE already routes through
  `Passthru`. Glare logic is untouched (UPDATE never set PROTECT, same as
  INFO).
- One new public constant (`Callflow.ALLOW_UPDATE`) and one public static
  helper (`KeepAlive.allowsUpdate(List<String>)`); everything else private or
  package-private.

Verified: framework builds clean; new `KeepAliveUpdateSmokeTest` 20/20 (Allow
parsing, config gate, per-dialog flag); existing Callflow/SDP smoke tests 84/84.
Wire-level behavior (UPDATE vs re-INVITE on a real refresh cycle, 405
fallback) is SIPp/deploy-only.

### Framework: Callflow.java internal refactor (behavior-preserving)

`v2.callflow.Callflow` decomposed for readability; no public/protected API
signature, session-attribute name, or wire behavior changed. v3's `Callflow`
subclasses v2 and inherits everything.

- `sendRequest` shrank from ~265 lines to ~55: the Vorpal-ID header stamping
  (previously duplicated verbatim in `sendResponse`) is now
  `stampVorpalIdHeaders` (`protected static`, usable by subclasses); appSession
  expiration and keep-alive setup moved to private helpers.
- **Fix:** the keep-alive *expiry* callback used a captured `SipSession`
  reference instead of the live session the container hands the callback —
  stale after cluster failover. Now matches the refresh callback (which was
  already correct).
- `sendRequestsInSerial`: the triple-duplicated "next request or dummy 408"
  block is one helper; removed a provably unreachable dummy-408 branch.
- Dead-code sweep: unused private constants, commented-out constants,
  always-true null checks, a redundant `Math.abs` on `nextLong(0, bound)`.

Verified: framework builds clean; Callflow/SDP smoke tests pass 84/84.

### Framework: AsyncSipServlet.java internal refactor (same treatment as Callflow)

`v2.AsyncSipServlet` decomposed; no public/protected API signature or
session-attribute name changed. All new helpers are `private` (static where
possible), per the no-protected-instance-helpers rule.

- `doRequest` shrank from ~380 lines to ~130; `doResponse` from ~330 to ~110.
  Extracted: FINER diagnostics (both directions), initial-INVITE caller/
  keep-alive bookkeeping, origin/destination AttributeSelector processing,
  early-dialog session merge, and both error-recovery blocks.
- **Fix:** `servletCreated` was invoked **twice** for any app whose config has
  no analytics section — once unconditionally, then again in the
  `getAnalytics() == null` else-branch. Now exactly once.
- **Fix:** `Callflow.setLogger(sipLogger)` ran *before*
  `sipLogger = LogManager.getLogger(event)`, pushing the previous (null on
  first deploy) logger into Callflow; the fresh logger only arrived later via
  `SettingsManager.build`. Reordered so Callflow gets the new logger
  immediately.
- Dead code removed: an always-null `callflow` pre-check before
  `chooseCallflow`, a provably unreachable `isProxy(response)` re-check in
  `doResponse` (false on entry to that branch, attribute can't change in
  between), an unused `rqst` assignment in downstream-kill recovery, the
  commented-out glare-queue block, and dead `sipLogger != null` checks that
  followed unguarded `sipLogger.warning` calls (warnings now inside the
  guard).
- Log-text corrections: `doReponse`/`sendReponse` typos, a "doResponse" tag on
  a doRequest warning and on the timer-expiry message, and the `#5`/`Error #3`
  tags normalized to `#ex7`.
- **Known limitation:** the analytics "start"
  event (`createEvent("start", ...)` → `start(event)` →
  `SettingsManager.sendEvent(contextEvent)`) is never published:
  `createEvent(name, SipServletContextEvent)` does not attach the
  event to the context, and `sendEvent(ssce)` only sends what it finds there.

Verified: framework builds clean; Callflow/SDP smoke tests pass 84/84.

### Dependencies: kjetland mbknor-jackson-jsonschema removed (kills the Scala/Kotlin CVE surface)

The legacy kjetland schema-generator library is gone from the framework, the
shared library, both FSMAR jars, and the Configurator. The generator code path
has been victools since the Draft 2020-12 migration; the only remaining use was
the `@JsonSchemaTitle` annotation on config classes.

- **`@SchemaTitle`** (`org.vorpal.blade.framework.v2.config`) replaces kjetland's
  `@JsonSchemaTitle` on the 14 config classes that used it. Unlike before, the
  title is now actually emitted: `SettingsManager.generateSchemaNode` gained a
  victools title resolver, so the Configurator shows the declared title as the
  form heading instead of falling back to the schema filename. (kjetland's
  annotation had been a silent no-op under victools.)
- **Security payoff:** drops `scala-library` 2.13.1 (CVE-2022-36944, Critical),
  `kotlin-stdlib` 1.3.50 (CVE-2020-29582, CVE-2022-24329), `kotlinx-coroutines`
  1.1.1, and the kotlin-scripting jars from every shipped artifact. (The
  kotlin-stdlib 1.8.21 still in the shared library is okhttp's — current, no
  known CVEs.)

### Dependencies: CVE cleanup — all shipped artifacts scan clean

Beyond the kjetland removal, the remaining scanner findings were fixed; grype
reports **zero vulnerabilities** across every artifact in `dist/` (shared
library, both FSMAR jars, both EARs, every admin/service/test WAR).

- **Apache Oltu removed** (`org.apache.oltu.oauth2.client` 1.0.2, shared
  library). Retired Apache project, no BLADE code imported it, and its
  `org.json:20140107` transitive carried two High CVEs (GHSA-3vqj-43w4-2q58,
  GHSA-4jq9-2xhw-jpx7). The live OAuth stack is Nimbus `oauth2-oidc-sdk`.
- **Patch bumps:** jackson family 2.18.2 → 2.18.6 (jackson-core
  GHSA-72hv-8253-57qq); nimbus-jose-jwt → 9.37.4 (GHSA-xwmg-2g98-w7v9);
  commons-lang3 → 3.18.0 (GHSA-j288-q9x7-2f5v); jakarta.mail → 1.6.8
  (GHSA-9342-92gg-6v29). joschi's `jackson-datatype-threetenbp` is pinned
  separately at 2.18.2 (it lags Jackson patch releases).
- Scan note: grype/syft mangle Maven groupIds for jars nested inside
  WAR-inside-EAR (e.g. `kotlin-stdlib/kotlin-stdlib`), silently missing
  advisories — verify archive scans with corrected purl queries
  (`grype purl:<file>`).

### Configurator: converted to a skinny WAR (shared-library architecture restored)

The Configurator was the one WAR violating the packaging rule that `WEB-INF/lib`
carries only the framework jar with all 3rd-party JARs coming from the
`vorpal-blade` shared library. It bundled 47 3rd-party JARs (27 MB); it now
ships the framework jar only (< 1 MB), like every other admin and service WAR.

- `weblogic.xml` gained the standard `<library-ref>`; `prefer-web-inf-classes`
  is gone (the shared library's auto-generated `prefer-application-packages`
  owns classloader policy).
- The shared library gained the Configurator's extras: networknt
  `json-schema-validator` (+ `itu`, `jackson-dataformat-yaml` transitives) and
  `taglibs-standard-impl` (which the portal's JSTL `login.jsp` needed anyway).
  **Not** `xalan` — bundling it in the shared library breaks the WebLogic Admin
  Console (see the provided-scope note in `libs/shared/pom.xml`); the
  Configurator now uses the server's Xalan.
- The Configurator no longer deploys without the shared library present on
  AdminServer — same requirement as every other admin app.
- The per-WAR multi-release-stripping exec hack in the Configurator pom is gone
  (it existed only because 3rd-party jars were bundled).

### Configurator: welcome panel on initial load

Before a schema is selected, the editor area no longer sits as a blank void
under a dead toolbar. A centered welcome card now explains the three steps
(pick a Target scope, pick a Schema, then edit/save/publish) with links to the
Overview and Documentation. The toolbar stays hidden until the first schema
loads — every toolbar action required a loaded schema anyway. Styled from the
theme variables, so it renders correctly in all four themes.

### iRouter: shared `IRouterServlet` base class in the framework

`IRouterServlet` moved from the `services/irouter` WAR into the framework
(`org.vorpal.blade.framework.v3.irouter`), joining its siblings `IRouterInvite`,
`IRouterConfig`, `IRouterConfigSample`. It's now the shared, unannotated base
(like `B2buaServlet`) that any iRouter app subclasses
with **only the framework dependency** — no cross-WAR `-classes.jar` needed.

- Centralizes everything common: the `settings` lifecycle (`servletCreated` /
  `servletDestroyed`), the static `settings` snapshot, and the initial-INVITE
  dispatch in `chooseCallflow`. Also traps an SNMP `ERROR` on init failure — a
  universal default for every iRouter app now.
- Two overridable seams, both with plain-iRouter defaults: `newSampleConfig()`
  (the pipeline + routing config) and `newInvite(config)` (the initial-INVITE
  callflow). A subclass overrides only what differs.
- `IRouterApp` (the standalone iRouter WAR's annotated leaf) is unchanged — an
  empty annotated body over the base defaults. A derived iRouter app collapses to
  about 12 lines of code: the `@Sip` annotations plus the two factory overrides.
  Its `servletCreated` / `servletDestroyed` / `chooseCallflow` / static field /
  SNMP wiring are all inherited.
- Verified: framework + iRouter WAR + a derived iRouter WAR all build; the derived
  WAR carries exactly one `@SipServlet`-annotated leaf (the base is unannotated and
  rides in the framework jar), so no redundant-annotation deployment error.

### iRouter connectors: circuit breaker with SNMP edge traps (REST, LDAP, JDBC)

The three IO-bound iRouter connectors gain an optional circuit breaker so a
flaky/down backend doesn't drag every call through the request timeout and doesn't
storm the NMS with a trap per failure.

- Two additive, off-by-default fields on `RestConnector`, `LdapConnector`, and
  `JdbcConnector`: `circuitBreakerCooldownSeconds` (0/empty = disabled, unchanged
  behavior) and `circuitBreakerTrap` (emit SNMP on the edges). The in-memory
  connectors (sip/map/table) make no external call and don't get the fields.
- When a call fails (REST transport/timeout/non-2xx; LDAP bind/search error; JDBC
  datasource/connection/SQL error), the breaker **opens**: for the cooldown window
  the connector skips the call entirely and returns immediately, so its selectors
  don't run and the iRouter falls to its **default route**. The breaker is
  policy-neutral — whether "no data" means allow or block is the routing config's
  call, not the connector's. After the window, a live call retries; success
  **closes** the breaker. (For LDAP/JDBC, "success" = the server was reachable and
  the query ran, even if zero rows/entries came back — an empty result is not a
  failure.)
- **Edge-triggered, storm-proof.** Shared `CircuitBreaker` helper; state is a
  single node-local `AtomicLong` (0 = healthy; else epoch-ms suppress-until).
  `getAndSet` gives lock-free edge detection: under a flood of concurrent failures
  during an outage, exactly one thread sees the open transition and emits one
  "down" trap/log; one sees recovery and emits one "up." Verified with a
  2000-thread concurrency test (1 down, 1 up) plus a behavior test of the real
  class. No singleton, no background timer/thread — just a timestamp compared on
  the call path.

### SNMP: user-defined traps from BLADE apps + a Tuning agent editor

BLADE can now emit SNMP traps for NMS monitoring, reusing the
SIP-application trap sender OCCAS already ships
— no new dependency, no custom MIB. The seven severity-keyed SIP-application
traps (`sipAppInfoTrap` … `sipAppEmergencyTrap`, OIDs `1.3.6.1.4.1.140.626.200.14`–`.20`)
are defined in the shipped `WLSS-MIB.asn1`; give that MIB to the NMS to decode them.

- **`framework.v2.snmp.Snmp`** — reflective, fail-closed wrapper (same pattern as
  `EngineOverload`). `Snmp.trap(Severity, message)` for explicit business events;
  a `Severity` enum mirrors OCCAS's SIP-application trap severities. If the
  trap sender is absent (off-OCCAS, unit tests, a renamed engine) every call is a silent no-op —
  a trap must never break its caller (verified: no throw off-engine).
- **Log→trap bridge.** New per-service `LogParameters.snmpTrapLevel` (default
  **OFF**): any log statement at or above that level also fires a trap, mapping
  JUL → trap severity (SEVERE→error, WARNING→warning, else→info). Wired through
  the central `Logger.log(...)`, applied at logger creation (`LogManager`) and on
  live config reload (`Settings`). ANSI color codes are stripped from trap text.
  Purely additive — existing `configuration.json` without the field stays OFF, so
  behavior is unchanged until opted in.
- **Tuning → "SNMP" tab.** Edits the **domain** SNMP agent
  (`DomainMBean.getSNMPAgent()` — the same agent OCCAS's `isTrapEnabled()`
  consults) through the JMX edit tree like the other tabs: enable/automatic-traps,
  port, community, v1/v2c, plus an add/remove trap-destination table. This is
  where the destination host:port belongs (domain config), not in any service's
  `configuration.json`. Agent enable/port changes take effect on agent restart;
  destination edits apply on activate.

Division of labor: **where** traps go = Tuning (domain agent); **whether/at what
severity** a service emits = its logging config (`snmpTrapLevel`); **sending** =
`framework.v2.snmp.Snmp`. All on the current v2 surface (additive).

### Options: drain the node via OPTIONS when OCCAS is overloaded

The Options service now reflects OCCAS overload protection into its OPTIONS
health check. When the engine's overload protection is actively rejecting
traffic, OPTIONS answers **503 Service Unavailable** (with `Retry-After`) so a
SIP-aware load balancer stops routing **new** calls here and drains the node —
instead of the engine rejecting calls one at a time after they arrive. In-flight
dialogs are unaffected.

- `EngineOverload.isOverloaded()` reads the busy flag of OCCAS's own overload
  protection **reflectively**, with no compile-time dependency on the engine. If
  that flag is absent or changes, it fails closed to "available," so OPTIONS keeps
  answering 200 exactly as before (verified: returns false off-engine).
- No custom OCCAS overload *handler* / `OlpEventHandler` / ServiceLoader wiring
  needed — OPTIONS simply reads the flag OCCAS already maintains.
- Gated by two new `OptionsSettings`: `unavailableWhenOverloaded` (sample
  default true) and `overloadRetryAfter` (sample default 5s). Existing
  `options.json` without the field defaults to off, so deployed behavior is
  unchanged until opted in. The 503 path can only fire when overload thresholds
  are actually configured.
- Built on the current v2 Options service.

### Tuning: JDK 21 / OCCAS 8.3 latency tuning, Health Check, overload protection

Targets the OCCAS 8.3 / WebLogic 14.1.2 / JDK 21 stack.

- **JDK 21 low-pause GC, done correctly.** Added `-XX:+ZGenerational` and
  `-XX:+AlwaysPreTouch` as known JVM flags, and a **"Low-Latency (ZGC)"** preset
  that selects ZGC + Generational + AlwaysPreTouch + `-Xms=-Xmx`. Critical fix:
  on JDK 21 plain `-XX:+UseZGC` selects the *legacy non-generational* collector —
  Generational ZGC needs the extra flag. It is JDK-21/22-only (default in 23,
  removed in 24), called out in the tooltip. Framed as predictable/bounded pause
  times, never "guaranteed sub-ms".
- **Health Check panel** (read-only): flags `-Xms ≠ -Xmx`, removed CMS/ParNew GC
  flags (fatal on JDK 21), `-Xshare:off` (disables free CDS warmup), a non-default
  socket muxer (14.1.2 default is the NIO muxer), ZGC-without-Generational, and a
  best-effort sub-21 JDK detection from JavaHome. Pure diagnostics — fixes are
  applied in the sections below.
- **Server Tuning gains `SelfTuningThreadPoolSizeMax`** (default 400, max 65534);
  the Recommended preset now also raises socket readers to ≥ 10 (OCCAS engine rec).
- **Work Manager preset** now fills OCCAS engine capacities: `wlss.transport`
  capacity 5,000,000 and `wlss.timer` capacity 150,000 (from the OCCAS 8.0 tuning
  doc).
- **SIP overload protection** — new fields for the classic `<overload>` element
  (`OverloadBean`: threshold-policy session-rate/queue-length, threshold value,
  release value), created on first save if absent. NOTE: OCCAS also has a separate,
  richer `<overload-protection>` framework that some domains scaffold instead;
  these fields drive the classic element only.

### Tuning: JDBC pool tab + per-section "Recommended" presets

New **JDBC Connection Pools** tab (`JdbcSettings`, `@Path("/jdbc")`) reads/writes
each data source's `InitialCapacity` / `MinCapacity` / `MaxCapacity` by
navigating `DomainConfiguration → JDBCSystemResources → JDBCResource →
JDBCConnectionPoolParams`, through the same edit-session path as the other tabs.

Each tunable section (JVM, Server Tuning, OCCAS Threads, JDBC) gained a
**"Recommended"** button that *pre-fills* values for the operator to review and
Save — nothing auto-activates. The presets encode the standard high-CPS tuning
heuristics:
- **JVM** — `-Xms = -Xmx` (heap fully committed at startup, no resize pauses).
- **Server Tuning** — Max Message Size × 4 (WLS default 10 MB → 40 MB).
- **OCCAS Threads** — `wlss.timer` Max Threads ≥ 200, and Min = Max for any work
  manager that defines both constraints (only `wlss.replica.blocking`,
  `wlss.tracing.domain`, `wlss.tracing.local` in the OCCAS model — the rest
  expose only one of the pair, so there's nothing to equalize).
- **JDBC** — `Initial = Min = Max`, floored at 300, so the pool is fully
  allocated at startup and never pays connection create/teardown latency.

### Tuning: "Fast SecureRandom (urandom)" JVM flag

The JVM tab gains a checkbox for `-Djava.security.egd=file:/dev/./urandom`,
registered as a known boolean flag in `JvmSettings`. Seeding `SecureRandom` from
non-blocking `/dev/urandom` removes entropy-starvation stalls on startup and TLS
handshakes — a real throughput win for SIP-over-TLS. The `/./` is the standard
JDK workaround (plain `file:/dev/urandom` is silently ignored and falls back to
blocking `/dev/random`). Like all `ServerStart` arguments, it's restart-required
and applied via Node Manager on the next boot.

### Tuning: SIP timers edited through the JMX edit tree, not a raw file write

The Tuning app's SIP Timers tab (`sipserver.xml`: T1/T2/T4, Timer B/F/L/M/N,
default behavior, stale-session handling, etc.) previously wrote the file
directly with a DOM transform. That only touched the node the admin app runs on,
skipped the OCCAS descriptor validator, and could be silently reverted when the
AdminServer re-serialized its in-memory `SipServerBean`.

- **`SipTimerSettings` now reads and writes through the edit tree.**
  `sipserver` is a WebLogic `<custom-resource>` whose descriptor bean is
  `SipServerBean`; the resource is reached via
  `DomainConfiguration → CustomResources[name=sipserver] → CustomResource`, and
  each attribute (`T1TimeoutInterval`, `EnableSipOutBound`, `EnableRport`,
  `EngineCallStateCacheEnabled`, …) is get/set inside a
  `startEdit`/`save`/`activate` session — the same pattern the Server Tuning and
  Work Manager tabs already use. `activate` persists `sipserver.xml` and runs the
  descriptor validator, and each engine node picks the change up on its next
  restart.
- **"Requires restart" is now surfaced.** The engine reads the SIP timers once
  at startup, so a timer change does not affect a running engine. The API returns `requiresRestart`, and
  the SIP Timers save now warns that timer changes take effect only after a
  rolling restart of the engine tier (instead of the old unconditional "saved").


### Analytics: schema cleanup + multi-tenant tenant column

Lets one BLADE analytics database hold several tenants' calls, each row
traceable to its tenant.

- **`MySQL-database-schema.sql` is now the single source of truth.** The Oracle
  and SQL Server dialect scripts were removed.
- **Plural table names** — all analytics tables are plural (`sessions`,
  `events`, `attributes`, `session_keys`, `event_types`, `attribute_names`,
  `applications`). `session` (singular) is a reserved word in Oracle, so the
  whole set is pluralized for portability. `sessions.id` is DB-assigned
  (`AUTO_INCREMENT`); the call's cluster-unique vorpal-id rides in `vorpal_id`
  (see the session identity note below).
- **`application.tenant`** (`VARCHAR(64)`, nullable) — customer code stamped by
  the producer (`JmsPublisher.applicationStart`) from `SettingsManager.getTenant()`,
  which reads `-Dblade.tenant=<code>` or `BLADE_TENANT`. NULL on single-tenant
  installs, so existing deployments are unaffected. `sessions`/`events` rows reach
  their tenant by joining `applications(id)` — no hot-path change.
  `idx_application_tenant` keeps a tenant filter cheap.
- *Note:* the analytics entities live in the frozen `framework/v2/analytics`
  package (there is no v3 analytics); the tenant addition is nullable and
  backward-compatible.

> MySQL is the only supported analytics database.

### Analytics: session identity is the vorpal-id; PK is DB-assigned

The Snowflake session id and the entire worker-id subsystem are removed. The
analytics `sessions` primary key is now DB-assigned (`AUTO_INCREMENT`); a call is
correlated by its cluster-unique **vorpal-id** (the `X-Vorpal-ID` Callflow
already mints at first-touch).

- **Callflow** no longer mints or propagates a Snowflake `sid` parameter on
  `X-Vorpal-ID`; the vorpal-id alone identifies the call across services in a
  chain. `ANALYTICS_SESSION`, the `SID_PARAM` parameter, `SnowflakeId`, and
  `WorkerIdAllocator` (with the `blade_worker_id` table) are deleted.
- **Producer** sends only the vorpal-id on the `Session`/`Event`/`SessionKey` —
  the JMS messages carry no environment id; nothing about the domain travels on
  the wire.
- **Consumer** (`AnalyticsJmsListener`) is the only writer to the database. It
  reads its **domain id** from the analytics service config
  (`AnalyticsConfig.domainId` in `analytics.json`, falling back to the WebLogic
  domain name) and stamps it as `cluster_name` on every row it writes. It assigns
  the PK on the session-started message, keeps an in-memory `vorpal-id → PK` map,
  and resolves later events/keys through it — falling back to the open session
  row in the DB, **scoped by its own domain id**, on a cold cache (restart /
  second consumer instance). The domain id is required because several clusters
  can share one WebLogic domain name while
  feeding **one shared analytics DB**, so a vorpal-id is only unique within an
  environment; `cluster_name` is what keeps rows distinct, enforced by the
  `(cluster_name, vorpal_id)` `open_key` unique index.
- **analytics-console:** the worker-allocation audit (`IdConfigAudit`) and the
  Snowflake `/decode` endpoint are removed.

### Files: new admin tool for schema-less domain files

A new admin app, **BLADE Files** (`admin/files`, context-root `/blade/files`),
edits domain files that have **no** JSON Schema — so the Configurator can't
manage them — through the browser instead of over SSH: `sipserver.xml`,
datasource descriptors, logging configs, plain `.properties`.

- **Deny-by-default registry.** The editable set is an admin-defined whitelist
  in the app's own settings (`config/custom/vorpal/files.json`) — `label` +
  `path` (relative to `DOMAIN_HOME`) + `type` (`XML` / `PROPERTIES` / `TEXT`).
  There is no filesystem browse; a path not in the registry is rejected before
  any disk access, and a registered path that resolves outside `DOMAIN_HOME` is
  rejected too (path-traversal guard).
- **Well-formedness check on save.** XML is parsed (external entities disabled);
  properties are parsed with `java.util.Properties`; text is saved as-is. A
  malformed file is rejected and the on-disk copy is left untouched.
- **Backups & restore.** Every overwrite first copies the current file into a
  sibling `.versions/` directory (keep-last-20); the editor lists versions and
  can restore one. This uses the new framework helper
  `org.vorpal.blade.framework.io.VersionedFileStore` — the same backup
  discipline the Configurator's `FileManagerServlet` grew, now factored out for
  reuse.

### Analytics Console: renamed, audit fix, one-click JMS provisioning

The admin Analytics app was renamed `analytics` → **`analytics-console`** (Maven
artifact + web.xml `display-name`, so its JMX MBean is `Name=analytics-console`)
to stop colliding with the analytics **cluster service** (also `Name=analytics`).
Context-root stays `/blade/analytics`; the portal card resolves via a documented
`SETTINGS_NAME_BY_SLUG` alias.

- **Audit fix.** The resource audit now finds **Uniform** Distributed Queues
  (`UniformDistributedQueues`) — and plain `Queues` — not just the legacy
  weighted `DistributedQueues`. It was reporting a present UDQ as missing.
- **"Create missing JMS resources" button.** When a JMS resource is missing, the
  audit page offers a fix that provisions the whole JMS stack — file store, JMS
  server, system module, subdeployment, connection factory, uniform distributed
  queue — in-process via the WebLogic Edit MBean server (`WlsResourceProvisioner`,
  the Java/JMX equivalent of `configure-jms.py`). Idempotent, auto-targets the
  single engine cluster, rolls the edit back on failure. The JDBC data source is
  out of scope (it needs DB credentials).

### FSMAR 3: data-driven call-paths

FSMAR transitions can now route on **any** data in the message and construct
routes from extracted values — keeping FSMAR the stateful sequencer (state =
previous application). Built by reusing the v3 `selectors` / `Context` /
`Expression` stack rather than FSMAR's old header-only matcher.

- **Per-state extraction.** Each state carries `selectors` (the existing
  `Attribute`/`Json`/`Xml`/`Sdp`/`Regex` selectors) that run on entry and write
  named values into a routing context. Selectors live on the state (not a
  top-level pipeline) because the App Router sees the *evolving* request across
  hops — per-state capture-and-carry avoids silently overwriting a value
  mid-path.
- **Condition + constructed routes.** A transition fires on a `when` expression
  over the extracted values (the same `Expression` grammar iRouter uses); its
  `routes[]` are `${}`-templated and resolved against the context, e.g.
  `sip:${To.user}@proxy`. `next` stays a literal app (the FSM edge) and
  `subscriber` stays a header name (the JSR-289 contract). Routing Bob
  differently from Alice is one transition, not one per subscriber.
- **State carried in `stateInfo`.** The extraction context rides the JSR-289
  `stateInfo` alongside the pinned config snapshot (`RoutingState`), so values
  captured in an early state remain available to later states and survive
  cluster failover — without any SipSession (which the App Router doesn't have).
- **New `MemoryContext`** (framework): a map-backed `Context` for use where no
  SIP session exists. `Context.resolve` now routes through the overridable
  `get()` (behavior-identical for session-backed contexts).
- **Regex named groups** are now stored namespaced as `${selectorId.group}`
  (e.g. `${To.user}`) in addition to the bare `${group}`, so two selectors
  capturing the same group name no longer collide.
- Retired FSMAR's header-only `RequestSelector` / `SelectorGroup` (superseded by
  the extraction selectors + `Expression`).

### FSMAR 3: routing fixes + bypass of undeployed applications

- **Bypass undeployed targets.** When a matched transition's `next` application
  isn't currently deployed, the router no longer hands the container a null
  application name. It treats that application as the new "previous" state and
  keeps evaluating the state machine, as if it had already run. When the chain
  dead-ends it returns no router info, so OCCAS routes the request downstream.
  A visited-state guard prevents a self-referential config from looping.
- **`defaultApplication`** still applies only to an initial request that matched
  nothing at all; a request that walked (and bypassed) the machine before
  dead-ending goes downstream rather than to the default.
- **Bug fixes.** `applicationUndeployed` now removes entries from the deployed
  map (previously a no-op, leaving stale version names); the deployed map is a
  `ConcurrentHashMap` (was an unsynchronized `HashMap` read/written across
  engine threads); an init-time config failure no longer NPEs on a null logger
  while reporting itself; and runtime evaluation uses read-only map lookups so
  it no longer inserts empty states/triggers into the live config.

### Configurator: guided editing for keyed config

- **`@FormKeyEnum`** (new, generic) on a `Map` getter constrains its keys to a
  fixed set, emitted as JSON Schema `propertyNames.enum`; the form renders the
  map-entry key as a dropdown instead of free text, preserving an existing key
  even if it's no longer in the set. FSMAR 3 uses it to limit a state's triggers
  to known SIP methods.
- **Selector reuse via identity, not a parallel ref list.** `RequestSelector`
  now carries `@JsonIdentityInfo` (like `Connector`/`Selector`), so a selector
  group's `selectors` list does double duty — define one inline, or use the
  Configurator's existing "+ Add Reference" picker to point at one defined
  elsewhere (e.g. the top-level `selectors` library) by `id`. The redundant
  `SelectorGroup.selectorRefs` field is gone.
- FSMAR 3's config classes also gained `@FormSection` / `@FormLayoutGroup` /
  `@FormLayout` annotations for grouped, labeled, regex-testable fields, and the
  inherited `session` block is hidden (FSMAR is an Application Router, not a
  converged app).
- Internal: `SettingsManager.saveSchema` now delegates schema construction to a
  pure `generateSchemaNode(Class, ObjectMapper)`, separating it from file IO.

### Admin tier: one deployable EAR (`blade-admin.ear`)

The admin webapps now also ship bundled as a single `blade-admin.ear`, so the
whole admin tier deploys to AdminServer in one step.

- **Additive packaging, proven WARs.** Each WAR inside the EAR is self-contained
  exactly as it deploys standalone — it carries the framework jar and references
  the `vorpal-blade` shared library via its own `weblogic.xml`. The EAR bundles
  no libraries of its own; nothing about how an individual WAR loads classes
  changed.
- **New `admin/ear`** module → `blade-admin.ear`, with explicit per-module
  context-roots in the generated `application.xml` that match each WAR's
  `weblogic.xml` exactly (incl. `redirect` at `/`).
- **Build/deploy:** `./build.sh` builds the EAR by default (auto-skipped when
  javadoc is skipped, since the EAR bundles `javadoc.war`) and still drops the
  individual admin WARs in `dist/<ver>/admin/` for single-app test redeploys.
  `./deploy.sh <env> admin AdminServer` deploys the EAR (when an EAR is present
  in the tier dir it is the deploy unit; loose WARs there are for manual
  individual redeploys).

### Configurator: auto-publish absorbed; `watcher` WAR kept as the standalone alternative

The Configurator now owns the file-system auto-publish behavior in-process, so
sites running the Configurator no longer need the separate `watcher` WAR.

- **Auto-publish off by default.** `ConfiguratorSettings.autoPublish` defaults
  to `false` (via the shipped sample): changes go live only through the UI's
  explicit Save + Publish flow. Turning it on makes on-disk edits to
  `./config/custom/vorpal/*.json` republish to live services via JMX — the
  same behavior ops scripts relied on under `watcher`.
- **Live on/off toggle in the UI.** A sliding Auto-publish switch sits at the
  right of the form toolbar. Flipping it writes `autoPublish` to
  `configurator.json` and reloads the Configurator's own MBean; the watcher
  thread starts/stops immediately — no redeploy. The lifecycle is owned by
  `ConfiguratorSettingsManager.initialize()`, the framework's per-reload hook.
- **`watcher` retained — standalone only, not in `blade-admin.ear`.** (It was
  briefly deleted during the 2.9.9 cycle, then restored for sites that deploy
  no Configurator UI: `watcher`, with no UI / no servlets / no login, is what
  they deploy instead.) It builds as `watcher.war` in `dist/<ver>/admin/` and is
  deliberately excluded from the admin EAR, since running it alongside the
  Configurator's Auto-publish double-publishes every file edit. Its "this
  module will be removed" deprecation banners (startup log, README, webapp
  pages) are gone; it's a supported peer of the Configurator's auto-publish
  now. Deploy one or the other.

### Build: Javadocs are generated automatically (needs a JDK 23+ tool)

`./build.sh` now generates the Javadoc site as part of a normal build, instead of requiring the `-- -Pjavadocs` flag by hand.

- **On by default when the build JDK is ≥ 23.** BLADE's source uses Java 23+ Markdown `///` doc comments (JEP 467), so the *javadoc tool* must come from a JDK 23+ — even though bytecode still targets Java 11 (`--release 11`). The generated `javadoc.war` is copied to `dist/<ver>-<build>/admin/` alongside the other admin apps.
- **Older build JDK → skipped with a warning.** When the build JDK is below 23, generation is skipped and a warning explains that it affects only the docs (not the build) and that bytecode still targets Java 11.
- **Escape hatches for dev loops**, mirroring `--no-dist`: `./build.sh --no-javadoc` (one-off) and `export BLADE_SKIP_JAVADOC=1` (sticky for the shell).

### Build: dist copy no longer ships stale duplicate WARs

`build.sh`'s dist step now copies each module's declared `<finalName>` artifact (e.g. `transfer.war`) instead of globbing `target/*.war`. The blind glob could sweep a stale WAR left by an earlier build under a different name — e.g. a leftover `vorpal-blade-services-transfer.war` beside the current `transfer.war` — into dist, because the default `./build.sh` does not `clean` between runs. Modules that declare no `<finalName>` fall back to the previous filtered glob.

### Test UAS: URI-driven modes, config and REST API removed

`test/test-uas` is cleaned up around its two concepts — strip-and-forward, and answer-as-an-endpoint — with the mode now inferred per-call from the initial INVITE's Request-URI instead of a config toggle.

- **Mode from the Request-URI.** An INVITE carrying `status`, `delay`, or `refer` is answered locally (endpoint mode); an INVITE with none of those is stripped of its non-SDP multipart parts and forwarded (B2BUA mode). The mode is stamped on the application session so in-dialog requests route consistently. The `b2bua` config boolean is gone.
- **No app-specific configuration.** `TestUasConfig` collapses to just the inherited logging/session parameters; `defaultStatus`/`defaultDelay`/`defaultDuration`/`sdpContent`/`errorMap`/`template` are removed. The per-DN `errorMap` use case is replaced by dialing `;status=NNN`. The entire JAX-RS REST API (`/api/v1/config/*`) is removed — there is nothing left to tune at runtime.
- **`delay` means time-until-BYE.** A 2xx answer now carries a blackhole/mute SDP (`c=0.0.0.0`, `a=inactive`) and, if `delay > 0`, the call is held up for `delay` then torn down with `BYE`. The old pre-response-latency `delay` and the separate `duration` param merge into this. Values are a bare integer (milliseconds) or `ms`/`s`/`m`/`h` (e.g. `delay=5000`, `delay=5s`, `delay=2m`).
- **Reuses framework primitives.** The 2xx mute answer and re-INVITE hold both use the framework's `Callflow.hold()` / `CallflowHold`, eliminating two hand-rolled blackhole SDP constants. `TestRefer` is now wired in (triggered by the `refer` parameter).
- **Dead code removed.** Deleted `UasCallflow` (a degenerate duplicate of the endpoint path), the empty `TestStripAttachments` stub, the unused `TestUasState`/`TestUasHeaders` models, and the B2BUA header-template subsystem. The responder callflows now extend `Callflow` directly rather than the B2BUA `InitialInvite`.

### New admin tool: API Explorer (`blade/api`)

A standalone admin WAR that brings back the OpenAPI/Swagger surface the retired `blade/admin/console` used to host — now its own app, rendered with [Scalar](https://github.com/scalar/scalar) instead of the dated Swagger UI.

- **Live discovery.** `ServicesResource` walks the AdminServer's DomainRuntime MBean tree for every ACTIVE webapp and server-side-probes each `<engineBaseUrl>/<contextRoot>/resources/openapi.json`; the ones that answer populate a pulldown. Unlike the portal deck it keeps **all** context-roots, not just `blade/*`, because REST services use flat ones (`transfer`, `hold`, …).
- **Deep-linkable.** The target is taken from `?app=<contextRoot>`, so the pulldown is bookmarkable and the portal can link a card straight to a service's docs.
- **Constrained spec proxy.** OpenAPI documents live on the engine tier (a different origin from the AdminServer), so `SpecProxyResource` fetches them server-side and serves them same-origin. The target URL is structurally pinned to `<engineBaseUrl>/<sanitized-app>/resources/openapi.<ext>` — not a general-purpose relay. Docs therefore render without any CORS configuration.
- **Config.** `engineBaseUrl` (the browser-reachable engine-tier base, e.g. `http://host:8001`) is set in `config/custom/vorpal/api.json` via the standard `SettingsManager`. The app registers a `Configuration` MBean, so it gets a portal card automatically.
- **Live "try it"** against the engine tier is cross-origin and needs CORS on the services (see below). The vendored Scalar bundle (`assets/scalar/standalone.js`, pinned 1.57.5) is served locally — no CDN — for air-gapped installs.

### Framework: opt-in CORS filter for REST endpoints

A `CorsFilter` is now registered fleet-wide via the framework's `META-INF/web-fragment.xml`, so every WAR that bundles the framework JAR (all of them) gets it. It enables the API Explorer's live "try it" requests to reach service REST endpoints across origins.

- **No-op by default.** It adds nothing and changes no behavior unless an operator sets `-Dblade.cors.allowedOrigins=<origin>[,<origin>…]` (exact origins, comma-separated) on the domain. Typically that's the AdminServer origin the API Explorer is served from.
- **Credentialed, exact-match only.** When the request `Origin` is in the allowlist it emits `Access-Control-Allow-Origin: <that origin>` + `Access-Control-Allow-Credentials: true` and handles `OPTIONS` preflight. A wildcard `*` is intentionally unsupported (invalid with credentials; reflecting arbitrary origins with credentials would be unsafe).
- **No CPS-path impact.** The filter is HTTP-only and async-aware; SIP messages never traverse servlet filter chains, so the high-CPS path is untouched.

### Transfer API: corrected `notification` field documentation

The `notification` field in a transfer REST request is a **`Notification` object** (set its `style` to `none`/`async`/`callback`/`jms`), not a bare string. Its OpenAPI `@Schema` description previously read "Type of notification: none, async, callback, jms" with `defaultValue = "async"` — a scalar default on an object field — which led callers to send `"notification": "async"` and hit a JSON-B deserialization error. The description now documents the object shape and the scalar default is removed; the correct request form is `"notification": { "style": "async" }`. Documentation only — no behavior or contract change.

### Javadoc site is now an admin app with a portal card

The Javadoc WAR moved from the top-level `javadoc/` module to `admin/javadoc/` and is mounted at `blade/javadoc` (was `/javadoc`) so it appears as a card on the portal alongside the other admin tools.

- **Portal card.** Registers a metadata `SettingsManager` (`JavadocSettings`/`Sample`/`Startup`) so the launcher card reads "API Reference / BLADE Javadoc" instead of a bare slug. Card discovery (`PortalCardsResource`) only walks `blade/*` context-roots, which is why the context-root changed from `/javadoc`.
- **Public.** No FORM auth on this WAR — the docs stay openly readable, as before. (Sanctioned: it's the one admin card that isn't login-gated.)
- **Build.** Registered as `admin/javadoc` in the `javadocs` profile; `collect-javadocs.sh`'s parent path and the dist-copy path adjusted for the new depth, and its stale Admin module list refreshed. Context-root references updated across README/DEPLOYMENT.

### Configurator: command-line validation + REST API auth

The Configurator's validation/deploy REST API (`/blade/configurator/api/v1/*`) is now reachable and CLI-authenticated, fixing two bugs that made `blade-validate.sh` unusable.

- **REST API was never wired up.** The Configurator had no JAX-RS `Application` class (unlike portal/tuning/logs), so `ValidationAPI`'s `@Path` mapped to nothing and every `api/v1/*` call returned `404`. Added `RestApplication` (`@ApplicationPath("/api/v1")`) and shortened `ValidationAPI`'s class path to `/`; external URLs are unchanged.
- **CLI auth via HTTP Basic, not the login form.** A FORM-declared WAR ignores an `Authorization: Basic` header (it redirects to `login.jsp`), and the `enforce-valid-basic-auth-credentials` domain flag does not change that. So `/api/v1/*` is now carved out of the FORM security-constraint and authenticated by a new `BasicAuthFilter`, which validates the header against the WebLogic realm and requires an admin role (`Admin`/`Operator`/`Deployer`/`Monitor`). The browser Editor still uses FORM login + the shared session cookie — this is the sanctioned exception to the admin-tier "never declare BASIC" rule, since the WAR still declares FORM and only the API path is filtered.
- **`blade-validate.sh`** now authenticates with the Basic header (`curl -u`) instead of POSTing to `j_security_check`, and its `--context` default is corrected to `blade/configurator`.
- **Docs:** new Configurator Handbook page (`docs/cli.html`, "Command-Line Validation") and README section; troubleshooting rows added for the 302/401/403/404 cases.

### Deployment overhaul

BLADE deploys in **four tiers**: FSMAR (`approuter/`), shared library (AdminServer + cluster), admin WARs (AdminServer only), and the services EAR (cluster only). Previously these were conflated in the docs, there was no unified install tool, and `services/pom.xml` defaulted service-EAR deployment to AdminServer — the wrong target.

- **New `DEPLOYMENT.md`** — single source of truth for operators: four-tier mental model with architecture diagram, install sequence, `./deploy.sh` reference, FSMAR OCCAS-console walkthrough, troubleshooting guide, and the artifact-to-target map.
- **New `./deploy.sh`** — profile-driven deployment wrapper. Usage: `./deploy.sh <env> [tier] [--build VER] [--dry-run]`. Handles all four tiers, iterates admin WARs automatically, `cp`/`scp`s FSMAR to `approuter/`, prints a per-tier summary. Supports `undeploy`, `status`, `--dry-run`, and `--build` pinning.
- **New `build-profiles/deploy/` directory** — deployment config lives alongside module and platform profiles.
  - `<env>.conf` (committed) holds connection details, target names, approuter path, and which build profile's EAR to deploy.
  - `<env>.secret` (**gitignored**) holds `wls.password=…` only.
  - `<env>.secret.example` (committed) is a safe template.
- **Secret safeguards** — four independent guards prevent password commits: top-level `.gitignore`, nested `build-profiles/deploy/.gitignore`, `deploy.sh` pre-flight `git check-ignore`, and a mode-600 warning. Password resolution order: `BLADE_WLS_PASSWORD` env var → `<env>.secret` → interactive prompt with save offer.
- **Auto-generated `dist/<ver>-<build>/DEPLOYMENT.txt`** — `build.sh` writes a four-column manifest (Artifact, Tier, Target, Purpose) after every successful build, so operators can see at a glance what goes where.
- **README refreshed** — admin app table updated against 2.9.5 reality (console/configurator/flow/tuning/file-manager/explorer/watcher/javadoc), four-tier ASCII diagram added, redundant deploy sections collapsed into `DEPLOYMENT.md` pointers.
- **`libs/fsmar/README.md`** — install steps replaced with a pointer to `DEPLOYMENT.md`; tutorial content kept.

### Breaking change

- **`services/pom.xml` `-Pdeploy` no longer defaults `wls.targets=AdminServer`.** A services EAR belongs on the engine cluster, never on AdminServer, and the old default silently deployed it to the wrong place. The caller must now supply `-Dwls.targets=<cluster>` explicitly, or use `./deploy.sh <env> services` which sets it from the deploy profile. Same applies to `-Pundeploy`, `-Pstop`, `-Pstart`.

### Removed

- **`admin/json-forms/` module** — the `/forms` webapp (`vorpal-blade-admin-json-forms.war`) is removed. Its JSPs referenced `ConfigurationMonitor` / `ConfigHelper` classes that live in the configurator and file-manager WARs, so the app couldn't actually resolve them at runtime. It had no Java source of its own and was a dead scaffolding module. Its role is covered by `admin/configurator/`.

## 2.9.5

**Build system: Maven**

This is the first release built entirely with Maven. ANT is no longer supported.
Build with `./build.sh` or directly with `mvn`.

### Deployment Changes

- **Shared library required on AdminServer.** The `vorpal-blade` shared library must now be
  deployed to the AdminServer in addition to the engine cluster. All admin applications reference
  it via `<library-ref>` instead of bundling JARs in each WAR. This significantly reduces WAR
  file sizes and ensures consistent dependency versions across all applications.

- **Configurator replaces the console app.** The standalone configurator application
  (`vorpal-blade-admin-configurator`) has been promoted to the primary configuration tool.
  The old embedded configurator code inside the console has been removed.

### Admin Application Restructuring

The monolithic `dev-console` has been broken into focused, independent applications:

| Application | Context Root | Purpose |
|---|---|---|
| **console** | `/blade` | Navigation shell — links to all other admin apps via sidebar/iframe |
| **flow** | `/flow` | FSMAR configuration editor — visual diagram editing with mxGraph |
| **tuning** | `/tuning` | OCCAS/WebLogic tuning — JVM, SIP timers, thread pools, work managers |
| **file-manager** | `/files` | WebSocket-based configuration file management and monitoring |
| **explorer** | `/explorer` | EasyUI-based experimental UI — endpoints, jstree, forms |
| **json-forms** | `/forms` | Legacy JSON configuration form editor with multiple JSP iterations |

### Removed

- `admin/configurator/` module — replaced by the standalone configurator
- `admin/dev-console/` module — contents redistributed to flow, file-manager, explorer, json-forms

### Tuning Application (New)

New admin application for tuning OCCAS and WebLogic settings, accessible at `/tuning`.

- **Authentication** — Enable/disable Single Sign-On across all admin apps
- **Node Manager** — View Node Manager configuration per machine
- **JVM Settings** — Per-server heap, metaspace, GC collector, flags, and additional arguments
- **Server Tuning** — Thread pool minimum, socket readers, max message size, connection timeouts
- **SIP Protocol** — RFC 3261 timers (T1/T2/T4, Timer B/F/L/M/N), protocol behavior, feature flags
- **OCCAS Thread Tuning** — All 9 WLSS work managers with editable fair-share, min/max threads, and capacity constraints
- **Cluster** — Cluster topology, member warmup, migratable targets

All settings include descriptive tooltips explaining their purpose and impact.

### SSO and Cookie Path

- All admin applications now use `cookie-path=/` in `weblogic.xml` to support Single Sign-On
  across admin apps loaded in the console shell's iframes.
- Unique session cookie names are retained per app to avoid session collisions.
- SSO requires enabling `AuthCookieEnabled` on each WebLogic server (configurable via the
  performance app).

---

## 2.9.4

**Build system: ANT**

This is the last release built with ANT (`build.xml`). All subsequent releases use Maven.

### Notes

- Admin console was a single monolithic application (`dev-console`) containing diagram editing,
  file management, EasyUI forms, JSON editor, and configurator functionality.
- Admin applications bundled all dependencies as standalone WARs.
- Configurator was embedded inside both the console and dev-console applications.
