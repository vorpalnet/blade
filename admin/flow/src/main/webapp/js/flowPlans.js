// FSMAR Flow Editor — plans
//
// A plan is a name, such as "Gold", typed on the arrow where a kind of caller
// splits off. The plan is that arrow and everything after it: an arrow with no
// name of its own belongs to the plans of the arrows that lead into the box it
// leaves, and a named arrow after another plan's reads as a plan inside it
// ("Gold › Spanish"). Arrows before any name belong to no plan; every caller
// shares them.
//
// Plans are drawing only. The name rides the Transition cell's `plan`
// attribute and saves as `diagram.plans` (Plan.java), which the App Router
// never reads. Selecting a plan in the panel dims everything outside it, by
// style alone: no cell changes, nothing reaches the undo history.
//
// The arrow's condition stays where it always was, in its `when`. The builder
// here ("any of these sets, each all of these tests") writes that `when` for
// the author, so a rule such as "the GUCID is X, or the subscriber is Y" needs
// no hand-typed ${} or ||.

window.flowPlans = (function() {

	var SEP = ' › ';

	var BUILTINS = ['method', 'requestURI', 'region', 'regionLabel', 'directive',
		'hour', 'dayOfWeek', 'hash100', 'now', 'uuid'];

	// The builder's checks. `sym` is the expression operator; set and unset
	// test against the empty string, since an unset variable reads as ''.
	var CHECKS = [
		{ op: 'eq', label: 'equals', sym: '==', words: 'is' },
		{ op: 'ne', label: 'does not equal', sym: '!=', words: 'is not' },
		{ op: 'set', label: 'is set', words: 'is set' },
		{ op: 'unset', label: 'is not set', words: 'is not set' },
		{ op: 'matches', label: 'matches the pattern', sym: 'matches', words: 'matches' },
		{ op: 'contains', label: 'contains', sym: 'contains', words: 'contains' },
		{ op: 'insubnet', label: 'is in the subnet', sym: 'insubnet', words: 'is in' },
		{ op: 'lt', label: 'is less than', sym: '<', words: '<' },
		{ op: 'le', label: 'is at most', sym: '<=', words: '≤' },
		{ op: 'gt', label: 'is more than', sym: '>', words: '>' },
		{ op: 'ge', label: 'is at least', sym: '>=', words: '≥' }
	];

	function check(op) {
		for (var i = 0; i < CHECKS.length; i++) {
			if (CHECKS[i].op === op) return CHECKS[i];
		}
		return CHECKS[0];
	}

	function checkBySym(sym) {
		for (var i = 0; i < CHECKS.length; i++) {
			if (CHECKS[i].sym === sym) return CHECKS[i];
		}
		return null;
	}

	var theEditor = null;

	function graph() {
		return theEditor ? theEditor.graph : window.flowGraph;
	}

	function esc(s) {
		return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/</g, '&lt;')
				.replace(/>/g, '&gt;').replace(/"/g, '&quot;');
	}

	function isTransition(cell) {
		return cell && cell.edge && cell.value && cell.value.tagName === 'Transition';
	}

	function transitions(model) {
		var out = [];
		for (var id in model.cells) {
			if (isTransition(model.cells[id])) out.push(model.cells[id]);
		}
		return out;
	}

	function ownName(e) {
		return String(e.getAttribute('plan') || '').trim();
	}

	// ----- conditions: parse and write -----------------------------------------

	// Splits at `sep` where it is outside quotes and parentheses.
	function splitTop(s, sep) {
		var parts = [];
		var depth = 0;
		var inQuote = false;
		var start = 0;
		for (var i = 0; i < s.length; i++) {
			var c = s.charAt(i);
			if (inQuote) {
				if (c === '\\' && s.charAt(i + 1) === "'") {
					i++;
				} else if (c === "'") {
					inQuote = false;
				}
			} else if (c === "'") {
				inQuote = true;
			} else if (c === '(') {
				depth++;
			} else if (c === ')') {
				depth--;
			} else if (depth === 0 && s.substr(i, sep.length) === sep) {
				parts.push(s.substring(start, i));
				start = i + sep.length;
				i += sep.length - 1;
			}
		}
		parts.push(s.substring(start));
		return parts;
	}

	// Drops parentheses that wrap the whole of `s`.
	function stripParens(s) {
		s = s.trim();
		while (s.charAt(0) === '(' && s.charAt(s.length - 1) === ')') {
			var depth = 0;
			var inQuote = false;
			var wraps = true;
			for (var i = 0; i < s.length - 1; i++) {
				var c = s.charAt(i);
				if (inQuote) {
					if (c === '\\' && s.charAt(i + 1) === "'") i++;
					else if (c === "'") inQuote = false;
				} else if (c === "'") {
					inQuote = true;
				} else if (c === '(') {
					depth++;
				} else if (c === ')') {
					depth--;
					if (depth === 0) {
						wraps = false;
						break;
					}
				}
			}
			if (!wraps) break;
			s = s.substring(1, s.length - 1).trim();
		}
		return s;
	}

	var TEST_RE = /^\$\{([^}]+)\}\s*(==|!=|<=|>=|<|>|matches(?=[\s'])|contains(?=[\s'])|insubnet(?=[\s']))\s*(.*)$/;

	function parseTest(s) {
		var m = TEST_RE.exec(stripParens(s));
		if (!m) return null;
		var raw = m[3].trim();
		var value;
		if (raw.length >= 2 && raw.charAt(0) === "'" && raw.charAt(raw.length - 1) === "'") {
			value = raw.substring(1, raw.length - 1);
			if (/(^|[^\\])'/.test(value)) return null;
			value = value.replace(/\\'/g, "'");
		} else if (/^[^\s'()&|!]+$/.test(raw)) {
			value = raw;
		} else {
			return null;
		}
		var c = checkBySym(m[2]);
		if (!c) return null;
		if (value === '' && c.op === 'eq') return { v: m[1], op: 'unset', val: '' };
		if (value === '' && c.op === 'ne') return { v: m[1], op: 'set', val: '' };
		return { v: m[1], op: c.op, val: value };
	}

	// `when` as sets of tests (OR of ANDs), or null when it has another shape.
	// `true` is one empty set: everyone.
	function parse(when) {
		var s = String(when || '').trim();
		if (!s) return null;
		var groups = [];
		var ors = splitTop(s, '||');
		for (var i = 0; i < ors.length; i++) {
			var g = stripParens(ors[i]);
			if (g === 'true') {
				groups.push([]);
				continue;
			}
			var tests = [];
			var ands = splitTop(g, '&&');
			for (var j = 0; j < ands.length; j++) {
				var t = parseTest(ands[j]);
				if (!t) return null;
				tests.push(t);
			}
			groups.push(tests);
		}
		return groups;
	}

	// Quoted, so a GUCID such as '01234' stays text; a number in a < or >
	// test is written bare, as authors write it.
	function quote(v, op) {
		var s = String(v);
		if (/^(lt|le|gt|ge)$/.test(op) && /^-?\d+(\.\d+)?$/.test(s)) return s;
		return "'" + s.replace(/'/g, "\\'") + "'";
	}

	function writeTest(t) {
		if (t.op === 'set') return '${' + t.v + "} != ''";
		if (t.op === 'unset') return '${' + t.v + "} == ''";
		return '${' + t.v + '} ' + check(t.op).sym + ' ' + quote(t.val, t.op);
	}

	function write(groups) {
		var parts = groups.map(function(g) {
			if (g.length === 0) return 'true';
			var s = g.map(writeTest).join(' && ');
			return (groups.length > 1 && g.length > 1) ? '(' + s + ')' : s;
		});
		return parts.join(' || ');
	}

	// The condition in words, for the panel and tooltips.
	function describe(when) {
		var groups = parse(when);
		if (!groups) return when;
		return groups.map(function(g) {
			if (g.length === 0) return 'everyone';
			return g.map(function(t) {
				var c = check(t.op);
				return (t.op === 'set' || t.op === 'unset') ? t.v + ' ' + c.words
						: t.v + ' ' + c.words + ' ' + t.val;
			}).join(' and ');
		}).join(', or ');
	}


	// ----- selectors and samples ------------------------------------------------

	function selectorIds(cell) {
		var ids = [];
		if (!cell || !cell.value || !cell.value.childNodes) return ids;
		var kids = cell.value.childNodes;
		for (var i = 0; i < kids.length; i++) {
			if (kids[i].nodeType === 1 && kids[i].nodeName === 'selector') {
				var id = kids[i].getAttribute('id');
				if (id) ids.push(id);
			}
		}
		return ids;
	}

	// Selector ids anywhere in the diagram.
	function allSelectorIds() {
		var g = graph();
		var ids = [];
		if (!g) return ids;
		var cells = g.getModel().cells;
		for (var id in cells) {
			selectorIds(cells[id]).forEach(function(s) {
				if (ids.indexOf(s) < 0) ids.push(s);
			});
		}
		return ids;
	}

	// Selector ids on `source` and every state that can route to it: the
	// selectors that have run by the time this arrow is tested.
	function upstreamSelectorIds(source) {
		var ids = [];
		var seen = {};
		var queue = [source];
		while (queue.length > 0) {
			var v = queue.shift();
			if (!v || seen[v.id]) continue;
			seen[v.id] = true;
			selectorIds(v).forEach(function(s) {
				if (ids.indexOf(s) < 0) ids.push(s);
			});
			(v.edges || []).forEach(function(e) {
				if (isTransition(e) && e.target === v && e.source) queue.push(e.source);
			});
		}
		return ids;
	}

	// A selector writes ${id}, and derived values as ${id.part}.
	function isSet(name, ids) {
		if (BUILTINS.indexOf(name) >= 0 || name.indexOf('now:') === 0) return true;
		for (var i = 0; i < ids.length; i++) {
			if (name === ids[i] || name.indexOf(ids[i] + '.') === 0) return true;
		}
		return false;
	}

	function variablesOf(when) {
		var names = [];
		var re = /\$\{([^}]+)\}/g;
		var m;
		while ((m = re.exec(String(when || ''))) !== null) {
			if (names.indexOf(m[1]) < 0) names.push(m[1]);
		}
		return names;
	}

	function unsetVariables(when, ids) {
		return variablesOf(when).filter(function(v) { return !isSet(v, ids); });
	}


	function sampleFor(t) {
		var n = parseFloat(t.val);
		switch (t.op) {
		case 'eq':
		case 'contains':
			return t.val;
		case 'ne':
			return t.val === 'other' ? 'another' : 'other';
		case 'set':
			return 'present';
		case 'unset':
			return '';
		case 'insubnet':
			var base = String(t.val).split('/')[0];
			var m = /^(\d+\.\d+\.\d+\.)(\d+)$/.exec(base);
			return m ? m[1] + (Math.min(254, parseInt(m[2], 10) + 1)) : base;
		case 'lt':
			return isNaN(n) ? '' : String(n - 1);
		case 'gt':
			return isNaN(n) ? '' : String(n + 1);
		case 'le':
		case 'ge':
			return isNaN(n) ? '' : String(n);
		case 'matches':
			return sampleForPattern(t.val);
		}
		return '';
	}

	// A string a simple pattern matches: digits classes become 5s. Anything
	// richer is left blank for the author to fill in.
	function sampleForPattern(p) {
		var s = String(p).replace(/^\^/, '').replace(/\$$/, '');
		s = s.replace(/\\d\{(\d+)\}/g, function(_, n) { return new Array(parseInt(n, 10) + 1).join('5'); });
		s = s.replace(/\\d[+*]?/g, '5').replace(/\\\+\?/g, '').replace(/\\(.)/g, '$1');
		return /[\[\](){}|?*+^$\\]/.test(s) ? '' : s;
	}


	// ----- builder rows -----------------------------------------------------------

	function checkOptions(selected) {
		return CHECKS.map(function(c) {
			return '<option value="' + c.op + '"' + (c.op === selected ? ' selected' : '') + '>' +
				esc(c.label) + '</option>';
		}).join('');
	}

	function testRowHtml(t) {
		t = t || { v: '', op: 'eq', val: '' };
		var noValue = (t.op === 'set' || t.op === 'unset');
		return '<div class="pe-test">' +
			'<input class="pe-var" type="text" list="pe-vars" placeholder="variable" value="' + esc(t.v) + '">' +
			'<select class="pe-op">' + checkOptions(t.op) + '</select>' +
			'<input class="pe-val" type="text" placeholder="value" value="' + esc(t.val) + '"' +
				(noValue ? ' style="visibility:hidden;"' : '') + '>' +
			'<a href="#" class="pe-del-test" title="Remove this test" aria-label="Remove this test">&#10005;</a>' +
			'</div>';
	}

	function groupHtml(tests) {
		var rows = (tests && tests.length > 0) ? tests.map(testRowHtml).join('') : testRowHtml(null);
		return '<fieldset class="pe-group"><legend>All of these</legend>' + rows +
			'<a href="#" class="pe-add-test">and another test</a>' +
			'<a href="#" class="pe-del-group" title="Remove this set of tests">remove set</a></fieldset>';
	}


	// ----- which arrows are in which plan ---------------------------------------

	var computed = null;

	// Every arrow's plans, as paths ("Gold", "Gold › Spanish"). Worked out by
	// spreading names forward until nothing changes: an arrow takes the paths
	// of the box it leaves, extended by its own name, and hands them to the box
	// it enters. A name already in a path is not added again, so loops end.
	// The empty path is "callers on no plan": it starts at every box nothing
	// leads into, so a box both Gold and unplanned callers reach passes both on.
	function compute() {
		if (computed) return computed;
		var g = graph();
		var byEdge = {};
		var byBox = {};
		var edges = g ? transitions(g.getModel()).filter(function(e) { return e.source && e.target; }) : [];
		var changed = true;
		for (var pass = 0; changed && pass < 100; pass++) {
			changed = false;
			edges.forEach(function(e) {
				var from = byBox[e.source.id] || [''];
				var own = ownName(e);
				var paths = own
					? from.map(function(p) {
						if (p === '') return own;
						return p.split(SEP).indexOf(own) >= 0 ? p : p + SEP + own;
					})
					: from.slice();
				byEdge[e.id] = unique(paths);
				var into = byBox[e.target.id] || (byBox[e.target.id] = []);
				byEdge[e.id].forEach(function(p) {
					if (into.indexOf(p) < 0) {
						into.push(p);
						changed = true;
					}
				});
			});
		}
		computed = { edges: edges, byEdge: byEdge, byBox: byBox };
		return computed;
	}

	function unique(list) {
		var out = [];
		list.forEach(function(x) { if (out.indexOf(x) < 0) out.push(x); });
		return out;
	}

	// The plans an arrow is in; arrows only unplanned callers take have none.
	function pathsOf(e) {
		return (compute().byEdge[e.id] || []).filter(function(p) { return p !== ''; });
	}

	function boxPaths(v) {
		return (compute().byBox[v.id] || []).filter(function(p) { return p !== ''; });
	}

	function unplannedReach(v) {
		var b = compute().byBox[v.id];
		return !b || b.indexOf('') >= 0;
	}

	// Every plan path and its ancestors, sorted so each sits under its parent.
	function allPaths() {
		var set = [];
		var c = compute();
		c.edges.forEach(function(e) {
			(c.byEdge[e.id] || []).forEach(function(p) {
				if (p === '') return;
				var parts = p.split(SEP);
				for (var i = 1; i <= parts.length; i++) {
					var q = parts.slice(0, i).join(SEP);
					if (set.indexOf(q) < 0) set.push(q);
				}
			});
		});
		return set.sort(function(a, b) {
			var pa = a.split(SEP), pb = b.split(SEP);
			for (var i = 0; i < Math.min(pa.length, pb.length); i++) {
				if (pa[i] !== pb[i]) return pa[i] < pb[i] ? -1 : 1;
			}
			return pa.length - pb.length;
		});
	}

	function inside(p, path) {
		return p === path || p.indexOf(path + SEP) === 0;
	}

	// The arrows carrying `path`'s own name, where its callers split off.
	function entries(path) {
		var last = path.split(SEP).pop();
		var c = compute();
		return c.edges.filter(function(e) {
			return ownName(e) === last && (c.byEdge[e.id] || []).some(function(p) { return p === path; });
		});
	}

	// The cells a plan's view keeps: its arrows and those of the plans inside
	// it, plus the way in, the arrows that lead to where its callers split
	// off (shared arrows and the enclosing plans'), and every box they touch.
	function viewOf(path) {
		var c = compute();
		var keep = {};
		c.edges.forEach(function(e) {
			if ((c.byEdge[e.id] || []).some(function(p) { return inside(p, path); })) keep[e.id] = e;
		});
		var queue = entries(path).map(function(e) { return e.source; });
		var seen = {};
		while (queue.length > 0) {
			var v = queue.shift();
			if (!v || seen[v.id]) continue;
			seen[v.id] = true;
			c.edges.forEach(function(e) {
				if (e.target !== v) return;
				var ps = c.byEdge[e.id] || [];
				var leadsIn = ps.some(function(p) { return p === '' || path.indexOf(p + SEP) === 0; });
				if (leadsIn) {
					keep[e.id] = e;
					queue.push(e.source);
				}
			});
		}
		Object.keys(keep).forEach(function(id) {
			var e = keep[id];
			keep[e.source.id] = e.source;
			keep[e.target.id] = e.target;
		});
		return keep;
	}

	// ----- showing one plan --------------------------------------------------------

	var showing = null;   // the plan path in view, or null for everything
	var shownIds = null;  // ids of the cells drawn while a plan is in view
	var viewBefore = null; // zoom and scroll to go back to on "show everything"

	// Showing a plan hides everything outside it and zooms to fit what is
	// left. Visibility only, through graph.isCellVisible: no cell changes and
	// nothing reaches the undo history. Clicking the plan again, or "show
	// everything", puts the whole diagram and the old zoom back.
	function show(path) {
		var g = graph();
		var next = (path && path !== showing) ? path : null;
		if (next && !showing) {
			viewBefore = { scale: g.view.scale, tx: g.view.translate.x, ty: g.view.translate.y };
		}
		showing = next;
		markShown();
		g.refresh();
		if (showing) {
			fitClear(g);
		} else if (viewBefore) {
			g.view.scaleAndTranslate(viewBefore.scale, viewBefore.tx, viewBefore.ty);
			viewBefore = null;
		}
		render();
	}

	// Zooms the shown cells to fit the part of the canvas the floating
	// toolbar and inspector windows leave clear, at most 120%.
	function fitClear(g) {
		var c = g.container.getBoundingClientRect();
		var left = c.left, right = c.right;
		Array.prototype.forEach.call(document.querySelectorAll('.mxWindow'), function(w) {
			var r = w.getBoundingClientRect();
			if (r.width === 0 || r.width > c.width / 2) return;
			if (r.left - c.left < c.width / 2) left = Math.max(left, r.right);
			else right = Math.min(right, r.left);
		});
		var pad = 30;
		var b = g.getGraphBounds();
		var s = g.view.scale;
		var w = b.width / s, h = b.height / s;
		if (w <= 0 || h <= 0) return;
		var scale = Math.min((right - left - 2 * pad) / w, (c.height - 2 * pad) / h, 1.2);
		var x0 = b.x / s - g.view.translate.x, y0 = b.y / s - g.view.translate.y;
		var cx = (left + right) / 2 - c.left + g.container.scrollLeft;
		var cy = c.height / 2 + g.container.scrollTop;
		g.view.scaleAndTranslate(scale, cx / scale - x0 - w / 2, cy / scale - y0 - h / 2);
	}

	// Works out which cells the plan in view keeps.
	function markShown() {
		var g = graph();
		shownIds = null;
		if (showing) {
			var model = g.getModel();
			var keep = viewOf(showing);
			shownIds = {};
			Object.keys(keep).forEach(function(id) {
				shownIds[id] = true;
				// A box inside a group shows through the group's box.
				if (model.isVertex(keep[id])) {
					for (var x = model.getParent(keep[id]); x != null; x = model.getParent(x)) shownIds[x.id] = true;
				}
			});
			// Stand-ins for what lives on another page, and the dots for
			// requests an application sends itself, follow what they mark.
			for (var cid in model.cells) {
				var c = model.cells[cid];
				if (!c || !c.value || !c.value.nodeName) continue;
				var of = c.getAttribute && c.getAttribute('of');
				if (of && shownIds[of]) shownIds[cid] = true;
				if (c.value.nodeName === 'StartEdge' && c.target && shownIds[c.target.id]) {
					shownIds[cid] = true;
					if (c.source) shownIds[c.source.id] = true;
				}
			}
		}
	}

	var HIDEABLE = { State: 1, Gateway: 1, Transition: 1, Group: 1, Ref: 1, RefEdge: 1, Ingress: 1, Egress: 1, Start: 1, StartEdge: 1 };

	function hidden(cell) {
		if (!showing || !cell || !cell.value || !HIDEABLE[cell.value.nodeName]) return false;
		return !shownIds[cell.id];
	}

	// Installed before the merged-arrow pass (flowBundles), so arrows merge
	// among the ones still shown.
	function installVisibility(editor) {
		theEditor = editor;
		var g = editor.graph;
		var base = g.isCellVisible;
		g.isCellVisible = function(cell) {
			return !hidden(cell) && base.apply(this, arguments);
		};
	}

	// ----- the Plans panel ----------------------------------------------------------

	function createPanel() {
		var panel = document.createElement('div');
		panel.id = 'PlansPanel';
		panel.className = 'view-panel plans-panel';
		panel.innerHTML = '<div class="view-header"><b>Plans</b></div><div id="plan-list"></div>';
		return panel;
	}

	function render() {
		var box = document.getElementById('plan-list');
		if (!box) return;
		var paths = allPaths();
		if (showing && paths.indexOf(showing) < 0) {
			show(null);
			return;
		}
		if (paths.length === 0) {
			box.innerHTML = '<div class="view-empty">No plans yet. To make one, select an INVITE ' +
				'(or other) arrow and type a name, such as Gold, in its Plan box. The plan is that ' +
				'arrow and everything after it.</div>';
			return;
		}
		// One choice: what the canvas shows. "Everything", or one plan.
		var c = compute();
		function row(i, label, depth, count, tools, checked, title) {
			return '<label class="plan-row' + (checked ? ' plan-showing' : '') + '" data-i="' + i + '" title="' + esc(title) + '">' +
				'<input type="radio" name="plan-show"' + (checked ? ' checked' : '') + '>' +
				'<span class="plan-name" style="padding-left:' + (depth * 14) + 'px;">' +
					(depth > 0 ? '<span class="plan-inside">\u2514 </span>' : '') + esc(label) + '</span>' +
				'<span class="plan-uses">' + count + '</span>' + tools + '</label>';
		}
		var html = row(-1, 'Everything', 0, '', '', !showing, 'Show every box and arrow');
		paths.forEach(function(path, i) {
			var parts = path.split(SEP);
			var arrows = c.edges.filter(function(e) {
				return (c.byEdge[e.id] || []).some(function(p) { return inside(p, path); });
			}).length;
			var tools = '<span class="plan-tools">' +
				'<button type="button" class="plan-sim" title="Simulate a caller on ' + esc(path) + '" aria-label="Simulate">\u25b6</button>' +
				'<button type="button" class="plan-rename" title="Rename ' + esc(parts[parts.length - 1]) + ' on every arrow" aria-label="Rename">\u270e</button>' +
				'</span>';
			html += row(i, parts[parts.length - 1], parts.length - 1, arrows + (arrows === 1 ? ' arrow' : ' arrows'),
					tools, path === showing, 'Show only ' + path + '. Double-click the name to rename it.');
		});
		box.innerHTML = html;
		Array.prototype.forEach.call(box.querySelectorAll('.plan-row'), function(item) {
			var i = parseInt(item.getAttribute('data-i'), 10);
			var path = i < 0 ? null : paths[i];
			item.querySelector('input').onchange = function() { pick(path); };
			if (path === null) return;
			item.querySelector('.plan-sim').onclick = function(e) { e.preventDefault(); simulate(path); };
			item.querySelector('.plan-rename').onclick = function(e) {
				e.preventDefault();
				startRename(item, path.split(SEP).pop());
			};
			item.querySelector('.plan-name').ondblclick = function(e) {
				e.preventDefault();
				startRename(item, path.split(SEP).pop());
			};
		});
	}

	// Shows `path`, or everything for null; picking what is already shown
	// does nothing.
	function pick(path) {
		if (path === showing) return;
		show(path);
	}

	// Swaps the name for a text box; Enter renames it on every arrow, Escape
	// or leaving the box keeps it.
	function startRename(item, oldName) {
		var a = item.querySelector('.plan-name');
		var depth = a.style.paddingLeft;
		var input = document.createElement('input');
		input.style.marginLeft = depth;
		input.type = 'text';
		input.value = oldName;
		input.className = 'plan-rename-box';
		a.parentNode.replaceChild(input, a);
		input.focus();
		input.select();
		var done = false;
		function finish(commit) {
			if (done) return;
			done = true;
			var name = input.value.trim();
			if (commit && name && name !== oldName) {
				rename(oldName, name);
			} else {
				render();
			}
		}
		input.onkeydown = function(e) {
			if (e.key === 'Enter') finish(true);
			if (e.key === 'Escape') finish(false);
		};
		input.onblur = function() { finish(false); };
	}

	function rename(oldName, name) {
		var model = graph().getModel();
		// Move the view to the new name first: the change listener re-shows it.
		if (showing) {
			showing = showing.split(SEP).map(function(n) { return n === oldName ? name : n; }).join(SEP);
		}
		model.beginUpdate();
		try {
			transitions(model).forEach(function(e) {
				if (ownName(e) === oldName) model.execute(new mxCellAttributeChange(e, 'plan', name));
			});
		} finally {
			model.endUpdate();
		}
	}

	// A caller on `path`: for each name along it, the first arrow it is named
	// on supplies values that pass its condition.
	function sampleValues(path) {
		var out = {};
		var parts = path.split(SEP);
		for (var i = 1; i <= parts.length; i++) {
			var e = entries(parts.slice(0, i).join(SEP))[0];
			var when = e ? e.getAttribute('when') : '';
			if (!when) continue;
			variablesOf(when).forEach(function(v) { if (!(v in out)) out[v] = ''; });
			var groups = parse(when);
			if (groups && groups.length > 0) {
				groups[0].forEach(function(t) { out[t.v] = sampleFor(t); });
			}
		}
		return out;
	}

	function simulate(path) {
		if (!window.flowSimulate || !theEditor) return;
		window.flowSimulate.simulatePlan(theEditor, path, sampleValues(path));
	}

	// ----- the transition inspector ---------------------------------------------

	// Fills the Plan box: the arrow's own name, or a placeholder saying what it
	// inherits, and a note with its plans and any variable in its condition
	// that no selector before it sets.
	function loadTransition(cell) {
		var $in = $('#transition-plan');
		if ($in.length === 0 || !isTransition(cell)) return;
		var names = [];
		transitions(graph().getModel()).forEach(function(e) {
			var n = ownName(e);
			if (n && names.indexOf(n) < 0) names.push(n);
		});
		$('#transition-plan-names').html(names.sort().map(function(n) {
			return '<option value="' + esc(n) + '">';
		}).join(''));
		$in.val(ownName(cell));
		var from = cell.source ? boxPaths(cell.source) : [];
		var alsoUnplanned = !cell.source || unplannedReach(cell.source);
		$in.attr('placeholder', from.length === 0 ? 'none: callers on no plan'
				: 'inherits ' + from.join(', ') + (alsoUnplanned ? ', and callers on no plan' : ''));
		var note = '';
		var paths = pathsOf(cell);
		if (ownName(cell) && paths.length > 0) note = 'In ' + esc(paths.join(', ')) + '.';
		var unset = unsetVariables(cell.getAttribute('when') || '', upstreamSelectorIds(cell.source));
		if (unset.length > 0) {
			note += (note ? '<br>' : '') + 'No selector before this arrow sets ' +
				unset.map(function(v) { return '<code>${' + esc(v) + '}</code>'; }).join(', ') + '.';
		}
		$('#transition-plan-note').html(note).css('display', note ? '' : 'none');
	}

	function bindInspector() {
		$(document).off('change.flowPlan', '#transition-plan').on('change.flowPlan', '#transition-plan', function() {
			var cell = window.flowSelectedCell;
			if (!isTransition(cell)) return;
			var name = $(this).val().trim();
			graph().getModel().execute(new mxCellAttributeChange(cell, 'plan', name || null));
			loadTransition(cell);
		});
		$(document).off('change.flowPlan', '#transition-when').on('change.flowPlan', '#transition-when', function() {
			window.setTimeout(function() { loadTransition(window.flowSelectedCell); }, 0);
		});
		$(document).off('click.flowPlan', '#transition-build').on('click.flowPlan', '#transition-build', function() {
			if (isTransition(window.flowSelectedCell)) openBuilder(window.flowSelectedCell);
			return false;
		});
	}

	// ----- the condition builder ---------------------------------------------------

	// Writes an arrow's `when` as sets of tests. A condition of another shape
	// opens as text.
	function openBuilder(cell) {
		var start = cell.getAttribute('when') || '';
		var startGroups = start ? parse(start) : [[]];
		var textMode = !!start && !startGroups;
		var vars = upstreamSelectorIds(cell.source).concat(BUILTINS).sort();

		var div = document.createElement('div');
		div.className = 'plan-editor';
		div.innerHTML =
			'<datalist id="pe-vars">' + vars.map(function(v) { return '<option value="' + esc(v) + '">'; }).join('') + '</datalist>' +
			'<label class="vorpal-label">This arrow is taken when any of these sets of tests passes</label>' +
			'<div id="pe-builder">' +
				'<div id="pe-groups"></div>' +
				'<a href="#" id="pe-add-group">or another set of tests</a>' +
			'</div>' +
			'<textarea id="pe-text" class="vorpal-mono" style="display:none;"></textarea>' +
			'<div class="pe-mode"><a href="#" id="pe-mode">edit as text</a></div>' +
			'<label class="vorpal-label">Condition</label>' +
			'<div id="pe-preview" class="vorpal-mono"></div>' +
			'<div id="pe-message" class="plan-warn" style="display:none;"></div>' +
			'<div class="vorpal-toolbar" style="margin-top:10px;">' +
				'<button id="pe-save" type="button" class="vorpal-btn">Use this condition</button>' +
				'<button id="pe-cancel" type="button" class="vorpal-btn vorpal-btn-secondary">Cancel</button>' +
			'</div>';

		var target = cell.target ? (cell.target.getAttribute('label') || '') : '';
		var wnd = new mxWindow('Condition: ' + (cell.getAttribute('label') || '') + ' to ' + target, div,
				120, 90, 560, 460, true, true);
		wnd.setClosable(true);
		wnd.setScrollable(true);
		wnd.setVisible(true);

		var groupsBox = div.querySelector('#pe-groups');
		var text = div.querySelector('#pe-text');
		var message = div.querySelector('#pe-message');

		function say(msg) {
			message.style.display = msg ? '' : 'none';
			message.textContent = msg || '';
		}

		function drawGroups(groups) {
			groupsBox.innerHTML = groups.map(groupHtml).join('<div class="pe-or">or</div>');
		}

		function readGroups() {
			var groups = [];
			Array.prototype.forEach.call(groupsBox.querySelectorAll('.pe-group'), function(fs) {
				var tests = [];
				Array.prototype.forEach.call(fs.querySelectorAll('.pe-test'), function(row) {
					var v = row.querySelector('.pe-var').value.trim().replace(/^\$\{|\}$/g, '');
					if (!v) return;
					tests.push({ v: v, op: row.querySelector('.pe-op').value, val: row.querySelector('.pe-val').value });
				});
				if (tests.length > 0) groups.push(tests);
			});
			return groups;
		}

		function currentWhen() {
			if (textMode) return text.value.trim();
			var groups = readGroups();
			return groups.length > 0 ? write(groups) : '';
		}

		function update() {
			var w = currentWhen();
			div.querySelector('#pe-preview').textContent = w || '(none: the arrow is always taken)';
		}

		function setMode(toText) {
			if (toText) {
				text.value = currentWhen();
				textMode = true;
			} else {
				var groups = parse(text.value);
				if (text.value.trim() && !groups) {
					say('This condition is not a list of sets of tests, so it stays as text.');
					return;
				}
				textMode = false;
				drawGroups(groups && groups.length > 0 ? groups : [[]]);
			}
			say(null);
			div.querySelector('#pe-builder').style.display = textMode ? 'none' : '';
			text.style.display = textMode ? '' : 'none';
			div.querySelector('#pe-mode').textContent = textMode ? 'edit as tests' : 'edit as text';
			update();
		}

		if (textMode) {
			text.value = start;
			setMode(true);
		} else {
			drawGroups(startGroups && startGroups.length > 0 ? startGroups : [[]]);
			update();
		}

		div.addEventListener('input', update);
		div.addEventListener('change', function(e) {
			if (e.target.classList.contains('pe-op')) {
				var row = e.target.closest('.pe-test');
				var noValue = (e.target.value === 'set' || e.target.value === 'unset');
				row.querySelector('.pe-val').style.visibility = noValue ? 'hidden' : '';
			}
			update();
		});
		div.addEventListener('click', function(e) {
			var t = e.target;
			if (t.classList.contains('pe-add-test')) {
				e.preventDefault();
				var d = document.createElement('div');
				d.innerHTML = testRowHtml(null);
				t.parentNode.insertBefore(d.firstChild, t);
			} else if (t.classList.contains('pe-del-test')) {
				e.preventDefault();
				var fs = t.closest('.pe-group');
				t.closest('.pe-test').remove();
				if (!fs.querySelector('.pe-test')) {
					var d2 = document.createElement('div');
					d2.innerHTML = testRowHtml(null);
					fs.insertBefore(d2.firstChild, fs.querySelector('.pe-add-test'));
				}
				update();
			} else if (t.classList.contains('pe-del-group')) {
				e.preventDefault();
				// Remove the set and the "or" beside it, leaving typed values
				// in the other sets alone.
				var set = t.closest('.pe-group');
				var or = set.previousElementSibling || set.nextElementSibling;
				set.remove();
				if (or && or.classList.contains('pe-or')) or.remove();
				if (!groupsBox.querySelector('.pe-group')) drawGroups([[]]);
				update();
			} else if (t.id === 'pe-add-group') {
				e.preventDefault();
				var d3 = document.createElement('div');
				d3.innerHTML = '<div class="pe-or">or</div>' + groupHtml(null);
				while (d3.firstChild) groupsBox.appendChild(d3.firstChild);
			} else if (t.id === 'pe-mode') {
				e.preventDefault();
				setMode(!textMode);
			}
		});

		function close() {
			wnd.setVisible(false);
			wnd.destroy();
		}

		div.querySelector('#pe-cancel').onclick = close;
		div.querySelector('#pe-save').onclick = function() {
			var when = currentWhen();
			graph().getModel().execute(new mxCellAttributeChange(cell, 'when', when || null));
			if (window.flowSelectedCell === cell) {
				$('#transition-when').val(when);
				loadTransition(cell);
			}
			graph().refresh();
			close();
		};
	}

	// ----- the arrow label -------------------------------------------------------------

	// True when other Transition edges with the same source and SIP method
	// exist, so an arrow without a condition is that family's default.
	function hasSiblings(cell) {
		if (!cell || !cell.source || !cell.source.edges) return false;
		var method = cell.getAttribute('label') || '';
		for (var i = 0; i < cell.source.edges.length; i++) {
			var e = cell.source.edges[i];
			if (e !== cell && e.source === cell.source && isTransition(e)
					&& (e.getAttribute('label') || '') === method) {
				return true;
			}
		}
		return false;
	}

	// Canvas label for a Transition: the method, then the plan name typed on
	// it, else its condition in short form ("tier=gold", "RURI.demo matches
	// record|listen", joined by "and" / "or"), else "default" for the arrow
	// without a condition in a family. Long conditions are cut at 40
	// characters; the inspector has the whole thing. The stored `label`
	// attribute stays the bare SIP method.
	function displayLabel(cell) {
		var method = cell.getAttribute('label') || '';
		var own = ownName(cell);
		if (own) return method + ' \u00b7 ' + own;
		var when = String(cell.getAttribute('when') || '').trim();
		if (when) return method + ' \u00b7 ' + clip(shortCondition(when), 40);
		if (hasSiblings(cell)) return method + ' \u00b7 default';
		return method;
	}

	function shortCondition(when) {
		var groups = parse(when);
		if (!groups) return when.replace(/\$\{([^}]+)\}/g, '$1');
		return groups.map(function(tests) {
			if (tests.length === 0) return 'anyone';
			return tests.map(function(t) {
				switch (t.op) {
				case 'eq': return t.v + '=' + t.val;
				case 'ne': return t.v + '\u2260' + t.val;
				case 'set': return t.v + ' set';
				case 'unset': return 'no ' + t.v;
				default: return t.v + ' ' + check(t.op).words + ' ' + t.val;
				}
			}).join(' and ');
		}).join(' or ');
	}

	function clip(s, n) {
		return s.length > n ? s.substring(0, n - 1) + '\u2026' : s;
	}

	// ----- Branch on a value --------------------------------------------------------------

	function branchRowHtml(value, app) {
		return '<div class="plan-route-row">' +
			'<input class="br-value" type="text" placeholder="value" value="' + esc(value) + '">' +
			'<span>to</span>' +
			'<input class="br-app" type="text" placeholder="application" value="' + esc(app) + '">' +
			'<input class="br-plan" type="text" placeholder="plan name (optional)">' +
			'<a href="#" class="br-del" title="Remove this row" aria-label="Remove this row">&#10005;</a>' +
			'</div>';
	}

	// One arrow per value of one variable (`${tier} == 'gold'`), each named
	// for its plan, plus an optional default. Equality tests on one variable
	// cannot both match, so the arrows' order never matters.
	function showBranchDialog(sourceCell) {
		var div = document.createElement('div');
		div.className = 'plan-editor';
		var methods = window.flowMeta.methods().map(function(m) {
			return '<option>' + esc(m) + '</option>';
		}).join('');
		div.innerHTML =
			'<p>Sends each value of one variable to its own application: one arrow per row, ' +
				'with the condition <code>${variable} == \'value\'</code>. A plan name on a row ' +
				'names that arrow and everything after it; left blank, it is the value.</p>' +
			'<label class="vorpal-label">Variable</label>' +
			'<input id="br-variable" type="text" placeholder="tier">' +
			'<label class="vorpal-label">SIP Method</label>' +
			'<select id="br-method">' + methods + '</select>' +
			'<label class="vorpal-label">Values</label>' +
			'<div id="br-rows">' + branchRowHtml('', '') + branchRowHtml('', '') + '</div>' +
			'<a href="#" id="br-add">another value</a>' +
			'<label class="vorpal-label">Everyone else goes to <span class="hint">(leave blank for no default)</span></label>' +
			'<input id="br-default" type="text" placeholder="application">' +
			'<div id="br-message" class="plan-warn" style="display:none;"></div>' +
			'<div class="vorpal-toolbar" style="margin-top:10px;">' +
				'<button id="br-make" type="button" class="vorpal-btn">Add arrows</button>' +
				'<button id="br-cancel" type="button" class="vorpal-btn vorpal-btn-secondary">Cancel</button>' +
			'</div>';
		var wnd = new mxWindow('Branch on a value', div, 120, 100, 520, 470, true, true);
		wnd.setClosable(true);
		wnd.setScrollable(true);
		wnd.setVisible(true);
		function close() {
			wnd.setVisible(false);
			wnd.destroy();
		}
		function say(msg) {
			var m = div.querySelector('#br-message');
			m.style.display = msg ? '' : 'none';
			m.textContent = msg || '';
		}
		div.addEventListener('click', function(e) {
			if (e.target.classList.contains('br-del')) {
				e.preventDefault();
				e.target.closest('.plan-route-row').remove();
			} else if (e.target.id === 'br-add') {
				e.preventDefault();
				var d = document.createElement('div');
				d.innerHTML = branchRowHtml('', '');
				div.querySelector('#br-rows').appendChild(d.firstChild);
			}
		});
		div.querySelector('#br-cancel').onclick = close;
		div.querySelector('#br-make').onclick = function() {
			var variable = div.querySelector('#br-variable').value.trim().replace(/^\$\{|\}$/g, '');
			var rows = [];
			Array.prototype.forEach.call(div.querySelectorAll('.plan-route-row'), function(r) {
				var value = r.querySelector('.br-value').value.trim();
				var app = r.querySelector('.br-app').value.trim();
				if (value && app) {
					rows.push({ when: writeTest({ v: variable, op: 'eq', val: value }), app: app,
						plan: r.querySelector('.br-plan').value.trim() || value });
				}
			});
			if (!variable) { say('Name the variable to test, such as tier.'); return; }
			if (rows.length === 0) { say('Fill in at least one row: a value and the application it goes to.'); return; }
			close();
			addArrows(sourceCell, div.querySelector('#br-method').value, rows,
					div.querySelector('#br-default').value.trim());
		};
	}

	function addArrows(sourceCell, method, rows, defaultApp) {
		var g = graph();
		var model = g.getModel();
		var parent = g.getDefaultParent();
		model.beginUpdate();
		try {
			// States by label, and the last evaluation slot this trigger uses:
			// the new arrows go after whatever is already there.
			var byLabel = {};
			var maxSeq = -1;
			for (var id in model.cells) {
				var c = model.cells[id];
				if (!c || !c.value) continue;
				if (c.vertex && c.value.tagName === 'State') {
					byLabel[c.getAttribute('label') || ''] = c;
				}
				if (isTransition(c) && c.source === sourceCell
						&& (c.getAttribute('label') || '') === method) {
					var s = parseInt(c.getAttribute('seq'), 10);
					if (!isNaN(s) && s > maxSeq) maxSeq = s;
				}
			}
			var doc = sourceCell.value.ownerDocument;
			var geo = sourceCell.geometry || { x: 60, y: 60 };
			var all = rows.slice();
			if (defaultApp) all.push({ when: null, app: defaultApp, plan: null });
			for (var i = 0; i < all.length; i++) {
				var target = byLabel[all[i].app];
				if (!target) {
					var stateEl = doc.createElement('State');
					stateEl.setAttribute('label', all[i].app);
					target = g.insertVertex(parent, null, stateEl,
							geo.x + 220, geo.y + i * 120, 120, 48, 'state');
					byLabel[all[i].app] = target;
				}
				var txEl = doc.createElement('Transition');
				txEl.setAttribute('label', method);
				if (all[i].when) txEl.setAttribute('when', all[i].when);
				if (all[i].plan) txEl.setAttribute('plan', all[i].plan);
				txEl.setAttribute('seq', String(maxSeq + 1 + i));
				g.insertEdge(parent, null, txEl, sourceCell, target);
			}
		} finally {
			model.endUpdate();
		}
	}

	// ----- wiring -----------------------------------------------------------------------

	function install(editor) {
		theEditor = editor;
		var g = editor.graph;
		bindInspector();
		// Any edit can move a name or an arrow: work the plans out again, and
		// keep the view on the same plan if it still exists.
		g.getModel().addListener(mxEvent.CHANGE, function() {
			computed = null;
			// Keep the same plan in view, without moving the zoom; a plan
			// whose last name was removed drops back to everything (render).
			if (showing) {
				markShown();
				graph().refresh();
			}
			render();
			if (isTransition(window.flowSelectedCell)) loadTransition(window.flowSelectedCell);
		});
		render();
	}

	return {
		installVisibility: installVisibility,
		install: install,
		createPanel: createPanel,
		render: render,
		show: show,
		pathsOf: pathsOf,
		allPaths: allPaths,
		parse: parse,
		write: write,
		describe: describe,
		sampleValues: sampleValues,
		displayLabel: displayLabel,
		loadTransition: loadTransition,
		openBuilder: openBuilder,
		showBranchDialog: showBranchDialog
	};

})();
