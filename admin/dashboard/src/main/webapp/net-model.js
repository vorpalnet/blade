/* The network map's model: /network and /health put together into what
   charts.js networkMap draws, each site's members and state and the lines
   between sites. Pure: no DOM, no fetch, the time passed in, so it is
   exercised outside a browser. */
(function (global) {
	'use strict';

	function stateWord(n) {
		if (n.drained) return 'DRAINING';
		return String(n.state || 'UNKNOWN').toUpperCase();
	}

	function ago(ms, now) {
		var m = Math.round((now - ms) / 60000);
		return m < 1 ? 'just now' : m < 60 ? m + ' min ago' : m < 2880 ? Math.round(m / 60) + ' h ago' : Math.round(m / 1440) + ' days ago';
	}

	/* The fuller of a server's two SIP backlogs, OCCAS's work queues (the options app's
	   SipQueues MBean): work waiting for a thread as a share of the depth at
	   which the container refuses every request with 503. Null when the
	   server does not publish them. `busy` is the share at which the health
	   ping answers 503 first. */
	function queueFill(n) {
		var q = n && n.sipQueues;
		if (!q) return null;
		var worst = null;
		['transport', 'timer'].forEach(function (k) {
			var x = q[k];
			if (!x || x.depth == null || !x.capacity) return;
			var pct = Math.floor(x.depth * 100 / x.capacity);
			if (!worst || pct > worst.pct) worst = { queue: k, pct: pct, depth: x.depth, capacity: x.capacity };
		});
		if (worst) worst.busy = q.busyPercent || 0;
		return worst;
	}

	/* An engine over its overload line, in words: refusing new calls when the
	   container acts on the verdict, otherwise why nothing refuses yet. */
	function overloadNote(o) {
		var at = 'SIP messages taking ' + o.latencyMillis + ' ms, resumes below ' + Math.floor(o.refuseMillis / 2) + ' ms';
		switch (o.protection) {
		case 'active': return 'refusing new calls (503 Server busy): ' + at;
		case 'not installed': return 'overloaded, ' + at + ': nothing refuses new calls, blade-overload.jar is not installed';
		default: return 'overloaded, ' + at + ': the container is not asking for the verdict (sipserver.xml)';
		}
	}

	/* One of this domain's servers, from /health: running, a stuck thread,
	   shut down (a choice, so no colour), or any other state (trouble). */
	function serverMember(name, nodes) {
		var n = nodes.filter(function (x) { return x.server === name; })[0];
		if (!n) return { label: name, state: 'none', note: 'not reported' };
		var w = stateWord(n);
		if (w === 'RUNNING') {
			var f = queueFill(n);
			var o = n.sipQueues && n.sipQueues.overload;
			if (f && f.pct >= 100) return { label: name, state: 'down', note: 'SIP ' + f.queue + ' backlog full: refusing every request (503)' };
			if (o && o.refusing) return { label: name, state: 'down', note: overloadNote(o) };
			if (f && f.busy && f.pct >= f.busy) return { label: name, state: 'warn', note: 'SIP ' + f.queue + ' backlog ' + f.pct + '% full: pings answer 503 Busy' };
			if (o && o.refuseMillis && o.latencyMillis != null && o.latencyMillis * 2 >= o.refuseMillis) {
				return { label: name, state: 'warn', note: 'SIP messages taking ' + o.latencyMillis + ' ms: pings answer 503 Busy' };
			}
			if (o && o.warnings && o.warnings.length) return { label: name, state: 'warn', note: o.warnings.join('; ') };
			return n.threadsStuck > 0 ? { label: name, state: 'warn', note: n.threadsStuck + ' stuck threads' }
				: { label: name, state: 'up', note: 'running' };
		}
		if (w === 'SHUTDOWN') return { label: name, state: 'none', note: 'shut down' };
		return { label: name, state: /STARTING|RESUMING|DRAINING|ADMIN/.test(w) ? 'warn' : 'down', note: w.toLowerCase().replace(/_/g, ' ') };
	}

	/* A balancer endpoint as every engine sees it. Pings failing on every
	   engine is down, on some is trouble (a path, not the server). A refusal
	   (a 503, with the reason phrase the endpoint gave) is trouble wherever it
	   is: the endpoint answered, so it is alive, and the phrase says why, as
	   "Draining" or "Busy" does from a BLADE engine. The calls each engine
	   offered it are summed. */
	function endpointMembers(site, now) {
		var byName = {};
		(site.endpoints || []).forEach(function (e) { (byName[e.name] = byName[e.name] || []).push(e); });
		var out = Object.keys(byName).map(function (name) {
			var enabled = byName[name].filter(function (v) { return v.enabled; });
			if (!enabled.length) return { label: name, state: 'none', note: 'disabled' };
			var calls = traffic(enabled);
			/* An engine whose balancer has checked nothing for three ping
			   intervals stopped measuring: its verdict is as old as its last
			   check, and it still routes on it. Judged from the others. */
			var stale = enabled.filter(function (v) { return v.measuredAt && v.staleAfter && now - v.measuredAt > v.staleAfter; });
			var views = enabled.filter(function (v) { return stale.indexOf(v) < 0; });
			if (stale.length) {
				var held = stale[0].status === 'down' ? 'down' + (stale[0].note ? ' (' + stale[0].note + ')' : '') : stale[0].status;
				// The endpoint's name can be a server's ("engine1"): say whose balancer, and that it pings this endpoint.
				var said = (stale[0].config || 'the balancer') + ' on ' + nodeNames(stale) + ' stopped pinging it ' + ago(stale[0].measuredAt, now)
					+ ' and still routes on its last verdict, ' + held + '. Restarting ' + (stale[0].config || 'the balancer') + ' there starts its pings again';
				if (!views.length) return { label: name, state: 'warn', note: said + calls };
				var rest = verdict(name, views, '');
				return { label: name, state: rest.state === 'down' ? 'down' : 'warn', note: rest.note + '; ' + said + calls };
			}
			return verdict(name, views, calls);
		});
		// the address calls go to, which the board narrows Applications and Calls by
		out.forEach(function (m) { var v = byName[m.label] && byName[m.label][0]; m.peer = hostOf((v && v.uri) || m.label); });
		return out;

		function verdict(name, views, calls) {
			var refusing = views.filter(function (v) { return v.status === 'down' && v.refused; });
			var failing = views.filter(function (v) { return (v.status === 'down' || !v.routable) && !v.refused; });
			if (failing.length) {
				var why = failing[0].note ? ' (' + failing[0].note + ')' : '';
				return failing.length === views.length ? { label: name, state: 'down', note: 'not answering pings' + why + calls }
					: { label: name, state: 'warn', note: 'not answering ' + nodeNames(failing) + why + calls };
			}
			if (refusing.length) {
				return { label: name, state: 'warn', note: 'refused: ' + refusing[0].refused
					+ (refusing.length === views.length ? '' : ' on ' + nodeNames(refusing)) + until(refusing, now) + calls };
			}
			/* The balancer starts each endpoint "up" with the note "unchecked" and
			   keeps it so until a ping or a call reaches it: with pinging off and
			   no call sent there, that "up" was never seen. */
			if (views.every(function (v) { return v.status === 'unknown' || v.note === 'unchecked'; })) {
				/* Name the setting that stops the pings, so the reader knows
				   it is by choice and where to turn them on. */
				var off = views[0].pingOff, cfg = views[0].config || 'the balancer';
				var why = off === 'health.pingEnabled' ? cfg + ' pings nothing (its health.pingEnabled is off)'
					: off ? 'its pings are off (' + cfg + ' ' + off + ')' : 'not pinged';
				return { label: name, state: 'none', note: 'never checked: ' + why + ', no call sent to it' + calls };
			}
			var rtt = views.map(function (v) { return v.rttMs; }).filter(function (r) { return r != null && r >= 0; });
			return { label: name, state: 'up', note: (rtt.length ? 'pings ' + Math.max.apply(null, rtt) + ' ms' : 'answering') + calls };
		}
	}

	/* How long a refusal keeps calls away: the Retry-After it asked for, or,
	   for a refused ping, until a ping is answered. */
	function until(refusing, now) {
		var back = Math.max.apply(null, refusing.map(function (v) { return v.downUntil || 0; }));
		if (back > now) return ', resumes in ' + Math.max(1, Math.ceil((back - now) / 60000)) + ' min';
		return back ? ', being offered calls again' : ', until it answers a ping';
	}

	function nodeNames(views) { return views.map(function (v) { return v.node; }).join(', '); }

	/* ' · 120 calls, 2 failed over', summed over every engine; nothing when
	   no engine has offered it a call. */
	function traffic(views) {
		var offered = 0, failed = 0;
		views.forEach(function (v) { offered += v.attempts || 0; failed += v.failovers || 0; });
		if (!offered) return '';
		return ' · ' + offered + (offered === 1 ? ' call' : ' calls') + (failed ? ', ' + failed + ' failed over' : '');
	}

	/* A connection pool as every server reports it (/health): down when a
	   server has it suspended, unhealthy or shut down; trouble when overloaded,
	   when a request is waiting for a connection, or when a reserve or a
	   reconnect failed within the window. */
	function datasourceMembers(site, nodes, now, windowMin) {
		return (site.datasources || []).map(function (name) {
			var views = [];
			nodes.forEach(function (n) {
				(n.jdbc || []).forEach(function (d) { if (d.name === name) views.push({ server: n.server, d: d }); });
			});
			var label = 'pool ' + name;
			if (!views.length) return { label: label, state: 'none', note: 'not reported by any server' };
			var worst = { state: 'up', note: '' };
			views.forEach(function (v) {
				var d = v.d, st = String(d.state || '').toLowerCase(), m;
				if (st && st !== 'running') {
					m = { state: st === 'overloaded' ? 'warn' : 'down', note: st + ' on ' + v.server };
				} else if (d.failuresAt && now - d.failuresAt < windowMin * 60000) {
					m = { state: 'warn', note: 'connections failing on ' + v.server + ' (' + d.failures + ' since it started)' };
				} else if (d.waiting > 0) {
					m = { state: 'warn', note: d.waiting + ' waiting for a connection on ' + v.server };
				} else {
					m = { state: 'up', note: d.active + ' of ' + d.capacity + ' connections in use' };
				}
				if (rank(m.state) > rank(worst.state)) worst = m;
				else if (worst.state === 'up' && m.state === 'up' && views.length > 1) worst = { state: 'up', note: 'running on ' + views.length + ' servers' };
			});
			return { label: label, state: worst.state, note: worst.note, route: true };
		});
	}

	/* The services applications call (framework Remotes), one member per
	   service however many applications and servers call it: down while a
	   circuit breaker has it cut off, trouble when a call failed within the
	   window, working when it has answered. */
	function remoteMembers(site, now, windowMin) {
		var by = {};
		(site.remotes || []).forEach(function (r) {
			var k = r.kind + ' ' + r.remote;
			(by[k] = by[k] || []).push(r);
		});
		return Object.keys(by).map(function (k) {
			var views = by[k], calls = 0, failures = 0, open = [], recent = null;
			views.forEach(function (r) {
				calls += r.calls; failures += r.failures;
				if (r.open) open.push(r);
				if (r.lastFailureAt && now - r.lastFailureAt < windowMin * 60000 && (!recent || r.lastFailureAt > recent.lastFailureAt)) recent = r;
			});
			var who = function (list) { return list.map(function (r) { return r.application + ' on ' + r.server; }).join(', '); };
			if (open.length) return { label: k, state: 'down', note: 'cut off by ' + who(open) + (open[0].lastFailure ? ': ' + open[0].lastFailure : ''), route: true };
			if (recent) return { label: k, state: 'warn', note: failures + ' of ' + calls + ' calls failed, last ' + ago(recent.lastFailureAt, now) + ': ' + recent.lastFailure, route: true };
			if (calls) return { label: k, state: 'up', note: calls + ' calls answered', route: true };
			return { label: k, state: 'none', note: 'not called yet' };
		});
	}

	/* The event bus as the broker sees it, one member per subscription name
	   (each server holds its own copy): down when no copy has a consumer, so
	   nothing receives its events; trouble when a thousand wait, or when a
	   leftover copy (restored by a JMS server's start beside the one the
	   application made again, NetworkServlet.bus) holds events; a leftover
	   holding none is only noted. Anything parked on the error queue is
	   trouble. Each member's `bus` is its name, which Operations narrows to. */
	/* A consumer attached to a copy where events wait, that has taken nothing
	   for this long, is stuck: attached reads as fine, yet nothing it holds is
	   handled (analytics-db on engine0, 2026-11-26: attached, 211 waiting,
	   nothing taken for 42 min after engine1 crashed, so no call on engine0
	   was stored while the board said analytics was current). */
	var STALL_MS = 2 * 60000;

	/* Events parked this recently mean something is failing now. */
	var PARKED_RECENT_MS = 60 * 60000;

	/* Whether a copy of a subscription is stuck (see STALL_MS). */
	function stalled(c, now) {
		return !!c.active && c.waiting > 0 && !!c.lastReceived && (now || Date.now()) - c.lastReceived > STALL_MS;
	}

	/* `clock` words a time (the board passes its own, in the chosen zone). */
	function busMembers(bus, now, clock) {
		if (!bus) return [];
		clock = clock || function (ms) { return new Date(ms).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }); };
		var byName = {}, order = [];
		(bus.subscriptions || []).forEach(function (s) {
			if (!byName[s.name]) { byName[s.name] = []; order.push(s.name); }
			byName[s.name].push(s);
		});
		var out = order.map(function (name) {
			var copies = byName[name], label = 'bus: ' + name;
			var stuck = copies.filter(function (c) { return stalled(c, now); });
			var live = copies.filter(function (c) { return c.active && !stalled(c, now); });
			var left = copies.filter(function (c) { return !c.active && c.leftover; });
			var idle = copies.filter(function (c) { return !c.active && !c.leftover; });
			var sum = function (cs) { return cs.reduce(function (n, c) { return n + (c.waiting || 0); }, 0); };
			var where = function (cs) { return cs.map(function (c) { return c.server; }).filter(function (v, i, a) { return a.indexOf(v) === i; }).join(', '); };
			var m = { label: label, bus: name };
			if (stuck.length) {
				m.state = 'down';
				m.note = 'stuck on ' + where(stuck) + ': its consumer has taken nothing since '
					+ clock(Math.max.apply(null, stuck.map(function (c) { return c.lastReceived; }))) + ', ' + sum(stuck) + ' waiting';
			} else if (!live.length) {
				m.state = 'down';
				m.note = 'receiving nothing, ' + sum(copies) + ' waiting';
			} else if (idle.length) {
				m.state = 'warn';
				m.note = 'no consumer on ' + where(idle) + ', ' + sum(idle) + ' waiting';
			} else if (sum(left) > 0) {
				m.state = 'warn';
				m.note = sum(left) + ' waiting on a leftover subscription on ' + where(left);
			} else if (sum(live) >= 1000) {
				m.state = 'warn';
				m.note = sum(live) + ' waiting';
			} else {
				m.state = 'up';
				m.note = 'consuming' + (sum(live) ? ', ' + sum(live) + ' waiting' : '') + (left.length ? ' · ' + left.length + ' empty leftover on ' + where(left) : '');
			}
			return m;
		});
		if (bus.errorQueue > 0) {
			/* Parked events are trouble while they keep coming. Left from a moment
			   that is over (nothing parked in the last hour), they are a cleanup:
			   the bus works, and Operations keeps the issue until they are deleted. */
			var n = bus.errorQueue + (bus.errorQueue === 1 ? ' event' : ' events');
			var newest = bus.errorQueueNewest, recent = !newest || (now || Date.now()) - newest < PARKED_RECENT_MS;
			out.push(recent ? { label: 'bus: error queue', bus: 'error queue', state: 'warn', note: n + ' failed processing' }
				: { label: 'bus: error queue', bus: 'error queue', state: 'up',
					note: n + ' parked, the newest ' + clock(newest) + ' ' + new Date(newest).toLocaleDateString([], { month: 'numeric', day: 'numeric' }) + '; nothing failing since' });
		}
		if (bus.topicConsumers === 0) out.push({ label: 'bus: topic', state: 'warn', note: 'nothing subscribed' });
		return out;
	}

	/* "2 × 503 server unavailable "Server Busy", 1 × 408 no answer from the
	   server in 15 min": the reason phrase the server wrote follows the
	   meaning, since for a 503 it is usually the cause. */
	function failureNote(failures, windowMin) {
		var by = {};
		failures.forEach(function (f) {
			var k = f.status + ' ' + f.meaning + (f.reason ? ' "' + f.reason + '"' : '')
				+ (f.retryAfter ? ' (asked to wait ' + f.retryAfter + ' s)' : '');
			by[k] = (by[k] || 0) + f.calls;
		});
		return Object.keys(by).map(function (k) { return by[k] + ' × ' + k; }).join(', ') + ' in ' + windowMin + ' min';
	}

	/* A site's refusals by who has to act (SipStatus on the server):
	   equipment failing turns the site amber, and red at failingCalls in the
	   window; configuration refusals turn it amber; callees saying no are
	   shown when zoomed in and colour nothing. */
	function failureMembers(site, net) {
		var kinds = { failing: [], misconfigured: [], callee: [] }, out = [];
		(site.failures || []).forEach(function (f) { if (kinds[f.kind]) kinds[f.kind].push(f); });
		var count = function (list) { return list.reduce(function (n, f) { return n + f.calls; }, 0); };
		if (kinds.failing.length) {
			out.push({ label: 'server failures', state: count(kinds.failing) >= (net.failingCalls || 3) ? 'down' : 'warn',
				note: failureNote(kinds.failing, net.windowMinutes), route: true });
		}
		if (kinds.misconfigured.length) {
			out.push({ label: 'configuration', state: 'warn', note: failureNote(kinds.misconfigured, net.windowMinutes), route: true });
		}
		if (kinds.callee.length) {
			out.push({ label: 'callees refusing', state: 'none', note: failureNote(kinds.callee, net.windowMinutes) + ' (normal)' });
		}
		return out;
	}

	/* What a member is, for the zoomed-in view: the WebLogic servers
	   ('server') and the SIP peers calls travel to and from ('sip': balancer
	   endpoints, trunks, calls arriving) are drawn; the other connections
	   (pools, remote services, the bus) and refusals are listed. */
	function kind(m, k) { m.kind = k; return m; }

	/* /network and /health into what the map draws: each site's members and
	   state, and the lines between sites. */
	/* The host of a SIP URI, a host:port or an address, lower case: the
	   framework's SiteAddresses.host, which the server recorded it under. */
	var HOST = /^(?:<)?(?:sips?:|tel:)?(?:[^@]*@)?\[?([^\]:;>?]+)/;
	function hostOf(a) {
		var m = HOST.exec(String(a == null ? '' : a).trim());
		return m ? m[1].toLowerCase() : null;
	}

	/* The unplaced addresses the dashboard located (net.located, from the
	   BLADE_NETWORK_ADDRESS table). A private one was placed at a site
	   ("site Ashburn") and joins it; a public one joins a place named for its
	   city (with its region or country added when a configured site already
	   has that name) and its source in its description,
	   and a line to the cluster: from it for calls arriving, to it otherwise.
	   The configured sites always claim first; this only places the rest.
	   Returns { extra: raw sites to add, members: site name -> members to add,
	   placed: address -> true, sources: [what located them] }. */
	function locatedPlaces(net, now) {
		var loc = net.located || {}, un = net.unplaced || {}, names = {}, byPlace = {};
		var out = { extra: [], members: {}, placed: {}, sources: [] };
		(net.sites || []).forEach(function (s) { names[s.name] = true; });
		function put(address, member, inbound, last) {
			var l = address && loc[address];
			if (!l || l.lat == null || l.lon == null) return;
			out.placed[address] = true;
			if (l.from && out.sources.indexOf(l.from) < 0) out.sources.push(l.from);
			var at = /^site /.test(l.from || '') ? l.from.slice(5) : null;
			if (at && names[at]) {
				(out.members[at] = out.members[at] || []).push(member);
				return;
			}
			var where = [l.city, l.region, l.country].filter(Boolean).join(', ') || address;
			// one place per city: two addresses there are rarely given the same coordinates
			var key = where, s = byPlace[key];
			if (!s) {
				s = byPlace[key] = { name: unique(l, address), city: where + ' · located by ' + (l.from || 'geo-IP'),
					lat: l.lat, lon: l.lon, roles: [], located: true, extraMembers: [] };
				out.extra.push(s);
			}
			s.extraMembers.push(member);
			if (inbound) {
				if (s.roles.indexOf('inbound') < 0) s.roles.push('inbound');
				s.inbound = { last: Math.max((s.inbound && s.inbound.last) || 0, last || 0) };
			} else if (s.roles.indexOf('downstream') < 0) {
				s.roles.push('downstream');
			}
		}
		/* A place's name: its city, unless a site already has it; then the
		   city with its region, then with its country, then the address. */
		function unique(l, address) {
			var tries = [l.city, [l.city, l.region].filter(Boolean).join(', '), [l.city, l.region, l.country].filter(Boolean).join(', '), address];
			for (var i = 0; i < tries.length; i++) {
				if (tries[i] && !names[tries[i]]) { names[tries[i]] = true; return tries[i]; }
			}
			return address + ' · ' + l.lat + ',' + l.lon;
		}
		(un.origins || []).forEach(function (o) {
			put(hostOf(o.origin), { label: o.origin, kind: 'sip', state: 'up', peer: hostOf(o.origin),
				note: o.calls + (o.calls === 1 ? ' call' : ' calls') + (o.last ? ', last ' + ago(o.last, now) : '') }, true, o.last);
		});
		(un.failures || []).forEach(function (f) {
			put(hostOf(f.server), { label: f.server, kind: 'refusal', peer: hostOf(f.server), state: f.kind === 'failing' ? 'down' : 'warn',
				note: f.calls + ' × ' + f.status + ' ' + (f.meaning || '') }, false);
		});
		(un.remotes || []).forEach(function (r) {
			put(hostOf(r.remote), { label: r.kind + ' ' + r.remote, kind: 'remote', state: 'warn',
				note: r.failures + ' of ' + r.calls + ' failed' }, false);
		});
		var uri = {};
		(un.endpoints || []).forEach(function (e) { uri[e.name] = e.uri; });
		endpointMembers(un, now).forEach(function (m) { put(hostOf(uri[m.label] || m.label), kind(m, 'sip'), false); });
		return out;
	}

	function model(net, nodes, now) {
		var lp = locatedPlaces(net, now);
		var cluster = [], sites = net.sites.concat(lp.extra).map(function (s) {
			var members = (s.servers || []).map(function (n) { return kind(serverMember(n, nodes), 'server'); })
				.concat(endpointMembers(s, now).map(function (m) { return kind(m, 'sip'); }));
			(s.trunks || []).forEach(function (t) {
				members.push({ label: 'trunk ' + t.gateway, state: 'down', kind: 'sip',
					note: 'registration failing' + (t.status ? ': ' + t.status + (t.reason ? ' ' + t.reason : '') : '') });
			});
			datasourceMembers(s, nodes, now, net.windowMinutes || 15).forEach(function (m) { members.push(kind(m, 'pool')); });
			remoteMembers(s, now, net.windowMinutes || 15).forEach(function (m) { members.push(kind(m, 'remote')); });
			(lp.members[s.name] || []).concat(s.extraMembers || []).forEach(function (m) { members.push(m); });
			var route = members.slice();
			busMembers(s.bus).forEach(function (m) { members.push(kind(m, 'bus')); });
			failureMembers(s, net).forEach(function (f) {
				if (!f.peer) f.peer = hostOf(f.label);
				members.push(kind(f, 'refusal'));
				if (f.route) route.push(f);
			});
			var inbound = null;
			if ((s.roles || []).indexOf('inbound') >= 0) {
				var last = s.inbound && s.inbound.last, q = s.quietMinutes;
				var quiet = q != null && (!last || now - last > q * 60000);
				inbound = { label: 'calls arriving', kind: 'sip', state: quiet ? 'warn' : last ? 'up' : 'none',
					note: last ? 'last ' + ago(last, now) : 'none in the last day' };
				members.push(inbound);
			}
			// The first member sets the start, so a site with no data still says why
			// ("never checked: …"); an empty start dropped every reason at 'none'.
			var worst = members.length ? members.reduce(function (w, m) { return rank(m.state) > rank(w.state) ? m : w; })
				: { label: 'nothing', state: 'none', note: 'no server, endpoint or call is placed here' };
			var site = { name: s.name, city: s.city, lat: s.lat, lon: s.lon, roles: s.roles || [], members: members,
				state: worst.state, summary: worst.note ? worst.label + ': ' + worst.note : '',
				routeState: route.reduce(function (w, m) { return rank(m.state) > rank(w) ? m.state : w; }, 'none'),
				routeNote: route.filter(function (m) { return m.state === 'down' || m.state === 'warn'; })
					.map(function (m) { return m.label + ': ' + m.note; }).join('; '),
				inbound: inbound, located: !!s.located };
			if (site.roles.indexOf('cluster') >= 0) cluster.push(site);
			return site;
		});
		/* One line per site and cluster, whichever way calls go: a carrier
		   both sends and takes calls, and two lines on one route read as two
		   routes. Its hover names each direction on a line of its own. */
		var links = [];
		cluster.forEach(function (c) {
			sites.forEach(function (s) {
				if (s === c) return;
				var says = [], state = 'none';
				if (s.inbound) {
					says.push('calls arriving: ' + s.inbound.note);
					if (rank(s.inbound.state) > rank(state)) state = s.inbound.state;
				}
				if (s.roles.indexOf('downstream') >= 0) {
					says.push('calls leaving: ' + (s.routeNote || (s.routeState === 'up' ? 'working' : 'no failures seen')));
					if (rank(s.routeState) > rank(state)) state = s.routeState;
				}
				if (says.length) {
					links.push({ from: s.inbound ? s.name : c.name, to: s.inbound ? c.name : s.name, state: state,
						note: s.name + ' and ' + c.name + '\n' + says.join('\n') });
				}
			});
		});
		return { sites: sites, links: links, placed: lp.placed, locatedBy: lp.sources };
	}

	function rank(state) { return { down: 3, warn: 2, up: 1 }[state] || 0; }

	global.BladeNetwork = { model: model, rank: rank, hostOf: hostOf, ago: ago, endpointMembers: endpointMembers, queueFill: queueFill,
		serverMember: serverMember, busMembers: busMembers, stalled: stalled, PARKED_RECENT_MS: PARKED_RECENT_MS };
})(typeof window !== 'undefined' ? window : globalThis);
