/* BLADE Dashboard board: everything on one screen, nothing below the fold.

   A row of headline numbers, then six panels. Each panel shows one view at a
   time and switches between views with the tabs in its header, rather than
   stacking more charts beneath it. A panel's title opens its full report
   (report.html), which is where the scrolling detail lives.

   Detail grows left to right. The left column says whether things work
   (servers; how calls ended), the middle what they are doing (traffic; which
   applications), the right what went wrong (operations; the calls
   themselves). Choosing something in a panel narrows the panels to its
   right: a server narrows Traffic and Operations, a time on a Traffic chart
   narrows Operations, an outcome narrows Applications and Calls, an
   application narrows Calls. A narrowed panel says so in its header, with a
   ✕ to undo it, and the headline numbers never narrow: the top of the board
   always tells the whole truth.

   Everything shows the range chosen in the top bar: Live (the last hour), a
   number of days, or a custom range. A view that can only show now, such as
   the connection pools, says "live" in its header instead.

   The range and every choice live in the URL's hash, so Back undoes a step
   and a link reproduces the view. This domain's servers and operations are
   read live (runtime MBeans and the event bus, every 5 s); everything over a
   range comes from the reporting views. Charts are drawn by charts.js; the
   report definitions are in reports.js. */
(function () {
	'use strict';
	var C = window.BladeCharts, R = window.BladeReports, getJson = R.getJson;
	/* Replaced by the dashboard's settings (/settings) when the board opens. */
	var LIVE_MS = 5000, ANALYTICS_MS = 60000, HEAP_HIGH = 85;
	/* How often the range's numbers are re-read while the board shows Live. */
	var LIVE_ANALYTICS_MS = 15000;
	/* What this viewer's grants show, from /settings. The server enforces it;
	   the board only says so instead of showing empty panels. */
	var RIGHTS = { platform: true, content: true };
	/* The range buttons between Live and Custom, in days; replaced by the
	   settings' ranges (/settings) when the board opens. */
	var RANGES = ['1', '7', '30'];
	function rangeLabel(d) { return d === '1' ? 'Last day' : d + ' days'; }
	/* Lines that are peers (servers, applications) take colours that rank
	   nothing; the good/fair/bad tokens are kept for outcomes. Each line is
	   named at its end, so the colour is never the only channel. */
	var LINE_COLORS = function () { return [C.token('--accent'), C.token('--info'), C.token('--ink-2')]; };
	var WEEKDAYS = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];

	function store(key, value) {
		try {
			if (value === undefined) return localStorage.getItem('blade.board.' + key);
			localStorage.setItem('blade.board.' + key, value);
		} catch (e) { /* private window: the board works without it */ }
		return null;
	}

	/* The domain shown: '' is every domain. localDomain is the one this board
	   runs in, the only one it can read live. */
	var scope = store('domain') || '', localDomain = null;
	function remoteScope() { return !!scope && !!localDomain && scope !== localDomain; }
	function scopeQuery() { return scope ? '&domain=' + encodeURIComponent(scope) : ''; }

	function el(tag, cls, text) {
		var e = document.createElement(tag);
		if (cls) e.className = cls;
		if (text != null) e.textContent = text;
		return e;
	}

	function cell(result, column) {
		if (!result || !result.rows || !result.rows.length) return null;
		var i = result.columns.indexOf(column);
		return i < 0 ? null : result.rows[0][i];
	}

	function rowsOf(result) { return (result && result.rows) || []; }

	function seriesOf(result, names) {
		return names.map(function (name) {
			var i = result.columns.indexOf(name);
			return { name: name, values: result.rows.map(function (r) { return [r[0], r[i]]; }) };
		});
	}

	/* ── what the board shows ──────────────────────────────────────────── */

	/* The range in the top bar and what the viewer chose to narrow by:
	   range is 'live', a number of days, or 'custom' with from and until in
	   epoch millis; slice is a time on a Traffic chart, {from, until}, or a
	   cell of the weekday grid, {dow, hod} with Monday 1. */
	var state = { range: 'live', from: null, until: null, server: null, site: null, slice: null, outcome: null, app: null, cause: null, peer: null, number: null, event: null, bus: null, parked: null, change: null, length: null };

	function isLive() { return state.range === 'live'; }
	/* Operations is read from the event bus while the board shows the live
	   hour with no time chosen; any other time comes from the database. */
	function liveFeed() { return isLive() && !state.slice; }

	function readHash() {
		var p = new URLSearchParams(location.hash.replace(/^#/, '')), st = {};
		var range = p.get('range') || 'live';
		st.range = range === 'live' || range === 'custom' || /^\d+$/.test(range) ? range : 'live';
		st.from = +p.get('from') || null;
		st.until = +p.get('until') || null;
		if (st.range === 'custom' && !(st.from && st.until && st.from < st.until)) st.range = 'live';
		st.server = p.get('server') || null;
		st.site = p.get('site') || null;
		st.outcome = p.get('outcome') || null;
		st.app = p.get('app') || null;
		st.cause = p.get('cause') || null;
		st.peer = p.get('peer') || null;
		st.bus = p.get('bus') || null;
		st.length = p.get('length') || null;
		// Never in the address: a phone number stays in this page only.
		st.number = state.number;
		// The Operations row shown in Outcomes: page state, like the number.
		st.event = state.event;
		// The parked event shown in Outcomes: page state, like the Operations row.
		st.parked = state.parked;
		st.change = state.change;
		st.slice = null;
		var s = p.get('slice');
		var m = s && /^(\d+)-(\d+)$/.exec(s), w = s && /^([1-7])@(\d{1,2})$/.exec(s);
		if (m) st.slice = { from: +m[1], until: +m[2] };
		else if (w) st.slice = { dow: +w[1], hod: +w[2] };
		return st;
	}

	function hashOf(st) {
		var p = new URLSearchParams();
		if (st.range !== 'live') p.set('range', st.range);
		if (st.range === 'custom') { p.set('from', st.from); p.set('until', st.until); }
		if (st.server) p.set('server', st.server);
		if (st.site) p.set('site', st.site);
		if (st.slice) p.set('slice', st.slice.dow ? st.slice.dow + '@' + st.slice.hod : st.slice.from + '-' + st.slice.until);
		if (st.outcome) p.set('outcome', st.outcome);
		if (st.app) p.set('app', st.app);
		if (st.cause) p.set('cause', st.cause);
		if (st.peer) p.set('peer', st.peer);
		if (st.bus) p.set('bus', st.bus);
		if (st.length) p.set('length', st.length);
		return p.toString();
	}

	/* A choice: the hash changes (a step Back can undo), then the board follows. */
	function choose(changes) {
		var next = {};
		Object.keys(state).forEach(function (k) { next[k] = k in changes ? changes[k] : state[k]; });
		var h = hashOf(next);
		if (h === location.hash.replace(/^#/, '')) { apply(next); return; }
		location.hash = h;
	}

	/* Where the range opens, in epoch millis, as the server cuts it. */
	function rangeStart(st) {
		st = st || state;
		if (st.range === 'custom') return st.from;
		if (st.range === 'live') return Date.now() - 3600000;
		if (st.range === '1') return Date.now() - 86400000;
		var d = new Date(Date.now() - (+st.range - 1) * 86400000);
		var parts = d.toLocaleDateString('en-CA', { timeZone: R.zone() }).split('-');
		return R.zonedMs(+parts[0], +parts[1], +parts[2], 0, 0);
	}
	function rangeEnd(st) { st = st || state; return st.range === 'custom' ? st.until : Date.now(); }

	function apply(next) {
		var prev = state;
		/* A time chosen outside the new range goes; the rest of the choice stays. */
		if (next.slice && next.slice.from && (next.slice.until < rangeStart(next) || next.slice.from > rangeEnd(next))) next.slice = null;
		state = next;
		var rangeChanged = prev.range !== next.range || prev.from !== next.from || prev.until !== next.until;
		/* An Operations row was chosen from the list a range and a server
		   made: a new range, or a server or site it is not on, lets it go. */
		var dropped = false;
		if (next.event && (rangeChanged || prev.server !== next.server || prev.site !== next.site)) {
			var on = chosenServers();
			if (rangeChanged || (on && next.event.node && on.indexOf(next.event.node) < 0)) { next.event = null; dropped = true; }
		}
		if (dropped && P.outcomes && P.outcomes.current === 'problem') {
			P.outcomes.select(outcomesBefore || 'ended');
			outcomesBefore = null;
		}
		var sliceChanged = JSON.stringify(prev.slice) !== JSON.stringify(next.slice);
		var groups = {};
		if (rangeChanged) { ['base', 'outcomes', 'servers', 'traffic', 'ops', 'apps', 'calls'].forEach(function (g) { groups[g] = 1; }); }
		if (prev.server !== next.server) { ['traffic', 'ops', 'outcomes', 'apps', 'calls'].forEach(function (g) { groups[g] = 1; }); }
		if (prev.site !== next.site) { ['ops', 'outcomes', 'apps', 'calls'].forEach(function (g) { groups[g] = 1; }); }
		if (sliceChanged || prev.bus !== next.bus) groups.ops = 1;
		if (prev.outcome !== next.outcome) { groups.apps = 1; groups.calls = 1; }
		if (prev.event !== next.event) { ['outcomes', 'apps', 'calls'].forEach(function (g) { groups[g] = 1; }); }
		if (prev.app !== next.app || prev.cause !== next.cause || prev.peer !== next.peer || prev.number !== next.number || prev.length !== next.length) groups.calls = 1;
		if (rangeChanged) { buildRange(); labelRanges(); relinkAll(); scheduleAnalytics(); callShown = null; }
		if (prev.server !== next.server) serverPicked(next.server);
		// a bus subscription is shown under Issues, wherever the choice came from
		if (next.bus && next.bus !== prev.bus && P.ops && P.ops.current !== 'issues') P.ops.select('issues');
		Object.keys(groups).forEach(function (g) { D[g] = undefined; loadGroup(g); });
		drawAll();
	}

	/* "Thu 10/8" in the viewer's zone. */
	function dayText(ms) {
		return new Date(ms).toLocaleDateString([], { timeZone: R.zone(), weekday: 'short', month: 'numeric', day: 'numeric' }).replace(',', '');
	}
	/* One clock everywhere on the board: "3:56 AM" in the viewer's zone. */
	function clockText(ms) { return R.time(ms, { hour: 'numeric', minute: '2-digit' }); }
	/* A report's "2026-11-18 09:16:06", already in the viewer's zone, as
	   "11/18 9:16 AM": the range already says the year. */
	function stampText(v) {
		// a day bucket ("2026-11-29", a month's Watched) reads as the charts do: "Sun 11/29"
		if (typeof v === 'string' && /^\d{4}-\d\d-\d\d$/.test(v)) return when(v);
		var m = typeof v === 'string' && /^(\d{4})-(\d\d)-(\d\d) (\d\d):(\d\d)/.exec(v);
		if (!m) return v;
		var d = new Date(Date.UTC(+m[1], +m[2] - 1, +m[3], +m[4], +m[5]));
		return d.toLocaleDateString([], { timeZone: 'UTC', month: 'numeric', day: 'numeric' }) + ' '
			+ d.toLocaleTimeString([], { timeZone: 'UTC', hour: 'numeric', minute: '2-digit' });
	}
	/* "Thu 10/8 14:00–14:15", or across days "Thu 10/8 14:00 – Fri 10/9 09:00". */
	function spanText(from, until) {
		var end = until + 1;
		if (dayText(from) === dayText(until)) return dayText(from) + ' ' + clockText(from) + '–' + clockText(end);
		return dayText(from) + ' ' + clockText(from) + ' – ' + dayText(until) + ' ' + clockText(end);
	}

	/* The range as a phrase on a tile or panel. One day is a rolling 24 hours;
	   longer ranges are whole days, today's included (AnalyticsReports.since). */
	function rangePhrase() {
		if (state.range === 'live') return 'last hour';
		if (state.range === 'custom') return spanText(state.from, state.until - 1);
		return state.range === '1' ? 'last 24 hours' : 'last ' + state.range + ' days';
	}

	/* The server chosen in Servers, or else the servers of the site chosen on
	   the map, for the reports that follow it. */
	function serverQuery() {
		var s = chosenServers();
		return s ? '&server=' + encodeURIComponent(s.join(',')) : '';
	}

	/* The servers a choice stands for: the server, or the chosen site's. */
	function chosenServers() {
		if (state.server) return [state.server];
		if (!state.site || !lastNetwork) return null;
		var names = state.site.split(' + '), out = [];
		(lastNetwork.sites || []).forEach(function (s) {
			if (names.indexOf(s.name) >= 0) (s.servers || []).forEach(function (n) { if (out.indexOf(n) < 0) out.push(n); });
		});
		return out.length ? out : null;
	}

	function rangeQuery() {
		if (state.range === 'custom') return '&from=' + state.from + '&until=' + state.until;
		return '&days=' + (state.range === 'live' ? 0 : state.range);
	}

	/* The time an Operations row covers: from when it was raised to when it
	   cleared, or now if it is still open. */
	function eventWindow(e) {
		var from = new Date(e.windowFrom || e.time).getTime();
		var until = e.until ? new Date(e.until).getTime() : Date.now();
		return isNaN(from) ? null : { from: from, until: Math.max(until, from + 1000) };
	}

	/* The range, or the window of the Operations row chosen: the panels after
	   Operations then show the calls it touched. */
	function windowQuery() {
		var w = state.event && eventWindow(state.event);
		return w ? '&from=' + w.from + '&until=' + w.until : rangeQuery();
	}

	/* The range narrowed to the time chosen on a Traffic chart, for Operations. */
	function sliceQuery() {
		var s = state.slice;
		if (!s) return rangeQuery();
		if (s.dow) return rangeQuery() + '&dow=' + s.dow + '&hod=' + s.hod;
		return '&from=' + s.from + '&until=' + s.until;
	}

	function sliceLabel() {
		var s = state.slice;
		if (!s) return '';
		if (s.dow) return 'every ' + WEEKDAYS[s.dow - 1] + ' ' + (s.hod < 10 ? '0' : '') + s.hod + ':00';
		return spanText(s.from, s.until);
	}

	/* The time a chart bucket spans: "2026-10-08" is a day, "2026-10-08 14:15"
	   starts a minute, a quarter-hour or an hour, as the report's first column
	   (`grain`) says. Read in the viewer's zone, as the server cut it. */
	function sliceOf(bucket, grain) {
		var m = /^(\d{4})-(\d{2})-(\d{2})(?: (\d{2}):(\d{2}))?$/.exec(bucket);
		if (!m) return null;
		var from = R.zonedMs(+m[1], +m[2], +m[3], +(m[4] || 0), +(m[5] || 0));
		var until = grain === 'day' ? R.zonedMs(+m[1], +m[2], +m[3] + 1, 0, 0) - 1
			: from + ({ minute: 1, quarter: 15, hour: 60 }[grain] || 60) * 60000 - 1;
		return { from: from, until: until };
	}

	/* A Traffic chart's buckets as choices: clicking one narrows Operations
	   to it, clicking it again lets it go. */
	function bucketPick(res) {
		var grain = res.columns[0];
		var picked = null;
		if (state.slice && state.slice.from) {
			res.rows.forEach(function (r) { var s = sliceOf(r[0], grain); if (s && s.from === state.slice.from) picked = r[0]; });
		}
		return {
			pick: function (bucket) {
				var s = sliceOf(bucket, grain);
				choose({ slice: picked === bucket || !s ? null : s });
			},
			picked: picked,
			pickLabel: when
		};
	}

	function mergeOpts(a, b) { Object.keys(b).forEach(function (k) { a[k] = b[k]; }); return a; }

	/* ── headline numbers ──────────────────────────────────────────────── */

	/* Each tile: a label, the number, and a line in words. The word carries any
	   state ("all running", "2 down"), never the colour alone. */
	var KPI = [
		{ id: 'nodes', label: 'Servers running', platform: true },
		{ id: 'now', label: 'Calls now' },
		{ id: 'calls', label: 'Calls', ranged: true },
		{ id: 'answered', label: 'Answered', ranged: true },
		{ id: 'duration', label: 'Median call', ranged: true },
		{ id: 'flagged', label: 'Calls flagged', ranged: true },
		{ id: 'queued', label: 'Queued now', platform: true }
	];
	var kpiEls = {};

	function buildKpis() {
		var host = document.getElementById('kpis');
		KPI.forEach(function (k) {
			var t = el('div', 'kpi');
			var l = el('div', 'kpi__l', k.label);
			if (k.ranged) { var r = el('span', 'kpi__range'); l.appendChild(r); k.rangeEl = r; }
			var v = el('div', 'kpi__v', '…');
			var s = el('div', 'kpi__s', '');
			t.appendChild(l); t.appendChild(v); t.appendChild(s);
			host.appendChild(t);
			kpiEls[k.id] = { tile: t, v: v, s: s, k: k };
		});
		host.style.setProperty('--kpis', KPI.length);
		labelRanges();
	}

	function labelRanges() {
		var word = rangePhrase();
		KPI.forEach(function (k) { if (k.rangeEl) k.rangeEl.textContent = ' · ' + word; });
		Object.keys(P).forEach(function (k) { P[k].showRange(); });
	}

	/* A viewer without the platform grant gets no server tiles at all, rather
	   than tiles that say so: the strip closes up around the call numbers. */
	function hidePlatformKpis() {
		var shown = 0;
		KPI.forEach(function (k) {
			var hide = k.platform === true;
			kpiEls[k.id].tile.style.display = hide ? 'none' : '';
			if (!hide) shown++;
		});
		document.getElementById('kpis').style.setProperty('--kpis', shown);
	}

	var clock = C.clock;

	/* alert: the tile is outlined and its line says what is wrong. */
	function kpi(id, value, sub, alert) {
		var e = kpiEls[id];
		e.v.textContent = value == null ? 'n/a' : (typeof value === 'number' ? C.fmt(value) : value);
		e.s.textContent = sub || '';
		e.tile.classList.toggle('kpi--alert', !!alert);
	}

	/* ── causes ────────────────────────────────────────────────────────── */

	/* A cause in words, from its key (`fault|finding|method|status|who`, as the
	   calls.causes report builds it). The same sentences as Trace's verdicts
	   (admin/callflow traces.js, verdictText): keep the two alike. The finding
	   names are the framework's (CallLadder.Verdict). */
	function causeText(key) {
		var k = String(key).split('|'), finding = k[1], m = k[2] || 'request', st = k[3] ? k[3] + ' ' : '', who = k[4];
		/* "(none)" is the report's word for a value the recorder did not keep:
		   a downstream with no address is the far end, as Trace calls it. */
		who = who === '(none)' ? 'the far end (address not recorded)' : String(who).replace(/ on \(none\)$/, '');
		switch (finding) {
		case 'silent': return who + ' never answered the ' + m;
		case 'timeout': return who + ' never answered the ' + m + '; the container gave up (' + st.trim() + ')';
		case 'forgot': return who + ' no longer knew the call: ' + st + 'to the ' + m;
		case 'error': return who + ' failed: ' + st + 'to the ' + m;
		case 'credentials': return who + ' refused the credentials: ' + st + 'to the ' + m;
		case 'unanswered': return who + ' never answered a ' + m;
		case 'unrelayed': return who + ' never passed on a BYE';
		default: return 'dropped in ' + who + ', nothing else found';
		}
	}

	/* Whose fault, as Trace says it: an application's fault names the application. */
	var WHOSE = { downstream: 'DOWNSTREAM', dropped: 'DROPPED' };
	function whose(r) {
		return r[2] === 'application' ? String(r[6]).split(' on ')[0] : WHOSE[r[2]] || String(r[2]).toUpperCase();
	}

	/* Applications › Causes: the causes, most calls first; a click narrows Calls. */
	/* Calls refused before any application took them, from the servers'
	   minute samples: what the container refused (overload, its throttle),
	   what no App Router rule matched, what it routed past an undeployed
	   application, and routing loops. No call record exists for these, so
	   they are counted, not listed, and cannot narrow Calls. */
	function refusals() {
		var t = D.servers && D.servers['platform.servers'];
		if (!t || !t.rows || state.outcome || state.app) return [];
		var col = function (n) { return t.columns.indexOf(n); }, out = [];
		t.rows.forEach(function (r) {
			if (state.server && r[col('server')] !== state.server) return;
			/* Each says when it last happened: a week's count read as happening
			   now (rig 2026-11-30: 7,116 routed past the honeypot, the last on
			   11-25). Still happening at the last sample, it says so instead. */
			var latest = r[col('last sample')];
			var add = function (n, whose, text, lastCol) {
				if (!(n > 0)) return;
				var last = col(lastCol) >= 0 ? r[col(lastCol)] : null, now = !!last && last === latest;
				out.push({ n: n, whose: whose, server: r[col('server')], now: now,
					text: r[col('server')] + ' ' + text + (last ? (now ? ' · still now' : ' · last ' + stampText(last)) : '') });
			};
			add(r[col('refused')], 'CONTAINER', 'refused the requests: overloaded, or its throttle', 'last refused');
			add(r[col('no rule matched')], 'APP ROUTER', 'matched no rule: the default application took them', 'last no rule matched');
			// the applications not running there now are the ones it is routing past, while it still is
			var lastPast = r[col('last routed past undeployed')];
			var idle = lastPast && lastPast !== latest ? [] : ((lastApps && lastApps.apps) || []).filter(function (a) { return a.server === r[col('server')] && a.state !== 'ACTIVE'; })
				.map(function (a) { return a.app + ' ' + a.state; });
			add(r[col('routed past undeployed')], 'APP ROUTER', 'routed past an application that is not deployed'
				+ (idle.length ? ': not running there, ' + idle.join(', ') : ''), 'last routed past undeployed');
			add(r[col('routing loops')], 'APP ROUTER', 'found routing loops', 'last routing loop');
		});
		return out.sort(function (a, b) { return b.n - a.n; });
	}

	function drawCauses(body) {
		guard(D.apps && D.apps['calls.causes'], body, function (res) {
			var before = refusals();
			if (!res.rows.length && !before.length) return C.message(body, 'empty', 'No failed calls recorded.', 'Only applications built on the flight recorder record what went wrong on a call.');
			var list = el('div', 'causes');
			before.forEach(function (f) {
				var row = el('div', 'causes__row causes__row--before');
				row.appendChild(el('span', 'causes__n', C.fmt(f.n)));
				row.appendChild(el('span', 'causes__whose', f.whose));
				row.appendChild(el('span', 'causes__text', f.text));
				row.title = 'Refused before any application took the call, so there is no call to list: counted from the server\'s minute samples.';
				// no call to list, so the server it happened on: its traffic, issues and log
				var son = state.server === f.server;
				row.classList.add('causes__row--pick');
				row.title += '\nClick: ' + (son ? 'every server again' : 'Traffic and Operations for ' + f.server + ' only');
				row.addEventListener('click', function () { choose({ server: son ? null : f.server }); });
				list.appendChild(row);
			});
			res.rows.forEach(function (r) {
				var key = r[0], on = state.cause === key;
				var row = el('button', 'causes__row' + (on ? ' causes__row--on' : ''));
				row.type = 'button';
				row.appendChild(el('span', 'causes__n', C.fmt(r[1])));
				row.appendChild(el('span', 'causes__whose causes__whose--' + r[2], whose(r)));
				row.appendChild(el('span', 'causes__text', causeText(key)));
				row.title = C.fmt(r[1]) + (r[1] === 1 ? ' call' : ' calls') + ', ' + dayText(r[7]) + ' ' + clockText(r[7])
					+ (r[8] !== r[7] ? ' to ' + dayText(r[8]) + ' ' + clockText(r[8]) : '') + '\nClick: the Calls panel for these calls only';
				row.addEventListener('click', function () { choose({ cause: on ? null : key }); });
				list.appendChild(row);
			});
			body.appendChild(list);
		});
	}

	/* ── panels ────────────────────────────────────────────────────────── */

	/* views: [{ key, label, sub, live, narrow, first, draw(body) }]. The chosen
	   tab is remembered per panel; until one is, the view marked `first` shows,
	   else the leftmost. A panel built with ranged shows the top bar's range
	   in its head; a view whose `live` is true (or returns true) can only show
	   now, and says "live" instead. `narrows` names the choices made to the
	   left that this panel follows; each shows as a chip in its head, unless the
	   view says `narrow: false`. */
	function Panel(name, title, family, ranged, narrows) {
		this.name = name;
		this.host = document.querySelector('[data-panel="' + name + '"]');
		var head = el('div', 'panel__head');
		var t = family ? el('a', 'panel__title', title) : el('span', 'panel__title', title);
		if (family) { t.title = 'Open the full report'; this.link = t; this.family = family; }
		this.ranged = !!ranged;
		this.narrows = narrows || [];
		this.range = el('span', 'panel__range');
		this.chips = el('span', 'panel__chips');
		this.sub = el('span', 'panel__sub', '');
		this.tabs = el('div', 'tabs');
		// the worst of its tabs' states, beside the title (markTabs)
		this.titleMark = el('span', 'panel__mark');
		this.titleMark.hidden = true;
		head.appendChild(t); head.appendChild(this.titleMark); head.appendChild(this.range); head.appendChild(this.chips); head.appendChild(this.sub);
		head.appendChild(this.tabs);
		this.body = el('div', 'panel__body');
		this.host.appendChild(head); this.host.appendChild(this.body);
		this.views = [];
		this.current = store('tab.' + name);
		this.relink();
	}

	Panel.prototype.view = function () {
		var self = this;
		return this.views.filter(function (v) { return v.key === self.current; })[0];
	};

	Panel.prototype.setViews = function (views) {
		var self = this;
		this.views = views;
		if (!views.some(function (v) { return v.key === self.current && v.remember !== false; })) {
			this.current = (views.filter(function (v) { return v.first; })[0] || views[0]).key;
		}
		this.tabs.textContent = '';
		if (views.length > 1) {
			views.forEach(function (v) {
				var b = el('button', v.key === self.current ? 'on' : '');
				b.type = 'button';
				b.dataset.key = v.key;
				b.appendChild(el('span', 'tab__label', v.label));
				b.addEventListener('click', function () { self.select(v.key); });
				self.tabs.appendChild(b);
			});
		}
		this.markTabs();
	};

	/* A tab marks itself only when its view has a problem: a dot after its
	   name, trouble or down (the down dot is the larger), as Jeff asked
	   2026-11-28. Working, or nothing to judge (capacity never measured),
	   has no dot: no third state to decode ("why does grey exist?"). The
	   count, state and why are on hover. A view's `status()` returns
	   { state, count, why } or null. The worst one marks the panel's title
	   in words ("Bus 1 DOWN"). */
	Panel.prototype.markTabs = function () {
		var self = this, worst = null;
		var said = function (st) { return (st.count ? st.count + ' ' : '') + (st.state === 'down' ? 'DOWN' : 'TROUBLE'); };
		Array.prototype.forEach.call(this.tabs.children, function (b) {
			var v = self.views.filter(function (x) { return x.key === b.dataset.key; })[0];
			var old = b.querySelector('.tab__mark');
			if (old) old.remove();
			var st = v && v.status ? v.status() : null;
			b.title = v ? (v.tip || v.label) + (st && st.why ? '\n' + (st.state === 'warn' || st.state === 'down' ? said(st) : C.stateWord[st.state]) + ' · ' + st.why : '') : '';
			if (!st || (st.state !== 'warn' && st.state !== 'down')) return;
			b.appendChild(el('span', 'tab__mark tab__dot tab__dot--' + st.state)).setAttribute('aria-label', said(st));
			if (!worst || window.BladeNetwork.rank(st.state) > window.BladeNetwork.rank(worst.state)) worst = { state: st.state, label: v.label, why: st.why, said: said(st) };
		});
		if (!this.titleMark) return;
		this.titleMark.textContent = '';
		if (!worst) { this.titleMark.hidden = true; return; }
		this.titleMark.hidden = false;
		this.titleMark.textContent = worst.label + ' ' + worst.said;
		this.titleMark.title = worst.label + ': ' + C.stateWord[worst.state] + (worst.why ? ' · ' + worst.why : '');
	};

	/* Shows one of the panel's views, as its tab does, and remembers it. */
	Panel.prototype.select = function (key) {
		var view = this.views.filter(function (v) { return v.key === key; })[0];
		if (!view) return;
		this.current = key;
		// A view that shows only what was chosen elsewhere is not where the panel reopens.
		if (view.remember !== false) store('tab.' + this.name, key);
		Array.prototype.forEach.call(this.tabs.children, function (c) { c.classList.toggle('on', c.dataset.key === key); });
		this.draw();
		if (view.fetch) view.fetch();
	};

	Panel.prototype.draw = function () {
		var view = this.view();
		if (!view) return;
		this.markTabs();
		// A live refresh redraws the view from scratch: whatever the reader has
		// scrolled keeps its place, unless the tab changed. Every scrolled box
		// is noted by its class and its place among boxes of that class, since
		// a view may scroll a list, a detail (a bus's parked events), or both.
		var kept = this.drawn === view.key ? scrolledIn(this.body) : [];
		this.drawn = view.key;
		this.body.textContent = '';
		this.sub.textContent = typeof view.sub === 'function' ? view.sub() : (view.sub || '');
		this.sub.title = (view.tip ? view.tip + '. ' : '') + this.sub.textContent;
		this.showRange();
		this.showChips();
		try { view.draw(this.body); } catch (e) { C.message(this.body, 'error', String(e.message || e)); }
		this.sayNarrowed(view);
		var body = this.body;
		kept.forEach(function (k) {
			var box = body.getElementsByClassName(k.cls)[k.nth];
			if (box) box.scrollTop = k.top;
		});
	};

	/* The boxes scrolled in a panel's body: { cls, nth, top } each. */
	function scrolledIn(body) {
		var out = [];
		body.querySelectorAll('*').forEach(function (e) {
			if (!e.scrollTop || !e.classList.length) return;
			var cls = e.classList[0];
			out.push({ cls: cls, nth: Array.prototype.indexOf.call(body.getElementsByClassName(cls), e), top: e.scrollTop });
		});
		return out;
	}

	/* An empty view in a narrowed panel says what narrowed it, so "nothing"
	   is not read as "nothing at all". */
	Panel.prototype.sayNarrowed = function (view) {
		var empty = this.body.querySelector('.empty');
		if (!empty || !view || view.narrow === false || empty.querySelector('.empty__why') || /^Loading/.test(empty.textContent)) return;
		var by = this.narrows.map(function (k) { return CHIP[k](); }).filter(Boolean);
		if (by.length) empty.appendChild(el('span', 'empty__why', 'Narrowed to ' + by.join(' · ') + '. Let go of it (✕) to see everything.'));
	};

	Panel.prototype.showRange = function () {
		var view = this.view();
		var live = view && (typeof view.live === 'function' ? view.live() : view.live);
		this.range.className = 'panel__range' + (live ? ' panel__range--live' : '');
		this.range.textContent = live ? 'live' : (this.ranged ? rangePhrase() : '');
		this.range.title = live ? 'Read now: this view has no history' : 'The range chosen in the top bar';
		/* A chosen Operations row narrows the time to its own. */
		var windowText = !live && this.narrows.indexOf('event') >= 0 && (!view || view.narrow !== false) && eventWindowText();
		if (windowText) {
			this.range.textContent = windowText;
			this.range.title = 'The time of the ' + opsWord(state.event) + ' chosen in Operations';
		}
		this.range.hidden = !live && !this.ranged;
	};

	/* What the panel is narrowed to, each with a ✕ that lets it go. */
	var CHIP = {
		server: function () { return state.server; },
		site: function () { return !state.server && state.site ? 'site ' + state.site : null; },
		slice: function () { return state.slice && sliceLabel(); },
		outcome: function () { return state.outcome && state.outcome.charAt(0).toUpperCase() + state.outcome.slice(1) + ' calls'; },
		app: function () { return state.app; },
		cause: function () { return state.cause && causeText(state.cause); },
		peer: function () { return state.peer && state.peer + ' failed them'; },
		bus: function () { return state.bus && 'bus: ' + state.bus; },
		length: function () { return state.length && 'calls ' + state.length; },
		parked: function () { return state.parked && 'parked ' + shortType(state.parked.type); },
		change: function () { return state.change && 'changes ' + state.change.label; },
		// a number shows only its last four digits, as before: the chip is on screen for anyone behind the operator
		number: function () { return state.number && searchWords(state.number); },
		event: function () { return state.event && eventWindow(state.event) && opsWord(state.event); }
	};

	/* What a Calls search is, in a few words: a call's id, a number by its
	   last four digits, or the text. */
	function searchWords(s) {
		if (/^[0-9a-f]{8}$/i.test(s)) return 'X-Vorpal-ID ' + s.toUpperCase();
		if (/^\d{1,3}(\.\d{1,3}){3}(:\d+)?$/.test(s)) return 'address ' + s;
		if (/^[-+().\s0-9]+$/.test(s)) return 'number ending ' + s.replace(/[^0-9]/g, '').slice(-4);
		return '"' + (s.length > 24 ? s.slice(0, 23) + '…' : s) + '"';
	}

	/* The chosen Operations row's time, for the range pill of the panels that
	   follow it: the clock alone today, the day as well before today. */
	function eventWindowText() {
		var w = state.event && eventWindow(state.event);
		if (!w) return null;
		var today = dayText(Date.now());
		var t = function (ms) { var c = clockText(ms); return dayText(ms) === today ? c : dayText(ms) + ' ' + c; };
		return t(w.from) + (state.event.until ? ' to ' + t(w.until) : ' to now');
	}
	Panel.prototype.showChips = function () {
		var view = this.view();
		this.chips.textContent = '';
		if (view && view.narrow === false) return;
		var self = this;
		this.narrows.forEach(function (key) {
			var text = CHIP[key]();
			if (!text) return;
			var chip = el('span', 'chip');
			chip.title = text;
			chip.appendChild(el('span', 'chip__text', text));
			var x = el('button', 'chip__x', '✕');
			x.type = 'button';
			x.title = 'Show all again';
			x.setAttribute('aria-label', 'Stop narrowing to ' + text);
			x.addEventListener('click', function () {
				if (key === 'event') return pickEvent(null);
				var c = {}; c[key] = null; choose(c);
			});
			chip.appendChild(x);
			self.chips.appendChild(chip);
		});
	};

	/* The full report, over the board's range. */
	Panel.prototype.relink = function () {
		if (!this.link) return;
		var q = state.range === 'custom'
			? '&days=' + Math.max(1, Math.ceil((state.until - state.from) / 86400000)) + '&from=' + state.from + '&until=' + state.until
			: '&days=' + (state.range === 'live' ? 1 : state.range);
		this.link.href = 'report.html?r=' + this.family + q + scopeQuery();
	};

	function relinkAll() { Object.keys(P).forEach(function (k) { P[k].relink(); }); }

	/* A report result into a panel body, or its error. */
	function guard(result, body, fn) {
		if (!result) return C.message(body, 'empty', 'Loading…');
		if (result.error) return C.message(body, 'error', result.error);
		return fn(result);
	}

	/* A table cut to the rows that fit, with the count of the rest. Nothing on
	   the board scrolls: the full list is one click away in the report. */
	/* A value in a detail view that the board can narrow to (a server, an
	   application, a subscription): it reads as text, and a click chooses it. */
	function chooser(text, title, fn) {
		var b = el('button', 'pick-text', text);
		b.type = 'button';
		b.title = 'Click: ' + title;
		b.addEventListener('click', function (ev) { ev.stopPropagation(); fn(); });
		return b;
	}
	var pickServer = function (name) { return chooser(name, 'Traffic and Operations for ' + name + ' only', function () { choose({ server: name }); }); };
	var pickApp = function (name) { return chooser(name, 'Calls for ' + name + ' only', function () { choose({ app: name }); }); };
	var pickBus = function (name) { return chooser(name, name + '\'s copies on every server, in Operations', function () { P.ops.select('issues'); choose({ bus: name }); }); };

	/* ── Status: each tab's state, for its mark (Panel.markTabs) ─────────── */

	/* The worst of a list of { state, why } findings, with how many there are
	   at that state; null while there is nothing to judge yet. */
	function verdict(found, loaded) {
		if (!loaded) return null;
		var down = found.filter(function (f) { return f.state === 'down'; });
		var warn = found.filter(function (f) { return f.state === 'warn'; });
		var worst = down.length ? down : warn;
		if (!worst.length) return { state: 'up' };
		return { state: down.length ? 'down' : 'warn', count: worst.length, why: worst.map(function (f) { return f.why; }).join('\n') }; // one a line: eleven read as one run-on
	}

	/* Servers: one not RUNNING is down; stuck threads or a heap past the high
	   mark is trouble, read live; so is a restart in the range, from the
	   servers' samples (a server that restarted itself is worth a look even
	   once it runs again). */
	function serversStatus() {
		var found = [], flagged = {};
		(lastNodes || []).forEach(function (n) {
			// out of RUNNING on an admin's request is maintenance, not a fault
			if (byAdmin(n)) return;
			if (n.state !== 'RUNNING') found.push({ state: 'down', why: n.server + ' ' + String(n.state || 'not answering').toLowerCase() });
			else if (n.threadsStuck > 0) found.push({ state: 'warn', why: n.server + ': ' + n.threadsStuck + ' stuck threads' });
			else if (n.heapUsedPct >= HEAP_HIGH) found.push({ state: 'warn', why: n.server + ': heap ' + n.heapUsedPct + '%' });
			else return;
			flagged[n.server] = true;
		});
		var past = D.servers && D.servers['platform.servers'];
		if (past && past.rows) {
			var c = function (k) { return past.columns.indexOf(k); };
			past.rows.forEach(function (r) {
				// a restart someone chose is working; one Node Manager made after a failure is not
				var cr = crashesInRange(r[c('server')]);
				if (cr.n > 0 && !flagged[r[c('server')]]) found.push({ state: 'warn', why: r[c('server')] + ' failed and Node Manager restarted it ' + (cr.n === 1 ? 'once' : cr.n + ' times') + ' in the range' });
			});
		}
		return verdict(found, lastNodes && lastNodes.length);
	}

	/* JDBC: a pool not Running is down; callers waiting for a connection, a
	   leaked one, or a failure in the last quarter hour is trouble. */
	function jdbcStatus() {
		var found = [], now = Date.now();
		(lastNodes || []).forEach(function (n) {
			(n.jdbc || []).forEach(function (d) {
				var who = d.name + ' on ' + n.server;
				if (d.state && d.state !== 'Running') found.push({ state: 'down', why: who + ' ' + d.state });
				else if (d.waiting > 0) found.push({ state: 'warn', why: who + ': ' + d.waiting + ' waiting for a connection' });
				else if (d.leaked > 0) found.push({ state: 'warn', why: who + ': ' + d.leaked + ' leaked' });
				else if (d.failures > 0 && d.failuresAt && now - d.failuresAt < 15 * 60000) found.push({ state: 'warn', why: who + ': failed ' + clockText(d.failuresAt) });
			});
		});
		return verdict(found, lastNodes && lastNodes.length);
	}

	/* Bus: a subscription nothing consumes, the board unable to publish, or
	   analytics storing nothing is down; a backlog, a leftover holding events,
	   or anything parked is trouble (the map reads the subscriptions the same
	   way, net-model busMembers). */
	function busStatus() {
		var found = [];
		if (selfPublishing && selfPublishing.outcome !== 'PUBLISHING' && selfPublishing.outcome !== 'OFF') found.push({ state: 'down', why: 'the dashboard cannot publish' });
		if (!lastBus || lastBus.error) return lastBus && lastBus.error ? { state: 'down', count: 1, why: lastBus.error } : verdict(found, found.length);
		window.BladeNetwork.busMembers(lastBus.bus, Date.now(), clockText).forEach(function (m) {
			if (m.state === 'down' || m.state === 'warn') found.push({ state: m.state, why: m.label + ': ' + m.note });
		});
		var st = lastBus.stored;
		if (st && st.newest && Date.now() - st.newest > BUS_STALE_MS) found.push({ state: 'down', why: 'analytics stored nothing since ' + clockText(st.newest) });
		return verdict(found, true);
	}

	/* Network: each site the map marks down or in trouble. */
	function networkStatus() {
		if (!lastNetwork || !lastNetwork.sites || lastNetwork.error) return null;
		var found = [];
		window.BladeNetwork.model(lastNetwork, lastNodes, lastNetworkAt || Date.now()).sites.forEach(function (s) {
			if (s.state === 'down' || s.state === 'warn') found.push({ state: s.state, why: s.name + (s.summary ? ': ' + s.summary : '') });
		});
		return verdict(found, true);
	}

	/* Issues: every open one; a trunk down, an endpoint down, a service cut
	   off, a problem or a flap is down, a warning is trouble. Trunks: the
	   trunks among them. */
	function openIssues() {
		if (liveFeed()) return lastOps ? liveIssues() : null;
		return D.ops && D.ops['ops.issues'] ? pastIssues().filter(function (e) { return !e.until; }) : null;
	}
	function issueFinding(e) {
		var word = opsWord(e);
		return { state: OPS_BAD[word] ? 'down' : 'warn', why: word + ' · ' + (e.endpoint || e.gateway || e.remote || e.key || e.type) };
	}
	function issuesStatus() {
		var open = openIssues();
		return open && verdict(open.filter(function (e) { return !stoppedServer(e); }).map(issueFinding), true);
	}
	function trunksStatus() {
		var open = openIssues();
		return open && verdict(open.filter(function (e) { return e.type === 'org.vorpal.blade.trunk.failed' && !stoppedServer(e); }).map(issueFinding), true);
	}

	/* The server an issue is about, when an admin has shut it down: history,
	   not trouble (rig, 2026-11-29: engine0's endpoints and certificate,
	   raised in October and never cleared, read DOWN a month after engine0
	   was stopped). A certificate problem is raised by the AdminServer about
	   another server, which its subject names (cert:<server>:<address>). A
	   server that crashed is not an admin's choice, and its issues stay. */
	function stoppedServer(e) {
		var m = /^cert:([^:]+):/.exec(e.subject || subjectOf(e) || ''), name = m ? m[1] : e.node;
		var n = (lastNodes || []).filter(function (x) { return x.server === name; })[0];
		return n && n.state !== 'RUNNING' && byAdmin(n) ? name : null;
	}

	/* opsRows for the issues of running servers, then a line for the rest. */
	function issueRows(body, items, empty, when) {
		var past = items.filter(stoppedServer), now = items.filter(function (e) { return !stoppedServer(e); });
		opsRows(body, now, opsWord, past.length && !now.length ? 'No issues on a running server.' : empty, when);
		if (past.length) {
			var more = body.appendChild(el('div', 'panel__more', past.length + ' more: on a server an admin stopped'));
			more.title = past.map(function (e) { return stoppedServer(e) + ': ' + opsWord(e) + ' · ' + opsSummary(e); }).join('\n');
		}
	}

	/* Outcomes: calls that failed or dropped in the range are trouble. */
	function badOutcomes(res, oc, nc) {
		if (!res || !res.rows) return null;
		var o = res.columns.indexOf(oc), n = res.columns.indexOf(nc), found = [];
		res.rows.forEach(function (r) {
			var kind = String(r[o]).toLowerCase();
			if ((kind === 'failed' || kind === 'dropped') && r[n] > 0) found.push({ state: 'warn', why: r[n] + ' ' + kind });
		});
		return verdict(found, true);
	}
	function endedStatus() {
		var res = D.outcomes && D.outcomes['outcomes.ended'];
		return res && res.rows ? badOutcomes({ columns: ['o', 'n'], rows: res.rows }, 'o', 'n') : null;
	}
	function byAppStatus() {
		var res = D.outcomes && D.outcomes['outcomes.by-application'];
		if (!res || !res.rows) return null;
		var found = [];
		['failed', 'dropped'].forEach(function (k) {
			var c = res.columns.indexOf(k);
			if (c >= 0) res.rows.forEach(function (r) { if (r[c] > 0) found.push({ state: 'warn', why: r[0] + ': ' + r[c] + ' ' + k }); });
		});
		return verdict(found, true);
	}

	/* Applications: a cause the flight recorder found, or an event an
	   application never sends, is trouble. */
	function causesStatus() {
		var res = D.apps && D.apps['calls.causes'];
		if (!res || !res.rows) return null;
		// the row's words, not its key ("downstream|timeout|BYE|408|…")
		return verdict(res.rows.map(function (r) { return { state: 'warn', why: C.fmt(r[1]) + ' · ' + causeText(r[0]) }; }), true);
	}
	function gapsStatus() {
		var res = D.apps && D.apps['health.coverage'];
		if (!res || !res.rows) return null;
		var a = res.columns.indexOf('application'), g = res.columns.indexOf('gaps');
		return verdict(res.rows.filter(function (r) { return r[g] && r[g] !== 'none'; })
			.map(function (r) { return { state: 'warn', why: r[a] + ': ' + r[g] }; }), true);
	}

	/* Watched: an hour whose share of watched calls jumped to twice the usual
	   (highrisk.rate decides, on hours with enough calls to say). */
	function watchedStatus() {
		var res = D.calls && D.calls['highrisk.rate'];
		if (!res || !res.rows) return null;
		return verdict(res.rows.filter(function (r) { return r[6] === 'yes'; }).map(function (r) {
			return { state: 'warn', why: stampText(r[0]) + ': ' + r[4] + '% watched, usual ' + r[5] + '%' };
		}), true);
	}

	/* Headroom: a server whose busiest minute in the range reached 80% of what
	   it was measured to carry is trouble. */
	function headroomStatus() {
		var res = D.servers && D.servers['platform.headroom'];
		if (!CAPACITY.cps) return { state: 'none', why: 'capacity never measured, so nothing to compare against' };
		if (!res || !res.rows) return null;
		var found = [];
		res.rows.forEach(function (r) {
			var cps = r[2] != null ? r[2] / CAPACITY.cps * 100 : 0, held = r[4] != null && CAPACITY.sessions ? r[4] / CAPACITY.sessions * 100 : 0;
			if (cps >= 80 || held >= 80) found.push({ state: 'warn', why: r[1] + ' at ' + Math.round(Math.max(cps, held)) + '% of capacity' });
		});
		return verdict(found, true);
	}

	/* Apps: one not ACTIVE, or an expired certificate, is down; a framework
	   that differs from its server's usual, a configuration that differs from
	   the AdminServer's, a certificate expiring, or a restart recommended for
	   metaspace is trouble (the Apps view words each). */
	function appsStatus() {
		if (!lastApps || lastApps.error) return null;
		var found = [];
		(lastApps.servers || []).forEach(function (s) {
			var apps = (lastApps.apps || []).filter(function (a) { return a.server === s.server; }), count = {}, usual = null;
			// only builds that report their framework are compared: an older one cannot be judged
			apps.forEach(function (a) { if (!a.framework) return; var f = fwRelease(a.framework); count[f] = (count[f] || 0) + 1; });
			Object.keys(count).forEach(function (f) { if (!usual || count[f] > count[usual]) usual = f; });
			apps.forEach(function (a) {
				// stopped on purpose (intended so by an admin) is not a fault; its harm, calls routed past it, shows under Causes
				if (a.state !== 'ACTIVE' && a.intended && a.intended !== 'ACTIVE') return;
				if (a.state !== 'ACTIVE') found.push({ state: 'down', why: a.app + ' ' + a.state + ' on ' + s.server + (a.intended === 'ACTIVE' ? ', meant to be ACTIVE' : '') });
				else if (a.framework && fwRelease(a.framework) !== usual) found.push({ state: 'warn', why: a.app + ' on ' + s.server + ': another framework build' });
				else if (/^differs/.test(a.config || '')) found.push({ state: 'warn', why: a.app + ' on ' + s.server + ': configuration differs' });
			});
			if (s.restart) found.push({ state: 'warn', why: s.server + ': restart recommended (metaspace)' });
		});
		(lastApps.certificates || []).forEach(function (c) {
			if (c.daysLeft != null && c.daysLeft < 0) found.push({ state: 'down', why: c.server + ' ' + c.address + ': certificate expired' });
			else if (c.error || (c.daysLeft != null && c.daysLeft <= lastApps.certificateWarningDays)) found.push({ state: 'warn', why: c.server + ' ' + c.address + ': certificate ' + (c.error ? 'unreadable' : c.daysLeft + ' days left') });
		});
		return verdict(found, true);
	}

	/* A table row whose first cell is a server: a click narrows the board to
	   that server, as the Servers list does. */
	function serverPick(row) {
		var name = row[0], on = state.server === name;
		return { on: on, title: on ? 'every server again' : 'Traffic and Operations for ' + name + ' only',
			pick: function () { choose({ server: on ? null : name }); } };
	}

	/* A table row whose first cell is an application: a click narrows Calls
	   (and Applications' own lists) to it, as Applications › Calls does. */
	function appPick(row) {
		var name = row[0], on = state.app === name;
		return { on: on, title: on ? 'every application again' : 'Calls for ' + name + ' only',
			pick: function () { choose({ app: on ? null : name }); } };
	}

	function fitTable(body, result, opts) {
		opts = opts || {};
		C.table(body, result, { limit: 40, wrap: opts.wrap, rowOpen: opts.rowOpen, rowPick: opts.rowPick });
		var wrap = body.querySelector('.table-wrap');
		if (!wrap) return;
		var rows = wrap.querySelectorAll('tbody tr');
		// The body is the table's offset parent: anything above the table (a
		// link line) takes room too, and so does the "more" line under it.
		var room = body.clientHeight - wrap.offsetTop - (wrap.querySelector('thead') ? wrap.querySelector('thead').offsetHeight : 0) - 28;
		var used = 0, shown = 0;
		for (var i = 0; i < rows.length; i++) {
			used += rows[i].offsetHeight;
			if (used > room) { rows[i].style.display = 'none'; } else { shown++; }
		}
		var total = result.rows.length;
		if (shown < total) body.appendChild(el('div', 'panel__more', (total - shown) + ' ' + (opts.more || 'more in the full report')));
	}

	/* Only the named columns of a report, in that order. */
	function pick(result, keep) {
		var idx = keep.map(function (c) { return result.columns.indexOf(c); });
		return { columns: keep, rows: result.rows.map(function (r) { return idx.map(function (i) { return r[i]; }); }) };
	}

	/* ── servers ───────────────────────────────────────────────────────── */

	var lastNodes = [], lastOps = null;

	/* Out of RUNNING on an admin's request: a lifecycle task running now, or a
	   shutdown an admin ran that the server has not started since (CrashRestarts
	   keeps it after WebLogic forgets the task). Maintenance, not a fault. */
	function byAdmin(n) {
		if (n.state === 'RUNNING') return false;
		if (n.task) return true;
		var rec = crashLog && crashLog.servers && crashLog.servers[n.server];
		return !!(rec && rec.stopped) && String(n.state || '').toUpperCase() === 'SHUTDOWN';
	}

	function stateWord(n) {
		if (n.drained) return 'DRAINING';
		// out of RUNNING on an admin's request: said as the request, not the fault
		if (byAdmin(n)) return String(n.state || '').toUpperCase() + ' (ADMIN)';
		return String(n.state || 'UNKNOWN').toUpperCase();
	}

	function stateClass(n) {
		if (n.drained || byAdmin(n)) return 'state-draining';
		switch (stateWord(n)) {
			case 'RUNNING': return 'state-running';
			case 'SHUTDOWN': case 'FAILED': case 'FORCE_SHUTTING_DOWN': case 'REMOVED': return 'state-down';
			default: return 'state-starting';
		}
	}

	function num(v) { return (v == null || v < 0) ? 'n/a' : C.fmt(v); }

	/* Every domain's servers: this domain's from the runtime MBeans, every
	   other domain's from its latest minute sample (platform.latest), marked
	   with the sample's age. The Servers panel lists them all, so a domain can
	   be chosen there; the headline tile counts the domain in scope. */
	function allServers() {
		var out = [];
		lastNodes.forEach(function (n) { n.domain = localDomain; out.push(n); });
		rowsOf(D.servers && D.servers['platform.latest']).forEach(function (r) {
			var domain = r[0];
			if (domain === localDomain) return;
			out.push({ domain: domain, server: r[1], cluster: r[2], state: r[3], heapUsedPct: r[4], appSessions: r[5],
				sipSessions: r[6], threadsStuck: r[7], threadsHogging: r[8], sampled: r[9], cpuPct: r[10] });
		});
		return out;
	}

	function visibleServers() {
		return allServers().filter(function (n) { return !scope || n.domain === scope; });
	}

	function byDomainThenName(a, b) {
		return String(a.domain || '').localeCompare(String(b.domain || '')) || String(a.cluster || '').localeCompare(String(b.cluster || ''))
			|| String(a.server).localeCompare(String(b.server));
	}

	/* A domain's heading: choosing it scopes the whole board to it, headline
	   numbers included; choosing it again shows every domain. */
	function domainRow(list, domain, note) {
		var on = scope === domain;
		var head = el('button', 'srv__domain' + (on ? ' srv__domain--on' : ''));
		head.type = 'button';
		head.appendChild(el('span', 'srv__domain-name', (on ? '▸ ' : '') + (domain || 'unnamed domain')));
		if (note) head.appendChild(el('span', 'srv__domain-note', note));
		head.title = on ? 'Showing ' + domain + ' only. Click to show every domain.' : 'Show ' + domain + ' only, everywhere on the board';
		head.addEventListener('click', function () { scopeChanged(on ? '' : domain); });
		list.appendChild(head);
	}

	/* A server's name: choosing it narrows Traffic and Operations to it. A
	   server in another domain than the one in scope brings its domain in. */
	function serverName(row, n) {
		var on = state.server === n.server && (!scope || scope === n.domain);
		var name = el('button', 'srv__name' + (on ? ' srv__name--on' : ''), (on ? '▸ ' : '') + n.server);
		name.type = 'button';
		// a range's rows carry no cluster: the live reading does (a range read "standalone")
		var live = (lastNodes || []).filter(function (x) { return x.server === n.server; })[0];
		var cluster = n.cluster || (live && live.cluster);
		name.title = n.server + (cluster ? ' · ' + cluster : live ? ' · standalone' : '') + '\n' + (on ? 'Click: every server again' : 'Click: Traffic and Operations for ' + n.server + ' only');
		name.addEventListener('click', function () {
			if (on) return choose({ server: null });
			if (scope && scope !== n.domain) scopeChanged(n.domain);
			choose({ server: n.server });
		});
		var cellEl = el('span', 'srv__who');
		cellEl.appendChild(name);
		/* This domain's servers open their own log; another domain's are read
		   by that domain's Logs. */
		var log = n.domain === localDomain ? L.to('log', { server: n.server, at: Date.now() }) : null;
		if (log) {
			var go = el('a', 'srv__go', '↗');
			go.href = log.href; go.target = log.target;
			go.title = 'Open ' + n.server + "'s server log";
			cellEl.appendChild(go);
		}
		row.appendChild(cellEl);
		if (on) row.classList.add('srv__row--on');
	}

	/* One line per server: state word, name, heap bar with its number, sessions
	   and threads. Grouped by domain, then cluster, in name order; a domain read
	   from its samples says how old the sample is. */
	function drawServersNow(body) {
		var nodes = allServers();
		if (!nodes.length) return C.message(body, 'empty', 'Reading the runtime MBeans…');
		var list = el('div', 'srv srv--live');
		nodes.sort(byDomainThenName);
		var head = el('div', 'srv__row srv__row--head');
		srvHead(head, [['state'], ['server'], ['heap'], ['cpu'], ['sip', 'SIP sessions now'], ['threads', 'stuck, pending or hogging threads'],
			['backlog', 'SIP messages and timers waiting for a thread: the fuller of the two backlogs (transport or timer) as a share of what OCCAS holds before it answers every request 503']]);
		list.appendChild(head);
		var shownDomain;
		nodes.forEach(function (n) {
			if (n.domain !== shownDomain) {
				shownDomain = n.domain;
				var age = n.sampled ? Math.max(0, Math.round((Date.now() - n.sampled) / 1000)) : null;
				domainRow(list, n.domain, n.domain === localDomain ? 'this domain · live' : (age == null ? '' : 'sampled ' + age + ' s ago'));
			}
			var row = el('div', 'srv__row');
			var st = el('span', 'srv__state ' + stateClass(n)); st.appendChild(el('i')); st.appendChild(document.createTextNode(stateWord(n)));
			row.appendChild(st);
			serverName(row, n);
			if (n.up === false) {
				['', '', '', '', ''].forEach(function () { row.appendChild(el('span', 'srv__n', '')); });
				list.appendChild(row);
				return;
			}
			row.appendChild(heapCell(n.heapUsedPct, n.heapUsedPct != null ? n.heapUsedPct + '%' : 'n/a'));
			row.appendChild(el('span', 'srv__n', n.cpuPct == null ? 'n/a' : n.cpuPct + '%'));
			row.appendChild(el('span', 'srv__n', num(n.sipSessions)));
			var threads = n.sampled ? '' : num(n.threadsTotal);
			if (n.threadsStuck > 0) threads += (threads ? ' · ' : '') + n.threadsStuck + ' stuck';
			else if (n.threadsPending > 0) threads += ' · ' + n.threadsPending + ' pending';
			else if (n.threadsHogging > 0) threads += (threads ? ' · ' : '') + n.threadsHogging + ' hogging';
			if (!threads) threads = 'none';
			/* Stuck threads open the log at the container's stuck-thread warning
			   (BEA-000337). */
			var stuck = n.threadsStuck > 0 && n.domain === localDomain
				? L.to('log', { server: n.server, at: Date.now() - 15 * 60000, q: 'BEA-000337' }) : null;
			var th = el(stuck ? 'a' : 'span', 'srv__n' + (n.threadsStuck > 0 ? ' warn' : '') + (stuck ? ' srv__n--link' : ''), threads);
			if (stuck) { th.href = stuck.href; th.target = stuck.target; th.title = 'The stuck-thread warnings in ' + n.server + "'s server log"; }
			row.appendChild(th);
			row.appendChild(queueCell(n));
			list.appendChild(row);
		});
		body.appendChild(list);
	}

	/* The fuller SIP work queue's fill. At the options app's line the health
	   ping answers 503 Busy; at 100% OCCAS answers every request 503 itself,
	   before any application runs, which is why it is worth watching here. */
	/* Requests OCCAS refused itself since the previous read (MessagesRejected
	   rising): the queue was full a moment ago, even if it has drained since. */
	var lastRejected = {};
	function rejectedSince(n) {
		if (n.sipRejected == null) return 0;
		// Keyed by the reading, so a redraw of the same reading keeps its delta.
		var key = n.domain + '/' + n.server, seen = lastRejected[key];
		if (seen && seen.value === n.sipRejected) return seen.delta;
		var delta = !seen || n.sipRejected < seen.value ? 0 : n.sipRejected - seen.value;
		lastRejected[key] = { value: n.sipRejected, delta: delta };
		return delta;
	}

	function queueCell(n) {
		var f = window.BladeNetwork.queueFill(n);
		var refused = rejectedSince(n);
		var o = n.sipQueues && n.sipQueues.overload;
		var refusing = o && o.refusing;
		if (!f && !refused && !refusing) return el('span', 'srv__n', 'n/a');
		var full = refused > 0 || (f && f.pct >= 100), busy = f && f.busy && f.pct >= f.busy;
		var c = el('span', 'srv__n' + (full || busy || refusing ? ' warn' : ''),
			refused ? refused + ' refused' : refusing ? 'refusing' : f.pct + '%' + (full ? ' full' : busy ? ' busy' : ''));
		c.title = (f ? f.queue + ' backlog: ' + f.depth + ' waiting of ' + f.capacity + '. ' : '')
			+ (refused ? 'OCCAS refused ' + refused + ' request' + (refused === 1 ? '' : 's') + ' with 503 since the last read: a SIP backlog was full. '
				: full ? 'OCCAS is answering every request 503. '
				: refusing ? 'Over the overload line since ' + new Date(o.since).toLocaleTimeString() + ': '
					+ (o.protection === 'active' ? 'new calls get 503 Server busy, calls already up carry on. ' : 'nothing refuses yet (' + o.protection + '). ')
				: busy ? 'The health ping answers 503 Busy at ' + f.busy + '%. ' : '')
			+ overloadLine(o)
			+ (n.sipRejected != null ? n.sipRejected + ' refused since the server started.' : '');
		return c;
	}

	/* The overload settings and readings, for a hover: where it refuses and
	   resumes, whether the container acts on it, and the warning readings. */
	function overloadLine(o) {
		if (!o) return '';
		var bits = [];
		if (o.latencyMillis != null) bits.push('SIP messages taking ' + o.latencyMillis + ' ms (90th percentile)');
		if (o.refuseMillis) bits.push('refuses new calls at ' + o.refuseMillis + ' ms, resumes below ' + Math.floor(o.refuseMillis / 2) + ' ms (protection ' + o.protection + ')');
		else bits.push('overload refusing off');
		if (o.gcPercent != null) bits.push('GC ' + o.gcPercent + '% of the time');
		if (o.heapAfterGcPercent != null) bits.push('old gen ' + o.heapAfterGcPercent + '% after GC');
		if (o.lockFailuresPerMinute != null) bits.push(o.lockFailuresPerMinute + ' lock failures a minute');
		return 'Overload: ' + bits.join(', ') + '. ' + (o.warnings && o.warnings.length ? 'Warning: ' + o.warnings.join('; ') + '. ' : '');
	}

	/* The servers table's head: one short word a column, the long meaning on
	   hover, the number columns aligned with their numbers. */
	function srvHead(head, cols) {
		cols.forEach(function (c, i) {
			var h = el('span', i >= 3 ? 'srv__n' : '', c[0]);
			if (c[1]) h.title = c[1];
			head.appendChild(h);
		});
	}

	function heapCell(pct, text) {
		var heap = el('span', 'srv__heap' + (pct >= HEAP_HIGH ? ' hot' : ''));
		if (pct != null) {
			var bar = el('span', 'srv__bar'); var fill = el('span', 'srv__fill'); fill.style.width = Math.min(100, pct) + '%';
			bar.appendChild(fill); heap.appendChild(bar);
			heap.appendChild(el('b', '', text + (pct >= HEAP_HIGH ? ' high' : '')));
		} else heap.appendChild(el('b', '', 'n/a'));
		return heap;
	}

	/* Each server over the range, from its minute samples (platform.servers):
	   how it stood at its last sample, the highest heap and CPU, how often it
	   restarted, and the most threads stuck at once. */
	function drawServersPast(body) {
		guard(D.servers && D.servers['platform.servers'], body, function (res) {
			var col = function (n) { return res.columns.indexOf(n); };
			var rows = res.rows.map(function (r) {
				return { domain: r[col('domain')], server: r[col('server')], state: r[col('state')], heap: r[col('peak heap %')],
					cpu: r[col('peak cpu %')], restarts: r[col('restarts')], stuck: r[col('most stuck threads')],
					refused: r[col('refused')], sampled: r[col('last sample')] };
			});
			if (!rows.length) return C.message(body, 'empty', 'No server samples in this range.');
			rows.sort(byDomainThenName);
			var list = el('div', 'srv srv--range');
			var head = el('div', 'srv__row srv__row--head');
			srvHead(head, [['state', 'the last state in the range'], ['server'], ['heap', 'the highest heap reading in the range'],
				['cpu', 'the busiest minute in the range'], ['restarts'], ['stuck', 'the most threads stuck at once']]);
			list.appendChild(head);
			var shownDomain;
			/* A range that ends now: this domain's servers show the state they
			   are in now, read live. Their last sample says how they stood when
			   they last reported, which for a server shut down is the minute it
			   was going down ("FORCE_SHUTTING_DOWN"), never that it is down. */
			var endsNow = rangeEnd() >= Date.now() - 120000;
			rows.forEach(function (n) {
				if (n.domain !== shownDomain) { shownDomain = n.domain; domainRow(list, n.domain, n.domain === localDomain ? 'this domain' : ''); }
				var row = el('div', 'srv__row');
				var shown = n, why = n.sampled ? 'Last sample in the range, ' + stampText(n.sampled) + ': ' + stateWord(n) + '.' : '';
				var live = endsNow && n.domain === localDomain && lastNodes.filter(function (x) { return x.server === n.server; })[0];
				if (endsNow && localDomain && n.domain === localDomain && !live) {
					/* Sampled in the range, gone from the domain now (a dynamic
					   cluster shrunk, a server deleted): its last sample is not
					   how it stands. */
					shown = { server: n.server, state: 'REMOVED' };
					why = 'No longer in this domain. ' + why;
				} else if (live && stateWord(live) !== stateWord(n)) {
					shown = live;
					why = (stateWord(live) === 'SHUTDOWN' ? 'shut down' : stateWord(live).toLowerCase().replace(/_/g, ' ')) + ' now. ' + why;
				}
				var st = el('span', 'srv__state ' + stateClass(shown)); st.appendChild(el('i')); st.appendChild(document.createTextNode(stateWord(shown)));
				if (why) st.title = why.charAt(0).toUpperCase() + why.slice(1);
				row.appendChild(st);
				serverName(row, n);
				row.appendChild(heapCell(n.heap == null ? null : Math.round(n.heap), n.heap == null ? 'n/a' : Math.round(n.heap) + '%'));
				row.appendChild(el('span', 'srv__n', n.cpu == null ? 'n/a' : Math.round(n.cpu) + '%'));
				/* Restarts said with their cause: a crash (Node Manager restarted it
				   after a failure) is marked; one somebody chose is plain; before the
				   dashboard watched, the cause is not on record. */
				var cr = crashesInRange(n.server), rs = el('span', 'srv__n' + (cr.n > 0 ? ' warn' : ''),
					!n.restarts ? 'none' : cr.n ? n.restarts + '× · ' + cr.n + ' crash' + (cr.n > 1 ? 'es' : '') : n.restarts + '×');
				rs.title = !n.restarts ? 'No restart in the range.' : cr.n ? cr.n + ' of them Node Manager made after the server failed.'
					: cr.known ? 'Each one somebody chose: Node Manager made none of them after a failure.' : 'Before the dashboard began watching (' + (crashLog ? dayText(crashLog.since) : 'not yet') + '), so their cause is not on record.';
				row.appendChild(rs);
				row.appendChild(el('span', 'srv__n' + (n.stuck > 0 ? ' warn' : ''), n.stuck > 0 ? n.stuck + ' stuck' : 'none'));
				list.appendChild(row);
			});
			body.appendChild(list);
		});
	}

	function drawServers(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'Servers are not in your grant.');
		if (isLive()) drawServersNow(body); else drawServersPast(body);
	}

	/* A view that only this domain's runtime can answer. */
	function localOnly(body, what) {
		if (!RIGHTS.platform) {
			C.message(body, 'empty', what + ' are not in your grant.');
			return true;
		}
		if (!remoteScope()) return false;
		C.message(body, 'empty', what + ' come from this domain, ' + localDomain + ', read live. Choose it, or every domain, to see them.');
		return true;
	}

	function drawJdbc(body) {
		if (localOnly(body, 'Connection pools')) return;
		var rows = [];
		var fine = 0, now = Date.now();
		lastNodes.forEach(function (n) {
			if (state.server && n.server !== state.server) return;
			/* Five columns fit the panel: a pool's state shows only when it is
			   not running, and its use reads as "2 of 9". Only a pool that needs
			   a look is listed (jdbcStatus's rules); the rest are counted. */
			(n.jdbc || []).forEach(function (d) {
				var st = String(d.state || '');
				var trouble = (st && st !== 'Running') || d.waiting > 0 || d.leaked > 0 || (d.failures > 0 && d.failuresAt && now - d.failuresAt < 15 * 60000);
				if (!trouble && !statusShowAll) { fine++; return; }
				rows.push([n.server, d.name + (st && st !== 'Running' ? ' · ' + st.toUpperCase() : ''),
					(d.active == null ? 'n/a' : d.active) + ' of ' + (d.capacity == null ? 'n/a' : d.capacity), d.waiting,
					d.failures ? d.failures + (d.failuresAt ? ', last ' + R.time(d.failuresAt) : '') : 'none']);
			});
		});
		if (!rows.length && !fine) return C.message(body, 'empty', 'No JDBC pools reported.');
		var wrap = el('div');
		showAllLine(wrap, fine ? (rows.length ? C.fmt(fine) + ' other pool' + (fine === 1 ? ' is' : 's are') + ' running with nothing waiting.'
			: 'All ' + C.fmt(fine) + ' pools are running with nothing waiting.') : '');
		body.appendChild(wrap);
		if (!rows.length) return;
		var tbox = el('div', 'panel__fill');
		body.appendChild(tbox);
		fitTable(tbox, { columns: ['server', 'pool', 'in use', 'waiting', 'failed'], rows: rows }, { rowPick: serverPick });
	}

	/* ── the bus: can the board be trusted? ──────────────────────────────── */

	/* /bus and the health.stored report, read on the live cycle while the tab
	   shows. Everything the board draws from the database is at most as fresh
	   as the newest stored event; a subscription with events waiting, or one
	   with no consumer, is the board falling behind; a parked event was lost
	   to every report. */
	var lastBus = null;
	var BUS_STALE_MS = 5 * 60000;

	function loadBus() {
		if (!RIGHTS.platform || remoteScope()) return Promise.resolve();
		return Promise.all([getJson('bus'),
			getJson('data?r=health.stored&days=1&fresh=1&tz=' + encodeURIComponent(R.zone())).catch(function () { return null; }),
			getJson('data?r=health.publishing&days=0&tz=' + encodeURIComponent(R.zone())).catch(function () { return null; }),
			getJson('data?r=health.database&days=1&tz=' + encodeURIComponent(R.zone())).catch(function () { return null; })
		]).then(function (a) {
			lastBus = a[0];
			lastBus.database = a[3] && a[3]['health.database'];
			lastBus.publishing = a[2] && a[2]['health.publishing'];
			var st = a[1] && a[1]['health.stored'];
			lastBus.stored = st && st.rows && st.rows[0] ? { newest: st.rows[0][0], events: st.rows[0][1] } : null;
			drawParked();
		});
	}

	/* Wherever the parked events show: Status › Bus, and Outcomes while it
	   holds the problem they raised. */
	function drawParked() {
		if (P.cluster.current === 'bus') P.cluster.draw();
		// Problem shows them for a chosen row and for a chosen server's issues alike.
		if (P.outcomes.current === 'problem') P.outcomes.draw();
		// the live parked issue takes its time from the oldest parked event
		if (liveFeed() && P.ops.current === 'issues') P.ops.draw();
	}

	function ago(ms) {
		var s = Math.max(0, Math.round((Date.now() - ms) / 1000));
		return s < 90 ? s + ' s ago' : s < 5400 ? Math.round(s / 60) + ' min ago' : Math.round(s / 3600) + ' h ago';
	}

	/* The busiest sender's mean send time, as " · 1.8 ms each". */
	function usualSaid(rows) {
		var col = lastBus.publishing.columns, pi = col.indexOf('events published'), mi = col.indexOf('mean send ms');
		var top = rows.slice().sort(function (a, b) { return (b[pi] || 0) - (a[pi] || 0); })[0];
		return top ? ' · ' + top[mi] + ' ms each' : '';
	}

	function busDelete(which) {
		return fetch('bus?delete=' + encodeURIComponent(which), { method: 'POST', credentials: 'same-origin',
			headers: { 'X-Blade-Board': '1' } }).then(function (r) { return r.json(); }).then(function (j) {
			if (j.error) setStatus('error', j.error);
			return loadBus();
		});
	}

	/* Deletes on the first click: a parked event is already a failure. */
	function deleteButton(which, label) {
		var b = el('button', 'bus__del', label);
		b.type = 'button';
		b.addEventListener('click', function () { b.disabled = true; busDelete(which); });
		return b;
	}

	function drawBus(body) {
		if (localOnly(body, 'The event bus')) return;
		if (!lastBus) { C.message(body, 'empty', 'Loading…'); loadBus().catch(function () {}); return; }
		if (lastBus.error) return C.message(body, 'error', lastBus.error);
		var box = el('div', 'bus');
		var subs = (lastBus.bus && lastBus.bus.subscriptions) || [];
		/* Stored recently is not current when one server's copy of the analytics
		   subscription is stuck: the other servers' events keep arriving while
		   that server's calls are stored nowhere. */
		var stuckDb = subs.filter(function (s) { return s.name === 'analytics-db' && window.BladeNetwork.stalled(s); });
		var st = lastBus.stored, stale = !st || !st.newest || Date.now() - st.newest > BUS_STALE_MS || stuckDb.length > 0;
		/* One row per check: a state word, a short figure, the why on hover.
		   A healthy board reads in a glance; trouble lists itself below. */
		var checks = [];
		checks.push({ name: 'Stored', bad: stale,
			state: !st ? 'unreadable' : stuckDb.length ? 'STUCK' : stale ? 'BEHIND' : 'current',
			detail: !st ? 'database not read' : stuckDb.length ? 'nothing from ' + stuckDb.map(function (s) { return s.server; }).join(', ')
				+ ' since ' + clockText(Math.min.apply(null, stuckDb.map(function (s) { return s.lastReceived; })))
				: !st.newest ? 'nothing today' : 'newest ' + ago(st.newest),
			title: stuckDb.length ? 'Analytics\' consumer on ' + stuckDb.map(function (s) { return s.server; }).join(', ') + ' is attached yet takes nothing; '
				+ C.fmt(stuckDb.reduce(function (n, s) { return n + s.waiting; }, 0)) + ' events wait. Calls on that server are missing from every report; its analytics log says why.'
				: 'Every panel read from the database is at most this old. Behind: nothing stored for ' + (BUS_STALE_MS / 60000)
				+ ' minutes, while every server samples itself each minute.' + (st && st.events != null ? ' ' + C.fmt(st.events) + ' stored today.' : '') });
		var t = el('table', 'bus__table'), head = el('tr');
		['subscription', 'server', 'consumer', 'waiting'].forEach(function (h, i) { head.appendChild(el('th', i === 3 ? 'num' : '', h)); });
		t.appendChild(el('thead')).appendChild(head);
		var tb = t.appendChild(el('tbody'));
		var leftEmpty = 0, consuming = 0;
		subs.forEach(function (s) {
			// in trouble: nothing consumes it, or events wait on it; an empty leftover is only counted
			var trouble = (!s.active && !s.leftover) || s.waiting > 0;
			if (!trouble && !statusShowAll) { if (s.leftover) leftEmpty++; else consuming++; return; }
			var tr = tb.appendChild(el('tr', trouble ? 'bus__row--bad' : ''));
			tr.appendChild(el('td', '', s.name));
			tr.appendChild(el('td', '', s.server));
			var stuck = window.BladeNetwork.stalled(s);
			tr.appendChild(el('td', '', stuck ? 'STUCK since ' + clockText(s.lastReceived) : s.active ? 'attached' : 'NONE'));
			tr.appendChild(el('td', 'num', C.fmt(s.waiting)));
			tr.title = !s.active ? (s.leftover ? 'A leftover copy no application owns: the JMS server restored it when it started.' : 'No application is consuming this subscription: its events pile up on the broker.')
				: stuck ? 'A consumer is attached yet has taken nothing since ' + clockText(s.lastReceived) + ' while events wait: it is stuck, not slow.'
				: s.waiting > 0 ? 'Events waiting for this subscriber: it is falling behind.' : 'Keeping up.';
			var bon = state.bus === s.name;
			C.pickRow(tr, bon, bon ? 'every issue in Operations again' : s.name + '\'s copies on every server, in Operations',
				function () { if (!bon) P.ops.select('issues'); choose({ bus: bon ? null : s.name }); });
		});
		var waiting = subs.reduce(function (n, s) { return n + (s.waiting || 0); }, 0), troubled = tb.children.length && !statusShowAll;
		checks.push({ name: 'Subscriptions', bad: !!troubled, state: troubled ? tb.children.length + ' in trouble' : subs.length + ' consuming',
			detail: C.fmt(waiting) + ' waiting', title: 'Each subscriber\'s copy on each server. Trouble: no consumer, or events waiting.' });
		if (leftEmpty) checks.push({ name: 'Leftovers', bad: false, state: leftEmpty + ' empty', detail: 'nothing lost',
			title: 'Restored by a JMS server at its start beside the one its application made again. Each collects what it takes until it is deleted.' });

		/* Publishing over the last hour: what every application handed the bus,
		   what the bus refused, and how long a send held the thread. Only the
		   applications with a refusal or a slow send are listed. */
		var pub = lastBus.publishing;
		if (pub && pub.rows) {
			var pc = function (n) { return pub.columns.indexOf(n); };
			var total = 0, refused = 0, slow = [], steady = [];
			pub.rows.forEach(function (r) {
				total += r[pc('events published')] || 0;
				refused += r[pc('publishes failed')] || 0;
				/* Slow only over enough sends to be a measure: an application's
				   first sends after a start open its connection to the bus, so a
				   mean over a handful of them read 1–2 ms for 28 applications at
				   once after a redeploy. A refusal always counts. */
				/* Slow against the application's own week, not a fixed line: a
				   send waits for the JMS store to write the event, about 2 ms on
				   the rig (2026-11-28), and a fixed 1 ms called every call slow.
				   With no week on record, 1 ms is still the line. */
				var ms = r[pc('mean send ms')] || 0, usual = r[pc('usual send ms')];
				if ((r[pc('publishes failed')] || 0) > 0 || ((r[pc('events published')] || 0) >= 20 && ms >= Math.max(1, usual ? 2 * usual : 0))) slow.push(r);
				if ((r[pc('events published')] || 0) > 0 && r[pc('mean send ms')] != null) steady.push(r);
			});
			checks.push({ name: 'Publishing', bad: !!(refused || slow.length),
				state: refused ? C.fmt(refused) + ' REFUSED' : slow.length ? slow.length + ' SLOW' : 'keeps up',
				detail: C.fmt(total) + ' this hour' + usualSaid(steady),
				title: 'A send holds the publishing thread, for a call event the SIP container\'s, until the JMS store has written the event.'
					+ ' Slow: twice the application\'s usual time (its last 7 days; 1 ms with no week on record), over 20 sends or more.'
					+ ' Just after a start the first sends read slow; slow sends that last are the broker falling behind. A refused event is lost.' });
			if (slow.length) {
				var st2 = el('table', 'bus__table'), sh = el('tr');
				['application', 'published', 'refused', 'mean send', 'usual'].forEach(function (h, i) { sh.appendChild(el('th', i ? 'num' : '', h)); });
				st2.appendChild(el('thead')).appendChild(sh);
				var sb = st2.appendChild(el('tbody'));
				slow.forEach(function (r) {
					var tr = sb.appendChild(el('tr', 'bus__row--bad'));
					tr.appendChild(el('td', '', r[pc('application')]));
					tr.appendChild(el('td', 'num', C.fmt(r[pc('events published')])));
					tr.appendChild(el('td', 'num', C.fmt(r[pc('publishes failed')])));
					var ms = r[pc('mean send ms')];
					tr.appendChild(el('td', 'num', ms == null ? 'n/a' : ms + ' ms'));
					var us = r[pc('usual send ms')];
					tr.appendChild(el('td', 'num', us == null ? 'n/a' : us + ' ms'));
					var app = r[pc('application')], aon = state.app === app;
					C.pickRow(tr, aon, aon ? 'every application again' : 'Calls for ' + app + ' only', function () { choose({ app: aon ? null : app }); });
				});
				box.appendChild(st2);
			}
		}

		/* The database itself: how much it holds, how fast it grows, how far
		   back it reaches. Nothing deletes old rows yet (TODO 14). */
		var db = lastBus.database;
		// how the database grows is to read, not to fix: listed under "show all"
		if (db && db.rows && db.rows.length && statusShowAll) {
			var all = db.rows[0];
			var dl = el('p', 'bus__line');
			dl.appendChild(el('span', 'bus__word', 'DATABASE'));
			var gb = all[4] != null ? (all[4] / 1073741824).toFixed(1) + ' GB, ' : '';
			var days = all[3] ? Math.round((Date.now() - all[3]) / 86400000) : null;
			dl.appendChild(document.createTextNode(gb + C.fmt(all[1]) + ' events, about ' + C.fmt(Math.round(all[2])) + ' more a day'
				+ (days != null ? '; the oldest from ' + dayText(all[3]) + ', ' + days + ' days back' : '') + '.'));
			dl.title = 'Every report reads these rows. The kinds that grow fastest are listed; old rows are not deleted yet, so the database grows until retention is set (TODO 14).';
			box.appendChild(dl);
			var dt = el('table', 'bus__table'), dh = el('tr');
			['event', 'rows', 'a day'].forEach(function (h, i) { dh.appendChild(el('th', i ? 'num' : '', h)); });
			dt.appendChild(el('thead')).appendChild(dh);
			var dbody = dt.appendChild(el('tbody'));
			db.rows.slice(1, 7).forEach(function (r) {
				var tr = dbody.appendChild(el('tr'));
				tr.appendChild(el('td', '', r[0]));
				tr.appendChild(el('td', 'num', C.fmt(r[1])));
				tr.appendChild(el('td', 'num', C.fmt(Math.round(r[2]))));
			});
			box.appendChild(dt);
		}

		var parkedN = Math.max(lastBus.parkedTotal || 0, (lastBus.parked || []).length);
		checks.push({ name: 'Parked', bad: parkedN > 0 && parkedRecent(), state: parkedN ? C.fmt(parkedN) + ' PARKED' : 'none',
			detail: parkedN && lastBus.parkedSummary && lastBus.parkedSummary.newest ? 'newest ' + ago(lastBus.parkedSummary.newest) : '',
			title: 'Events a subscriber failed: they reached no report.' });
		if (parkedN || statusShowAll) parkedSection(box);
		/* The checks first, a table read at a glance. */
		var ct = el('table', 'bus__table bus__checks'), cb = ct.appendChild(el('tbody'));
		checks.forEach(function (c) {
			var tr = cb.appendChild(el('tr', c.bad ? 'bus__row--bad' : ''));
			tr.appendChild(el('td', '', c.name));
			tr.appendChild(el('td', '', c.state));
			tr.appendChild(el('td', 'bus__muted', c.detail || ''));
			tr.title = c.title;
		});
		box.insertBefore(ct, box.firstChild);
		var top = el('div');
		showAllLine(top, '');
		if (top.firstChild) box.appendChild(top.firstChild);
		body.appendChild(box);
	}

	/* Whether anything was parked in the last hour: something failing now, not
	   events left from a moment that is over. True when the times are unknown. */
	function parkedRecent() {
		var sum = lastBus && lastBus.parkedSummary;
		return !sum || !sum.newest || Date.now() - sum.newest < window.BladeNetwork.PARKED_RECENT_MS;
	}

	/* "between Mon 11/23 3:00 AM and 3:07 AM, nothing parked since (80 h ago)",
	   or "the newest 4 min ago" while it goes on. */
	function parkedWindow(sum) {
		var day = function (ms) { return dayText(ms) + ' ' + clockText(ms); };
		var sameDay = dayText(sum.oldest) === dayText(sum.newest);
		var span = sum.oldest === sum.newest ? 'at ' + day(sum.oldest)
			: 'between ' + day(sum.oldest) + ' and ' + (sameDay ? clockText(sum.newest) : day(sum.newest));
		return span + (parkedRecent() ? ', the newest ' + ago(sum.newest) : '; nothing parked since (' + ago(sum.newest) + ')');
	}

	/* The events the bus parked: what failed, when and where, each deletable
	   by an Admin or Operator. Shown under Status › Bus, and in Outcomes for
	   the problem they raise. */
	function parkedSection(box) {
		var parked = lastBus.parked || [];
		var sum = lastBus.parkedSummary, recent = parkedRecent();
		var ph = el('p', 'bus__line' + (parked.length && recent ? ' bus__line--bad' : ''));
		ph.appendChild(el('span', 'bus__word', !parked.length ? 'NONE PARKED' : recent ? 'PARKED' : 'PARKED EARLIER'));
		var total = Math.max(lastBus.parkedTotal || 0, parked.length);
		ph.appendChild(document.createTextNode(!parked.length ? 'Nothing on the error queue.'
			: C.fmt(total) + (total === 1 ? ' event' : ' events') + ' failed processing and reached no report'
				+ (sum && sum.oldest ? ', ' + parkedWindow(sum) + '.' : '.')
				+ (total > parked.length ? ' The oldest ' + parked.length + ' are listed.' : '')));
		if (parked.length && lastBus.mayDelete) ph.appendChild(deleteButton('all', 'Delete all'));
		box.appendChild(ph);
		/* What they were and where, counted over every parked event: a pattern
		   (one server, a few minutes, lifecycle events only) says what happened
		   before a single row is opened. */
		if (sum && sum.count) {
			var by = function (o) { return Object.keys(o).sort(function (a, b) { return o[b] - o[a]; }).map(function (k) { return C.fmt(o[k]) + ' ' + shortType(k); }).join(' · '); };
			var servers = Object.keys(sum.servers || {});
			box.appendChild(el('p', 'bus__note', by(sum.types || {}) + (servers.length ? ', parked on ' + servers.join(', ') : '') + '.'));
		}
		if (parked.length) {
			var pt = el('table', 'bus__table'), phd = el('tr');
			['sent', 'event', 'subject', 'sent from', ''].forEach(function (h) { phd.appendChild(el('th', '', h)); });
			pt.appendChild(el('thead')).appendChild(phd);
			var pb = pt.appendChild(el('tbody'));
			parked.forEach(function (m) {
				var tr = pb.appendChild(el('tr'));
				tr.appendChild(el('td', '', m.at ? dayText(m.at) + ' ' + clockText(m.at) : 'n/a'));
				tr.appendChild(el('td', '', String(m.type || '').replace(/^org\.vorpal\.blade\./, '')));
				tr.appendChild(el('td', '', m.subject || 'n/a'));
				tr.appendChild(el('td', '', m.server || 'n/a'));
				var act = tr.appendChild(el('td'));
				if (lastBus.mayDelete && m.id) act.appendChild(deleteButton(m.id, 'Delete'));
				tr.title = (m.reason || '') + (m.eventId ? '\nevent ' + m.eventId : '');
				var pon = !!state.parked && state.parked.id === m.id;
				C.pickRow(tr, pon, pon ? 'Outcomes again' : 'the event whole in Outcomes', function () { pickParked(pon ? null : m); });
			});
			box.appendChild(pt);
			if (!lastBus.mayDelete) box.appendChild(el('p', 'bus__note', 'Deleting needs the WebLogic Admin or Operator role.'));
		}
	}

	/* Applications › Downstream: each server the flight recorder found
	   failing calls, most calls first, with what went wrong and the statuses
	   it answered. A click narrows Calls to its calls; its site on the map, if
	   the dashboard knows the address. */
	function drawPeers(body) {
		guard(D.apps && D.apps['calls.peers'], body, function (res) {
			if (!res.rows.length) return C.message(body, 'empty', 'No downstream failures.', 'No server the calls were sent to was recorded failing them in this range.');
			var list = el('div', 'causes causes--peers');
			res.rows.forEach(function (r) {
				var peer = r[0], on = state.peer === peer;
				var row = el('button', 'causes__row' + (on ? ' causes__row--on' : ''));
				row.type = 'button';
				row.appendChild(el('span', 'causes__n', C.fmt(r[1])));
				row.appendChild(el('span', 'causes__whose', peer));
				row.appendChild(el('span', 'causes__text', r[2] + (r[3] ? '  ·  answered ' + r[3] : '')));
				row.title = C.fmt(r[1]) + (r[1] === 1 ? ' call' : ' calls') + ' failed by ' + peer + ', ' + dayText(r[4]) + ' ' + clockText(r[4])
					+ (r[5] !== r[4] ? ' to ' + dayText(r[5]) + ' ' + clockText(r[5]) : '') + '\nClick: the Calls panel for these calls only';
				row.addEventListener('click', function () { choose({ peer: on ? null : peer }); });
				list.appendChild(row);
			});
			body.appendChild(list);
		});
	}

	/* The rail and the account menu are the shared frame's (the portal's
	   brand/shell.js), fed from this board's own settings and cards. */

	/* ── headroom ──────────────────────────────────────────────────────── */

	/* What one engine was measured to carry (dashboard settings, from a load
	   test); zero until measured. */
	var CAPACITY = { cps: 0, sessions: 0 };

	/* Status › Headroom: each server's busiest minute in the range, set
	   against what it was measured to carry. Past 80% of it is marked. */
	function drawHeadroom(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'Headroom is not in your grant.');
		guard(D.servers && D.servers['platform.headroom'], body, function (res) {
			var rows = res.rows.filter(function (r) { return !state.server || r[1] === state.server; });
			if (!rows.length) return C.message(body, 'empty', 'No server sampled in this range.');
			var box = el('div', 'bus');
			if (!CAPACITY.cps && !CAPACITY.sessions && statusShowAll) {
				var cap = box.appendChild(el('p', 'bus__note', 'Capacity not measured.'));
				cap.title = 'The busiest minutes below stand alone until a load test sets capacityCallsPerSecond and capacitySessions in the dashboard settings.';
			}
			var t = el('table', 'bus__table'), head = el('tr');
			['server', 'peak calls/s', 'of capacity', 'most calls held', 'of capacity', 'heap', 'cpu'].forEach(function (h, i) { head.appendChild(el('th', i ? 'num' : '', h)); });
			t.appendChild(el('thead')).appendChild(head);
			var tb = t.appendChild(el('tbody'));
			var roomy = 0;
			var share = function (v, cap) { return cap && v != null ? Math.round(v / cap * 100) : null; };
			rows.forEach(function (r) {
				var cpsShare = share(r[2], CAPACITY.cps), sesShare = share(r[4], CAPACITY.sessions);
				var near = (cpsShare || 0) >= 80 || (sesShare || 0) >= 80;
				// only a server near what it can carry is listed; the rest are counted
				if (!near && !statusShowAll) { roomy++; return; }
				var tr = tb.appendChild(el('tr', near ? 'bus__row--bad' : ''));
				tr.appendChild(el('td', 'bus__nowrap', r[1] + (near ? ' · NEAR CAPACITY' : '')));
				tr.appendChild(el('td', 'num bus__nowrap', r[2] == null ? 'n/a' : String(r[2])));
				tr.appendChild(el('td', 'num bus__nowrap', cpsShare == null ? 'n/a' : cpsShare + '%'));
				tr.appendChild(el('td', 'num bus__nowrap', r[4] == null ? 'n/a' : C.fmt(r[4])));
				tr.appendChild(el('td', 'num bus__nowrap', sesShare == null ? 'n/a' : sesShare + '%'));
				tr.appendChild(el('td', 'num bus__nowrap', r[5] == null ? 'n/a' : r[5] + '%'));
				tr.appendChild(el('td', 'num bus__nowrap', r[6] == null ? 'n/a' : r[6] + '%'));
				tr.title = (r[3] ? 'Busiest minute ' + dayText(r[3]) + ' ' + clockText(r[3]) + '. ' : '')
					+ (CAPACITY.cps ? 'Measured to carry ' + CAPACITY.cps + ' new calls a second and ' + C.fmt(CAPACITY.sessions) + ' at once.' : 'Capacity not measured.');
				var p = serverPick([r[1]]);
				C.pickRow(tr, p.on, p.title, p.pick);
			});
			if (tb.children.length) box.appendChild(t);
			var top = el('div');
			showAllLine(top, roomy ? (CAPACITY.cps || CAPACITY.sessions ? (tb.children.length ? roomy + ' others' : 'All ' + roomy) + ' under 80% of capacity.'
				: 'Capacity not measured.') : '');
			if (roomy && !CAPACITY.cps && !CAPACITY.sessions) top.firstChild.title = 'A load test sets capacityCallsPerSecond and capacitySessions in the dashboard settings; until then each server\'s busiest minute has nothing to be judged against.';
			box.insertBefore(top.firstChild, box.firstChild);
			body.appendChild(box);
		});
	}

	/* ── apps: deployment health ───────────────────────────────────────── */

	/* /apps, read on the live cycle while the tab shows: each server's
	   metaspace against its size when first seen after the server started, and
	   each application's WebLogic state and framework build. An application not
	   ACTIVE, or built with another framework than most on its server, is
	   marked in words. */
	var lastApps = null;

	function loadApps() {
		if (!RIGHTS.platform || remoteScope()) return Promise.resolve();
		return getJson('apps').then(function (a) {
			lastApps = a;
			if (P.cluster.current === 'apps') P.cluster.draw();
			// Causes names the applications not running where calls were routed past them
			if (P.apps && P.apps.current === 'causes') P.apps.draw();
		});
	}

	function mb(bytes) { return C.fmt(Math.round(bytes / 1048576)) + ' MB'; }

	function drawApps(body) {
		if (localOnly(body, 'Applications')) return;
		if (!lastApps) { C.message(body, 'empty', 'Loading…'); loadApps().catch(function () {}); return; }
		if (lastApps.error) return C.message(body, 'error', lastApps.error);
		var box = el('div', 'bus'), summary = [];
		(lastApps.servers || []).forEach(function (s) {
			if (state.server && s.server !== state.server) return;
			var apps = (lastApps.apps || []).filter(function (a) { return a.server === s.server; });
			// The framework most applications on this server were built with; an
			// application too old to say is a build of its own.
			var OLD = 'older, unreported', count = {}, usual = null;
			apps.forEach(function (a) { a.fw = a.framework || OLD; if (!a.framework) return; var r = fwRelease(a.fw); count[r] = (count[r] || 0) + 1; });
			Object.keys(count).forEach(function (f) { if (!usual || count[f] > count[usual]) usual = f; });

			var line = el('p', 'bus__line' + (s.restart ? ' bus__line--bad' : ''));
			// a server's own line only when a restart would pay, unless everything is asked for
			var lineShown = s.restart || statusShowAll;
			if (!lineShown) line.style.display = 'none';
			line.appendChild(el('span', 'bus__word', s.restart ? 'RESTART RECOMMENDED' : s.server.toUpperCase()));
			var grew = s.metaspaceFirstSeen ? Math.round((s.metaspace / s.metaspaceFirstSeen - 1) * 100) : 0;
			line.appendChild(document.createTextNode((s.restart ? s.server + ' · ' : '')
				+ (s.metaspace != null ? 'metaspace ' + mb(s.metaspace) + (s.metaspaceMax ? ' (' + Math.round(s.metaspace * 100 / s.metaspaceMax) + '% of ceiling)' : '')
					+ (grew > 0 ? ', up ' + grew + '%' : '') : '')
				+ (s.startedAt ? ' · up since ' + dayText(s.startedAt) : '')));
			line.title = (s.metaspace != null ? 'Metaspace ' + mb(s.metaspace) + (s.metaspaceMax ? ' of a ' + mb(s.metaspaceMax) + ' ceiling' : ', no ceiling set')
					+ (grew > 0 ? ', up ' + grew + '% from ' + mb(s.metaspaceFirstSeen) : '') + '; ' : '')
				+ (s.classesLoaded != null ? C.fmt(s.classesLoaded) + ' classes loaded; ' : '')
				+ (s.startedAt ? 'up since ' + dayText(s.startedAt) + ' ' + clockText(s.startedAt) + '.\n' : '')
				+ 'Every redeploy loads an application\'s classes again; copies an old deployment still holds are freed only by a restart. Restart recommended past '
				+ lastApps.growthPercent + '% growth (dashboard settings: metaspaceGrowthPercent)'
				+ (s.metaspaceMax ? ', or past ' + lastApps.ceilingPercent + '% of the ceiling, where the server stops loading classes (metaspaceCeilingPercent).' : '.');
			box.appendChild(line);
			/* The certificate each TLS listener on the server presents. */
			(lastApps.certificates || []).filter(function (c) { return c.server === s.server; }).forEach(function (c) {
				var soon = c.daysLeft != null && c.daysLeft <= lastApps.certificateWarningDays;
				if (!soon && !c.error && !statusShowAll) return;
				var cl = el('p', 'bus__line' + (soon || c.error ? ' bus__line--bad' : ''));
				cl.appendChild(el('span', 'bus__word', c.error ? 'UNREADABLE' : c.daysLeft < 0 ? 'EXPIRED' : soon ? 'EXPIRING' : String(c.protocol).toUpperCase()));
				var cn = /CN=([^,]+)/.exec(c.subject || '');
				cl.appendChild(document.createTextNode((soon || c.error ? String(c.protocol).toUpperCase() + ' ' : '') + c.address + ' · '
					+ (c.error ? c.error : (c.daysLeft < 0 ? 'expired ' + -c.daysLeft + ' days ago' : c.daysLeft + ' days left')
						+ ' (' + (cn ? cn[1] : c.subject) + ')')));
				cl.title = c.error ? 'The handshake failed; the certificate could not be read.'
					: 'Subject: ' + c.subject + '\nIssuer: ' + c.issuer + '\nExpires: ' + dayText(c.notAfter)
					+ '\nRead from the handshake once an hour; raised under Issues at ' + lastApps.certificateWarningDays + ' days.';
				box.appendChild(cl);
			});
			if (!apps.length) return;
			var t = el('table', 'bus__table'), head = el('tr');
			['application', 'state', 'framework', 'configuration'].forEach(function (h) { head.appendChild(el('th', '', h)); });
			t.appendChild(el('thead')).appendChild(head);
			var tb = t.appendChild(el('tbody'));
			apps.sort(function (a, b) {
				var drift = function (x) { return /^differs/.test(x.config || ''); };
				var ba = a.state !== 'ACTIVE' || a.fw !== usual || drift(a), bb = b.state !== 'ACTIVE' || b.fw !== usual || drift(b);
				return ba !== bb ? (ba ? -1 : 1) : a.app < b.app ? -1 : 1;
			});
			/* Only what needs a look is listed: an application not running as
			   intended, built differently, or running another configuration.
			   One stopped on purpose is said on a line of its own; the rest are
			   counted, and "show all" lists them. */
			var meant = [], quiet = 0;
			apps.forEach(function (a) {
				// a build too old to report its framework cannot be judged, so it is not called different
				var odd = !!a.framework && fwRelease(a.fw) !== usual, bad = a.state !== 'ACTIVE', drifted = /^differs/.test(a.config || '');
				if (bad && a.intended && a.intended !== 'ACTIVE') { meant.push(a.app); return; }
				if (!bad && !odd && !drifted && !statusShowAll) { quiet++; return; }
				var tr = tb.appendChild(el('tr', bad || odd || drifted ? 'bus__row--bad' : ''));
				tr.appendChild(el('td', '', a.app));
				tr.appendChild(el('td', 'bus__nowrap', a.state));
				tr.appendChild(el('td', 'bus__nowrap', fwShort(a.fw) + (odd ? ' · NOT ' + usual : '')));
				var unused = /^does not know /.test(a.config || '');
				tr.appendChild(el('td', 'bus__nowrap', drifted ? 'DIFFERS' : unused ? '1 unused setting' : (a.config || 'n/a')));
				tr.title = bad ? 'WebLogic has this application ' + a.state + ' here, not ACTIVE: it takes no calls.'
					: odd ? 'Built with framework ' + fwRelease(a.fw) + ', while most applications on ' + s.server + ' run ' + usual
						+ ': left out of the last rollout. Rebuild and redeploy it, or undeploy it if unused.'
					: drifted ? 'It runs another value than the AdminServer\'s file, ' + a.config.replace(/^differs /, '')
						+ ': a push that failed, a file edited by hand, or no reload. Save the file again in the Configurator.'
					: unused ? 'The file sets ' + a.config.replace(/^does not know /, '') + ', which this build has no setting for, so it is ignored:'
						+ ' renamed, removed, or newer than the build. Harmless; delete it from the file to clear this.'
					: 'Framework ' + a.fw + '. Configuration: ' + (a.config || 'not compared') + '.';
				var on = state.app === a.app && state.server === s.server;
				C.pickRow(tr, on, on ? 'every application again' : a.app + ' on ' + s.server + ': its traffic, issues and calls',
					function () { choose(on ? { app: null } : { app: a.app, server: s.server }); });
			});
			// with its own line hidden, the server's name heads what is listed for it
			if (!lineShown && tb.children.length) box.appendChild(el('p', 'busd__head', s.server));
			if (tb.children.length) box.appendChild(t);
			summary.push({ server: s.server, running: quiet, listed: tb.children.length, stopped: meant });
		});
		/* One row a server: what runs as intended, what is stopped on purpose.
		   Anything that needs a look is listed under it. */
		if (!statusShowAll && summary.length) {
			var sumT = el('table', 'bus__table bus__checks'), sh2 = el('tr');
			['server', 'running', 'stopped on purpose'].forEach(function (h) { sh2.appendChild(el('th', '', h)); });
			sumT.appendChild(el('thead')).appendChild(sh2);
			var sb2 = sumT.appendChild(el('tbody'));
			summary.forEach(function (r) {
				var tr = sb2.appendChild(el('tr', r.listed ? 'bus__row--bad' : ''));
				tr.appendChild(el('td', '', r.server));
				tr.appendChild(el('td', '', C.fmt(r.running) + (r.listed ? ' · ' + r.listed + ' NEED A LOOK' : '')));
				tr.appendChild(el('td', 'bus__muted', r.stopped.join(', ')));
				tr.title = C.fmt(r.running) + ' applications ACTIVE, on the usual framework, running the AdminServer\'s configuration.';
			});
			box.insertBefore(sumT, box.firstChild);
		}
		var top = el('div');
		showAllLine(top, '');
		box.appendChild(top.firstChild);
		body.appendChild(box);
	}
	/* A framework build's release, without when it was built: "3.1.0 dev,
	   built 2026-11-22T18:51:28Z" is release "3.1.0 dev". Applications rebuilt
	   one at a time differ in build time and nothing else; a different release
	   is a rollout half done. */
	/* A moment in a column: its time today, else its day ("11/26"). */
	function sinceShort(t) {
		if (t == null) return '';
		var ms = typeof t === 'number' ? t : new Date(t).getTime();
		return dayText(ms) === dayText(Date.now()) ? clockText(ms) : (new Date(ms).getMonth() + 1) + '/' + new Date(ms).getDate();
	}

	function fwRelease(f) { return String(f).split(', built')[0]; }

	/* "3.1.0 dev · 11/22": the release and the day it was built. */
	function fwShort(f) {
		var m = /, built (\d{4})-(\d\d)-(\d\d)/.exec(String(f));
		return fwRelease(f) + (m ? ' · ' + (+m[2]) + '/' + (+m[3]) : '');
	}

	/* The Status tabs list everything, not only what needs a look: page state,
	   one switch for every tab. */
	var statusShowAll = false;

	/* The line that switches a Status tab between what needs a look and
	   everything; `quiet` says what is fine and not listed. */
	function showAllLine(box, quiet) {
		var p = el('p', 'bus__note');
		if (quiet && !statusShowAll) p.appendChild(document.createTextNode(quiet + ' '));
		p.appendChild(chooser(statusShowAll ? 'show only what needs a look' : 'show all', statusShowAll ? 'only what needs a look' : 'everything, working or not',
			function () { statusShowAll = !statusShowAll; P.cluster.draw(); }));
		box.appendChild(p);
	}

	/* ── operations ────────────────────────────────────────────────────── */

	var OPS_WORDS = {
		'org.vorpal.blade.endpoint.down': 'down', 'org.vorpal.blade.remote.down': 'cut off',
		'org.vorpal.blade.trunk.failed': 'trunk down',
		'org.vorpal.blade.problem.raised': 'problem'
	};
	/* A problem raised as a warning (Problems.warn) reads as one: nothing has
	   failed yet. */
	function opsWord(e) {
		if (e.type === 'org.vorpal.blade.problem.raised' && /^flapping:/.test(e.key || '')) return 'flapping';
		if (e.type === 'org.vorpal.blade.problem.raised' && e.kind === 'warning') return 'warning';
		return OPS_WORDS[e.type] || 'event';
	}
	var OPS_BAD = { down: 1, 'trunk down': 1, 'cut off': 1, problem: 1, flapping: 1 };

	/* Where a problem is solved: the admin app that can show why, already at
	   the call, log, file or time (links.js; each app declares what it opens).
	   A problem an application raised names its own page. */
	var L = window.BladeLinks;
	function solveLink(e) {
		switch (e.type) {
		case 'org.vorpal.blade.problem.raised':
			if (!/^\/blade\/[\w-]/.test(e.open || '')) return null;
			var where = e.open.split('/')[2];
			/* The settings page names whose settings they are (?schema=options),
			   which is not always who raised it (a flap is raised by this board). */
			var schema = /[?&]schema=([\w-]+)/.exec(e.open);
			return { href: e.open, target: 'blade-' + where,
				app: where === 'configurator' ? ((schema && schema[1]) || e.application || 'its') + ' settings' : (e.application || 'its') + ' admin page' };
		case 'org.vorpal.blade.endpoint.down':
			return L.to('endpoint', { endpoint: e.endpoint });
		case 'org.vorpal.blade.trunk.failed':
			// A trunk is fixed in the gateway's settings: its account and registrar.
			return L.to('config', { application: 'gateway' });
		default:
			return null;
		}
	}

	/* When an event happened, in the viewer's zone: the clock time today, the
	   date as well before today. */
	function opsWhen(ms) {
		var day = function (t) { return new Date(t).toLocaleDateString([], { timeZone: R.zone() }); };
		var clockTime = R.time(ms, { hour: 'numeric', minute: '2-digit', second: '2-digit' });
		if (day(ms) === day(Date.now())) return clockTime;
		return new Date(ms).toLocaleDateString([], { timeZone: R.zone(), month: 'short', day: 'numeric' }) + ' ' + clockTime;
	}

	/* How long something lasted: "40 s", "6 min", "2 h 5 min", "3 d 4 h". */
	function duration(ms) {
		var s = Math.max(0, Math.round(ms / 1000));
		if (s < 60) return s + ' s';
		var m = Math.floor(s / 60);
		if (m < 60) return m + ' min';
		var h = Math.floor(m / 60);
		if (h < 24) return h + ' h' + (m % 60 ? ' ' + (m % 60) + ' min' : '');
		return Math.floor(h / 24) + ' d' + (h % 24 ? ' ' + (h % 24) + ' h' : '');
	}

	function opsSummary(e) {
		switch (e.type) {
		case 'org.vorpal.blade.endpoint.down': return e.endpoint + (e.note ? ' · ' + e.note : '')
			+ (e.answeredSince ? ' · answering again since ' + clockText(new Date(e.answeredSince.time).getTime()) : '');
		case 'org.vorpal.blade.remote.down': return (e.kind ? e.kind + ' ' : '') + e.remote + (e.application ? ' · ' + e.application : '') + (e.reason ? ' · ' + e.reason : '');
		case 'org.vorpal.blade.trunk.failed': return e.gateway + ' · ' + (e.status || '') + ' ' + (e.reason || '');
		case 'org.vorpal.blade.problem.raised': return (e.application ? e.application + ' · ' : '') + (e.summary || e.key);
		default: return e.type;
		}
	}

	/* Every row, newest first, as a table. `when(e)` words the last column
	   (default: when it happened); the full line and date are on hover. */
	function opsRows(body, items, word, empty, when) {
		if (!items.length) return Array.isArray(empty) ? C.message(body, 'empty', empty[0], empty[1]) : C.message(body, 'empty', empty);
		var box = el('table', 'bus__table ops-table'), thr = el('tr');
		['state', 'what', 'server', (when && when.head) || 'when'].forEach(function (h) { thr.appendChild(el('th', '', h)); });
		box.appendChild(el('thead')).appendChild(thr);
		var tbody = box.appendChild(el('tbody'));
		body.appendChild(box);
		for (var i = 0; i < items.length; i++) {
			var e = items[i], w = word(e);
			var on = !!state.event && eventKey(state.event) === eventKey(e);
			var full = opsSummary(e), at = e.time ? new Date(e.time).getTime() : null;
			// the headline only: what follows the first colon is on hover and in Outcomes
			// the application that raised a problem is on hover, not in the cell
			var problem = e.type === 'org.vorpal.blade.problem.raised';
			// older summaries put no colon after the headline: their verb starts the rest
			var headline = String(problem ? (e.summary || e.key) : full).split(/: | was raised and cleared | went down \d/)[0], words = headline.split(' ');
			if (words.length > 9) headline = words.slice(0, 8).join(' ') + ' …';
			var row = el('tr', (OPS_BAD[w] ? 'bus__row--bad' : '') + (on ? ' ops-row--on' : ''));
			row.appendChild(el('td', '', OPS_BAD[w] ? w.toUpperCase() : w));
			row.appendChild(el('td', '', headline));
			row.appendChild(el('td', '', e.node || ''));
			row.appendChild(el('td', 'bus__muted', at == null ? '' : when ? when(e) : sinceShort(at)));
			// A row's click shows it in Outcomes, where its links are.
			row.title = w + ' · ' + full + (e.node ? ' · ' + e.node : '') + (at == null ? '' : '\n'
				+ new Date(at).toLocaleString([], { timeZone: R.zone(), dateStyle: 'medium', timeStyle: 'medium' }))
				+ (e.until ? ' until ' + new Date(e.until).toLocaleString([], { timeZone: R.zone(), dateStyle: 'medium', timeStyle: 'medium' }) : '')
				+ '\n' + (on ? 'Click: Outcomes again' : 'Click: the details in Outcomes');
			(function (picked, wasOn) {
				row.addEventListener('click', function () { pickEvent(wasOn ? null : picked); });
			})(e, on);
			tbody.appendChild(row);
		}
	}

	/* Outcomes › Problem: the Operations row chosen, in full; with none chosen
	   and a server chosen, every issue open on that server, each in full. */
	function drawProblem(body) {
		if (state.parked) return drawParkedEvent(body, state.parked);
		if (state.change) return drawChangeDetail(body, state.change);
		if (state.event) return drawEventDetail(body, state.event);
		var who = state.server || (state.site && chosenServers() ? state.site : null);
		if (!who) return C.message(body, 'empty', 'Pick an issue, server or site.', 'Click an issue under Operations, a server under Status, or a site on the map to see it here.');
		if (!liveFeed()) return C.message(body, 'empty', 'Choose Live to see what is open.', 'Open issues are read live. Choose Live to see what is open on ' + who + ', or click an issue under Operations.');
		var open = liveIssues();
		if (!open.length) return C.message(body, 'empty', 'Nothing is open on ' + who + '.');
		var box = el('div', 'evd-list');
		open.forEach(function (e) { drawEventDetail(box, e); });
		body.appendChild(box);
	}

	/* A server chosen with issues open on it shows them in Outcomes › Problem,
	   the way an Operations row does; letting the server go returns Outcomes
	   to the tab it had. */
	function serverPicked(server) {
		if (!P.outcomes || state.event) return;
		if (server && liveFeed() && liveIssues().length) {
			if (P.outcomes.current !== 'problem') outcomesBefore = P.outcomes.current;
			P.outcomes.select('problem');
		} else if (!server && P.outcomes.current === 'problem' && outcomesBefore) {
			P.outcomes.select(outcomesBefore);
			outcomesBefore = null;
		}
	}

	/* Picks an Operations row and shows it in Outcomes › Problem, the next
	   panel in reading order; letting go returns Outcomes to the tab it had. */
	var outcomesBefore = null;
	/* A parked event, chosen under Operations, shown whole in Outcomes; again
	   or null lets it go. */
	function pickParked(m) {
		if (m) {
			if (P.outcomes.current !== 'problem') outcomesBefore = P.outcomes.current;
			choose({ parked: m, event: null, change: null });
			P.outcomes.select('problem');
		} else {
			choose({ parked: null });
			if (P.outcomes.current === 'problem' && !state.event) P.outcomes.select(outcomesBefore || 'ended');
			outcomesBefore = null;
		}
	}

	/* A row of Operations › Changes, shown change by change in Outcomes. */
	function pickChange(d) {
		if (d) {
			if (P.outcomes.current !== 'problem') outcomesBefore = P.outcomes.current;
			choose({ change: d, parked: null, event: null });
			P.outcomes.select('problem');
		} else {
			choose({ change: null });
			if (P.outcomes.current === 'problem' && !state.event && !state.parked) P.outcomes.select(outcomesBefore || 'ended');
			outcomesBefore = null;
		}
	}

	/* Outcomes › Problem for a row of Changes: each change, newest first, and
	   the server's log at that minute beside it. */
	function drawChangeDetail(body, d) {
		var box = el('div', 'parked');
		box.appendChild(el('p', 'busd__line', (d.entries.length === 1 ? '1 change' : d.entries.length + ' changes') + ', ' + d.label + '. Each server\'s log at that minute says why.'));
		d.entries.slice().sort(function (a, b) { return b.at - a.at; }).forEach(function (c) {
			var r = box.appendChild(el('div', 'parked__row'));
			r.appendChild(el('span', 'parked__k', R.time(c.at, { hour: 'numeric', minute: '2-digit', second: '2-digit' })));
			var v = r.appendChild(el('span', 'parked__v', c.text + ' '));
			// A crash is recorded when the server is back; what failed is in the
			// run before, so its log opens a minute and a half earlier.
			var log = c.server ? L.to('log', { server: c.server, at: c.crashed ? c.crashed - 90000 : c.at }) : null;
			// a configuration file is named for its application's settings
			var cfg = c.file ? L.to('config', { application: String(c.file).replace(/\.json$/, '') }) : null;
			[log && [c.server + (c.crashed ? ' log before it failed ↗' : ' log ↗'), log], cfg && ['settings ↗', cfg]].forEach(function (x) {
				if (!x) return;
				var a = el('a', 'evd__link', x[0]);
				a.href = x[1].href; a.target = x[1].target;
				v.appendChild(a);
			});
		});
		body.appendChild(box);
	}

	/* The application that consumes a subscription, as its log is named: a
	   subscription is named for its application, except the analytics sink's
	   (BladeEventCatalog.ANALYTICS_SUBSCRIPTION), which the analytics service owns. */
	function subscriberApp(name) { return name === 'analytics-db' ? 'analytics' : name; }

	/* "call.event" for "org.vorpal.blade.call.event". */
	function shortType(t) { return String(t || 'event').replace(/^(org|net)\.vorpal\.(blade\.)?/, ''); }

	/* The event types a subscription's selector names; null when it has no
	   selector, so it takes every event. */
	function selectorTypes(sel) {
		if (!sel) return null;
		return (sel.match(/'[^']+'/g) || []).map(function (q) { return q.slice(1, -1); });
	}

	/* Outcomes › Problem for a parked event: what it was, who sent it and
	   when, why the broker parked it, which subscriptions on its server take
	   its type (one of them failed it: the broker does not record which), and
	   the event itself as its application published it. */
	var parkedWhole = {};
	function drawParkedEvent(body, m) {
		var got = parkedWhole[m.id];
		if (!got) {
			C.message(body, 'empty', 'Reading the event from the error queue…');
			parkedWhole[m.id] = getJson('bus?message=' + encodeURIComponent(m.id)).then(function (j) {
				parkedWhole[m.id] = j.message || { gone: true };
				if (state.parked === m) P.outcomes.draw();
			}, function (e) { parkedWhole[m.id] = { error: String(e.message || e) }; if (state.parked === m) P.outcomes.draw(); });
			return;
		}
		if (typeof got.then === 'function') return C.message(body, 'empty', 'Reading the event from the error queue…');
		if (got.error) return C.message(body, 'error', got.error);
		if (got.gone) return C.message(body, 'empty', 'Deleted from the error queue.');
		var ev = got.event && typeof got.event === 'object' ? got.event : null;
		var box = el('div', 'parked');
		var line = function (k, v) {
			if (v == null || v === '') return;
			var r = box.appendChild(el('div', 'parked__row'));
			r.appendChild(el('span', 'parked__k', k));
			var cell = r.appendChild(el('span', 'parked__v'));
			[].concat(v).forEach(function (x) { cell.appendChild(typeof x === 'string' ? document.createTextNode(x) : x); });
		};
		var sent = got.at ? dayText(got.at) + ' ' + R.time(got.at, { hour: 'numeric', minute: '2-digit', second: '2-digit' }) + ' · ' + ago(got.at) : null;
		line('event', shortType(got.type));
		var from = ev && ev.source ? String(ev.source).replace(/^\/blade\//, '') : null, fromServer = (ev && ev.data && ev.data.server) || got.server;
		line('sent by', from ? [pickApp(from), ' on ', pickServer(fromServer)] : [pickServer(got.server)]);
		line('sent', sent);
		line('parked on', [pickServer(got.server)]);
		line('why', got.reason);
		var bus = ((lastNetwork && lastNetwork.sites) || []).map(function (x) { return x.bus; }).filter(Boolean)[0];
		var takers = ((bus && bus.subscriptions) || []).filter(function (c) {
			if (c.server !== got.server) return false;
			var types = selectorTypes(c.selector);
			return !types || types.indexOf(got.type) >= 0;
		}).map(function (c) { return c.name; }).filter(function (v, i, a) { return a.indexOf(v) === i; });
		// The broker does not record which subscriber failed it: those that take its type now are the suspects.
		var named = [];
		takers.forEach(function (t, i) {
			if (i) named.push(', ');
			named.push(pickBus(t));
			// its log on that server at the moment the event was sent: where its failure is written
			var log = L.to('log', { server: got.server, app: subscriberApp(t), at: got.at });
			if (log) { var la = el('a', 'evd__link', ' log ↗'); la.href = log.href; la.target = log.target; la.title = t + '\'s log on ' + got.server + ' when the event was sent'; named.push(la); }
		});
		line('taken by', takers.length ? named.concat([' on ' + got.server + ' now. The broker does not record which subscriber failed it; a subscription since gone may have.'])
			: 'no subscription on ' + got.server + ' takes it now');
		line('event id', got.eventId);
		if (ev && ev.data && typeof ev.data === 'object') {
			box.appendChild(el('p', 'busd__head', 'Data'));
			Object.keys(ev.data).forEach(function (k) {
				var v = ev.data[k];
				line(k, v != null && typeof v === 'object' ? JSON.stringify(v) : String(v));
			});
		}
		box.appendChild(el('p', 'busd__head', 'As published'));
		box.appendChild(el('pre', 'parked__json', got.event == null ? '(no body)' : typeof got.event === 'string' ? got.event : JSON.stringify(got.event, null, 2)));
		if (lastBus && lastBus.mayDelete) box.appendChild(deleteButton(got.id, 'Delete this event'));
		body.appendChild(box);
	}

	function pickEvent(e) {
		/* Parked events are older than the problem they raise, which is raised
		   again each time the board starts: the calls they touched are found
		   from the oldest of them. */
		if (e && e.application === 'blade-dashboard' && e.key === 'bus:parked' && !e.windowFrom) {
			return (lastBus ? Promise.resolve() : loadBus()).then(function () {
				var ats = ((lastBus && lastBus.parked) || []).map(function (m) { return new Date(m.at).getTime(); }).filter(isFinite);
				e.windowFrom = ats.length ? Math.min.apply(null, ats) : e.time;
				pickEvent(e);
			}, function () { e.windowFrom = e.time; pickEvent(e); });
		}
		if (e) {
			if (P.outcomes.current !== 'problem') outcomesBefore = P.outcomes.current;
			choose({ event: e });
			P.outcomes.select('problem');
		} else {
			choose({ event: null });
			if (P.outcomes.current === 'problem' && !(state.server && liveFeed())) P.outcomes.select(outcomesBefore || 'ended');
			outcomesBefore = null;
		}
	}

	/* How an issue goes away on its own: whatever raised it clears it once the
	   condition is gone. Clear (clearButton) closes one by hand. */
	function clearsWhen(e) {
		var key = String(e.key || '');
		switch (e.type) {
		case 'org.vorpal.blade.endpoint.down': return 'Clears when ' + (e.appName || 'the balancer') + ' on ' + e.node + ' hears ' + e.endpoint + ' answer again.';
		case 'org.vorpal.blade.remote.down': return 'Clears when that domain reports to this one again.';
		case 'org.vorpal.blade.trunk.failed': return 'Clears when the trunk registers again.';
		}
		if (key.indexOf('flapping:') === 0) return 'Nothing clears it but you: clear it once it is fixed.';
		if (key === 'bus:parked') return 'Clears within a minute of the error queue emptying: delete the events below once you know why they failed.';
		if (key === 'overload') return 'Clears once the engine has taken calls again for 30 seconds.';
		if (key.indexOf('overload.') === 0) return 'Clears when the reading falls below 80% of its warning line.';
		if (key.indexOf('stuck:') === 0) return 'Clears when the server reports no stuck threads.';
		if (key.indexOf('cert:') === 0) return 'Clears when the certificate is renewed and outside its warning window.';
		if (key === 'analytics:unstored') return 'Clears when analytics stores those events again.';
		return 'Clears when ' + (e.application || 'the application that raised it') + ' finds the condition gone.';
	}

	/* One Operations row, the same however often the feed is redrawn. */
	function eventKey(e) {
		return [e.type, e.application, e.key || e.endpoint || e.trunk || e.queue || '', e.node, e.time].join('|');
	}

	/* Outcomes, when an Operations row is chosen: that event in full, the
	   pages that can say more, and for events parked on the bus the events
	   themselves. Left to right: the row is chosen in Operations, its detail
	   reads in the next panel. */
	/* A flap is raised by this dashboard on AdminServer, about something
	   else: its key says what ("flapping:problem:options/overload:engine0").
	   The detail names that, and opens that server's log and that
	   application's settings, not the dashboard's. */
	function flapOf(e) {
		var m = /^flapping:(\w+):(.*):([^:]+)$/.exec(e.key || '');
		if (!m) return null;
		var slash = m[1] === 'problem' ? m[2].indexOf('/') : -1;
		return { kind: m[1], node: m[3], app: slash > 0 ? m[2].slice(0, slash) : null,
			subject: slash > 0 ? m[2].slice(slash + 1) : m[2] };
	}

	function drawEventDetail(body, e) {
		if (e.trunkRow) return drawTrunkDetail(body, e);
		var w = opsWord(e), at = e.time ? new Date(e.time).getTime() : null, flap = flapOf(e);
		var box = el('div', 'evd');
		var head = el('p', 'evd__head');
		head.appendChild(el('span', 'ops-row__what' + (OPS_BAD[w] ? ' bad' : ''), w));
		head.appendChild(el('span', 'evd__summary', opsSummary(e)));
		var clearable = !e.until && CLEARABLE[e.type] && lastOps && lastOps.mayClear;
		if (clearable) head.appendChild(clearButton(e));
		box.appendChild(head);
		var facts = el('dl', 'evd__facts');
		var fact = function (k, v) {
			if (v == null || v === '') return;
			facts.appendChild(el('dt', '', k));
			var dd = facts.appendChild(el('dd'));
			[].concat(v).forEach(function (x) { dd.appendChild(typeof x === 'object' ? x : document.createTextNode(String(x))); });
		};
		var stamp = function (ms) { return new Date(ms).toLocaleString([], { timeZone: R.zone(), dateStyle: 'medium', timeStyle: 'medium' }); };
		if (flap) {
			fact('about', flap.subject + (flap.app ? ' from ' + flap.app : '') + ' on ' + flap.node);
			fact('watched by', e.application + ' on ' + e.node);
		} else {
			fact('application', e.application ? [pickApp(e.application)] : null);
			fact(e.type === 'org.vorpal.blade.problem.raised' ? 'raised on' : 'server', e.node ? [pickServer(e.node)] : null);
		}
		fact(e.type === 'org.vorpal.blade.problem.raised' ? 'raised' : 'when', at == null ? null : stamp(at));
		if (e.until) fact('until', stamp(new Date(e.until).getTime()));
		else if (at != null && liveFeed()) fact('open for', clock((Date.now() - at) / 1000));
		if (e.times > 1) {
			fact('times in the range', C.fmt(e.times));
			fact('first', stamp(new Date(e.firstTime).getTime()));
		}
		fact('endpoint', e.endpoint);
		fact('trunk', e.trunk);
		box.appendChild(facts);
		endpointWhy(box, e, stamp);
		lockWhy(box, e, flap);
		if (e.gone && flap) box.appendChild(el('p', 'evd__clears', 'Open until you clear it. The live count started over when this board last restarted, so it shows again here only if it keeps happening.'));
		else if (e.gone) box.appendChild(el('p', 'evd__clears', 'Never cleared: no clear was recorded, yet the live board does not show it now. Either what raised it went away without clearing it (an endpoint removed from the settings, say), or it has not been raised again since the board last started.'));
		else if (!e.until) box.appendChild(el('p', 'evd__clears', clearsWhen(e)));
		if (clearable) box.appendChild(el('p', 'evd__clears', 'Clear closes it now. ' + reappears(e)));
		/* The server's log at that moment first: it says why, whatever the
		   issue. Then the page that fixes it, when there is one. */
		var more = el('p', 'evd__links'), link = solveLink(flap && flap.app ? Object.assign({}, e, { application: flap.app }) : e);
		var node = flap ? flap.node : e.node;
		/* A Down is in the balancer's own log (edge's pings and their
		   answers); anything else, the server log, where a problem's raise
		   is logged (options' overload monitor writes there, not to its
		   application log). */
		var logApp = e.type === 'org.vorpal.blade.endpoint.down' ? e.appName || null : null;
		var log = node ? L.to('log', { server: node, app: logApp || undefined, at: at, q: e.endpoint || e.gateway || null }) : null;
		[log && { href: log.href, target: log.target, app: (logApp ? logApp + "'s log on " + node : node + "'s server log") + ' at that time' }, link].forEach(function (l) {
			if (!l) return;
			var a = el('a', 'evd__link', 'Open ' + l.app + ' ↗');
			a.href = l.href; a.target = l.target;
			more.appendChild(a);
		});
		if (more.childNodes.length) box.appendChild(more);
		if (e.application === 'blade-dashboard' && e.key === 'bus:parked') {
			if (lastBus) parkedSection(box);
			else {
				box.appendChild(el('p', 'bus__note', 'Reading the bus…'));
				loadBus().then(drawParked, function () {});
			}
		}
		body.appendChild(box);
	}

	/* Call-state lock failures (options' overload.locks, or its flap): what
	   the count is, whether any caller was there to feel it, and the one place
	   that names the sessions. BLADE's applications log nothing when it
	   happens (rig, 2026-11-27: increments 30 s apart on idle engines, each
	   just after edge's timer-driven ping cycle; none in 11 minutes once
	   edge pinged from PingSchedule's thread). */
	function lockWhy(box, e, flap) {
		var subject = flap ? flap.subject : e.key, server = flap ? flap.node : e.node;
		if (subject !== 'overload.locks') return;
		var calls = callsNow == null ? null : Number(callsNow), peak = callsPeak == null ? 0 : Number(callsPeak);
		box.appendChild(el('p', 'evd__clears', 'WebLogic counts every attempt on ' + server + ' to lock a call\'s state while'
			+ ' another thread holds it (SipPerformanceRuntime LockFailures): a message that arrived mid-transaction and was'
			+ ' queued again, a timer that fired on a busy call, each retry of a timed wait. It is contention, not lost'
			+ ' messages. options warns at its settings\' line per minute. '
			+ (calls == null ? '' : 'Calls up now: ' + C.fmt(calls) + ', ' + (peak ? 'at most ' + C.fmt(peak) : 'none') + ' in the last hour. ')
			+ (calls === 0 && !peak ? 'No call was up, so no caller felt it. A balancer built before 2026-11-27 contends on its own:'
				+ ' its OPTIONS pings ran on a SIP timer and every count came just after a ping cycle. A current balancer pings'
				+ ' from a thread of its own and an idle engine counts none, so redeploy edge and proxy-balancer if they are'
				+ ' older; if the count keeps climbing after that, only WebLogic\'s SIP call-state debug log names the sessions. '
				: 'If calls failed or dropped meanwhile, Outcomes shows them. ')));
	}

	/* What the feed knows beside a Down (OpsFeed.explained): the endpoint's
	   own overload protection refusing at that moment, and another node that
	   has heard it answer since, which makes this node's Down likely stale. */
	function endpointWhy(box, e, stamp) {
		if (e.type !== 'org.vorpal.blade.endpoint.down') return;
		var r = e.refusedBy, a = e.answeredSince;
		if (r) box.appendChild(el('p', 'evd__clears', e.endpoint + ' refused it itself: ' + (r.application || 'options') + ' on '
			+ e.endpoint + ' raised "' + (r.summary || 'overload') + '" at ' + stamp(new Date(r.time).getTime())
			+ (r.clearedAt ? ', cleared at ' + stamp(new Date(r.clearedAt).getTime()) + '.' : ', still open.')
			+ ' Its overload protection answers new requests 503 while that holds.'));
		if (a) box.appendChild(el('p', 'evd__clears', (a.appName || 'The balancer') + ' on ' + a.node + ' heard ' + e.endpoint
			+ ' answer at ' + stamp(new Date(a.time).getTime()) + (a.note ? ' (' + a.note + ')' : '') + ', after this Down. '
			+ e.node + ' has not said so since, so this Down is likely stale: its balancer did not announce the answer.'
			+ ' Its log below shows whether its pings to ' + e.endpoint + ' answer now; if they do, clear it.'));
	}

	/* Outcomes › Problem for a row of Operations › Trunks: the trunk as it
	   stands at the end of the range, its record over it, and where to look:
	   the server's log at its last change and the gateway's settings. */
	function drawTrunkDetail(body, e) {
		var t = e.trunkRow, at = e.time ? new Date(e.time).getTime() : null;
		var box = el('div', 'evd'), head = el('p', 'evd__head');
		head.appendChild(el('span', 'ops-row__what' + (t.state !== 'up' ? ' bad' : ''), t.state === 'up' ? 'registered' : t.state));
		var sum = head.appendChild(el('span', 'evd__summary', e.trunk + ' on '));
		sum.appendChild(pickServer(e.node));
		box.appendChild(head);
		var facts = el('dl', 'evd__facts');
		var fact = function (k, v) { if (v == null || v === '') return; facts.appendChild(el('dt', '', k)); facts.appendChild(el('dd', '', String(v))); };
		fact('since', at == null ? null : new Date(at).toLocaleString([], { timeZone: R.zone(), dateStyle: 'medium', timeStyle: 'medium' }));
		fact('registered', C.fmt(t.registered) + ' times in the range');
		fact('failed', C.fmt(t.failed) + ' times in the range');
		fact('last failure', t.lastFailure);
		fact('registrar', t.registrar);
		box.appendChild(facts);
		var more = el('p', 'evd__links');
		var log = L.to('log', { server: e.node, at: at, q: e.trunk });
		var cfg = L.to('config', { application: 'gateway' });
		[log && { href: log.href, target: log.target, app: e.node + "'s server log at its last change" }, cfg && { href: cfg.href, target: cfg.target, app: 'the gateway settings' }]
			.forEach(function (l) {
				if (!l) return;
				var a = el('a', 'evd__link', 'Open ' + l.app + ' ↗');
				a.href = l.href; a.target = l.target;
				more.appendChild(a);
			});
		box.appendChild(more);
		body.appendChild(box);
	}

	/* The issues a hand can clear: each closes with the event that would have
	   cleared it (OpsServlet.doPost). A service cut off by a breaker is read
	   live from the breaker and goes when it closes. */
	var CLEARABLE = { 'org.vorpal.blade.problem.raised': 1, 'org.vorpal.blade.endpoint.down': 1, 'org.vorpal.blade.trunk.failed': 1 };

	/* Clears on the first click, as Delete does: the raise stays on record
	   beside who cleared it. */
	/* What brings a cleared issue back. */
	function reappears(e) {
		if (/^flapping:problem:/.test(e.key || '')) return 'If it keeps happening, it shows again as flapping.';
		if (/^flapping:/.test(e.key || '')) return 'If it keeps going down, it shows again as flapping.';
		return 'If it is still wrong, it shows again when ' + (e.application || e.appName || 'its application') + ' next reports it.';
	}

	function clearButton(e) {
		var b = el('button', 'bus__del evd__clear', 'Clear');
		b.type = 'button';
		b.title = 'Close this issue. ' + reappears(e);
		b.addEventListener('click', function () {
			b.disabled = true;
			fetch('ops', { method: 'POST', credentials: 'same-origin',
				headers: { 'X-Blade-Board': '1', 'Content-Type': 'application/json' },
				body: JSON.stringify({ type: e.type, subject: e.subject || subjectOf(e), node: e.node, application: e.application || e.appName || null })
			}).then(function (r) { return r.json(); }).then(function (j) {
				if (j.error) { b.disabled = false; return setStatus('error', j.error); }
				cleared(e);
			}, function () { b.disabled = false; setStatus('error', 'The clear did not reach the dashboard.'); });
		});
		return b;
	}

	/* A cleared issue leaves the board at once; the live state and the
	   stored issues follow from the clear event. */
	function cleared(e) {
		var same = function (x) { return x.type === e.type && subjectOf(x) === (e.subject || subjectOf(e)) && x.node === e.node; };
		if (lastOps) ['problems', 'endpointsDown', 'trunksFailing'].forEach(function (k) {
			lastOps[k] = (lastOps[k] || []).filter(function (x) { return !same(Object.assign({ type: OPS_TYPE[k] }, x)); });
		});
		var now = Date.now();
		rowsOf(D.ops && D.ops['ops.issues']).forEach(function (r) {
			if (r[0] === e.type && r[1] === (e.subject || subjectOf(e)) && r[2] === e.node && r[6] == null) r[6] = now;
		});
		if (state.event && same(state.event)) pickEvent(null);
		drawAll();
		/* The stored issues show the clear once analytics has stored it, a
		   few seconds on; the server reads it afresh meanwhile. */
		[3000, 10000].forEach(function (ms) { setTimeout(function () { loadOps(); loadGroup('ops'); }, ms); });
	}
	var OPS_TYPE = { problems: 'org.vorpal.blade.problem.raised', endpointsDown: 'org.vorpal.blade.endpoint.down', trunksFailing: 'org.vorpal.blade.trunk.failed' };

	/* The live feed's events, narrowed to the chosen server or site. */
	function onServer(items) {
		var s = chosenServers();
		return s ? items.filter(function (e) { return s.indexOf(e.node) >= 0; }) : items;
	}

	/* When Node Manager restarted each server after a failure (CrashRestarts on
	   the server): { since, servers: { name: { crashes: [ms] } } }. */
	var crashLog = null;

	/* A server's crash restarts in the range: { n, known }. `known` is false
	   when the range starts before the dashboard began watching, so restarts
	   then have no cause on record. */
	function crashesInRange(server) {
		var from = rangeStart(), until = rangeEnd();
		var times = (crashLog && crashLog.servers && crashLog.servers[server] && crashLog.servers[server].crashes) || [];
		return { n: times.filter(function (t) { return t >= from && t <= until; }).length, known: !!crashLog && crashLog.since <= from };
	}

	/* When the server came back from a crash, if its restart sampled at `at`
	   was one: a crash time on record within the two minutes before it (one
	   sample, and slack for the clocks). Null for a restart somebody chose. */
	function crashAt(server, at) {
		var times = (crashLog && crashLog.servers && crashLog.servers[server] && crashLog.servers[server].crashes) || [];
		var hit = times.filter(function (t) { return t <= at + 5000 && at - t <= 120000; });
		return hit.length ? hit[hit.length - 1] : null;
	}

	/* When each Status tab's data was last read for its mark. */
	var statusReadAt = { bus: 0, apps: 0, network: 0 };

	/* This dashboard's own publisher, from /health: { outcome, via }. */
	var selfPublishing = null;

	/* The board's own failure to publish, said as an issue: nothing else can say
	   it, since an issue travels on the bus it cannot reach. */
	function selfIssue() {
		var p = selfPublishing;
		if (!p || p.outcome === 'PUBLISHING' || p.outcome === 'OFF') return [];
		return [{ type: 'org.vorpal.blade.problem.raised', application: 'blade-dashboard', node: 'AdminServer', key: 'bus:self',
			summary: 'this dashboard cannot publish to the event bus' + (p.via ? ' via ' + p.via : '')
				+ ': its server and application samples and the issues it raises are stored nowhere. '
				+ (p.outcome === 'NOT_PROVISIONED'
					? 'It found no bus: the engines that host it were not running, or none hosts it. It tries again every 10 seconds once the engines are up; if this stays, its log names the lookup that failed.'
					: 'The bus is there and refused it; its log has the error.') }];
	}

	function liveIssues() {
		if (!lastOps) return selfIssue();
		return selfIssue().concat(onServer(lastOps.endpointsDown.map(function (e) { e.type = 'org.vorpal.blade.endpoint.down'; return e; })
			.concat(lastOps.trunksFailing.map(function (e) { e.type = 'org.vorpal.blade.trunk.failed'; return e; }))
			.concat((lastOps.remotesDown || []).map(function (e) { e.type = 'org.vorpal.blade.remote.down'; return e; }))
			.concat((lastOps.problems || []).map(function (e) { e.type = 'org.vorpal.blade.problem.raised'; return parkedSince(e); }))));
	}

	/* The parked-events problem is raised again each time the board starts, so
	   its own time says when the board last started, not when anything failed
	   ("for 15 min" over events three days old). Told from the oldest parked
	   event instead, the time it has really been open. */
	function parkedSince(e) {
		var sum = lastBus && lastBus.parkedSummary;
		if (e.application === 'blade-dashboard' && e.key === 'bus:parked' && sum && sum.oldest) {
			e.time = new Date(sum.oldest).toISOString();
			e.windowFrom = sum.oldest;
		}
		return e;
	}

	/* An operations event from the database (ops.issues) in the
	   shape the live feed gives it, so one renderer words both. */
	function opsEvent(type, at, node, application, subject, detail, extra) {
		var e = { type: type, time: at, node: node, application: application };
		switch (type.replace(/^org\.vorpal\.blade\./, '').split('.')[0]) {
		case 'endpoint': e.endpoint = subject; e.note = detail; break;
		case 'remote': e.remote = subject; e.reason = detail; break;
		case 'trunk': e.gateway = subject; e.reason = detail; break;
		case 'problem': e.key = subject; e.summary = detail; break;
		}
		Object.keys(extra || {}).forEach(function (k) { if (extra[k] != null) e[k] = extra[k]; });
		return e;
	}

	/* The range's issues, one row per thing that went wrong: an issue raised
	   again and again (the same key, application and server) is one row with
	   how many times, its latest showing, and whether any is still open. */
	function pastIssues() {
		var out = [], by = {};
		rowsOf(D.ops && D.ops['ops.issues']).forEach(function (r) {
			var e = opsEvent(r[0], r[5], r[2], r[3], r[1], r[4], { until: r[6], open: r[7], kind: r[8], subject: r[1] });
			var k = [e.type, e.application, r[1], e.node].join('|'), seen = by[k];
			if (!seen) { e.times = 1; e.firstTime = e.time; by[k] = e; out.push(e); return; }
			seen.times++;
			if (e.time < seen.firstTime) seen.firstTime = e.time;
			if (e.time > seen.time) { e.times = seen.times; e.firstTime = seen.firstTime; out[out.indexOf(seen)] = e; by[k] = e; seen = e; }
			if (!e.until) seen.until = null;
		});
		/* An issue the database still has open, in a range that ends now, that
		   the live feed does not show: no clear was ever recorded, yet nothing
		   says it is open now. The feed knows only what it heard since the
		   board started, so this is "never cleared", not "gone". */
		if (state.range !== 'custom' && lastOps) {
			var live = {};
			liveIssues().forEach(function (e) { live[[e.type, subjectOf(e), e.node].join('|')] = true; });
			out.forEach(function (e) { if (!e.until && !live[[e.type, e.subject, e.node].join('|')]) e.gone = true; });
			out.forEach(markSuperseded);
		}
		/* Issues lists only what was still open when the range ended: not one
		   cleared by then, nor one the board no longer checks. */
		var end = rangeEnd();
		return out.filter(function (e) { return !(e.until && e.until <= end) && !e.superseded; })
			.sort(function (a, b) { return b.time - a.time; });
	}

	/* A certificate problem the board raised under a listener address it no
	   longer checks (the same server and port now read under another name):
	   the reading that replaced it says what is true now. Needs the live
	   certificate readings (/apps), asked for once. */
	var certsAsked = false;
	function markSuperseded(e) {
		if (!e.gone || e.application !== 'blade-dashboard' || !/^cert:/.test(e.subject || '')) return;
		var parts = e.subject.split(':'), server = parts[1], address = parts.slice(2).join(':'), port = parts[parts.length - 1];
		var certs = lastApps && lastApps.certificates;
		if (!certs) {
			if (!certsAsked) { certsAsked = true; loadApps().then(function () { P.ops.draw(); if (state.event) P.outcomes.draw(); }, function () {}); }
			return;
		}
		var now = certs.filter(function (c) {
			return c.server === server && c.address !== address && String(c.address).split(':').pop() === port && c.daysLeft != null;
		})[0];
		if (now) e.superseded = String(now.protocol).toUpperCase() + ' on ' + server + ' now reads as ' + now.address + ': ' + now.daysLeft + ' days left';
	}

	/* What an issue is about: its endpoint, problem key, trunk or service. */
	function subjectOf(e) { return e.endpoint || e.key || e.gateway || e.remote || e.trunk || ''; }

	/* Operations needs the platform grant and, for the live feed, this domain. */
	function opsAllowed(body) {
		if (!RIGHTS.platform) { C.message(body, 'empty', 'Operations events are not in your grant.'); return false; }
		if (liveFeed()) {
			if (localOnly(body, 'Operations events')) return false;
			if (!lastOps) { C.message(body, 'empty', 'Listening to the event bus…'); return false; }
		}
		return true;
	}

	function drawIssues(body) {
		if (!opsAllowed(body)) return;
		if (state.bus) return drawBusDetail(body);
		if (liveFeed()) {
			return issueRows(body, liveIssues(),
				['No open issues' + (state.server ? ' on ' + state.server : '') + '.', 'An endpoint, trunk, cut-off service or a problem an application raised shows here from the event that reports it until the one that clears it.'],
				Object.assign(function (e) { return duration(Date.now() - new Date(e.time).getTime()); }, { head: 'open for' }));
		}
		guard(D.ops && D.ops['ops.issues'], body, function () {
			issueRows(body, pastIssues(),
				'No issues in this range.',
				Object.assign(function (e) {
					var span = e.until ? sinceShort(e.time) + '–' + sinceShort(e.until) : 'since ' + sinceShort(e.time);
					return e.times > 1 ? C.fmt(e.times) + '× · ' + span : span;
				}, { head: 'when' }));
		});
	}

	/* Operations › Issues narrowed to a bus subscription (chosen on the map):
	   its copy on each server, consuming or not, what waits there, and the
	   events it takes; then the issues about it.
	   A leftover copy (NetworkServlet.bus) is said for what it is, since the
	   map counts it apart. The error queue shows what is parked there and the
	   issue that reports it, whose click lists the parked events in Outcomes. */
	function drawBusDetail(body) {
		var bus = ((lastNetwork && lastNetwork.sites) || []).map(function (x) { return x.bus; }).filter(Boolean)[0];
		if (!bus) { loadNetwork().catch(function () {}); return C.message(body, 'empty', 'Reading the bus…'); }
		var box = el('div', 'busd');
		var issues = (liveFeed() ? liveIssues() : pastIssues());
		var mine;
		if (state.bus === 'error queue') {
			mine = [];
			if (!lastBus) { loadBus().then(function () { if (state.bus) P.ops.draw(); }, function () {}); return C.message(body, 'empty', 'Reading the error queue…'); }
			parkedList(box);
		} else {
			var copies = (bus.subscriptions || []).filter(function (c) { return c.name === state.bus; });
			if (!copies.length) {
				box.appendChild(el('p', 'busd__line', 'The broker has no subscription named ' + state.bus + ' now.'));
			} else {
				var takes = selectorTypes(copies.map(function (c) { return c.selector; }).filter(Boolean)[0]);
				var said = box.appendChild(el('p', 'busd__line', state.bus + ' has a copy on each server that runs it; the application consumes each one. '
					+ (!takes ? 'It takes every event.' : takes.length <= 6 ? 'It takes ' + takes.map(shortType).join(', ') + '.' : 'It takes ' + takes.length + ' event types.')));
				if (takes && takes.length > 6) said.title = takes.map(shortType).join('\n');
				var t = el('table', 'bus__table'), head = el('tr');
				['server', 'copy', 'waiting', ''].forEach(function (h, i) { head.appendChild(el('th', i === 2 ? 'num' : '', h)); });
				t.appendChild(el('thead')).appendChild(head);
				var tb = t.appendChild(el('tbody'));
				copies.sort(function (a, b) { return a.server < b.server ? -1 : a.server > b.server ? 1 : (b.active ? 1 : 0) - (a.active ? 1 : 0); })
					.forEach(function (c) {
						/* The broker's last-received time moves on a copy that took nothing,
						   so it is no "last event"; on a leftover it stays at its restore. */
						var word = c.active ? 'consuming' : c.leftover ? 'leftover' + (c.lastReceived ? ' · since ' + clockText(c.lastReceived) : '') : 'NO CONSUMER';
						var tr = tb.appendChild(el('tr', !c.active && (!c.leftover || c.waiting > 0) ? 'bus__row--bad' : ''));
						tr.appendChild(el('td')).appendChild(pickServer(c.server));
						tr.appendChild(el('td', '', word));
						tr.appendChild(el('td', 'num', C.fmt(c.waiting)));
						// the application's own log on that server says why it fails or stopped
						var log = L.to('log', { server: c.server, app: subscriberApp(state.bus) });
						var lt = tr.appendChild(el('td'));
						if (log) { var la = lt.appendChild(el('a', 'evd__link', 'log ↗')); la.href = log.href; la.target = log.target; la.title = state.bus + '\'s log on ' + c.server; }
						tr.title = c.active ? 'The application is attached and taking its events.'
							: c.leftover ? 'No application owns this copy: the JMS server restored it from its store when it started'
								+ (c.lastReceived ? ' (' + clockText(c.lastReceived) + ')' : '') + ', beside the one the application made again. It collects the events it takes, which wait here until it is deleted.'
							: 'The subscription is owned, yet nothing consumes it: the application is stopped or gone from this server.';
					});
				box.appendChild(t);
				var left = copies.filter(function (c) { return !c.active && c.leftover; });
				if (left.length) {
					box.appendChild(el('p', 'busd__note', left.length + (left.length === 1 ? ' leftover copy' : ' leftover copies')
						+ ' (no owner): a JMS server restored it when it started, beside the one ' + state.bus + ' made again. '
						+ (left.some(function (c) { return c.waiting > 0; }) ? 'Its events wait there, unread. ' : 'It holds nothing yet, but collects what it takes. ')
						+ 'Delete it from the topic\'s durable subscribers in the WebLogic console.'));
				}
			}
			mine = issues.filter(function (e) { return e.application === state.bus; });
		}
		body.appendChild(box);
		if (mine.length) {
			box.appendChild(el('p', 'busd__head', 'Issues'));
			opsRows(box, mine, opsWord, '', liveFeed() ? function (e) { return 'for ' + duration(Date.now() - new Date(e.time).getTime()); } : null);
		}
	}

	/* Operations › bus: error queue. What is parked, said first as where and
	   when and which types, each type a filter; then every parked event, one
	   row each, whose click shows it whole in Outcomes. */
	var parkedType = null;
	function parkedList(box) {
		var all = lastBus.parked || [], total = lastBus.parkedTotal || all.length;
		if (!all.length) { box.appendChild(el('p', 'busd__line', 'Nothing is parked on the error queue.')); return; }
		var ats = all.map(function (m) { return m.at; }).filter(Boolean);
		var from = Math.min.apply(null, ats), until = Math.max.apply(null, ats);
		var servers = all.map(function (m) { return m.server; }).filter(function (v, i, a) { return v && a.indexOf(v) === i; });
		box.appendChild(el('p', 'busd__line', C.fmt(total) + (total === 1 ? ' event' : ' events') + ' parked: a subscriber failed '
			+ (total === 1 ? 'it' : 'them') + ' until the broker gave up, so ' + (total === 1 ? 'it' : 'they') + ' reached no report. '
			+ (total > all.length ? 'The ' + all.length + ' read were' : 'All were') + ' parked on ' + servers.join(', ')
			+ (ats.length ? ', ' + (dayText(from) === dayText(until) ? dayText(from) + ' ' + clockText(from) + ' to ' + clockText(until)
				: spanText(from, until)) : '') + '. Click one to see it whole in Outcomes.'));
		var byType = {};
		all.forEach(function (m) { byType[m.type] = (byType[m.type] || 0) + 1; });
		var types = el('div', 'busd__types');
		Object.keys(byType).sort(function (a, b) { return byType[b] - byType[a]; }).forEach(function (t) {
			var on = parkedType === t, b = el('button', 'busd__type' + (on ? ' busd__type--on' : ''), C.fmt(byType[t]) + ' ' + shortType(t));
			b.type = 'button';
			b.title = on ? 'Click: every type again' : 'Click: only ' + shortType(t);
			b.addEventListener('click', function () { parkedType = on ? null : t; P.ops.draw(); });
			types.appendChild(b);
		});
		box.appendChild(types);
		var list = el('div', 'ops-list');
		all.filter(function (m) { return !parkedType || m.type === parkedType; }).forEach(function (m) {
			var on = !!state.parked && state.parked.id === m.id;
			var row = el('div', 'ops-row' + (on ? ' ops-row--on' : ''));
			row.appendChild(el('span', 'ops-row__what bad', 'parked'));
			row.appendChild(el('span', 'ops-row__main', shortType(m.type) + (m.subject ? ' · ' + m.subject : '') + ' · ' + (m.server || '')));
			row.appendChild(el('span', 'ops-row__when', m.at ? opsWhen(m.at) : ''));
			row.title = (m.reason || '') + '\n' + (on ? 'Click: Outcomes again' : 'Click: the event whole in Outcomes');
			row.addEventListener('click', function () { pickParked(on ? null : m); });
			list.appendChild(row);
		});
		box.appendChild(list);
	}

	/* A trunk's last refusal in words: what the status says about whose
	   problem it is. */
	function trunkFailure(status, reason) {
		var why = status === 401 || status === 407 ? 'credentials refused'
			: status === 403 ? 'refused: the account or what it may do'
			: status === 404 ? 'the registrar does not know the account'
			: status === 408 ? 'the registrar did not answer'
			: status >= 500 ? 'the registrar failed' : null;
		return (status ? status + ' ' : '') + (why || reason || 'no reason given');
	}

	/* Each trunk over the range (ops.trunks): its state at the end of it and
	   since when, how often it registered and failed, and its last failure in
	   words. Down, or failing more than once, is marked and comes first. */
	function drawTrunks(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'Trunks are not in your grant.');
		guard(D.ops && D.ops['ops.trunks'], body, function (res) {
			if (!res.rows.length) return C.message(body, 'empty', 'No trunk registered in the last month.');
			var col = function (n) { return res.columns.indexOf(n); };
			/* One trunk a row, as Operations' other lists read: its state word,
			   then the trunk and its server; under it, since when, how often it
			   registered and failed, its last failure and the registrar. */
			var box = el('table', 'bus__table ops-table'), thr = el('tr');
			['state', 'trunk', 'server', 'since'].forEach(function (h) { thr.appendChild(el('th', '', h)); });
			box.appendChild(el('thead')).appendChild(thr);
			var tbody = box.appendChild(el('tbody'));
			/* The last state published is not always the state now: a gateway
			   publishes on a change, so a trunk moved to a style that sends no
			   REGISTER, or on a server shut down, keeps its last word. The
			   rig, 2026-11-28: flowroute-east-va read "up" two days after its
			   style became digest, and engine0's trunks read "up" while
			   engine0 was shut down. With the range ending now, both are said. */
			var endsNow = rangeEnd() >= Date.now() - 120000, styles = res.styles || {}, past = [], quiet = [];
			res.rows.forEach(function (r) {
				// Registering again with no failure is the gateway restarting, not a flap.
				var tstate = r[col('state')], failed = r[col('failed')], flapping = failed > 1 || (failed > 0 && r[col('registered')] > 0);
				var failure = r[col('last status')] != null || r[col('last reason')] ? trunkFailure(r[col('last status')], r[col('last reason')]) : null;
				var style = endsNow ? styles[r[col('trunk')]] : null;
				var live = endsNow && (lastNodes || []).filter(function (x) { return x.server === r[col('server')]; })[0];
				var off = endsNow && lastNodes && lastNodes.length && (!live || live.state !== 'RUNNING')
					? (live ? stateWord(live).toLowerCase().replace(/_/g, ' ').replace(/^shutdown/, 'shut down') : 'gone from the domain') : null;
				var word = flapping ? 'failing often' : tstate === 'registered' ? 'up' : tstate, note = '';
				if (off) {
					word = 'server ' + off.replace(/ \(.*\)$/, '');
					note = ' · ' + r[col('server')] + ' is ' + off + '; this is the last state it published, ' + (tstate === 'registered' ? 'up' : tstate);
				} else if (endsNow && Object.keys(styles).length && !(r[col('trunk')] in styles)) {
					word = 'removed';
					note = " · no longer in the gateway's settings; this is the last state it published";
				} else if (style && style !== 'register-digest') {
					word = 'not registering';
					note = ' · its style is ' + style + ', which sends no REGISTER'
						+ (tstate === 'registered' ? '; the last state published was up, and nothing de-registered it' : '');
				}
				/* Removed from the settings, or on a server an admin stopped (a crashed one stays): history,
				   not trouble. Healthy says nothing, so it leaves the table for a
				   line under it, with each one on hover. */
				if (word === 'removed' || (off && live && byAdmin(live))) {
					past.push(r[col('trunk')] + ' on ' + r[col('server')] + ': ' + note.replace(/^ · /, ''));
					return;
				}
				/* A style that sends no REGISTER is a choice, not trouble: the rig's
				   Flowroute trunks went to digest on 2026-11-26 and filled the
				   table with four "not registering" rows. A failure before the
				   change still shows. */
				if (word === 'not registering' && !flapping) {
					quiet.push(r[col('trunk')] + ' on ' + r[col('server')] + ': ' + note.replace(/^ · /, ''));
					return;
				}
				/* A trunk opens in Outcomes as its issue does: its facts, the
				   server's log at its last change, and the gateway's settings. */
				var ev = { type: 'org.vorpal.blade.trunk.failed', time: r[col('since')], node: r[col('server')], application: 'gateway',
					gateway: r[col('trunk')], trunk: r[col('trunk')], status: r[col('last status')], reason: r[col('last reason')],
					trunkRow: { state: flapping ? 'failing often' : tstate === 'registered' ? 'up' : tstate, registered: r[col('registered')],
						failed: failed, lastFailure: failure, registrar: r[col('registrar')] } };
				var row = el('tr', !off && !note && (tstate !== 'registered' || flapping) ? 'bus__row--bad' : '');
				row.appendChild(el('td', 'bus__nowrap', !off && !note && (tstate !== 'registered' || flapping) ? word.toUpperCase() : word));
				row.appendChild(el('td', '', r[col('trunk')]));
				row.appendChild(el('td', '', r[col('server')]));
				row.appendChild(el('td', 'bus__muted bus__nowrap', sinceShort(r[col('since')])));
				var on = !!state.event && eventKey(state.event) === eventKey(ev);
				if (on) row.classList.add('ops-row--on');
				row.title = r[col('trunk')] + ' on ' + r[col('server')] + (r[col('registrar')] ? ' via ' + r[col('registrar')] : '')
					+ '\nRegistered ' + C.fmt(r[col('registered')]) + ', failed ' + C.fmt(failed) + ' in this range'
					+ (failure ? '; last ' + failure : '') + (note ? '\n' + note.replace(/^ · /, '').replace(/^./, function (c) { return c.toUpperCase(); }) : '')
					+ '\nClick: ' + (on ? 'Outcomes again' : 'its detail in Outcomes, with the server log');
				(function (picked, wasOn) { row.addEventListener('click', function () { pickEvent(wasOn ? null : picked); }); })(ev, on);
				tbody.appendChild(row);
			});
			if (tbody.children.length) body.appendChild(box);
			else if (!quiet.length) body.appendChild(el('p', 'busd__line', 'No trunk in use.'));
			else body.appendChild(el('p', 'busd__line', 'Nothing failing.'));
			// One line: the panel's "more" line sits on its bottom edge, so two would overprint.
			var why = [];
			if (quiet.length) why.push(quiet.length + ' send no REGISTER, by style');
			if (past.length) why.push(past.length + ' removed, or on a stopped server');
			if (why.length) {
				var more = body.appendChild(el('div', 'panel__more', (quiet.length + past.length) + ' more: ' + why.join(' · ')));
				more.title = quiet.concat(past).join('\n');
			}
		});
	}

	/* What changed in the range (the `changes` report), newest first: one
	   row a day, or within a day or less one row a minute. Restarts counted
	   per server, configuration files by name. Each row's every change, with
	   its time, is on hover. */
	function changeDays(res, byMinute) {
		var col = function (name) { return res.columns.indexOf(name); };
		var byDay = {}, order = [];
		res.rows.forEach(function (r) {
			var day = byMinute ? String(r[col('at')] - r[col('at')] % 60000) : String(r[col('bucket')]).slice(0, 10);
			var at = r[col('at')], change = r[col('change')], server = r[col('server')], what = r[col('what')];
			var file = r[col('file')], failed = r[col('failed on')];
			failed = failed && failed !== '[]' ? String(failed).replace(/[\[\]"]/g, '') : '';
			var d = byDay[day];
			if (!d) { d = byDay[day] = { day: day, lines: [], entries: [], servers: {}, crashes: {}, apps: {}, configs: [] }; order.push(d); }
			var line;
			switch (change) {
			case 'server restarted':
				var crashed = crashAt(server, at);
				line = crashed ? server + ' failed, and Node Manager restarted it' : server + ' restarted';
				d.servers[server] = (d.servers[server] || 0) + 1;
				if (crashed) d.crashes[server] = (d.crashes[server] || 0) + 1;
				break;
			case 'application restarted':
				line = what + ' restarted on ' + server;
				(d.apps[server] = d.apps[server] || []).push(what);
				break;
			case 'config pushed':
				line = file + ' pushed' + (failed ? ', FAILED on ' + failed : '');
				if (d.configs.indexOf(line) < 0) d.configs.push(line);
				break;
			default: // config saved: what is "actor · saved|restored|deleted"
				line = file + ' ' + String(what).split(' · ').reverse().join(' by ');
				if (d.configs.indexOf(line) < 0) d.configs.push(line);
			}
			d.lines.push(clockText(at) + ' ' + line);
			d.entries.push({ at: at, text: line, server: server || null, file: file || null,
				crashed: change === 'server restarted' ? crashAt(server, at) : null });
		});
		order.reverse();
		var out = {
			columns: [byMinute ? 'time' : 'day', 'what changed'],
			rows: order.map(function (d) {
				var parts = [];
				Object.keys(d.servers).forEach(function (srv) {
					var n = d.servers[srv], k = d.crashes[srv] || 0;
					parts.push(k === n ? srv + ' failed, and Node Manager restarted it' + (n > 1 ? ' ' + n + ' times' : '')
						: srv + ' restarted' + (n > 1 ? ' ' + n + ' times' : '') + (k ? ', ' + k + ' after a failure' : ''));
				});
				Object.keys(d.apps).forEach(function (srv) {
					var apps = d.apps[srv], names = apps.filter(function (a, i) { return apps.indexOf(a) === i; });
					var times = function (a) { var n = apps.filter(function (b) { return b === a; }).length; return n > 1 ? a + ' ×' + n : a; };
					parts.push(names.length <= 4 ? names.map(times).join(', ') + ' restarted on ' + srv
						: apps.length + ' restarts of ' + names.length + ' applications on ' + srv);
				});
				if (byMinute) return [dayText(+d.day) + ' ' + clockText(+d.day), parts.concat(d.configs).join(' · ')];
				var p = d.day.split('-'), date = new Date(+p[0], +p[1] - 1, +p[2]);
				return [date.toLocaleDateString([], { weekday: 'short' }) + ' ' + p[1] + '/' + p[2], parts.concat(d.configs).join(' · ')];
			}),
			titles: order.map(function (d) {
				var shown = d.lines.slice(0, 20);
				return (d.lines.length === 1 ? '1 change' : d.lines.length + ' changes') + ':\n' + shown.join('\n')
					+ (d.lines.length > shown.length ? '\n… ' + (d.lines.length - shown.length) + ' more' : '');
			})
		};
		// what a row's click shows in Outcomes: its label and every change in it
		out.details = out.rows.map(function (r, i) { return { label: r[0], entries: order[i].entries }; });
		return out;
	}

	/* The onset: when the range's calls began going wrong (the earliest cause
	   Applications › Causes found), and the change just before it, within the
	   hour. What did we do?, answered before anyone opens a log. */
	function onsetLine(body, res) {
		var causes = D.apps && D.apps['calls.causes'];
		if (!causes || !causes.rows || !causes.rows.length) return;
		var first = null, cause = null;
		causes.rows.forEach(function (r) { if (first == null || r[7] < first) { first = r[7]; cause = r[0]; } });
		var col = function (n) { return res.columns.indexOf(n); }, before = null;
		res.rows.forEach(function (r) {
			var at = r[col('at')];
			if (at <= first && first - at <= 3600000 && (!before || at > before[col('at')])) before = r;
		});
		var p = el('p', 'bus__line' + (before ? ' bus__line--bad' : ''));
		p.appendChild(el('span', 'bus__word', 'ONSET'));
		var change = before ? (function (r) {
			var c = r[col('change')], srv = r[col('server')], what = r[col('what')], file = r[col('file')];
			return c === 'server restarted' ? (crashAt(srv, r[col('at')]) ? srv + ' failed, and Node Manager restarted it' : srv + ' restarted') : c === 'application restarted' ? what + ' restarted on ' + srv
				: c === 'config pushed' ? file + ' pushed' : file + ' ' + String(what).split(' · ').reverse().join(' by ');
		})(before) : null;
		// A day other than today is said: "9:31 AM" alone, over a month, could be any of thirty.
		var on = dayText(first) === dayText(Date.now()) ? '' : dayText(first) + ' ';
		p.appendChild(document.createTextNode('Calls began going wrong at ' + on + clockText(first) + ' (' + causeText(cause) + '). '
			+ (before ? 'Just before: ' + change + ', ' + Math.round((first - before[col('at')]) / 60000) + ' min earlier.'
				: 'Nothing changed in the hour before.')));
		p.title = 'The earliest cause in Applications › Causes, and the newest change at or before it, within an hour.';
		body.appendChild(p);
	}

	function drawChanges(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'Changes are not in your grant.');
		guard(D.ops && D.ops.changes, body, function (res) {
			// A day or less is told by the minute; anything longer by the day.
			var s = state.slice;
			var span = s && s.from ? s.until - s.from : (s ? 3600000 : rangeEnd() - rangeStart());
			var t = changeDays(res, span <= 86400000 + 60000);
			if (!t.rows.length) return C.message(body, 'empty', 'Nothing restarted and no configuration changed in this range.');
			onsetLine(body, res);
			// The table draws into a box of its own: it clears what it draws into.
			var box = el('div', 'panel__fill');
			body.appendChild(box);
			fitTable(box, t, { wrap: true, more: span <= 86400000 + 60000 ? 'more' : 'more days', rowPick: function (row) {
				var d = t.details[t.rows.indexOf(row)], on = !!state.change && state.change.label === d.label;
				return { on: on, title: on ? 'Outcomes again' : 'each change in Outcomes, with its server\'s log', pick: function () { pickChange(on ? null : d); } };
			} });
			body.querySelectorAll('tbody tr').forEach(function (tr, i) { tr.title = t.titles[i] + '\n' + tr.title.split('\n').pop(); });
		});
	}

	/* ── analytics ─────────────────────────────────────────────────────── */

	/* Report results by group: each group is one request, over the range and
	   the choices the panels it fills follow. */
	var D = {};

	/* How calls ended, good to bad, bottom up: the stoplight order, so position
	   says what the colour says. Declined is ordinary traffic, fair like an
	   abandon; failed and dropped are faults. */
	var OUTCOME_PARTS = [
		{ name: 'Completed', color: '--ok', explain: 'answered, then hung up normally' },
		{ name: 'Abandoned', color: '--warn', explain: 'the caller hung up before anyone answered' },
		{ name: 'Declined', color: '--warn', explain: 'the callee said no: busy, unavailable, not found, or no answer' },
		{ name: 'Failed', color: '--bad', explain: 'the call could not be put through: nothing answered, a server error (5xx), or refused on credentials (401, 403, 407)' },
		{ name: 'Dropped', color: '--bad', explain: 'a bug stopped relaying the signaling: the call was left half set up or half hung up until it expired, or the caller gave up on an answer that never reached them' }
	];
	var OUTCOME_NAMES = OUTCOME_PARTS.map(function (p) { return p.name.toLowerCase(); });

	/* One line per server for a per-minute sample reading (platform.heap,
	   platform.cpu), drawn on the call charts' own buckets so every Traffic
	   tab shares a time axis. A gap is a bucket with no sample, not a zero. */
	function perServer(report, what) {
		return function (body) {
			if (!RIGHTS.platform) return C.message(body, 'empty', what + ' are not in your grant.');
			guard(D.traffic && D.traffic[report], body, function (res) {
				var calls = D.traffic['calls.by-outcome'];
				var buckets = rowsOf(calls).map(function (r) { return r[0]; });
				var byServer = {};
				res.rows.forEach(function (r) { (byServer[r[1]] = byServer[r[1]] || {})[r[0]] = r[2]; });
				var series = Object.keys(byServer).sort().map(function (server) {
					return { name: server, values: buckets.map(function (b) { return [b, b in byServer[server] ? byServer[server][b] : null]; }) };
				});
				if (!series.length) return C.message(body, 'empty', 'No server samples in this range.');
				// a server's name narrows the board to it, as the Servers list does
				C.multiLine(body, series, mergeOpts({ pct: true, colors: LINE_COLORS(), seriesPicked: state.server,
					seriesTitle: function (n) { return 'Traffic and Operations for ' + n + ' only'; },
					seriesPick: function (n) { choose({ server: state.server === n ? null : n }); } }, calls ? bucketPick(calls) : {}));
			});
		};
	}

	/* Traffic › Queues: a line per queue, the most callers it held waiting in
	   each bucket across every server, on the call charts' own buckets. Every
	   queue the queue app runs gets its line, idle or not: a flat line under
	   its name says "nobody waited" faster than a sentence. A bucket the queue
	   app reported nothing for held nobody, so it reads 0, not a gap. */
	function drawQueueDepth(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'Queues are not in your grant.');
		guard(D.traffic && D.traffic['queues.depth'], body, function (res) {
			var calls = D.traffic['calls.by-outcome'];
			var buckets = rowsOf(calls).map(function (r) { return r[0]; });
			var byQueue = {}, best = null;
			var running = !remoteScope() && lastOps && lastOps.queuedNow && lastOps.queuedNow.names;
			(running || []).forEach(function (name) { byQueue[name] = {}; });
			res.rows.forEach(function (r) {
				(byQueue[r[1]] = byQueue[r[1]] || {})[r[0]] = r[2];
				if (!best || r[2] > best[2]) best = r;
			});
			P.traffic.sub.textContent = best ? 'busiest: ' + best[1] + ', ' + C.fmt(best[2]) + ' waiting · ' + when(best[0]) : 'no caller waited';
			var series = Object.keys(byQueue).sort().map(function (queue) {
				return { name: queue, values: buckets.map(function (b) { return [b, byQueue[queue][b] || 0]; }) };
			});
			if (!series.length) return C.message(body, 'empty', 'No queue application is running.');
			C.multiLine(body, series, mergeOpts({ colors: LINE_COLORS() }, calls ? bucketPick(calls) : {}));
		});
	}

	/* "busiest: Thu 00:00 · 28 calls", the bucket with the most calls started,
	   in the viewer's zone, as the report's buckets already are. */
	function busiest(res) {
		var best = null, most = 0;
		res.rows.forEach(function (r) {
			var n = 0;
			for (var i = 1; i < r.length; i++) n += r[i] || 0;
			if (n > most) { most = n; best = r[0]; }
		});
		if (!best) return 'no calls in this range';
		return 'busiest: ' + when(best) + ' · ' + C.fmt(most) + (most === 1 ? ' call' : ' calls');
	}

	/* "Thu 10/08 14:00" for a bucket with a time, "Thu 10/08" for a day:
	   buckets are already in the viewer's zone. */
	function when(bucket) {
		var m = /^(\d{4})-(\d{2})-(\d{2})(?: (\d{2}:\d{2}))?$/.exec(bucket);
		if (!m) return bucket;
		return ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'][new Date(+m[1], +m[2] - 1, +m[3]).getDay()] + ' ' + m[2] + '/'
			+ m[3] + (m[4] ? ' ' + m[4] : '');
	}

	/* The reports each group asks for. Individual calls only while their tab
	   is open: a request for them is audited as someone looking at calls,
	   which a hidden tab is not. */
	var GROUPS = {
		base: function () {
			return { r: ['calls.summary', 'outcomes.summary', 'duration.summary', 'risk.summary'], q: rangeQuery() + scopeQuery() };
		},
		/* Outcomes follows the chosen server; the headline tiles (base) do not. */
		outcomes: function () {
			return { r: ['outcomes.ended', 'outcomes.usual', 'outcomes.daily', 'outcomes.by-application'],
				q: windowQuery() + scopeQuery() + serverQuery() };
		},
		/* Every domain's servers, so the Servers panel can offer each domain. */
		servers: function () {
			return { r: RIGHTS.platform ? ['platform.latest', 'platform.servers', 'platform.headroom'] : [], q: rangeQuery() };
		},
		traffic: function () {
			var r = ['calls.by-outcome', 'calls.concurrent', 'calls.heatmap'];
			if (RIGHTS.platform) r.push('platform.heap', 'platform.cpu', 'queues.depth');
			return { r: r, q: rangeQuery() + scopeQuery() + (state.server ? '&server=' + encodeURIComponent(state.server) : '') };
		},
		ops: function () {
			var r = RIGHTS.platform ? ['changes', 'ops.trunks'] : [];
			if (RIGHTS.platform && !liveFeed()) r.push('ops.issues');
			return { r: r, q: sliceQuery() + scopeQuery() + serverQuery() };
		},
		apps: function () {
			return { r: ['calls.by-application', 'duration.bands', 'health.coverage', 'calls.causes', 'calls.peers'],
				q: windowQuery() + scopeQuery() + serverQuery() + (state.outcome ? '&outcome=' + state.outcome : '') };
		},
		calls: function () {
			// the share is always read: the Watched tab's mark comes from it
			var r = ['highrisk.by-band', 'risk.daily', 'highrisk.rate'];
			if (P.risk && P.risk.current === 'flagged') r.push('highrisk.by-application');
			if (P.risk && P.risk.current === 'list' && RIGHTS.content) r.push('calls.list');
			return { r: r, q: windowQuery() + scopeQuery() + serverQuery() + (state.outcome ? '&outcome=' + state.outcome : '')
				+ (state.app ? '&app=' + encodeURIComponent(state.app) : '')
				+ (state.cause ? '&cause=' + encodeURIComponent(state.cause) : '')
				+ (state.peer ? '&peer=' + encodeURIComponent(state.peer) : '')
				+ (state.length ? '&length=' + encodeURIComponent(state.length) : '')
				+ (riskBand ? '&band=' + riskBand : ''),
				// encoded: a header carries Latin-1 only, and a search may be any text
				headers: state.number ? { 'X-Blade-Number': encodeURIComponent(state.number) } : null };
		}
	};
	/* The panels each group fills. */
	var DRAWS = { base: [], outcomes: ['outcomes'], servers: ['cluster', 'apps'], traffic: ['traffic'], ops: ['ops'], apps: ['apps', 'ops'], calls: ['risk'] };

	var seq = {}, baseAsked = null;
	function loadGroup(name) {
		var g = GROUPS[name]();
		if (!g.r.length) { D[name] = {}; DRAWS[name].forEach(function (k) { P[k].draw(); }); return Promise.resolve(); }
		var n = seq[name] = (seq[name] || 0) + 1;
		/* A new range relabels the tiles at once; until its numbers come, the
		   old range's would read as the new one's ("0 calls · last 30 days"). */
		if (name === 'base' && baseAsked !== null && baseAsked !== g.q) {
			['calls', 'answered', 'duration', 'flagged'].forEach(function (id) { kpi(id, '…', ''); });
		}
		if (name === 'base') baseAsked = g.q;
		return getJson('data?r=' + g.r.join(',') + g.q + '&tz=' + encodeURIComponent(R.zone()), g.headers).then(function (d) {
			if (n !== seq[name]) return;   // a newer choice asked again
			D[name] = d;
			if (name === 'base') baseKpis(d);
			if (name === 'servers') serverKpis();
			DRAWS[name].forEach(function (k) { P[k].draw(); });
		});
	}

	function baseKpis(d) {
		var cs = d['calls.summary'], os = d['outcomes.summary'], ds = d['duration.summary'], rs = d['risk.summary'];
		kpi('calls', cell(cs, 'calls'), state.range === 'custom' ? '' : C.fmt(cell(cs, 'today')) + ' today');
		var started = cell(os, 'started'), answered = cell(os, 'answered');
		kpi('answered', answered, (started ? Math.round(100 * answered / started) + '% of ' + C.fmt(started) + ' started'
			: 'none started') + ' · ' + C.fmt(cell(os, 'lost')) + ' lost');
		var med = cell(ds, 'median');
		kpi('duration', clock(med), med == null ? '' : 'average ' + clock(cell(ds, 'average')) + ' · longest ' + clock(cell(ds, 'longest')));
		var flagged = cell(rs, 'calls flagged');
		// the definition goes on hover: the line was cut off at "held at susp…"
		kpi('flagged', flagged, 'of ' + C.fmt(cell(rs, 'calls assessed')) + ' assessed', flagged > 0);
		kpiEls.flagged.tile.title = 'Flagged: a call held at suspect, the highest risk band.';
	}

	function loadAnalytics() {
		return Promise.all(Object.keys(GROUPS).map(loadGroup)).then(function () {
			// The clock beside it says the time; the refresh time is on hover only.
			setStatus('', 'live');
			statusEl.title = 'Analytics refreshed at ' + R.time(Date.now(), { hour: '2-digit', minute: '2-digit', second: '2-digit' });
		}).catch(function (e) { if (e.message !== 'auth') setStatus('err', 'analytics failed'); });
	}

	/* Live re-reads the last hour often, a range of days each minute, and a
	   custom range never: it does not move. */
	var analyticsTimer = null;
	function scheduleAnalytics() {
		clearInterval(analyticsTimer);
		if (state.range === 'custom') return;
		analyticsTimer = setInterval(loadAnalytics, isLive() ? Math.min(ANALYTICS_MS, LIVE_ANALYTICS_MS) : ANALYTICS_MS);
	}

	/* ── the network map ── */

	/* /network, read on the live cycle while its tab shows; the zoomed place
	   is kept across refreshes so a refresh does not throw the viewer out. */
	var lastNetwork = null, netAtlases = { us: null, world: null }, netAtlasLoading = false, netZoomed = null;
	/* When /network was read: its readings are judged as of then. Judged at
	   Date.now(), a copy read 30 s earlier made every balancer look as if it
	   had stopped pinging (rig 2026-11-30, "engine1, engine2's balancer
	   stopped pinging 1 min ago" while both pinged every 10 s). */
	var lastNetworkAt = 0;
	/* The viewer's zoom and position on the whole map ({ x, y, k }), kept across refreshes. */
	var netView = null;
	/* Whether the box of what is not on the map is unfolded, kept across refreshes. */
	var netUnknownOpen = true;
	/* The server the map last zoomed for. Choosing a server in Servers zooms
	   the map to its site once; the viewer may zoom elsewhere after that. */
	var netZoomedFor = null, netSiteFor = null;

	/* The site a server is listed under in the dashboard settings. */
	function siteOfServer(server) {
		var site = lastNetwork && (lastNetwork.sites || []).filter(function (s) { return (s.servers || []).indexOf(server) >= 0; })[0];
		return site ? site.name : null;
	}

	function loadNetwork() {
		if (!RIGHTS.platform || remoteScope()) return Promise.resolve();
		return getJson('network').then(function (n) {
			lastNetwork = n;
			lastNetworkAt = Date.now();
			if (P.traffic.current === 'network') P.traffic.draw();
		});
	}

	function drawNetwork(body) {
		if (!RIGHTS.platform) return C.message(body, 'empty', 'The network map is not in your grant.');
		if (remoteScope()) return C.message(body, 'empty', 'Map covers this domain only.', 'The network map shows this domain. Choose it in Status.');
		if (!lastNetwork) { C.message(body, 'empty', 'Loading…'); loadNetwork().catch(function () {}); return; }
		if (lastNetwork.error) return C.message(body, 'error', lastNetwork.error);
		if (!lastNetwork.sites || !lastNetwork.sites.length) {
			return C.message(body, 'empty', 'No sites configured.', 'Add them under "sites" in the dashboard settings.');
		}
		if (!window.topojson) return C.message(body, 'error', 'Map files missing (/blade/portal/lib/vendor/topojson-client.min.js).');
		if (!netAtlases.us || !netAtlases.world) {
			C.message(body, 'empty', 'Loading map…');
			if (!netAtlasLoading) {
				netAtlasLoading = true;
				Promise.all([getJson('/blade/portal/lib/vendor/states-albers-10m.json'), getJson('/blade/portal/lib/vendor/land-110m.json')]).then(function (a) {
					netAtlases = { us: a[0], world: a[1] };
					if (P.traffic.current === 'network') P.traffic.draw();
				}).catch(function (e) { netAtlasLoading = false; C.message(body, 'error', 'Map atlas: ' + (e.message || e)); });
			}
			return;
		}
		var model = window.BladeNetwork.model(lastNetwork, lastNodes, lastNetworkAt || Date.now());
		var trouble = model.sites.filter(function (s) { return s.state === 'down' || s.state === 'warn'; })
			.sort(function (a, b) { return window.BladeNetwork.rank(b.state) - window.BladeNetwork.rank(a.state); });
		/* With a server chosen, the map is zoomed to its site: the line speaks
		   for that site alone. */
		var mine = state.server && model.sites.filter(function (s) { return s.name === siteOfServer(state.server); })[0];
		var word = function (s) { return s.state === 'down' ? 'down' : s.state === 'warn' ? 'trouble' : 'working'; };
		P.traffic.sub.textContent = mine ? state.server + ' is at ' + mine.name + ' · ' + word(mine) + (mine.summary ? ' · ' + mine.summary : '')
			: trouble.length ? word(trouble[0]) + ': ' + trouble[0].name + ' · ' + trouble[0].summary
			: 'every site working · refusals over the last ' + lastNetwork.windowMinutes + ' min';
		var unplaced = lastNetwork.unplaced || {};
		/* What the dashboard located is on the map now; the lists keep only
		   what is still nowhere. */
		var nowhere = function (address) { return !model.placed[window.BladeNetwork.hostOf(address)]; };
		var origins = (unplaced.origins || []).filter(function (o) { return nowhere(o.origin); });
		var failures = (unplaced.failures || []).filter(function (f) { return nowhere(f.server); });
		var remotes = (unplaced.remotes || []).filter(function (r) { return nowhere(r.remote); });
		var uris = {};
		(unplaced.endpoints || []).forEach(function (e) { uris[e.name] = e.uri; });
		var endpoints = window.BladeNetwork.endpointMembers(unplaced, Date.now())
			.filter(function (m) { return nowhere(uris[m.label] || m.label); });
		var noCoords = model.sites.filter(function (s) { return s.lat == null || s.lon == null; });
		/* What is not on the map, each linked to the setting that would place
		   it: a balancer endpoint to its site (or to itself, for a site), and
		   anything else to the dashboard's own sites, where an address is
		   given to a site. */
		var raw = {};
		(unplaced.endpoints || []).forEach(function (e) { raw[e.name] = raw[e.name] || e; });
		var fix = function (application, path) { var l = L.to('config', { application: application, path: path }); return l || {}; };
		var mine = function (path) { return fix('blade-dashboard', path || 'sites'); };
		/* A balancer endpoint is placed by its site, so the site is what is
		   listed: one row per site, in the worst of its endpoints' states. An
		   endpoint with no site is listed itself. */
		var unknown = [], bySite = {};
		/* Each row carries a model site, so it opens its diagram as a place does. */
		var row = function (label, state, why, l, members) {
			return { label: label, state: state, title: why, href: l.href, target: l.target,
				site: { name: label, state: state, members: members || [] } };
		};
		var endpointMember = {};
		endpoints.forEach(function (m) { endpointMember[m.label] = { label: m.label, state: m.state, note: m.note, kind: 'sip' }; });
		endpoints.forEach(function (m) {
			var e = raw[m.label] || {};
			var line = m.label + ' (' + m.note + ')' + (uris[m.label] ? ' · ' + uris[m.label] : '');
			if (!e.site) {
				unknown.push(row(m.label, m.state, 'Balancer endpoint with no site.\n' + line, fix(e.config || 'proxy-balancer', e.fix), [endpointMember[m.label]]));
				return;
			}
			var key = (e.config || 'proxy-balancer') + '|' + e.site, s = bySite[key];
			if (!s) {
				s = bySite[key] = row(e.site, m.state, 'Balancer site with no coordinates.', fix(e.config || 'proxy-balancer', e.fix), []);
				unknown.push(s);
			}
			s.state = s.site.state = window.BladeNetwork.rank(m.state) > window.BladeNetwork.rank(s.state) ? m.state : s.state;
			s.site.members.push(endpointMember[m.label]);
			s.title += '\n' + line;
		});
		origins.forEach(function (o) {
			unknown.push(row(o.origin, 'up', 'Calls arrive from this address: ' + o.calls + (o.calls === 1 ? ' call' : ' calls')
				+ '.\nGive it to a site in the dashboard settings.', mine(),
				[{ label: o.origin, state: 'up', note: o.calls + (o.calls === 1 ? ' call' : ' calls') + ' arriving', kind: 'sip' }]));
		});
		failures.forEach(function (f) {
			var refused = 'refused ' + f.calls + ' × ' + f.status + (f.meaning ? ' ' + f.meaning : '') + (f.reason ? ' "' + f.reason + '"' : '');
			unknown.push(row(f.server, f.kind === 'failing' ? 'down' : 'warn', refused + '.\nGive it to a site in the dashboard settings.', mine(),
				[{ label: f.server, state: f.kind === 'failing' ? 'down' : 'warn', note: refused, kind: 'sip' }]));
		});
		remotes.forEach(function (r) {
			unknown.push(row(r.kind + ' ' + r.remote, 'warn', r.failures + ' of ' + r.calls + ' failed.\nGive it to a site in the dashboard settings.', mine(),
				[{ label: r.kind + ' ' + r.remote, state: 'warn', note: r.failures + ' of ' + r.calls + ' failed', kind: 'remote' }]));
		});
		noCoords.forEach(function (s) {
			var u = row(s.name, s.state, 'Site with no coordinates in the dashboard settings.', mine());
			u.site = s;
			unknown.push(u);
		});
		if (lastNetwork.analyticsError) {
			var u = row('Call data unavailable', 'down', lastNetwork.analyticsError, {});
			delete u.site;
			unknown.push(u);
		}
		var jump;
		if (state.server !== netZoomedFor) {
			jump = state.server ? siteOfServer(state.server) : (netZoomedFor ? (state.site ? state.site.split(' + ')[0] : null) : undefined);
			netZoomedFor = state.server;
		}
		/* A site let go of from its chip zooms the map out again. */
		if (state.site !== netSiteFor) {
			if (!state.site && netSiteFor && !state.server) jump = null;
			netSiteFor = state.site;
		}
		C.networkMap(body, netAtlases, model, {
			zoomed: netZoomed, onZoom: function (k) { netZoomed = k; }, 			// DB-IP's licence (CC BY 4.0) asks for this wherever its data is shown.
			credit: model.locatedBy.some(function (f) { return /^db-ip/.test(f); }) ? 'IP geolocation by DB-IP' : null,
			view: netView, onView: function (v) { netView = v; },
			unknown: unknown, unknownOpen: netUnknownOpen, onUnknown: function (open) { netUnknownOpen = open; },
			zoomSite: jump, focus: state.server,
			onServer: function (name) { choose({ server: state.server === name ? null : name }); },
			peer: state.peer, onPeer: function (host) { if (host) P.apps.select('peers'); choose({ peer: host }); },
			bus: state.bus, onBus: function (name) { if (name) P.ops.select('issues'); choose({ bus: name }); },
			/* A site with our servers is a choice the panels after Traffic follow;
			   zooming out lets it go. A site running none of ours only zooms. */
			onSite: function (names) {
				if (!names) { if (state.site) choose({ site: null }); return; }
				// Only the sites at that place that run our servers: they are what the panels follow.
				var ourSites = (lastNetwork.sites || []).filter(function (s) { return names.indexOf(s.name) >= 0 && (s.servers || []).length; });
				var key = ourSites.map(function (s) { return s.name; }).join(' + ') || null, ours = !!key;
				netSiteFor = ours ? key : state.site;
				if (ours && state.site !== key) choose({ site: key });
				else if (!ours && state.site) choose({ site: null });
			}
		});
	}

	/* ── panel definitions ─────────────────────────────────────────────── */

	var P = {};

	function buildPanels() {
		P.cluster = new Panel('cluster', 'Status', 'platform', false);
		P.cluster.setViews([
			{ key: 'servers', label: 'Servers', live: isLive,
				sub: function () { return isLive() ? 'click one to narrow' : 'peaks in the range'; }, tip: 'Click a server to narrow Traffic and Operations to it',
				draw: drawServers, status: serversStatus },
			{ key: 'jdbc', label: 'JDBC', live: true, sub: 'connection pools', draw: drawJdbc, status: jdbcStatus },
			{ key: 'bus', label: 'Bus', live: true, sub: 'is the data arriving',
				tip: 'Whether the board can be trusted: how fresh the stored events are, each subscription\'s backlog, and the events the bus parked',
				draw: drawBus, status: busStatus, fetch: function () { loadBus().catch(function () {}); } },
			{ key: 'headroom', label: 'Headroom', sub: 'busiest minute against capacity',
				tip: 'Each server\'s busiest minute in the range (new calls a second, calls held at once, heap, CPU) against what it was measured to carry',
				draw: drawHeadroom, status: headroomStatus },
			{ key: 'apps', label: 'Apps', live: true, sub: 'deployed and current',
				tip: 'Each application\'s WebLogic state and framework build on each server, and each server\'s metaspace: when a restart would free what redeploys left behind',
				draw: drawApps, status: appsStatus, fetch: function () { loadApps().catch(function () {}); } }
		]);
		P.cluster.showRange = function () {
			Panel.prototype.showRange.call(this);
			var v = this.view();
			if (v && v.key === 'servers' && !isLive()) { this.range.hidden = false; this.range.textContent = rangePhrase(); }
		};

		P.traffic = new Panel('traffic', 'Traffic', 'calls', true, ['server']);
		P.traffic.setViews([
			{ key: 'network', label: 'Network', sub: 'sites and routes', live: true, first: true, draw: drawNetwork, status: networkStatus,
				fetch: function () { loadNetwork().catch(function () {}); } },
			{ key: 'calls', label: 'Calls', sub: 'click a time to narrow', tip: 'Click a time to narrow Operations to it', draw: function (body) {
				guard(D.traffic && D.traffic['calls.by-outcome'], body, function (res) {
					P.traffic.sub.textContent = busiest(res);
					C.stackBar(body, res.rows, mergeOpts({ parts: OUTCOME_PARTS, empty: 'No call ended in this range.' }, bucketPick(res)));
				});
			} },
			{ key: 'sessions', label: 'Sessions', sub: 'peak concurrent calls', draw: function (body) {
				guard(D.traffic && D.traffic['calls.concurrent'], body, function (res) {
					var best = res.rows.reduce(function (b, r) { return r[1] > b[1] ? r : b; }, ['', 0]);
					P.traffic.sub.textContent = best[1] ? 'peak ' + C.fmt(best[1]) + ' · ' + when(best[0]) : 'no calls in this range';
					if (!best[1]) return C.message(body, 'empty', 'No call in this range.');
					C.line(body, res.rows, mergeOpts({ name: 'peak', endLabel: false }, bucketPick(res)));
				});
			} },
			{ key: 'queues', label: 'Queues', sub: 'most waiting per queue', tip: 'Callers waiting in the queue app, every server added up; click a time to narrow Operations to it', draw: drawQueueDepth },
			{ key: 'heap', label: 'Heap', sub: 'highest per server', draw: perServer('platform.heap', 'Heap readings') },
			{ key: 'cpu', label: 'CPU', sub: 'busiest minute per server', draw: perServer('platform.cpu', 'CPU readings') },
			{ key: 'when', label: 'When', sub: 'weekday × hour', tip: 'Click an hour to narrow Operations to every such hour in the range', draw: function (body) {
				guard(D.traffic && D.traffic['calls.heatmap'], body, function (res) {
					var s = state.slice;
					C.heatmap(body, res.rows, { empty: 'No call started in this range.',
						pick: function (r) {
							var dow = WEEKDAYS.indexOf(r[0]) + 1;
							choose({ slice: s && s.dow === dow && s.hod === +r[1] ? null : { dow: dow, hod: +r[1] } });
						},
						picked: s && s.dow ? [WEEKDAYS[s.dow - 1], s.hod] : null
					});
				});
			} }
		]);

		P.ops = new Panel('ops', 'Operations', null, true, ['server', 'site', 'slice', 'bus']);
		P.ops.setViews([
			{ key: 'issues', label: 'Issues', live: liveFeed,
				sub: function () { return liveFeed() ? 'open now' : 'open at the end of the range'; }, tip: 'An issue stays until it is cleared', draw: drawIssues, status: issuesStatus },
			{ key: 'trunks', label: 'Trunks', sub: 'down or failing often first',
				tip: 'Each trunk a gateway registers: its state and since when, how often it registered and failed in the range, and its last failure in words', draw: drawTrunks, status: trunksStatus },
			{ key: 'changes', label: 'Changes', sub: 'newest first', tip: 'Restarts and configuration changes; hover a row for each one and its time', draw: drawChanges }
		]);
		/* Operations narrowed to a time shows that time, not the whole range. */
		P.ops.showRange = function () {
			Panel.prototype.showRange.call(this);
			var v = this.view();
			var live = v && (typeof v.live === 'function' ? v.live() : v.live);
			if (state.slice && !live) this.range.hidden = true;
		};

		P.outcomes = new Panel('outcomes', 'Outcomes', 'outcomes', true, ['server', 'site', 'event', 'parked', 'change']);
		P.outcomes.setViews([
			{ key: 'ended', label: 'Ended', sub: 'click one to narrow', tip: 'Each call counted once. Click an outcome to narrow Applications and Calls to it', status: endedStatus, draw: function (body) {
				guard(D.outcomes && D.outcomes['outcomes.ended'], body, function (res) {
					var by = {};
					res.rows.forEach(function (r) { by[r[0]] = r[1] || 0; });
					var total = Object.keys(by).reduce(function (n, k) { return n + by[k]; }, 0);
					if (!total) return C.message(body, 'empty', 'No call ended in this range.');
					var rows = OUTCOME_PARTS.map(function (p) { return [p.name, by[p.name.toLowerCase()] || 0, p]; });
					/* The same window one to four weeks back: "usually 2%". A bad
					   outcome well above its usual share says UNUSUAL. */
					var usual = {};
					((D.outcomes['outcomes.usual'] || {}).rows || []).forEach(function (r) { if (r[1] != null) usual[r[0]] = r[1]; });
					var unusual = function (r) {
						var o = r[0].toLowerCase(), u = usual[o], share = 100 * r[1] / total;
						return u != null && (o === 'failed' || o === 'dropped' || o === 'declined' || o === 'abandoned')
							&& share >= 2 * u + 5;
					};
					C.hbar(body, rows, { valueWidth: Object.keys(usual).length ? 200 : 90,
						pick: function (r) {
							var o = r[0].toLowerCase();
							choose({ outcome: state.outcome === o ? null : o });
						},
						picked: state.outcome ? state.outcome.charAt(0).toUpperCase() + state.outcome.slice(1) : null,
						value: function (r) {
							var u = usual[r[0].toLowerCase()];
							return C.fmt(r[1]) + ' · ' + Math.round(100 * r[1] / total) + '%'
								+ (u != null ? ' · usual ' + Math.round(u) + '%' : '') + (unusual(r) ? ' · UNUSUAL' : '');
						},
						color: function (r) { return r[2].color; },
						title: function (r) {
							var u = usual[r[0].toLowerCase()];
							return r[0] + ': ' + C.fmt(r[1]) + '\n' + r[2].explain
								+ (u != null ? '\nUsually ' + u + '%: the same hours of the same weekday, over the four weeks before' : '')
								+ '\nClick: Applications and Calls for these calls only';
						} });
				});
			} },
			{ key: 'daily', label: 'Over time', sub: 'how calls ended', draw: function (body) {
				guard(D.outcomes && D.outcomes['outcomes.daily'], body, function (res) {
					// Five flat lines at zero say nothing: say why it is empty.
					if (!res.rows.some(function (r) { return r.slice(1).some(function (v) { return +v; }); })) return C.message(body, 'empty', 'No call ended in this range.');
					C.multiLine(body, seriesOf(res, OUTCOME_NAMES),
						{ colors: OUTCOME_PARTS.map(function (p) { return C.token(p.color); }), endTotal: true,
							// an outcome's name narrows Applications and Calls to it, as Ended does
							seriesPicked: state.outcome, seriesTitle: function (o) { return 'Applications and Calls for ' + o + ' calls only'; },
							seriesPick: function (o) { choose({ outcome: state.outcome === o ? null : o }); } });
				});
			} },
			{ key: 'apps', label: 'By application', sub: 'per application', status: byAppStatus, draw: function (body) {
				guard(D.outcomes && D.outcomes['outcomes.by-application'], body, function (res) { fitTable(body, res, { rowPick: appPick }); });
			} },
			{ key: 'problem', label: 'Problem', narrow: false, remember: false,
				sub: function () { return state.event || state.parked || state.change ? 'chosen in Operations' : state.server ? 'open on ' + state.server : state.site ? 'open on ' + state.site : 'click an issue in Operations'; },
				tip: 'The Operations row you clicked, in full, and where to look next', draw: drawProblem }
		]);

		P.apps = new Panel('apps', 'Applications', 'health', true, ['server', 'site', 'event', 'outcome']);
		P.apps.setViews([
			{ key: 'calls', label: 'Calls', sub: 'click one to narrow', tip: 'A call through two applications counts for each. Click an application to narrow Calls to it', draw: function (body) {
				guard(D.apps && D.apps['calls.by-application'], body, function (res) {
					C.hbar(body, res.rows, { limit: 8,
						pick: function (r) { choose({ app: state.app === r[0] ? null : r[0] }); },
						picked: state.app,
						title: function (r) { return r[0] + ': ' + C.fmt(r[1]) + ' calls\nClick: the Calls panel for ' + r[0] + "'s calls only"; } });
				});
			} },
			{ key: 'causes', label: 'Causes', sub: 'click one to narrow', tip: 'What the flight recorder found on the calls that went wrong, grouped by cause, most calls first. Click a cause to narrow Calls to it', draw: drawCauses, status: causesStatus },
			{ key: 'peers', label: 'Downstream', sub: 'click one to narrow', tip: 'Each server the calls were sent to that the flight recorder found failing them, most calls first. Click one to narrow Calls to its calls', draw: drawPeers },
			{ key: 'length', label: 'Length', sub: 'click one to narrow', draw: function (body) {
				// a length narrows Calls to the calls that lasted it, as an application does
				guard(D.apps && D.apps['duration.bands'], body, function (res) {
					// Six bars at zero say nothing: say the range is empty, as the others do.
					C.hbar(body, res.rows.some(function (r) { return +r[1]; }) ? res.rows : [], { empty: 'No call ended in this range.', labelWidth: 80,
						pick: function (r) { choose({ length: state.length === r[0] ? null : r[0] }); }, picked: state.length });
				});
			} },
			{ key: 'gaps', label: 'Gaps', sub: 'events never sent', tip: 'Lifecycle events each application never sends, over the calls shown', status: gapsStatus, draw: function (body) {
				guard(D.apps && D.apps['health.coverage'], body, function (res) {
					fitTable(body, pick(res, ['application', 'calls', 'gaps']), { rowPick: appPick });
				});
			} }
		]);

		P.risk = new Panel('risk', 'Calls', 'risk', true, ['server', 'site', 'event', 'outcome', 'app', 'cause', 'peer', 'length', 'number']);
		P.risk.setViews([
			{ key: 'list', label: 'Calls', sub: '↗ opens Trace', tip: 'Newest first. The arrow after a failed or dropped call opens what the flight recorder kept of it in Trace', fetch: function () { loadGroup('calls'); },
				draw: function (body) {
					if (!RIGHTS.content) return C.message(body, 'empty', 'Reading individual calls is not in your access.');
					/* The flight recorder keeps a trace of every failed and dropped call. */
					if ((state.outcome === 'failed' || state.outcome === 'dropped') && L.has('recorded')) {
						var rec = L.to('recorded', { since: rangeStart() });
						var a = el('a', 'panel__link', 'Their traces, as the flight recorder kept them, in Trace ↗');
						a.href = rec.href; a.target = rec.target;
						body.appendChild(a);
					}
					/* What a complaint or a log gives: a caller's number, a call's id
					   from a log line ([485C63D4:…]), a SIP address, a GUCID, the
					   address a call came from. Calls narrows to what it finds in the
					   range. Kept out of the address. */
					var find = el('form', 'find');
					var input = el('input', 'find__input');
					input.type = 'search'; input.placeholder = 'Find a call: X-Vorpal-ID, a number, or any session key';
					input.title = 'An X-Vorpal-ID from the list or a log line (485C63D4), or the value of any session key the applications record: '
						+ 'a phone number however written (+1 646 555 0100), part of a SIP address, a GUCID, the address a call came from (10.1.1.211).';
					input.setAttribute('aria-label', 'Find calls by X-Vorpal-ID or session key');
					input.autocomplete = 'off';
					if (state.number) input.value = state.number;
					find.appendChild(input);
					find.addEventListener('submit', function (e) {
						e.preventDefault();
						var s = input.value.trim(), digits = s.replace(/[^0-9]/g, '');
						var numeric = /^[-+().\s0-9]*$/.test(s);
						choose({ number: s.length >= 3 && (!numeric || digits.length >= 4) ? s : null });
					});
					body.appendChild(find);
					if (riskBand) {
						var only = body.appendChild(el('p', 'busd__line', 'Only calls that reached ' + riskBand + '. '));
						only.appendChild(chooser('every band', 'every band again', function () { riskBand = null; loadGroup('calls'); }));
					}
					// The table draws into a box of its own: it clears what it draws into.
					var box = el('div', 'panel__fill');
					body.appendChild(box);
					if (callShown) return drawCallEvents(box, callShown);
					guard(D.calls && D.calls['calls.list'], box, function (res) {
						if (!res.rows.length) {
							C.message(box, 'empty', state.number ? 'No call in this range matches ' + searchWords(state.number) + '.' : 'No call in this range.');
							// said here, so the panel's own "Narrowed to" line does not replace it
							if (state.number) box.querySelector('.empty').appendChild(el('span', 'empty__why',
								'Widen the range to look further back. A number is found only for applications that record it, by a session selector. Let go of it (✕) to see every call.'));
							return;
						}
						var at = res.columns.indexOf('started'), len = res.columns.indexOf('length'), band = res.columns.indexOf('worst band');
						var shortened = { columns: res.columns, rows: res.rows.map(function (r) {
							var c = r.slice();
							// "2026-11-18 09:16:06" reads as "11/18 09:16": the range already says the year.
							if (at >= 0) c[at] = stampText(c[at]);
							// No band: the call was never assessed, which a blank would hide.
							if (band >= 0 && c[band] == null) c[band] = 'not assessed';
							// A length in seconds reads as a clock, as the median call does: 374021 is 103:53:41.
							if (len >= 0 && typeof c[len] === 'number') c[len] = clock(c[len]);
							return c;
						}) };
						/* Trace has a call only if the flight recorder kept it, and it
						   keeps the calls that went wrong: a completed call's arrow
						   would open an empty page. */
						var oc = res.columns.indexOf('outcome');
						fitTable(box, shortened, { wrap: true, rowOpen: function (row) {
							return oc < 0 || row[oc] === 'failed' || row[oc] === 'dropped' ? L.to('call', { call: row[0] }) : null;
						}, rowPick: function (row) {
							// every call opens here, event by event: Calls is the last panel
							return { on: false, title: 'the call event by event', pick: function () { callShown = { id: row[0], row: row, columns: shortened.columns }; P.risk.draw(); } };
						} });
					});
				} },
			{ key: 'bands', label: 'Risk', sub: 'calls by worst band reached', draw: function (body) {
				// a band opens Calls with only the calls that reached it
				guard(D.calls && D.calls['highrisk.by-band'], body, function (res) {
					R.bandList(body, res.rows, { picked: riskBand, pick: function (b) {
						riskBand = riskBand === b ? null : b;
						callShown = null;
						if (riskBand) P.risk.select('list'); else loadGroup('calls');
					} });
				});
			} },
			{ key: 'daily', label: 'Over time', sub: 'calls assessed', draw: function (body) {
				guard(D.calls && D.calls['risk.daily'], body, function (res) {
					// An axis with no bars says nothing: say why it is empty.
					if (!res.rows.some(function (r) { return +r[1]; })) return C.message(body, 'empty', 'No call was assessed in this range.');
					C.bar(body, res.rows);
				});
			} },
			{ key: 'flagged', label: 'Watched', sub: 'share reaching watch or suspect', status: watchedStatus,
				tip: 'What share of assessed calls the fraud score raised to WATCH or SUSPECT. A jump means something changed: a detector misreading a voice, or a fraud run. For the calls themselves, pick a band in Risk',
				fetch: function () { loadGroup('calls'); },
				draw: function (body) {
					/* A share, not a list: at 200,000 calls a day the watched
					   calls run to thousands, and a detector misreading a voice
					   shows as one share rising (highrisk.rate). */
					guard(D.calls && D.calls['highrisk.rate'], body, function (rate) {
						var shown = rate.rows.filter(function (r) { return +r[1]; });
						if (!shown.length) return C.message(body, 'empty', 'No call was assessed in this range.');
						guard(D.calls['highrisk.by-application'], body, function (apps) {
							var usual = rate.rows[0][5];
							body.appendChild(el('p', 'busd__line', usual == null ? 'Too few calls per ' + rate.columns[0] + ' for a usual share.' : 'Usual share: ' + usual + '%.'));
							// a few applications, drawn whole; the hours below take the rest of the room
							C.table(body.appendChild(el('div')), { columns: ['application', 'calls', 'watched', 'share %', 'raised most by'],
								rows: apps.rows.map(function (r) { return [r[0], r[1], r[2], r[3], r[4] || '']; }) }, { rowPick: function (row) {
									return { on: state.app === row[0], title: 'Calls narrowed to ' + row[0], pick: function () { choose({ app: state.app === row[0] ? null : row[0] }); } };
								}, limit: 6 });
							var col = rate.columns[0];
							fitTable(body.appendChild(el('div', 'panel__fill')), { columns: [col, 'calls', 'share %', 'jump'],
								rows: shown.slice().reverse().map(function (r) { return [stampText(r[0]), r[1], r[4], r[6] === 'yes' ? 'jump, usual ' + r[5] + '%' : '']; }) });
						});
					});
				} }
		]);
	}

	/* The call opened in Calls › Calls, shown event by event in its place: page
	   state, { id, row, columns } as the list had it. */
	var callShown = null;
	var callEventsCache = {};

	/* One call as it happened: what the list said of it, then each event its
	   applications published and what the flight recorder found, in order
	   (the call.events report). Calls is the board's last panel, so the call
	   opens in place, with a way back to the list and, when the flight
	   recorder kept it, on to Trace. */
	function drawCallEvents(box, c) {
		var head = box.appendChild(el('div', 'busd'));
		var back = head.appendChild(el('p', 'busd__line'));
		back.appendChild(chooser('‹ all calls', 'the list again', function () { callShown = null; P.risk.draw(); }));
		var said = c.columns.map(function (k, i) { return c.row[i] == null ? null : k + ' ' + c.row[i]; }).filter(Boolean).join(' · ');
		head.appendChild(el('p', 'busd__line', said));
		var trace = L.to('call', { call: c.id });
		var oc = c.columns.indexOf('outcome'), out = oc >= 0 ? c.row[oc] : null;
		if (trace && (out === 'failed' || out === 'dropped')) {
			var a = head.appendChild(el('a', 'evd__link', 'Its trace, as the flight recorder kept it, in Trace ↗'));
			a.href = trace.href; a.target = trace.target;
		}
		var key = c.id + windowQuery();
		var got = callEventsCache[key];
		if (!got) {
			callEventsCache[key] = 'loading';
			getJson('data?r=call.events,call.keys&call=' + encodeURIComponent(c.id) + windowQuery() + scopeQuery() + '&tz=' + encodeURIComponent(R.zone()))
				.then(function (d) {
					callEventsCache[key] = d['call.events'] || { rows: [] };
					callEventsCache[key].keys = d['call.keys'] && d['call.keys'].rows ? d['call.keys'].rows : [];
					if (callShown === c) P.risk.draw();
				},
					function (e) { callEventsCache[key] = { error: String(e.message || e) }; if (callShown === c) P.risk.draw(); });
			head.appendChild(el('p', 'busd__note', 'Reading its events…'));
			return;
		}
		if (got === 'loading') return head.appendChild(el('p', 'busd__note', 'Reading its events…'));
		if (got.error) return head.appendChild(el('p', 'busd__note', got.error));
		/* The session keys it can be found by, before its events: what each
		   application's selectors found on the initial INVITE. */
		if (got.keys && got.keys.length) {
			head.appendChild(el('p', 'busd__note', 'Found by'));
			got.keys.forEach(function (k) {
				var row = head.appendChild(el('div', 'parked__row'));
				row.appendChild(el('span', 'parked__k', k[0]));
				row.appendChild(el('span', 'parked__v', k[1]));
			});
			head.appendChild(el('p', 'busd__note', 'Events'));
		}
		if (!got.rows.length) return head.appendChild(el('p', 'busd__note', 'No event of this call is on record in this range.'));
		got.rows.forEach(function (r) {
			var row = head.appendChild(el('div', 'parked__row'));
			row.appendChild(el('span', 'parked__k', R.time(r[0], { hour: 'numeric', minute: '2-digit', second: '2-digit' })));
			var v = row.appendChild(el('span', 'parked__v', shortType(r[1]) + ' · '));
			if (r[2]) v.appendChild(pickApp(r[2]));
			if (r[3]) v.appendChild(document.createTextNode(' · ' + r[3]));
		});
		// what is missing is the clue: a call no event ended
		var ended = got.rows.some(function (r) { return /completed|abandoned|declined|failed|dropped|ended/i.test(r[1]); });
		if (!ended) head.appendChild(el('p', 'busd__note', 'Nothing after ' + shortType(got.rows[got.rows.length - 1][1])
			+ ': no event says this call ended, so its length runs to when its session was closed.'));
	}

	/* The band chosen under Calls › Risk, which Watched shows alone: page state. */
	var riskBand = null;

	function drawAll() { Object.keys(P).forEach(function (k) { P[k].draw(); }); }

	/* Charts take their colours from the tokens when they draw, so a theme
	   switch redraws them. */
	new MutationObserver(function () { drawAll(); })
		.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });

	/* ── loading ───────────────────────────────────────────────────────── */

	var statusEl = document.getElementById('status'), statusText = document.getElementById('statusText');
	function setStatus(kind, text) { statusEl.className = 'status' + (kind ? ' ' + kind : ''); statusText.textContent = text; }

	function loadHealth() {
		return getJson('health').then(function (r) {
			if (!r || r.error) { kpi('nodes', null, (r && r.error) || 'health failed', true); return; }
			lastNodes = r.nodes || [];
			selfPublishing = r.publishing ? { outcome: r.publishing, via: r.publishingVia } : null;
			var firstCrashes = !crashLog && r.crashes;
			crashLog = r.crashes || null;
			// Changes says which restarts were crashes: drawn again once that is known
			if (firstCrashes && P.ops.current === 'changes') P.ops.draw();
			/* A past range may have drawn before this domain's name was known. */
			var named = r.domain && !localDomain;
			if (r.domain) localDomain = r.domain;
			serverKpis();
			/* Servers over a past range shows this domain's servers as they are
			   now (drawServersPast), so it is drawn again once that is known. */
			if (named || isLive() || P.cluster.current === 'jdbc' || P.cluster.current === 'servers') P.cluster.draw();
			else P.cluster.markTabs();
		});
	}

	/* Servers running and SIP sessions, over the servers in scope. */
	function serverKpis() {
		if (!RIGHTS.platform) return;
		/* Until /health answers (two seconds or more while Node Manager is read),
		   only servers that send samples are known, and a server shut down sends
		   none: the tile read "3 / 3 all running" with two engines down. It keeps
		   the page's "…" meanwhile; kpi(null) would say "n/a". */
		if (!localDomain) return;
		var nodes = visibleServers(), running = 0, trouble = false, byState = {};
		nodes.forEach(function (n) {
			var w = stateWord(n);
			if (w === 'RUNNING') running++;
			else {
				var word = w.toLowerCase().replace(/_/g, ' ').replace(/^shutdown/, 'shut down');
				(byState[word] = byState[word] || []).push(n.server);
				/* Shut down is a choice, and so is anything an admin asked for
				   (stateWord says "(ADMIN)"); anything else not running is not. */
				if (w !== 'SHUTDOWN' && !byAdmin(n)) trouble = true;
			}
		});
		if (!nodes.length) { kpi('nodes', null, remoteScope() ? 'no recent sample' : ''); return; }
		/* "engine1, engine2 shut down": one phrase per state, so it fits the tile. */
		var down = Object.keys(byState).map(function (word) { return byState[word].join(', ') + ' ' + word; });
		kpi('nodes', running + ' / ' + nodes.length, down.length ? down.join(' · ') : 'all running', trouble);
	}

	/* A domain chosen in Servers scopes the whole board, headline numbers
	   included. Remembered per browser. */
	function scopeChanged(value) {
		scope = value; store('domain', scope);
		relinkAll();
		['base', 'traffic', 'ops', 'apps', 'calls'].forEach(function (g) { D[g] = undefined; });
		serverKpis();
		drawAll();
		loadOps().catch(function () {});
		loadNow().catch(function () {});
		loadAnalytics();
	}

	/* Calls up now: Vorpal-IDs some application still holds, from the call
	   rows (calls.now), on the live cycle. The line is the last hour's peak. */
	var callsNow = null, callsPeak = null;
	function loadNow() {
		return getJson('data?r=calls.now' + scopeQuery() + '&tz=' + encodeURIComponent(R.zone())).then(function (d) {
			var n = d && d['calls.now'];
			if (!n || n.error) { kpi('now', null, (n && n.error) ? 'analytics unavailable' : '', true); return; }
			var peak = cell(n, 'peak last hour'), at = cell(n, 'peak at');
			callsNow = cell(n, 'now'); callsPeak = peak;
			kpi('now', cell(n, 'now'), peak ? 'peak ' + C.fmt(peak) + ' at ' + String(at).substring(11, 16) + ' · last hour'
				: 'none in the last hour');
		});
	}

	function loadOps() {
		return getJson('ops').then(function (o) {
			if (!o || o.error) return;
			lastOps = o;
			if (remoteScope()) { kpi('queued', null, 'read live in ' + localDomain + ' only'); }
			else {
				/* Calls waiting in a queue, live from the queue application's gauges;
				   the line is how long the longest of them has waited. */
				var q = o.queuedNow || {};
				if (q.calls == null) kpi('queued', null, q.error ? 'queue reading failed' : 'no queue application running', !!q.error);
				else kpi('queued', q.calls, q.calls ? 'longest waiting ' + clock(q.longestMs / 1000) : 'none waiting');
			}
			if (liveFeed() && P.ops.current !== 'changes') P.ops.draw();
			else P.ops.markTabs();
			// The queue names come with it; the chart may have drawn before they did.
			if (P.traffic.current === 'queues' && !P.traffic.queueNamesDrawn) { P.traffic.queueNamesDrawn = true; P.traffic.draw(); }
		});
	}

	/* The range buttons: Live, the settings' ranges, and Custom, which opens
	   two date pickers read in the board's time zone. */
	function buildRange() {
		var host = document.getElementById('range');
		host.textContent = '';
		var add = function (key, label, title) {
			var b = el('button', state.range === key ? 'on' : '', label);
			b.type = 'button';
			if (title) b.title = title;
			b.addEventListener('click', function () {
				if (key === 'custom') return openCustom(b);
				closeCustom();
				choose({ range: key, from: null, until: null });
			});
			host.appendChild(b);
		};
		add('live', 'Live', 'The last hour, as it happens');
		RANGES.forEach(function (r) { add(r, rangeLabel(r)); });
		add('custom', state.range === 'custom' ? spanText(state.from, state.until - 1) : 'Custom', 'Choose the start and end');
	}

	var customBox = null;
	function closeCustom() { if (customBox) customBox.hidden = true; }

	/* "2026-10-14T08:00" for a datetime-local input, in the board's zone. */
	function pickerValue(ms) {
		var p = {};
		new Intl.DateTimeFormat('en-CA', { timeZone: R.zone(), hourCycle: 'h23', year: 'numeric', month: '2-digit', day: '2-digit',
			hour: '2-digit', minute: '2-digit' }).formatToParts(new Date(ms)).forEach(function (x) { p[x.type] = x.value; });
		return p.year + '-' + p.month + '-' + p.day + 'T' + p.hour + ':' + p.minute;
	}

	function pickerMs(value) {
		var m = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})/.exec(value || '');
		return m ? R.zonedMs(+m[1], +m[2], +m[3], +m[4], +m[5]) : null;
	}

	function openCustom(anchor) {
		if (!customBox) {
			customBox = el('div', 'custom');
			customBox.setAttribute('role', 'dialog');
			customBox.setAttribute('aria-label', 'Custom range');
			var row = function (label, input) { var l = el('label', 'custom__row'); l.appendChild(el('span', '', label)); l.appendChild(input); return l; };
			customBox.from = el('input'); customBox.from.type = 'datetime-local';
			customBox.until = el('input'); customBox.until.type = 'datetime-local';
			customBox.zone = el('div', 'custom__zone');
			customBox.err = el('div', 'custom__err');
			var ok = el('button', 'custom__ok', 'Show this range'); ok.type = 'button';
			var cancel = el('button', 'custom__cancel', 'Cancel'); cancel.type = 'button';
			ok.addEventListener('click', function () {
				var from = pickerMs(customBox.from.value), until = pickerMs(customBox.until.value);
				if (!from || !until || until <= from) { customBox.err.textContent = 'The end must come after the start.'; return; }
				if (from > Date.now()) { customBox.err.textContent = 'The start is in the future.'; return; }
				closeCustom();
				choose({ range: 'custom', from: from, until: Math.min(until, Date.now()) });
			});
			cancel.addEventListener('click', closeCustom);
			customBox.appendChild(row('From', customBox.from));
			customBox.appendChild(row('To', customBox.until));
			customBox.appendChild(customBox.zone);
			customBox.appendChild(customBox.err);
			var buttons = el('div', 'custom__buttons'); buttons.appendChild(cancel); buttons.appendChild(ok);
			customBox.appendChild(buttons);
			document.body.appendChild(customBox);
			document.addEventListener('keydown', function (e) { if (e.key === 'Escape') closeCustom(); });
		}
		var until = state.range === 'custom' ? state.until : Date.now(), from = state.range === 'custom' ? state.from : until - 86400000;
		customBox.from.value = pickerValue(from);
		customBox.until.value = pickerValue(until);
		customBox.zone.textContent = 'Times are ' + R.zone() + ', the zone chosen in the top bar. Long ranges can take a while.';
		customBox.err.textContent = '';
		var r = anchor.getBoundingClientRect();
		customBox.style.left = Math.max(8, Math.min(r.left, window.innerWidth - 320)) + 'px';
		customBox.style.top = (r.bottom + 6) + 'px';
		customBox.hidden = false;
		customBox.from.focus();
	}

	/* The time now in the viewer's zone. Every time on the board is in that
	   zone; the select beside the clock changes it. */
	function tick() {
		document.getElementById('clock').textContent = clockText(Date.now());
	}

	/* A new zone: the live chart's times and every analytics bucket move. */
	function zoneChanged() {
		tick();
		loadNow().catch(function () {});
		Object.keys(GROUPS).forEach(function (g) { D[g] = undefined; });
		buildRange();
		labelRanges();
		drawAll();
		loadAnalytics();
	}

	state = readHash();
	buildPanels();
	if (state.bus) P.ops.select('issues');
	buildKpis();
	buildRange();
	R.zoneSelect(document.getElementById('tz'), zoneChanged);
	drawAll();
	tick();
	setStatus('', 'loading…');
	// The window the apps' "Dashboard" link comes back to.
	if (!window.name) window.name = 'blade-dashboard';
	// Links appear once the apps' declarations are in.
	L.load().then(drawAll, function () {});
	window.addEventListener('hashchange', function () { apply(readHash()); });
	var live = function () {
		loadHealth().catch(function () {}); loadOps().catch(function () {}); loadNow().catch(function () {});
		if (P.traffic.current === 'network') loadNetwork().catch(function () {});
		if (P.cluster.current === 'bus') loadBus().catch(function () {});
		if (P.cluster.current === 'apps') loadApps().catch(function () {});
		// the other tabs' marks: read twice a minute whatever tab is showing
		if (P.cluster.current !== 'bus' && Date.now() - statusReadAt.bus > 30000) { statusReadAt.bus = Date.now(); loadBus().then(function () { P.cluster.markTabs(); }, function () {}); }
		if (P.cluster.current !== 'apps' && Date.now() - statusReadAt.apps > 30000) { statusReadAt.apps = Date.now(); loadApps().then(function () { P.cluster.markTabs(); }, function () {}); }
		if (P.traffic.current !== 'network' && Date.now() - statusReadAt.network > 30000) { statusReadAt.network = Date.now(); loadNetwork().then(function () { P.traffic.markTabs(); }, function () {}); }
	};
	getJson('settings').catch(function () { return null; }).then(function (cfg) {
		if (cfg) {
			LIVE_MS = (cfg.liveRefreshSeconds || 5) * 1000;
			ANALYTICS_MS = (cfg.analyticsRefreshSeconds || 60) * 1000;
			HEAP_HIGH = cfg.heapHighPercent || HEAP_HIGH;
			CAPACITY = { cps: cfg.capacityCallsPerSecond || 0, sessions: cfg.capacitySessions || 0 };
			RIGHTS = { platform: cfg.platform !== false, content: cfg.content !== false };
			/* The deployment's ranges, between Live and Custom. */
			if (cfg.ranges && cfg.ranges.length) {
				RANGES = cfg.ranges.map(String);
				buildRange();
			}
		}
		if (!RIGHTS.platform) {
			live = function () { loadNow().catch(function () {}); };
			hidePlatformKpis();
			drawAll();
		}
		live();
		loadAnalytics();
		setInterval(live, LIVE_MS);
		scheduleAnalytics();
	});
	setInterval(tick, 15000);
	var rz;
	window.addEventListener('resize', function () { clearTimeout(rz); rz = setTimeout(drawAll, 150); });
})();
