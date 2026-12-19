// Pynapli app-shell service worker (WEB_PWA_GAMEPLAN.md W1.4).
//
// Privacy rule (load-bearing): this worker caches the STATIC APP SHELL ONLY —
// never API responses, profile photos, or anything user-specific. The API lives
// on another origin, and this worker additionally whitelists shell asset types
// so nothing personal can ever land in Cache Storage on a shared computer.
//
// Bump CACHE whenever the shell's caching changes: activate deletes every other
// cache, so returning visitors drop a stale bundle along with it.
const CACHE = 'pynapli-shell-v2';
const CORE = ['/', '/index.html', '/manifest.webmanifest'];

// The Manrope brand font (UI-2), at the paths configurePynapliWebResources maps compose
// resources to. Precached so an offline launch still draws in the brand face: Compose's
// own resource cache is cleared on every new page session, so it cannot serve them.
const FONTS = [
  '/composeResources/com.pynapli.app.resources/font/manrope_regular.ttf',
  '/composeResources/com.pynapli.app.resources/font/manrope_medium.ttf',
  '/composeResources/com.pynapli.app.resources/font/manrope_semibold.ttf',
  '/composeResources/com.pynapli.app.resources/font/manrope_bold.ttf',
];

const SHELL_ASSET = /\.(js|mjs|wasm|css|html|png|svg|ico|webmanifest|woff2?|ttf)$/;
// JSON only from the bundled compose resources (the destination map style), never from
// anywhere else on the origin.
const RESOURCE_JSON = /^\/composeResources\/.+\.json$/;

// The unhashed entry script. Served network-first so a returning visitor's fresh index.html
// is never paired with a stale bundle; the wasm files it loads are content-hashed, so they
// stay cache-first.
const ENTRY_SCRIPT = '/pynapli.js';

// The site rewrites unknown paths to index.html with a 200, so a missing asset would come back
// as HTML. Never store that under an asset's URL.
function cacheable(request, response) {
  if (!response || !response.ok) return false;
  const type = response.headers.get('content-type') || '';
  return request.mode === 'navigate' || !type.includes('text/html') || /\.html$/.test(new URL(request.url).pathname);
}

function store(request, response) {
  if (!cacheable(request, response)) return;
  const copy = response.clone();
  caches.open(CACHE).then((cache) => cache.put(request, copy));
}

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches
      .open(CACHE)
      .then((cache) =>
        // cache: 'reload' skips the browser's HTTP cache (Firebase serves a 1 h max-age by default), so
        // the worker never precaches a pre-deploy index.html as its offline fallback.
        cache.addAll(CORE.map((url) => new Request(url, { cache: 'reload' }))).then(() =>
          // Best-effort: one font failing must not stop the new worker installing; the app
          // falls back to the default face when a font cannot be had.
          Promise.all(
            FONTS.map((url) =>
              fetch(url, { cache: 'reload' })
                .then((response) => {
                  if (cacheable(new Request(url), response)) return cache.put(url, response);
                })
                .catch(() => {}),
            ),
          ),
        ),
      )
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((key) => key !== CACHE).map((key) => caches.delete(key))))
      .then(() => self.clients.claim()),
  );
});

self.addEventListener('fetch', (event) => {
  const request = event.request;
  if (request.method !== 'GET') return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return; // API/media: never touched.

  // SPA navigations: network first, cached shell as the offline fallback.
  if (request.mode === 'navigate') {
    event.respondWith(fetch(request).catch(() => caches.match('/index.html')));
    return;
  }

  if (!SHELL_ASSET.test(url.pathname) && !RESOURCE_JSON.test(url.pathname)) return;

  if (url.pathname === ENTRY_SCRIPT) {
    event.respondWith(
      // no-cache revalidates with the server even inside the HTTP cache's max-age, so a fresh
      // index.html is not paired with an hour-old entry script.
      fetch(request, { cache: 'no-cache' })
        .then((response) => {
          store(request, response);
          return response;
        })
        .catch(() => caches.match(request)),
    );
    return;
  }

  // Shell assets: cache-first with background refresh (stale-while-revalidate).
  event.respondWith(
    caches.match(request).then((cached) => {
      const network = fetch(request)
        .then((response) => {
          store(request, response);
          return response;
        })
        .catch(() => cached);
      return cached || network;
    }),
  );
});
