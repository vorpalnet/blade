// FSMAR Flow Editor — merged arrows
//
// Arrows that run between the same two boxes on a page, in the same
// direction, draw as one arrow labelled with their methods
// ("INVITE ×3 · MESSAGE"). Hovering it lists every transition inside.
// Clicking it fans it out into the separate transitions, so each one can
// still be selected and edited; clicking anywhere else merges them again.
//
// "The same two boxes" is read on the page being shown: an arrow into a
// member of a group on this page counts as an arrow into the group's box,
// which is where most of the merging happens on a busy top page.
//
// Drawing only. Nothing in the model changes: the merged-away arrows are
// hidden through graph.isCellVisible, the label through
// convertValueToString, and export, layout and the inspector see every
// transition as before. The View panel's checkbox turns merging off.

window.flowBundles = (function() {

	var enabled = true;
	var editorRef = null;

	// Arrow id -> its bundle, for every arrow on the page in a bundle of two
	// or more. Rebuilt before each view validation.
	var bundleOf = {};
	// The bundle the person clicked, drawn fanned out. Keyed by its
	// "source>target" ids on this page.
	var openKey = null;

	function isArrow(cell) {
		return cell != null && cell.edge && cell.value != null
				&& (cell.value.nodeName === 'Transition' || cell.value.nodeName === 'RefEdge');
	}

	// The cell on `page` that holds `cell`, or null when `cell` is not on it.
	function onPage(model, page, cell) {
		var x = cell;
		while (x != null && model.getParent(x) !== page) {
			x = model.getParent(x);
		}
		return x;
	}

	function rebuild(graph, baseVisible) {
		bundleOf = {};
		if (!enabled) {
			return;
		}
		var model = graph.getModel();
		var page = graph.getDefaultParent();
		var byKey = {};
		var order = [];
		var cells = model.getDescendants(page);
		for (var i = 0; i < cells.length; i++) {
			var edge = cells[i];
			if (!isArrow(edge) || !baseVisible(edge)) {
				continue;
			}
			// Only arrows drawn on this page: not those inside a group here.
			var owner = model.getParent(edge);
			if (owner !== page) {
				continue;
			}
			var s = onPage(model, page, model.getTerminal(edge, true));
			var t = onPage(model, page, model.getTerminal(edge, false));
			if (s == null || t == null || s === t) {
				continue;
			}
			var key = s.getId() + '>' + t.getId();
			if (byKey[key] == null) {
				byKey[key] = { key: key, edges: [] };
				order.push(key);
			}
			byKey[key].edges.push(edge);
		}
		for (var k = 0; k < order.length; k++) {
			var b = byKey[order[k]];
			if (b.edges.length < 2) {
				continue;
			}
			b.lead = b.edges[0];
			for (var e = 0; e < b.edges.length; e++) {
				bundleOf[b.edges[e].getId()] = b;
			}
		}
		if (openKey != null && !order.some(function(key) {
			return key === openKey && byKey[key].edges.length > 1;
		})) {
			openKey = null;
		}
	}

	function bundled(cell) {
		var b = (cell != null) ? bundleOf[cell.getId()] : null;
		return (b != null && b.key !== openKey) ? b : null;
	}

	// The arrow's own display label (Transition: flowPlans' decorated label;
	// RefEdge: the copy made when its page opened).
	function ownLabel(graph, edge, plain) {
		return plain.call(graph, edge);
	}

	function bundleLabel(graph, b, plain) {
		var counts = {};
		var order = [];
		for (var i = 0; i < b.edges.length; i++) {
			var method = (b.edges[i].getAttribute('label') || '?').split(' · ')[0];
			if (counts[method] == null) {
				counts[method] = 0;
				order.push(method);
			}
			counts[method]++;
		}
		return order.map(function(m) {
			return counts[m] > 1 ? m + ' ×' + counts[m] : m;
		}).join(' · ');
	}

	function esc(s) {
		return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
	}

	function realOf(graph, edge) {
		if (edge.value.nodeName === 'RefEdge') {
			return graph.getModel().getCell(edge.getAttribute('of')) || edge;
		}
		return edge;
	}

	function install(editor) {
		editorRef = editor;
		var graph = editor.graph;
		var model = graph.getModel();

		var baseVisible = graph.isCellVisible;
		var visibleBefore = function(cell) {
			if (!baseVisible.call(graph, cell)) {
				return false;
			}
			// A stand-in's copy follows its transition through the View filter.
			if (cell.value != null && cell.value.nodeName === 'RefEdge') {
				var real = model.getCell(cell.getAttribute('of'));
				return real == null || baseVisible.call(graph, real);
			}
			return true;
		};

		graph.isCellVisible = function(cell) {
			if (!visibleBefore(cell)) {
				return false;
			}
			var b = bundled(cell);
			return b == null || b.lead === cell;
		};

		var validate = graph.view.validate;
		graph.view.validate = function() {
			rebuild(graph, visibleBefore);
			return validate.apply(this, arguments);
		};

		var plain = graph.convertValueToString;
		graph.convertValueToString = function(cell) {
			var b = bundled(cell);
			if (b != null && b.lead === cell) {
				return bundleLabel(graph, b, plain);
			}
			return plain.apply(this, arguments);
		};

		var tooltip = graph.getTooltipForCell;
		graph.getTooltipForCell = function(cell) {
			var b = bundled(cell);
			if (b == null) {
				return tooltip.apply(this, arguments);
			}
			var rows = b.edges.map(function(edge) {
				var real = realOf(graph, edge);
				var when = real.getAttribute('when') || '';
				return esc(ownLabel(graph, edge, plain)) +
						'<br>&nbsp;&nbsp;when: ' + (when ? esc(when) : '(always)');
			});
			return '<b>' + b.edges.length + ' transitions</b><br>' + rows.join('<br>') +
					'<br><i>click to show them one by one</i>';
		};

		// Clicking a merged arrow opens it; selecting anything outside the
		// open bundle closes it again.
		graph.getSelectionModel().addListener(mxEvent.CHANGE, function() {
			var cell = graph.getSelectionCell();
			var b = (cell != null) ? bundleOf[cell.getId()] : null;
			var key = (b != null) ? b.key : null;
			if (key === openKey) {
				return;
			}
			openKey = key;
			graph.refresh();
			// Fan the opened arrows apart so each one can be clicked. Moving
			// bend points to show a bundle is not an edit.
			if (window.flowParallelEdges && window.flowGroups) {
				flowGroups.quietly(function() {
					window.flowParallelEdges(graph);
					if (window.flowFsmar && flowFsmar.spreadPorts) {
						flowFsmar.spreadPorts(graph);
					}
					graph.refresh();
					if (window.flowFsmar && flowFsmar.spreadLabels) {
						flowFsmar.spreadLabels(graph);
					}
				});
			}
		});

		addToggle(graph);
	}

	function addToggle(graph) {
		var panel = document.getElementById('ViewFilter');
		if (panel == null) {
			return;
		}
		var label = document.createElement('label');
		label.className = 'view-item';
		label.style.marginTop = '6px';
		label.title = 'Draw the arrows between two boxes as one arrow; click it to see each transition';
		var box = document.createElement('input');
		box.type = 'checkbox';
		box.id = 'view-merge-arrows';
		box.checked = enabled;
		box.onchange = function() {
			enabled = box.checked;
			openKey = null;
			graph.refresh();
			if (window.flowParallelEdges && window.flowGroups) {
				flowGroups.quietly(function() {
					window.flowParallelEdges(graph);
					if (window.flowFsmar && flowFsmar.spreadPorts) {
						flowFsmar.spreadPorts(graph);
					}
					graph.refresh();
					if (window.flowFsmar && flowFsmar.spreadLabels) {
						flowFsmar.spreadLabels(graph);
					}
				});
			}
		};
		label.appendChild(box);
		label.appendChild(document.createTextNode(' Merge arrows between the same boxes'));
		var header = panel.querySelector('.view-header');
		panel.insertBefore(label, header ? header.nextSibling : panel.firstChild);
	}

	// The arrow drawn for `cell`: itself, or the arrow its merged pair shows.
	function shownArrow(cell) {
		var b = bundled(cell);
		return (b != null) ? b.lead : cell;
	}

	return {
		install: install,
		shownArrow: shownArrow
	};

})();
