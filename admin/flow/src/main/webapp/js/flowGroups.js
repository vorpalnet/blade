// FSMAR Flow Editor — groups
//
// A group is a UML composite state: one box on its page, marked with the
// decomposition icon, that opens on a double-click into a page of its own.
// Groups nest, so a page can hold groups that open further down.
//
// Groups are drawing only. The FSMAR state machine stays one flat map of
// state ids; `diagram.groups` records which states sit inside which group
// (FsmarImportServlet.applyGroups builds the nesting, FsmarExportServlet
// reads it back). An arrow into a group's box is a transition into one of
// its members: mxGraph draws an edge into a collapsed cell's child as an
// edge into the cell itself.
//
// On a group's page, a state that lives on another page but shares an arrow
// with this one shows as a dashed stand-in box: incoming on the left,
// outgoing on the right, so a page shows everything that enters and leaves
// it. Stand-ins (Ref cells, RefEdge arrows) exist only while their page is
// shown: added on the way in, removed on the way out, and kept out of undo
// and the unsaved-changes flag. The export servlet ignores both tags.
//
// Every group stays collapsed. Its members are only ever seen on its own
// page (the view's current root), never unfolded in place, so the box keeps
// its size and the page around it keeps its layout.

window.flowGroups = (function() {

	var BOX_WIDTH = 150;
	var BOX_HEIGHT = 56;

	// Drawn-only cells: stand-ins (Ref, RefEdge) and the initial dots for
	// requests an application sends itself (Start, StartEdge).
	var DRAWN_ONLY = { Ref: true, RefEdge: true, Start: true, StartEdge: true };

	function isRef(cell) {
		return cell != null && cell.value != null && DRAWN_ONLY[cell.value.nodeName] === true;
	}

	function layerOf(model) {
		return model.getChildAt(model.getRoot(), 0);
	}

	function isGroup(cell) {
		return cell != null && cell.value != null && cell.value.nodeName === 'Group';
	}

	// The default entry cloud (the "null" state) is where every initial
	// request starts; it stays on the top page and never joins a group.
	function isDefaultEntry(cell) {
		return cell != null && cell.value != null && cell.value.nodeName === 'Gateway'
				&& !cell.getAttribute('match')
				&& !(window.flowUtils && flowUtils.isExitCloud && flowUtils.isExitCloud(cell));
	}

	// ----- layout, one page at a time ---------------------------------------
	//
	// The bundled hierarchical layout, told to see only `parent`'s own
	// children. An edge to a member of a group on this page counts as an edge
	// to the group's box (the cell on this page that holds the member), and
	// an edge that leaves this page entirely is not this page's to place.

	function layoutPage(graph, parent) {
		var model = graph.getModel();
		var layout = new mxHierarchicalLayout(graph, mxConstants.DIRECTION_WEST);
		layout.intraCellSpacing = 36;
		layout.interRankCellSpacing = 140;
		layout.parallelEdgeSpacing = 20;
		layout.traverseAncestors = false;

		function onPage(cell) {
			var x = cell;
			while (x != null && model.getParent(x) !== parent) {
				x = model.getParent(x);
			}
			return x;
		}

		// One arrow per pair of boxes: the first, in the order flowBundles
		// picks the arrow it draws for a merged pair. Routing the arrows that
		// are merged away would bend the drawn one around arrows nobody sees;
		// they get their own room (mxParallelEdgeLayout) when the pair is
		// opened or merging is off.
		var leadOf = {};
		var pageCells = model.getDescendants(parent);
		for (var p = 0; p < pageCells.length; p++) {
			var pe = pageCells[p];
			if (!model.isEdge(pe) || model.getParent(pe) !== parent) {
				continue;
			}
			var ps = onPage(model.getTerminal(pe, true));
			var pt = onPage(model.getTerminal(pe, false));
			if (ps != null && pt != null) {
				var pair = ps.getId() + '>' + pt.getId();
				if (leadOf[pair] == null) {
					leadOf[pair] = pe;
				}
			}
		}

		layout.getVisibleTerminal = function(edge, source) {
			var terminal = model.getTerminal(edge, source);
			return onPage(terminal) || terminal;
		};

		layout.getEdges = function(cell) {
			var seen = {};
			var result = [];
			var cells = model.getDescendants(cell);
			for (var i = 0; i < cells.length; i++) {
				if (!model.isVertex(cells[i])) {
					continue;
				}
				var edges = model.getEdges(cells[i]);
				for (var k = 0; k < edges.length; k++) {
					var edge = edges[k];
					var id = mxObjectIdentity.get(edge);
					if (seen[id]) {
						continue;
					}
					seen[id] = true;
					var s = onPage(model.getTerminal(edge, true));
					var t = onPage(model.getTerminal(edge, false));
					if (s != null && t != null && s !== t && (s === cell || t === cell)
							&& leadOf[s.getId() + '>' + t.getId()] === edge) {
						result.push(edge);
					}
				}
			}
			return result;
		};

		fitHeights(model, parent, leadOf);
		layout.execute(parent);
		parkLoners(model, parent, layout);
	}

	// A box takes as many arrow ends on a side as it has neighbours there
	// (merged arrows draw one per pair), and flowFsmar.spreadPorts spaces
	// them over the side. On a 56 px box nine arrowheads land 4 px apart and
	// read as one blot, so a state or group with a crowded side grows to give
	// each end about 12 px. Set before the layout runs, so it makes room.
	var END_SPACING = 17;   // px of box height per end: 12 px over the middle 70%

	function fitHeights(model, parent, leadOf) {
		var ins = {};
		var outs = {};
		for (var pair in leadOf) {
			var ids = pair.split('>');
			outs[ids[0]] = (outs[ids[0]] || 0) + 1;
			ins[ids[1]] = (ins[ids[1]] || 0) + 1;
		}
		var count = model.getChildCount(parent);
		for (var i = 0; i < count; i++) {
			var box = model.getChildAt(parent, i);
			var tag = (box.value != null) ? box.value.nodeName : null;
			if (!model.isVertex(box) || (tag !== 'State' && tag !== 'Group')) {
				continue;
			}
			var geo = model.getGeometry(box);
			if (geo == null) {
				continue;
			}
			var ends = Math.max(ins[box.getId()] || 0, outs[box.getId()] || 0);
			var height = Math.max(BOX_HEIGHT, END_SPACING * ends);
			if (geo.height !== height) {
				geo = geo.clone();
				geo.height = height;
				model.setGeometry(box, geo);
			}
		}
	}

	// Boxes with no arrow at all (a state nothing routes to or from yet). The
	// hierarchical layout stacks them under the diagram, which makes the page
	// taller and the whole fit smaller; a page has width to spare, so they
	// go in a column of their own to the right instead.
	function parkLoners(model, parent, layout) {
		var loners = [];
		var minY = null;
		var maxX = null;
		var count = model.getChildCount(parent);
		for (var i = 0; i < count; i++) {
			var cell = model.getChildAt(parent, i);
			var geo = model.getGeometry(cell);
			if (!model.isVertex(cell) || geo == null) {
				continue;
			}
			if (layout.getEdges(cell).length === 0) {
				loners.push(cell);
			} else {
				minY = (minY == null) ? geo.y : Math.min(minY, geo.y);
				maxX = (maxX == null) ? geo.x + geo.width : Math.max(maxX, geo.x + geo.width);
			}
		}
		if (loners.length === 0 || maxX == null) {
			return;
		}
		var y = minY;
		for (var k = 0; k < loners.length; k++) {
			var g = model.getGeometry(loners[k]).clone();
			g.x = maxX + layout.interRankCellSpacing;
			g.y = y;
			model.setGeometry(loners[k], g);
			y += g.height + layout.intraCellSpacing;
		}
	}

	// Lays out every group under the current page, deepest first, then the
	// page itself. Called inside the caller's model update.
	function layoutAll(graph) {
		var model = graph.getModel();
		var page = graph.getDefaultParent();
		var cells = model.getDescendants(page);
		for (var i = cells.length - 1; i >= 0; i--) {
			if (isGroup(cells[i]) && cells[i] !== page) {
				layoutPage(graph, cells[i]);
			}
		}
		layoutPage(graph, page);
	}

	// ----- stand-ins for states on other pages --------------------------------

	// The page a cell is drawn on: its nearest group, or the top page.
	function pageNameOf(model, cell) {
		for (var x = model.getParent(cell); x != null; x = model.getParent(x)) {
			if (isGroup(x)) {
				return x.getAttribute('label') || 'group';
			}
		}
		return 'Initial requests';
	}

	// Removes the drawn-only cells of group pages. The top page's own (its
	// initial dots) stay put unless `all`: that page is laid out once, on
	// open, and they are part of that layout.
	function removeRefs(graph, all) {
		var model = graph.getModel();
		var layer = layerOf(model);
		var refs = [];
		for (var id in model.cells) {
			var cell = model.cells[id];
			if (isRef(cell) && (all || model.getParent(cell) !== layer)) {
				refs.push(cell);
			}
		}
		model.beginUpdate();
		try {
			for (var i = 0; i < refs.length; i++) {
				model.remove(refs[i]);
			}
		} finally {
			model.endUpdate();
		}
	}

	// For every transition with one end inside `page` and one outside: a
	// stand-in for the outside state (one per state) and a dashed copy of
	// the arrow, joined to the box on this page that holds the inside end.
	function addRefs(graph, page) {
		var model = graph.getModel();
		var doc = mxUtils.createXmlDocument();
		var refFor = {};
		var crossing = [];
		for (var id in model.cells) {
			var edge = model.cells[id];
			if (!model.isEdge(edge) || edge.value == null || edge.value.nodeName !== 'Transition') {
				continue;
			}
			var s = model.getTerminal(edge, true);
			var t = model.getTerminal(edge, false);
			if (s == null || t == null) {
				continue;
			}
			var sIn = model.isAncestor(page, s);
			var tIn = model.isAncestor(page, t);
			if (sIn !== tIn) {
				crossing.push({ edge: edge, inner: sIn ? s : t, outer: sIn ? t : s, out: sIn });
			}
		}
		model.beginUpdate();
		try {
			for (var i = 0; i < crossing.length; i++) {
				var c = crossing[i];
				var inner = c.inner;
				while (model.getParent(inner) !== page) {
					inner = model.getParent(inner);
				}
				var oid = c.outer.getId();
				var ref = refFor[oid];
				if (ref == null) {
					var rv = doc.createElement('Ref');
					rv.setAttribute('label', graph.convertValueToString(c.outer));
					rv.setAttribute('of', oid);
					rv.setAttribute('page', pageNameOf(model, c.outer));
					// Connectable: an arrow drawn to a stand-in is retargeted
					// to the real state (see install).
					ref = graph.insertVertex(page, null, rv, 0, 0, 120, 40, 'ref');
					refFor[oid] = ref;
				}
				var ev = doc.createElement('RefEdge');
				ev.setAttribute('label', graph.convertValueToString(c.edge));
				ev.setAttribute('of', c.edge.getId());
				graph.insertEdge(page, null, ev, c.out ? inner : ref, c.out ? ref : inner, 'refEdge');
			}
		} finally {
			model.endUpdate();
		}
	}

	// ----- where requests an application sends itself begin -------------------
	//
	// FSMAR starts the walk for a request an application sends (rather than
	// one arriving from outside) at that application's own state. A state with
	// transitions out and none in is entered no other way, so on its own it
	// reads as a dead end: tpcc, webrtc. Each gets the UML initial dot, an
	// arrow from it labelled with who sends ("sent by tpcc"), on whatever page
	// shows the state or the group box holding it. One dot per box; a group
	// holding several such states names them all.

	function appStarts(graph) {
		var model = graph.getModel();
		var starts = [];
		for (var id in model.cells) {
			var cell = model.cells[id];
			if (cell.value == null || cell.value.nodeName !== 'State') {
				continue;
			}
			var out = false;
			var into = false;
			var edges = model.getEdges(cell);
			for (var i = 0; i < edges.length; i++) {
				var e = edges[i];
				if (e.value == null || e.value.nodeName !== 'Transition') {
					continue;
				}
				if (model.getTerminal(e, true) === cell) {
					out = true;
				}
				if (model.getTerminal(e, false) === cell) {
					into = true;
				}
			}
			if (out && !into) {
				starts.push(cell);
			}
		}
		return starts;
	}

	function addStarts(graph, page, placed) {
		var model = graph.getModel();
		var doc = mxUtils.createXmlDocument();
		var byBox = {};
		var order = [];
		var starts = appStarts(graph);
		for (var i = 0; i < starts.length; i++) {
			var box = starts[i];
			while (box != null && model.getParent(box) !== page) {
				box = model.getParent(box);
			}
			if (box == null) {
				continue;
			}
			var key = box.getId();
			if (byBox[key] == null) {
				byBox[key] = { box: box, names: [] };
				order.push(key);
			}
			byBox[key].names.push(starts[i].getAttribute('stateId') || starts[i].getAttribute('label'));
		}
		model.beginUpdate();
		try {
			for (var k = 0; k < order.length; k++) {
				var b = byBox[order[k]];
				var at = (placed || {})[b.box.getId()];
				var dot = graph.insertVertex(page, null, doc.createElement('Start'),
						at ? at.x : 0, at ? at.y : 0, 18, 18, 'start');
				dot.setConnectable(false);
				var ev = doc.createElement('StartEdge');
				ev.setAttribute('label', 'sent by ' + b.names.sort().join(', '));
				graph.insertEdge(page, null, ev, dot, b.box, 'startEdge');
			}
		} finally {
			model.endUpdate();
		}
	}

	// The top page's initial dots, rebuilt: after a config opens, and after
	// grouping there changes which box holds what. The caller lays out.
	// Which top-page boxes have an initial dot, and its label: compared
	// before and after a rebuild to tell whether the page needs laying out.
	function startsSignature(graph) {
		var model = graph.getModel();
		var layer = layerOf(model);
		var sig = [];
		for (var id in model.cells) {
			var c = model.cells[id];
			if (c.value != null && c.value.nodeName === 'StartEdge' && model.getParent(c) === layer) {
				var t = model.getTerminal(c, false);
				sig.push((t ? t.getId() : '') + '=' + c.getAttribute('label'));
			}
		}
		return sig.sort().join('|');
	}

	function decorateTop(editor) {
		var graph = editor.graph;
		quietly(function() {
			var model = graph.getModel();
			var layer = layerOf(model);
			var old = [];
			// A dot rebuilt for the same box keeps its place, so a rebuild
			// that changes nothing moves nothing.
			var placed = {};
			for (var id in model.cells) {
				var c = model.cells[id];
				if (isRef(c) && model.getParent(c) === layer) {
					old.push(c);
					if (c.value != null && c.value.nodeName === 'StartEdge') {
						var dot = model.getTerminal(c, true);
						var box = model.getTerminal(c, false);
						if (dot != null && box != null && model.getGeometry(dot) != null) {
							placed[box.getId()] = model.getGeometry(dot).clone();
						}
					}
				}
			}
			model.beginUpdate();
			try {
				for (var i = 0; i < old.length; i++) {
					model.remove(old[i]);
				}
				addStarts(graph, layer, placed);
			} finally {
				model.endUpdate();
			}
		});
	}

	// Stand-in bookkeeping is not an edit: no undo step, no unsaved-changes
	// prompt. Page changes are not edits either, so they ride along.
	var quiet = 0;   // depth: quietly() nests

	function quietly(fn) {
		var wasDirty = window.flowDirty ? window.flowDirty.is() : true;
		quiet++;
		try {
			fn();
		} finally {
			quiet--;
			if (!wasDirty && window.flowDirty) {
				window.flowDirty.clear();
			}
		}
	}

	// Shows `target`'s page (null = the top page) with its stand-ins, laid out.
	function showPage(editor, target) {
		var graph = editor.graph;
		quietly(function() {
			removeRefs(graph);
			if (target == null) {
				graph.home();
			} else {
				graph.view.setCurrentRoot(target);
			}
			if (target != null) {
				var model = graph.getModel();
				model.beginUpdate();
				try {
					addRefs(graph, target);
					addStarts(graph, target);
					layoutPage(graph, target);
				} finally {
					model.endUpdate();
				}
			}
		});
	}

	// Grouping on a group's page changes which arrows cross its border.
	function refreshRefs(editor) {
		var root = editor.graph.view.currentRoot;
		if (root != null) {
			showPage(editor, root);
		}
	}

	// ----- opening and closing pages ----------------------------------------

	function settle(editor) {
		var graph = editor.graph;
		graph.clearSelection();
		quietly(function() {
			if (window.flowFsmar && flowFsmar.redrawPage) {
				flowFsmar.redrawPage(editor);
			}
		});
		updateCrumbs(editor);
		if (window.flowSimulate && flowSimulate.refresh) {
			flowSimulate.refresh();
		}
	}

	function open(editor, group) {
		showPage(editor, group);
		settle(editor);
	}

	function openPath(editor, target) {
		showPage(editor, target);
		settle(editor);
	}

	// Double-click on a stand-in: go to the page the real state is on and
	// select it there.
	function follow(editor, ref) {
		var model = editor.graph.getModel();
		var real = model.getCell(ref.getAttribute('of'));
		if (real == null) {
			return;
		}
		var page = model.getParent(real);
		openPath(editor, isGroup(page) ? page : null);
		editor.graph.setSelectionCell(real);
	}

	// ----- the breadcrumb trail ---------------------------------------------
	//
	// Shown above the canvas while a group is open: the page names from the
	// top down to the open group, each one a link back to its page.

	var crumbs = null;

	function crumbBar(graph) {
		if (crumbs == null) {
			crumbs = document.createElement('nav');
			crumbs.className = 'flow-crumbs';
			crumbs.setAttribute('aria-label', 'Group pages');
			graph.container.parentNode.appendChild(crumbs);
		}
		var c = graph.container;
		crumbs.style.top = (c.offsetTop + 10) + 'px';
		crumbs.style.left = (c.offsetLeft + c.offsetWidth / 2) + 'px';
		return crumbs;
	}

	function updateCrumbs(editor) {
		var graph = editor.graph;
		var bar = crumbBar(graph);
		var model = graph.getModel();
		var root = graph.view.currentRoot;
		bar.innerHTML = '';
		if (root == null) {
			bar.style.display = 'none';
			return;
		}
		var path = [];
		for (var x = root; isGroup(x); x = model.getParent(x)) {
			path.unshift(x);
		}
		path.unshift(null);

		for (var i = 0; i < path.length; i++) {
			var name = (path[i] == null) ? 'Initial requests' : (path[i].getAttribute('label') || 'group');
			if (i > 0) {
				var sep = document.createElement('span');
				sep.className = 'flow-crumb-sep';
				sep.textContent = '›';
				bar.appendChild(sep);
			}
			if (i === path.length - 1) {
				var here = document.createElement('b');
				here.textContent = name;
				bar.appendChild(here);
			} else {
				var a = document.createElement('a');
				a.href = '#';
				a.textContent = name;
				(function(target) {
					a.onclick = function(evt) {
						evt.preventDefault();
						openPath(editor, target);
					};
				})(path[i]);
				bar.appendChild(a);
			}
		}
		bar.style.display = 'block';
	}

	// ----- making and unmaking groups ---------------------------------------

	function uniqueName(model) {
		var taken = {};
		for (var id in model.cells) {
			if (isGroup(model.cells[id])) {
				taken[model.cells[id].getAttribute('label')] = true;
			}
		}
		for (var n = 1; ; n++) {
			if (!taken['Group ' + n]) {
				return 'Group ' + n;
			}
		}
	}

	// The toolbar's Group button: the selected boxes (and the arrows between
	// them) move into a new group, drawn as one box where they were. Name it
	// in the inspector.
	function group(editor) {
		var graph = editor.graph;
		var model = graph.getModel();
		var cells = graph.getSelectionCells().filter(function(c) {
			return !isDefaultEntry(c) && !isRef(c);
		});
		if (cells.length === 0) {
			emptyGroup(editor);
			return;
		}
		var made = null;
		model.beginUpdate();
		try {
			made = graph.groupCells(editor.createGroup(), 0, cells);
			if (made == null) {
				return;
			}
			made.value.setAttribute('label', uniqueName(model));
			var geo = model.getGeometry(made).clone();
			geo.width = BOX_WIDTH;
			geo.height = BOX_HEIGHT;
			model.setGeometry(made, geo);
			model.setCollapsed(made, true);
			layoutPage(graph, made);
			if (graph.view.currentRoot == null) {
				decorateTop(editor);
			}
			layoutPage(graph, graph.getDefaultParent());
		} finally {
			model.endUpdate();
		}
		refreshRefs(editor);
		quietly(function() {
			if (window.flowFsmar && flowFsmar.redrawPage) {
				flowFsmar.redrawPage(editor);
			}
		});
		graph.setSelectionCell(made);
	}

	// Group with nothing selected: a new, empty group on this page, to open
	// and draw inside. It has no arrows yet, so the layout parks it in the
	// column at the right.
	function emptyGroup(editor) {
		var graph = editor.graph;
		var model = graph.getModel();
		var made = editor.createGroup();
		model.beginUpdate();
		try {
			made.value.setAttribute('label', uniqueName(model));
			made.setGeometry(new mxGeometry(0, 0, BOX_WIDTH, BOX_HEIGHT));
			made.setCollapsed(true);
			graph.addCell(made, graph.getDefaultParent());
			layoutPage(graph, graph.getDefaultParent());
		} finally {
			model.endUpdate();
		}
		quietly(function() {
			if (window.flowFsmar && flowFsmar.redrawPage) {
				flowFsmar.redrawPage(editor);
			}
		});
		graph.setSelectionCell(made);
	}

	// Right-click "Move to the page above": the selected boxes leave the open
	// group for the page that holds it, where they are laid out with the rest.
	function moveOut(editor) {
		var graph = editor.graph;
		var model = graph.getModel();
		var page = graph.view.currentRoot;
		if (page == null) {
			return;
		}
		var cells = graph.getSelectionCells().filter(function(c) {
			return model.isVertex(c) && !isRef(c);
		});
		if (cells.length === 0) {
			return;
		}
		var above = model.getParent(page);
		model.beginUpdate();
		try {
			graph.moveCells(cells, 0, 0, false, above);
			layoutPage(graph, above);
			if (!isGroup(above)) {
				decorateTop(editor);
				layoutPage(graph, above);
			}
		} finally {
			model.endUpdate();
		}
		refreshRefs(editor);
		quietly(function() {
			if (window.flowFsmar && flowFsmar.redrawPage) {
				flowFsmar.redrawPage(editor);
			}
		});
	}

	// The toolbar's Ungroup button: the selected groups' members return to
	// this page and the page is laid out again.
	function ungroup(editor) {
		var graph = editor.graph;
		var groups = graph.getSelectionCells().filter(isGroup);
		if (groups.length === 0) {
			return;
		}
		var model = graph.getModel();
		var freed = [];
		model.beginUpdate();
		try {
			freed = graph.ungroupCells(groups);
			if (graph.view.currentRoot == null) {
				decorateTop(editor);
			}
			layoutPage(graph, graph.getDefaultParent());
		} finally {
			model.endUpdate();
		}
		refreshRefs(editor);
		quietly(function() {
			if (window.flowFsmar && flowFsmar.redrawPage) {
				flowFsmar.redrawPage(editor);
			}
		});
		graph.setSelectionCells(freed);
	}

	// ----- the inspector panel ----------------------------------------------

	function createPanel() {
		var panel = document.createElement('div');
		panel.id = 'Group';
		panel.className = 'task';
		panel.style.display = 'none';
		panel.innerHTML =
			'<label for="group-name"><b>Group name</b></label>' +
			'<input type="text" id="group-name" style="width:100%; box-sizing:border-box;">' +
			'<p id="group-members" style="margin:8px 0;"></p>' +
			'<button type="button" id="group-open">Open group</button>' +
			'<p class="vorpal-note" style="margin-top:8px;">A group is drawing only. ' +
			'Routing never reads it: an arrow into the box is a transition into one of the states inside.</p>';
		return panel;
	}

	function loadPanel(cell) {
		var editor = theEditor;
		if (editor == null) {
			return;
		}
		var model = editor.graph.getModel();
		var name = document.getElementById('group-name');
		var members = document.getElementById('group-members');
		var openBtn = document.getElementById('group-open');
		if (name == null) {
			return;
		}
		name.value = cell.getAttribute('label') || '';
		name.onchange = function() {
			var v = name.value.trim();
			if (v === '') {
				name.value = cell.getAttribute('label') || '';
				return;
			}
			var value = cell.value.cloneNode(true);
			value.setAttribute('label', v);
			model.setValue(cell, value);
		};
		var states = 0;
		var groups = 0;
		for (var i = 0; i < model.getChildCount(cell); i++) {
			var child = model.getChildAt(cell, i);
			if (isGroup(child)) {
				groups++;
			} else if (model.isVertex(child)) {
				states++;
			}
		}
		members.textContent = states + (states === 1 ? ' box' : ' boxes') +
				(groups ? ', ' + groups + (groups === 1 ? ' group' : ' groups') : '') + ' inside.';
		openBtn.onclick = function() {
			open(editor, cell);
		};
	}

	// ----- wiring -------------------------------------------------------------

	var theEditor = null;

	function install(editor) {
		theEditor = editor;
		var graph = editor.graph;

		// Never unfold in place: a group opens to its own page instead.
		var foldable = graph.isCellFoldable;
		graph.isCellFoldable = function(cell, collapse) {
			return isGroup(cell) ? false : foldable.apply(this, arguments);
		};

		// Double-click a group to open it. Anything else keeps the editor's
		// own double-click.
		var dblClick = graph.dblClick;
		graph.dblClick = function(evt, cell) {
			if (isGroup(cell)) {
				open(editor, cell);
				mxEvent.consume(evt);
				return;
			}
			if (isRef(cell)) {
				if (cell.value.nodeName === 'Ref') {
					follow(editor, cell);
				}
				mxEvent.consume(evt);
				return;
			}
			dblClick.apply(this, arguments);
		};

		// Say so on hover.
		var tooltip = graph.getTooltipForCell;
		graph.getTooltipForCell = function(cell) {
			if (isGroup(cell)) {
				var esc = function(s) {
					return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
				};
				var inside = [];
				var gm = graph.getModel();
				for (var gi = 0; gi < gm.getChildCount(cell); gi++) {
					var child = gm.getChildAt(cell, gi);
					if (gm.isVertex(child) && !isRef(child)) {
						inside.push((isGroup(child) ? 'group ' : '') + (graph.convertValueToString(child) || ''));
					}
				}
				inside.sort();
				var shown = inside.slice(0, 12).map(esc).join('<br>');
				if (inside.length > 12) {
					shown += '<br>and ' + (inside.length - 12) + ' more';
				}
				return '<b>Group: ' + esc(cell.getAttribute('label') || '') + '</b>' +
						(shown ? '<br>' + shown : '<br>(empty)') +
						'<br><i>double-click to open</i>';
			}
			if (cell != null && cell.value != null && cell.value.nodeName === 'Ref') {
				return '<b>' + esc(cell.getAttribute('label') || '') + '</b>' +
						'<br>on page: ' + esc(cell.getAttribute('page') || '') +
						'<br>double-click to go there';
			}
			if (cell != null && cell.value != null
					&& (cell.value.nodeName === 'Start' || cell.value.nodeName === 'StartEdge')) {
				var edge = (cell.value.nodeName === 'Start') ? (graph.getModel().getEdges(cell)[0] || cell) : cell;
				return '<b>' + esc(edge.getAttribute('label') || '') + '</b>' +
						'<br>FSMAR starts a request an application sends at that application\'s own state';
			}
			if (cell != null && cell.value != null && cell.value.nodeName === 'RefEdge') {
				var real = graph.getModel().getCell(cell.getAttribute('of'));
				return (real != null) ? tooltip.call(this, real) : '';
			}
			return tooltip.apply(this, arguments);
		};

		var happened = editor.undoManager.undoableEditHappened;
		editor.undoManager.undoableEditHappened = function(edit) {
			if (quiet === 0) {
				happened.apply(this, arguments);
			}
		};

		// Stand-ins can't be edited in place; the inspector edits the real
		// state or transition behind them (realOf, wfeditor refreshTasks).
		var editable = graph.isCellEditable;
		graph.isCellEditable = function(cell) {
			return isRef(cell) ? false : editable.apply(this, arguments);
		};

		// Drawing an arrow to (or from) a stand-in draws it to the real state
		// on the other page. The arrow then crosses this page's border, so it
		// shows as a stand-in arrow once the page's stand-ins are rebuilt.
		graph.addListener(mxEvent.CELL_CONNECTED, function(sender, evt) {
			var edge = evt.getProperty('edge');
			var terminal = evt.getProperty('terminal');
			if (edge == null || edge.value == null || edge.value.nodeName !== 'Transition'
					|| terminal == null || terminal.value == null || terminal.value.nodeName !== 'Ref') {
				return;
			}
			var real = graph.getModel().getCell(terminal.getAttribute('of'));
			if (real != null) {
				graph.getModel().setTerminal(edge, real, evt.getProperty('source'));
				window.setTimeout(function() {
					refreshRefs(editor);
					if (window.flowFsmar && flowFsmar.redrawPage) {
						quietly(function() {
							flowFsmar.redrawPage(editor);
						});
					}
				}, 0);
			}
		});

		// Drop a box onto a group's box to move it inside. mxGraph accepts
		// drops only on expanded groups; ours stay collapsed.
		var dropTarget = graph.isValidDropTarget;
		graph.isValidDropTarget = function(cell, cells, evt) {
			if (isGroup(cell)) {
				return (cells || []).every(function(c) {
					return graph.getModel().isVertex(c) && !isRef(c) && !isDefaultEntry(c) && c !== cell;
				});
			}
			return dropTarget.apply(this, arguments);
		};
		graph.addListener(mxEvent.MOVE_CELLS, function(sender, evt) {
			var target = evt.getProperty('target');
			// Only a drop onto a group box on this page; moveOut handles the
			// way up itself.
			if (!isGroup(target) || graph.getModel().getParent(target) !== graph.getDefaultParent()) {
				return;
			}
			var model = graph.getModel();
			model.beginUpdate();
			try {
				layoutPage(graph, target);
				if (graph.view.currentRoot == null) {
					decorateTop(editor);
				}
				layoutPage(graph, graph.getDefaultParent());
			} finally {
				model.endUpdate();
			}
			window.setTimeout(function() {
				refreshRefs(editor);
				quietly(function() {
					if (window.flowFsmar && flowFsmar.redrawPage) {
						flowFsmar.redrawPage(editor);
					}
				});
				graph.setSelectionCell(target);
			}, 0);
		});

		editor.addAction('group', function(ed) {
			group(ed);
		});
		// A stand-in shows what it stands for as it is now: a rename made
		// through the inspector shows at once.
		var plainLabel = graph.convertValueToString;
		graph.convertValueToString = function(cell) {
			if (cell != null && cell.value != null
					&& (cell.value.nodeName === 'Ref' || cell.value.nodeName === 'RefEdge')) {
				var real = graph.getModel().getCell(cell.getAttribute('of'));
				if (real != null) {
					return plainLabel.call(this, real);
				}
			}
			return plainLabel.apply(this, arguments);
		};

		// PageDown and the right-click menu's enter-group open a group the
		// same way a double-click does, stand-ins and all.
		editor.addAction('enterGroup', function(ed, cell) {
			cell = cell || ed.graph.getSelectionCell();
			if (isGroup(cell)) {
				open(ed, cell);
			}
		});

		// Undo and redo can move boxes between pages; the stand-ins and
		// initial dots are drawn from where boxes are, so redraw them after.
		var afterUndo = function() {
			window.setTimeout(function() {
				var relayout = false;
				if (graph.view.currentRoot == null) {
					var before = startsSignature(graph);
					decorateTop(editor);
					relayout = startsSignature(graph) !== before;
				}
				if (graph.view.currentRoot != null) {
					refreshRefs(editor);   // lays the page out and redraws it
					return;
				}
				// Arrow ends, label spots and the fit are quiet passes, so
				// undo leaves them as they were for the undone state.
				quietly(function() {
					if (relayout) {
						layoutPage(graph, graph.getDefaultParent());
					}
					if (window.flowFsmar && flowFsmar.redrawPage) {
						flowFsmar.redrawPage(editor);
					}
				});
			}, 0);
		};
		editor.undoManager.addListener(mxEvent.UNDO, afterUndo);
		editor.undoManager.addListener(mxEvent.REDO, afterUndo);

		editor.addAction('moveOut', function(ed) {
			moveOut(ed);
		});
		editor.addAction('ungroup', function(ed) {
			ungroup(ed);
		});
		editor.addAction('exitGroup', function(ed) {
			var root = ed.graph.view.currentRoot;
			if (root != null) {
				var up = ed.graph.getModel().getParent(root);
				openPath(ed, isGroup(up) ? up : null);
			}
		});
		editor.addAction('home', function(ed) {
			openPath(ed, null);
		});

		mxEvent.addListener(window, 'resize', function() {
			if (crumbs != null) {
				crumbBar(graph);
			}
		});
	}

	// What the page being shown draws for `cell`, so the Route Simulator can
	// light up a path that runs through other pages: the cell itself; for a
	// merged-away arrow, the arrow its pair shows; for a cell on another page,
	// its stand-in here; for a state inside a group on this page, the group's
	// box. Null when nothing here stands for it (an arrow inside a group).
	function shownFor(cell) {
		if (cell == null || theEditor == null) {
			return null;
		}
		var graph = theEditor.graph;
		var model = graph.getModel();
		var view = graph.view;
		if (model.isEdge(cell) && window.flowBundles) {
			var lead = flowBundles.shownArrow(cell);
			if (view.getState(lead) != null) {
				return lead;
			}
		}
		if (view.getState(cell) != null) {
			return cell;
		}
		var page = graph.getDefaultParent();
		var count = model.getChildCount(page);
		for (var i = 0; i < count; i++) {
			var child = model.getChildAt(page, i);
			if (isRef(child) && child.getAttribute('of') === cell.getId()) {
				return (window.flowBundles && model.isEdge(child)) ? flowBundles.shownArrow(child) : child;
			}
		}
		if (model.isVertex(cell)) {
			for (var x = model.getParent(cell); x != null; x = model.getParent(x)) {
				if (model.getParent(x) === page && view.getState(x) != null) {
					return x;
				}
			}
		}
		return null;
	}

	// The real cell behind a stand-in (Ref -> its state, RefEdge -> its
	// transition), or the cell itself.
	function realOf(cell) {
		if (cell != null && cell.value != null && theEditor != null
				&& (cell.value.nodeName === 'Ref' || cell.value.nodeName === 'RefEdge')) {
			return theEditor.graph.getModel().getCell(cell.getAttribute('of')) || cell;
		}
		return cell;
	}

	return {
		isGroup: isGroup,
		realOf: realOf,
		shownFor: shownFor,
		isRef: isRef,
		removeRefs: removeRefs,
		quietly: quietly,
		decorateTop: decorateTop,
		layoutAll: layoutAll,
		layoutPage: layoutPage,
		updateCrumbs: updateCrumbs,
		createPanel: createPanel,
		loadPanel: loadPanel,
		install: install
	};

})();
