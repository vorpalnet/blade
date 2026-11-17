/*
 * BLADE map base, shared by the dashboard's Network map and Trace's route map:
 * the projection, the land, places that share a mark, and the arcs between
 * them. What each map draws on top (health, a call's legs) stays with it.
 * Needs D3 and topojson-client, served beside this file:
 *   <script src="/blade/portal/lib/vendor/d3.min.js"></script>
 *   <script src="/blade/portal/lib/vendor/topojson-client.min.js"></script>
 *   <script src="/blade/portal/lib/blade-map.js"></script>
 * The land and borders take the classes net-land and net-borders; each app's
 * stylesheet colours them from its own tokens.
 */
(function (global) {
	'use strict';

	var VENDOR = '/blade/portal/lib/vendor/';
	var loading = null;

	/* Both atlases, fetched once per page: { us, world }. A page that carries
	   them (an exported Trace snapshot, which cannot fetch) sets
	   window.BLADE_MAP_ATLASES to that object first. */
	function atlases() {
		if (!loading && global.BLADE_MAP_ATLASES) {
			loading = Promise.resolve(global.BLADE_MAP_ATLASES);
		}
		if (!loading) {
			var get = function (name) {
				return fetch(VENDOR + name).then(function (r) {
					if (!r.ok) throw new Error(name + ': HTTP ' + r.status);
					return r.json();
				});
			};
			loading = Promise.all([get('states-albers-10m.json'), get('land-110m.json')])
				.then(function (a) { return { us: a[0], world: a[1] }; })
				.catch(function (e) { loading = null; throw e; });
		}
		return loading;
	}

	/* An SVG in `stage` with the land drawn: the US alone when every point
	   (each { lat, lon }) is in it, else the world. Returns { svg, layer, project,
	   W, H, isUS }: draw into `layer` (a transform there zooms the land with
	   it); project(point) is [x, y], or null for a point the projection
	   cannot place. */
	function canvas(stage, atlases, points, label) {
		/* The pre-projected US atlas is Albers USA at scale 1300 centred in
		   975 x 610 (us-atlas); points must be projected the same way. */
		var usProj = d3.geoAlbersUsa().scale(1300).translate([487.5, 305]);
		var isUS = points.length > 0 && points.every(function (s) { return usProj([s.lon, s.lat]) != null; });
		var W = 975, H = isUS ? 610 : 520, project;
		var svg = d3.select(stage).append('svg').attr('class', 'net__map').attr('viewBox', '0 0 ' + W + ' ' + H)
			.attr('preserveAspectRatio', 'xMidYMid meet').attr('role', 'img').attr('aria-label', label || 'Map');
		var layer = svg.append('g');
		if (isUS) {
			var path = d3.geoPath();
			layer.append('path').attr('class', 'net-land').attr('d', path(topojson.feature(atlases.us, atlases.us.objects.nation)));
			layer.append('path').attr('class', 'net-borders')
				.attr('d', path(topojson.mesh(atlases.us, atlases.us.objects.states, function (a, b) { return a !== b; })));
			project = function (s) { return usProj([s.lon, s.lat]); };
		} else {
			var world = d3.geoNaturalEarth1().fitExtent([[8, 8], [W - 8, H - 8]], { type: 'Sphere' });
			layer.append('path').attr('class', 'net-land').attr('d', d3.geoPath(world)(topojson.feature(atlases.world, atlases.world.objects.land)));
			project = function (s) { return world([s.lon, s.lat]); };
		}
		return { svg: svg, layer: layer, project: project, W: W, H: H, isUS: isUS };
	}

	/* Points close enough to overlap (within `near`, default 18) share one
	   place: [{ x, y, sites: [...] }], and byName maps each point's name to
	   its place. */
	function places(points, project, near) {
		var out = [], byName = {};
		near = near || 18;
		points.forEach(function (s) {
			var xy = project(s);
			if (!xy) return;
			var p = out.filter(function (q) { return Math.hypot(q.x - xy[0], q.y - xy[1]) < near; })[0];
			if (!p) { p = { x: xy[0], y: xy[1], sites: [] }; out.push(p); }
			p.sites.push(s);
			byName[s.name] = p;
		});
		return { list: out, byName: byName };
	}

	/* A bowed line from one place to another, as an SVG path. `side` (1 or
	   -1) picks which way it bows, so a return trip does not cover the trip
	   out. */
	function arc(x1, y1, x2, y2, side) {
		var mx = (x1 + x2) / 2, my = (y1 + y2) / 2, dx = x2 - x1, dy = y2 - y1;
		var len = Math.sqrt(dx * dx + dy * dy) || 1, bow = Math.min(60, len * 0.18) * (side || 1);
		return 'M' + x1.toFixed(1) + ',' + y1.toFixed(1) + ' Q' + (mx - dy / len * bow).toFixed(1) + ','
			+ (my + dx / len * bow).toFixed(1) + ' ' + x2.toFixed(1) + ',' + y2.toFixed(1);
	}

	/* The point a bowed line passes halfway: where a label on it goes. */
	function arcMid(x1, y1, x2, y2, side) {
		var mx = (x1 + x2) / 2, my = (y1 + y2) / 2, dx = x2 - x1, dy = y2 - y1;
		var len = Math.sqrt(dx * dx + dy * dy) || 1, bow = Math.min(60, len * 0.18) * (side || 1);
		return [mx - dy / len * bow / 2, my + dx / len * bow / 2];
	}

	global.BladeMap = { atlases: atlases, canvas: canvas, places: places, arc: arc, arcMid: arcMid };
})(window);
