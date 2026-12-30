// File paths in the agent's messages become links to the file in the files pane (pure parts:
// node --test). The candidates are inline code spans and Markdown links with a relative or /work
// target; each is matched against the session's directory listings (one listing per directory,
// shared by every mention), never one request per path. URLs, paths outside /work and code blocks
// never link.

/**
 * The /work-relative path [s] names (inline code text or a link target), or null if it doesn't
 * look like one: `demo/preview.png`, `./demo/`, `/work/demo/preview.png` and `src/app.js:42` (a
 * line number) do; URLs, `~/x`, `/etc/x`, `..` out of /work, globs, commands and bare words
 * without a dot or a slash don't.
 */
export function pathCandidate(s) {
  let p = String(s ?? '').trim();
  if (!p || p.length > 400 || /[\s<>|*?"'`$(){}[\]\\;,]/.test(p)) return null;
  if (/^[a-z][a-z0-9+.-]*:/i.test(p) || p.startsWith('//') || p.startsWith('~')) return null;
  p = p.replace(/:\d+(?::\d+)?$/, ''); // file.js:12, file.js:12:3
  p = p.replace(/#.*$/, ''); // a link's #anchor
  if (p.startsWith('/')) {
    if (p === '/work' || p === '/work/') return null;
    if (!p.startsWith('/work/')) return null;
    p = p.slice('/work/'.length);
  }
  const out = [];
  for (const seg of p.split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') { if (!out.length) return null; out.pop(); } else out.push(seg);
  }
  if (!out.length) return null;
  // A bare word (`npm`, `README`) is too likely not a path; a slash or an extension says it is.
  if (out.length === 1 && !/\.[A-Za-z0-9]/.test(out[0]) && !p.endsWith('/')) return null;
  return out.join('/');
}

/** The directory a /work-relative path is listed in ('' for /work itself). */
export function dirOf(path) {
  const i = path.lastIndexOf('/');
  return i < 0 ? '' : path.slice(0, i);
}

/**
 * 'file', 'dir' or null: what [path] is, by its directory's listing ([listing](dir) → entries,
 * null: not listed / not a directory; undefined: not known yet).
 */
export function kindIn(listing, path) {
  const entries = listing(dirOf(path));
  if (!entries) return null;
  const name = path.slice(path.lastIndexOf('/') + 1);
  const e = entries.find((x) => x.name === name);
  return e?.type === 'file' ? 'file' : e?.type === 'dir' ? 'dir' : null;
}
