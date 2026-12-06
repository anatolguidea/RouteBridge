const cacheKey = 'routebridge-shell-__BUILD__'
const offlineAssets = '__OFFLINE_ASSETS__'
self.addEventListener('install', event => {
  event.waitUntil((async () => {
    const cache = await caches.open(cacheKey)
    const shell = await fetch('/', {cache:'reload'})
    if (!shell.ok) throw new Error('RouteBridge shell unavailable')
    const html = await shell.clone().text()
    const assets = [...html.matchAll(/(?:href|src)="(\/assets\/[^"]+)"/g)].map(match => match[1])
    await cache.put('/',shell)
    await cache.addAll(['/icon.svg','/manifest.webmanifest',...new Set([...assets,...(Array.isArray(offlineAssets)?offlineAssets:[])])])
    await self.skipWaiting()
  })())
})
self.addEventListener('activate', event => {
  event.waitUntil((async () => {
    for (const key of await caches.keys()) {
      if (key.startsWith('routebridge-shell-') && key !== cacheKey) await caches.delete(key)
    }
    await self.clients.claim()
  })())
})
self.addEventListener('fetch', event => {
  const url = new URL(event.request.url)
  if (event.request.method !== 'GET' || url.origin !== self.location.origin ||
      url.pathname.startsWith('/v1/') || url.pathname.startsWith('/callbacks/')) return
  if (event.request.mode === 'navigate') {
    event.respondWith(fetch(event.request).catch(async () => (await caches.open(cacheKey)).match('/')))
    return
  }
  if (!url.pathname.startsWith('/assets/') && !['/icon.svg','/manifest.webmanifest'].includes(url.pathname)) return
  event.respondWith((async () => {
    const cache = await caches.open(cacheKey)
    const old = await cache.match(event.request,{ignoreVary:true})
    if (old) return old
    const response = await fetch(event.request)
    if (response.ok) await cache.put(event.request,response.clone())
    return response
  })())
})
