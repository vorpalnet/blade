/*
 * Vorpal Phone's service worker. Installing the app to a home screen needs one; it also lets the app
 * open when the network is briefly gone. Network first, always: a redeploy must never leave a phone
 * running an old script. The cache is only a fallback for the app's own files.
 */
const CACHE = 'videophone-v39';
const BADGE = 'videophone-badge';     // the missed-call count, shared with the app; never cleared here
const SHELL = ['./', 'index.html', 'assets/app.css?v=13', 'assets/app.js?v=40', 'assets/blade-webrtc.js?v=7',
  'manifest.webmanifest', 'icons/icon.svg', 'icons/icon-192.png'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).catch(() => {}).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(caches.keys()
    .then((keys) => Promise.all(keys.filter((k) => k !== CACHE && k !== BADGE).map((k) => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method === 'POST' && url.pathname === new URL('./share', location).pathname) {
    e.respondWith(shared(e.request));
    return;
  }
  // Only the app's own files; the phone app's API and the gateway always go to the network.
  if (e.request.method !== 'GET' || url.origin !== location.origin || !url.pathname.startsWith(new URL('./', location).pathname)) return;
  e.respondWith(fetch(e.request).then((r) => {
    if (r.ok && r.type === 'basic' && !r.redirected) {
      const copy = r.clone();
      caches.open(CACHE).then((c) => c.put(e.request, copy));
    }
    return r;
  }).catch(() => caches.match(e.request)));
});

// ---- shared to the app ----------------------------------------------------------------------
// Android lists an installed app that has a share_target in its manifest (iOS does not). A contact
// shared from the phone's Contacts arrives as a vCard file; text with a number or address in it
// arrives as text. Either way the app opens with Add someone filled in, for the person to check.

async function shared(request) {
  const to = new URL('./', location);
  try {
    const form = await request.formData();
    const card = form.get('card');
    const text = card && typeof card !== 'string' ? await card.text() : '';
    const said = [form.get('title'), form.get('text'), form.get('url')].filter(Boolean).join(' ');
    const f = fromCard(text);
    const name = f.name || '';
    const tel = f.tel || (said.match(/\+?\d[\d\s().-]{6,}\d/) || [''])[0];
    const email = f.email || (said.match(/[\w.+-]+@[\w-]+(\.[\w-]+)+/) || [''])[0];
    to.searchParams.set('add', '1');
    if (name) to.searchParams.set('name', name);
    if (tel) to.searchParams.set('tel', tel);
    if (email) to.searchParams.set('email', email);
  } catch {
    // Nothing readable came: the app just opens.
  }
  return Response.redirect(to.href, 303);
}

/** The first name, phone number and email in a vCard; folded lines are unfolded first. */
function fromCard(text) {
  const lines = String(text).replace(/\r?\n[ \t]/g, '').split(/\r?\n/);
  const field = (key) => {
    const line = lines.find((l) => new RegExp(`^(item\\d+\\.)?${key}[;:]`, 'i').test(l));
    return line ? line.slice(line.indexOf(':') + 1).trim() : '';
  };
  return { name: field('FN').replace(/\\([,;\\])/g, '$1'), tel: field('TEL').replace(/^tel:/i, ''), email: field('EMAIL') };
}

// ---- call alerts -----------------------------------------------------------------------------
// The registrar pushes { type: 'call' | 'missed', from, addr, id } to a phone whose app is closed.
// A call's notification and its missed-call notification share a tag, so the second replaces the
// first. Tapping a call opens the app with ?answer=<caller>, and the app answers that call when the
// registrar forks it to the newly registered page.

self.addEventListener('push', (e) => {
  let m = {};
  try { m = e.data ? e.data.json() : {}; } catch { m = {}; }
  const calling = m.type !== 'missed';
  const options = {
    body: calling ? `${m.from || 'Someone'} is calling` : `from ${m.from || 'someone'}`,
    tag: m.id || 'call',
    renotify: true,
    requireInteraction: calling,
    icon: 'icons/icon-192.png',
    data: { type: m.type, addr: m.addr, from: m.from },
  };
  if (calling) {
    options.vibrate = [400, 200, 400, 200, 400, 1000, 400, 200, 400];
    options.actions = [{ action: 'answer', title: 'Answer' }, { action: 'decline', title: 'Decline' }];
  }
  const shown = self.registration.showNotification(calling ? 'Incoming video call' : 'Missed call', options);
  e.waitUntil(calling ? shown : Promise.all([shown, missedOne()]));
});

/** One more on the icon's missed-call count; the app clears it when it comes into sight. */
async function missedOne() {
  if (!self.navigator.setAppBadge) return;
  const c = await caches.open(BADGE);
  const r = await c.match('./badge');
  const n = (r ? Number(await r.text()) || 0 : 0) + 1;
  await c.put('./badge', new Response(String(n)));
  await self.navigator.setAppBadge(n);
}

self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  const d = e.notification.data || {};
  if (e.action === 'decline') return;          // the caller hears ringing until the wait runs out
  const url = new URL('./', self.registration.scope);
  if (d.type === 'call' && d.addr) url.searchParams.set('answer', d.addr);
  e.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((list) => {
    for (const c of list) {
      if (c.url.startsWith(self.registration.scope)) {
        if (d.type === 'call' && d.addr) c.postMessage({ answer: d.addr });
        return c.focus();
      }
    }
    return self.clients.openWindow(url.href);
  }));
});
