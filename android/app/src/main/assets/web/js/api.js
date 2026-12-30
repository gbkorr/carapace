// The Carapace HTTP API (android/README.md). Auth is the pairing cookie the browser sends itself.

export class ApiError extends Error {
  constructor(status, message, code = null, data = null) {
    super(message);
    this.status = status;
    /** The server's `code` (slash_command, model_not_allowed, model_disabled, usage_limit…), if any. */
    this.code = code;
    /** The whole JSON answer (a usage refusal carries `usage`). */
    this.data = data;
  }
}

let onUnauthorized = () => {};
/** Called on any 401 (the device isn't paired). */
export function setUnauthorizedHandler(fn) { onUnauthorized = fn; }

async function call(method, path, body) {
  const opts = { method, headers: {}, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  let r;
  try {
    r = await fetch(path, opts);
  } catch (e) {
    throw new ApiError(0, 'Can’t reach the Carapace server.');
  }
  let data = null;
  const text = await r.text();
  try { data = text ? JSON.parse(text) : null; } catch { data = null; }
  if (r.status === 401) onUnauthorized();
  if (!r.ok) throw new ApiError(r.status, data?.error ?? (text || r.statusText), data?.code ?? null, data);
  return data;
}

const enc = encodeURIComponent;
const sp = (id) => `/api/sessions/${enc(id)}`;

/** Site ports this page has reached (api.siteReachable). */
const siteChecked = new Set();

export const api = {
  whoami: () => call('GET', '/api/whoami'),
  /** The plan's 5-hour and weekly windows, this browser's use and share. */
  usage: () => call('GET', '/api/usage'),
  sessions: () => call('GET', '/api/sessions').then((d) => d.sessions ?? []),
  /** The models the owner allows (the new-conversation pickers). */
  models: () => call('GET', '/api/models'),
  /**
   * A title (a resumed conversation's) instead of the server's own from the first prompt; the
   * model and effort (null: the server's defaults).
   */
  createSession: (title, model = null, effort = null) => call('POST', '/api/sessions', {
    ...(title ? { title } : {}), ...(model ? { model } : {}), ...(effort ? { effort } : {}),
  }),
  session: (id) => call('GET', sp(id)),
  deleteSession: (id) => call('DELETE', sp(id)),
  prompt: (id, text) => call('POST', `${sp(id)}/prompt`, { text }),
  interrupt: (id) => call('POST', `${sp(id)}/interrupt`),
  list: (id, path) => call('GET', `${sp(id)}/files?path=${enc(path)}`),
  fileUrl: (id, path, download = false) => `${sp(id)}/file?path=${enc(path)}${download ? '&download=1' : ''}`,
  zipUrl: (id, paths) => `${sp(id)}/zip?${paths.map((p) => `path=${enc(p)}`).join('&')}`,
  wsUrl: (id) => `${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}${sp(id)}/ws`,
  /**
   * A file of /work as a web page on the site port (the session's /work served
   * whole, so relative links work, scripts run; only this browser may open it). [key]: the
   * session's `siteKey`.
   */
  siteUrl: (port, key, path) => `${location.protocol}//${location.hostname}:${port}/${enc(key)}/${path.split('/').map(enc).join('/')}`,
  /**
   * Whether this browser will load the site port, before a page of it is framed: a no-cors
   * fetch of its root (any answer, opaque, will do) rejects when the browser refuses the port's
   * certificate (Firefox keeps an exception per host and port, so 8642's doesn't cover it; its
   * frame would just stay blank) or can't reach it. Plain HTTP has no certificate: always.
   * Remembered once it worked (for this page's life).
   */
  async siteReachable(port) {
    if (location.protocol !== 'https:' || siteChecked.has(port)) return true;
    try {
      await fetch(`https://${location.hostname}:${port}/`, { mode: 'no-cors', credentials: 'omit', cache: 'no-store', signal: AbortSignal.timeout(8000) });
    } catch { return false; }
    siteChecked.add(port);
    return true;
  },

  /**
   * A file's text, with its content type. Revalidated with the server (ETag: a 304 while it's
   * unchanged), not fetched anew each time.
   */
  async fetchFile(id, path) {
    let r;
    try {
      r = await fetch(api.fileUrl(id, path), { credentials: 'same-origin', cache: 'no-cache' });
    } catch {
      throw new ApiError(0, 'Can’t reach the Carapace server.');
    }
    if (r.status === 401) onUnauthorized();
    if (!r.ok) {
      let msg = r.statusText;
      try { msg = (await r.json()).error ?? msg; } catch { /* not JSON */ }
      throw new ApiError(r.status, msg);
    }
    const type = r.headers.get('Content-Type') ?? '';
    // Binary files aren't read here (the viewer only says what they are).
    const textual = /^text\/|json|javascript|xml|svg/.test(type);
    if (!textual) r.body?.cancel().catch(() => {});
    return { type, text: textual ? await r.text() : null };
  },

  /**
   * Uploads [files] (File objects; `name` may contain '/') into [dir] of /work, reporting
   * progress (0..1). Resolves to the server's `files` list.
   */
  upload(id, dir, files, onProgress = () => {}) {
    return new Promise((resolve, reject) => {
      const form = new FormData();
      for (const f of files) form.append('file', f, f.uploadName ?? f.name);
      const xhr = new XMLHttpRequest();
      xhr.open('POST', `${sp(id)}/files?path=${enc(dir)}`);
      xhr.upload.onprogress = (e) => { if (e.lengthComputable) onProgress(e.loaded / e.total); };
      xhr.onload = () => {
        let data = null;
        try { data = JSON.parse(xhr.responseText); } catch { /* ignore */ }
        if (xhr.status === 401) onUnauthorized();
        if (xhr.status >= 200 && xhr.status < 300) resolve(data?.files ?? []);
        else reject(new ApiError(xhr.status, data?.error ?? `upload failed (${xhr.status})`));
      };
      xhr.onerror = () => reject(new ApiError(0, 'Upload failed: can’t reach the Carapace server.'));
      xhr.send(form);
    });
  },
};
