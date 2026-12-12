/*
 * Video Phone: FaceTime-style calls from a phone's browser, one HTML5 app for iOS and Android.
 *
 * Calls go through the BLADE WebRTC gateway with the phone app's client library (BladePhone), so
 * every call is SIP on the network side. A call to another browser carries video both ways,
 * peer to peer; a call to a phone number goes out through the gateway, and the far end, having no
 * camera, sends no video (the page then shows the person's initial instead).
 *
 * No account is needed. Once per phone the person picks a name, and the phone app
 * (/blade/phone/api/v1/guest) mints a gateway token for <name>@<domain> each time the page
 * registers. The page keeps one registered socket while it is
 * open, so a call can ring it; a phone that sleeps closes the socket, and the page registers again
 * when it wakes.
 *
 * The name, people and recent calls live in this browser only (localStorage).
 *
 * Call alerts: with the person's permission the page subscribes to Web Push and sends the
 * subscription with its registration. The gateway registers it as a push binding (RFC 8599), so
 * when the app is closed a call wakes the phone with a notification (sw.js); tapping it opens the
 * app, which registers again and answers that call when it arrives.
 */

import { BladePhone } from './blade-webrtc.js?v=2';

const $ = (id) => document.getElementById(id);

const PHONE_API = '/blade/phone/api/v1';
/** How long an outgoing call may ring before the page gives up. */
const RING_SECONDS = 45;
const CONTACTS_KEY = 'videophone.contacts';
const RECENTS_KEY = 'videophone.recents';
const NAME_KEY = 'videophone.name';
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

let session = null;     // the phone app's guest settings: { guests, domain, gateway, stunServer }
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
let facing = 'user';
let contacts = [];
let recents = [];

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

/** A token for `name`: it lives about a minute, so one is minted per registration. */
async function mintToken(name) {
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

// ==== the line: one registered socket ==========================================================

async function register() {
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  if (phone?.ws && phone.ws.readyState <= WebSocket.OPEN) return;   // connecting or open already
  let grant;
  try {
    grant = await mintToken(myName);
  } catch (e) {
    if (e.status === 403 || e.status === 400) {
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
    $('who').textContent = `${myName} · ${myAor}`;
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
    if (state !== 'idle') return;
    // The socket closed: the phone slept, the network changed, or the server went away.
    lineReady = false;
    if (ringing) missed(`Missed call from ${nameOf(ringing.from)}.`);
    if (call) endCall('The connection to the server was lost.', 'failed');
    lineState('offline');
    if (document.visibilityState === 'visible' && !settingUp && !asleep) retry();
  };
  phone.onIncoming = ({ from }) => incoming(from);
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

$('btn-sound').addEventListener('click', () => {
  unlockAudio();
  playRemote();
});

/// Every 2 s while a call is up: is sound arriving, and is ours leaving? Said in words on the call
/// screen, because "I can't hear them" has two causes and this tells them apart.
let mediaTimer = null;
let lastIn = 0;
let lastOut = 0;

function watchMedia(on) {
  clearInterval(mediaTimer);
  mediaTimer = null;
  $('media-state').textContent = '';
  if (!on) return;
  lastIn = 0;
  lastOut = 0;
  mediaTimer = setInterval(async () => {
    const pc = phone?.pc;
    if (!pc || !call) return;
    let bytesIn = 0;
    let bytesOut = 0;
    let level = null;
    try {
      (await pc.getStats()).forEach((s) => {
        if (s.kind !== 'audio') return;
        if (s.type === 'inbound-rtp') { bytesIn += s.bytesReceived || 0; if (typeof s.audioLevel === 'number') level = s.audioLevel; }
        if (s.type === 'outbound-rtp') bytesOut += s.bytesSent || 0;
      });
    } catch { return; }
    const hearing = bytesIn > lastIn;
    const sending = bytesOut > lastOut;
    lastIn = bytesIn;
    lastOut = bytesOut;
    const ice = pc.iceConnectionState;
    const audio = $('remote-audio');
    const playing = !audio.paused && !audio.muted;
    $('media-state').textContent = `Sound in: ${hearing ? 'arriving' : 'none'}${hearing && !playing ? ' (not playing)' : ''}`
      + ` · out: ${sending ? 'sending' : 'none'} · link: ${ice}`;
    log('media', { ice, hearing, sending, playing, level, bytesIn, bytesOut });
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
  if (video) {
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
  if (autoAnswer && Date.now() < autoAnswer.until && bare(from) === bare(autoAnswer.from) && !call) {
    autoAnswer = null;
    ringing = { from: bare(from) };
    remember(ringing.from);
    log('answering the call the notification was tapped for', ringing.from);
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
  show('home');
  notice(text);
  renderLists();
}

$('btn-decline').addEventListener('click', () => {
  if (!ringing) return;
  const from = ringing.from;
  clearRinging();
  phone.hangup();
  stopCamera();
  keepAwake(false);
  addRecent(from, 'in', 'declined');
  show('home');
  renderLists();
});

$('btn-answer').addEventListener('click', async () => {
  if (!ringing) return;
  unlockAudio();
  playRemote();                            // inside the tap: lets iOS play the far end later
  const from = ringing.from;
  clearRinging();
  call = { role: 'callee', peer: from, video: from.includes('@'), startedAt: 0 };
  showCall('Connecting…');
  if (!camera) camera = await openCamera();
  if (camera) $('self').srcObject = camera;
  paintSelf();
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
    addRecent(ending.peer, ending.role === 'caller' ? 'out' : 'in', outcome || (ending.startedAt ? 'answered' : 'not answered'));
  }
  watchMedia(false);
  $('btn-sound').hidden = true;
  stopCamera();
  phone.cameraStream = null;
  $('remote').srcObject = null;
  $('remote-audio').srcObject = null;
  keepAwake(false);
  log('ended:', text);
  show('home');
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
  setPressed($('btn-mute'), on, 'Mute', 'Unmute');
});

$('btn-camera').addEventListener('click', async () => {
  if (!call) return;
  const off = $('btn-camera').getAttribute('aria-pressed') !== 'true';
  setPressed($('btn-camera'), off, 'Camera off', 'Camera on');
  if (off) {
    await phone.setCamera(false);        // stops the camera, so its light goes out
    camera = null;
  } else {
    camera = await openCamera();
    $('self').srcObject = camera;
    await sendCamera();
  }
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
    $('alerts-text').textContent = 'To get calls while the app is closed, add it to your home screen first (Share, then Add to Home Screen), and open it from there.';
    $('btn-alerts').hidden = true;
    $('alerts').hidden = false;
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
  // Back in front: register again at once, not after the backoff.
  asleep = false;
  if (!lineReady && !settingUp) { backoff = 1000; register(); }
  if (call) keepAwake(true);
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

// ==== start ====================================================================================

function installHint() {
  const standalone = window.matchMedia('(display-mode: standalone)').matches || navigator.standalone === true;
  if (standalone) return;
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent);
  $('install').textContent = ios
    ? 'Keep it on your home screen: tap Share, then Add to Home Screen.'
    : 'Keep it on your home screen: open the browser menu, then Install app or Add to Home screen.';
  $('install').hidden = false;
}

/** The name, from this phone or from the person: resolves once a token is issued for it. */
async function setup(problem) {
  settingUp = true;
  clearTimeout(reconnectTimer);
  reconnectTimer = null;
  show('start');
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
    session = await loadGuest();
  } catch (e) {
    $('who').textContent = `The phone service is not reachable (${e.message}).`;
    return;
  }
  if (!session.guests) {
    $('who').textContent = 'This phone service takes no guests (allowGuests is off in blade-phone.json).';
    return;
  }
  if (!session.gateway) {
    $('who').textContent = 'No gateway is configured for the phone app (gateway in blade-phone.json).';
    return;
  }
  // A test names itself on the address: ?as=<name>@<domain>.
  if (params.get('as')) {
    myName = params.get('as').toLowerCase().split('@')[0];
  } else {
    try { myName = localStorage.getItem(NAME_KEY); } catch { /* a private window keeps nothing */ }
  }
  if (!myName) {
    await setup('');
  }
  // Opened from a call's notification: answer that call when it rings.
  if (params.get('answer')) autoAnswer = { from: params.get('answer'), until: Date.now() + 45000 };
  myAor = `${myName}@${session.domain}`;
  $('who').textContent = `${myName} · ${myAor}`;
  phone = new BladePhone({
    url: session.gateway,
    aor: myAor,
    iceServers: session.stunServer ? [{ urls: session.stunServer }] : [],
  });
  wirePhone();
  phone.push = await pushSubscription(false).catch(() => null);
  showAlerts();
  await register();
}

start();

// For the headless tests: what the page thinks is happening.
window.callState = () => ({
  line: lineReady ? 'ready' : 'offline',
  aor: myAor,
  call: call ? { role: call.role, peer: call.peer, video: call.video, connected: !!call.startedAt } : null,
  ringing: ringing ? { from: ringing.from } : null,
  screen: document.querySelector('[data-screen]:not([hidden])')?.dataset.screen,
});
window.callPeerConnection = () => phone?.pc || null;
