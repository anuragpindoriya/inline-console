// Finds the source line of an uncaught browser error in a Next.js app. Its stack points into bundles,
// so Next's own dev server is asked to map the frames back, through the endpoint its error overlay uses.
// ponytail: that endpoint is internal to Next (checked against 15.3 and 16.4; Next 14 has a different
// one). When it's missing or answers differently, the error is sent without a location, never lost.
const FRAME = /((?:https?|webpack-internal|webpack|file):\/\/.+?):(\d+):(\d+)\)?$/;

function framesOf(stack) {
  const frames = [];
  for (const text of String(stack).split('\n')) {
    const m = FRAME.exec(text.trim());
    if (!m) continue;
    const line = Number(m[2]), column = Number(m[3]);
    // Next 16 reads line1/column1, Next 15 lineNumber/column
    frames.push({ file: m[1], methodName: '<unknown>', arguments: [], line1: line, column1: column, lineNumber: line, column });
    if (frames.length === 20) break;
  }
  return frames;
}

// Next answers with a path relative to the app; WebStorm needs the full one
function absolute(root, file) {
  if (/^(?:[A-Za-z]:)?[\\/]/.test(file)) return file.replace(/\\/g, '/');
  const parts = root.replace(/\\/g, '/').replace(/\/+$/, '').split('/');
  for (const part of file.replace(/\\/g, '/').split('/')) {
    if (part === '..') parts.pop();
    else if (part && part !== '.') parts.push(part);
  }
  return parts.join('/');
}

// The entry with the file and line of its first frame in the app's own code, or the entry as it was.
async function locate(entry, root, basePath) {
  if (entry.file || !entry.stack || !root) return entry;
  try {
    const frames = framesOf(entry.stack);
    if (!frames.length) return entry;
    const lookup = fetch(`${basePath || ''}/__nextjs_original-stack-frames`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ frames, isServer: false, isEdgeServer: false, isAppDirectory: true }),
    }).then((res) => (res.ok ? res.json() : []));
    const results = await Promise.race([lookup, new Promise((resolve) => setTimeout(resolve, 3000, []))]);
    for (const result of results) {
      const at = result && result.value && result.value.originalStackFrame;
      const line = at && (at.line1 || at.lineNumber);
      // a frame Next couldn't map comes back as it was, still a URL
      if (!line || !at.file || at.ignored || /^[a-z-]{2,}:|[\\/]?node_modules[\\/]/i.test(at.file)) continue;
      return { ...entry, file: absolute(root, at.file), line };
    }
  } catch {}
  return entry;
}

module.exports = { framesOf, absolute, locate };
