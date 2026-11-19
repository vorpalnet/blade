/*
 * BLADE Trace — trace timeline client.
 *
 *   GET  api/traces          → every node's buffered steps, per app
 *   GET  api/traces/rules    → armed rules across the domain
 *   POST api/traces/arm      → arm a rule on every app (query params)
 *   POST api/traces/disarm   → drop all rules
 *   POST api/traces/clear    → empty the step buffers
 *   GET  api/source?app&className → source, reused for the line view
 *
 * Steps arrive tagged with app + server; this page merges them into per-call
 * timelines by X-Vorpal-Session (sorted by epochMillis, then per-app order) —
 * the "which app in the chain misbehaved" view. Flight-recorder model: arm,
 * reproduce, read the recording.
 *
 * Snapshot mode: "Save Snapshot" packages the current captures — trace data,
 * the source file for every step, this script, and the stylesheets — into ONE
 * self-contained .html anyone can open without OCCAS, login, or network. The
 * exported page runs this same script with window.BLADE_TRACE_SNAPSHOT set
 * (data embedded in a <script type="application/json"> block) and no arming
 * controls, so every element lookup below is guarded. "Load Snapshot" reads a
 * saved file back into the live viewer; Refresh returns to live data.
 *
 * The data model (aggregate) and ladder geometry (buildLadder/ladderSvg) live
 * in trace-model.js — shared with the printable report.html — and must be
 * loaded before this script (snapshots bundle it the same way).
 */
(function () {
	'use strict';

	var API = 'api';

	var els = {
		status: document.getElementById('status'),
		calls: document.getElementById('tr-calls'),
		timeline: document.getElementById('tr-timeline'),
		ladder: document.getElementById('tr-ladder'),
		codePanel: document.getElementById('tr-code-panel'),
		tabSeq: document.getElementById('tr-tab-seq'),
		tabMsg: document.getElementById('tr-tab-msg'),
		tabSrc: document.getElementById('tr-tab-src'),
		tabRoute: document.getElementById('tr-tab-route'),
		route: document.getElementById('tr-route'),
		title: document.getElementById('tr-title'),
		stepInfo: document.getElementById('tr-step-info'),
		sourcePath: document.getElementById('tr-source-path'),
		message: document.getElementById('tr-message'),
		msgPopup: document.getElementById('tr-msg-popup'),
		msgDialog: document.getElementById('tr-msg-dialog'),
		msgTitle: document.getElementById('tr-msg-title'),
		msgClose: document.getElementById('tr-msg-close'),
		prettyTab: document.getElementById('tr-pretty-tab'),
		prettyPopup: document.getElementById('tr-pretty-popup'),
		code: document.getElementById('tr-code'),
		rules: document.getElementById('tr-rules'),
		armForm: document.getElementById('tr-arm-form'),
		attribute: document.getElementById('tr-attribute'),
		attributeOther: document.getElementById('tr-attribute-other'),
		attributeOtherField: document.getElementById('tr-attribute-other-field'),
		refreshBtn: document.getElementById('tr-refresh'),
		pattern: document.getElementById('tr-pattern'),
		minutes: document.getElementById('tr-minutes'),
		armed: document.getElementById('tr-armed'),
		armedText: document.getElementById('tr-armed-text'),
		srcLive: document.getElementById('tr-src-live'),
		srcRecorded: document.getElementById('tr-src-recorded'),
		srcSaved: document.getElementById('tr-src-saved'),
		label: document.getElementById('tr-label'),
		disarm: document.getElementById('tr-disarm'),
		clear: document.getElementById('tr-clear'),
		save: document.getElementById('tr-save'),
		load: document.getElementById('tr-load'),
		file: document.getElementById('tr-file'),
		report: document.getElementById('tr-report'),
		rfilter: document.getElementById('tr-rfilter'),
		rfWindow: document.getElementById('tr-rf-window'),
		rfFinding: document.getElementById('tr-rf-finding'),
		rfFault: document.getElementById('tr-rf-fault'),
		rfApp: document.getElementById('tr-rf-app'),
		rfApps: document.getElementById('tr-rf-apps'),
		rfPeer: document.getElementById('tr-rf-peer'),
		rfCall: document.getElementById('tr-rf-call'),
		rfNumber: document.getElementById('tr-rf-number'),
		rfNumberLabel: document.getElementById('tr-rf-number-label'),
		access: document.getElementById('tr-access'),
		rfClear: document.getElementById('tr-rf-clear'),
		rfMore: document.getElementById('tr-rf-more'),
		keep: document.getElementById('tr-keep'),
		forget: document.getElementById('tr-forget'),
		like: document.getElementById('tr-like'),
		around: document.getElementById('tr-around'),
		copy: document.getElementById('tr-copy')
	};

	var snapshot = window.BLADE_TRACE_SNAPSHOT || null;
	var snapshotName = snapshot && snapshot.exportedAt
		? 'exported ' + new Date(snapshot.exportedAt).toLocaleString() : null;

	var calls = [];            // [{sessionId, steps:[...], firstMillis, apps:[...]}]
	var lastSources = null;    // raw per-app sources behind `calls` (for Save)
	var selectedCall = null;   // sessionId
	var selectedStep = null;   // index into the selected call's steps
	var ladderCall = null;     // call currently drawn in the ladder (delegated clicks)
	var activeTab = 'seq';     // which detail panel shows: seq | msg | src | route
	var sourceCache = {};      // "app|className" → source text
	var armedUntil = []; // the armed rules, [{text, expiresAt}], for the countdown

	// Recorded mode reads calls the framework's flight recorder wrote out
	// (api/traces/recorded) instead of the live armed buffers. A link such as
	// the dashboard's opens it on one call: traces.html?call=<Vorpal-ID>.
	var params = new URLSearchParams(location.search);
	var linkedCall = params.get('call');
	// ?since=<epoch ms>: only calls recorded since then, the range a link was
	// looking at.
	var since = /^\d+$/.test(params.get('since') || '') ? params.get('since') : null;
	var recordedMode = !snapshot && (!!linkedCall || params.get('recorded') === '1');
	var verdicts = {};         // sessionId → [{app, verdict}] for recorded calls
	// Saved mode lists the calls kept on the server with Save Call
	// (api/traces/saved) and opens one at a time. traces.html?saved=<Vorpal-ID>
	// opens that one.
	var linkedSaved = params.get('saved');
	var savedMode = !snapshot && !recordedMode && linkedSaved != null;
	var savedList = [];        // summaries: {id, savedAt, savedBy, firstMillis, steps, apps}

	// What a recorded call's verdict says, in words. The finding names are the
	// framework's (CallLadder.Verdict); one sentence each.
	function verdictText(app, v) {
		if (!v) { return ''; }
		var peer = v.peer || 'the far end', m = v.method || 'request', st = v.status ? v.status + ' ' : '';
		switch (v.finding) {
		case 'silent': return peer + ' never answered the ' + m;
		case 'timeout': return peer + ' never answered the ' + m + '; the container gave up (' + st.trim() + ')';
		case 'forgot': return peer + ' no longer knew the call: ' + st + 'to the ' + m;
		case 'error': return peer + ' failed: ' + st + 'to the ' + m;
		case 'credentials': return peer + ' refused the credentials: ' + st + 'to the ' + m;
		case 'unanswered': return app + ' never answered the ' + m + ' from ' + peer;
		case 'unrelayed': return app + ' never passed on the BYE from ' + peer;
		default: return v.dropped ? 'the call expired dropped' : '';
		}
	}

	// Who a recorded call was between, from its initial INVITE: From, To and
	// P-Asserted-Identity, as the first application to record it kept them.
	// The server leaves them out for a viewer the access policy does not let
	// read the call.
	function partiesOf(sessionId) {
		var p = (verdicts[sessionId] || []).map(function (x) { return x.parties; }).filter(Boolean)[0];
		if (!p) { return []; }
		return [['From', p.from], ['To', p.to], ['P-Asserted-Identity', p.asserted]]
			.filter(function (x) { return x[1]; })
			.map(function (x) { return x[0] + ' ' + x[1]; });
	}

	// One line per application that recorded the call: whose fault, then what.
	function verdictsOf(sessionId) {
		return (verdicts[sessionId] || []).map(function (x) {
			var v = x.verdict, text = verdictText(x.app, v);
			if (!text) { return null; }
			var whose = v.fault === 'application' ? x.app : v.fault === 'downstream' ? 'DOWNSTREAM' : 'DROPPED';
			return whose + ' · ' + text + (v.dropped && v.fault ? ' · dropped' : '');
		}).filter(Boolean);
	}

	function setStatus(t) { els.status.textContent = t; }

	// ---- data ----
	// aggregate() and the other pure helpers come from trace-model.js.

	function applyData(sources, statusPrefix) {
		lastSources = sources || [];
		verdicts = {};
		lastSources.forEach(function (src) {
			if (!src.recorded || !src.steps || !src.steps.length) { return; }
			var id = src.steps[0].sessionId;
			(verdicts[id] = verdicts[id] || []).push({ app: src.app, server: src.server, verdict: src.verdict || {},
				parties: src.parties || null });
		});
		calls = aggregate(lastSources);
		if (linkedCall && !selectedCall) {
			var want = linkedCall.toUpperCase();
			if (calls.some(function (c) { return c.sessionId === want; })) { selectedCall = want; }
		}
		var steps = calls.reduce(function (n, c) { return n + c.steps.length; }, 0);
		setStatus((statusPrefix || '')
			+ calls.length + (calls.length === 1 ? ' call · ' : ' calls · ') + steps + ' steps');
		renderCalls();
		if (selectedCall && !calls.some(function (c) { return c.sessionId === selectedCall; })) {
			selectedCall = null;
			selectedStep = null;
		}
		renderTimeline();
		renderLadder(currentCall());
		if (recordedMode && currentCall() && selectedStep == null) { showVerdict(currentCall()); }
		callButtons();
	}

	// Whether the viewer reads every step of `call`: the server marks a step
	// whose text it withheld, and saving or deleting a call needs all of it.
	function callReadable(call) {
		return (call.steps || []).every(function (s) { return !s.contentHidden; });
	}

	function currentCall() {
		return calls.find(function (c) { return c.sessionId === selectedCall; }) || null;
	}

	// ---- what this viewer may see ----
	// The server applies the viewer's grants to every call it sends
	// (api/traces/access says which); the page only says so, and offers the
	// number search to those who may use it.
	var viewerContent = true;
	// Whether they hold a WebLogic admin role: arming, clearing, saving and
	// the applications' source are theirs alone (the server refuses the rest).
	var viewerOperator = true;
	if (!snapshot) {
		fetch(API + '/traces/access', { headers: { Accept: 'application/json' } })
			.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
			.then(function (a) {
				viewerContent = a.content !== false;
				viewerOperator = a.operator !== false;
				[els.armForm, els.armed, els.clear, els.rules].forEach(function (e) {
					if (e) { e.hidden = !viewerOperator; }
				});
				if (viewerOperator) { refreshRules(); }
				callButtons();
				if (els.rfNumberLabel) { els.rfNumberLabel.hidden = !viewerContent; }
				if (!viewerContent && els.rfNumber) { els.rfNumber.value = ''; }
				if (els.access && a.limited) {
					els.access.textContent = 'Your access · ' + (a.sees || []).join(' · ');
					els.access.hidden = false;
				}
			})
			.catch(function () { /* the server still applies the grants */ });
	}

	// ---- recorded calls: the filter ----
	// The flight recorder writes out every call that went wrong, so the list
	// is narrowed on the server (api/traces/recorded) and read a page at a
	// time, newest first: RECORDED_PAGE records, one per application per call.
	// Load older asks for the page before the oldest record held. The filter
	// lives in the address bar too, so a filtered view can be linked.
	var RECORDED_PAGE = 50;
	var recordedApps = {};

	if (els.rfilter) {
		var rfParams = { finding: els.rfFinding, fault: els.rfFault, app: els.rfApp, peer: els.rfPeer,
			number: els.rfNumber };
		Object.keys(rfParams).forEach(function (k) {
			if (rfParams[k] && params.get(k)) { rfParams[k].value = params.get(k); }
		});
		if (linkedCall && els.rfCall) { els.rfCall.value = linkedCall; }
		var win = params.get('window');
		if (since && els.rfWindow) {
			// A link's range: its start, as a choice of its own.
			var opt = document.createElement('option');
			opt.value = 'since:' + since;
			opt.textContent = 'Since ' + new Date(Number(since)).toLocaleString();
			els.rfWindow.insertBefore(opt, els.rfWindow.firstChild);
			els.rfWindow.value = opt.value;
		} else if (win != null && els.rfWindow) {
			els.rfWindow.value = win;
		}
	}

	// The query for one page: the filter as the form holds it, and `before`
	// to page back. A Vorpal-ID names one call, whenever it was recorded.
	function recordedQuery(before) {
		var q = new URLSearchParams();
		var call = els.rfCall ? els.rfCall.value.trim() : (linkedCall || '');
		if (call) { q.set('call', call); }
		if (els.rfilter) {
			var w = els.rfWindow.value;
			if (!call && /^since:\d+$/.test(w)) { q.set('since', w.slice(6)); }
			else if (!call && w) { q.set('since', String(Date.now() - Number(w))); }
			[['finding', els.rfFinding], ['fault', els.rfFault], ['app', els.rfApp], ['peer', els.rfPeer],
				['number', els.rfNumber]]
				.forEach(function (f) { if (f[1] && f[1].value.trim()) { q.set(f[0], f[1].value.trim()); } });
		} else if (since) {
			q.set('since', since);
		}
		if (before != null) { q.set('before', String(before)); }
		q.set('limit', String(RECORDED_PAGE));
		return '?' + q.toString();
	}

	// After a page arrives: offer the next one when this one was full, and add
	// its applications to the Application choices.
	function recordedPage(sources) {
		(sources || []).forEach(function (src) {
			if (src.app && !recordedApps[src.app] && els.rfApps) {
				recordedApps[src.app] = true;
				var o = document.createElement('option');
				o.value = src.app;
				els.rfApps.appendChild(o);
			}
		});
		if (els.rfMore) { els.rfMore.hidden = !sources || sources.length < RECORDED_PAGE; }
	}

	// The oldest record held: where the next page starts.
	function oldestRecorded() {
		var t = null;
		lastSources.forEach(function (src) {
			if (src.tracedAt != null && (t == null || src.tracedAt < t)) { t = src.tracedAt; }
		});
		return t;
	}

	// The address bar carries the filter, so the view can be linked or reloaded.
	function rememberFilter() {
		var q = new URLSearchParams();
		q.set('recorded', '1');
		var call = els.rfCall.value.trim();
		if (call) { q.set('call', call); }
		var w = els.rfWindow.value;
		if (/^since:\d+$/.test(w)) { q.set('since', w.slice(6)); } else { q.set('window', w); }
		[['finding', els.rfFinding], ['fault', els.rfFault], ['app', els.rfApp], ['peer', els.rfPeer],
			['number', els.rfNumber]]
			.forEach(function (f) { if (f[1] && f[1].value.trim()) { q.set(f[0], f[1].value.trim()); } });
		try { history.replaceState(null, '', location.pathname + '?' + q.toString()); } catch (e) { /* not linkable */ }
	}

	if (els.rfilter) {
		els.rfilter.addEventListener('submit', function (ev) {
			ev.preventDefault();
			if (!els.rfilter.reportValidity()) { return; }
			linkedCall = els.rfCall.value.trim() || null;
			selectedCall = null;
			selectedStep = null;
			rememberFilter();
			refresh();
		});
		els.rfClear.addEventListener('click', function () {
			els.rfWindow.value = '86400000';
			[els.rfFinding, els.rfFault, els.rfApp, els.rfPeer, els.rfNumber, els.rfCall]
				.forEach(function (f) { if (f) { f.value = ''; } });
			linkedCall = null;
			selectedCall = null;
			selectedStep = null;
			rememberFilter();
			refresh();
		});
		els.rfMore.addEventListener('click', function () {
			var before = oldestRecorded();
			if (before == null) { return; }
			els.rfMore.disabled = true;
			fetch(API + '/traces/recorded' + recordedQuery(before), { headers: { Accept: 'application/json' } })
				.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
				.then(function (data) {
					applyData(lastSources.concat(data.sources || []), 'recorded · ');
					recordedPage(data.sources);
				})
				.catch(function (err) { setStatus('Could not load older calls: ' + err.message); })
				.then(function () { els.rfMore.disabled = false; });
		});
	}

	function refresh() {
		if (snapshot) {
			applyData(snapshot.sources, (snapshotName || 'snapshot') + ' · ');
			paintSource();
			return;
		}
		paintSource();
		if (savedMode) {
			refreshSaved();
			refreshRules();
			return;
		}
		if (els.rfilter) { els.rfilter.hidden = !recordedMode; }
		if (els.rfMore) { els.rfMore.hidden = true; }
		var url = recordedMode ? API + '/traces/recorded' + recordedQuery(null) : API + '/traces';
		fetch(url, { headers: { Accept: 'application/json' } })
			.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
			.then(function (data) {
				applyData(data.sources, recordedMode ? (linkedCall ? 'call ' + linkedCall.toUpperCase() : 'recorded') + ' · ' : '');
				if (recordedMode) { recordedPage(data.sources); }
				if (recordedMode && linkedCall && !calls.length) {
					els.calls.innerHTML = '<p class="cf-muted vorpal-empty">No recording of call ' + escapeHtml(linkedCall)
						+ '. The flight recorder writes out only calls that went wrong.</p>';
				}
			})
			.catch(function (err) {
				setStatus('Error');
				els.calls.innerHTML = '<p class="cf-muted vorpal-error">Could not load traces: ' + escapeHtml(err.message) + '</p>';
			});
		refreshRules();
	}

	// ---- saved calls ----

	function refreshSaved() {
		fetch(API + '/traces/saved', { headers: { Accept: 'application/json' } })
			.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
			.then(function (data) {
				savedList = data.calls || [];
				setStatus('saved · ' + savedList.length + (savedList.length === 1 ? ' call' : ' calls'));
				renderCalls();
				if (linkedSaved) {
					var id = linkedSaved.toUpperCase();
					linkedSaved = null;
					openSaved(id);
				}
			})
			.catch(function (err) {
				setStatus('Error');
				els.calls.innerHTML = '<p class="cf-muted vorpal-error">Could not list saved calls: ' + escapeHtml(err.message) + '</p>';
			});
	}

	// Open one saved call: its steps, and the source as it was when it was saved.
	function openSaved(id) {
		fetch(API + '/traces/saved/' + encodeURIComponent(id), { headers: { Accept: 'application/json' } })
			.then(function (r) { if (!r.ok) { throw new Error(r.status === 404 ? 'it is no longer saved' : 'HTTP ' + r.status); } return r.json(); })
			.then(function (data) {
				lastSources = data.sources || [];
				verdicts = {};
				calls = aggregate(lastSources);
				sourceCache = data.sourceFiles || {};
				selectedCall = id;
				selectedStep = null;
				renderCalls();
				renderTimeline();
				renderLadder(currentCall());
				setTab('seq');
				els.title.textContent = 'Call ' + id;
				els.stepInfo.textContent = 'Saved ' + new Date(data.savedAt).toLocaleString()
					+ (data.savedBy ? ' by ' + data.savedBy : '') + '. Pick a step to see its message and source.';
				els.sourcePath.hidden = true;
				callButtons();
			})
			.catch(function (err) { setStatus('Could not open saved call ' + id + ': ' + err.message); });
	}

	function renderSaved() {
		if (!savedList.length) {
			els.calls.innerHTML = '<p class="cf-muted vorpal-empty">No saved calls. Pick a captured call and press Save Call.</p>';
			return;
		}
		var frag = document.createDocumentFragment();
		savedList.forEach(function (c) {
			var btn = document.createElement('button');
			btn.type = 'button';
			btn.className = 'cf-item vorpal-list-item' + (c.id === selectedCall ? ' cf-active' : '');
			if (c.id === selectedCall) { btn.setAttribute('aria-current', 'true'); }
			btn.innerHTML = '<span class="cf-item-title"></span><span class="cf-item-cat vorpal-list-sub"></span>';
			btn.querySelector('.cf-item-title').textContent = c.id + '  ·  ' + c.steps + ' steps';
			btn.querySelector('.cf-item-cat').textContent = new Date(c.firstMillis).toLocaleString()
				+ '  ·  ' + (c.apps || []).join(', ');
			btn.title = 'Saved ' + new Date(c.savedAt).toLocaleString() + (c.savedBy ? ' by ' + c.savedBy : '');
			btn.addEventListener('click', function () { openSaved(c.id); });
			frag.appendChild(btn);
		});
		els.calls.innerHTML = '';
		els.calls.appendChild(frag);
	}

	// Save Call shows on a captured or recorded call; Delete Saved Call on a
	// saved one.
	function callButtons() {
		var call = currentCall();
		// Saving and deleting need the viewer to read every call they see (the
		// server checks the call itself: all of it shown, text included).
		var readable = !!call && callReadable(call);
		if (els.keep) { els.keep.hidden = !call || savedMode || !!snapshot || !readable || !viewerOperator; }
		if (els.forget) { els.forget.hidden = !call || !savedMode || !readable || !viewerOperator; }
		if (els.report) { els.report.hidden = !call || !!snapshot; }
		if (els.save) { els.save.hidden = !calls.length; }
	}

	// Keep the selected call on the server: its steps from every app, and the
	// source behind them, so it reopens as it was.
	function saveCall() {
		var call = currentCall();
		if (!call) { return; }
		var id = call.sessionId;
		var sources = (lastSources || []).map(function (src) {
			var copy = {};
			Object.keys(src).forEach(function (k) { copy[k] = src[k]; });
			copy.steps = (src.steps || []).filter(function (s) { return s.sessionId === id; });
			return copy;
		}).filter(function (src) { return src.steps.length; });
		setStatus('Saving call ' + id + '…');
		fetchSources([call]).then(function (files) {
			return fetch(API + '/traces/saved/' + encodeURIComponent(id), {
				method: 'PUT',
				headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
				body: JSON.stringify({ sources: sources, sourceFiles: files })
			});
		}).then(function (r) {
			if (!r.ok) { return r.text().then(function (t) { throw new Error(t || 'HTTP ' + r.status); }); }
			setStatus('Saved call ' + id + ' · open it from Saved Calls');
		}).catch(function (err) { setStatus('Could not save call ' + id + ': ' + err.message); });
	}

	function deleteSaved() {
		var call = currentCall();
		if (!call || !window.confirm('Delete saved call ' + call.sessionId + '? This cannot be undone.')) { return; }
		var id = call.sessionId;
		fetch(API + '/traces/saved/' + encodeURIComponent(id), { method: 'DELETE' })
			.then(function (r) {
				if (!r.ok && r.status !== 404) { throw new Error('HTTP ' + r.status); }
				selectedCall = null;
				selectedStep = null;
				calls = [];
				lastSources = [];
				renderTimeline();
				renderLadder(null);
				callButtons();
				setStatus('Deleted saved call ' + id);
				refreshSaved();
			})
			.catch(function (err) { setStatus('Could not delete saved call ' + id + ': ' + err.message); });
	}

	// The armed rules, domain-wide (any app's copy describes them): while one
	// has time left the form gives way to "Armed · From ~ 5551234 · 4:12
	// left [Disarm]", counted down here from the deadline every app shares.
	function refreshRules() {
		if (!viewerOperator || !els.armForm) { return; }
		fetch(API + '/traces/rules', { headers: { Accept: 'application/json' } })
			.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.json(); })
			.then(function (data) {
				var byLabel = {}, now = Date.now();
				(data.sources || []).forEach(function (src) {
					(src.rules || []).forEach(function (r) {
						// An app built before arms expired reports no deadline,
						// and its rule stays until Disarm.
						var live = r.expiresAt ? r.expiresAt > now : src.enabled && !r.exhausted;
						if (live && !byLabel[r.label]) { byLabel[r.label] = r; }
					});
				});
				armedUntil = Object.keys(byLabel).map(function (l) {
					var r = byLabel[l];
					var plain = (r.pattern || '').replace(/^\.\*(.*)\.\*$/, '$1').replace(/\\Q|\\E/g, '');
					var text = r.pattern === '(hidden)' ? r.attribute + ' ~ (hidden)'
						: l === r.attribute + ' ~ ' + plain || l === r.attribute + ' ~ ' + r.pattern ? r.attribute + ' ~ ' + plain : l;
					return { text: text, expiresAt: r.expiresAt };
				});
				paintArmed();
			})
			.catch(function () { /* the strip is advisory */ });
	}

	function paintArmed() {
		if (!els.armForm || !viewerOperator) { return; }
		var now = Date.now();
		armedUntil = armedUntil.filter(function (r) { return !r.expiresAt || r.expiresAt > now; });
		var on = armedUntil.length > 0;
		els.armed.hidden = !on;
		els.armForm.hidden = on;
		if (!on) { return; }
		els.armedText.textContent = 'Armed · ' + armedUntil.map(function (r) {
			if (!r.expiresAt) { return r.text + ' · until Disarm'; }
			var left = Math.ceil((r.expiresAt - now) / 1000);
			return r.text + ' · ' + Math.floor(left / 60) + ':' + pad(left % 60) + ' left';
		}).join('  ·  ');
	}

	// Which calls the list shows, in the top bar's switch: Live, Recorded or
	// Saved (none while a snapshot file is open).
	function paintSource() {
		[[els.srcLive, !snapshot && !recordedMode && !savedMode], [els.srcRecorded, !snapshot && recordedMode],
			[els.srcSaved, !snapshot && savedMode]].forEach(function (b) {
			if (!b[0]) { return; }
			b[0].classList.toggle('cf-active', b[1]);
			b[0].setAttribute('aria-pressed', b[1] ? 'true' : 'false');
		});
		if (els.clear) { els.clear.hidden = !!snapshot || recordedMode || savedMode || !viewerOperator; }
	}

	// ---- rendering ----

	function renderCalls() {
		if (savedMode) {
			renderSaved();
			return;
		}
		if (!calls.length) {
			els.calls.innerHTML = snapshot
				? '<p class="cf-muted vorpal-empty">This snapshot holds no captured calls.</p>'
				: recordedMode
					? '<p class="cf-muted vorpal-empty">No recorded calls. The flight recorder writes out only calls that went wrong.</p>'
					: '<p class="cf-muted vorpal-empty">Nothing captured yet. Arm a rule, then place a matching call.</p>';
			return;
		}
		var frag = document.createDocumentFragment();
		calls.forEach(function (c) {
			var btn = document.createElement('button');
			btn.type = 'button';
			btn.className = 'cf-item vorpal-list-item' + (c.sessionId === selectedCall ? ' cf-active' : '');
			if (c.sessionId === selectedCall) { btn.setAttribute('aria-current', 'true'); }
			btn.innerHTML = '<span class="cf-item-title"></span><span class="cf-item-cat vorpal-list-sub"></span>';
			// the X-Vorpal-Session id is the call's key — lead with it; then the
			// UNIQUE apps it touched (c.apps repeats every time the call bounces
			// back through an app, which just wastes space here)
			var uniqueApps = c.apps.filter(function (a, i) { return c.apps.indexOf(a) === i; });
			btn.querySelector('.cf-item-title').textContent =
				c.sessionId + '  ·  ' + c.steps.length + ' steps';
			var found = verdictsOf(c.sessionId);
			btn.querySelector('.cf-item-cat').textContent =
				hhmmss(c.firstMillis) + '  ·  ' + uniqueApps.join(', ') + (found.length ? '  ·  ' + found[0] : '');
			if (found.length) { btn.title = found.join('\n'); }
			btn.addEventListener('click', function () {
				selectedCall = c.sessionId;
				selectedStep = null;
				renderCalls();
				renderTimeline();
				renderLadder(c);
				setTab('seq');
				showVerdict(c);
				callButtons();
			});
			frag.appendChild(btn);
		});
		els.calls.innerHTML = '';
		els.calls.appendChild(frag);
	}

	function renderTimeline() {
		var call = calls.find(function (c) { return c.sessionId === selectedCall; });
		if (!call) {
			els.timeline.innerHTML = '<p class="cf-muted vorpal-empty">Pick a call above.</p>';
			return;
		}
		var frag = document.createDocumentFragment();
		var httpPeer = httpParties(call.steps);
		call.steps.forEach(function (s, i) {
			var btn = document.createElement('button');
			btn.type = 'button';
			btn.className = 'cf-item vorpal-list-item tr-step' + (i === selectedStep ? ' cf-active' : '');
			if (i === selectedStep) { btn.setAttribute('aria-current', 'true'); }
			btn.innerHTML = '<span class="cf-item-title"></span><span class="cf-item-cat vorpal-list-sub"></span>';
			// direction-aware arrows: sent →, received ← (older data has no
			// direction — fall back to the original kind convention)
			var arrow = s.direction ? (s.direction === 'in' ? '←' : '→')
				: (s.kind === 'request' ? '→' : '←');
			btn.querySelector('.cf-item-title').textContent =
				'#' + (i + 1) + '  ' + s.app + '  ' + arrow + ' ' + (isHttp(s) ? 'HTTP ' : '') + s.label;
			// an in-step names its handler method when one was resolved
			// (process / processContinue / …); a receive nobody handled (a
			// fire-and-forget request's response) honestly names the servlet.
			// An HTTP step names its far end, and what made it (a connector, a token
			// fetch, a webhook).
			btn.querySelector('.cf-item-cat').textContent = isHttp(s)
				? (s.direction === 'in' ? 'from ' : 'to ') + httpPeer[i]
					+ (httpSource(s) ? '  ·  ' + httpSource(s) : '') + '  ·  ' + hhmmss(s.epochMillis)
				: !s.className
				? (s.direction === 'in' ? 'from ' : 'to ') + (s.peer || 'the network') + '  ·  ' + hhmmss(s.epochMillis)
				: (s.direction === 'in'
					? (isHandlerMethod(s.methodName)
						? simpleName(s.className) + '.' + s.methodName + '  ·  received'
						: 'received by ' + simpleName(s.className))
					: simpleName(s.className) + '.' + s.methodName + (s.line > 0 ? ':' + s.line : ''))
				+ '  ·  ' + hhmmss(s.epochMillis);
			btn.addEventListener('click', function () { selectStep(call, i); });
			frag.appendChild(btn);
		});
		var end = document.createElement('div');
		end.className = 'tr-end';
		end.textContent = '— end of recorded steps —';
		frag.appendChild(end);
		els.timeline.innerHTML = '';
		els.timeline.appendChild(frag);
	}

	// Show one of the three detail panels; the ladder, message and source live in
	// tabs so they don't stack and push each other off-screen. An arrow also
	// opens its message in a dialog (openMessage).
	function setTab(name) {
		activeTab = name;
		if (els.ladder) { els.ladder.hidden = name !== 'seq'; }
		if (els.message) { els.message.hidden = name !== 'msg'; }
		if (els.codePanel) { els.codePanel.hidden = name !== 'src'; }
		if (els.route) { els.route.hidden = name !== 'route'; }
		if (els.prettyTab) { els.prettyTab.hidden = name !== 'msg'; }
		if (name === 'route') { renderRoute(currentCall()); }
		[['seq', els.tabSeq], ['msg', els.tabMsg], ['src', els.tabSrc], ['route', els.tabRoute]].forEach(function (t) {
			if (!t[1]) { return; }
			t[1].className = 'tr-tab' + (t[0] === name ? ' cf-active' : '');
			t[1].setAttribute('aria-selected', t[0] === name ? 'true' : 'false');
		});
	}

	// Select a step from either side — the timeline row or a ladder arrow. Keeps
	// the two views, the source pane, and the SIP message all pointed at the same
	// step so clicking one highlights the other. The active tab is left alone —
	// selecting a step updates all three panels' content but never switches tabs.
	function selectStep(call, i) {
		selectedStep = i;
		renderTimeline();
		renderLadder(call);
		showStep(call, call.steps[i], i);
	}

	// ---- sequence (ladder) diagram ----
	// Geometry lives in trace-model.js (buildLadder/ladderSvg); this wrapper
	// only owns the page state — which call is drawn and which step is lit.

	function renderLadder(call) {
		if (!els.ladder) { return; }
		ladderCall = call || null;
		renderRoute(call);
		if (!call || !call.steps.length) {
			els.ladder.innerHTML = '<p class="cf-muted vorpal-empty">Pick a call to see its sequence diagram.</p>';
			return;
		}
		els.ladder.innerHTML = ladderSvg(call, selectedStep == null ? -1 : selectedStep, true);

		var onEl = els.ladder.querySelector ? els.ladder.querySelector('.tr-larrow-on') : null;
		if (onEl && onEl.scrollIntoView) { onEl.scrollIntoView({ block: 'nearest' }); }
	}

	// ---- route map ----
	// Where the call went: the places its messages passed through, placed on
	// the dashboard's network sites by the server (GET api/traces/route,
	// TraceRoute), which builds it from its own copy of the call (live,
	// recorded or saved), as this viewer may see it. A snapshot carries each
	// call's route as the server built it when the snapshot was saved. Fetched
	// again when the call or its number of steps changes (a live call
	// growing); selecting a step redraws from what was fetched. The model and
	// the drawing are trace-route.js, shared with the report and snapshots.
	var route = { key: null, data: null, error: null, pending: null };

	function routeKey(call) { return call.sessionId + '|' + call.steps.length; }

	// Where this page's calls come from, as the route endpoint names it.
	function routeFrom() { return recordedMode ? 'recorded' : savedMode ? 'saved' : 'live'; }

	function fetchRoute(sessionId, from) {
		return fetch(API + '/traces/route?call=' + encodeURIComponent(sessionId) + '&from=' + from,
			{ headers: { Accept: 'application/json' } }).then(function (r) {
			if (!r.ok) { return r.text().then(function (t) { throw new Error((t || '').split('\n')[0] || 'HTTP ' + r.status); }); }
			return r.json();
		});
	}

	function renderRoute(call) {
		var panel = els.route;
		if (!panel || activeTab !== 'route') { return; }
		if (!call || !call.steps.length) {
			panel.innerHTML = '<p class="cf-muted vorpal-empty">Pick a call to see where it went.</p>';
			return;
		}
		var key = routeKey(call);
		if (snapshot) {
			var carried = snapshot.routes && snapshot.routes[call.sessionId];
			route = carried ? { key: key, data: carried, error: null, pending: null }
				: { key: key, data: null, error: 'this snapshot was saved without its route', pending: null };
			drawRoute(call);
			return;
		}
		if (route.key === key && !route.pending) { drawRoute(call); return; }
		if (route.pending === key) { return; }
		if (!route.key || route.key.split('|')[0] !== call.sessionId) {
			panel.innerHTML = '<p class="cf-muted vorpal-empty">Placing the route…</p>';
		}
		route.pending = key;
		fetchRoute(call.sessionId, routeFrom()).then(function (d) {
			route = { key: key, data: d, error: null, pending: null };
		}, function (e) {
			route = { key: key, data: null, error: e.message || String(e), pending: null };
		}).then(function () {
			var c = currentCall();
			if (c) { renderRoute(c); }
		});
	}

	function drawRoute(call) {
		var panel = els.route, d = route.data;
		panel.innerHTML = '';
		if (route.error) {
			panel.innerHTML = '<p class="vorpal-error" role="alert">The route could not be placed: ' + escapeHtml(route.error) + '</p>';
			return;
		}
		var hidden = (call.steps || []).some(function (s) { return s.contentHidden && !s.masked; });
		var m = routeModel(d);
		if (!(d.legs || []).length) {
			panel.innerHTML = '<p class="cf-muted vorpal-empty">No addresses in this call\'s messages to place.'
				+ (hidden ? ' Some of its messages are hidden from you.' : '') + '</p>';
			return;
		}
		var wrap = document.createElement('div');
		wrap.className = 'tr-route-wrap';
		panel.appendChild(wrap);
		var left = document.createElement('div');
		left.className = 'tr-route-left';
		var right = document.createElement('div');
		right.className = 'tr-route-right';
		wrap.appendChild(left);
		wrap.appendChild(right);

		if (m.places.length && window.BladeMap && window.d3 && window.topojson) {
			var stage = document.createElement('div');
			stage.className = 'tr-route-map net__stage';
			left.appendChild(stage);
			BladeMap.atlases().then(function (atlases) {
				if (stage.isConnected) {
					drawRouteMap(stage, atlases, call, m.places, m.lines, {
						selectedStep: selectedStep, selectedPlace: selectedPlace,
						onPlace: function (p) { selectedPlace = selectedPlace === p.name ? null : p.name; drawRoute(call); },
						onLine: function (step) { selectStep(call, step); }
					});
				}
			}, function (e) {
				stage.textContent = 'The map could not be drawn: ' + (e.message || e);
			});
			var legend = document.createElement('div');
			legend.className = 'tr-route-legend';
			legend.innerHTML = routeLegendHtml();
			left.appendChild(legend);
		} else if (!m.configured) {
			left.appendChild(note('The dashboard has no network sites, so nothing can be put on a map. '
				+ 'Sites are set in the dashboard\'s settings (sites); the hops are listed here.'));
		} else {
			left.appendChild(note('None of these hops is on a site with a location.'));
		}

		var shown = selectedPlace && m.places.filter(function (p) { return p.name === selectedPlace; })[0];
		if (shown) { right.appendChild(placeCard(shown, m.hops, m.sites)); }
		else if (m.places.length) { right.appendChild(note('Click a place on the map for its details.')); }

		var list = document.createElement('div');
		list.className = 'tr-route-legs vorpal-list';
		m.items.forEach(function (it) {
			var t = routeItemText(m, it, call);
			var btn = document.createElement('button');
			btn.type = 'button';
			btn.className = 'vorpal-list-item tr-route-leg' + (t.n ? '' : ' tr-route-leg--plain') + (t.leg.step === selectedStep ? ' cf-active' : '');
			if (t.leg.step === selectedStep) { btn.setAttribute('aria-current', 'true'); }
			btn.innerHTML = (t.n ? '<span class="tr-route-n"></span>' : '') + '<span class="tr-route-hop"></span><span class="vorpal-list-sub"></span>';
			if (t.n) { btn.querySelector('.tr-route-n').textContent = t.n; }
			btn.querySelector('.tr-route-hop').textContent = t.hop;
			btn.querySelector('.vorpal-list-sub').textContent = t.sub;
			btn.addEventListener('click', function () { selectStep(call, t.leg.step); });
			list.appendChild(btn);
		});
		right.appendChild(list);

		if (m.unplaced.length && m.configured) {
			right.appendChild(note('On no site: ' + m.unplaced.join(', ') + '. Each is placed once the dashboard '
				+ 'locates it; adding an address to one of the dashboard\'s sites places it now.'));
		}
		// DB-IP's licence (CC BY 4.0) asks for this wherever its data is shown.
		if (m.dbip) { right.appendChild(note('IP geolocation by DB-IP (db-ip.com)')); }
		if (hidden) { right.appendChild(note('Some of this call\'s messages are hidden from you, so the hops and the voice path they name are missing.')); }
	}

	var selectedPlace = null; // the place whose details the Route tab shows

	// A country's name from its ISO code, in the browser's language.
	function countryName(code) {
		if (!code) { return ''; }
		try { return new Intl.DisplayNames([navigator.language || 'en'], { type: 'region' }).of(code) || code; }
		catch (e) { return code; }
	}

	// One place's details, as rows of label and value: for each address the
	// route met there, its host name, the network that owns it, where it is
	// and how that was found, and when the domain first and last saw it; for
	// a configured site, the site as the dashboard's settings describe it.
	function placeCard(p, hops, sites) {
		var card = document.createElement('section');
		card.className = 'tr-route-card vorpal-panel';
		var h = document.createElement('div');
		h.className = 'tr-route-card-head';
		h.innerHTML = '<strong></strong><button type="button" class="vorpal-btn vorpal-btn-secondary vorpal-btn-sm">Close</button>';
		h.querySelector('strong').textContent = p.label;
		h.querySelector('button').addEventListener('click', function () { selectedPlace = null; drawRoute(currentCall()); });
		card.appendChild(h);
		var table = function (rows) {
			var dl = document.createElement('dl');
			dl.className = 'tr-route-facts';
			rows.filter(function (r) { return r[1] != null && r[1] !== ''; }).forEach(function (r) {
				var dt = document.createElement('dt'), dd = document.createElement('dd');
				dt.textContent = r[0];
				dd.textContent = r[1];
				dl.appendChild(dt);
				dl.appendChild(dd);
			});
			return dl;
		};
		var site = sites.filter(function (s) { return s.name === p.name; })[0] || {};
		if (!p.located) {
			card.appendChild(table([
				['Site', site.name + (p.home ? ' (this domain\'s servers)' : '')],
				['Where', site.city],
				['Coordinates', site.lat != null ? site.lat.toFixed(4) + ', ' + site.lon.toFixed(4) : ''],
				['Roles', (site.roles || []).join(', ')],
				['Placed by', 'the dashboard\'s sites setting']
			]));
		}
		hops.filter(function (x) { return x.site === p.name && x.kind !== 'server'; }).forEach(function (x) {
			var d = x.detail || {};
			card.appendChild(table([
				['Address', x.address],
				['Host name', d.hostName],
				['Network', d.asNumber ? 'AS' + d.asNumber + (d.asName ? ' · ' + d.asName : '') : d.asName],
				['City', d.city],
				['Region', d.region],
				['Country', countryName(d.country)],
				['Coordinates', d.lat != null ? Number(d.lat).toFixed(4) + ', ' + Number(d.lon).toFixed(4) : ''],
				['Placed by', !x.located ? 'the dashboard\'s sites setting' : /^site /.test(x.located)
					? 'a private address, at the site of the server that saw it' : x.located],
				['First seen', d.firstSeen ? new Date(d.firstSeen).toLocaleString() : ''],
				['Last seen', d.lastSeen ? new Date(d.lastSeen).toLocaleString() + (d.seenCount ? ' · seen ' + d.seenCount + ' times' : '') : '']
			]));
		});
		var servers = hops.filter(function (x) { return x.site === p.name && x.kind === 'server'; }).map(function (x) { return x.address; });
		if (servers.length) { card.appendChild(table([['Servers', servers.join(', ')]])); }
		return card;
	}

	function note(text) {
		var p = document.createElement('p');
		p.className = 'cf-muted tr-route-note';
		p.textContent = text;
		return p;
	}

	// A recorded call opens on what went wrong; the sequence diagram is below it.
	function showVerdict(call) {
		var found = verdictsOf(call.sessionId);
		if (els.like) { els.like.hidden = !callerNumber(call); }
		if (els.copy) { els.copy.hidden = !found.length; }
		if (!found.length) {
			if (els.around) { els.around.hidden = true; }
			aroundFor = null;
			return;
		}
		els.title.textContent = 'Call ' + call.sessionId;
		els.stepInfo.textContent = found.concat(partiesOf(call.sessionId)).join('  ·  ');
		els.sourcePath.hidden = true;
		showAround(call);
	}

	// ---- the call as text ----
	// What a person pastes into a ticket or sends a carrier: the verdict, each
	// step with its time and far end, and what surrounded the call. Plain
	// text, one fact a line, readable without the page.
	function callText(call) {
		var lines = ['Call ' + call.sessionId + (call.steps.length ? ', ' + new Date(call.firstMillis).toISOString() : '')];
		verdictsOf(call.sessionId).forEach(function (v) { lines.push(v); });
		lines.push('');
		call.steps.forEach(function (s, i) {
			lines.push('#' + (i + 1) + '  ' + hhmmss(s.epochMillis) + '  ' + s.app + (s.direction === 'in' ? ' <- ' : ' -> ')
				+ s.label + (s.direction === 'in' ? ' from ' : ' to ') + (s.peer || 'the network'));
		});
		if (els.around && !els.around.hidden) {
			lines.push('');
			lines.push(els.around.innerText.replace(/ ↗/g, '').replace(/\n{2,}/g, '\n').trim());
		}
		return lines.join('\n') + '\n';
	}

	if (els.copy) {
		els.copy.addEventListener('click', function () {
			var call = currentCall();
			if (!call) { return; }
			var text = callText(call);
			var done = function () { setStatus('copied call ' + call.sessionId + ' as text'); };
			if (navigator.clipboard && navigator.clipboard.writeText) {
				navigator.clipboard.writeText(text).then(done, function () { window.prompt('Copy the call:', text); });
			} else {
				window.prompt('Copy the call:', text);
			}
		});
	}

	// ---- around a recorded call ----
	// What surrounded the call, read from the dashboard's reports (same site,
	// same login): the server that minute, how many calls went wrong the same
	// way, the changes in the hour before, and the log. Without the dashboard
	// only the log link shows. Fetched once per call, not on every refresh.

	var aroundFor = null;
	var BOARD = '/blade/dashboard/';
	var ZONE = (function () {
		try { return Intl.DateTimeFormat().resolvedOptions().timeZone || ''; } catch (e) { return ''; }
	})();

	function report(name, query) {
		return fetch(BOARD + 'data?r=' + name + '&tz=' + encodeURIComponent(ZONE) + query, { credentials: 'same-origin' })
			.then(function (r) { return r.ok ? r.json() : null; })
			.then(function (j) { var t = j && j[name]; return t && t.rows ? t : null; })
			.catch(function () { return null; });
	}

	function hhmm(millis) { return hhmmss(millis).slice(0, 5); }

	function el(tag, text, cls) {
		var e = document.createElement(tag);
		if (text != null) { e.textContent = text; }
		if (cls) { e.className = cls; }
		return e;
	}

	function link(text, href) {
		var a = el('a', text + ' ↗');
		a.href = href;
		a.target = '_blank';
		a.rel = 'noopener';
		return a;
	}

	function boardLink(text, from, until, extra) {
		return link(text, BOARD + 'index.html#range=custom&from=' + from + '&until=' + until + (extra || ''));
	}

	// A report's row by column name.
	function cell(t, row, name) { return row[t.columns.indexOf(name)]; }

	// calls.causes names a cause by its columns; the row for this verdict is
	// found by them, so the dashboard's key is used as it built it.
	function causeRow(t, rec) {
		var v = rec.verdict;
		function norm(x) { return x == null || x === '(none)' ? '' : String(x); }
		var who = v.fault === 'downstream' ? v.peer : rec.app + ' on ' + rec.server;
		return t.rows.find(function (r) {
			return norm(cell(t, r, 'fault')) === norm(v.fault || 'dropped') && norm(cell(t, r, 'finding')) === norm(v.finding)
				&& norm(cell(t, r, 'method')) === norm(v.method) && norm(cell(t, r, 'status')) === norm(v.status)
				&& norm(cell(t, r, 'who')) === norm(who);
		}) || null;
	}

	// One change in words, as the dashboard's Changes tab says it (board.js
	// changeDays): keep the two alike.
	function changeText(t, x) {
		var change = cell(t, x, 'change'), server = cell(t, x, 'server'), what = cell(t, x, 'what');
		var file = cell(t, x, 'file'), failed = cell(t, x, 'failed on');
		failed = failed && failed !== '[]' ? String(failed).replace(/[\[\]"]/g, '') : '';
		switch (change) {
		case 'server restarted': return server + ' restarted';
		case 'application restarted': return what + ' restarted on ' + server;
		case 'config pushed': return file + ' pushed' + (failed ? ', FAILED on ' + failed : '');
		default: return file + ' ' + String(what).split(' · ').reverse().join(' by ');
		}
	}

	function showAround(call) {
		var box = els.around;
		if (!box) { return; }
		var recs = verdicts[call.sessionId] || [];
		if (!recs.length) { box.hidden = true; aroundFor = null; return; }
		if (aroundFor === call.sessionId) { box.hidden = false; return; }
		aroundFor = call.sessionId;
		var rec = recs[0], server = rec.server, t = call.firstMillis;
		var end = call.steps.length ? call.steps[call.steps.length - 1].epochMillis : t;
		box.innerHTML = '';
		box.appendChild(el('h2', 'Around this call', 'tr-around-title vorpal-panel-title'));
		var list = el('dl', null, 'tr-around-list');
		box.appendChild(list);
		box.hidden = false;
		function row(term) {
			var dd = el('dd');
			list.appendChild(el('dt', term));
			list.appendChild(dd);
			return dd;
		}
		var minute = server ? row(server + ' that minute') : null;
		var same = row('The same cause');
		var changes = row('Changes in the hour before');
		var logs = row('Its log');
		if (server) {
			logs.appendChild(link(rec.app + ' on ' + server + ' at ' + hhmmss(t) + ', searched for ' + call.sessionId,
				'/blade/logs/logs.html?server=' + encodeURIComponent(server) + '&app=' + encodeURIComponent(rec.app)
				+ '&at=' + t + '&q=' + encodeURIComponent(call.sessionId)));
		} else {
			logs.textContent = 'the record names no server';
		}
		[minute, same, changes].forEach(function (dd) { if (dd) { dd.textContent = 'reading…'; } });

		var half = 12 * 3600000, from = t - half, until = Math.min(Date.now(), t + half);
		var reads = [
			server ? report('platform.servers', '&server=' + encodeURIComponent(server) + '&from=' + (t - 120000)
				+ '&until=' + (end + 60000)) : Promise.resolve(null),
			report('calls.causes', '&from=' + from + '&until=' + until),
			report('changes', '&from=' + (t - 3600000) + '&until=' + t)
		];
		Promise.all(reads).then(function (r) {
			if (aroundFor !== call.sessionId) { return; }
			if (!r[0] && !r[1] && !r[2]) {
				[minute, same, changes].forEach(function (dd) { if (dd) { dd.textContent = 'the dashboard is not reachable'; } });
				return;
			}
			if (minute) {
				var srv = r[0] && r[0].rows[0];
				minute.textContent = '';
				if (!srv) {
					minute.textContent = 'no sample that minute';
				} else {
					var p = r[0];
					minute.appendChild(document.createTextNode([
						cell(p, srv, 'state'),
						'heap at most ' + cell(p, srv, 'peak heap %') + '%',
						'CPU at most ' + cell(p, srv, 'peak cpu %') + '%',
						cell(p, srv, 'most stuck threads') + ' stuck threads',
						cell(p, srv, 'refused') + ' requests refused'
					].join(' · ') + '  '));
					minute.appendChild(boardLink('on the board', t - 1800000, Math.min(Date.now(), end + 1800000),
						'&server=' + encodeURIComponent(server)));
				}
			}
			same.textContent = '';
			var c = r[1] && causeRow(r[1], rec);
			if (!c) {
				same.textContent = r[1] ? 'no other call recorded it' : 'not known';
			} else {
				var n = cell(r[1], c, 'calls'), first = cell(r[1], c, 'first'), last = cell(r[1], c, 'last');
				same.appendChild(boardLink(n === 1 ? 'only this call, in the 12 hours either side'
					: n + ' calls, recorded ' + hhmmss(first).slice(0, 8) + ' to ' + hhmmss(last).slice(0, 8), from, until,
					'&cause=' + encodeURIComponent(cell(r[1], c, 'cause'))));
			}
			changes.textContent = '';
			var ch = r[2] ? r[2].rows.filter(function (x) { return cell(r[2], x, 'at') <= t; }) : null;
			if (!ch) {
				changes.textContent = 'not known';
			} else if (!ch.length) {
				changes.textContent = 'none';
			} else {
				ch.sort(function (a, b) { return cell(r[2], b, 'at') - cell(r[2], a, 'at'); });
				var ul = el('ul', null, 'tr-around-changes');
				ch.slice(0, 5).forEach(function (x) {
					var at = cell(r[2], x, 'at');
					ul.appendChild(el('li', hhmm(at) + '  ' + changeText(r[2], x) + ', '
						+ Math.round((t - at) / 60000) + ' min before'));
				});
				changes.appendChild(document.createTextNode(ch.length + (ch.length === 1 ? ' change' : ' changes')
					+ (ch.length > 5 ? ', the newest five:' : ':')));
				changes.appendChild(ul);
			}
		});
	}

	// The address a recorded call came from: its first step is the INVITE
	// received, and a recorded step names the far end as address:port.
	// The calling number of a recorded call, for "trace the next call like
	// this": its From's user part, digits only; null without one.
	function callerNumber(call) {
		if (!recordedMode || !els.armForm || !call) { return null; }
		var p = (verdicts[call.sessionId] || []).map(function (x) { return x.parties; }).filter(Boolean)[0];
		var from = p && p.from;
		if (!from) {
			for (var i = 0; i < call.steps.length && !from; i++) { from = sipHeader(call.steps[i].message, 'from', 'f'); }
		}
		var m = from && /(?:sips?|tel):\+?([0-9]{4,})/.exec(from);
		return m ? m[1] : null;
	}

	// The header a rule matches: From, To, Request-URI, or any header named
	// in the Other header box.
	function setAttribute(attribute) {
		var listed = ['From', 'To', 'Request-URI'].indexOf(attribute) >= 0;
		els.attribute.value = listed ? attribute : '__other__';
		els.attributeOther.value = listed ? '' : attribute;
		paintAttribute();
	}

	function paintAttribute() {
		var other = els.attribute.value === '__other__';
		els.attributeOtherField.hidden = !other;
		els.attributeOther.required = other;
	}

	function chosenAttribute() {
		return els.attribute.value === '__other__' ? els.attributeOther.value.trim() : els.attribute.value;
	}

	// Fill in the arm form; the person checks it and presses Arm. Nothing is
	// armed from a link or a click here.
	function prefill(attribute, pattern, label, why) {
		if (!els.armForm) { return; }
		setAttribute(attribute || 'From');
		els.pattern.value = pattern || '';
		els.label.value = label || '';
		els.armForm.scrollIntoView({ block: 'nearest' });
		els.armForm.querySelector('button[type="submit"]').focus();
		setStatus(why);
	}

	function showStep(call, s, i) {
		if (isHttp(s)) {
			els.title.textContent = 'Step #' + (i + 1) + ' — ' + kindWord(s) + ' ' + s.label
				+ (s.direction === 'in' ? ' received by ' : ' sent by ') + s.app;
			els.stepInfo.textContent = hhmmss(s.epochMillis) + '  ·  ' + (s.direction === 'in' ? 'from ' : 'to ')
				+ httpParties(call.steps)[i] + '  ·  session ' + call.sessionId
				+ (s.server ? '  ·  recorded on ' + s.server : '');
			els.sourcePath.textContent = httpSource(s);
			els.sourcePath.hidden = !els.sourcePath.textContent;
			showMessage(s.message, s.trimmed ? '(not kept: a saved call keeps troubleshooting details only)' : '(no message was recorded for this step)', s.contentHidden, s.masked);
			if (s.className) { loadSource(s); return; }
			// Recorded by a framework older than the source pins.
			if (els.code) { els.code.innerHTML = '<li class="tr-line"><span class="tr-line-text">This HTTP step was recorded without a source position.</span></li>'; }
			return;
		}
		if (!s.className) { // recorded: no SIP text, no source position
			var kind = s.kind === 'request' ? 'request' : 'response';
			els.title.textContent = 'Step #' + (i + 1) + ' — ' + kind + ' ' + s.label
				+ (s.direction === 'in' ? ' received by ' : ' sent by ') + s.app;
			els.stepInfo.textContent = hhmmss(s.epochMillis) + '  ·  ' + (s.direction === 'in' ? 'from ' : 'to ')
				+ (s.peer || 'the network') + '  ·  leg ' + s.leg + (s.server ? '  ·  recorded on ' + s.server : '');
			els.sourcePath.hidden = true;
			showMessage(null, '(the flight recorder keeps no SIP text)');
			if (els.code) { els.code.innerHTML = '<li class="tr-line"><span class="tr-line-text">The flight recorder keeps no source position.</span></li>'; }
			return;
		}
		var dirWord = s.direction === 'in' ? 'received by' : 'sent by';
		els.title.textContent = 'Step #' + (i + 1) + ' — ' + kindWord(s) + ' ' + s.label + ' ' + dirWord + ' ' + s.app;
		els.stepInfo.textContent = hhmmss(s.epochMillis) + '  ·  session ' + call.sessionId
			+ (s.server ? '  ·  recorded on ' + s.server : '');
		els.sourcePath.textContent = s.direction === 'in'
			? (isHandlerMethod(s.methodName)
				? s.className + '.' + s.methodName + ' (handler)'
				: 'received by ' + s.className + ' — no app-level handler (nothing processed this message)')
			: s.className + '.' + s.methodName + (s.line > 0 ? ':' + s.line : '');
		els.sourcePath.hidden = false;
		showMessage(s.message, s.trimmed ? '(not kept: a saved call keeps troubleshooting details only)' : '(no raw message was recorded for this step)', s.contentHidden, s.masked);
		loadSource(s);
	}

	// The Source tab for a step with a class: from the cache, the snapshot, or
	// the app, with its line marked.
	function loadSource(s) {
		var key = s.app + '|' + s.className;
		if (sourceCache[key] != null) {
			renderSource(sourceCache[key], markLineFor(sourceCache[key], s));
			return;
		}
		if (snapshot) {
			var embedded = snapshot.sourceFiles ? snapshot.sourceFiles[key] : null;
			els.code.innerHTML = '';
			if (embedded != null) {
				sourceCache[key] = embedded;
				renderSource(embedded, markLineFor(embedded, s));
			} else {
				var msg = document.createElement('li');
				msg.className = 'tr-line';
				msg.textContent = 'Source was not included in this snapshot.';
				els.code.appendChild(msg);
			}
			return;
		}
		if (!viewerOperator) {
			els.code.innerHTML = '<li class="tr-line"><span class="tr-line-text">The source is shown to WebLogic admin roles only.</span></li>';
			return;
		}
		els.code.innerHTML = '<li class="tr-line"><span class="tr-line-text">Loading source…</span></li>';
		fetch(API + '/source?app=' + encodeURIComponent(s.app)
				+ '&className=' + encodeURIComponent(s.className))
			.then(function (r) { if (!r.ok) { throw new Error('HTTP ' + r.status); } return r.text(); })
			.then(function (src) {
				sourceCache[key] = src;
				renderSource(src, markLineFor(src, s));
			})
			.catch(function (err) {
				els.code.innerHTML = '';
				var li = document.createElement('li');
				li.className = 'tr-line';
				li.textContent = 'Could not load source: ' + err.message;
				els.code.appendChild(li);
			});
	}

	// A step without a line pin (a received message) still names the handling
	// method (e.g. "process") — find its declaration in the source so the
	// handler is highlighted anyway. Declaration-looking lines win; the
	// synthetic hints never match a real method.
	function markLineFor(src, s) {
		if (s.line > 0) { return s.line; }
		var m = s.methodName;
		if (!isHandlerMethod(m)) { return -1; }
		var lines = String(src).split('\n');
		var re = new RegExp('\\b' + m.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\s*\\(');
		var candidate = -1;
		for (var i = 0; i < lines.length; i++) {
			if (re.test(lines[i])) {
				if (/\b(public|protected|private)\b/.test(lines[i])) { return i + 1; }
				if (candidate < 0) { candidate = i + 1; }
			}
		}
		return candidate;
	}

	function renderSource(src, markLine) {
		var lines = String(src).split('\n');
		var frag = document.createDocumentFragment();
		var markEl = null;
		lines.forEach(function (text, idx) {
			var n = idx + 1;
			var li = document.createElement('li');
			li.className = 'tr-line' + (n === markLine ? ' tr-mark' : '');
			var gutter = document.createElement('span');
			gutter.className = 'tr-gutter';
			gutter.textContent = (n === markLine ? '▶ ' : '') + n;
			var code = document.createElement('span');
			code.className = 'tr-line-text';
			code.textContent = text;
			li.appendChild(gutter);
			li.appendChild(code);
			if (n === markLine) { markEl = li; }
			frag.appendChild(li);
		});
		els.code.innerHTML = '';
		els.code.appendChild(frag);
		if (markEl) { markEl.scrollIntoView({ block: 'center' }); }
	}

	// ---- snapshot save/load ----

	function fetchText(url) {
		return fetch(url).then(function (r) {
			if (!r.ok) { throw new Error(url + ': HTTP ' + r.status); }
			return r.text();
		});
	}

	function fetchDataUrl(url) {
		return fetch(url)
			.then(function (r) {
				if (!r.ok) { throw new Error(url + ': HTTP ' + r.status); }
				return r.blob();
			})
			.then(function (blob) {
				return new Promise(function (resolve, reject) {
					var fr = new FileReader();
					fr.onload = function () { resolve(fr.result); };
					fr.onerror = function () { reject(new Error(url + ': read failed')); };
					fr.readAsDataURL(blob);
				});
			});
	}

	// One source file per unique app|className across every captured step, so
	// the exported timeline keeps its marked-line code view. A class whose
	// source the gallery can't serve is skipped, not fatal.
	// The source behind every step of `list` (default: every call on screen).
	function fetchSources(list) {
		if (snapshot && snapshot.sourceFiles) { return Promise.resolve(snapshot.sourceFiles); }
		var wanted = {};
		(list || calls).forEach(function (c) {
			c.steps.forEach(function (s) {
				if (s.className) { wanted[s.app + '|' + s.className] = s; }
			});
		});
		var keys = Object.keys(wanted);
		return Promise.all(keys.map(function (key) {
			if (sourceCache[key] != null) { return Promise.resolve(sourceCache[key]); }
			var s = wanted[key];
			return fetchText(API + '/source?app=' + encodeURIComponent(s.app)
					+ '&className=' + encodeURIComponent(s.className))
				.catch(function () { return null; });
		})).then(function (texts) {
			var files = {};
			keys.forEach(function (key, i) {
				if (texts[i] != null) { files[key] = texts[i]; }
			});
			return files;
		});
	}

	// The map's libraries and both atlases, so the snapshot's Route tab draws
	// with no server (about 420 KB). Null when they cannot be read: the
	// snapshot then lists each route without its map.
	function fetchMapKit() {
		var lib = '/blade/portal/lib/';
		return Promise.all([
			fetchText(lib + 'vendor/d3.min.js'), fetchText(lib + 'vendor/topojson-client.min.js'), fetchText(lib + 'blade-map.js'),
			fetchText(lib + 'vendor/states-albers-10m.json'), fetchText(lib + 'vendor/land-110m.json')
		]).then(function (p) {
			return { js: p[0] + '\n' + p[1] + '\n' + p[2], atlases: { us: JSON.parse(p[3]), world: JSON.parse(p[4]) } };
		}).catch(function () { return null; });
	}

	// Each call's route as the server builds it for this viewer, by Vorpal-ID:
	// a snapshot carries them, since it has no server to ask. A call whose
	// route cannot be built is left out (its Route tab says so).
	function fetchRoutes() {
		if (snapshot) { return Promise.resolve(snapshot.routes || {}); }
		var from = routeFrom(), out = {};
		return Promise.all(calls.map(function (c) {
			return fetchRoute(c.sessionId, from).then(function (d) { out[c.sessionId] = d; }, function () { /* left out */ });
		})).then(function () { return out; });
	}

	// Writes the export in the access log first (api/traces/exported): a file
	// leaving with callers' numbers in it is never made unrecorded.
	function recordExport(ids, as) {
		return fetch(API + '/traces/exported?as=' + as + '&calls=' + encodeURIComponent(ids.join(',')),
			{ headers: { Accept: 'application/json' } }).then(function (r) {
			if (!r.ok) { throw new Error('the access log did not record it (HTTP ' + r.status + ')'); }
		});
	}

	function saveSnapshot() {
		if (!calls.length) {
			alert('Nothing to save — capture some calls first.');
			return;
		}
		setStatus('Building snapshot…');
		var ids = calls.map(function (c) { return c.sessionId; }).filter(function (id) { return /^[0-9A-Fa-f]{1,16}$/.test(id); });
		(ids.length ? recordExport(ids, 'download') : Promise.resolve()).then(function () {
			return buildAndDownload();
		}).catch(function (err) {
			setStatus('Not downloaded: ' + err.message);
		});
	}

	function buildAndDownload() {
		return Promise.all([
			fetchText('trace-model.js').then(function (model) {
				return fetchText('trace-route.js').then(function (routeJs) {
					return fetchText('traces.js').then(function (js) {
						// model and route first: traces.js expects their globals at parse time
						return model + '\n' + routeJs + '\n' + js;
					});
				});
			}),
			fetchText('callflow.css'),
			fetchText('/blade/portal/brand/brand.css'),
			fetchDataUrl('/blade/portal/brand/vorpal_splotch.svg').catch(function () { return null; }),
			fetchSources(),
			fetchMapKit(),
			fetchRoutes()
		]).then(function (parts) {
			download(buildSnapshotHtml({
				js: parts[0], appCss: parts[1], brandCss: parts[2],
				mark: parts[3], sourceFiles: parts[4], map: parts[5], routes: parts[6]
			}));
			refresh();
		});
	}

	function buildSnapshotHtml(parts) {
		// never spell the closing script tag literally — this file gets
		// inlined into the snapshot's own <script> block
		var SCRIPT_END = '<' + '/script>';
		var PRETTY_TITLE = 'On: headers one per line, JSON and XML bodies indented. Off: the message exactly as recorded.';
		var PRETTY_TAB_BUTTON = '<button id="tr-pretty-tab" type="button" class="tr-btn tr-pretty vorpal-btn vorpal-btn-secondary vorpal-btn-sm" aria-pressed="true" hidden title="'
			+ PRETTY_TITLE + '">Pretty print: on</button>';
		var PRETTY_POPUP_BUTTON = '<button id="tr-pretty-popup" type="button" class="tr-btn tr-pretty vorpal-btn vorpal-btn-secondary vorpal-btn-sm" aria-pressed="true" title="'
			+ PRETTY_TITLE + '">Pretty print: on</button>';
		var now = new Date();
		var data = {
			kind: 'blade-trace-snapshot',
			version: 1,
			exportedAt: now.getTime(),
			host: location.host,
			sources: lastSources,
			sourceFiles: parts.sourceFiles,
			routes: parts.routes || {}
		};
		// `</` → `<\/` (a legal JSON escape) so embedded source text can never
		// terminate the data block early
		var json = JSON.stringify(data).replace(/<\//g, '<\\/');
		var brandCss = parts.brandCss;
		// The snapshot keeps the theme it was saved in; it carries no switch.
		var theme = document.documentElement.getAttribute('data-theme') || 'light';
		var when = now.toLocaleString();
		return [
			'<!DOCTYPE html>',
			'<html lang="en" data-theme="' + theme + '">',
			'<head>',
			'<meta charset="UTF-8">',
			'<meta name="viewport" content="width=device-width, initial-scale=1.0">',
			'<title>BLADE Trace Snapshot · ' + escapeHtml(when) + '</title>',
			'<style>' + brandCss + '</style>',
			'<style>' + parts.appCss + '</style>',
			'</head>',
			'<body class="vorpal-glass tr-app">',
			'<div class="vorpal-app">',
			'<header class="vorpal-topbar">',
			'<span class="vorpal-brand">'
				+ (parts.mark ? '<img class="vorpal-brand-mark" src="' + parts.mark + '" alt="Vorpal">' : '')
				+ '</span>',
			'<span class="vorpal-appmark">Trace Snapshot</span>',
			'<div class="vorpal-topbar-right"><span>exported ' + escapeHtml(when)
				+ (data.host ? ' from ' + escapeHtml(data.host) : '') + '</span>'
				+ '<span id="status" class="vorpal-pill">Loading…</span></div>',
			'</header>',
			'<main class="vorpal-main">',
			'<div class="tr-page">',
			'<div class="tr-layout">',
			'<aside class="tr-left vorpal-panel" aria-label="Captured calls">',
			'<div class="cf-group-label vorpal-label">Captured calls</div>',
			'<div id="tr-calls" class="vorpal-list"></div>',
			'<div class="cf-group-label vorpal-label">Timeline</div>',
			'<div id="tr-timeline" class="vorpal-list"><p class="cf-muted vorpal-empty">Pick a call above.</p></div>',
			'</aside>',
			'<article class="cf-detail vorpal-panel">',
			'<div class="cf-detail-head">',
			'<h1 id="tr-title">Call Traces</h1>',
			'<p id="tr-step-info" class="cf-blurb">Each row on the left is one message an app sent or received. Pick a call to see its sequence diagram; pick a step to see the raw SIP message and, for sent steps, the source line that emitted it.</p>',
			'<div id="tr-source-path" class="cf-source-path" hidden></div>',
			'</div>',
			'<div class="tr-tabbar">',
			'<div class="tr-tabs vorpal-tabs" role="tablist" aria-label="Detail views">',
			'<button type="button" class="tr-tab cf-active" id="tr-tab-seq" data-tab="seq" role="tab" aria-selected="true">Sequence</button>',
			'<button type="button" class="tr-tab" id="tr-tab-msg" data-tab="msg" role="tab" aria-selected="false">Message</button>',
			'<button type="button" class="tr-tab" id="tr-tab-src" data-tab="src" role="tab" aria-selected="false">Source</button>',
			'<button type="button" class="tr-tab" id="tr-tab-route" data-tab="route" role="tab" aria-selected="false">Route</button>',
			'</div>',
			PRETTY_TAB_BUTTON,
			'</div>',
			'<div class="tr-panels">',
			'<section id="tr-ladder" class="tr-ladder tr-panel" data-tab="seq" aria-label="Sequence diagram"></section>',
			'<pre id="tr-message" class="tr-sipmsg tr-panel" data-tab="msg" hidden></pre>',
			'<pre id="tr-code-panel" class="cf-code tr-panel" data-tab="src" hidden><ol id="tr-code" class="tr-lines"></ol></pre>',
			'<section id="tr-route" class="tr-route tr-panel" data-tab="route" aria-label="Route map" hidden></section>',
			'</div>',
			'<dialog id="tr-msg-dialog" class="tr-msg-dialog vorpal-dialog" aria-labelledby="tr-msg-title">',
			'<div class="tr-msg-head vorpal-dialog-head"><h2 id="tr-msg-title" class="vorpal-dialog-title"></h2>',
			PRETTY_POPUP_BUTTON,
			'<button id="tr-msg-close" type="button" class="tr-btn vorpal-btn vorpal-btn-secondary vorpal-btn-sm" aria-label="Close">Close</button></div>',
			'<pre id="tr-msg-popup" class="tr-sipmsg"></pre>',
			'</dialog>',
			'</article>',
			'</div>',
			'</div>',
			'</main>',
			'</div>',
			'<script id="blade-trace-data" type="application/json">' + json + SCRIPT_END,
			'<script>window.BLADE_TRACE_SNAPSHOT=JSON.parse(document.getElementById(\'blade-trace-data\').textContent);' + SCRIPT_END,
			parts.map ? '<script id="blade-map-atlases" type="application/json">' + JSON.stringify(parts.map.atlases).replace(/<\//g, '<\\/') + SCRIPT_END : '',
			parts.map ? '<script>window.BLADE_MAP_ATLASES=JSON.parse(document.getElementById(\'blade-map-atlases\').textContent);' + SCRIPT_END : '',
			parts.map ? '<script>' + parts.map.js.replace(/<\/script/gi, '<\\/script') + SCRIPT_END : '',
			'<script>' + parts.js + SCRIPT_END,
			'</body>',
			'</html>'
		].join('\n');
	}

	function download(html) {
		var d = new Date();
		var name = 'blade-traces-' + d.getFullYear() + pad(d.getMonth() + 1) + pad(d.getDate())
			+ '-' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds()) + '.html';
		var blob = new Blob([html], { type: 'text/html' });
		var a = document.createElement('a');
		a.href = URL.createObjectURL(blob);
		a.download = name;
		document.body.appendChild(a);
		a.click();
		document.body.removeChild(a);
		setTimeout(function () { URL.revokeObjectURL(a.href); }, 5000);
	}

	function loadSnapshotFile(file) {
		var fr = new FileReader();
		fr.onload = function () {
			try {
				var text = String(fr.result);
				var parsed;
				if (text.charAt(0) === '{') {
					parsed = JSON.parse(text); // raw snapshot (or api/traces payload)
				} else {
					var m = text.match(/<script[^>]*id="blade-trace-data"[^>]*>([\s\S]*?)<\/script>/);
					if (!m) { throw new Error('no embedded trace data found'); }
					parsed = JSON.parse(m[1]);
				}
				if (!parsed.sources) { throw new Error('not a trace snapshot'); }
				snapshot = parsed;
				snapshotName = file.name;
				selectedCall = null;
				selectedStep = null;
				sourceCache = {};
				if (els.rules) { els.rules.textContent = 'Viewing a snapshot file. Live returns to the captured calls.'; }
				refresh();
			} catch (err) {
				alert('Could not load snapshot: ' + err.message);
			}
		};
		fr.readAsText(file);
	}

	// ---- arming controls (absent in an exported snapshot page) ----

	if (els.armForm) {
		els.armForm.addEventListener('submit', function (ev) {
			ev.preventDefault();
			if (!els.pattern.value.trim()) { return; }
			fetch(API + '/traces/arm?attribute=' + encodeURIComponent(chosenAttribute())
				+ '&pattern=' + encodeURIComponent(els.pattern.value.trim())
				+ '&minutes=' + encodeURIComponent(els.minutes.value || '5')
				+ (els.label.value.trim() ? '&label=' + encodeURIComponent(els.label.value.trim()) : ''), { method: 'POST' })
				.then(function (r) {
					if (!r.ok) { return r.text().then(function (t) { throw new Error(t || ('HTTP ' + r.status)); }); }
					return r.json();
				})
				.then(function (d) {
					if (els.rules) {
						els.rules.textContent = d.missed && d.missed.length ? 'Not armed in ' + d.missed.join(', ') + '.' : '';
					}
					refresh();
				})
				.catch(function (err) { setStatus('Not armed: ' + err.message); });
		});

		els.attribute.addEventListener('change', paintAttribute);
		els.disarm.addEventListener('click', function () { armedUntil = []; paintArmed(); post('/traces/disarm'); });
		els.clear.addEventListener('click', function () {
			selectedCall = null;
			selectedStep = null;
			post('/traces/clear');
		});
		if (els.like) {
			els.like.addEventListener('click', function () {
				var call = currentCall();
				var number = callerNumber(call);
				if (!number) { return; }
				prefill('From', number, 'like call ' + call.sessionId,
					'Filled in: the next calls from ' + number + '. Check it, then press Arm.');
			});
		}
		// ?arm=1&attribute=&pattern=&label= from a link: filled in, never armed.
		if (params.get('arm') === '1' && !snapshot) {
			prefill(params.get('attribute') || 'From', params.get('pattern'), params.get('label'),
				'Filled in from a link. Check it, then press Arm.');
		}

		// The switch: Live, Recorded or Saved. Leaving a snapshot file is Live.
		var showSource = function (which) {
			snapshot = null;
			snapshotName = null;
			recordedMode = which === 'recorded';
			savedMode = which === 'saved';
			linkedCall = null;
			sourceCache = {};
			if (savedMode) { calls = []; }
			if (els.rfCall) { els.rfCall.value = ''; }
			[els.like, els.copy, els.around].forEach(function (e) { if (e) { e.hidden = true; } });
			if (els.rules) { els.rules.textContent = ''; }
			selectedCall = null;
			selectedStep = null;
			renderTimeline();
			renderLadder(null);
			callButtons();
			refresh();
		};
		if (els.refreshBtn) { els.refreshBtn.addEventListener('click', refresh); }
		if (els.srcLive) { els.srcLive.addEventListener('click', function () { showSource('live'); }); }
		if (els.srcRecorded) { els.srcRecorded.addEventListener('click', function () { showSource('recorded'); }); }
		if (els.srcSaved) { els.srcSaved.addEventListener('click', function () { showSource('saved'); }); }
		if (els.keep) { els.keep.addEventListener('click', saveCall); }
		if (els.forget) { els.forget.addEventListener('click', deleteSaved); }

		// Live keeps itself current; the armed strip counts down every second.
		setInterval(function () {
			if (!snapshot && !recordedMode && !savedMode && !document.hidden) { refresh(); }
		}, 5000);
		setInterval(paintArmed, 1000);

		if (els.save) { els.save.addEventListener('click', saveSnapshot); }
		if (els.report) {
			els.report.addEventListener('click', function () {
				if (!selectedCall) { return; }
				window.open('report.html?session=' + encodeURIComponent(selectedCall) + (savedMode ? '&saved=1' : recordedMode ? '&recorded=1' : ''),
					'_blank');
			});
		}
		els.load.addEventListener('click', function () { els.file.click(); });
		els.file.addEventListener('change', function () {
			if (els.file.files && els.file.files[0]) {
				loadSnapshotFile(els.file.files[0]);
				els.file.value = ''; // same file re-loadable later
			}
		});
	}

	// The Message tab: the message laid out by messageHtml, or a plain note
	// when nothing was recorded. Kept so the pretty-print toggle can redraw it.
	var shownMessage = null, shownNone = '', shownHidden = false;
	var shownMasked = false;
	function showMessage(message, none, hidden, masked) {
		shownMessage = message || null;
		shownNone = none || '';
		shownHidden = !!hidden;
		shownMasked = !!masked;
		if (!els.message) { return; }
		if (message) {
			// The troubleshooting view says so above the message, in words.
			els.message.innerHTML = (shownMasked ? '<span class="tr-masked-note">Troubleshooting view: callers\' numbers, names, identity headers and non-SDP bodies are masked (•••).</span>\n' : '')
				+ messageHtml(message, prettyPrint);
		}
		else { els.message.textContent = shownHidden ? '(hidden: your access does not include message text)' : shownNone; }
	}

	// Pretty print: on, the message is laid out for reading (messageHtml);
	// off, it is the text exactly as recorded. One setting for the Message tab
	// and the popup, remembered in this browser. The button says which way it
	// is in words, and aria-pressed carries the same state.
	var PRETTY_KEY = 'blade-trace-pretty';
	var prettyPrint = true;
	try { prettyPrint = localStorage.getItem(PRETTY_KEY) !== 'off'; } catch (e) { /* storage blocked: default on */ }
	function paintPretty() {
		[els.prettyTab, els.prettyPopup].forEach(function (b) {
			if (!b) { return; }
			b.textContent = 'Pretty print: ' + (prettyPrint ? 'on' : 'off');
			b.setAttribute('aria-pressed', prettyPrint ? 'true' : 'false');
		});
	}
	function togglePretty() {
		prettyPrint = !prettyPrint;
		try { localStorage.setItem(PRETTY_KEY, prettyPrint ? 'on' : 'off'); } catch (e) { /* not remembered */ }
		paintPretty();
		showMessage(shownMessage, shownNone, shownHidden, shownMasked);
		if (els.msgDialog && els.msgDialog.open && els.message) { els.msgPopup.innerHTML = els.message.innerHTML; }
	}
	[els.prettyTab, els.prettyPopup].forEach(function (b) { if (b) { b.addEventListener('click', togglePretty); } });
	paintPretty();

	// The raw SIP message of one arrow, in a dialog over the ladder. Titled the
	// way the arrow reads: label, then who sent it to whom. The Message tab
	// shows the same text, for stepping through the timeline without a dialog.
	function openMessage(call, i) {
		if (!els.msgDialog) { return; }
		var model = buildLadder(call);
		var a = model.arrows.filter(function (x) { return x.canonical === i; })[0];
		els.msgTitle.textContent = '#' + (i + 1) + '  ' + (a
			? a.label + '  ·  ' + model.lanes[a.from] + ' → ' + model.lanes[a.to]
			: call.steps[i].label + '  ·  ' + call.steps[i].app);
		els.msgPopup.innerHTML = els.message ? els.message.innerHTML : messageHtml(call.steps[i].message || '', prettyPrint);
		if (!els.msgDialog.open) { els.msgDialog.showModal(); }
		els.msgPopup.scrollTop = 0;
	}

	// Clicking a ladder arrow selects its step (the reverse of the timeline →
	// ladder link) and opens its message. Delegated so it survives every
	// re-render of the SVG.
	if (els.ladder) {
		els.ladder.addEventListener('click', function (ev) {
			var t = ev.target;
			var g = t && t.closest ? t.closest('[data-step]') : null;
			if (!g || !ladderCall) { return; }
			var i = parseInt(g.getAttribute('data-step'), 10);
			if (!isNaN(i) && ladderCall.steps[i]) {
				var call = ladderCall;
				selectStep(call, i);
				openMessage(call, i);
			}
		});
	}

	// The dialog closes on its button, on Escape (the browser's own), and on a
	// click outside its box, which lands on the dialog element itself.
	if (els.msgDialog) {
		els.msgClose.addEventListener('click', function () { els.msgDialog.close(); });
		els.msgDialog.addEventListener('click', function (ev) {
			if (ev.target === els.msgDialog) { els.msgDialog.close(); }
		});
	}

	// Detail-view tabs.
	[['seq', els.tabSeq], ['msg', els.tabMsg], ['src', els.tabSrc], ['route', els.tabRoute]].forEach(function (t) {
		if (t[1]) { t[1].addEventListener('click', function () { setTab(t[0]); }); }
	});

	function post(path) {
		fetch(API + path, { method: 'POST' })
			.then(function (r) {
				if (!r.ok) { return r.text().then(function (t) { throw new Error(t || ('HTTP ' + r.status)); }); }
				return r.json();
			})
			.then(refresh)
			.catch(function (err) { setStatus('Error'); alert(err.message); });
	}

	setTab('seq');
	refresh();
})();
