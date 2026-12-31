// Browser runtime for bundled apps (Next.js): the console wrapper from client.browser.js, sending
// straight to WebStorm. A plain-text no-cors POST is a "simple" request, so it needs no CORS preflight.
// Every rewritten module imports this, so it must never throw: a failure here would break the
// import of the app's own module. Problems become a console warning instead.
try {
  if (typeof window !== 'undefined' && !window.__icAt) {
    require('./client.browser.js');
    const { locate } = require('./next-frames.cjs');
    // Next writes these into the bundle (next.cjs passes the INLINE_CONSOLE_* ones through its `env`).
    // Another bundler may leave `process` undefined, hence one try each.
    let port, root, basePath;
    try { port = process.env.INLINE_CONSOLE_PORT; } catch {}
    try { root = process.env.INLINE_CONSOLE_ROOT; } catch {}
    try { basePath = process.env.__NEXT_ROUTER_BASEPATH; } catch {}
    const url = 'http://127.0.0.1:' + (port || 47321) + '/log';
    // WebStorm checks the page's origin; this policy makes the browser send it whatever the app's own
    // Referrer-Policy is, and from https pages too (it would say "null" otherwise)
    const post = (entries, keepalive = false) => {
      fetch(url, { method: 'POST', mode: 'no-cors', referrerPolicy: 'origin', keepalive, body: JSON.stringify(entries) }).catch(() => {});
    };
    // errors being looked up; if the page goes away first (a reload), they're sent without a line
    const waiting = new Set();
    window.addEventListener('pagehide', () => {
      for (const e of waiting) post([e], true);
      waiting.clear();
    });
    window.__icConnect((entries) => {
      const ready = entries.filter((e) => e.file || !e.stack);
      if (ready.length) post(ready);
      for (const e of entries) {
        if (ready.includes(e)) continue;
        waiting.add(e);
        locate(e, root, basePath).then((found) => { if (waiting.delete(e)) post([found]); });
      }
    });
  }
} catch (e) {
  try { console.warn('[inline-console] couldn\'t start in this page; your app is unaffected.', e); } catch {}
}
