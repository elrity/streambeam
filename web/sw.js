// StreamBeam service worker: keeps the app shell available offline.
// Live data (/gemini, /vlc) and other sites' media always go to the network.
const CACHE = 'streambeam-v7';
const SHELL = ['./', 'manifest.webmanifest', 'icons/icon-192.png', 'icons/icon-512.png', 'icons/favicon-64.png', 'icons/logo.webp', 'icons/rity-iptv.webp', 'icons/rity-iptv-64.png', 'vendor/hls.min.js'];

self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(caches.keys()
    .then(keys => Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()));
});

self.addEventListener('fetch', e => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.origin !== location.origin) return;
  if (/\/(gemini|vlc)(\/|$)/.test(url.pathname)) return;
  if (url.searchParams.has('check')) return; // the page asking whether a newer version is published
  if (/\/furniture(\/|$)/.test(url.pathname)) return; // RoomFit has its own service worker

  // Pages: network first so updates arrive, cached shell when offline (shortcut URLs carry ?go=).
  // On a Wi-Fi with no internet (a TV's or a car's access point) the request hangs rather than failing,
  // so after 3.5 s the saved copy opens; the fresh page still updates the saved copy when it arrives.
  if (e.request.mode === 'navigate') {
    const net = fetch(e.request).then(r => { if (r.ok) { const copy = r.clone(); caches.open(CACHE).then(c => c.put('./', copy)); } return r; });
    const saved = () => caches.match('./');
    e.waitUntil(net.then(() => {}, () => {}));
    e.respondWith(new Promise(res => {
      let done = false;
      const give = r => { if (!done && r) { done = true; res(r); } };
      const t = setTimeout(() => saved().then(give), 3500);
      net.then(r => { clearTimeout(t); give(r); }, () => { clearTimeout(t); saved().then(r => r ? give(r) : res(Response.error())); });
    }));
    return;
  }
  // Icons and manifest: cache first, refreshed in the background.
  e.respondWith(caches.match(e.request).then(hit => {
    const net = fetch(e.request).then(r => { if (r.ok) { const copy = r.clone(); caches.open(CACHE).then(c => c.put(e.request, copy)); } return r; });
    return hit || net;
  }));
});
