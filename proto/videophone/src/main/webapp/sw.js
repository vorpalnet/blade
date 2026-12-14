/*
 * Vorpal Phone's service worker. Installing the app to a home screen needs one; it also lets the app
 * open when the network is briefly gone. Network first, always: a redeploy must never leave a phone
 * running an old script. The cache is only a fallback for the app's own files.
 */
const CACHE = 'videophone-v17';
const SHELL = ['./', 'index.html', 'assets/app.css?v=5', 'assets/app.js?v=19', 'assets/blade-webrtc.js?v=6',
  'manifest.webmanifest', 'icons/icon.svg', 'icons/icon-192.png'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).catch(() => {}).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(caches.keys()
    .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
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
  e.waitUntil(self.registration.showNotification(calling ? 'Incoming video call' : 'Missed call', options));
});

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
