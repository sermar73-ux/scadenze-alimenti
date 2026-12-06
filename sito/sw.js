// Service worker delle Scadenze: fa aprire l'app anche senza internet.
// Pagina e file del sito: prima la rete (così arriva sempre l'ultima versione), se manca si usa la copia salvata.
// Librerie esterne (scanner, lettura della data, caratteri): prima la copia salvata, così funzionano anche offline.
const CACHE = 'scadenze-v1';
const ESTERNI = ['fastly.jsdelivr.net', 'cdn.jsdelivr.net', 'unpkg.com', 'tessdata.projectnaptha.com', 'fonts.googleapis.com', 'fonts.gstatic.com'];

self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(['./', 'manifest.webmanifest', 'apple-touch-icon.png'])).then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(caches.keys().then(ks => Promise.all(ks.filter(k => k !== CACHE).map(k => caches.delete(k)))).then(() => self.clients.claim()));
});

self.addEventListener('fetch', e => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin === location.origin) {
    // Prima la rete, poi la copia salvata
    e.respondWith(fetch(req).then(r => {
      if (r.ok) { const copia = r.clone(); caches.open(CACHE).then(c => c.put(req, copia)); }
      return r;
    }).catch(() => caches.match(req, { ignoreSearch: true }).then(r => r || caches.match('./'))));
  } else if (ESTERNI.includes(url.hostname)) {
    // Prima la copia salvata, poi la rete
    e.respondWith(caches.match(req).then(r => r || fetch(req).then(n => {
      if (n.ok || n.type === 'opaque') { const copia = n.clone(); caches.open(CACHE).then(c => c.put(req, copia)); }
      return n;
    })));
  }
  // Tutto il resto (es. Open Food Facts) va in rete come sempre
});
