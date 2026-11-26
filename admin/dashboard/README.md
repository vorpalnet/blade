# Dashboard

One page for OCCAS and BLADE: live server health, live operations, and call
analytics with a report behind every number. It replaces what the WebLogic Console
showed before the Remote Console, and the call reports a BI tool would otherwise
need.

`blade-dashboard.war`, context root `/blade/dashboard`, deployed to the AdminServer.
It ships loose in `dist/admin/` and inside `blade-admin.ear`.

## What it shows

**The board** (`/blade/dashboard/`) fits one screen and never scrolls. A row of
headline numbers (servers running, calls now, calls, answered, median call, calls
flagged, queued now), then six panels: servers, traffic, operations, outcomes,
applications and calls. Each panel switches between views with the tabs in its
header instead of stacking more charts below. A tile that needs attention is
outlined and says what is wrong in words.

**The dashboard is the front door.** The server's bare address and `/blade/portal/` land
here. A rail down the left lists every other admin app and then every service, the name
always under its icon; hovering says what it does. An app opens at its own address; a
service opens the Configurator at that service. Nothing is hidden by grants: an app that
refuses someone shows a page naming the WebLogic roles that open it, so they know what to
ask for. The Dashboard pill at the top left opens About: the build's version and date, the
server, WebLogic and Java it runs on, and the copyright and license. The rail scrolls on its own and reads the
portal application's card list.

**Detail grows left to right, and a click narrows what is to its right.** The left
column says whether things work (Servers; how calls ended), the middle what they are
doing (Traffic; which applications), the right what went wrong (Operations; the calls
themselves). Click a server and Traffic and Operations show only that server. Click an
hour on a Traffic chart, or a cell of the weekday grid, and Operations shows only that
time. Click Failed in Outcomes and Applications and Calls show only the failed calls;
click an application and Calls shows only its calls, each one opening in Trace. Applications'
Causes tab groups the bad calls by what the flight recorder found (whose fault, what went wrong, and
which server or application); click a cause and Calls shows only its calls. A
narrowed panel says so in its header, with a ✕ to undo it. The headline numbers never
narrow. The choices are in the page's address, so Back undoes a step and a copied link
opens the same view.

**Live, a number of days, or a custom range.** Live, the default, is the last hour by the
minute. A custom range takes a start and an end, read in the board's time zone, and can
take a while over a long span. Charts cut the range into minutes, quarter-hours, hours
or days by its length. Every panel shows the range, Servers included: over a past range
it shows each server's state (as it is now, when the range ends now), its peak heap
and CPU, its restarts and its most stuck threads, from the minute samples. A view that can only show now (the connection
pools, the network map, the open issues) says "live" in its header. Operations in the
past comes from the database: Issues lists only what was still open when the range ended.
An endpoint or trunk that goes down three times within an hour on one server, or a problem
its application raises and clears three times (overload), is raised as flapping
(`flapDowns`, `flapWindowMinutes`): the downs clear themselves, the flapping stays until an
admin clears it. Traffic › Queues charts the most callers each queue held waiting,
every server added up; the Queued now tile reads the queue app's gauges live.

The **Status** panel's tabs (Servers, JDBC, Bus, Headroom, Apps) each carry the map's mark
for their state, whichever tab is showing: a circle working, a diamond trouble, a square
down, with a count of what is wrong and the reasons on hover. A pool not running, a
subscription nothing consumes or an application not ACTIVE marks its tab down, so the
database going away shows on the JDBC tab while the admin looks at Servers. The worst
tab's mark also sits beside the panel's title. Status › Bus says whether the board can be trusted: how fresh the stored events are, each
subscription's backlog, and the events the bus parked, which an Admin or Operator deletes.
Status › Apps lists each application's state and framework build per server, and says when a
server's metaspace has grown enough from redeploys that a restart would pay; a server past
`metaspaceCeilingPercent` of its maximum is also raised under Issues, since its next class load fails. It also
says whether each application runs its configuration file, and how long each TLS certificate has
left. Operations › Trunks and Applications › Downstream follow each trunk and each server the
calls were sent to over the range. Calls finds a phone number's calls; Status ›
Headroom sets each server's busiest minute against its measured capacity; and the `notify`
settings send each problem, trunk, endpoint and remote change to webhooks and email.

Traffic's **Network** tab is a map of the sites in the settings' `sites` list: where this
domain's servers run (`cluster`), where calls arrive from (`inbound`) and where they are
sent (`downstream`), with a line for each route. A site and each line take the stoplight
colour of their health and a shape that says the same (circle working, diamond trouble,
square down, hollow no data):
- a downstream site from the balancer's OPTIONS pings to its endpoints, a gateway's failing
  trunk registration, and the legs its servers refused in the last `networkWindowMinutes`:
  equipment failing (408, 5xx) is amber and red at `networkFailingCalls`, configuration
  refused (404, 403, 488 and the like) amber, a callee's busy or decline shown uncoloured;
- an inbound site from when it last sent a call, with a warning after `quietMinutes`;
- this domain's servers from their live state;
- the connection pools whose database is at a site (`datasources`), read live;
- the services applications call there (REST lookups, token endpoints, directories),
  from each application's `Remotes` MBean, with circuit breakers that are open;
- the event bus, on the cluster site, as the JMS broker sees it.

Scroll or pinch to zoom the map and drag to move it. A site's name shows when you point
at it; a site in trouble or down keeps its name showing. Sites close enough to overlap share
one mark until you zoom in far enough to part them; clicking a mark shows every server there.
A balancer site with coordinates joins the map without being entered twice. Addresses no
site claims are listed in the "Not on the map" box at the map's upper left; each row
opens the Configurator at the setting that would place it (a balancer endpoint's site,
or the dashboard's own `sites`).

- One domain or all of them, chosen by clicking a domain's heading in Servers. This
  domain's servers and operations are live: runtime MBeans and the event bus, every 5
  seconds. Another
  domain's servers come from the minute samples its own dashboard writes to the
  shared analytics database, so a domain shows here only if it runs the dashboard.
- Reports over days are at most five minutes old, so a wall of open browsers costs the
  database one query per report every five minutes; Live's are at most 15 seconds old.
- Thresholds and refresh intervals are in the dashboard's settings, in the
  Configurator.
- Below 1000 × 640 the board stacks into a scrolling page.
- Times are the viewer's: the browser's zone unless another is picked beside the
  clock. The data is UTC; days and hours are cut in the chosen zone.

**Every issue says where to look next.** Click an issue under Operations and Outcomes shows it
in full, with its links: the server's log at that minute first (with the endpoint or trunk
searched for), then the page that fixes it when there is one (the Balancer for an endpoint, the
gateway's settings for a trunk, the page a problem names). The rows themselves link nowhere but
to the next panel, except a dropped call, whose ↗ opens Trace at that call as a call under
Calls does. In Servers, the ↗ beside a server's name opens its log (the name itself narrows the
board), and stuck threads open the container's stuck-thread warnings. Each app says what it
opens in an `opens.json` beside its pages, and the board finds the apps from the portal's card
list: an app not deployed gives no link, and a new app that declares what it opens is linked
without a change here. Links open in one window per app. An application can raise a problem of its own with
the page that fixes it (`Problems.raise` in the framework), or a warning when nothing has failed
yet (`Problems.warn`); it shows under Issues until cleared, a warning worded as one. The options
service raises both for its engine's overload: refusing new calls, and the garbage collection,
heap or lock failures that come before it.

**Clearing an issue by hand.** Click the issue under Operations, then **Clear** in Outcomes. The
dashboard publishes the event that would have cleared it (`problem.cleared`, `endpoint.up` or
`trunk.unregistered`, with who cleared it), so the live board and the history both close it and
the record keeps the raise. Applications report on the change, so an issue that is still true
shows again only when its application next reports it. A service cut off by a breaker has no
Clear: it is read live from the breaker. Clearing needs the WebLogic Admin or Operator role, as
deleting a parked event does.

**What changed.** Operations has a Changes tab, newest first: one row a day, or one a minute
over a day or less, saying which servers and applications restarted and which configuration
files were pushed or saved. Hover a row for every change with its time. Restarts come from the
minute samples; configuration changes from `v_config_changes`, and the operations history from
`v_ops_events`. Both need the analytics service on the framework that persists those events.

**Who sees what.** Sign-in is WebLogic's, like every admin application: the login form, or
SAML 2.0 where the AdminServer is a service provider, and an identity-domain account works
wherever the realm has the Oracle Identity Cloud Integrator (see [SECURITY.md](../../SECURITY.md)). The grants in
the dashboard's settings then decide, per group, which domains' servers and which tenants' and
departments' calls are shown. A department sees only its own parts of a call. The grants start
out as the four WebLogic admin roles seeing everything; `"grants": null` does the same, and an
empty list shows nothing. Individual calls and what was said are a separate
question, answered by the `access` policy: a rule granting `phi:transcript`, the same rules the
Recordings app reads. It starts out granting it to the four WebLogic administrator groups,
signed in through WebLogic (`signIn: weblogic`): an identity domain's own `Administrators`
group is the cloud account's administrators, not these. A second rule grants it to the group
`Admin` however it signed in, the identity domain's group for BLADE's Admin role. Each
look at individual calls is recorded as a `dashboard.viewed` event: a board left open records
its call list once an hour, not at every refresh; a new range, narrowing or number search is
recorded at once.

**Reports** (`/blade/dashboard/report.html?r=<report>`): a panel's title opens its
full report, queried live, with a date range, a domain selector, an account search and an "Include
sample data" switch. The settings stay in the address bar, so a report can be
bookmarked or sent to a colleague.

| Report | Answers |
| --- | --- |
| Application metrics | every counter and timing each application keeps, as history past the redeploy that resets it |
| Data health | what each application reports and never sends, events the bus refused, which applications share a call, calls recorded twice |
| Call volume | calls per day and hour, hour × weekday, by application, engine and tenant, peak calls up at once |
| Call duration | average, median and longest; calls by length; duration per application |
| Call outcomes | started, answered, completed and lost calls; answer rate per application |
| Open sessions | sessions that never closed, whenever they started |
| Platform activity | application starts and stops, versions that handled calls, each server's SIP traffic, refusals, sessions, heap and threads minute by minute |
| Event activity | every recorded event, by type and application |
| Call risk | assessments, bands, triggering signals, what each signal contributed; agent verdicts, and the worst band against the verdict |
| High-risk calls | calls that reached WATCH or SUSPECT, worst first |
| Caller conversation | utterances, intents, and whether the system was addressed |

Rows written by the Analytics Console's sample-data generator (`cluster_name =
'sample'`) are left out unless a report asks for them.

## Running it

The analytics half needs the analytics database: the `BladeAnalytics` data source
targeted at the AdminServer, holding the reporting views from
`services/analytics/sql/<database>-analytics-views.sql`. Oracle, MySQL and SQL Server
all work: the reports are JPA queries over those views. Without the data source the
dashboard still runs; the analytics cards say why they are empty.

Settings (Configurator, `blade-dashboard.json`):

| Setting | Default | Meaning |
| --- | --- | --- |
| `analyticsDataSource` | `jdbc/BladeAnalytics` | JNDI name of the analytics data source |
| `historyDays` | `30` | days of history the overview cards cover |
| `geoIpFile` | `geoip/dbip-city-lite.mmdb` | the geo-IP file that locates addresses no site claims, relative to the domain root |
| `geoAsnFile` | `geoip/dbip-asn-lite.mmdb` | the geo-IP file that names the network owning each located address |

Access needs one of the Admin, Operator, Deployer or Monitor roles, through the
portal login.

### Locating addresses

The Network map places an address on the site that claims it in `sites`. Every other
address it meets (a call's origin, a server that refused a leg, a balancer endpoint, a
failing service) is recorded in the analytics table `BLADE_NETWORK_ADDRESS` and located,
so it shows on the map without being typed in. A private address (10.x, 172.16/12,
192.168.x) joins the site whose server saw it, or the cluster's site. A public address is
looked up in a geo-IP file on the AdminServer's disk and drawn at its city, named for
the city; pointing at it says which geo-IP file placed it. Trace's Route tab records and places the hops of the calls it shows the same
way. A site in `sites` always claims first.

This domain's own servers need no site either. A server no site names is located by its
public addresses (a SIP channel's public address, its listen address) and drawn on a
`cluster` site named for the domain, or on a written site within 50 km of it; servers
with only private addresses join it. Write a site only to name the place or pin it.

Each located address also gets the network that owns it (its autonomous system, such as
AS14618 Amazon.com, Inc.) and its reverse DNS name; Trace's Route tab shows them when a
place is clicked. The geo-IP files are DB-IP's free IP to City Lite and IP to ASN Lite, in
`.mmdb` form (CC BY 4.0; the maps credit them). A new edition comes out monthly.
`./install.sh <env> geoip` fetches both into `<domain>/geoip/`, outside `config/`, which
WebLogic copies to every server; the installer's `geo` row does the same, and
`upgrade.sh` refreshes them when they are a month old. For a domain with no internet
access, download them elsewhere and set the profile's `geoip.source` to the directory
holding them (gzipped or not); the same commands copy them in.

The dashboard reopens a file when it changes. Without them, addresses are still recorded,
private ones are placed, and public ones wait for the files. The table comes from
`upgrade.sh` (migrations 005 and 006).

Charts are drawn with [D3](https://d3js.org), served from the portal WAR
beside the map's atlases, never a CDN; see
`admin/portal/src/main/webapp/lib/vendor/THIRD-PARTY.md`.
