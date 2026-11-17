/*
 * Trace's route map: one call's route, as GET api/traces/route returns it
 * (TraceRoute on the server), turned into places, numbered lines and an
 * ordered list, and drawn on the shared BLADE map base (portal
 * lib/blade-map.js). Shared by the live page (traces.js), the printable
 * report (report.html) and an exported snapshot, which carries each call's
 * route and the map libraries with it. Globals, like trace-model.js; needs
 * trace-model.js for isHttp().
 *
 * Lines are numbered in the order the call first took them and point the way
 * it went. A line an HTTP request took says HTTP, a line the voice took (the
 * SDP's media addresses) says RTP, beside its number: in words, never by
 * colour alone.
 */

// "#3 b2bua → HTTP POST /call": a leg's first step, as the timeline names it.
function routeStepText(call, i) {
	var s = call.steps[i];
	if (!s) { return ''; }
	return '#' + (i + 1) + ' ' + s.app + ' ' + (s.direction === 'in' ? '←' : '→') + ' ' + (isHttp(s) ? 'HTTP ' : '') + s.label;
}

// How a leg's located ends were placed, when either was: " (35.173.172.171
// located by db-ip 2026-11)".
function routeWhereNote(a, b) {
	var out = [a, b].filter(function (h) { return h.located; }).map(function (h) {
		return /^site /.test(h.located) ? h.address + ' is a private address at its server\'s site'
			: h.address + ' located by ' + h.located;
	});
	return out.length ? '  (' + out.join('; ') + ')' : '';
}

// Everything the map and the list draw from one route:
//   places  every site the route touches, each its own mark; a located place
//           is labelled by the network that owns it and its city (label) and
//           on the map by its city alone (mapLabel)
//   lines   one per pair of places and kind (signalling, or RTP), numbered in
//           the order the call first took it; it carries every leg between
//           the two (a server named by its host name in one message and by its
//           address in the next is one hop, not two)
//   items   the list, in the order the call went: a line at its first leg, a
//           leg inside one place or to an address on no site where it happened
function routeModel(d) {
	var hops = d.hops || [], legs = d.legs || [], sites = d.sites || [];
	var home = {};
	hops.forEach(function (h) { if (h.kind === 'server' && h.site) { home[h.site] = true; } });
	var list = [], of = {};
	sites.filter(function (s) { return s.lat != null && s.lon != null; }).forEach(function (s) {
		var p = { name: s.name, lat: s.lat, lon: s.lon, sites: [s], home: !!home[s.name], located: !!s.located, label: s.name };
		list.push(p);
		of[s.name] = p;
	});
	list.forEach(function (p) {
		if (!p.located) { return; }
		var here = hops.filter(function (h) { return h.site === p.name; });
		var at = here.map(function (h) { return h.address; }).filter(function (a, i, all) { return all.indexOf(a) === i; });
		var nets = here.map(function (h) { return h.detail && h.detail.asName; })
			.filter(function (n, i, all) { return n && all.indexOf(n) === i; });
		var city = p.name.replace(/ \(located\)$/, '');
		p.label = (nets.length === 1 ? nets[0] : at.length && at.length <= 2 ? at.join(', ') : at.length + ' addresses') + ' · ' + city;
		p.mapLabel = city;
	});
	var placeOf = function (h) { return h && h.site ? of[h.site] || null : null; };

	var between = [], inside = [], loose = [];
	legs.forEach(function (l) {
		var a = placeOf(hops[l.from]), b = placeOf(hops[l.to]);
		if (a && b && a !== b) { between.push({ leg: l, from: a, to: b }); }
		else if (a && b) { inside.push({ leg: l, place: a }); }
		else { loose.push({ leg: l }); }
	});
	var lines = [], byPair = {};
	between.forEach(function (x) {
		var k = (x.from.name < x.to.name ? x.from.name + '\u0000' + x.to.name : x.to.name + '\u0000' + x.from.name)
			+ (x.leg.media ? '\u0000rtp' : '');
		if (!byPair[k]) {
			byPair[k] = { from: x.from, to: x.to, legs: [], n: lines.length + 1, media: !!x.leg.media };
			lines.push(byPair[k]);
		}
		byPair[k].legs.push(x);
		if (hops[x.leg.from].kind === 'http' || hops[x.leg.to].kind === 'http') { byPair[k].http = true; }
	});
	var items = lines.map(function (line) { return { step: line.legs[0].leg.step, line: line }; })
		.concat(inside.map(function (x) { return { step: x.leg.step, inside: x }; }))
		.concat(loose.map(function (x) { return { step: x.leg.step, loose: x }; }));
	items.forEach(function (it, i) { it.i = i; });
	items.sort(function (a, b) { return a.step - b.step || a.i - b.i; });
	return {
		hops: hops, sites: sites, places: list, placeOf: placeOf, lines: lines, items: items, configured: !!d.configured,
		unplaced: hops.filter(function (h) { return !h.site; }).map(function (h) { return h.address; })
			.filter(function (a, i, all) { return all.indexOf(a) === i; }),
		dbip: hops.some(function (h) { return /^db-ip/.test(h.located || ''); })
	};
}

// One list item as text: { n, hop, sub, leg } (n null when unnumbered).
function routeItemText(m, it, call) {
	var hops = m.hops, out;
	if (it.line) {
		var line = it.line;
		var pairs = line.legs.map(function (x) { return hops[x.leg.from].address + '  →  ' + hops[x.leg.to].address; })
			.filter(function (t, i, all) { return all.indexOf(t) === i; });
		var notes = line.legs.map(function (x) { return routeWhereNote(hops[x.leg.from], hops[x.leg.to]); })
			.filter(function (t, i, all) { return t && all.indexOf(t) === i; }).join('');
		out = { n: line.n, leg: line.legs[0].leg, hop: pairs.join('\n'),
			sub: (line.http ? 'HTTP  ·  ' : line.media ? 'RTP, the voice  ·  ' : '') + line.from.label + '  →  ' + line.to.label + notes };
	} else if (it.inside) {
		var l = it.inside.leg;
		out = { n: null, leg: l, hop: hops[l.from].address + '  →  ' + hops[l.to].address,
			sub: (l.media ? 'RTP, the voice  ·  ' : '') + 'inside ' + it.inside.place.label };
	} else {
		var leg = it.loose.leg, a = hops[leg.from], b = hops[leg.to];
		out = { n: null, leg: leg, hop: a.address + '  →  ' + b.address,
			sub: (leg.media ? 'RTP, the voice  ·  ' : '') + (m.placeOf(a) ? m.placeOf(a).label : 'on no site') + '  →  '
				+ (m.placeOf(b) ? m.placeOf(b).label : 'on no site') + routeWhereNote(a, b) };
	}
	out.sub += '  ·  first in ' + routeStepText(call, out.leg.step);
	return out;
}

// The map's key, as HTML.
function routeLegendHtml() {
	return '<span><svg width="12" height="12" viewBox="-7 -7 14 14"><rect class="rt-site rt-site--home" x="-5" y="-5" width="10" height="10"></rect></svg>'
		+ 'this domain\'s servers</span>'
		+ '<span><svg width="12" height="12" viewBox="-7 -7 14 14"><circle class="rt-site" r="5"></circle></svg>a configured site</span>'
		+ '<span><svg width="12" height="12" viewBox="-7 -7 14 14"><path class="rt-site" d="M0,-6 L6,5 L-6,5 Z"></path></svg>'
		+ 'located from its address</span>'
		+ '<span>1, 2, 3: the order the call went between places</span>'
		+ '<span>HTTP: a REST request · RTP: the voice</span>';
}

// The map: `opts` { selectedStep, selectedPlace, onPlace(place), onLine(step) },
// each optional (a printed report has no clicks).
function drawRouteMap(stage, atlases, call, places, lines, opts) {
	opts = opts || {};
	var base = BladeMap.canvas(stage, atlases, places, 'Route map');
	var layer = base.layer;
	// Marks closer than NEAR share a centre and are spread around it, the
	// site of this domain first; each name sits outside the ring.
	var NEAR = 24, at = {};
	var groups = [];
	places.forEach(function (p) {
		var c = base.project(p) || [0, 0];
		var g = groups.filter(function (q) { return Math.hypot(q.x - c[0], q.y - c[1]) < NEAR; })[0];
		if (!g) { g = { x: c[0], y: c[1], members: [] }; groups.push(g); }
		g.members.push(p);
	});
	groups.forEach(function (g) {
		g.members.sort(function (a, b) { return (b.home ? 1 : 0) - (a.home ? 1 : 0); });
		// wide enough that a numbered line between two of them reads
		var ring = 30 + 18 * g.members.length;
		if (g.members.length > 1) {
			layer.append('circle').attr('class', 'rt-cluster').attr('cx', g.x.toFixed(1)).attr('cy', g.y.toFixed(1))
				.attr('r', ring + 16).append('title').text('These sites share one spot on the map; they are spread out to be read.');
		}
		g.members.forEach(function (p, i) {
			if (g.members.length === 1) { at[p.name] = { x: g.x, y: g.y, angle: -Math.PI / 2 }; return; }
			var angle = -Math.PI / 2 + 2 * Math.PI * i / g.members.length;
			at[p.name] = { x: g.x + ring * Math.cos(angle), y: g.y + ring * Math.sin(angle), angle: angle, ring: true };
		});
	});
	var xy = function (p) { var a = at[p.name]; return a ? [a.x, a.y] : [0, 0]; };
	base.svg.insert('defs', ':first-child').append('marker').attr('id', 'rt-arrow')
		.attr('viewBox', '0 0 10 10').attr('refX', 8).attr('refY', 5).attr('markerWidth', 6).attr('markerHeight', 6)
		.attr('orient', 'auto').append('path').attr('class', 'rt-arrowhead').attr('d', 'M0,0 L10,5 L0,10 z');
	var r = 13; // a line stops short of the marks it joins, so its arrow shows
	lines.forEach(function (line) {
		var a = xy(line.from), b = xy(line.to);
		var dx = b[0] - a[0], dy = b[1] - a[1], len = Math.hypot(dx, dy) || 1;
		var x1 = a[0] + dx / len * r, y1 = a[1] + dy / len * r, x2 = b[0] - dx / len * r, y2 = b[1] - dy / len * r;
		var on = line.legs.some(function (x) { return x.leg.step === opts.selectedStep; });
		var first = line.legs[0].leg;
		var g = layer.append('g').attr('class', 'rt-leg' + (on ? ' rt-leg--on' : ''));
		g.append('path').attr('class', 'rt-line').attr('d', BladeMap.arc(x1, y1, x2, y2)).attr('marker-end', 'url(#rt-arrow)');
		var mid = BladeMap.arcMid(x1, y1, x2, y2);
		var label = line.n + (line.http ? ' · HTTP' : line.media ? ' · RTP' : '');
		var w = 12 + label.length * 7.5;
		var t = g.append('g').attr('class', 'rt-num').attr('transform', 'translate(' + mid[0].toFixed(1) + ',' + mid[1].toFixed(1) + ')');
		t.append('rect').attr('x', -w / 2).attr('y', -12).attr('width', w).attr('height', 24).attr('rx', 12);
		t.append('text').attr('dy', '0.35em').text(label);
		g.append('title').text(line.n + '. ' + line.from.label + ' → ' + line.to.label + (line.http ? ' (HTTP)' : line.media ? ' (RTP: the voice)' : '') + '\n'
			+ line.legs.map(function (x) { return 'first in ' + routeStepText(call, x.leg.step); })
				.filter(function (t, i, all) { return all.indexOf(t) === i; }).join('\n') + (opts.onLine ? '\nClick to select the step.' : ''));
		if (opts.onLine) { g.on('click', function () { opts.onLine(first.step); }); }
	});
	places.forEach(function (p) {
		var here = xy(p);
		var g = layer.append('g').attr('class', 'rt-place' + (p.name === opts.selectedPlace ? ' rt-place--on' : ''))
			.attr('transform', 'translate(' + here[0].toFixed(1) + ',' + here[1].toFixed(1) + ')');
		g.append('circle').attr('class', 'rt-hit').attr('r', 18);
		if (opts.onPlace) { g.on('click', function () { opts.onPlace(p); }); }
		if (p.home) {
			g.append('rect').attr('class', 'rt-site rt-site--home').attr('x', -10).attr('y', -10).attr('width', 20).attr('height', 20);
		} else if (p.located) {
			g.append('path').attr('class', 'rt-site').attr('d', 'M0,-12 L11,9 L-11,9 Z');
		} else {
			g.append('circle').attr('class', 'rt-site').attr('r', 10);
		}
		// A lone mark is named above it (below it in the south half); a mark
		// in a ring is named outward, away from its neighbours.
		var spot = at[p.name] || {}, name = g.append('text').attr('class', 'rt-name').text(p.mapLabel || p.label);
		if (spot.ring) {
			var cx = Math.cos(spot.angle), cy = Math.sin(spot.angle);
			name.attr('x', (cx * 22).toFixed(1)).attr('y', (cy * 22 + (cy > 0.3 ? 14 : cy < -0.3 ? -6 : 5)).toFixed(1))
				.style('text-anchor', cx > 0.3 ? 'start' : cx < -0.3 ? 'end' : 'middle');
		} else {
			name.attr('y', xy(p)[1] < base.H / 2 ? -18 : 28);
		}
		g.append('title').text(p.label + (opts.onPlace ? '\nClick for its details.' : ''));
	});
}

