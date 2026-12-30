// Conversations in localStorage: a compact form (prompts, final assistant text, tool-call
// summaries, stats), never raw partial events. Sizes are capped, the oldest conversations are
// pruned to stay inside a budget, and a full quota never throws. The storage is injectable, so
// this runs under `node --test`.
//
// Keys: carapace.v1.index → [{id, title, updated, sessionId, expired, turns}] (newest first)
//       carapace.v1.c.<id> → a compact conversation (see reduce.js for the shape)
//       carapace.v1.prefs  → {…}

import { cap } from './tools.js';

const PREFIX = 'carapace.v1.';
const INDEX = PREFIX + 'index';
const CONV = PREFIX + 'c.';

export const LIMITS = {
  text: 20000, // an assistant text item
  thinking: 2000,
  toolInput: 2000, // JSON of a tool's input
  toolResult: 2000,
  patchLines: 200,
  prompt: 20000,
  conversation: 400000, // characters of one stored conversation
  total: 3500000, // all conversations together (localStorage is ~5 M UTF-16 units per origin)
  turns: 500,
};

function capInput(input, max) {
  let s;
  try { s = JSON.stringify(input ?? {}); } catch { return {}; }
  if (s.length <= max) return input ?? {};
  // Keep the fields the card summary uses, shortened; drop the rest.
  const out = { _truncated: true };
  for (const [k, v] of Object.entries(input)) {
    if (typeof v === 'string') out[k] = v.length > 500 ? v.slice(0, 500) + '…' : v;
    else if (typeof v === 'number' || typeof v === 'boolean') out[k] = v;
  }
  return out;
}

function compactItem(it, lim) {
  switch (it.k) {
    case 'text': return { k: 'text', text: cap(it.text, lim.text), ...(it.cut ? { cut: true } : {}) };
    case 'thinking': return { k: 'thinking', text: cap(it.text, lim.thinking) };
    case 'note': return it.tone ? { k: 'note', tone: it.tone, text: cap(it.text, 500) } : { k: 'note', text: cap(it.text, 500) };
    case 'error': return { k: 'error', text: cap(it.text, 2000), ...(it.detail ? { detail: cap(it.detail, 1000) } : {}) };
    case 'tool': {
      const o = { k: 'tool', id: it.id, name: it.name, input: capInput(it.input, lim.toolInput),
        result: it.result == null ? null : cap(it.result, lim.toolResult), isError: !!it.isError };
      if (Array.isArray(it.patch)) {
        let left = lim.patchLines;
        o.patch = [];
        for (const h of it.patch) {
          if (left <= 0) break;
          const lines = (h.lines ?? []).slice(0, left);
          left -= lines.length;
          o.patch.push({ oldStart: h.oldStart, oldLines: h.oldLines, newStart: h.newStart, newLines: h.newLines, lines });
        }
      }
      if (Array.isArray(it.sub) && it.sub.length) {
        // A sub-agent's transcript: its items, smaller (texts and results to a fifth).
        const small = { ...lim, text: Math.ceil(lim.text / 5), toolResult: Math.ceil(lim.toolResult / 4), toolInput: 300 };
        o.sub = it.sub.slice(0, 100).map((x) => (x.k ? compactItem(x, small) : { k: 'tool', id: null, name: x.name, input: capInput(x.input, 300), result: null, isError: false }))
          .filter(Boolean);
      }
      if (it.task) {
        // A sub-agent still running when stored is shown as ended after a reload unless the session says otherwise.
        o.task = { id: it.task.id ?? null, bg: !!it.task.bg, status: it.task.status ?? 'completed',
          ...(it.task.usage ? { usage: { total_tokens: it.task.usage.total_tokens ?? null, tool_uses: it.task.usage.tool_uses ?? null, duration_ms: it.task.usage.duration_ms ?? null } } : {}) };
      }
      return o;
    }
    case 'report': return { k: 'report', toolUseId: it.toolUseId, description: cap(it.description, 300), status: it.status ?? 'completed',
      summary: cap(it.summary, lim.text) };
    default: return null;
  }
}

/** The stored form of [conv] (no live state, no streaming partials, no unconfirmed prompts). */
export function compact(conv, lim = LIMITS) {
  const turns = conv.turns.filter((t) => !t.pending && !t.refused).slice(-lim.turns).map((t) => ({
    sid: t.sid, n: t.n, prompt: cap(t.prompt, lim.prompt), ...(t.context ? { context: true } : {}),
    t0: t.t0, t1: t.t1, done: !!t.done, ...(t.cancelled ? { cancelled: true } : {}),
    stats: t.stats ?? null, model: t.model ?? null, ...(t.unprompted ? { unprompted: true } : {}),
    items: t.items.map((i) => compactItem(i, lim)).filter(Boolean),
  }));
  const out = {
    v: 1, id: conv.id, title: conv.title, created: conv.created, updated: conv.updated,
    sessionId: conv.sessionId, sessions: conv.sessions ?? [], expired: !!conv.expired,
    needsContext: !!conv.needsContext, lastSeq: conv.lastSeq ?? 0, seqSid: conv.seqSid ?? null,
    model: conv.model ?? null, effort: conv.effort ?? null, modelName: conv.modelName ?? null,
    ...(conv.context?.tokens != null ? { context: { tokens: conv.context.tokens, window: conv.context.window ?? null } } : {}),
    queue: (conv.queue ?? []).map((q) => ({ id: q.id, text: cap(q.text, lim.prompt) })),
    turns,
  };
  if (conv.turns.length > lim.turns) out.dropped = (conv.dropped ?? 0) + conv.turns.length - lim.turns;
  else if (conv.dropped) out.dropped = conv.dropped;
  return shrink(out, lim);
}

/** Makes a stored conversation fit LIMITS.conversation: shorter texts first, then fewer turns. */
function shrink(c, lim) {
  let s = JSON.stringify(c);
  if (s.length <= lim.conversation) return c;
  const tighter = { ...lim, text: 4000, thinking: 300, toolInput: 500, toolResult: 300, patchLines: 40, prompt: 4000 };
  c = { ...c, turns: c.turns.map((t) => ({ ...t, prompt: cap(t.prompt, tighter.prompt), items: t.items.map((i) => compactItem(i, tighter)).filter(Boolean) })) };
  s = JSON.stringify(c);
  while (s.length > lim.conversation && c.turns.length > 1) {
    const drop = Math.max(1, Math.ceil(c.turns.length / 10));
    c = { ...c, turns: c.turns.slice(drop), dropped: (c.dropped ?? 0) + drop };
    s = JSON.stringify(c);
  }
  return c;
}

function isQuota(e) {
  return e && (e.name === 'QuotaExceededError' || e.name === 'NS_ERROR_DOM_QUOTA_REACHED' || e.code === 22 || e.code === 1014);
}

export class Store {
  constructor(storage, lim = LIMITS) {
    this.s = storage;
    this.lim = lim;
  }

  _get(key) {
    try { const v = this.s.getItem(key); return v == null ? null : JSON.parse(v); } catch { return null; }
  }

  /** Writes [value]; on a full quota, prunes the oldest conversations (never [keep]) and retries. */
  _put(key, value, keep) {
    const text = typeof value === 'string' ? value : JSON.stringify(value);
    for (let attempt = 0; attempt < 50; attempt++) {
      try { this.s.setItem(key, text); return true; } catch (e) {
        if (!isQuota(e) || !this._pruneOne(keep)) return false;
      }
    }
    return false;
  }

  list() {
    const idx = this._get(INDEX);
    return Array.isArray(idx) ? idx : [];
  }

  load(id) {
    const c = this._get(CONV + id);
    return c && c.id === id ? c : null;
  }

  /** Saves [conv]; false if it couldn't be stored (the quota, even after pruning). */
  save(conv) {
    const c = compact(conv, this.lim);
    const text = JSON.stringify(c);
    this._fitBudget(text.length, c.id);
    if (!this._put(CONV + c.id, text, c.id)) return false;
    const entry = { id: c.id, title: c.title, updated: c.updated, sessionId: c.sessionId, expired: c.expired, turns: c.turns.length };
    const idx = [entry, ...this.list().filter((e) => e.id !== c.id)].sort((a, b) => b.updated - a.updated);
    return this._put(INDEX, idx, c.id);
  }

  remove(id) {
    try { this.s.removeItem(CONV + id); } catch { /* ignore */ }
    this._put(INDEX, this.list().filter((e) => e.id !== id));
  }

  /** Marks conversations expired (sessions the server no longer has). */
  markExpired(ids) {
    const set = new Set(ids);
    let changed = false;
    const idx = this.list().map((e) => {
      if (!set.has(e.id) || e.expired) return e;
      changed = true;
      const c = this.load(e.id);
      if (c) { c.expired = true; this._put(CONV + e.id, c, e.id); }
      return { ...e, expired: true };
    });
    if (changed) this._put(INDEX, idx);
  }

  /** Characters used by Carapace's conversations. */
  usage() {
    let n = 0;
    for (const e of this.list()) {
      try { n += (this.s.getItem(CONV + e.id) ?? '').length; } catch { /* ignore */ }
    }
    return n;
  }

  /** Prunes the oldest conversations until [incoming] more characters fit LIMITS.total. */
  _fitBudget(incoming, keep) {
    let current = 0;
    for (const e of this.list()) if (e.id !== keep) current += (this.s.getItem(CONV + e.id) ?? '').length;
    while (current + incoming > this.lim.total) {
      const victim = this._oldest(keep);
      if (!victim) break;
      current -= (this.s.getItem(CONV + victim.id) ?? '').length;
      this.remove(victim.id);
    }
  }

  _oldest(keep) {
    const idx = this.list().filter((e) => e.id !== keep);
    return idx.length ? idx.reduce((a, b) => (a.updated <= b.updated ? a : b)) : null;
  }

  _pruneOne(keep) {
    const v = this._oldest(keep);
    if (!v) return false;
    this.remove(v.id);
    return true;
  }

  prefs() { return this._get(PREFIX + 'prefs') ?? {}; }
  setPrefs(p) { this._put(PREFIX + 'prefs', p); }
}
