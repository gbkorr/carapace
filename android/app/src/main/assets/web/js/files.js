// The files pane: a lazy tree of the session's /work, multi-select → zip (one file: itself), and
// a viewer for Markdown (sanitized), code (highlighted), images, HTML (source + a preview of the
// page as the session's static site, in a frame, and "Open in new tab"), text. The viewer takes the
// pane's place while a file is open (on every screen, as on a phone).

import { api, ApiError } from './api.js';
import { el, icon, fmtBytes } from './render.js';
import { renderMarkdown, highlight, languageFor } from './markdown.js';
import { IMAGE, HTML, MD, viewFor, toggleLabel } from './viewmode.js';
import { pathCandidate, dirOf, kindIn } from './paths.js';
const MAX_TEXT = 2 * 1024 * 1024; // larger files: download only
const MAX_HIGHLIGHT = 300 * 1024;
/**
 * The site preview frame's sandbox: scripts, and its own origin kept (the site port's, never the
 * app's: storage and its own fetches work, and it still can't reach into the app's page), forms,
 * alert()/confirm() and downloads as in its own tab. Not allowed: navigating the app's window
 * (allow-top-navigation*), popups (allow-popups: links that open a tab do nothing here; "Open in
 * new tab" runs the page whole), pointer lock, presentation.
 */
export const SITE_SANDBOX = 'allow-scripts allow-same-origin allow-forms allow-modals allow-downloads';

export class FilesPane {
  constructor(root, { toast, onExpired }) {
    this.root = root;
    this.tree = root.querySelector('#tree');
    this.viewer = root.querySelector('#viewer');
    this.zipBtn = root.querySelector('#files-zip');
    this.toast = toast;
    this.onExpired = onExpired;
    this.sid = null;
    this.gone = false;
    this.dirs = new Map(); // dir path → entries (loaded)
    this.expanded = new Set(['']);
    this.selected = new Set();
    this.current = null; // path open in the viewer
    this.loading = null;
    /** Listings for path links (dirs the tree hasn't loaded): dir → Promise of entries or null. */
    this.listings = new Map();
    /** The same, settled: dir → entries, or null (not a directory, or it failed). */
    this.known = new Map();
    /** The site port (GET /api/whoami), null if the server doesn't serve sites. */
    this.sitePort = null;
    /** The session's site key (its info's `siteKey`: the site URL's capability). */
    this.siteKey = null;
    root.querySelector('#files-refresh').addEventListener('click', () => this.refresh(true));
    this.zipBtn.addEventListener('click', () => this.downloadSelected());
    this._renderViewerEmpty();
  }

  /** Shows session [sid] (null: none yet); [gone]: its files are deleted. */
  setSession(sid, gone = false) {
    if (sid === this.sid && gone === this.gone) return;
    this.sid = sid;
    this.gone = gone;
    this.dirs.clear();
    this.expanded = new Set(['']);
    this.selected.clear();
    this.current = null;
    this.siteKey = null;
    this.forgetListings();
    this._renderViewerEmpty();
    this.render();
    if (sid && !gone) this.refresh();
  }

  /** The session's site key, asked of the server once (null if it can't be had). */
  async _siteKeyFor(sid) {
    if (this.siteKey || !this.sitePort) return this.siteKey;
    try {
      const s = (await api.sessions()).find((x) => x.id === sid);
      if (sid === this.sid) this.siteKey = s?.siteKey ?? null;
    } catch { /* Open raw instead */ }
    return this.siteKey;
  }

  /** Re-lists every expanded directory; re-opens the viewer's file if it changed. */
  async refresh(manual = false) {
    if (!this.sid || this.gone) { this.render(); return; }
    const sid = this.sid;
    if (this.loading) { this.again = true; return; }
    this.loading = (async () => {
      const dirs = [...this.expanded].sort((a, b) => a.length - b.length);
      for (const d of dirs) {
        if (d && !this._visible(d)) continue;
        try {
          const r = await api.list(sid, d);
          if (sid !== this.sid) return;
          this.dirs.set(d, r.entries ?? []);
        } catch (e) {
          if (sid !== this.sid) return;
          if (e.status === 404 && d === '') { this.onExpired?.(); return; }
          this.dirs.delete(d);
          if (d !== '') this.expanded.delete(d);
          else if (manual || !this.dirs.size) this.error = e.message;
        }
      }
      this.error = null;
      this.render();
      if (this.current) {
        const ent = this._entry(this.current);
        if (!ent) { this.current = null; this._renderViewerEmpty(); this.render(); this.toast('That file is gone.'); } else if (ent.mtime !== this.currentMtime || ent.size !== this.currentSize) this.open(this.current, { keepScroll: true });
      }
    })();
    try { await this.loading; } finally {
      this.loading = null;
      if (this.again) { this.again = false; this.refresh(); }
    }
  }

  /** Path links look the files up again (a turn has ended: it may have made some). */
  forgetListings() {
    this.listings.clear();
    this.known.clear();
  }

  /** [dir]'s entries for path links: the tree's own listing, else one asked of the server once. */
  _listingOf(dir) {
    if (this.dirs.has(dir)) return this.dirs.get(dir);
    return this.known.has(dir) ? this.known.get(dir) : undefined;
  }

  _fetchListing(sid, dir) {
    let p = this.listings.get(dir);
    if (!p) {
      p = api.list(sid, dir).then((r) => r.entries ?? [], () => null)
        .then((entries) => { if (sid === this.sid && this.listings.get(dir) === p) this.known.set(dir, entries); });
      this.listings.set(dir, p);
    }
    return p;
  }

  /**
   * Links the file paths the agent's messages in [roots] (rendered turns) mention: inline code
   * and Markdown links (js/paths.js) that name a file or folder in this session's /work. A turn of
   * another session, or this one deleted: none link. One listing per directory, not per path.
   */
  async linkPaths(roots) {
    const sid = this.sid;
    const found = [];
    for (const root of roots) {
      const live = sid && !this.gone && root.dataset?.sid === sid;
      for (const n of root.querySelectorAll('[data-links] code, [data-links] a[data-ref]')) {
        let ref;
        if (n.tagName === 'CODE') {
          if (n.closest('pre')) continue; // code blocks never link
          const a = n.closest('a');
          if (a && !a.classList.contains('path-wrap')) continue; // inside a link of its own
          ref = n.textContent;
        } else ref = n.dataset.ref;
        const path = live ? pathCandidate(ref) : null;
        if (path) found.push([n, path]); else linkNode(n, null, null);
      }
    }
    if (!found.length) return;
    const dirs = [...new Set(found.map(([, p]) => dirOf(p)))].filter((d) => this._listingOf(d) === undefined);
    if (dirs.length) await Promise.all(dirs.slice(0, 32).map((d) => this._fetchListing(sid, d)));
    if (sid !== this.sid || this.gone) return;
    for (const [n, path] of found) {
      if (!n.isConnected) continue;
      const kind = kindIn((d) => this._listingOf(d), path);
      linkNode(n, kind && path, kind);
    }
  }

  /** Shows folder [path] in the tree (the viewer closed, its parents and itself expanded). */
  async reveal(path) {
    if (!this.sid || this.gone) return;
    const sid = this.sid;
    const parts = path.split('/');
    for (let i = 1; i <= parts.length; i++) {
      const d = parts.slice(0, i).join('/');
      this.expanded.add(d);
      if (!this.dirs.has(d)) { try { this.dirs.set(d, (await api.list(sid, d)).entries ?? []); } catch { this.expanded.delete(d); } }
      if (sid !== this.sid) return;
    }
    this.current = null;
    this._renderViewerEmpty();
    this.render();
    const row = [...this.tree.querySelectorAll('.row-name')].find((b) => b.title === path || b.title.startsWith(`${path} → `));
    row?.scrollIntoView({ block: 'center' });
    row?.focus({ preventScroll: true });
  }

  _visible(d) {
    // A directory shows only if all its parents are expanded.
    const parts = d.split('/');
    for (let i = 1; i < parts.length; i++) if (!this.expanded.has(parts.slice(0, i).join('/'))) return false;
    return true;
  }

  _entry(path) {
    const i = path.lastIndexOf('/');
    const dir = i < 0 ? '' : path.slice(0, i);
    const name = path.slice(i + 1);
    return (this.dirs.get(dir) ?? []).find((e) => e.name === name) ?? null;
  }

  async toggle(path) {
    if (this.expanded.has(path)) { this.expanded.delete(path); this.render(); return; }
    this.expanded.add(path);
    if (!this.dirs.has(path)) {
      try {
        const r = await api.list(this.sid, path);
        this.dirs.set(path, r.entries ?? []);
      } catch (e) {
        this.expanded.delete(path);
        this.toast(e.message, true);
      }
    }
    this.render();
  }

  render() {
    this.tree.replaceChildren();
    this.root.classList.toggle('has-file', !!this.current);
    this.root.classList.toggle('no-file', !this.current);
    if (!this.sid) {
      this.tree.append(el('p', { class: 'tree-msg', text: 'The session starts with your first message (or first upload). Its files show here.' }));
      this._updateZip();
      return;
    }
    if (this.gone) {
      this.tree.append(el('p', { class: 'tree-msg', text: 'This session was deleted, and its files with it.' }));
      this._updateZip();
      return;
    }
    if (this.error && !this.dirs.has('')) {
      this.tree.append(el('p', { class: 'tree-msg', text: `Couldn’t list files: ${this.error}` }));
      return;
    }
    const top = this.dirs.get('');
    if (!top) { this.tree.append(el('p', { class: 'tree-msg', text: 'Loading…' })); return; }
    if (!top.length) this.tree.append(el('p', { class: 'tree-msg', text: '/work is empty.' }));
    const frag = document.createDocumentFragment();
    this._rows(frag, '', 0);
    this.tree.append(frag);
    this._updateZip();
  }

  _rows(parent, dir, depth) {
    for (const e of this.dirs.get(dir) ?? []) {
      const path = dir ? `${dir}/${e.name}` : e.name;
      parent.append(this._row(e, path, depth));
      if (e.type === 'dir' && this.expanded.has(path)) {
        if (this.dirs.has(path)) this._rows(parent, path, depth + 1);
      }
    }
  }

  _row(e, path, depth) {
    const isDir = e.type === 'dir';
    const unreachable = e.type === 'symlink' || e.type === 'other';
    const row = el('div', {
      class: `row ${isDir ? 'row-dir' : ''} ${this.current === path ? 'active' : ''}`, role: 'treeitem',
      'aria-level': depth + 1, 'aria-expanded': isDir ? String(this.expanded.has(path)) : null,
      'aria-selected': this.selected.has(path) ? 'true' : 'false',
    });
    row.style.setProperty('--depth', depth);
    if (!unreachable) {
      const cb = el('input', { type: 'checkbox', 'aria-label': `Select ${e.name}` });
      cb.checked = this.selected.has(path);
      cb.addEventListener('change', () => {
        if (cb.checked) this.selected.add(path); else this.selected.delete(path);
        row.setAttribute('aria-selected', String(cb.checked));
        this._updateZip();
      });
      row.append(cb);
    } else row.append(el('span', { class: 'twisty-spacer' }));
    if (isDir) {
      row.append(el('button', { class: 'twisty', type: 'button', 'aria-label': `${this.expanded.has(path) ? 'Collapse' : 'Expand'} ${e.name}`,
        'aria-expanded': String(this.expanded.has(path)), onclick: () => this.toggle(path) }, icon('chev')));
    } else row.append(el('span', { class: 'twisty-spacer' }));
    row.append(icon(isDir ? 'folder' : e.link || unreachable ? 'link' : 'file', 'row-icon'));
    if (unreachable) {
      const why = e.type === 'other' ? 'not a regular file' : e.outside ? `link to ${e.link} (outside /work)` : `broken link to ${e.link}`;
      row.append(el('span', { class: 'row-name disabled', title: why, text: `${e.name} → ${e.link ?? '?'}` }));
      row.append(el('span', { class: 'row-size', text: e.outside ? 'outside' : e.broken ? 'broken' : '' }));
    } else {
      row.append(el('button', { class: 'row-name', type: 'button', title: e.link ? `${path} → ${e.link}` : path,
        onclick: () => (isDir ? this.toggle(path) : this.open(path)) }, e.name));
      row.append(el('span', { class: 'row-size', text: isDir ? '' : fmtBytes(e.size) }));
    }
    return row;
  }

  /** The one selected path if it's a file (downloaded as itself, not zipped), else null. */
  _singleFile() {
    if (this.selected.size !== 1) return null;
    const [path] = this.selected;
    return this._entry(path)?.type === 'file' ? path : null;
  }

  _updateZip() {
    const n = this.selected.size;
    const one = this._singleFile();
    this.zipBtn.disabled = !this.sid || this.gone;
    this.zipBtn.querySelector('span').textContent = one ? 'Download' : n ? `Download ${n} as zip` : 'Download all';
    this.zipBtn.title = one ? `Download ${one.split('/').at(-1)}` : n ? 'Download the selected files and folders as one zip' : 'Download all of /work as a zip';
  }

  downloadSelected() {
    if (!this.sid) return;
    const one = this._singleFile();
    // One file: its name in the link too, as the viewer's link has (else a download that fails is
    // named after the URL, "file").
    if (one) download(api.fileUrl(this.sid, one, true), one.split('/').at(-1));
    else download(api.zipUrl(this.sid, [...this.selected]));
  }

  _renderViewerEmpty(msg) {
    const live = this.sid && !this.gone;
    this.viewer.replaceChildren(live ? el('p', { class: 'viewer-empty', text: msg ?? 'Pick a file to preview it here.' }) : '');
    this.root.querySelector('#files-refresh').disabled = !live;
    this.root.classList.toggle('has-file', false);
    this.root.classList.toggle('no-file', true);
  }

  closeViewer() {
    this.current = null;
    this._renderViewerEmpty();
    this.render();
  }

  /** Opens [path] in the viewer (expanding its folders in the tree). */
  async open(path, { keepScroll = false } = {}) {
    if (!this.sid || this.gone) return;
    const sid = this.sid;
    // Make sure the tree knows the file (and shows it).
    const parts = path.split('/');
    for (let i = 1; i < parts.length; i++) {
      const d = parts.slice(0, i).join('/');
      this.expanded.add(d);
      if (!this.dirs.has(d)) { try { this.dirs.set(d, (await api.list(sid, d)).entries ?? []); } catch { /* shown below */ } }
    }
    const scroll = keepScroll ? this.viewer.scrollTop : 0;
    this.current = path;
    const ent = this._entry(path);
    this.currentMtime = ent?.mtime;
    this.currentSize = ent?.size;
    this.render();
    const name = parts.at(-1);
    const head = el('div', { class: 'viewer-head' },
      el('button', { class: 'icon-btn viewer-back', type: 'button', 'aria-label': 'Back to the file list', onclick: () => this.closeViewer() }, icon('back')),
      el('span', { class: 'viewer-path', title: path }, el('bdi', { text: path })));
    // HTML opens as a page of the session's site (scripts run, its relative links work); other
    // files open as themselves, sandboxed.
    if (HTML.test(name) && !this.siteKey && this.sitePort) this.viewer.replaceChildren(spinner());
    const key = HTML.test(name) ? await this._siteKeyFor(sid) : null;
    if (sid !== this.sid || this.current !== path) return;
    const raw = key
      ? el('a', { class: 'btn btn-small', href: api.siteUrl(this.sitePort, key, path), target: '_blank', rel: 'noopener noreferrer',
        title: 'Open this page in a new tab, with its scripts and the folder’s other files (only this browser can open it)' }, 'Open in new tab')
      : el('a', { class: 'btn btn-small', href: api.fileUrl(sid, path), target: '_blank', rel: 'noopener noreferrer', title: 'Open the file itself in a new tab (sandboxed: scripts don’t run)' }, 'Open raw');
    const dl = el('a', { class: 'btn btn-small', href: api.fileUrl(sid, path, true), download: name, title: 'Download' }, icon('download'), el('span', { class: 'visually-hidden', text: 'Download' }));
    head.append(raw, dl);
    const body = el('div', { class: 'viewer-body' });
    this.viewer.classList.remove('filled');
    this.viewer.replaceChildren(head, body);
    if (!ent) { body.append(el('p', { class: 'viewer-note', text: 'This file isn’t in /work (any more).' })); return; }
    if (IMAGE.test(name)) {
      const img = el('img', { class: 'preview', src: `${api.fileUrl(sid, path)}&v=${ent.mtime ?? 0}`, alt: name });
      body.append(loadingWhile(img, 'load'), img);
      return;
    }
    if (ent.size > MAX_TEXT) {
      body.append(el('p', { class: 'viewer-note', text: `${fmtBytes(ent.size)}: too large to preview. Use Download.` }));
      return;
    }
    let file;
    const spin = spinner();
    body.append(spin);
    try { file = await api.fetchFile(sid, path); } catch (e) {
      if (sid !== this.sid || this.current !== path) return;
      spin.remove();
      body.append(el('p', { class: 'viewer-note', text: e instanceof ApiError ? `Couldn’t open it: ${e.message}` : String(e) }));
      return;
    }
    if (sid !== this.sid || this.current !== path) return;
    spin.remove();
    const textual = /^text\/|json|javascript|xml|svg/.test(file.type);
    if (!textual) {
      body.append(el('p', { class: 'viewer-note', text: `Binary file (${file.type.split(';')[0] || 'unknown type'}, ${fmtBytes(ent.size)}). Use Download.` }));
      return;
    }
    const text = file.text;
    const view = viewFor(name);
    if (view.kind === 'markdown' || view.kind === 'html') {
      // The preview first, its source a tap away. Each is made on first use; the
      // HTML frame (not lazily loaded: a lazy frame swapped in loaded late) has a spinner over it
      // until it has loaded.
      let makePreview;
      if (view.kind === 'markdown') {
        const dir = parts.slice(0, -1).join('/');
        makePreview = () => {
          const md = el('div', { class: 'md' }, renderMarkdown(text, { dir, urlFor: (p) => api.fileUrl(sid, p) }));
          md.addEventListener('click', (ev) => {
            const a = ev.target.closest('a[data-path]');
            if (a) { ev.preventDefault(); this.open(a.dataset.path); }
          });
          return md;
        };
      } else if (key) {
        makePreview = () => this._sitePreview(api.siteUrl(this.sitePort, key, path), name);
      } else {
        makePreview = () => {
          const frame = el('iframe', { sandbox: '', title: `Preview of ${name} (scripts disabled)`, src: `${api.fileUrl(sid, path)}&v=${ent.mtime ?? 0}` });
          return el('div', { class: 'preview-frame' }, loadingWhile(frame, 'load'), frame);
        };
      }
      // The toggle sits in the head, beside "Open in new tab"; the HTML preview and either
      // source fill the pane (the Markdown preview keeps its margins).
      const views = { preview: null, source: null };
      const make = (v) => (views[v] ??= v === 'preview' ? makePreview() : codeView(text, view.kind === 'html' ? 'xml' : 'markdown'));
      let showing = view.start;
      const show = () => {
        const fill = showing === 'preview' && view.kind === 'html';
        body.classList.toggle('fill', fill);
        body.classList.toggle('flush', showing === 'source');
        this.viewer.classList.toggle('filled', fill);
        body.replaceChildren(make(showing));
        if (fill && !key) body.prepend(el('p', { class: 'viewer-note', text: 'Previews run no scripts.' }));
      };
      const toggle = el('button', { class: 'btn btn-small viewer-toggle', type: 'button' }, toggleLabel(showing));
      toggle.addEventListener('click', () => {
        showing = showing === 'preview' ? 'source' : 'preview';
        toggle.textContent = toggleLabel(showing);
        show();
      });
      head.insertBefore(toggle, raw);
      show();
    } else {
      body.classList.add('flush');
      body.append(codeView(text, languageFor(path)));
    }
    if (keepScroll) this.viewer.scrollTop = scroll;
  }

  /**
   * An HTML file's preview: its page of the session's site in a frame ([url], the site port), so
   * its CSS, images, scripts and storage work. The site port has its own certificate exception in
   * Firefox (per host and port): until it's accepted the frame would stay blank, so the port is
   * checked first, and a card says what to do (once: it's remembered when it works).
   */
  _sitePreview(url, name) {
    const box = el('div', { class: 'preview-frame' }, spinner());
    const show = async () => {
      box.replaceChildren(spinner());
      if (!(await api.siteReachable(this.sitePort))) {
        box.replaceChildren(el('div', { class: 'site-cert', role: 'status' },
          el('p', { text: 'To preview sites here, open the site port once and accept its certificate.' }),
          el('p', { class: 'site-cert-actions' },
            el('a', { class: 'btn btn-small btn-primary', href: url, target: '_blank', rel: 'noopener noreferrer' }, 'Open the site port'),
            el('button', { class: 'btn btn-small', type: 'button', onclick: show }, 'Try again'))));
        // Back from accepting it in the other tab: try again by itself.
        window.addEventListener('focus', () => { if (box.isConnected && box.querySelector('.site-cert')) show(); }, { once: true });
        return;
      }
      const frame = el('iframe', { sandbox: SITE_SANDBOX, title: `Preview of ${name}`, src: url });
      box.replaceChildren(loadingWhile(frame, 'load'), frame);
    };
    show();
    return box;
  }
}

/** A spinner for content that's on its way (big images and pages showed blank). */
function spinner() {
  return el('div', { class: 'viewer-loading', role: 'status', 'aria-label': 'Loading' }, el('span', { class: 'spinner' }));
}

/** A spinner that goes away when [target] fires [event] (or fails to load). */
function loadingWhile(target, event) {
  const s = spinner();
  const done = () => s.remove();
  target.addEventListener(event, done, { once: true });
  target.addEventListener('error', done, { once: true });
  // Already there (from the cache, before the listener).
  if (target instanceof HTMLImageElement && target.complete && target.naturalWidth) queueMicrotask(done);
  return s;
}

/** Code with line numbers (a gutter beside the highlighted source). */
function codeView(text, lang) {
  const lines = text.endsWith('\n') ? text.slice(0, -1).split('\n') : text.split('\n');
  const gutter = el('pre', { class: 'gutter', 'aria-hidden': 'true', text: lines.map((_, i) => i + 1).join('\n') });
  const code = el('code', { class: lang ? `hljs language-${lang}` : '' });
  // highlight() escapes its input: only hljs's own spans end up in this HTML.
  code.innerHTML = text.length <= MAX_HIGHLIGHT ? highlight(text, lang) : highlight(text, null);
  return el('div', { class: 'code' }, gutter, el('pre', { class: 'src' }, code));
}

/** Starts a download of [url] (same origin: the browser sends the pairing cookie), as [name] if given. */
export function download(url, name = '') {
  const a = el('a', { href: url, download: name });
  document.body.append(a);
  a.click();
  a.remove();
}

/**
 * Makes [n] (inline code, or a Markdown link kept aside as data-ref) a link to [path] ([kind]:
 * 'file' or 'dir'), or plain again if [path] is null.
 */
function linkNode(n, path, kind) {
  if (n.tagName === 'A') {
    if (path) {
      n.setAttribute('href', '#');
      n.dataset.path = path;
      n.dataset.kind = kind;
      n.classList.add('path-link');
      n.title = `Open ${path}`;
    } else if (n.classList.contains('path-link')) {
      n.removeAttribute('href');
      n.removeAttribute('title');
      n.classList.remove('path-link');
    }
    return;
  }
  let wrap = n.parentElement?.classList.contains('path-wrap') ? n.parentElement : null;
  if (!path) { wrap?.replaceWith(n); return; }
  if (!wrap) {
    wrap = el('a', { class: 'path-link path-wrap', href: '#' });
    n.replaceWith(wrap);
    wrap.append(n);
  }
  wrap.dataset.path = path;
  wrap.dataset.kind = kind;
  wrap.title = `Open ${path}`;
}
