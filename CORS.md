# Calling BLADE's HTTP APIs from another site (CORS)

A customer's own web page, served from their web server, can drive BLADE's REST
APIs from the browser: place a call through tpcc, transfer one, read a caller's
context. The browser allows that only when BLADE says the page's site may call it.
That permission is CORS, and in BLADE it is one file for the whole domain,
`blade-cors.json`, edited in the Configurator and applied by every application on
every server within a second of publishing. No restart, no redeploy.

This guide covers turning it on, what each setting does, how the file reaches the
engines, how to check it from a shell, and what to look at when a browser still
says no.

## Turning it on

1. Open the Configurator and pick **blade-cors** from the list.
2. Add the page's origin to **allowedOrigins**, for example
   `https://portal.example.com`. An origin is the scheme, host and port of the page
   that makes the call, with no path: the address bar of that page up to the first
   `/` after the host.
3. Save. With auto-publish on, the Configurator copies the file to every server as
   it saves; with it off, press **Publish**. Each application reads its server's
   copy within a second.

That is all for tpcc, transfer and context. The page then calls them with its
credentials (`fetch(url, {credentials: 'include'})`, or an `Authorization` header
it sets) and reads the answer.

## The file

`<domain>/config/custom/vorpal/blade-cors.json`:

```json
{
  "allowedOrigins" : [ "https://portal.example.com", "https://portal.example.com:8443" ],
  "exposeHeaders" : [ "Location" ],
  "maxAgeSeconds" : 600
}
```

| Setting | What it does |
|---|---|
| `allowedOrigins` | The pages allowed to call. Case does not matter, and a default port (443 for https, 80 for http) may be written or left out: `https://Portal.example.com:443` and `https://portal.example.com` are the same origin. A trailing `/` is ignored. Anything that is not `scheme://host[:port]` is ignored and logged. Empty: no other site's page may call. |
| `exposeHeaders` | Response headers the page's script may read beyond the few every browser shows (`Content-Type`, `Cache-Control` and the like). A page that creates something and reads its `Location` needs `Location` here. Empty: none. |
| `maxAgeSeconds` | How long a browser may reuse a preflight answer before asking again. Browsers cap it: Chrome at 7200, Firefox at 86400. Default 600. |

There is no wildcard. `*` is not valid with credentials, and reflecting any origin
with credentials would let every site on the internet act with a signed-in
operator's session. Name each page's origin.

The file is domain-wide only. The Configurator's Cluster and Server targets save a
copy under `_clusters/` or `_servers/`, which nothing reads.

## What the browser gets

For a page whose origin is allowed, on every application that carries the BLADE
framework:

- **The preflight.** Before a call that sends credentials or a JSON body, the
  browser sends an `OPTIONS` request with `Access-Control-Request-Method`. BLADE
  answers it 204 with `Access-Control-Allow-Origin` (the page's own spelling of its
  origin), `Access-Control-Allow-Credentials: true`, the method and headers the
  browser asked for, and `Access-Control-Max-Age`. A preflight from a public page
  to a private address that carries Chrome's `Access-Control-Request-Private-Network`
  gets `Access-Control-Allow-Private-Network: true` as well.
- **The call.** The real request gets `Access-Control-Allow-Origin`,
  `Access-Control-Allow-Credentials: true` and, when set,
  `Access-Control-Expose-Headers`. Its POST, PUT and DELETE also pass the
  cross-site request check (`SameOriginFilter`), which refuses state-changing
  requests from any other site's page.

For any other origin nothing is added: the browser refuses to hand the answer to
the page, and the page's POST, PUT and DELETE are refused 403 before they reach
the application. Every reply carries `Vary: Origin` while any origin is allowed, so
a cache between the browser and BLADE never serves one site's answer to another.

Scripts, `curl`, and server-to-server calls send no `Origin` and are not affected
by any of this. CORS is a rule browsers enforce on pages.

## How the file reaches every server

The Configurator, on the AdminServer, owns the file. On a save with auto-publish
on, or on **Publish**, it copies `blade-cors.json` to each server through that
server's `vorpal.blade:Type=Templates` MBean, the same channel `_templates/` files
travel. A server whose copy already matches is skipped, which is also how a disk
the engines share with the AdminServer is recognized. On each server every
application looks at its copy at most once a second and re-reads it when it
changed, logging the result:

```
CORS: allowed origins [https://portal.example.com] (blade-cors.json)
```

The Configurator reports each push by server: pushed, already current, or failed.
A server where no application is built with this release yet cannot receive the
file and is named in the report:

```
blade-cors.json: already current on AdminServer; not sent to engine0, media0
(no application there is built with this release yet: redeploy one)
```

Until then that server keeps what it read before: its JVM properties, or nothing.
After redeploying applications on an engine with its own disk, publish
**blade-cors** once so the file lands there; an engine sharing the AdminServer's
disk reads the AdminServer's copy as soon as its applications are redeployed. A
push that failed leaves **blade-cors** pending on every Configurator page until a
Publish succeeds. The push result is in the AdminServer's server log
(`AdminServer.log`), under `blade-cors.json:`.

## First start: the default file

When the Configurator starts and the domain has no `blade-cors.json`, it writes
one. The new file carries over every origin `-Dblade.cors.allowedOrigins` names,
on the AdminServer and in any server's or server template's start arguments, so
a domain that used the property keeps its origins. With none, the file allows no
origin. It is then pending: press **Publish** once to put it on the servers. The
Configurator also writes the file's schema (`_schemas/blade-cors.jschema`, which
draws its form) and a sample (`_samples/blade-cors.json.SAMPLE`) on every start.
An existing file is never touched.

## The JVM properties, before the file

Earlier releases read `-Dblade.cors.allowedOrigins` and `-Dblade.cors.exposeHeaders`
from each server's start arguments, fixed until a restart. They still work on a
server that has no `blade-cors.json`. Once the file is on a server it alone counts,
and a property still set there is logged as ignored:

```
CORS: -Dblade.cors.allowedOrigins is ignored: blade-cors.json is present and decides
```

After the first Publish, remove the property from the start arguments (Tuning, or
the server's Server Start page) at the next convenient restart. Leaving it does no
harm; it is only misleading.

## The API's side: OPTIONS must reach BLADE

WebLogic checks a WAR's security constraints before any filter runs. A browser
sends the preflight without credentials, so on a path whose constraint covers
every method the container itself answers the preflight 401, BLADE's CORS answer
never happens, and the browser refuses the real call. tpcc, transfer and context
open `OPTIONS` alone on their API paths with a constraint that has no
`auth-constraint`:

```xml
<security-constraint>
	<web-resource-collection>
		<web-resource-name>CORS preflight</web-resource-name>
		<url-pattern>/resources/*</url-pattern>
		<http-method>OPTIONS</http-method>
	</web-resource-collection>
</security-constraint>
```

Every other method still needs sign-in: proved on ashburn on 2026-11-17, an
unauthenticated `OPTIONS` answered 200 and an unauthenticated `GET` 401. An
`OPTIONS` from an origin that is not allowed reaches only JAX-RS's own reply, the
allowed methods, with no data. A new REST service that a page will call copies
this block for its API paths.

## Checking it from a shell

A preflight, as a browser on the allowed page would send it:

```bash
curl -sk -o /dev/null -D - -X OPTIONS \
  -H 'Origin: https://portal.example.com' \
  -H 'Access-Control-Request-Method: POST' \
  -H 'Access-Control-Request-Headers: authorization, content-type' \
  https://engine.example.com:8002/tpcc/resources/api/v1/call
```

Expected: `204`, `access-control-allow-origin: https://portal.example.com`,
`access-control-allow-credentials: true`, `access-control-allow-methods: POST`.
The same request with another origin: no `access-control-*` headers, and
`vary: Origin`.

A `401` here is the container refusing the preflight: the path's security
constraint has no `OPTIONS` opening (see above).

## When the browser still says no

The browser's console names the missing header. Read it with this table:

| Console says | Cause | Fix |
|---|---|---|
| Response to preflight request doesn't pass access control check: it does not have HTTP ok status | The container answered the preflight 401 | Open `OPTIONS` on that path (see "The API's side") |
| No `Access-Control-Allow-Origin` header is present | The origin is not in the file on that server, or the file has not reached it | Check the spelling (scheme and port), Publish, and look for the `CORS:` log line on that server |
| The value of `Access-Control-Allow-Origin` does not match | A proxy in front rewrote or added the header | Remove CORS handling from the proxy; BLADE answers it |
| A CORS error on the real call, after a good preflight | The container refused the call itself (401, 403) and its refusal carries no CORS headers | Check the credentials and the user's roles; the browser hides the real status |
| Request header field X is not allowed | The page sends a header the preflight did not ask for | Nothing in BLADE limits headers: the browser asked for a different set. Check the page's request |
| Refused 403 "Cross-site request refused" | A POST, PUT or DELETE from an origin not in the file | Add the origin |
| Permission was denied for this request to access the `unknown` address space | A public page calling a private address in Chrome | Allowed automatically once the origin is in the file |

A WebSocket is not covered by CORS. A cross-site WebSocket upgrade is refused by
the same cross-site check, and allowed for the origins in this file.
