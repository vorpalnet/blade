/* BLADE Dashboard charts, drawn with D3 (/blade/portal/lib/vendor/d3.min.js, ISC). No CDN.

   Colour rule (redundant coding): colour stays, and a second channel always
   says the same thing.
   - Status or severity: the colour AND the word (a risk band pill reads
     SUSPECT / WATCH / CLEAR), with the score beside it; bands are always listed
     worst first, so position carries the order too.
   - Magnitude: the ramp or bar AND the number. Heatmap cells print their count;
     bars carry a value label wherever it fits, and a tooltip everywhere.
   - Several series on one chart: each line is named at its end.
   - Parallel categories (applications, engines, intents) are not a ranking, so
     they share ONE accent; the axis names them.
   Colours come from the CSS tokens in dashboard.css, never from hex in here. */
(function (global) {
	'use strict';

	function token(name) {
		return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
	}

	var COUNT = d3.format(',');
	var DECIMAL = d3.format(',.2~f');

	function fmt(v) {
		if (v == null) return 'n/a';
		if (typeof v !== 'number') return String(v);
		return Number.isInteger(v) ? COUNT(v) : DECIMAL(v);
	}

	/* Severity words and the token each is drawn in. The word is always shown. */
	var BAND_TOKENS = { SUSPECT: '--bad', WATCH: '--warn', CLEAR: '--ok' };

	function bandPill(band, score) {
		var s = document.createElement('span');
		var t = BAND_TOKENS[band];
		s.className = 'pill';
		if (t) s.style.setProperty('--pill', token(t));
		s.textContent = band + (score != null ? '  ' + fmt(score) : '');
		return s;
	}

	/* A panel's one-line message; `why`, when given, is its hover text. */
	function message(el, cls, text, why) {
		el.textContent = '';
		var d = document.createElement('div');
		d.className = cls;
		d.textContent = text;
		if (why) d.title = why;
		el.appendChild(d);
	}

	/* An SVG sized to its container, reused across refreshes so marks update in place. */
	function surface(el, margin) {
		var W = el.clientWidth || 600, H = el.clientHeight || 220;
		var svg = d3.select(el).selectAll('svg.chart').data([0]).join('svg').attr('class', 'chart')
			.attr('viewBox', '0 0 ' + W + ' ' + H).attr('width', W).attr('height', H);
		d3.select(el).selectAll(':scope > div').remove();
		var g = svg.selectAll('g.plot').data([0]).join('g').attr('class', 'plot')
			.attr('transform', 'translate(' + margin.l + ',' + margin.t + ')');
		return { svg: svg, g: g, w: Math.max(10, W - margin.l - margin.r), h: Math.max(10, H - margin.t - margin.b), W: W, H: H, m: margin };
	}

	/* An axis label at either edge is moved inside the chart rather than cut
	   off by it ("11/30 0" at a bar chart's right edge). */
	/* right: how far past the plot a label may reach; a line chart's margin
	   holds its line names, so its labels stop at the plot. */
	function keepInside(s, right) {
		var edge = s.w + (right == null ? s.m.r : right);
		return function (a) {
			a.selectAll('.tick text').each(function () {
				var t = d3.select(this), x = +((/translate\(([-\d.]+)/.exec(this.parentNode.getAttribute('transform')) || [])[1] || 0);
				var half = this.getComputedTextLength ? this.getComputedTextLength() / 2 : 0;
				if (x + half > edge) t.attr('text-anchor', 'end').attr('dx', edge - x - 2);
				else if (x - half < -s.m.l) t.attr('text-anchor', 'start').attr('dx', -s.m.l - x + 2);
			});
		};
	}

	/* Counts never get fractional ticks ("200m" for a fifth of a call). */
	function tick(v) { return Math.abs(v) >= 1000 ? d3.format('~s')(v) : d3.format(',~')(v); }

	function countScale(max, range) {
		max = Math.max(1, max || 0);
		return d3.scaleLinear().domain([0, max]).nice(Math.min(4, Math.ceil(max))).range(range);
	}

	function gridY(g, y, w, integer) {
		var top = y.domain()[1];
		g.selectAll('g.y-axis').data([0]).join('g').attr('class', 'y-axis')
			.call(d3.axisLeft(y).ticks(integer ? Math.min(4, Math.ceil(top)) : 4).tickSize(-w).tickFormat(tick))
			.call(function (a) { a.select('.domain').remove(); });
	}

	/* Thin category labels so they never collide: at most one per label width. */
	function sparseTicks(domain, w) {
		var longest = d3.max(domain, function (d) { return shortLabel(d).length; }) || 4;
		var minPx = Math.max(44, longest * 7 + 12);
		var every = Math.max(1, Math.ceil(domain.length / Math.max(1, Math.floor(w / minPx))));
		/* Hourly buckets tick on whole days, or on hours that divide a day: a
		   step of 34 buckets read "11/24 00h, 11/25 01h, 11/26 02h". */
		if (every > 1 && domain.every(function (d) { return /^\d{4}-\d{2}-\d{2} \d{2}:00$/.test(d); })) {
			var step = [2, 3, 4, 6, 12, 24, 48, 72, 168].filter(function (s) { return s >= every; })[0] || every;
			var midnights = 0, picked = [];
			domain.forEach(function (d, i) {
				var hour = +String(d).slice(11, 13);
				if (hour === 0) midnights++;
				if (step < 24 ? hour % step === 0 : hour === 0 && (midnights - 1) % (step / 24) === 0) picked.push(i);
			});
			var lastIdx = domain.length - 1;
			if (!picked.length || lastIdx - picked[picked.length - 1] >= step / 2) picked.push(lastIdx);
			return picked.map(function (i) { return domain[i]; });
		}
		// The last label always shows; the regular one before it gives way if the
		// two would touch.
		var last = domain.length - 1;
		return domain.filter(function (_, i) { return i === last || (i % every === 0 && last - i >= every); });
	}

	function shortLabel(s) {
		s = String(s);
		var m = /^\d{4}-(\d{2})-(\d{2})( (\d{2}):00)?$/.exec(s);
		if (m) return m[3] ? m[1] + '/' + m[2] + ' ' + m[4] + 'h' : m[1] + '/' + m[2];
		// A bucket finer than an hour: its clock time, which is what changes.
		m = /^\d{4}-\d{2}-\d{2} (\d{2}:\d{2})$/.exec(s);
		if (m) return m[1];
		return s.length > 14 ? s.slice(0, 13) + '…' : s;
	}

	/* Choosing a bucket on a time chart: opts.pick(label) is called with the
	   bucket clicked, and opts.picked names the one chosen, drawn with a solid
	   outline so the choice is a shape, not a colour. One column per bucket,
	   the bar's full height, so a quiet bucket can be chosen too. */
	function pickColumns(s, left, width, labels, opts) {
		if (!opts.pick) return;
		var cols = s.g.selectAll('rect.pick-col').data(labels, function (b) { return b; }).join('rect').attr('class', 'pick-col')
			.classed('pick-col--on', function (b) { return b === opts.picked; })
			.attr('x', left).attr('width', width).attr('y', -4).attr('height', s.h + 4)
			.on('click', function (event, b) { opts.pick(b); });
		cols.selectAll('title').data(function (b) { return [b]; }).join('title')
			.text(function (b) { return (b === opts.picked ? 'Chosen: ' : 'Choose ') + (opts.pickLabel ? opts.pickLabel(b) : shortLabel(b)); });
		cols.lower();
	}

	/* Vertical bars: rows of [label, value]. One accent for every bar. */
	function bar(el, rows, opts) {
		opts = opts || {};
		// Bars of nothing but zero say nothing: say why it is empty instead.
		if (!rows || !rows.length || !rows.some(function (r) { return +r[1]; })) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		var s = surface(el, { l: 40, r: 8, t: 16, b: 24 });
		var x = d3.scaleBand().domain(rows.map(function (r) { return r[0]; })).range([0, s.w]).padding(0.18);
		var integer = rows.every(function (r) { return r[1] == null || Number.isInteger(+r[1]); });
		var max = d3.max(rows, function (r) { return +r[1] || 0; });
		var y = integer ? countScale(max, [s.h, 0]) : d3.scaleLinear().domain([0, max || 1]).nice().range([s.h, 0]);
		gridY(s.g, y, s.w, integer);
		s.g.selectAll('g.x-axis').data([0]).join('g').attr('class', 'x-axis').attr('transform', 'translate(0,' + s.h + ')')
			.call(d3.axisBottom(x).tickValues(sparseTicks(x.domain(), s.w)).tickFormat(shortLabel).tickSize(0).tickPadding(6))
			.call(function (a) { a.select('.domain').attr('class', 'domain baseline'); })
			.call(keepInside(s));
		s.g.selectAll('rect.bar').data(rows, function (r) { return r[0]; }).join('rect').attr('class', 'bar')
			.attr('x', function (r) { return x(r[0]); }).attr('width', x.bandwidth())
			.attr('y', function (r) { return y(+r[1] || 0); }).attr('height', function (r) { return s.h - y(+r[1] || 0); })
			.attr('rx', Math.min(3, x.bandwidth() / 2))
			.selectAll('title').data(function (r) { return [r]; }).join('title').text(function (r) { return r[0] + ': ' + fmt(r[1]); });
		// The value on the bar wherever a label fits.
		var labelled = x.bandwidth() >= 22 ? rows : [];
		s.g.selectAll('text.value').data(labelled, function (r) { return r[0]; }).join('text').attr('class', 'value')
			.attr('x', function (r) { return x(r[0]) + x.bandwidth() / 2; }).attr('y', function (r) { return y(+r[1] || 0) - 4; })
			.attr('text-anchor', 'middle').text(function (r) { return fmt(r[1]); });
	}

	/* Stacked vertical bars. rows: [label, part0, part1, …]. opts.parts,
	   bottom first: [{ name, color (a token), explain }].
	   Two channels for every part: its colour, and its word, in the legend
	   and in each segment's tooltip with what it means. A thin line in the
	   page's ink where one colour meets the next (and nowhere else), so two
	   colours never run together. */
	/* Textures for the parts of a stacked bar after the first, so each part
	   reads by its pattern as well as its colour (dots, lines, hatch, cross):
	   two close colours side by side are not told apart by colour alone. */
	var SEG_TEXTURES = 4;
	function segTextures() {
		if (document.getElementById('blade-seg-tex-1')) return;
		var ns = 'http://www.w3.org/2000/svg';
		var svg = document.createElementNS(ns, 'svg');
		svg.setAttribute('width', '0'); svg.setAttribute('height', '0'); svg.setAttribute('aria-hidden', 'true');
		svg.style.position = 'absolute';
		var defs = document.createElementNS(ns, 'defs');
		var shapes = [
			'<circle cx="2" cy="2" r="1.3"/>',
			'<path d="M0 3.5h6"/>',
			'<path d="M-1 7L7 -1M-1 1L1 -1M5 7L7 5"/>',
			'<path d="M-1 7L7 -1M-1 -1L7 7"/>'
		];
		shapes.forEach(function (shape, i) {
			var p = document.createElementNS(ns, 'pattern');
			p.setAttribute('id', 'blade-seg-tex-' + (i + 1));
			p.setAttribute('width', i === 0 ? '4' : '6'); p.setAttribute('height', i === 0 ? '4' : '6');
			p.setAttribute('patternUnits', 'userSpaceOnUse');
			p.innerHTML = '<g class="seg-tex">' + shape + '</g>';
			defs.appendChild(p);
		});
		svg.appendChild(defs);
		document.body.appendChild(svg);
	}
	function segTexture(i) { return i > 0 ? 'url(#blade-seg-tex-' + (((i - 1) % SEG_TEXTURES) + 1) + ')' : 'none'; }

	function stackBar(el, rows, opts) {
		segTextures();
		opts = opts || {};
		var parts = opts.parts, k = parts.length;
		var total = function (r) { var n = 0; for (var i = 1; i <= k; i++) n += +r[i] || 0; return n; };
		var top = d3.max(rows || [], total);
		if (!rows || !rows.length || !top) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		var s = surface(el, { l: 40, r: 8, t: 30, b: 24 });
		var x = d3.scaleBand().domain(rows.map(function (r) { return r[0]; })).range([0, s.w]).padding(0.18);
		var y = countScale(top, [s.h, 0]);
		gridY(s.g, y, s.w, true);
		pickColumns(s, x, x.bandwidth(), x.domain(), opts);
		s.g.selectAll('g.x-axis').data([0]).join('g').attr('class', 'x-axis').attr('transform', 'translate(0,' + s.h + ')')
			.call(d3.axisBottom(x).tickValues(sparseTicks(x.domain(), s.w)).tickFormat(shortLabel).tickSize(0).tickPadding(6))
			.call(function (a) { a.select('.domain').attr('class', 'domain baseline'); })
			.call(keepInside(s));
		var segs = [];
		rows.forEach(function (r) {
			var base = 0;
			for (var i = 0; i < k; i++) {
				var v = +r[i + 1] || 0;
				if (v) segs.push({ key: r[0] + '/' + i, label: r[0], part: parts[i], index: i, y0: base, y1: base + v, v: v });
				base += v;
			}
		});
		s.g.selectAll('rect.seg').data(segs, function (d) { return d.key; }).join('rect').attr('class', 'seg')
			.style('fill', function (d) { return token(d.part.color); })
			.attr('x', function (d) { return x(d.label); }).attr('width', x.bandwidth())
			.attr('y', function (d) { return y(d.y1); }).attr('height', function (d) { return Math.max(0, y(d.y0) - y(d.y1)); })
			.on('click', function (event, d) { if (opts.pick) opts.pick(d.label); })
			.classed('seg--pick', !!opts.pick)
			.selectAll('title').data(function (d) { return [d]; }).join('title')
			.text(function (d) { return shortLabel(d.label) + '\n' + d.part.name + ': ' + fmt(d.v) + '\n' + d.part.explain
				+ (opts.pick ? '\nClick: Operations at this time' : ''); });
		s.g.selectAll('rect.seg-tex-over').data(segs.filter(function (d) { return d.index > 0; }), function (d) { return d.key; })
			.join('rect').attr('class', 'seg-tex-over').style('fill', function (d) { return segTexture(d.index); })
			.attr('x', function (d) { return x(d.label); }).attr('width', x.bandwidth())
			.attr('y', function (d) { return y(d.y1); }).attr('height', function (d) { return Math.max(0, y(d.y0) - y(d.y1)); });
		// Where a segment sits on another, the line between them.
		s.g.selectAll('line.seg-edge').data(segs.filter(function (d) { return d.y0 > 0; }), function (d) { return d.key; })
			.join('line').attr('class', 'seg-edge')
			.attr('x1', function (d) { return x(d.label); }).attr('x2', function (d) { return x(d.label) + x.bandwidth(); })
			.attr('y1', function (d) { return y(d.y0); }).attr('y2', function (d) { return y(d.y0); });
		var labelled = x.bandwidth() >= 22 ? rows.filter(function (r) { return total(r) > 0; }) : [];
		s.g.selectAll('text.value').data(labelled, function (r) { return r[0]; }).join('text').attr('class', 'value')
			.attr('x', function (r) { return x(r[0]) + x.bandwidth() / 2; }).attr('y', function (r) { return y(total(r)) - 4; })
			.attr('text-anchor', 'middle').text(function (r) { return fmt(total(r)); });
		// The legend, in words, bottom part first; each entry explains itself on hover.
		var legend = s.svg.selectAll('g.legend').data([0]).join('g').attr('class', 'legend').attr('transform', 'translate(40,10)');
		var at = 0;
		legend.selectAll('g.item').data(parts).join('g').attr('class', 'item').each(function (d, i) {
			var gi = d3.select(this).attr('transform', 'translate(' + at + ',0)');
			gi.selectAll('*').remove();
			gi.append('title').text(d.name + ': ' + d.explain);
			gi.append('rect').attr('class', 'seg').style('fill', token(d.color)).attr('width', 10).attr('height', 10);
			if (i > 0) gi.append('rect').attr('class', 'seg-tex-over').style('fill', segTexture(i)).attr('width', 10).attr('height', 10);
			var t = gi.append('text').attr('class', 'legend-label').attr('x', 14).attr('y', 9).text(d.name);
			at += 14 + t.node().getComputedTextLength() + 14;
		});
	}

	/* Horizontal bars for named categories: rows of [label, value], largest first.
	   The value always sits at the end of its bar; opts.value(row) words it, with
	   opts.valueWidth the room it needs. opts.color(row) names a colour token
	   for a bar that means something (an outcome), opts.title(row) its tooltip;
	   without them every bar takes the one accent. */
	function hbar(el, rows, opts) {
		opts = opts || {};
		if (!rows || !rows.length) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		rows = rows.slice(0, opts.limit || 15);
		var s = surface(el, { l: opts.labelWidth || 120, r: opts.valueWidth || 54, t: 4, b: 4 });
		// A bar never thicker than 26 px: two categories should not fill a panel.
		var y = d3.scaleBand().domain(rows.map(function (r) { return r[0]; })).range([0, Math.min(s.h, rows.length * 34)]).padding(0.22);
		var max = d3.max(rows, function (r) { return +r[1] || 0; }) || 1;
		var x = d3.scaleLinear().domain([0, max]).range([0, s.w]);
		s.g.selectAll('rect.bar').data(rows, function (r) { return r[0]; }).join('rect').attr('class', 'bar')
			.attr('x', 0).attr('y', function (r) { return y(r[0]); }).attr('height', y.bandwidth())
			.attr('width', function (r) { return Math.max(1, x(+r[1] || 0)); }).attr('rx', 3)
			.style('fill', function (r) { return opts.color ? token(opts.color(r)) : null; })
			.selectAll('title').data(function (r) { return [r]; }).join('title')
			.text(function (r) { return opts.title ? opts.title(r) : r[0] + ': ' + fmt(r[1]); });
		/* opts.open(r): where a bar leads, {href, target} or null. The bar and
		   its name open it; the name is underlined, so a link is not colour alone. */
		if (opts.open) {
			var go = function (event, r) { var o = opts.open(r); if (o) window.open(o.href, o.target || '_blank'); };
			s.g.selectAll('rect.bar').classed('bar--link', function (r) { return !!opts.open(r); }).on('click', go);
		}
		/* opts.pick(r): choosing a bar narrows the panels beside it; the chosen
		   one (opts.picked, its label) is outlined and its name bold. */
		if (opts.pick) {
			s.g.selectAll('rect.bar').classed('bar--pick', true)
				.classed('bar--picked', function (r) { return r[0] === opts.picked; })
				.on('click', function (event, r) { opts.pick(r); });
		}
		s.g.selectAll('text.cat').data(rows, function (r) { return r[0]; }).join('text').attr('class', 'cat')
			.attr('x', -8).attr('y', function (r) { return y(r[0]) + y.bandwidth() / 2; }).attr('dy', '.35em')
			.attr('text-anchor', 'end').text(function (r) { return shortLabel(r[0]); })
			.classed('cat--link', function (r) { return !!(opts.open && opts.open(r)); })
			.classed('cat--pick', !!opts.pick)
			.classed('cat--picked', function (r) { return !!opts.pick && r[0] === opts.picked; })
			.on('click', function (event, r) {
				if (opts.pick) return opts.pick(r);
				var o = opts.open && opts.open(r); if (o) window.open(o.href, o.target || '_blank');
			});
		s.g.selectAll('text.value').data(rows, function (r) { return r[0]; }).join('text').attr('class', 'value')
			.attr('x', function (r) { return x(+r[1] || 0) + 6; }).attr('y', function (r) { return y(r[0]) + y.bandwidth() / 2; })
			.attr('dy', '.35em').text(function (r) { return opts.value ? opts.value(r) : fmt(r[1]); });
	}

	/* Several lines over shared categories: series = [{name, values: [[label, v], …]}].
	   Each line is named at its end, so no legend has to be matched by colour,
	   with its latest value, or with opts.endTotal its total over the range.
	   opts.pct draws a 0..100 % axis. */
	function multiLine(el, series, opts) {
		opts = opts || {};
		series = (series || []).filter(function (sr) { return sr.values && sr.values.length; });
		if (!series.length) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		var labels = series[0].values.map(function (v) { return v[0]; });
		// The right margin fits the longest line name and its number: a fixed
		// 78px cut "AdminServer 1%" off at the panel's edge.
		var longestEnd = d3.max(series, function (sr) { return String(sr.name).length; }) + 7;
		var s = surface(el, { l: 40, r: Math.max(78, longestEnd * 7 + 8), t: 12, b: 24 });
		var x = d3.scalePoint().domain(labels).range([0, s.w]);
		var integer = !opts.pct && series.every(function (sr) { return sr.values.every(function (v) { return v[1] == null || Number.isInteger(+v[1]); }); });
		var max = opts.pct ? 100 : d3.max(series, function (sr) { return d3.max(sr.values, function (v) { return +v[1] || 0; }); });
		var y = integer ? countScale(max, [s.h, 0]) : d3.scaleLinear().domain([0, max || 1]).nice().range([s.h, 0]);
		gridY(s.g, y, s.w, integer);
		// A label that reads the same as the one before it (the same minute,
		// early in a live chart) is dropped rather than printed twice.
		// Minute buckets read as clock times all along: the bucket at 01:00 is
		// not an hourly one, and read "11/30 01h" among minutes.
		var minutes = labels.some(function (v) { return /^\d{4}-\d{2}-\d{2} \d{2}:(?!00)\d{2}$/.test(v); });
		var tickFormat = opts.tickFormat || (minutes ? function (v) { return String(v).replace(/^\d{4}-\d{2}-\d{2} /, ''); } : shortLabel), shown = null;
		var tickValues = sparseTicks(labels, s.w).filter(function (v) {
			var t = tickFormat(v);
			if (t === shown) return false;
			shown = t;
			return true;
		});
		s.g.selectAll('g.x-axis').data([0]).join('g').attr('class', 'x-axis').attr('transform', 'translate(0,' + s.h + ')')
			.call(d3.axisBottom(x).tickValues(tickValues).tickFormat(tickFormat).tickSize(0).tickPadding(6))
			.call(function (a) { a.select('.domain').attr('class', 'domain baseline'); })
			.call(keepInside(s, 4));
		if (opts.pick) {
			// A scalePoint has no width: each point owns the band halfway to its neighbours.
			var step = labels.length > 1 ? x(labels[1]) - x(labels[0]) : s.w;
			pickColumns(s, function (b) { return x(b) - step / 2; }, step, labels, opts);
		}
		var colors = opts.colors || [token('--accent')];
		var line = d3.line().defined(function (v) { return v[1] != null; })
			.x(function (v) { return x(v[0]); }).y(function (v) { return y(+v[1] || 0); });
		var lines = s.g.selectAll('g.series').data(series, function (sr) { return sr.name; }).join('g').attr('class', 'series');
		lines.selectAll('path').data(function (sr, i) { return [{ sr: sr, color: colors[i % colors.length] }]; }).join('path')
			.attr('class', 'linepath').attr('stroke', function (d) { return d.color; }).attr('d', function (d) { return line(d.sr.values); });
		// End labels, pushed apart where lines finish at the same height, so two
		// names never print over each other.
		var ends = [];
		// opts.endLabel false: a single line whose latest value is not news.
		if (opts.endLabel !== false) series.forEach(function (sr, i) {
			var last = sr.values.filter(function (v) { return v[1] != null; }).pop();
			if (last) ends.push({ name: sr.name, last: last, color: colors[i % colors.length], y: y(+last[1] || 0) });
		});
		ends.sort(function (a, b) { return b.y - a.y; });
		// the lowest name sits clear of the axis labels under the baseline
		if (ends.length) ends[0].y = Math.min(ends[0].y, s.h - 7);
		for (var e = 1; e < ends.length; e++) ends[e].y = Math.min(ends[e].y, ends[e - 1].y - 12);
		lines.selectAll('text.end').data(function (sr) {
			return ends.filter(function (d) { return d.name === sr.name; });
		}).join('text').attr('class', 'end').attr('fill', function (d) { return d.color; })
			.attr('x', function (d) { return x(d.last[0]) + 6; }).attr('y', function (d) { return d.y; }).attr('dy', '.35em')
			// opts.endTotal: a count per bucket is named with the range's total. Its
			// last bucket alone read "completed 0" over a week of 5,000 calls.
			.text(function (d) {
				if (opts.endTotal) {
					var sr = series.filter(function (x) { return x.name === d.name; })[0];
					return d.name + ' ' + fmt(d3.sum(sr.values, function (v) { return +v[1] || 0; }));
				}
				// A line that stops before the chart does (a server shut down) says
				// when, or its last reading passes for now.
				// (two buckets of slack: the newest minute often has no sample yet)
				var early = labels.indexOf(d.last[0]) < labels.length - 3;
				return d.name + ' ' + fmt(d.last[1]) + (opts.pct ? '%' : '') + (early ? ' · ' + tickFormat(d.last[0]) : '');
			});
		/* opts.seriesPick(name): a line's name was clicked; opts.seriesPicked,
		   the one chosen, is drawn bold. */
		if (opts.seriesPick) {
			lines.selectAll('text.end').style('cursor', 'pointer').style('pointer-events', 'all')
				.style('font-weight', function (d) { return d.name === opts.seriesPicked ? 800 : null; })
				.on('click', function (ev, d) { ev.stopPropagation(); opts.seriesPick(d.name); })
				.append('title').text(function (d) { return 'Click: ' + (d.name === opts.seriesPicked ? 'all again' : (opts.seriesTitle ? opts.seriesTitle(d.name) : d.name + ' only')); });
		}
	}

	/* One line: rows of [label, value], named at its end with its latest value
	   unless opts.endLabel is false. */
	function line(el, rows, opts) {
		opts = opts || {};
		multiLine(el, rows && rows.length ? [{ name: opts.name || '', values: rows }] : [], opts);
	}

	/* Weekday x hour grid: rows of [weekday, hour, count]. The ramp shows the
	   pattern at a glance; the number in each cell is what it says. */
	function heatmap(el, rows, opts) {
		opts = opts || {};
		// A grid of empty cells says nothing: say why it is empty instead. Rows are [day, hour, count].
		if (!rows || !rows.length || !rows.some(function (r) { return +r[2]; })) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		var s = surface(el, { l: 36, r: 4, t: 4, b: 20 });
		var days = [], hours = d3.range(24);
		rows.forEach(function (r) { if (days.indexOf(r[0]) < 0) days.push(r[0]); });
		var x = d3.scaleBand().domain(hours).range([0, s.w]).padding(0.06);
		var y = d3.scaleBand().domain(days).range([0, s.h]).padding(0.08);
		var max = d3.max(rows, function (r) { return +r[2] || 0; }) || 1;
		// Square root, so one busy hour (a load test) leaves the ordinary ones
		// visible; the printed count says how far apart they are.
		var ramp = d3.scaleSqrt().domain([0, max]).range([0.06, 1]);
		var cells = s.g.selectAll('g.cell').data(rows, function (r) { return r[0] + ' ' + r[1]; }).join('g').attr('class', 'cell')
			.attr('transform', function (r) { return 'translate(' + x(r[1]) + ',' + y(r[0]) + ')'; });
		var isPicked = function (r) { return !!opts.picked && opts.picked[0] === r[0] && +opts.picked[1] === +r[1]; };
		cells.selectAll('rect').data(function (r) { return [r]; }).join('rect').attr('class', 'heat')
			.classed('heat--pick', !!opts.pick).classed('heat--picked', isPicked)
			.attr('width', x.bandwidth()).attr('height', y.bandwidth()).attr('rx', 2)
			.attr('fill-opacity', function (r) { return ramp(+r[2] || 0); })
			.on('click', function (event, r) { if (opts.pick) opts.pick(r); })
			.selectAll('title').data(function (r) { return [r]; }).join('title')
			.text(function (r) { return r[0] + ' ' + r[1] + ':00 · ' + fmt(r[2]) + ' calls'
				+ (opts.pick ? '\nClick: Operations at this hour, every ' + r[0] : ''); });
		var showNumbers = x.bandwidth() >= 18 && y.bandwidth() >= 12;
		cells.selectAll('text').data(function (r) { return showNumbers && +r[2] ? [r] : []; }).join('text').attr('class', 'heat-n')
			.attr('x', x.bandwidth() / 2).attr('y', y.bandwidth() / 2).attr('dy', '.35em').attr('text-anchor', 'middle')
			.text(function (r) { return +r[2] < 1000 ? fmt(+r[2]) : d3.format('.2~s')(r[2]); });
		s.g.selectAll('g.y-axis').data([0]).join('g').attr('class', 'y-axis').call(d3.axisLeft(y).tickSize(0).tickPadding(6))
			.call(function (a) { a.select('.domain').remove(); });
		s.g.selectAll('g.x-axis').data([0]).join('g').attr('class', 'x-axis').attr('transform', 'translate(0,' + s.h + ')')
			.call(d3.axisBottom(x).tickValues(d3.range(0, 24, 3)).tickSize(0).tickPadding(6))
			.call(function (a) { a.select('.domain').remove(); });
	}

	/* A card's trend: rows of [label, value], no axes. The number it trends is
	   printed beside it in the card, so the line is never the only channel. */
	function sparkline(el, rows) {
		if (!rows || !rows.length) { el.textContent = ''; return; }
		var s = surface(el, { l: 2, r: 2, t: 4, b: 4 });
		var x = d3.scaleBand().domain(rows.map(function (r) { return r[0]; })).range([0, s.w]).padding(0.15);
		var max = d3.max(rows, function (r) { return +r[1] || 0; }) || 1;
		var y = d3.scaleLinear().domain([0, max]).range([s.h, 0]);
		s.g.selectAll('rect.bar').data(rows, function (r) { return r[0]; }).join('rect').attr('class', 'bar')
			.attr('x', function (r) { return x(r[0]); }).attr('width', x.bandwidth())
			.attr('y', function (r) { return y(+r[1] || 0); }).attr('height', function (r) { return s.h - y(+r[1] || 0); })
			.selectAll('title').data(function (r) { return [r]; }).join('title').text(function (r) { return r[0] + ': ' + fmt(r[1]); });
	}

	/* A report table: {columns, rows}. A column named like "band" renders as a
	   pill (colour + word); numbers right-align. */
	/* A row the viewer can click: it chooses something on the board (`pick`),
	   `on` while that is chosen (a second click lets it go), and its tooltip
	   says what a click does. */
	function pickRow(tr, on, title, pick) {
		tr.classList.add('pick-row');
		if (on) tr.classList.add('pick-row--on');
		tr.title = (tr.title ? tr.title + '\n' : '') + 'Click: ' + title;
		tr.addEventListener('click', function (ev) {
			if (ev.target.closest('a, button')) return;
			pick();
		});
	}

	var STAMP = /^(\d{4})-(\d\d)-(\d\d) (\d\d):(\d\d)(:\d\d)?$/;
	function stampShort(v) {
		var m = STAMP.exec(v), h = +m[4];
		return +m[2] + '/' + +m[3] + ' ' + (h % 12 || 12) + ':' + m[5] + (h < 12 ? ' AM' : ' PM');
	}

	function table(el, result, opts) {
		opts = opts || {};
		if (!result || !result.rows || !result.rows.length) return message(el, 'empty', opts.empty || 'Nothing in this range.');
		/* opts.columns: the columns to show, by name, in the report's order; a
		   report the board also reads carries more than a page needs. */
		if (opts.columns) {
			var keep = result.columns.map(function (c, i) { return opts.columns.indexOf(c) >= 0 ? i : -1; }).filter(function (i) { return i >= 0; });
			result = { columns: keep.map(function (i) { return result.columns[i]; }),
				rows: result.rows.map(function (r) { return keep.map(function (i) { return r[i]; }); }) };
		}
		el.textContent = '';
		var wrap = document.createElement('div'); wrap.className = 'table-wrap';
		var t = document.createElement('table'); t.className = 'report' + (opts.wrap ? ' report--wrap' : '');
		var thead = t.createTHead().insertRow();
		var shown = result.rows.slice(0, opts.limit || 500);
		result.columns.forEach(function (c, i) {
			var th = document.createElement('th'); th.textContent = c;
			// A column of numbers is right-aligned, its header with it.
			var first = shown.map(function (row) { return row[i]; }).find(function (v) { return v != null; });
			if (typeof first === 'number') th.className = 'num';
			thead.appendChild(th);
		});
		var body = t.createTBody();
		var bandCol = result.columns.findIndex(function (c) { return /band/.test(c); });
		shown.forEach(function (row) {
			var tr = body.insertRow();
			/* opts.rowOpen(row): where a row leads, {href, target, app} or null.
			   Another application opens from a small arrow after the first cell,
			   never from the whole row. */
			var link = opts.rowOpen ? opts.rowOpen(row) : null;
			/* opts.rowPick(row): what a click on the whole row chooses on the
			   board, {pick(), on, title} or null. */
			var pick = opts.rowPick ? opts.rowPick(row) : null;
			if (pick) pickRow(tr, pick.on, pick.title, pick.pick);
			// with nothing to choose on the board, the whole row opens where its arrow leads
			else if (link) pickRow(tr, false, 'open in ' + link.app, function () { window.open(link.href, link.target || '_blank'); });
			row.forEach(function (v, i) {
				var td = tr.insertCell();
				if (i === bandCol && BAND_TOKENS[v]) td.appendChild(bandPill(v)); // a score has its own column
				else if (typeof v === 'string' && STAMP.test(v)) {
					// a report's "2026-11-30 01:50:49" reads as the board's "11/30 1:50 AM"; the whole stamp on hover
					td.textContent = stampShort(v); td.title = v;
				} else td.textContent = fmt(v);
				if (typeof v === 'number') td.className = 'num';
				if (i === 0 && link) {
					var a = document.createElement('a');
					a.className = 'row__go'; a.textContent = ' ↗';
					a.href = link.href; a.target = link.target || '_blank'; a.title = 'Open in ' + link.app;
					td.appendChild(a);
				}
			});
		});
		wrap.appendChild(t); el.appendChild(wrap);
	}

	/* The US by state, coloured by how its calls ended: from unhealthy to
	   healthy on a red, amber, green scale, where opts.unhealthy and
	   opts.healthy are the share completed at each end. A state with fewer than
	   opts.minCalls calls is left uncoloured rather than judged on a handful.
	   A circle at each state's centre is sized by its calls. Every state's
	   tooltip says the word (healthy, fair, unhealthy) and the numbers, and
	   the legend under the map names both ends of the scale.
	   atlas: us-atlas states-albers-10m, already projected, so geoPath() takes
	   no projection. byState: { 'Texas': [completed, ...] }, one count per
	   opts.names (the outcomes, completed first).
	   opts.foot: a line under the legend (calls the map cannot place). */
	function statesMap(el, atlas, byState, opts) {
		el.textContent = '';
		var states = topojson.feature(atlas, atlas.objects.states).features;
		var path = d3.geoPath();
		var colors = [token('--geo-bad'), token('--geo-fair'), token('--geo-good')];
		var color = d3.scaleLinear().domain([opts.unhealthy, (opts.unhealthy + opts.healthy) / 2, opts.healthy])
			.range(colors).interpolate(d3.interpolateRgb).clamp(true);
		function total(n) { return n ? n.reduce(function (a, b) { return a + b; }, 0) : 0; }
		function judged(n) { return total(n) >= opts.minCalls; }
		function word(share) { return share >= opts.healthy ? 'healthy' : share <= opts.unhealthy ? 'unhealthy' : 'fair'; }
		function pct(v, t) { return Math.round(100 * v / t) + '%'; }
		function tip(d) {
			var name = d.properties.name, n = byState[name], t = total(n);
			if (!t) return name + ': no calls';
			var parts = n.map(function (v, i) { return v ? pct(v, t) + ' ' + opts.names[i] : null; }).filter(Boolean).join(', ');
			if (!judged(n)) return name + ': ' + fmt(t) + (t === 1 ? ' call' : ' calls') + ', too few to judge · ' + parts;
			return name + ': ' + word(n[0] / t) + ' · ' + fmt(t) + ' calls · ' + parts;
		}

		var wrap = document.createElement('div');
		wrap.className = 'geo';
		el.appendChild(wrap);
		var svg = d3.select(wrap).append('svg').attr('class', 'geo__map')
			.attr('viewBox', '0 0 975 610').attr('preserveAspectRatio', 'xMidYMid meet')
			.attr('role', 'img').attr('aria-label', 'Calls by state, coloured by how they ended');
		svg.append('g').selectAll('path').data(states).join('path')
			.attr('class', function (d) { return 'geo-state' + (judged(byState[d.properties.name]) ? '' : ' geo-state--none'); })
			.attr('d', path)
			.style('fill', function (d) {
				var n = byState[d.properties.name];
				return judged(n) ? color(n[0] / total(n)) : null;
			})
			.append('title').text(tip);
		var most = d3.max(states, function (d) { return total(byState[d.properties.name]); }) || 1;
		var radius = d3.scaleSqrt().domain([0, most]).range([0, 24]);
		svg.append('g').selectAll('circle')
			.data(states.filter(function (d) { return total(byState[d.properties.name]) > 0; }))
			.join('circle').attr('class', 'geo-calls')
			.attr('cx', function (d) { return path.centroid(d)[0]; })
			.attr('cy', function (d) { return path.centroid(d)[1]; })
			.attr('r', function (d) { return Math.max(2, radius(total(byState[d.properties.name]))); });

		var legend = document.createElement('div');
		legend.className = 'geo__legend';
		legend.innerHTML = '<span class="geo__end">unhealthy</span>'
			+ '<span class="geo__scale" style="background:linear-gradient(to right,' + colors.join(',') + ')" title="'
			+ 'Share of calls completed: ' + Math.round(opts.unhealthy * 100) + '% or less is unhealthy, '
			+ Math.round(opts.healthy * 100) + '% or more is healthy, fair between"></span>'
			+ '<span class="geo__end">healthy</span>'
			+ '<span class="geo__note">completed ≤' + Math.round(opts.unhealthy * 100) + '% … ≥' + Math.round(opts.healthy * 100) + '%</span>'
			+ '<span class="geo__note"><i class="geo__key geo__key--none"></i>fewer than ' + opts.minCalls + ' calls</span>'
			+ '<span class="geo__note"><i class="geo__key geo__key--dot"></i>size: calls</span>';
		wrap.appendChild(legend);
		if (opts.foot) {
			var foot = document.createElement('div');
			foot.className = 'geo__foot';
			foot.textContent = opts.foot;
			wrap.appendChild(foot);
		}
	}

	/* The network map: each site where it is, lines from where calls arrive
	   to the cluster and from the cluster to where calls are sent, each mark in
	   the stoplight colour of its health AND a shape that says the same: a
	   circle working, a diamond in trouble, a square down, a hollow circle for
	   no data. Sites close enough to overlap share one mark, the worst of
	   them until the viewer zooms in far enough to part them (opts.view, the
	   viewer's zoom and position, kept by the caller across refreshes, and
	   opts.onView(view) told of each change); clicking a place zooms in: the servers and SIP peers there (members
	   of kind 'server' and 'sip') on spokes, and beside them the other
	   connections listed by kind, worst first, each with its state in words.
	   Past networkMap.maxSpokes spokes the names no longer read: the place
	   is drawn alone and everything goes in the list.
	   model: { sites: [{ name, city, lat, lon, state, members: [{ label, state,
	   note, kind }] }], links: [{ from, to, state, note }] }; a state is up, warn,
	   down or none. atlases: { us, world }. opts.zoomed: the key of the place
	   to show zoomed in (kept by the caller across refreshes); opts.onZoom(key)
	   is told when the viewer zooms in or out. opts.zoomSite: a site's name to
	   zoom to now, animated (null zooms out, undefined leaves it); opts.focus:
	   a member to mark when its place is zoomed in. opts.onServer(name): a
	   server spoke was clicked. opts.onPeer(host): a SIP peer or a refusing
	   server (a member's `peer`) was clicked (null: let it go); opts.peer, the
	   one chosen. opts.onBus(name): a bus subscription in a
	   place's list was clicked (null: let it go); opts.bus, the one chosen.
	   opts.onSite(names): the viewer zoomed in on a
	   place (its sites' names) or out (null). Over the map: in the lower left,
	   opts.credit, a source's attribution; in the upper left, opts.unknown,
	   what the map cannot place ([{ label, state, title, site, href, target }]:
	   its mark and name open its diagram, as a place's does, when `site` (a
	   model site) is given, and "edit" opens `href`, the setting that would
	   place it), in a box that folds
	   (opts.unknownOpen; opts.onUnknown(open) is told). The
	   legend sits beside the zoom buttons, over the map, taking no room. */
	var NET_RANK = { down: 3, warn: 2, up: 1, none: 0 };
	var NET_WORD = { up: 'working', warn: 'trouble', down: 'down', none: 'no data' };

	function netWorst(states) {
		return states.reduce(function (w, s) { return (NET_RANK[s] || 0) > (NET_RANK[w] || 0) ? s : w; }, 'none');
	}

	function netColor(state) {
		return token({ up: '--geo-good', warn: '--geo-fair', down: '--geo-bad' }[state] || '--ink-3');
	}

	/* One mark: the shape carries the state as the colour does. */
	function netMark(g, state, r) {
		var mark;
		switch (state) {
		case 'down':
			mark = g.append('rect').attr('x', -r).attr('y', -r).attr('width', 2 * r).attr('height', 2 * r);
			break;
		case 'warn':
			mark = g.append('rect').attr('x', -r * 0.9).attr('y', -r * 0.9).attr('width', 1.8 * r).attr('height', 1.8 * r)
				.attr('transform', 'rotate(45)');
			break;
		default:
			mark = g.append('circle').attr('r', r);
		}
		mark.attr('class', 'net-mark net-mark--' + state).style('fill', state === 'none' ? null : netColor(state));
		return mark;
	}

	/* The connections at a zoomed-in place that are not drawn, by kind; the
	   kind with the worst member comes first, and the worst member first in it. */
	var NET_KINDS = { refusal: 'Refusals', server: 'Servers', sip: 'SIP peers', pool: 'Databases', remote: 'Services', bus: 'Event bus' };

	function netList(list, p, rows, opts) {
		var head = document.createElement('div');
		head.className = 'net__places';
		head.textContent = p.sites.map(function (s) { return s.name; }).join(' · ');
		list.appendChild(head);
		var by = {}, order = Object.keys(NET_KINDS);
		rows.forEach(function (r) { (by[r.kind] = by[r.kind] || []).push(r); });
		var worst = function (rs) { return Math.max.apply(null, rs.map(function (r) { return NET_RANK[r.state] || 0; })); };
		Object.keys(by).sort(function (a, b) { return worst(by[b]) - worst(by[a]) || order.indexOf(a) - order.indexOf(b); })
			.forEach(function (k) {
				var h = document.createElement('div');
				h.className = 'net__group';
				h.textContent = NET_KINDS[k] || k;
				list.appendChild(h);
				by[k].sort(function (a, b) { return (NET_RANK[b.state] || 0) - (NET_RANK[a.state] || 0) || (a.label < b.label ? -1 : 1); })
					.forEach(function (r) {
						var row = document.createElement('div');
						row.className = 'net__row';
						row.innerHTML = '<svg viewBox="-10 -10 20 20" width="12" height="12"><g></g></svg><span class="net__row-label"></span><span class="net__row-note"></span>';
						netMark(d3.select(row.querySelector('g')), r.state, 6);
						row.querySelector('.net__row-label').textContent = r.label;
						row.querySelector('.net__row-note').textContent = r.where + NET_WORD[r.state] + (r.note ? ' · ' + r.note : '');
						row.title = r.site + ' · ' + r.label + ': ' + NET_WORD[r.state] + (r.note ? ' · ' + r.note : '');
						/* A bus subscription narrows Operations to it, where its copies
						   on each server are shown; again, every issue. */
						if (r.peer && !r.bus && opts && opts.onPeer) {
							var pon = opts.peer === r.peer;
							row.className += ' net__row--pick' + (pon ? ' net__row--on' : '');
							row.title += '\nClick: ' + (pon ? 'every call again' : 'the calls ' + r.peer + ' failed, in Applications and Calls');
							row.addEventListener('click', function () { opts.onPeer(pon ? null : r.peer); });
						}
						if (r.bus && opts && opts.onBus) {
							var on = opts.bus === r.bus;
							row.className += ' net__row--pick' + (on ? ' net__row--on' : '');
							row.title += '\nClick: ' + (on ? 'every issue in Operations again' : 'its detail in Operations');
							row.addEventListener('click', function () { opts.onBus(on ? null : r.bus); });
						}
						list.appendChild(row);
					});
			});
		if (!rows.length) list.appendChild(document.createTextNode('No other connections reported here.'));
	}

	/* Shortens an SVG text, ending it with an ellipsis, until it is no wider
	   than `room` (in the drawing's units). */
	function fitText(node, room) {
		if (!node || !node.getComputedTextLength || room <= 0) return;
		var full = node.textContent;
		if (node.getComputedTextLength() <= room) return;
		var lo = 0, hi = full.length;
		while (lo < hi) {
			var mid = Math.ceil((lo + hi) / 2);
			node.textContent = full.slice(0, mid).trimEnd() + '…';
			if (node.getComputedTextLength() <= room) lo = mid; else hi = mid - 1;
		}
		node.textContent = full.slice(0, lo).trimEnd() + '…';
	}

	function networkMap(el, atlases, model, opts) {
		opts = opts || {};
		el.textContent = '';
		var wrap = document.createElement('div');
		wrap.className = 'net';
		el.appendChild(wrap);

		var placed = model.sites.filter(function (s) { return s.lat != null && s.lon != null; });
		var stage = document.createElement('div');
		stage.className = 'net__stage';
		wrap.appendChild(stage);
		var list = document.createElement('div');
		list.className = 'net__list';
		list.hidden = true;
		/* The projection, land and shared marks are the portal's map base
		   (/blade/portal/lib/blade-map.js), the same one Trace's route map uses. */
		var base = BladeMap.canvas(stage, atlases, placed, 'Network map');
		var svg = base.svg, zoom = base.layer, W = base.W, H = base.H;
		/* The viewer zooms (wheel, pinch, the buttons) and drags the map. The
		   marks and lines keep their size on screen, and places that share a
		   mark are grouped again at each scale, so a crowded mark comes apart
		   as the viewer zooms in. Names show on hover; a place in trouble or
		   down keeps its name showing. */
		var marks = zoom.append('g'), places = [], byName = {}, drawnK = null;
		function drawMarks(k) {
			if (k === drawnK) return;
			drawnK = k;
			marks.selectAll('*').remove();
			var grouped = BladeMap.places(placed, base.project, 18 / k);
			places = grouped.list;
			byName = grouped.byName;
			places.forEach(function (p) {
				p.state = netWorst(p.sites.map(function (s) { return s.state; }));
				p.key = p.sites.map(function (s) { return s.name; }).sort().join(' + ');
				var home = p.sites.filter(function (s) { return (s.roles || []).indexOf('cluster') >= 0; })[0] || p.sites[0];
				p.label = home.name + (p.sites.length > 1 ? ' + ' + (p.sites.length - 1) : '');
			});
			model.links.forEach(function (l) {
				var a = byName[l.from], b = byName[l.to];
				if (!a || !b || a === b) return;
				var d = BladeMap.arc(a.x, a.y, b.x, b.y);
				marks.append('path').attr('class', 'net-link').attr('d', d).style('stroke', netColor(l.state));
				/* A line opens the place at its far end: the one that is not the
				   cluster's (its other end, when both are). */
				var far = (b.sites || []).some(function (s) { return (s.roles || []).indexOf('cluster') >= 0; }) ? a : b;
				marks.append('path').attr('class', 'net-link-hit').attr('d', d)
					.on('click', function (ev) {
						ev.stopPropagation();
						zoomTo(far, true);
						if (opts.onSite) opts.onSite(far.sites.map(function (s) { return s.name; }));
					})
					.append('title').text(l.note + '\nClick: the site at its far end');
			});
			places.forEach(function (p) {
				var g = marks.append('g').attr('class', 'net-place' + (p.state === 'down' || p.state === 'warn' ? ' net-place--named' : ''))
					.attr('transform', 'translate(' + p.x.toFixed(2) + ',' + p.y.toFixed(2) + ') scale(' + (1 / k) + ')');
				// a target a finger or a slightly-off pointer can hit; the mark itself is small
				g.append('circle').attr('class', 'net-hit').attr('r', 20);
				netMark(g, p.state, p.sites.length > 1 ? 13 : 9);
				if (p.sites.length > 1) g.append('text').attr('class', 'net-count').attr('dy', '0.35em').text(p.sites.length);
				g.append('text').attr('class', 'net-name').attr('y', -20).text(p.label);
				g.append('title').text(p.sites.map(function (s) {
					return s.name + (s.city ? ' (' + s.city + ')' : '') + ': ' + NET_WORD[s.state]
						+ (s.summary ? ' · ' + s.summary : '');
				}).join('\n') + (p.sites.some(function (s) { return s.roles && s.roles.indexOf('cluster') >= 0; }) && opts.onSite
					? '\nClick: zoom in, and narrow Operations and the panels after it to this site.' : '\nClick to zoom in.'));
				g.on('click', function (ev) {
					ev.stopPropagation();
					zoomTo(p, true);
					if (opts.onSite) opts.onSite(p.sites.map(function (s) { return s.name; }));
				});
			});
		}
		var view = d3.zoomIdentity, before = null;
		var zb = d3.zoom().scaleExtent([1, 24]).translateExtent([[0, 0], [W, H]]).extent([[0, 0], [W, H]])
			// the viewer's own zoom and drag work on the whole map only, not a place's detail
			.filter(function (ev) { return back.hidden && (!ev.ctrlKey || ev.type === 'wheel') && !ev.button; })
			.on('zoom', function (ev) {
				zoom.attr('transform', ev.transform);
				drawMarks(ev.transform.k);
				if (back.hidden) { view = ev.transform; if (opts.onView) opts.onView({ x: view.x, y: view.y, k: view.k }); }
			});
		svg.call(zb).on('dblclick.zoom', null);

		var detail = svg.append('g').attr('class', 'net-detail');
		var back = document.createElement('button');
		back.type = 'button';
		back.className = 'net__back';
		back.textContent = '‹ whole map';
		back.hidden = true;
		back.addEventListener('click', function () { zoomTo(null, true); if (opts.onSite) opts.onSite(null); });
		wrap.appendChild(back);
		var tools = document.createElement('div');
		tools.className = 'net__zoom';
		[['+', 'Zoom in', function () { svg.transition().duration(250).call(zb.scaleBy, 2); }],
			['−', 'Zoom out', function () { svg.transition().duration(250).call(zb.scaleBy, 0.5); }],
			['⤢', 'The whole map', function () { svg.transition().duration(400).call(zb.transform, d3.zoomIdentity); }]]
			.forEach(function (b) {
				var btn = document.createElement('button');
				btn.type = 'button';
				btn.className = 'net__zoom-btn';
				btn.textContent = b[0];
				btn.title = b[1];
				btn.setAttribute('aria-label', b[1]);
				btn.addEventListener('click', b[2]);
				tools.appendChild(btn);
			});
		wrap.appendChild(tools);
		stage.appendChild(list);
		svg.on('click', function () { if (!back.hidden) { zoomTo(null, true); if (opts.onSite) opts.onSite(null); } });

		function zoomTo(p, animate) {
			var k = 3.2;
			if (p && back.hidden) before = view;
			var t = p ? d3.zoomIdentity.translate(W / 2 - k * p.x, H / 2 - k * p.y).scale(k) : before || view;
			back.hidden = !p;
			// named apart from the frame's ('frame') transition, which would otherwise cancel this one
			(animate ? svg.transition('zoom').duration(550) : svg).call(zb.transform, t);
			if (!p) before = null;
			detail.selectAll('*').remove();
			list.hidden = !p;
			list.textContent = '';
			wrap.classList.toggle('net--zoomed', !!p);
			wrap.classList.toggle('net--detail', !!p);
			if (opts.onZoom) opts.onZoom(p ? p.key : null);
			if (!p) {
				(animate ? svg.transition('frame').duration(550) : svg).attr('viewBox', '0 0 ' + W + ' ' + H);
				return;
			}
			var peers = [], others = [];
			p.sites.forEach(function (s) {
				(s.members.length ? s.members : [{ label: s.name, state: s.state, note: 'nothing reported', kind: 'server' }]).forEach(function (m) {
					var row = { label: m.label, state: m.state, site: s.name, note: m.note || '', kind: m.kind, bus: m.bus, peer: m.peer,
						where: p.sites.length > 1 ? s.name + ' · ' : '' };
					(m.kind === 'sip' || m.kind === 'server' ? peers : others).push(row);
				});
			});
			/* Too many to draw: the servers stay as spokes, the SIP peers join
			   the list. Only if the servers alone are too many do they go too. */
			var crowded = peers.length > networkMap.maxSpokes;
			if (crowded) {
				var servers = peers.filter(function (m) { return m.kind === 'server'; });
				others = peers.filter(function (m) { return m.kind !== 'server'; }).concat(others);
				peers = servers.length <= networkMap.maxSpokes ? servers : [];
				if (!peers.length) others = servers.concat(others);
			}
			/* The spokes: the servers and SIP peers, framed tight so their names read. */
			var cx = W / 2, cy = H / 2, ring = peers.length ? Math.min(170, 60 + peers.length * 16) : 0;
			var hw = ring + 250, hh = Math.max(ring + 60, hw * 0.62);
			(animate ? svg.transition('frame').duration(550) : svg).attr('viewBox', (cx - hw) + ' ' + (cy - hh) + ' ' + 2 * hw + ' ' + 2 * hh);
			var d = detail.attr('opacity', 0);
			// wider than the frame: a panel wider than the frame's shape shows past its sides
			d.append('rect').attr('class', 'net-backdrop').attr('x', cx - 4 * hw).attr('y', cy - 4 * hh).attr('width', 8 * hw).attr('height', 8 * hh);
			peers.forEach(function (m, i) {
				var a = -Math.PI / 2 + 2 * Math.PI * i / peers.length;
				var x = cx + ring * Math.cos(a), y = cy + ring * Math.sin(a);
				d.append('line').attr('class', 'net-spoke').attr('x1', cx).attr('y1', cy).attr('x2', x).attr('y2', y)
					.style('stroke', netColor(m.state));
				var g = d.append('g').attr('transform', 'translate(' + x.toFixed(1) + ',' + y.toFixed(1) + ')');
				netMark(g, m.state, 9);
				/* A spoke at the top or bottom has its words centred above or below
				   its mark; any other beside it, on the outside. Words wider than
				   the frame are shortened to fit; the hover has them whole. */
				var cos = Math.cos(a), right = cos >= -0.01, centred = Math.abs(cos) < 0.35, below = Math.sin(a) > 0;
				var anchor = centred ? 'middle' : right ? 'start' : 'end', tx = centred ? 0 : right ? 15 : -15;
				var room = centred ? 2 * Math.min(x - (cx - hw), cx + hw - x) - 8 : right ? cx + hw - x - tx - 4 : x + tx - (cx - hw) - 4;
				var focus = opts.focus && m.label === opts.focus;
				var name = g.append('text').attr('class', 'net-member' + (focus ? ' net-member--on' : ''))
					.attr('x', tx).attr('y', centred ? (below ? 26 : -30) : 0).attr('dy', centred ? 0 : '-0.1em')
					.attr('text-anchor', anchor).text((focus ? '▸ ' : '') + m.label);
				var note = g.append('text').attr('class', 'net-member-note').attr('x', tx).attr('y', centred ? (below ? 42 : -14) : 0)
					.attr('dy', centred ? 0 : '1.1em').attr('text-anchor', anchor).text(m.where + NET_WORD[m.state] + (m.note ? ' · ' + m.note : ''));
				fitText(name.node(), room);
				fitText(note.node(), room);
				g.append('title').text(m.site + ' · ' + m.label + ': ' + NET_WORD[m.state] + (m.note ? ' · ' + m.note : '')
					+ (m.kind === 'server' && opts.onServer ? '\nClick: Operations and the panels after it for ' + m.label + (focus ? ' (again: every server)' : '') : ''));
				if (m.kind === 'server' && opts.onServer) {
					g.attr('class', 'net-pick').on('click', function (ev) { ev.stopPropagation(); opts.onServer(m.label); });
				} else if (m.peer && opts.onPeer) {
					var pon = opts.peer === m.peer;
					g.attr('class', 'net-pick').on('click', function (ev) { ev.stopPropagation(); opts.onPeer(pon ? null : m.peer); });
					g.select('title').text(g.select('title').text() + '\nClick: ' + (pon ? 'every call again' : 'the calls ' + m.peer + ' failed, in Applications and Calls'));
				}
			});
			var c = d.append('g').attr('transform', 'translate(' + cx + ',' + cy + ')');
			netMark(c, p.state, 13);
			c.append('text').attr('class', 'net-name net-name--center').attr('y', -26).text(p.label);
			if (!peers.length) c.append('text').attr('class', 'net-member-note').attr('y', 34).attr('text-anchor', 'middle').text(crowded ? others.length + ' listed' : 'no servers or SIP peers here');
			d.on('click', function (ev) { ev.stopPropagation(); });
			(animate ? d.transition().delay(350).duration(300) : d).attr('opacity', 1);
			netList(list, p, others, opts);
		}

		var legend = document.createElement('div');
		legend.className = 'net__legend';
		legend.innerHTML = ['up', 'warn', 'down', 'none'].map(function (s) {
			return '<span class="net__key"><svg viewBox="-10 -10 20 20" width="12" height="12"><g></g></svg>' + NET_WORD[s] + '</span>';
		}).join('');
		legend.title = 'A line is the route between two sites. Point at a site for its name; click it for its servers and connections. Scroll or pinch to zoom, drag to move.';
		wrap.appendChild(legend);
		['up', 'warn', 'down', 'none'].forEach(function (s, i) {
			netMark(d3.select(legend.querySelectorAll('.net__key g')[i]), s, 6);
		});
		/* What the map cannot place still opens like a place: its diagram is
		   drawn over the middle of the map, which the backdrop covers. */
		(opts.unknown || []).forEach(function (u) {
			if (!u.site) return;
			u.place = { x: W / 2, y: H / 2, sites: [u.site], state: u.state || u.site.state, label: u.label, key: 'unplaced: ' + u.label };
		});
		if (opts.unknown && opts.unknown.length) {
			var box = document.createElement('div');
			box.className = 'net__unknown';
			var head = document.createElement('button');
			head.type = 'button';
			head.className = 'net__unknown-head';
			head.textContent = 'Not on the map · ' + opts.unknown.length;
			var rows = document.createElement('div');
			rows.className = 'net__unknown-rows';
			opts.unknown.forEach(function (u) {
				var row = document.createElement('div');
				row.className = 'net__unknown-row';
				var open = document.createElement(u.place ? 'button' : 'span');
				open.className = 'net__unknown-open';
				open.title = (u.title || '') + (u.place ? '\nClick: its servers and connections' : '');
				open.innerHTML = '<svg viewBox="-10 -10 20 20" width="11" height="11"><g></g></svg><span class="net__unknown-name"></span>';
				netMark(d3.select(open.querySelector('g')), u.state || 'none', 7);
				open.querySelector('.net__unknown-name').textContent = u.label;
				if (u.place) {
					open.type = 'button';
					open.addEventListener('click', function () {
						zoomTo(u.place, true);
						if (opts.onSite) opts.onSite(u.place.sites.map(function (s) { return s.name; }));
					});
				}
				row.appendChild(open);
				if (u.href) {
					var edit = document.createElement('a');
					edit.className = 'net__unknown-edit';
					edit.href = u.href;
					edit.target = u.target || '_blank';
					edit.textContent = 'edit';
					edit.title = 'The setting that places it on the map';
					row.appendChild(edit);
				}
				rows.appendChild(row);
			});
			var unfold = function (open) {
				rows.hidden = !open;
				head.setAttribute('aria-expanded', String(open));
				if (opts.onUnknown) opts.onUnknown(open);
			};
			unfold(opts.unknownOpen !== false);
			head.addEventListener('click', function () { unfold(rows.hidden); });
			box.appendChild(head);
			box.appendChild(rows);
			wrap.appendChild(box);
		}
		if (opts.credit) {
			var foot = document.createElement('a');
			foot.className = 'net__foot';
			foot.href = 'https://db-ip.com';
			foot.target = '_blank';
			foot.rel = 'noopener';
			foot.textContent = opts.credit;
			wrap.appendChild(foot);
		}
		var kept = opts.view;
		svg.call(zb.transform, kept ? d3.zoomIdentity.translate(kept.x, kept.y).scale(kept.k) : d3.zoomIdentity);
		if (opts.zoomSite !== undefined) {
			zoomTo(opts.zoomSite ? places.filter(function (p) {
				return p.sites.some(function (s) { return s.name === opts.zoomSite; });
			})[0] || null : null, true);
			return;
		}
		var zoomed = opts.zoomed && (places.filter(function (p) { return p.key === opts.zoomed; })[0]
			|| (opts.unknown || []).map(function (u) { return u.place; }).filter(function (p) { return p && p.key === opts.zoomed; })[0]);
		if (zoomed) zoomTo(zoomed, false);
	}

	networkMap.maxSpokes = 16;

	/* 65 -> "1:05", 3725 -> "1:02:05": a call length as people read one,
	   on the board and the report pages alike. */
	function clock(seconds) {
		if (seconds == null) return null;
		var t = Math.round(seconds), h = Math.floor(t / 3600), m = Math.floor(t / 60) % 60, sec = t % 60;
		var mm = h ? (m < 10 ? '0' : '') + m : String(m);
		return (h ? h + ':' : '') + mm + ':' + (sec < 10 ? '0' : '') + sec;
	}

	global.BladeCharts = {
		clock: clock,
		bar: bar, stackBar: stackBar, hbar: hbar, line: line, multiLine: multiLine, heatmap: heatmap,
		sparkline: sparkline, statesMap: statesMap, networkMap: networkMap, table: table, pickRow: pickRow, mark: netMark, stateWord: NET_WORD, message: message, fmt: fmt, token: token, bandPill: bandPill
	};
})(window);
