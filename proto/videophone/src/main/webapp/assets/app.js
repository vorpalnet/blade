/*
 * Vorpal Phone: FaceTime-style calls from a phone's browser, one HTML5 app for iOS and Android.
 *
 * Calls go through the BLADE WebRTC gateway with the phone app's client library (BladePhone), so
 * every call is SIP on the network side. A call to another browser carries video both ways,
 * peer to peer; a call to a phone number goes out through the gateway, and the far end, having no
 * camera, sends no video (the page then shows the person's initial instead).
 *
 * Who is calling: with accounts on in the phone app (blade-phone.json accounts.enabled), a person
 * signs in with an email address and a password and is called at <name>@<domain>. The sign-in is
 * a cookie the phone app sets and only it reads (HttpOnly), so it lasts on this browser without the
 * page keeping anything secret. With accounts off and guests on, the person just picks a name. Either
 * way the phone app mints a gateway token each time the page registers. The page keeps one
 * registered socket while it is open, so a call can ring it; a phone that sleeps closes the socket,
 * and the page registers again when it wakes.
 *
 * The name, people and recent calls live in this browser only (localStorage).
 *
 * Call links: someone signed in taps Send a link, and the phone's share sheet sends a text holding
 * `?call=<secret>&name=<the name typed>`. Whoever opens it without an account gets a token from the
 * link alone (whether or not guests are on) and one button that calls the sender. The link's caller
 * is named `<name>.<hex>`, as `yolanda.afb1cd`, which only a link can be: every screen shows it as
 * the name, and the sender's phones answer it by themselves, so: tap the link, tap Call, and the two
 * are talking. Someone signed in who opens a link calls the sender as themselves; that call rings.
 *
 * Call alerts: with the person's permission the page subscribes to Web Push and sends the
 * subscription with its registration. The gateway registers it as a push binding (RFC 8599), so
 * when the app is closed a call wakes the phone with a notification (sw.js); tapping it opens the
 * app, which registers again and answers that call when it arrives.
 *
 * Media server features: a call between two browsers never touches a media server, so recording,
 * captions and the like need the call moved onto one. That is a deployment's choice, so it is an
 * optional module, assets/features.js, absent from this WAR: a deployment that has one overlays it,
 * and this page loads it at start through the `host` object below. Without it the page is a phone.
 */

import { BladePhone } from './blade-webrtc.js?v=7';

const $ = (id) => document.getElementById(id);

const PHONE_API = '/blade/phone/api/v1';
/** How long an outgoing call may ring before the page gives up. */
const RING_SECONDS = 45;
const CONTACTS_KEY = 'videophone.contacts';
const RECENTS_KEY = 'videophone.recents';
const NAME_KEY = 'videophone.name';
/**
 * A call link's caller, `<name>.<hex>@<domain>`: the name its sender typed, and six hex digits of
 * the link's digest, which tie it to its link (the server's AccountResource.linkHandle).
 */
const LINK_CALLER = /^([a-z0-9-]+)\.([0-9a-f]{6})@/;

/** The call links this browser made: `[{ caller, expires }]`, so it can answer their calls. */
const LINKS_KEY = 'videophone.links';
/** A name the phone app will issue: its GuestResource takes the same. */
const NAME = /^[a-z0-9][a-z0-9._-]{0,31}$/;

const params = new URLSearchParams(location.search);

// ?relay=1 sends all media through the TURN relay, as a phone on a strict network would: for
// testing the relay. The library builds its own peer connections, so the policy goes in here.
if (params.get('relay') === '1') {
  const Native = window.RTCPeerConnection;
  window.RTCPeerConnection = function RelayOnly(config = {}) { return new Native({ ...config, iceTransportPolicy: 'relay' }); };
  window.RTCPeerConnection.prototype = Native.prototype;
}

let session = null;     // the phone app's settings: { accounts, guests, domain, gateway, stunServer, account? }
/// Signed in with an account (accounts on), rather than a guest's chosen name.
let accountMode = false;
/// Opened from a call link: `{ token, callee, calleeName }`. The page is then only a way to call
/// the person who sent it.
let link = null;
/** The call a link this page opened is for, signed in or not: `{ callee, choices }`, set up as it says. */
let linkCall = null;
/// A call link made ahead of the tap, so the share sheet opens inside it: `{ url, caller, expires }`.
let readyLink = null;
let myName = null;
let settingUp = false;
/// A call to answer as soon as it rings: the person tapped its notification. `{ from, until }`.
let autoAnswer = null;
/// The app put its line down on purpose (it went to the background with call alerts on): no
/// reconnecting until it is in front again.
let asleep = false;  // the setup screen is open: no registering until it closes
let myAor = null;
let phone = null;       // the BladePhone: one registered socket
let lineReady = false;
let reconnectTimer = null;
let backoff = 1000;
let call = null;        // the call in progress: { role, peer, video, startedAt, ... }
let ringing = null;     // the call ringing this page: { from }
let camera = null;      // our camera, while it is on
let nextVideo = null;   // a conference picture waiting for its first frames (host.showVideo)
let facing = 'user';
let contacts = [];
let recents = [];
/// The media server features module's hooks, when the deployment has one (see loadFeatures).
let features = null;

// ==== small helpers ============================================================================

function show(screen) {
  for (const el of document.querySelectorAll('[data-screen]')) el.hidden = el.dataset.screen !== screen;
}

function notice(text) {
  $('notice').textContent = text || '';
  $('notice').hidden = !text;
}

function log(...args) {
  // Kept on purpose: the headless tests read these from the console.
  console.log('[videophone]', ...args);
  if (traceOn) trace(args);
}

/// The trace: every log line, running down over the call's picture, so a person on a bad call can
/// see what the page sees (and screenshot it) without a console. Off by default, so a call looks
/// clean; `?trace=1` turns it on from a link and `?trace=0` off, tapping the sound line toggles it,
/// and the choice stays in this browser.
const TRACE_KEY = 'videophone.trace';
let traceOn = params.get('trace') === '1'
  || (params.get('trace') !== '0' && localStorage.getItem(TRACE_KEY) === '1');

function trace(args) {
  const box = document.getElementById('trace');
  if (!box) return;
  const text = args.map((a) => (typeof a === 'string' ? a : JSON.stringify(a))).join(' ');
  const line = document.createElement('div');
  line.textContent = `${new Date().toTimeString().slice(0, 8)} ${text}`;
  box.append(line);
  while (box.childElementCount > 80) box.firstElementChild.remove();
}

function showTrace(on) {
  traceOn = on;
  localStorage.setItem(TRACE_KEY, on ? '1' : '0');
  $('trace').hidden = !on;
  if (on) log('trace on');
  checkBuild();
}

/// Which build this page runs, and which the server has now. A page left open, or an installed app
/// brought back, keeps the scripts it loaded across a redeploy, and an old page against a new
/// server is the mismatch to rule out first. The build writes build.json (the phone) and
/// assets/features-build.json (the media server features overlay); the first read is what this
/// page loaded with, and a later read that differs says the server has moved on. Shown at the top
/// of the call screen with the trace on, and always when the page is behind.
const BUILD_FILES = {
  phone: new URL('../build.json', import.meta.url),
  features: new URL('features-build.json', import.meta.url),
};
let loadedBuild = null;

async function readBuild() {
  const out = {};
  for (const [name, url] of Object.entries(BUILD_FILES)) {
    try {
      const r = await fetch(url, { cache: 'no-store' });
      const b = r.ok ? await r.json() : null;
      out[name] = b ? `${b.version} ${b.built.replace(/^\d{4}-(\d\d-\d\d)T(\d\d:\d\d:\d\d).*$/, '$1 $2Z')}` : 'none';
    } catch {
      out[name] = 'unknown';
    }
  }
  return out;
}

async function checkBuild() {
  const now = await readBuild();
  loadedBuild ||= now;
  const behind = Object.keys(now).some((k) => now[k] !== loadedBuild[k] && now[k] !== 'unknown');
  const text = `build: phone ${loadedBuild.phone} · features ${loadedBuild.features}`
    + (behind ? ` · OUT OF DATE, the server has phone ${now.phone} · features ${now.features}: reload` : '');
  $('build').textContent = text;
  $('build').classList.toggle('stale', behind);
  $('build').hidden = !traceOn && !behind;
  log(text);
}

/** `sip:alice@host;x=y` or `"Alice" <sip:alice@host>` to `alice@host`. */
function bare(address) {
  const s = String(address || '').trim();
  const m = /<([^>]+)>/.exec(s);
  return (m ? m[1] : s).replace(/^sips?:/i, '').replace(/[;?].*$/, '').toLowerCase();
}

/** A phone number, as the gateway takes it (+ and digits), or null when `text` is not one. */
function phoneNumber(text) {
  const t = String(text || '').trim();
  if (!/^\+?[\d\s().-]{7,}$/.test(t)) return null;
  const digits = t.replace(/\D/g, '');
  if (t.startsWith('+')) return `+${digits}`;
  return digits.length === 10 ? `+1${digits}` : `+${digits}`;
}

/** What the person typed, as something to dial: a number, an address, or a bare name on our domain. */
function target(text) {
  const n = phoneNumber(text);
  if (n) return n;
  const t = bare(text);
  if (!t) return null;
  if (t.includes('@')) return t;
  const domain = (myAor || '').split('@')[1];
  return domain ? `${t}@${domain}` : null;
}

function nameOf(address) {
  const a = bare(address);
  const c = contacts.find((x) => x.address === a);
  if (c) return c.name;
  const linked = LINK_CALLER.exec(a);
  if (linked) {
    // `--` and what follows tells apart two people who opened the same link (GuestResource#link).
    const who = linked[1].replace(/--[0-9a-f]+$/, '');
    return who === 'guest' ? 'Guest'
      : who.split('-').map((w) => w.charAt(0).toUpperCase() + w.slice(1)).join(' ');
  }
  return phoneNumber(a.split('@')[0]) && !a.includes('@') ? a : a.split('@')[0];
}

function initial(name) {
  const ch = String(name || '?').replace(/^\+/, '').trim().charAt(0);
  return ch ? ch.toUpperCase() : '?';
}

// ==== identity =================================================================================

async function loadGuest() {
  const r = await fetch(`${PHONE_API}/guest`, { headers: { Accept: 'application/json' }, cache: 'no-store' });
  if (!r.ok) throw new Error(`HTTP ${r.status}`);
  return r.json();
}

/** The phone app's settings, and who is signed in on this browser. */
async function loadAccount() {
  const r = await fetch(`${PHONE_API}/account`, { headers: { Accept: 'application/json' }, cache: 'no-store' });
  if (r.status === 404) return loadGuest();     // a phone app from before accounts
  if (!r.ok) throw new Error((await r.json().catch(() => ({}))).error || `HTTP ${r.status}`);
  return r.json();
}

/** POST to the account API; rejects with the server's own words and the status. */
async function accountPost(path, body) {
  const r = await fetch(`${PHONE_API}/account/${path}`, {
    method: 'POST', headers: { Accept: 'application/json', 'Content-Type': 'application/json' }, cache: 'no-store',
    body: JSON.stringify(body || {}),
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) {
    const e = new Error(data.error || `HTTP ${r.status}`);
    e.status = r.status;
    throw e;
  }
  return data;
}

/** A token for `name`: it lives about a minute, so one is minted per registration. */
async function mintToken(name) {
  if (accountMode) return accountPost('token', {});
  if (link) return linkToken(link.token);
  const r = await fetch(`${PHONE_API}/guest/token`, {
    method: 'POST', headers: { Accept: 'application/json', 'Content-Type': 'application/json' }, cache: 'no-store',
    body: JSON.stringify({ name }),
  });
  if (!r.ok) {
    const e = new Error((await r.json().catch(() => ({}))).error || `HTTP ${r.status}`);
    e.status = r.status;
    throw e;
  }
  return r.json();
}

/**
 * This browser's own id, kept in localStorage: every tab of one browser shares it. A call link
 * gives its guest an address made from it, so the same link opened again in another tab is the
 * same person, and the room hangs up the leftover tab's leg; another phone is someone else. A
 * private window that keeps nothing gets a new id each time, as every page did before.
 */
function browserId() {
  try {
    let id = localStorage.getItem(BROWSER_KEY);
    if (!id) {
      id = crypto.randomUUID();
      localStorage.setItem(BROWSER_KEY, id);
    }
    return id;
  } catch {
    return '';
  }
}
const BROWSER_KEY = 'videophone.browser';

/** A token for a call link's guest, and who the link calls. */
async function linkToken(token) {
  const r = await fetch(`${PHONE_API}/guest/link`, {
    method: 'POST', headers: { Accept: 'application/json', 'Content-Type': 'application/json' }, cache: 'no-store',
    body: JSON.stringify({ token, name: link?.name || '', browser: browserId() }),
  });
  if (!r.ok) {
    const e = new Error((await r.json().catch(() => ({}))).error || `HTTP ${r.status}`);
    e.status = r.status;
    throw e;
  }
  return r.json();
}

// ==== people and recent calls ==================================================================

function loadLists() {
  try { contacts = JSON.parse(localStorage.getItem(CONTACTS_KEY) || '[]'); } catch { contacts = []; }
  try { recents = JSON.parse(localStorage.getItem(RECENTS_KEY) || '[]'); } catch { recents = []; }
  if (!Array.isArray(contacts)) contacts = [];
  if (!Array.isArray(recents)) recents = [];
}

function saveLists() {
  try {
    localStorage.setItem(CONTACTS_KEY, JSON.stringify(contacts));
    localStorage.setItem(RECENTS_KEY, JSON.stringify(recents.slice(0, 30)));
  } catch { /* a private window keeps nothing */ }
}

/** Keep someone we called or who called us, so they can be called back with one tap. */
function remember(address) {
  const a = bare(address);
  if (!a || a === myAor || contacts.some((c) => c.address === a)) return;
  contacts.push({ name: nameOf(a), address: a });
  saveLists();
}

function addRecent(address, direction, outcome) {
  recents.unshift({ address: bare(address), direction, outcome, at: Date.now() });
  saveLists();
  renderLists();
}

function renderLists() {
  const ready = lineReady && !call;
  $('btn-dial').disabled = !ready;
  const people = contacts.filter((c) => c.address !== myAor);
  $('contacts-empty').hidden = people.length > 0;
  $('btn-export').hidden = !people.length;
  $('contacts').replaceChildren(...people.map((c) => {
    const li = document.createElement('li');
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'contact';
    b.dataset.address = c.address;
    b.disabled = !ready;
    const avatar = document.createElement('span');
    avatar.className = 'avatar';
    avatar.textContent = initial(c.name);
    const text = document.createElement('span');
    text.className = 'contact-text';
    const name = document.createElement('span');
    name.className = 'contact-name';
    name.textContent = c.name;
    const address = document.createElement('span');
    address.className = 'contact-address';
    address.textContent = c.address;
    text.append(name, address);
    const go = document.createElement('span');
    go.className = 'contact-go';
    go.textContent = c.address.includes('@') ? 'Video call' : 'Call';
    b.append(avatar, text, go);
    b.addEventListener('click', () => placeCall(c.address));
    li.append(b);
    return li;
  }));

  $('recents-empty').hidden = recents.length > 0;
  const when = (t) => new Date(t).toLocaleString([], { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' });
  $('recents').replaceChildren(...recents.slice(0, 15).map((r) => {
    const li = document.createElement('li');
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'recent' + (r.outcome === 'missed' ? ' missed' : '');
    b.disabled = !ready;
    const dir = document.createElement('span');
    dir.className = 'recent-dir';
    dir.textContent = r.direction === 'in' ? '↙' : '↗';     // arrow in, arrow out
    dir.title = r.direction === 'in' ? 'incoming' : 'outgoing';
    const text = document.createElement('span');
    text.className = 'recent-text';
    const name = document.createElement('span');
    name.className = 'recent-name';
    name.textContent = nameOf(r.address);
    const how = document.createElement('span');
    how.className = 'recent-how';
    how.textContent = `${r.direction === 'in' ? 'Incoming' : 'Outgoing'} · ${r.outcome} · ${when(r.at)}`;
    text.append(name, how);
    b.append(dir, text);
    b.addEventListener('click', () => placeCall(r.address));
    li.append(b);
    return li;
  }));
}

$('add-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const name = $('add-name').value.trim();
  const address = target($('add-address').value);
  if (!name || !address) { notice('An address looks like name@vorpal.net; a number like +1 415 555 0100.'); return; }
  contacts = [...contacts.filter((c) => c.address !== address), { name, address }];
  saveLists();
  renderLists();
  $('add-name').value = '';
  $('add-address').value = '';
  notice('');
});

$('dial-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const to = target($('dial').value);
  if (!to) { notice('Type an address (name@vorpal.net, or just the name) or a phone number.'); return; }
  $('dial').value = '';
  placeCall(to);
});

// ==== the phone's own contacts =================================================================

/*
 * The contact picker (navigator.contacts) shows the phone's own list and hands the page only the
 * people the person picks. Chrome on Android has it; Safari has it behind a feature flag, so the
 * buttons stay hidden until the browser offers it. Nothing writes to the phone's Contacts from a page:
 * the way in is a vCard, which the phone offers to add.
 */
const PICKER = 'contacts' in navigator && 'select' in navigator.contacts;
$('btn-pick').hidden = !PICKER;
$('btn-link-pick').hidden = !PICKER;

/** One person from the phone's contacts, or null when none was picked. */
async function pickContact() {
  try {
    const [c] = await navigator.contacts.select(['name', 'tel', 'email'], { multiple: false });
    return c || null;
  } catch (e) {
    log('contact picker', e.message);
    return null;
  }
}

/** What to call someone at: an address on our domain, else a phone number, else any address. */
function bestAddress(tels, emails) {
  const domain = (myAor || '').split('@')[1];
  const ours = (emails || []).map(bare).find((e) => domain && e.endsWith(`@${domain}`));
  const tel = (tels || []).map(phoneNumber).find(Boolean);
  return ours || tel || (emails || []).map(bare).find((e) => e.includes('@')) || '';
}

/** Opens Add someone with a person filled in, for the person to check and save. */
function offerContact(name, address) {
  $('add').open = true;
  $('add-name').value = name || '';
  $('add-address').value = address || '';
  $('add').scrollIntoView({ block: 'center' });
  notice(address ? 'Check the details and tap Save.' : 'No phone number or address came with that contact.');
}

$('btn-pick').addEventListener('click', async () => {
  const c = await pickContact();
  if (c) offerContact(c.name?.[0], bestAddress(c.tel, c.email));
});

$('btn-link-pick').addEventListener('click', async () => {
  const c = await pickContact();
  if (c?.name?.[0]) $('link-name').value = c.name[0];
});

/**
 * The people as vCards. Each carries a link back into this app that puts them in the dial box, so
 * tapping it in the phone's Contacts starts a call here; a phone number goes in as a number too.
 */
function vcards(people) {
  const app = new URL('./', location.href).href;
  const esc = (v) => String(v).replace(/[\\,;]/g, (m) => `\\${m}`).replace(/\n/g, '\\n');
  return people.map((c) => [
    'BEGIN:VCARD',
    'VERSION:3.0',
    `FN:${esc(c.name)}`,
    `N:;${esc(c.name)};;;`,
    ...(phoneNumber(c.address) ? [`TEL;TYPE=CELL:${c.address}`] : []),
    `item1.URL:${app}?dial=${encodeURIComponent(c.address)}`,
    'item1.X-ABLabel:Vorpal Phone',
    'END:VCARD',
  ].join('\r\n')).join('\r\n') + '\r\n';
}

$('btn-export').addEventListener('click', async () => {
  const people = contacts.filter((c) => c.address !== myAor);
  if (!people.length) return;
  const file = new File([vcards(people)], 'Vorpal Phone.vcf', { type: 'text/vcard' });
  if (navigator.canShare?.({ files: [file] })) {
    try {
      await navigator.share({ files: [file] });
      return;
    } catch (e) {
      if (e.name === 'AbortError') return;
      log('share', e.message);
    }
  }
  const a = document.createElement('a');
  a.href = URL.createObjectURL(file);
  a.download = file.name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 60000);
});

/** Opened from the phone: ?dial= from a contact's link, ?add= from something shared to the app. */
function openedWith() {
  const dial = params.get('dial');
  const add = params.get('add');
  if (!dial && !add) return;
  history.replaceState(null, '', location.pathname);
  if (dial) {
    $('dial').value = dial;
    notice(`Tap Call to call ${nameOf(dial)}.`);
  } else {
    offerContact(params.get('name'), bestAddress([params.get('tel')], [params.get('email')]));
  }
}

// ==== missed-call badge ========================================================================

/*
 * The count of calls missed while the app was out of sight, on its home-screen icon. The service
 * worker counts the ones pushed while the app was closed, so the count lives where both can reach it.
 */
const BADGE = 'videophone-badge';

async function badge(more) {
  if (!navigator.setAppBadge) return;
  try {
    const c = await caches.open(BADGE);
    const r = more ? await c.match('./badge') : null;
    const n = more ? (r ? Number(await r.text()) || 0 : 0) + 1 : 0;
    await c.put('./badge', new Response(String(n)));
    if (n) await navigator.setAppBadge(n);
    else await navigator.clearAppBadge();
  } catch (e) {
    log('badge', e.message);
  }
}

// ==== the line: one registered socket ==========================================================

async function register() {
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  if (phone?.ws && phone.ws.readyState <= WebSocket.OPEN) return;   // connecting or open already
  let grant;
  try {
    grant = await mintToken(myName);
  } catch (e) {
    if (link && e.status === 404) {
      // The link expired while the page was open: nothing to call with until a new one comes.
      lineState('offline', e.message);
      $('link-text').textContent = 'This link has expired. Ask the person who sent it for a new one.';
      $('btn-join').hidden = true;
      return;
    }
    if (accountMode && e.status === 401) {
      // The sign-in ended (signed out elsewhere, or a new password): sign in again.
      lineState('offline', e.message);
      return signIn('Your sign-in ended. Sign in again.');
    }
    if (accountMode && e.status === 403) {
      // Not confirmed yet: no amount of retrying helps until the link is opened.
      lineState('offline', e.message);
      notice(e.message);
      return;
    }
    if (e.status === 403 || e.status === 400 || e.status === 409) {
      // Guests were turned off, or the name is refused: ask again rather than retry forever.
      lineState('offline', e.message);
      return setup(e.message);
    }
    lineState('offline', `could not get a token: ${e.message}`);
    return retry();
  }
  phone.aor = grant.aor;
  phone.token = grant.token;
  // STUN, and a TURN relay with a fresh credential when the server has one: the relay is what
  // carries a call between two phones that cannot reach each other directly.
  if (Array.isArray(grant.iceServers) && grant.iceServers.length) phone.iceServers = grant.iceServers;
  try {
    await phone.connect();
    backoff = 1000;
    myAor = phone.aor;
    lineReady = true;
    if (!accountMode) $('who').textContent = `${myName} · ${myAor}`;
    lineState('ready');
  } catch (e) {
    lineState('offline', e.message);
    retry();
  }
}

function retry() {
  if (reconnectTimer) return;
  const wait = backoff;
  backoff = Math.min(backoff * 2, 30000);
  reconnectTimer = setTimeout(() => { reconnectTimer = null; register(); }, wait);
}

function lineState(state, why) {
  const el = $('line-state');
  el.dataset.state = state;
  el.textContent = state === 'ready' ? 'Ready for calls' : `Offline${why ? `: ${why}` : ', reconnecting'}`;
  renderLists();
}

function wirePhone() {
  phone.onStateChange = (state) => {
    log('state', state);
    if (state === 'suspended') {
      // The socket closed during the call (the network changed): the call waits on the server.
      // Reconnect at once, in front or not, and the library takes the call back.
      lineReady = false;
      lineState('offline', 'reconnecting');
      if (call) notice('Reconnecting…');
      backoff = 1000;
      register();
      return;
    }
    if (state !== 'idle') return;
    // The socket closed: the phone slept, the network changed, or the server went away.
    lineReady = false;
    if (ringing) missed(`Missed call from ${nameOf(ringing.from)}.`);
    if (call) endCall('The connection to the server was lost.', 'failed');
    lineState('offline');
    if (document.visibilityState === 'visible' && !settingUp && !asleep) retry();
  };
  phone.onIncoming = ({ from }) => incoming(from);
  phone.onResumed = () => { log('call resumed on the new connection'); notice(''); };
  // A ring into a room (another browser moving our call onto the media server, or asking us into
  // one) is the features module's business; a page without one has no rooms.
  phone.onRing = (d) => { log('ring', d.action, d.from, d.room); features?.onRing(d); };
  phone.onProgress = (d) => {
    log('progress', d.status);
    if (!call) return;
    if (d.status === 'ringing') $('remote-state').textContent = 'Ringing…';
    // A phone number's carrier sends its own ringback; ours would play over it.
    if (d.sdp && !call.video) stopTone();
  };
  phone.onEstablished = () => connected();
  phone.onEnded = (d) => {
    log('ended', d.reason);
    // The direct call was put down because the call moved onto the media server: the call goes on.
    // During the move too; should the move fail, the call ends then (host.notAnchored).
    if (call?.anchored || call?.room) { call.directGone = true; return; }
    if (ringing) { missed(`Missed call from ${nameOf(ringing.from)}.`); return; }
    if (call) endCall(endedText(d.reason), call.startedAt ? 'answered' : 'not answered');
  };
  phone.onRemoteStream = (stream, track) => {
    log('track', track.kind);
    $('remote').srcObject = stream;
    if ($('remote-audio').srcObject !== stream) $('remote-audio').srcObject = stream;
    playRemote();
    track.addEventListener('unmute', paintRemote);
    track.addEventListener('mute', paintRemote);
    track.addEventListener('ended', paintRemote);
    paintRemote();
  };
  phone.onError = (m) => {
    log('error', m);
    if (call && /media connection failed/.test(m)) {
      $('net').hidden = false;
      $('net').textContent = 'No connection to the other phone';
    }
  };
}

/** Why a call ended, from the gateway's reason ("486 Busy Here", "socket closed", ...). */
function endedText(reason) {
  const who = call ? nameOf(call.peer) : 'They';
  const status = parseInt(String(reason || ''), 10);
  if (call && !call.startedAt) {
    switch (status) {
      case 486: case 600: return `${who} is busy.`;
      case 603: return `${who} declined.`;
      case 404: case 484: return `No one is at ${call.peer}.`;
      case 480: case 408: return `${who} is not available.`;
      case 487: return 'Call cancelled.';
      default: return status >= 300 ? `The call could not be connected (${reason}).` : 'Call ended.';
    }
  }
  return `${who} hung up.`;
}

// ==== tones ====================================================================================

let audioCtx = null;
let toneTimer = null;

/** Phones allow sound only after a tap: the first one anywhere unlocks it. */
function unlockAudio() {
  try {
    audioCtx ||= new AudioContext();
    if (audioCtx.state === 'suspended') audioCtx.resume();
  } catch { /* no Web Audio */ }
}
document.addEventListener('pointerdown', unlockAudio, { passive: true });

function tonePattern(freqs, onMs, everyMs) {
  stopTone();
  const play = () => {
    try {
      unlockAudio();
      const g = audioCtx.createGain();
      const now = audioCtx.currentTime;
      g.gain.setValueAtTime(0, now);
      g.gain.linearRampToValueAtTime(0.08, now + 0.02);
      g.gain.setValueAtTime(0.08, now + onMs / 1000 - 0.03);
      g.gain.linearRampToValueAtTime(0, now + onMs / 1000);
      g.connect(audioCtx.destination);
      for (const f of freqs) {
        const o = audioCtx.createOscillator();
        o.frequency.value = f;
        o.connect(g);
        o.start(now);
        o.stop(now + onMs / 1000);
      }
    } catch { /* no audio output: the screen still says it */ }
  };
  play();
  toneTimer = setInterval(play, everyMs);
}

function stopTone() {
  if (toneTimer) { clearInterval(toneTimer); toneTimer = null; }
}

/** A short vibration pattern while ringing, where the phone has one (Android; iOS has none). */
function buzz(on) {
  try { navigator.vibrate?.(on ? [400, 200, 400, 1000, 400, 200, 400] : 0); } catch { /* none */ }
}

// ==== the far end's sound ======================================================================

/**
 * Start the element that plays the far end's sound. Called first during the tap that places or
 * answers a call: iOS lets a page start sound only from a tap, and an element started then may play
 * whatever it is given later. If the phone still refuses, a button asks for the tap.
 */
function playRemote() {
  const audio = $('remote-audio');
  audio.muted = false;
  // Nothing to play yet at the tap: an empty stream gives play() something to start on.
  if (!audio.srcObject) audio.srcObject = new MediaStream();
  const p = audio.play();
  if (p && p.catch) {
    p.then(() => { $('btn-sound').hidden = true; }).catch((e) => {
      log('sound blocked:', e.name, e.message);
      if (call && audio.srcObject) $('btn-sound').hidden = false;
    });
  }
}

$('trace').hidden = !traceOn;
checkBuild();
$('media-state').addEventListener('click', () => showTrace(!traceOn));

$('btn-sound').addEventListener('click', () => {
  unlockAudio();
  playRemote();
});

/// Every 2 s while a call is up: is sound arriving, and is ours leaving? Said in words on the call
/// screen, because "I can't hear them" has two causes and this tells them apart. Bytes arriving
/// do not mean sound arriving: a media server's mix with no one in it still sends a packet every
/// 20 ms, three bytes of Opus silence each. So the words come from the sound's energy
/// (totalAudioEnergy), and bytes only where a browser does not report energy.
let mediaTimer = null;
let lastIn = 0;
let lastOut = 0;
let lastEnergyIn = null;
let lastEnergyOut = null;
/// Energy over 2 s below this is silence: a quiet room on a real microphone is about 10x above it.
const QUIET = 1e-5;

function watchMedia(on) {
  clearInterval(mediaTimer);
  mediaTimer = null;
  $('media-state').textContent = '';
  if (!on) return;
  lastIn = 0;
  lastOut = 0;
  lastEnergyIn = null;
  lastEnergyOut = null;
  mediaTimer = setInterval(async () => {
    const pc = call?.anchored ? features?.peerConnection() : phone?.pc;
    if (!pc || !call) return;
    let bytesIn = 0;
    let bytesOut = 0;
    let level = null;
    let energyIn = null;
    let energyOut = null;
    let video = '';
    let path = '';
    let pair = null;
    const candidates = new Map();
    try {
      (await pc.getStats()).forEach((s) => {
        if (s.type === 'candidate-pair' && s.nominated && s.state === 'succeeded') pair = s;
        if (s.type === 'local-candidate') candidates.set(s.id, s.candidateType);
        if (s.type === 'inbound-rtp' && s.kind === 'video' && s.frameWidth) {
          video = `${s.frameWidth}x${s.frameHeight}@${Math.round(s.framesPerSecond || 0)}`;
        }
        if (s.type === 'media-source' && s.kind === 'audio' && typeof s.totalAudioEnergy === 'number') {
          energyOut = (energyOut || 0) + s.totalAudioEnergy;
        }
        if (s.kind !== 'audio') return;
        if (s.type === 'inbound-rtp') {
          bytesIn += s.bytesReceived || 0;
          if (typeof s.audioLevel === 'number') level = s.audioLevel;
          if (typeof s.totalAudioEnergy === 'number') energyIn = (energyIn || 0) + s.totalAudioEnergy;
        }
        if (s.type === 'outbound-rtp') bytesOut += s.bytesSent || 0;
      });
    } catch { return; }
    if (pair) path = candidates.get(pair.localCandidateId) || '';
    const hearing = bytesIn > lastIn;
    const sending = bytesOut > lastOut;
    const kbpsIn = Math.round(((bytesIn - lastIn) * 8) / 2000);
    const kbpsOut = Math.round(((bytesOut - lastOut) * 8) / 2000);
    // null: this browser reports no energy, so bytes are all there is to go on
    const voiceIn = energyIn === null || lastEnergyIn === null ? null : energyIn - lastEnergyIn > QUIET;
    const voiceOut = energyOut === null || lastEnergyOut === null ? null : energyOut - lastEnergyOut > QUIET;
    lastIn = bytesIn;
    lastOut = bytesOut;
    lastEnergyIn = energyIn;
    lastEnergyOut = energyOut;
    const ice = pc.iceConnectionState;
    const audio = $('remote-audio');
    const playing = !audio.paused && !audio.muted;
    const heard = !hearing ? 'none' : voiceIn === false ? 'silence' : voiceIn ? 'sound' : 'arriving';
    const said = !sending ? 'none' : voiceOut === false ? 'silent mic' : 'sending';
    // On a healthy call the line stays empty; it speaks up when sound fails either way, or always
    // while the trace is on.
    const healthy = heard === 'sound' || heard === 'silence' || heard === 'arriving';
    const fine = healthy && playing && said === 'sending' && (ice === 'connected' || ice === 'completed');
    $('media-state').textContent = fine && !traceOn ? ''
      : `Sound in: ${heard}${hearing && !playing ? ' (not playing)' : ''} · out: ${said} · link: ${ice}`;
    log(`media in ${heard} ${kbpsIn}k lvl ${level === null ? '-' : level.toFixed(2)}${playing ? '' : ' NOT PLAYING'}`
      + ` · out ${said} ${kbpsOut}k · video ${video || 'none'} · ${ice} ${path}`);
    if (hearing && !playing) $('btn-sound').hidden = false;
  }, 2000);
}

// ==== camera ===================================================================================

/** The camera, facing `facing`, or null when there is none or the person said no. */
async function openCamera() {
  try {
    return await navigator.mediaDevices.getUserMedia({
      video: { facingMode: facing, width: { ideal: 1280 }, height: { ideal: 720 } }, audio: false,
    });
  } catch (e) {
    log('no camera:', e.message);
    return null;
  }
}

function stopCamera() {
  if (camera) for (const t of camera.getTracks()) t.stop();
  camera = null;
  $('self').srcObject = null;
  $('incoming-self').srcObject = null;
}

/** Hand our camera to the call: the library sends whatever is in cameraStream. */
async function sendCamera() {
  if (!call || !camera) return;
  phone.cameraStream = camera;
  const sending = await phone.setCamera(true).catch(() => false);
  log('camera', sending ? 'sending' : 'not sent (the far end takes no video)');
}

// ==== screen lock ==============================================================================

let wakeLock = null;

async function keepAwake(on) {
  try {
    if (on && !wakeLock && 'wakeLock' in navigator) {
      wakeLock = await navigator.wakeLock.request('screen');
      wakeLock.addEventListener('release', () => { wakeLock = null; });
    } else if (!on && wakeLock) {
      await wakeLock.release();
      wakeLock = null;
    }
  } catch { /* not allowed now: the screen may dim */ }
}

// ==== placing a call ===========================================================================

async function placeCall(to) {
  if (call || ringing || !lineReady) return;
  notice('');
  unlockAudio();
  const video = to.includes('@');
  playRemote();                            // inside the tap: lets iOS play the far end later
  call = { role: 'caller', peer: to, video, startedAt: 0 };
  remember(to);
  showCall(`Calling ${nameOf(to)}…`);
  // A link can ask for the camera off at the start; the Camera button turns it on.
  const cameraOff = video && linkCall?.choices.cam === 'off' && to === linkCall.callee;
  if (cameraOff) setPressed($('btn-camera'), true, 'Camera off', 'Camera on');
  if (video && !cameraOff) {
    camera = await openCamera();
    if (camera) $('self').srcObject = camera;
  }
  paintSelf();
  try {
    // `;person` says this call is for someone's registered devices, not an application: FSMAR's
    // webrtc state sends it to the registrar, which rings every browser that person has open.
    await phone.call(video ? `sip:${to};person` : to);
  } catch (e) {
    endCall(`Could not start the call: ${e.message}`, 'failed');
    return;
  }
  if (!call) return;
  await sendCamera();
  tonePattern([440, 480], 2000, 6000);       // ringback
  call.noAnswer = setTimeout(() => {
    if (call && !call.startedAt) {
      phone.hangup();
      endCall(`${nameOf(to)} did not answer.`, 'not answered');
    }
  }, RING_SECONDS * 1000);
}

// ==== an incoming call =========================================================================

async function incoming(from) {
  const tapped = autoAnswer && Date.now() < autoAnswer.until && bare(from) === bare(autoAnswer.from);
  // Only a page on screen answers a link's call by itself. Every page this account has open rings,
  // and each one answering put the person into the room once per page.
  if (!call && (tapped || (document.visibilityState === 'visible' && await fromMyLink(from)))) {
    if (tapped) autoAnswer = null;
    ringing = { from: bare(from) };
    remember(ringing.from);
    log(tapped ? 'answering the call the notification was tapped for' : "answering a call from one of this account's links", ringing.from);
    $('btn-answer').click();
    return;
  }
  if (call) {
    // The library has one call at a time, and it has already set this one up in place of the call
    // in progress, whose media is gone. Refusing a second call belongs in the library (not done yet).
    log('incoming while busy, ignored', from);
    return;
  }
  ringing = { from: bare(from) };
  remember(ringing.from);
  $('incoming-name').textContent = nameOf(ringing.from);
  $('incoming-address').textContent = ringing.from;
  show('incoming');
  tonePattern([440, 480], 1000, 3000);
  buzz(true);
  keepAwake(true);
  camera = await openCamera();
  if (ringing && camera) $('incoming-self').srcObject = camera;
  else if (!ringing) stopCamera();
}

function clearRinging() {
  ringing = null;
  stopTone();
  buzz(false);
}

function missed(text) {
  const from = ringing?.from;
  clearRinging();
  stopCamera();
  keepAwake(false);
  if (from) addRecent(from, 'in', 'missed');
  if (document.visibilityState === 'hidden') badge(true);
  showHome();
  notice(text);
  renderLists();
}

$('btn-decline').addEventListener('click', () => {
  if (!ringing) return;
  const { from, room } = ringing;
  clearRinging();
  if (room) phone.ring(from, room, 'decline');
  else phone.hangup();
  stopCamera();
  keepAwake(false);
  addRecent(from, 'in', 'declined');
  showHome();
  renderLists();
});

$('btn-answer').addEventListener('click', async () => {
  if (!ringing) return;
  unlockAudio();
  playRemote();                            // inside the tap: lets iOS play the far end later
  const { from, room } = ringing;
  clearRinging();
  call = { role: 'callee', peer: from, video: from.includes('@'), startedAt: 0 };
  showCall('Connecting…');
  // The ringing screen's view lets the camera go: Safari on a phone draws one camera into two
  // video elements badly, and the call's self view came out small inside its frame until a flip
  // gave it a camera of its own.
  $('incoming-self').srcObject = null;
  if (!camera) camera = await openCamera();
  if (camera) $('self').srcObject = camera;
  paintSelf();
  if (room) {
    // Asked into a room: the call is the room from the start.
    phone.ring(from, room, 'answered');
    try {
      await features.joinRoom(room);
    } catch (e) {
      endCall(`Could not answer: ${e.message}`, 'failed');
    }
    return;
  }
  try {
    await phone.answer();
  } catch (e) {
    endCall(`Could not answer: ${e.message}`, 'failed');
    return;
  }
  await sendCamera();
  // The callee's call is up once its answer is sent; the caller hears about it as call.established.
  connected();
});

// ==== the call =================================================================================

function showCall(state) {
  const name = nameOf(call.peer);
  $('call-name').textContent = name;
  $('remote-name').textContent = name;
  $('remote-avatar').textContent = initial(name);
  $('remote-state').textContent = state;
  $('remote-empty').hidden = false;
  $('call-timer').textContent = '';
  $('net').hidden = true;
  $('keypad').hidden = true;
  $('keys-typed').textContent = '';
  $('btn-sound').hidden = true;
  setPressed($('btn-mute'), false, 'Mute', 'Unmute');
  setPressed($('btn-camera'), false, 'Camera off', 'Camera on');
  setPressed($('btn-keypad'), false, 'Keypad', 'Keypad');
  $('btn-keypad').hidden = call.video;                // keys are for phone menus
  features?.callShown(call);
  $('btn-flip').hidden = !call.video;
  $('btn-camera').hidden = !call.video;
  $('self').classList.toggle('back', facing === 'environment');
  show('call');
  keepAwake(true);
}

function paintSelf() {
  const on = !!camera && call?.video && $('btn-camera').getAttribute('aria-pressed') !== 'true';
  $('self').hidden = !on;
  $('self-off').hidden = !(call?.video && !on);
}

function connected() {
  if (!call || call.startedAt) return;
  call.startedAt = Date.now();
  if (call.noAnswer) clearTimeout(call.noAnswer);
  stopTone();
  $('remote-state').textContent = 'Connected';
  watchMedia(true);
  checkBuild();
  features?.callConnected(call);
  // A call a link set up: the page that opened the link turns its choices on, and the phone that
  // sent it turns on its own captions, in its own language.
  if (call.role === 'caller' && linkCall?.callee === call.peer && Object.keys(linkCall.choices).length) {
    features?.applyLinkChoices?.(linkCall.choices);
    // Signed in, the link was for one call; a link's guest keeps it for Call again.
    if (!link) linkCall = null;
  } else if (call.role !== 'caller') {
    const sent = sentChoices(call.peer);
    if (sent?.cc) features?.followLinkChoices?.({ cc: (navigator.language || 'en').slice(0, 2).toLowerCase() });
  }
  const pad = (n) => String(n).padStart(2, '0');
  call.clock = setInterval(() => {
    const s = Math.floor((Date.now() - call.startedAt) / 1000);
    $('call-timer').textContent = `${Math.floor(s / 60)}:${pad(s % 60)}`;
  }, 500);
  paintRemote();
}

function paintRemote() {
  const s = $('remote').srcObject;
  const live = s instanceof MediaStream && s.getVideoTracks().some((t) => t.readyState === 'live' && !t.muted);
  $('remote-empty').hidden = live && !!call?.startedAt;
  if (call?.startedAt && !live) $('remote-state').textContent = call.video ? 'Camera off' : 'Connected';
}

/** `outcome` is what the recent-calls list says: answered, not answered, cancelled, failed. */
function endCall(text, outcome) {
  const ending = call;
  call = null;
  stopTone();
  if (ending) {
    if (ending.noAnswer) clearTimeout(ending.noAnswer);
    if (ending.clock) clearInterval(ending.clock);
    if (phone.callId) phone.hangup();
    features?.callEnded(ending);
    addRecent(ending.peer, ending.role === 'caller' ? 'out' : 'in', outcome || (ending.startedAt ? 'answered' : 'not answered'));
  }
  watchMedia(false);
  $('btn-sound').hidden = true;
  stopCamera();
  phone.cameraStream = null;
  nextVideo = null;
  $('remote').srcObject = null;
  $('remote-audio').srcObject = null;
  keepAwake(false);
  log('ended:', text);
  showHome(text);
  notice(text);
  renderLists();
}

function setPressed(button, on, offLabel, onLabel) {
  button.setAttribute('aria-pressed', String(on));
  button.querySelector('b').textContent = on ? onLabel : offLabel;
}

$('btn-hangup').addEventListener('click', () => {
  if (!call) return;
  phone.hangup();
  endCall(call.startedAt ? 'Call ended.' : 'Call cancelled.', call.startedAt ? 'answered' : 'cancelled');
});

$('btn-mute').addEventListener('click', () => {
  if (!call) return;
  const on = $('btn-mute').getAttribute('aria-pressed') !== 'true';
  phone.setMuted(on);
  features?.setMuted(on);
  setPressed($('btn-mute'), on, 'Mute', 'Unmute');
});

$('btn-camera').addEventListener('click', async () => {
  if (!call) return;
  const off = $('btn-camera').getAttribute('aria-pressed') !== 'true';
  setPressed($('btn-camera'), off, 'Camera off', 'Camera on');
  if (off) {
    const old = camera;
    await phone.setCamera(false);        // stops the camera, so its light goes out
    // On the media server the direct call no longer holds the camera, so stop it here.
    if (old) for (const t of old.getTracks()) t.stop();
    camera = null;
  } else {
    camera = await openCamera();
    $('self').srcObject = camera;
    await sendCamera();
  }
  features?.setCamera(camera);
  paintSelf();
});

/** Front to back camera and back. A phone has one camera open at a time, so the old one stops first. */
$('btn-flip').addEventListener('click', async () => {
  if (!call || !camera) return;
  facing = facing === 'user' ? 'environment' : 'user';
  for (const t of camera.getTracks()) t.stop();
  camera = await openCamera();
  if (!camera) { facing = facing === 'user' ? 'environment' : 'user'; camera = await openCamera(); }
  $('self').srcObject = camera;
  $('self').classList.toggle('back', facing === 'environment');
  await sendCamera();
  features?.setCamera(camera);
  paintSelf();
  log('flip: now', facing);
});

$('btn-keypad').addEventListener('click', () => {
  const on = $('keypad').hidden;
  $('keypad').hidden = !on;
  setPressed($('btn-keypad'), on, 'Keypad', 'Keypad');
});

for (const key of document.querySelectorAll('#keypad [data-key]')) {
  key.addEventListener('click', () => {
    phone.dtmf(key.dataset.key);
    $('keys-typed').textContent = ($('keys-typed').textContent + key.dataset.key).slice(-16);
  });
}

// ==== call alerts (Web Push) ===================================================================

function b64ToBytes(s) {
  const pad = '='.repeat((4 - (s.length % 4)) % 4);
  const raw = atob((s + pad).replace(/-/g, '+').replace(/_/g, '/'));
  return Uint8Array.from(raw, (c) => c.charCodeAt(0));
}

const standalone = () => window.matchMedia('(display-mode: standalone)').matches || navigator.standalone === true;

/// The page's push subscription, made if permission is already given; null when there is none.
async function pushSubscription(ask) {
  if (!('serviceWorker' in navigator) || !('PushManager' in window) || !session?.vapidPublicKey) return null;
  if (ask) {
    const answer = await Notification.requestPermission();
    if (answer !== 'granted') return null;
  } else if (Notification.permission !== 'granted') {
    return null;
  }
  const reg = await navigator.serviceWorker.ready;
  let sub = await reg.pushManager.getSubscription();
  if (!sub) {
    sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: b64ToBytes(session.vapidPublicKey) });
  }
  return sub.toJSON();
}

/// Offer call alerts where the phone can take them and they are not on yet.
function showAlerts() {
  const can = 'PushManager' in window && 'Notification' in window && !!session?.vapidPublicKey;
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent);
  if (ios && !standalone()) {
    // Alerts on an iPhone need the home-screen app: the install card says how, and why.
    $('alerts').hidden = true;
    return;
  }
  $('btn-alerts').hidden = false;
  $('alerts').hidden = !can || Notification.permission === 'granted' || Notification.permission === 'denied';
}

$('btn-alerts').addEventListener('click', async () => {
  try {
    const sub = await pushSubscription(true);
    if (!sub) { notice('Call alerts stay off: the phone did not allow notifications.'); showAlerts(); return; }
    phone.push = sub;
    // Register again, now with the subscription: close the socket, wait until it has closed (so its
    // close is not taken for the new one's), then connect.
    await new Promise((resolve) => {
      const ws = phone.ws;
      if (!ws || ws.readyState === WebSocket.CLOSED) { resolve(); return; }
      ws.addEventListener('close', () => resolve(), { once: true });
      settingUp = true;
      phone.disconnect();
    });
    settingUp = false;
    backoff = 1000;
    await register();
    notice('Call alerts are on: a call will ring this phone while the app is closed.');
  } catch (e) {
    notice(`Could not turn on call alerts: ${e.message}`);
  }
  showAlerts();
});

// The notification was tapped while the app was already open.
navigator.serviceWorker?.addEventListener('message', (e) => {
  if (e.data?.answer) autoAnswer = { from: e.data.answer, until: Date.now() + 45000 };
});

// ==== the phone sleeping and waking ============================================================

/**
 * With call alerts on, a page in the background puts its line down. A phone suspends a backgrounded
 * app without closing its socket, so the registrar would keep calling a page that cannot ring;
 * with the line down, the registrar finds only the push binding and wakes the phone instead. Not
 * during a call, which carries on in the background as it can.
 */
function sleepLine() {
  if (!phone || !phone.push || call || ringing || asleep) return;
  asleep = true;
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  lineReady = false;
  log('line down: in the background, calls will come as alerts');
  phone.disconnect();
}

document.addEventListener('visibilitychange', () => {
  if (!session) return;
  if (document.visibilityState === 'hidden') { sleepLine(); return; }
  // Back in front: register again at once, not after the backoff. A line that looks up may have
  // died while the phone slept without the page hearing of it: check it, and a dead one closes,
  // which reconnects.
  asleep = false;
  badge(false);
  if (!lineReady && !settingUp) { backoff = 1000; register(); }
  else if (lineReady) phone?.checkLine(4000);
  if (call) keepAwake(true);
});

// Chrome warns a page just before it freezes it (a tab in the background, mostly on Android). A
// frozen page keeps its sockets open but answers nothing: the room's re-offers go unanswered and
// the person stays on everyone's screen. A call in a room ends here, since the room's connection
// cannot be taken back afterwards; the others wait a minute for the person to come back. A direct
// call keeps going on the server: the line closes, the gateway holds the call 30 s, and the page
// takes it back if it thaws in time. Safari has no such event.
document.addEventListener('freeze', () => {
  if (call?.anchored || call?.room) {
    log('page freezing: leaving the room');
    endCall('This page was put to sleep in the background, so it left the call.', 'answered');
  }
  log('page freezing: line down');
  phone?.dropLine();
});

// Leaving the page hangs up, rather than leaving the other person looking at a frozen picture; and
// puts the line down, since the page may be kept frozen rather than closed.
window.addEventListener('pagehide', () => {
  if (call || ringing) phone?.hangup();
  sleepLine();
});
// A page kept for the back button comes back with its line down.
window.addEventListener('pageshow', (e) => {
  if (e.persisted && session) { asleep = false; backoff = 1000; register(); }
});

// ==== media server features ====================================================================

/**
 * What the features module may see and do. The module owns the room: joining it, the far end's
 * picture and sound once it is there, and leaving it when the call ends. The page keeps the call
 * screen, the camera and the direct call.
 */
const host = {
  $, log, notice, nameOf, bare, mintToken, playRemote,
  get session() { return session; },
  get myAor() { return myAor; },
  get myName() { return myName; },
  get call() { return call; },
  get phone() { return phone; },
  get camera() { return camera; },
  /** Someone who came in on a call link: the token reaches the sender and nobody else. */
  get linkGuest() { return !!link; },
  /** Whether the person pressed Mute: hold must not undo it. */
  get muted() { return $('btn-mute').getAttribute('aria-pressed') === 'true'; },
  /** Our microphone, from the direct call, so the room hears the same one (a phone has one). */
  get microphone() { return phone?.localStream?.getAudioTracks()[0] || null; },

  /** The far end's picture and sound now come from the room. */
  showRemote(stream) {
    $('remote').srcObject = stream;
    $('remote-audio').srcObject = stream;
    playRemote();
    for (const t of stream.getTracks()) {
      t.addEventListener('unmute', paintRemote);
      t.addEventListener('mute', paintRemote);
      t.addEventListener('ended', paintRemote);
    }
    paintRemote();
  },

  /**
   * The one picture on screen, from the room: whoever is talking. A stream of its own, so the
   * room's sound, playing in remote-audio, is never touched when the picture changes. `rebind`
   * binds the same track again: iOS Safari can stop drawing a remote picture after the connection
   * is renegotiated, while it keeps decoding it.
   */
  showVideo(track, rebind) {
    const v = $('remote');
    if (!track) { v.srcObject = null; paintRemote(); return; }
    if (!rebind && v.srcObject instanceof MediaStream && v.srcObject.getVideoTracks()[0] === track) return;
    nextVideo = track;
    const swap = () => {
      if (nextVideo !== track) return;
      nextVideo = null;
      v.srcObject = new MediaStream([track]);
      v.play().catch(() => {}); // autoplay alone does not always restart a reused element on iOS
      track.addEventListener('unmute', paintRemote);
      // A moment without frames (a layer change, a lost packet) is not a camera turned off.
      track.addEventListener('mute', () => setTimeout(paintRemote, 1000));
      track.addEventListener('ended', paintRemote);
      paintRemote();
    };
    // The picture on screen stays until the next one has frames, so a new speaker never flashes
    // "Camera off" while their full-size picture starts.
    if (track.muted && v.srcObject) {
      track.addEventListener('unmute', swap, { once: true });
      setTimeout(swap, 1500);
    } else {
      swap();
    }
  },

  /** In a conference, the name on the call screen is whoever is on screen. */
  showSpeaker(name) {
    $('call-name').textContent = name;
    $('remote-name').textContent = name;
    $('remote-avatar').textContent = initial(name);
  },

  /**
   * The call is moving into room `id`. The room gets the same microphone and camera, so the direct
   * call lets go of them now: whichever page puts the direct call down first, the other's library
   * would otherwise stop the tracks the room is using. The direct call keeps sending them meanwhile.
   */
  anchoring(id) {
    if (!call) return;
    call.room = id;
    phone.localStream = null;
    phone.cameraStream = null;
  },

  /**
   * The call now runs through the room: put the direct call down without ending the call on
   * screen. The other browser does the same; whichever BYE comes first, neither page ends the call.
   */
  anchored() {
    if (!call) return;
    call.anchored = true;
    if (phone.callId) phone.hangup();
  },

  /** The move failed: the call is still the direct one, if that is still up. */
  notAnchored() {
    if (!call) return;
    call.room = null;
    if (call.directGone) endCall('Call ended.', 'answered');
  },

  /** A room call came up (we were asked into a room, or the call started in one). */
  connected() { connected(); },

  /** The call is over, from the room's side: the other person left, or the room failed. */
  endCall(text) { if (call) endCall(text, call.startedAt ? 'answered' : 'not answered'); },

  /**
   * Someone rang us into a room: ring like a call, and Answer joins the room. A ring from one of
   * this account's links is its conference: this phone joins by itself, and the next person on the
   * link rings into the room this phone is already in.
   */
  async ringFromRoom(from, room) {
    if (call?.room === room || ringing?.room === room) return;
    if (call || ringing) { phone.ring(from, room, 'decline'); return; }
    const mine = await fromMyLink(from);
    if (call?.room === room || ringing?.room === room) return;
    if (call || ringing) { phone.ring(from, room, 'decline'); return; }
    ringing = { from: bare(from), room };
    remember(ringing.from);
    if (mine && document.visibilityState === 'visible') {   // a page in the background rings instead
      log("joining the conference one of this account's links opened", room);
      $('btn-answer').click();
      return;
    }
    $('incoming-name').textContent = nameOf(ringing.from);
    $('incoming-address').textContent = ringing.from;
    show('incoming');
    tonePattern([440, 480], 1000, 3000);
    buzz(true);
    keepAwake(true);
    openCamera().then((c) => {
      camera = c;
      if (ringing && camera) $('incoming-self').srcObject = camera;
      else if (!ringing) stopCamera();
    });
  },

  /** The ring into a room was withdrawn before it was answered. */
  ringGone(from, room, text) {
    if (ringing && ringing.room === room) missed(text || `Missed call from ${nameOf(from)}.`);
  },
};

/** The deployment's media server features, if it overlaid a module; the page works without one. */
async function loadFeatures() {
  try {
    const mod = await import('./features.js?v=11');
    features = mod.install(host);
    log('media server features:', features.names?.join(', ') || 'on');
    if (linkCall && !call) showOpenerChoices();
  } catch (e) {
    features = null;
    log('no media server features here', e.message);
  }
}

// ==== call links ===============================================================================

function myLinks() {
  try {
    const all = JSON.parse(localStorage.getItem(LINKS_KEY) || '[]');
    return Array.isArray(all) ? all.filter((l) => l.expires > Date.now()) : [];
  } catch { return []; }
}

/**
 * Whether a call comes from one of this account's links, still in date: those answer themselves.
 * This browser remembers the links it sent; a link sent from the account's other phone is the
 * server's to know, and a slow answer (two seconds) lets the call ring instead.
 */
async function fromMyLink(from) {
  const a = bare(from);
  const linked = LINK_CALLER.exec(a);
  if (!linked) return false;
  // The digits, not the whole address: the name in front is the one the link carried.
  if (myLinks().some((l) => LINK_CALLER.exec(l.caller)?.[2] === linked[2])) return true;
  if (!accountMode) return false;
  try {
    const r = await fetch(`${PHONE_API}/account/link/${encodeURIComponent(a)}`,
      { headers: { Accept: 'application/json' }, cache: 'no-store', signal: AbortSignal.timeout(2000) });
    return r.ok && (await r.json()).mine === true;
  } catch (e) {
    log('call link lookup', e.message);
    return false;
  }
}

/**
 * Make the next link before it is wanted. A phone opens its share sheet only inside a tap, and a
 * round trip to the server in between can use the tap up; so the tap finds one waiting.
 */
async function makeLink() {
  if (!accountMode || readyLink) return;
  try {
    readyLink = await accountPost('link', {});
  } catch (e) {
    log('no call link', e.message);
  }
}

/*
 * Send a link opens the link's setup: their name, their camera, and whatever the media server
 * offers (features.js: Record, Captions, Alice). The choices ride in the link beside the name
 * (`&cam=off&rec=1&cc=es&alice=1`): the page that opens it starts the call that way. This phone keeps
 * them with the link too, to turn on its own captions when the call comes.
 */
$('btn-link').addEventListener('click', async () => {
  // The link's card shows the sender's face, so an account without one takes it first.
  if (accountMode && !session.account?.photo) {
    const saved = await takePhoto();
    show('home');
    if (!saved) return;
  }
  if (!readyLink) makeLink();
  $('link-choices').replaceChildren(...(features?.linkChoices?.('sender') || []).map((c) => choiceField(c)));
  $('link-cam').value = '';
  $('btn-link').hidden = true;
  $('link-setup').hidden = false;
  $('link-name').focus();
});

$('btn-link-cancel').addEventListener('click', closeLinkSetup);

function closeLinkSetup() {
  $('link-setup').hidden = true;
  $('btn-link').hidden = false;
  $('link-name').value = '';
}

/** One media server choice, set to `value`: a check box, or a list where it has options (a spin wheel on a phone). */
function choiceField({ key, label, options }, value = '') {
  const row = document.createElement('label');
  row.className = 'link-choice';
  row.append(label);
  let input;
  if (options) {
    input = document.createElement('select');
    for (const [v, text] of options) input.append(new Option(text, v));
    input.value = value;
  } else {
    input = document.createElement('input');
    input.type = 'checkbox';
    input.value = '1';
    input.checked = !!value;
  }
  input.dataset.choice = key;
  row.append(input);
  return row;
}

/** The choices on a form, only those made: `{ cam: 'off', rec: '1', cc: 'es' }`. */
function choicesIn(cam, list) {
  const made = {};
  if ($(cam).value) made.cam = $(cam).value;
  for (const el of $(list).querySelectorAll('[data-choice]')) {
    const v = el.type === 'checkbox' ? (el.checked ? '1' : '') : el.value;
    if (v) made[el.dataset.choice] = v;
  }
  return made;
}

$('link-setup').addEventListener('submit', async (e) => {
  e.preventDefault();
  // Inside the tap: lets the page play the caller's sound when the link's call answers itself.
  unlockAudio();
  playRemote();
  if (!readyLink) await makeLink();
  const made = readyLink;
  if (!made) { notice('Could not make a link. Try again.'); return; }
  readyLink = null;
  const name = $('link-name').value.trim();
  const choices = choicesIn('link-cam', 'link-choices');
  try {
    localStorage.setItem(LINKS_KEY, JSON.stringify([...myLinks(), { caller: made.caller, expires: made.expires, choices }]));
  } catch { /* a private window keeps nothing: the call then rings instead */ }
  // The name rides in the link and becomes the caller's address, so every screen shows it; the
  // choices ride beside it.
  const extra = new URLSearchParams(name ? { name, ...choices } : choices).toString();
  const url = extra ? `${made.url}${made.url.includes('?') ? '&' : '?'}${extra}` : made.url;
  let sent = false;
  if (navigator.share) {
    try {
      // The URL alone: its page (the phone app's LinkPage) gives Messages the card's title and
      // picture, "Conference with <you>" and the choices, so no words need to go with it.
      await navigator.share({ url });
      sent = true;
    } catch (e) {
      if (e.name === 'AbortError') { notice('Not sent. The link still works if you send it later.'); makeLink(); return; }
      log('share', e.message);
    }
  }
  if (!sent) {
    try {
      await navigator.clipboard.writeText(url);
      notice('The link is copied: paste it into a text.');
    } catch {
      notice(url);
    }
  } else {
    notice('Sent. When they tap it, this phone answers by itself.');
  }
  closeLinkSetup();
  makeLink();
});

/** The choices one of this phone's links was sent with, for a call from it; null when none. */
function sentChoices(from) {
  const linked = LINK_CALLER.exec(bare(from));
  if (!linked) return null;
  return myLinks().find((l) => LINK_CALLER.exec(l.caller)?.[2] === linked[2])?.choices || null;
}

/**
 * The link's choices on the screen of the person who opened it, to keep or change before tapping
 * Call. Drawn again once features.js is in, which brings the media server's choices.
 */
function showOpenerChoices() {
  if (!linkCall) return;
  $('opener-cam').value = linkCall.choices.cam || '';
  $('opener-choices').replaceChildren(...(features?.linkChoices?.('opener') || [])
    .map((c) => choiceField(c, linkCall.choices[c.key] || '')));
  $('link-opener').hidden = false;
}

/**
 * The tap on Join: the choices as the person left them, and a link's guest's name as they typed it.
 * The name is what the room shows the others; the address stays the one the link gave.
 */
function takeOpenerChoices() {
  if (linkCall && !$('link-opener').hidden) linkCall.choices = choicesIn('opener-cam', 'opener-choices');
  const typed = $('opener-name').value.trim();
  if (link && typed) myName = typed;
}

/** The choices the link this page opened carries. */
function openedChoices() {
  const made = {};
  for (const key of ['cam', 'rec', 'cc', 'alice']) if (params.get(key)) made[key] = params.get(key);
  return made;
}

/** After a call, a link's guest goes back to the one button; everyone else to home. */
function showHome(text) {
  if (!link) { show('home'); return; }
  showAuth('link-form', '');
  $('link-text').textContent = text ? `${text} ${link.calleeName} is a tap away.` : `${link.calleeName} sent you this link.`;
  $('btn-join').textContent = `Join ${link.calleeName} again`;
}

/**
 * A call link opened by someone signed in: one button that calls the link's sender from this
 * account, as a call from it, which rings. The link is asked only whom it calls. Back home after.
 */
async function linkSignedIn(token) {
  const choices = openedChoices();
  history.replaceState(null, '', location.pathname);
  let grant;
  try {
    grant = await linkToken(token);
  } catch (e) {
    notice(e.status === 404 ? 'That link has expired.' : `The link did not open: ${e.message}`);
    return;
  }
  if (bare(grant.callee) === bare(myAor)) { notice('That link is one of yours.'); return; }
  linkCall = { callee: grant.callee, choices, room: grant.room };
  $('opener-name-row').hidden = true;     // signed in: the account's name
  showOpenerChoices();
  contacts = [...contacts.filter((c) => c.address !== grant.callee), { name: grant.calleeName, address: grant.callee }];
  saveLists();
  renderLists();
  showAuth('link-form', '');
  $('link-text').textContent = `${grant.calleeName} sent you this link.`;
  $('link-note').hidden = true;
  $('btn-join').textContent = `Join ${grant.calleeName}`;
  $('btn-join').disabled = false;
  $('link-form').onsubmit = async (e) => {
    e.preventDefault();
    // Inside the tap: iOS lets a page start sound only from one.
    unlockAudio();
    playRemote();
    if (call || ringing) return;
    if (!await lineUp(10000)) { notice('No connection to the phone service yet. Tap again.'); return; }
    takeOpenerChoices();
    startLinkCall();
  };
}

/**
 * The tap on Join. A link is a conference: everyone who opens it meets in the link's room on the
 * media server, and the sender's phones are rung into it and join by themselves. Where there is no
 * media server (no features.js), the link calls the sender directly, as a two-person call.
 */
function startLinkCall() {
  if (linkCall?.room && features?.joinConference) joinLinkRoom();
  else placeCall(linkCall.callee);
}

async function joinLinkRoom() {
  if (call || ringing || !lineReady) return;
  const { callee, room, choices } = linkCall;
  notice('');
  call = { role: 'caller', peer: callee, video: true, startedAt: 0 };
  remember(callee);
  showCall(`Waiting for ${nameOf(callee)}…`);
  if (choices.cam === 'off') setPressed($('btn-camera'), true, 'Camera off', 'Camera on');
  else {
    camera = await openCamera();
    if (camera) $('self').srcObject = camera;
  }
  paintSelf();
  const ending = call;
  phone.ring(callee, room, 'offer');
  try {
    await features.joinConference(room);
  } catch (e) {
    if (call === ending) endCall(`Could not join: ${e.message}`, 'failed');
  }
}

/** Wait for the line, up to `ms`: true once it is up. */
async function lineUp(ms) {
  const until = Date.now() + ms;
  while (!lineReady && Date.now() < until) await new Promise((r) => setTimeout(r, 100));
  return lineReady;
}

/**
 * Opened from a call link: no sign-in, no name. The token comes from the link; the line comes up
 * while the person reads the screen, so the tap only dials.
 */
async function startLink(token, name) {
  link = { token, name };
  showAuth('link-form', '');
  const fail = (text) => {
    $('link-text').textContent = text;
    $('btn-join').hidden = true;
    $('link-note').hidden = true;
  };
  let grant;
  try {
    grant = await linkToken(token);
  } catch (e) {
    fail(e.status === 404 ? 'This link has expired. Ask the person who sent it for a new one.' : `The link did not open: ${e.message}`);
    return;
  }
  link.callee = grant.callee;
  link.calleeName = grant.calleeName;
  linkCall = { callee: grant.callee, choices: openedChoices(), room: grant.room };
  showOpenerChoices();
  myAor = grant.aor;
  myName = nameOf(myAor);
  if (name) $('opener-name').value = name;
  phone = new BladePhone({ url: grant.gateway, aor: myAor, iceServers: grant.stunServer ? [{ urls: grant.stunServer }] : [] });
  wirePhone();
  session = { domain: grant.domain, gateway: grant.gateway, stunServer: grant.stunServer };
  contacts = contacts.filter((c) => c.address !== grant.callee);
  contacts.push({ name: grant.calleeName, address: grant.callee });
  saveLists();
  $('link-text').textContent = `${grant.calleeName} sent you this link.`;
  $('btn-join').textContent = `Join ${grant.calleeName}`;
  $('btn-join').disabled = false;
  $('link-form').onsubmit = async (e) => {
    e.preventDefault();
    // Inside the tap: iOS lets a page start sound only from one.
    unlockAudio();
    playRemote();
    if (call || ringing) return;
    if (!await lineUp(10000)) {
      const err = $('link-form').querySelector('[data-error]');
      err.textContent = 'No connection to the phone service yet. Check the signal and tap again.';
      err.hidden = false;
      return;
    }
    takeOpenerChoices();
    startLinkCall();
  };
  await loadFeatures();
  await register();
}

// ==== start ====================================================================================

/*
 * Opened in a browser rather than from the home screen, the home screen shows how to put the app
 * there. Chrome on Android offers its own install sheet (beforeinstallprompt), so there it is one
 * button. Safari has no such sheet, so the card spells out the taps, with the Share icon drawn as
 * Safari draws it. "Not now" folds the card into one line at the bottom of the screen.
 */
const INSTALL_LATER_KEY = 'videophone.installLater';
const SHARE_ICON = '<svg class="share-icon" viewBox="0 0 20 24" aria-label="Share" role="img">'
  + '<path d="M10 2v13M5.5 6.5 10 2l4.5 4.5M6.5 10H3.5v11.5h13V10h-3" fill="none" stroke="currentColor"'
  + ' stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>';
let installPrompt = null;

window.addEventListener('beforeinstallprompt', (e) => {
  e.preventDefault();
  installPrompt = e;
  installHint();
});

window.addEventListener('appinstalled', () => {
  installPrompt = null;
  $('install-card').hidden = true;
  $('install').hidden = true;
});

function installHint() {
  if (standalone()) return;
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent)
    || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);     // an iPad asks for the Mac site
  let later = false;
  try { later = !!localStorage.getItem(INSTALL_LATER_KEY); } catch { /* a private window keeps nothing */ }
  const steps = ios
    ? [`Tap Share ${SHARE_ICON} in Safari's toolbar. If you do not see it, tap <b>⋯</b> first.`,
      'Scroll down the list and tap <b>Add to Home Screen</b>, then <b>Add</b>.',
      'Open Vorpal Phone from your home screen from now on.'
        + (accountMode ? ' It asks you to sign in once more there.' : '')]
    : ['Open the browser menu <b>⋮</b>.',
      'Tap <b>Install app</b> or <b>Add to Home screen</b>.'];
  $('install-steps').innerHTML = steps.map((s) => `<li>${s}</li>`).join('');
  const oneTap = !!installPrompt && !ios;
  $('install-steps').hidden = oneTap;
  $('btn-install').hidden = !oneTap;
  $('install-card').hidden = later;
  $('install').textContent = ios
    ? 'Keep it on your home screen: tap Share, then Add to Home Screen.'
    : 'Keep it on your home screen: open the browser menu, then Install app or Add to Home screen.';
  $('install').hidden = !later;
}

$('btn-install').addEventListener('click', async () => {
  if (!installPrompt) return;
  installPrompt.prompt();
  const { outcome } = await installPrompt.userChoice;
  log('install', outcome);
  installPrompt = null;
  installHint();
});

$('btn-install-later').addEventListener('click', () => {
  try { localStorage.setItem(INSTALL_LATER_KEY, '1'); } catch { /* a private window keeps nothing */ }
  installHint();
});

// ==== accounts =================================================================================

/** Show one of the account forms, with `problem` in its error line. */
function showAuth(id, problem) {
  show('start');
  for (const f of ['setup-form', 'signin-form', 'register-form', 'photo-form', 'forgot-form', 'reset-form', 'link-form']) $(f).hidden = f !== id;
  const err = $(id).querySelector('[data-error]');
  if (err) { err.textContent = problem || ''; err.hidden = !problem; }
  const first = $(id).querySelector('input');
  if (first && !first.value) first.focus();
}

for (const b of document.querySelectorAll('[data-show]')) {
  b.addEventListener('click', () => showAuth(b.dataset.show, ''));
}

/**
 * Sign in, register, or reset: resolves once this browser is signed in. Each form posts to the
 * phone app, which sets the sign-in cookie.
 */
function signIn(problem) {
  settingUp = true;
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  showAuth('signin-form', problem);
  return new Promise((resolve) => {
    const done = (data) => {
      settingUp = false;
      setAccount(data.account);
      show('home');
      resolve();
      if (phone) { backoff = 1000; register(); }
    };
    const handle = (form, run) => {
      $(form).onsubmit = async (e) => {
        e.preventDefault();
        unlockAudio();
        const button = $(form).querySelector('button[type=submit]');
        button.disabled = true;
        try {
          await run();
        } catch (err) {
          const line = $(form).querySelector('[data-error]');
          line.textContent = err.message;
          line.hidden = false;
        } finally {
          button.disabled = false;
        }
      };
    };
    handle('signin-form', async () => {
      done(await accountPost('login', { email: $('signin-email').value.trim(), password: $('signin-password').value }));
      $('signin-password').value = '';
    });
    handle('register-form', async () => {
      const data = await accountPost('register', {
        email: $('register-email').value.trim(),
        handle: $('register-handle').value.trim().toLowerCase(),
        displayName: $('register-handle').value.trim(),
        password: $('register-password').value,
      });
      $('register-password').value = '';
      done((await takePhoto()) || data);
      if (!data.account.verified && session.mail) notice(`We mailed a link to ${data.account.email}. Open it to confirm the address.`);
    });
    handle('forgot-form', async () => {
      await accountPost('forgot', { email: $('forgot-email').value.trim() });
      showAuth('signin-form', '');
      const line = $('signin-form').querySelector('[data-error]');
      line.textContent = 'If that address has an account, a link is on its way. It works for an hour.';
      line.hidden = false;
    });
  });
}

$('register-handle').addEventListener('input', () => {
  const n = $('register-handle').value.trim().toLowerCase();
  $('register-address').textContent = /^[a-z0-9][a-z0-9._-]{1,31}$/.test(n) ? `People call you at ${n}@${session?.domain || ''}` : '';
});

/**
 * The account's photo, for the card a messaging app shows of each call link: a snapshot from the
 * front camera, or one chosen from the phone's photos, cropped square here and redrawn by the server.
 * Opening the camera also asks for the microphone, so a new account answers its first call without
 * a prompt. Resolves with the server's answer (`{ account }`) once saved, or null on Not now.
 */
function takePhoto() {
  showAuth('photo-form', '');
  const live = $('photo-live');
  const still = $('photo-still');
  const take = $('btn-photo-take');
  let stream = null;
  let shot = null;    // the picture waiting for Use it, as a data: URL
  const problem = (text) => {
    const line = $('photo-form').querySelector('[data-error]');
    line.textContent = text || '';
    line.hidden = !text;
  };
  const showLive = async () => {
    shot = null;
    still.hidden = true;
    live.hidden = false;
    $('btn-photo-retake').hidden = true;
    take.textContent = 'Take it';
    problem('');
    if (!stream) {
      try {
        stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: { facingMode: 'user', width: { ideal: 720 }, height: { ideal: 720 } } });
        for (const t of stream.getAudioTracks()) t.stop();
        live.srcObject = stream;
      } catch (e) {
        log('photo camera', e.message);
        problem('No camera here. Choose one from your photos.');
      }
    }
  };
  // The centred square of `source`, 512 px, as a JPEG.
  const square = (source, w, h) => {
    const side = Math.min(w, h);
    const c = document.createElement('canvas');
    c.width = c.height = 512;
    c.getContext('2d').drawImage(source, (w - side) / 2, (h - side) / 2, side, side, 0, 0, 512, 512);
    return c.toDataURL('image/jpeg', 0.9);
  };
  const hold = (url) => {
    shot = url;
    still.src = url;
    still.hidden = false;
    live.hidden = true;
    $('btn-photo-retake').hidden = false;
    take.textContent = 'Use it';
    problem('');
  };
  showLive();
  return new Promise((resolve) => {
    const finish = (result) => {
      for (const t of stream?.getTracks() || []) t.stop();
      live.srcObject = null;
      $('photo-form').onsubmit = null;
      $('photo-form').hidden = true;
      resolve(result);
    };
    $('btn-photo-retake').onclick = showLive;
    $('btn-photo-skip').onclick = () => finish(null);
    $('btn-photo-choose').onclick = () => $('photo-file').click();
    $('photo-file').onchange = async () => {
      const file = $('photo-file').files[0];
      $('photo-file').value = '';
      if (!file) return;
      try {
        const bitmap = await createImageBitmap(file);
        hold(square(bitmap, bitmap.width, bitmap.height));
      } catch (e) {
        problem('That picture did not open. Try another.');
      }
    };
    $('photo-form').onsubmit = async (e) => {
      e.preventDefault();
      if (!shot) {
        if (!live.videoWidth) return;
        hold(square(live, live.videoWidth, live.videoHeight));
        return;
      }
      take.disabled = true;
      try {
        const data = await accountPost('photo', { photo: shot });
        setAccount(data.account);
        finish(data);
      } catch (err) {
        problem(err.message);
      } finally {
        take.disabled = false;
      }
    };
  });
}

$('btn-photo').addEventListener('click', async () => {
  if (call || ringing) return;
  await takePhoto();
  show('home');
});

/** The signed-in account: the name it is called at, and the Account panel. */
function setAccount(acct) {
  session.account = acct;
  myName = acct.handle;
  myAor = acct.aor;
  $('who').textContent = `${acct.displayName && acct.displayName !== acct.handle ? `${acct.displayName} · ` : ''}${acct.aor}`;
  $('account').hidden = false;
  $('send-link').hidden = false;
  $('btn-change').hidden = true;
  $('account-who').textContent = `Signed in as ${acct.email}.`;
  $('account-unverified').hidden = acct.verified || !session.mail;
  $('account-photo').hidden = !acct.photo;
  if (acct.photo) $('account-photo').src = `${PHONE_API}/account/photo?v=${Date.now()}`;
  $('btn-photo').textContent = acct.photo ? 'Change the photo' : 'Take a photo';
}

async function signOut(everywhere) {
  if (call || ringing) return;
  try { await accountPost('logout', { everywhere: !!everywhere }); } catch { /* signed out anyway */ }
  lineReady = false;
  phone?.disconnect();
  $('account').hidden = true;
  $('send-link').hidden = true;
  readyLink = null;
  session.account = null;
  notice(everywhere ? 'Signed out on every device.' : 'Signed out.');
  await signIn('');
}

$('btn-signout').addEventListener('click', () => signOut(false));
$('btn-signout-all').addEventListener('click', () => signOut(true));
$('btn-resend').addEventListener('click', async () => {
  try {
    const r = await accountPost('resend', {});
    notice(r.verified ? 'The address is confirmed.' : r.sent ? 'Sent. Open the link in the mail.' : 'This server sends no mail yet.');
  } catch (e) { notice(e.message); }
});

/**
 * A link from a mail: ?verify=<token> confirms the address, ?reset=<token> sets a new password.
 * The token leaves the address bar at once, so it is not kept in history or shown on screen.
 */
async function followMailLink() {
  const verify = params.get('verify');
  const reset = params.get('reset');
  if (!verify && !reset) return;
  history.replaceState(null, '', location.pathname);
  if (verify) {
    try {
      await accountPost('verify', { token: verify });
      notice('Thank you: the address is confirmed.');
      if (session.account) session.account.verified = true;
    } catch (e) { notice(e.message); }
    return;
  }
  settingUp = true;
  showAuth('reset-form', '');
  await new Promise((resolve) => {
    $('reset-form').onsubmit = async (e) => {
      e.preventDefault();
      try {
        const data = await accountPost('reset', { token: reset, password: $('reset-password').value });
        $('reset-password').value = '';
        session.account = data.account;
        notice('The password is changed, and every other device is signed out.');
        resolve();
      } catch (err) {
        const line = $('reset-form').querySelector('[data-error]');
        line.textContent = err.message;
        line.hidden = false;
      }
    };
  });
  settingUp = false;
}

/** The name, from this phone or from the person: resolves once a token is issued for it. */
async function setup(problem) {
  settingUp = true;
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  showAuth('setup-form', '');
  $('setup-name').value = myName || '';
  $('setup-error').textContent = problem || '';
  $('setup-error').hidden = !problem;
  const address = () => {
    const n = $('setup-name').value.trim().toLowerCase();
    $('setup-address').textContent = NAME.test(n) ? `People call you at ${n}@${session.domain}` : '';
  };
  $('setup-name').oninput = address;
  address();
  for (;;) {
    await new Promise((resolve) => { $('setup-form').onsubmit = (e) => { e.preventDefault(); resolve(); }; });
    unlockAudio();
    const name = $('setup-name').value.trim().toLowerCase();
    if (!NAME.test(name)) {
      $('setup-error').textContent = 'A name is lower-case letters, digits, dots, dashes or underscores.';
      $('setup-error').hidden = false;
      continue;
    }
    try {
      await mintToken(name);                // the name is taken before anything is kept
    } catch (e) {
      $('setup-error').textContent = e.message;
      $('setup-error').hidden = false;
      continue;
    }
    // Ask for the camera and microphone now, at a tap, rather than in the middle of the first call.
    try {
      const s = await navigator.mediaDevices.getUserMedia({ audio: true, video: true });
      for (const t of s.getTracks()) t.stop();
    } catch (e) {
      log('permission', e.message);
    }
    myName = name;
    try {
      localStorage.setItem(NAME_KEY, name);
    } catch { /* a private window keeps nothing */ }
    break;
  }
  settingUp = false;
  myAor = `${myName}@${session.domain}`;
  $('who').textContent = `${myName} · ${myAor}`;
  show('home');
  if (phone) {
    phone.aor = myAor;
    backoff = 1000;
    register();
  }
}

$('btn-change').addEventListener('click', () => {
  if (call || ringing) return;
  lineReady = false;
  phone?.disconnect();
  setup('');
});

async function start() {
  if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch((e) => log('no service worker', e.message));
  loadLists();
  renderLists();
  installHint();
  show('home');
  try {
    session = await loadAccount();
  } catch (e) {
    $('who').textContent = `The phone service is not reachable (${e.message}).`;
    return;
  }
  if (!session.gateway) {
    $('who').textContent = 'No gateway is configured for the phone app (gateway in blade-phone.json).';
    return;
  }
  // A link opened by someone signed in calls the sender as that person: the link is only who.
  if (params.get('call') && !session.account) return startLink(params.get('call'), params.get('name'));
  // A test names itself on the address (?as=<name>@<domain>) and is a guest, where guests are on.
  accountMode = !!session.accounts && !(params.get('as') && session.guests);
  installHint();                       // its steps differ for accounts
  if (accountMode) {
    await followMailLink();
    if (session.account) setAccount(session.account);
    else await signIn('');
    if (params.get('call') && session.account) await linkSignedIn(params.get('call'));
  } else {
    if (!session.guests) {
      $('who').textContent = 'This phone service takes no guests and has no accounts (blade-phone.json).';
      return;
    }
    if (params.get('as')) {
      myName = params.get('as').toLowerCase().split('@')[0];
    } else {
      try { myName = localStorage.getItem(NAME_KEY); } catch { /* a private window keeps nothing */ }
    }
    if (!myName) {
      await setup('');
    }
  }
  // Opened from a call's notification: answer that call when it rings.
  if (params.get('answer')) autoAnswer = { from: params.get('answer'), until: Date.now() + 45000 };
  myAor = `${myName}@${session.domain}`;
  if (!accountMode) $('who').textContent = `${myName} · ${myAor}`;
  phone = new BladePhone({
    url: session.gateway,
    aor: myAor,
    iceServers: session.stunServer ? [{ urls: session.stunServer }] : [],
  });
  wirePhone();
  await loadFeatures();
  phone.push = await pushSubscription(false).catch(() => null);
  showAlerts();
  await register();
  if (accountMode) makeLink();
  badge(false);
  openedWith();
}

start();

// For the headless tests: what the page thinks is happening.
window.callState = () => ({
  line: lineReady ? 'ready' : 'offline',
  aor: myAor,
  call: call ? { role: call.role, peer: call.peer, video: call.video, connected: !!call.startedAt,
    anchored: !!call.anchored, room: call.room || null } : null,
  ringing: ringing ? { from: ringing.from, room: ringing.room || null } : null,
  features: features ? features.state?.() || {} : null,
  screen: document.querySelector('[data-screen]:not([hidden])')?.dataset.screen,
  link: link ? { callee: link.callee || null } : null,
});
/** For the headless tests: what a network change does to the line, the socket closing under a call. */
window.dropLine = () => phone?.ws?.close();
/**
 * For the headless tests: ring `to` into this call's room straight through the gateway, past the
 * page's own rules (a link's guest has no Add button). Resolves the gateway's refusal, or null when
 * none came within 5 s.
 */
window.ringAttempt = (to) => new Promise((resolve) => {
  if (!phone) return resolve('no line');
  const before = phone.onError;
  const done = (reason) => { phone.onError = before; resolve(reason); };
  phone.onError = (reason) => done(reason);
  phone.ring(to, call?.room || null, 'offer');
  setTimeout(() => done(null), 5000);
});
window.callPeerConnection = () => (call?.anchored ? features?.peerConnection() : phone?.pc) || null;
