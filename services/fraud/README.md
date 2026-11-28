# Fraud Detection

Javadocs: `/blade/javadoc/fraud/` on the Admin Portal

Some fraud is invisible in any one call. A toll-fraud scanner that finds an open SIP edge sends an INVITE for an international number, waits for the 200 OK, and never sends the ACK. Then it tries again with a different prefix: `011`, `9011`, `00`, `810`, `+`. Each call alone looks like a caller who hung up. Together they are a search for a route to paid international numbers. Fraud Detection reads the calls BLADE already records, finds these sources, and lists them so [Call Blocking](../proxy-block/README.md) refuses their next call.

It is no extra box in the call path. It runs beside the analytics service on the engines, reads the analytics database, and touches no call.

## What it finds

| Rule | What it looks for | Reason on the block entry |
|---|---|---|
| Dial-plan probe | One source dials the same number behind `minPrefixes` (3) different prefixes, over at least `minCalls` (3) calls, none of them connected | `fraud:dial-plan-probe` |

A connected call never counts, so a person who dials `9` for an outside line and gets through is not a probe. Short dial strings (`100`, `10000`, the scanners' favourites) are not this rule.

On the SIP honeypot's first full day, the rule flagged all six sources that walked prefixes (up to 2,354 calls from one of them, 128 variants of one number from another) within five minutes of each one's third call, and nothing else. The replay is a unit test: `ProbeRuleTest` runs the day's calls, with addresses and numbers replaced.

## How it runs

Every `intervalSeconds` (300) each engine reads the last `windowMinutes` (180) of `callStarted` and `callConnected` events, runs the rules, and writes each source found to `blocked_sources` with a treatment and an expiry. Probes are slow (the first one recorded sent one call every seven minutes), so the window spans hours.

Every engine reads the same calls and finds the same sources. The table's primary key decides which engine lists a source: one insert succeeds and the others are no-ops. Only that engine publishes `org.vorpal.blade.services.fraud.sourceFlagged` on the BLADE event bus, so each source is announced once with no coordination between engines. A source that keeps probing has its entry extended; one that comes back after its entry expired is listed and announced again.

## Setting it up

1. **Record the fields it reads.** Each application whose calls it should read needs two `callStarted` selectors in its configuration's `analytics.events`:

   ```json
   "callStarted": {
     "attributes": [
       { "id": "source", "attribute": "originIP", "pattern": "^.*$", "expression": "$0", "dialog": "origin" },
       { "id": "requestUri", "attribute": "RequestURI", "pattern": "^.*$", "expression": "$0", "dialog": "origin" }
     ]
   }
   ```

2. **Create the table.** `blocked_sources` is part of the analytics schema: `./upgrade.sh <env>` adds it.
3. **Deploy `fraud.war`** to the engine cluster. It needs the `jdbc/BladeAnalytics` data source targeted there, as the analytics service does.
4. **Enforce.** In Call Blocking's configuration, add a selector to the `sip` connector that sets `${source}`, `{ "type": "attribute", "id": "source", "attribute": "originIP" }`, and a `jdbc` connector before `lists`:

   ```json
   {
     "type": "jdbc",
     "id": "sources",
     "dataSource": "jdbc/CallBlocking",
     "queryTemplate": "blocked-sources.sql",
     "circuitBreakerCooldownSeconds": 30,
     "selectors": [
       { "type": "attribute", "id": "listed", "attribute": "LISTED" },
       { "type": "attribute", "id": "treatment", "attribute": "TREATMENT" }
     ]
   }
   ```

   The lookup keys on the address the INVITE came from, which a fraudster cannot rotate the way they rotate caller IDs.

## Settings (`fraud.json`)

| Setting | Default | Meaning |
|---|---|---|
| `dataSource` | `jdbc/BladeAnalytics` | Where the analytics tables and `blocked_sources` are |
| `intervalSeconds` | 300 | Between passes |
| `windowMinutes` | 180 | How far back each pass reads |
| `applications` | all | Application names whose calls are read |
| `exempt` | private ranges | Addresses and CIDR blocks never flagged: test hosts, carriers, SBCs |
| `block` | true | Write block entries. Off, sources are only logged and announced |
| `treatment` | `decline` | `decline`, `tarpit` or `review`, as Call Blocking reads them |
| `blockDays` | 7 | How long an entry lasts |
| `suffixDigits`, `minPrefixes`, `minCalls` | 8, 3, 3 | The dial-plan probe's thresholds |

## A honeypot reads, it does not block

On a honeypot, run Fraud Detection to find sources and build the list, but do not let Call Blocking refuse them there. A honeypot that turns scanners away stops seeing what they try next. Blocking belongs on the edges that carry real calls.
