// AIBRAIN service worker: only the phone notifications (no caching, the page always comes from the server).
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

self.addEventListener('push', (e) => {
  let d;
  try { d = e.data.json(); } catch (x) { d = { title: 'AIBRAIN', body: e.data ? e.data.text() : '' }; }
  e.waitUntil(self.registration.showNotification(d.title || 'AIBRAIN', {
    body: d.body || '',
    tag: d.tag || 'aibrain',
    renotify: true,
    icon: '/icon-192.png',
    badge: '/icon-192.png',
    data: { root: d.root || null },
  }));
});

// A tap: back to the open app (switched to the notification's project), or open it.
self.addEventListener('notificationclick', (e) => {
  e.notification.close();
  const root = e.notification.data && e.notification.data.root;
  e.waitUntil(self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((list) => {
    for (const c of list) {
      if (root) c.postMessage({ open: root });
      if ('focus' in c) return c.focus();
    }
    return self.clients.openWindow(root ? '/?root=' + encodeURIComponent(root) : '/');
  }));
});
