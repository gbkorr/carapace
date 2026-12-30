// Pure: GET /api/admin/stats (+ the sessions list, for their status) → what the stats section draws
// (node --test tests/web/admin.test.mjs). Records: android/README.md → Stats.

const HOUR = 3600e3;
const DAY = 24 * HOUR;

export const RANGES = [
  { id: '24h', label: '24 hours', ms: DAY },
  { id: '7d', label: '7 days', ms: 7 * DAY },
  { id: '30d', label: '30 days', ms: 30 * DAY },
  { id: 'all', label: 'All', ms: null },
];

/** The `since` to ask the server for (0 = everything). */
export function sinceFor(rangeId, now) {
  const r = RANGES.find((x) => x.id === rangeId) ?? RANGES[1];
  return r.ms == null ? 0 : now - r.ms;
}

function startOfHour(t) { const d = new Date(t); d.setMinutes(0, 0, 0); return d.getTime(); }
function startOfDay(t) { const d = new Date(t); d.setHours(0, 0, 0, 0); return d.getTime(); }
function addDays(t, n) { const d = new Date(t); d.setDate(d.getDate() + n); return d.getTime(); }

/** Bucket edges covering [from, to]: hours (≤ 2 days), days (≤ 90 days) or weeks; local time. */
export function buckets(from, to) {
  const span = to - from;
  const out = [];
  if (span <= 2 * DAY) {
    for (let t = startOfHour(from); t < to; t += HOUR) out.push({ t0: t, t1: t + HOUR, unit: 'hour' });
  } else {
    const step = span <= 90 * DAY ? 1 : 7;
    for (let t = startOfDay(from); t < to; t = addDays(t, step)) out.push({ t0: t, t1: addDays(t, step), unit: step === 1 ? 'day' : 'week' });
  }
  return out;
}

const tok = (t, k) => Number(t?.tokens?.[k]) || 0;

/**
 * stats: the API's {turns, sessions, connections, openConnections}; sessions: GET
 * /api/admin/sessions's list (for titles); rangeId; now (ms); resolve: alias → model id (costByModel).
 */
export function model(stats, sessions, rangeId, now, resolve = (v) => v) {
  const turns = (stats?.turns ?? []).filter((t) => Number.isFinite(t.start));
  const created = (stats?.sessions ?? []).filter((s) => s.event === 'created');
  const closed = (stats?.connections ?? []).filter((c) => c.event !== 'pair' && Number.isFinite(c.connected));
  const open = (stats?.openConnections ?? []).filter((c) => Number.isFinite(c.connected));
  const pairs = (stats?.connections ?? []).filter((c) => c.event === 'pair');

  const range = RANGES.find((x) => x.id === rangeId) ?? RANGES[1];
  let from = range.ms == null ? null : now - range.ms;
  if (from == null) {
    const times = [...turns.map((t) => t.start), ...closed.map((c) => c.connected), ...open.map((c) => c.connected),
      ...created.map((s) => s.time)].filter(Number.isFinite);
    from = times.length ? Math.min(...times) : now - 7 * DAY;
    from = Math.min(from, now - DAY);
  }
  const to = now;

  // ---- totals and buckets ----
  const inRange = turns.filter((t) => t.start >= from && t.start <= to);
  const bs = buckets(from, to).map((b) => ({ ...b, turns: 0, costUsd: 0, tokensIn: 0, tokensOut: 0 }));
  for (const t of inRange) {
    const b = bs.find((x) => t.start >= x.t0 && t.start < x.t1);
    if (!b) continue;
    b.turns += t.unprompted ? 0 : 1;
    b.costUsd += Number(t.costUsd) || 0;
    b.tokensIn += tok(t, 'input') + tok(t, 'cacheRead') + tok(t, 'cacheCreation');
    b.tokensOut += tok(t, 'output');
  }

  // ---- connections: one row per client, merged spans ----
  const spans = [
    ...closed.map((c) => ({ client: c.client, remote: c.remote, session: c.session, t0: c.connected, t1: c.disconnected ?? c.connected, open: false })),
    ...open.map((c) => ({ client: c.client, remote: c.remote, session: c.session, t0: c.connected, t1: now, open: true })),
  ].filter((s) => s.t1 >= from && s.t0 <= to);
  const byClient = new Map();
  for (const s of spans) {
    const key = s.client ?? '?';
    if (!byClient.has(key)) byClient.set(key, { client: key, remote: s.remote, raw: [], lastSeen: 0, totalMs: 0, connections: 0, open: 0 });
    const row = byClient.get(key);
    row.raw.push(s);
    if (s.t1 >= row.lastSeen) { row.lastSeen = s.t1; row.remote = s.remote ?? row.remote; }
    row.connections++;
    if (s.open) row.open++;
  }
  const mergeGap = (to - from) / 600; // about a pixel on a wide chart
  for (const row of byClient.values()) {
    row.raw.sort((a, b) => a.t0 - b.t0);
    const merged = [];
    for (const s of row.raw) {
      const t0 = Math.max(s.t0, from);
      const last = merged[merged.length - 1];
      if (last && t0 <= last.t1 + mergeGap) {
        last.t1 = Math.max(last.t1, s.t1);
        last.count++;
        last.open ||= s.open;
        if (s.session) last.sessions.add(s.session);
      } else {
        merged.push({ t0, t1: s.t1, count: 1, open: s.open, sessions: new Set(s.session ? [s.session] : []) });
      }
    }
    row.spans = merged.map((m) => ({ t0: m.t0, t1: m.t1, count: m.count, open: m.open, sessions: m.sessions.size }));
    // Time connected: the union of the spans (several tabs at once count once).
    row.totalMs = row.spans.reduce((a, m) => a + (m.t1 - m.t0), 0);
    row.paired = pairs.filter((p) => p.client === row.client).map((p) => p.time).sort((a, b) => b - a)[0] ?? null;
    delete row.raw;
  }
  const clients = [...byClient.values()].sort((a, b) => b.lastSeen - a.lastSeen);

  // ---- per session ----
  // Its browser's address (the Session column shows the IP): the most recent
  // connection to the session (an open one first), else the turn's browser's latest address.
  const latest = (pick) => {
    const m = new Map();
    for (const c of [...closed, ...open.map((o) => ({ ...o, connected: Infinity }))]) {
      const k = pick(c);
      if (k != null && c.remote && !(m.get(k)?.connected >= c.connected)) m.set(k, c);
    }
    return m;
  };
  const bySession = latest((c) => c.session);
  const byBrowser = latest((c) => c.client);
  const titles = new Map((sessions ?? []).map((s) => [s.id, s]));
  const per = new Map();
  for (const t of inRange) {
    if (!per.has(t.session)) {
      const live = titles.get(t.session);
      const remote = bySession.get(t.session)?.remote ?? byBrowser.get(t.client)?.remote ?? null;
      // Running: a turn in progress (or waiting for a slot) in it now, from the sessions list's status.
      const running = live?.status === 'running' || live?.status === 'queued';
      per.set(t.session, { session: t.session, title: live?.title ?? null, running, client: t.client, remote,
        turns: 0, costUsd: 0, tokensIn: 0, tokensOut: 0, last: 0, model: live?.model ?? null, effort: live?.effort ?? null });
    }
    const p = per.get(t.session);
    // The turn records carry the session's model and effort (the effort can drop later, so the latest wins).
    if (t.model && t.start + (Number(t.durationMs) || 0) >= p.last) { p.model = t.model; p.effort = t.effort ?? null; }
    p.turns += t.unprompted ? 0 : 1;
    p.costUsd += Number(t.costUsd) || 0;
    p.tokensIn += tok(t, 'input') + tok(t, 'cacheRead') + tok(t, 'cacheCreation');
    p.tokensOut += tok(t, 'output');
    p.last = Math.max(p.last, t.start + (Number(t.durationMs) || 0));
  }
  const perSession = [...per.values()].sort((a, b) => b.costUsd - a.costUsd || b.last - a.last);

  const totals = {
    turns: bs.reduce((a, b) => a + b.turns, 0),
    costUsd: bs.reduce((a, b) => a + b.costUsd, 0),
    tokensIn: bs.reduce((a, b) => a + b.tokensIn, 0),
    tokensOut: bs.reduce((a, b) => a + b.tokensOut, 0),
    sessionsCreated: created.filter((s) => s.time >= from && s.time <= to).length,
    connections: spans.length,
    connectedMs: clients.reduce((a, c) => a + c.totalMs, 0),
    clients: clients.length,
    errors: inRange.filter((t) => t.isError && !String(t.terminalReason ?? '').startsWith('aborted')).length,
  };
  return { from, to, buckets: bs, clients, perSession, totals,
    usage: usageSteps(stats?.usage, from, to), byModel: costByModel(turns, from, to, 6, resolve) };
}

/** Round "nice" axis ticks from 0 to at least max: 0, 1, 2, 5 × 10^n steps. */
export function niceTicks(max, count = 4) {
  if (!(max > 0)) return [0, 1];
  const raw = max / count;
  const mag = 10 ** Math.floor(Math.log10(raw));
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((s) => s >= raw);
  const out = [];
  for (let v = 0; v < max + step * 0.999; v += step) out.push(Number(v.toPrecision(12)));
  return out;
}

/** Time ticks for an axis over [from, to]: hours (every 3/6), days, or weeks; local time. */
export function timeTicks(from, to, max = 6) {
  const span = to - from;
  const steps = [HOUR, 3 * HOUR, 6 * HOUR, 12 * HOUR, DAY, 2 * DAY, 7 * DAY, 14 * DAY, 30 * DAY, 91 * DAY];
  const step = steps.find((s) => span / s <= max) ?? 182 * DAY;
  const out = [];
  let t;
  if (step < DAY) {
    t = startOfHour(from);
    while (t < from || new Date(t).getHours() % (step / HOUR) !== 0) t += HOUR;
  } else {
    t = startOfDay(from);
    if (t < from) t = addDays(t, 1);
  }
  for (; t <= to; t = step < DAY ? t + step : addDays(t, Math.round(step / DAY))) out.push({ t, unit: step < DAY ? 'hour' : 'day' });
  return out;
}

/**
 * The plan's usage over [from, to] from the stats' `usage` records (android/README.md → Stats:
 * {time, five, fiveResetsAt, week, weekResetsAt}, written when a reading changes; the first may
 * be from before the range: the level it starts at). Per window, steps {t0, t1, v} (percent):
 * a reading holds until the next one, or drops to 0 at its window's reset if that comes first
 * (the reset itself needs no reading). Nothing before the first reading.
 */
export function usageSteps(records, from, to) {
  const rs = (records ?? []).filter((r) => Number.isFinite(r.time)).sort((a, b) => a.time - b.time);
  const series = (val, reset) => {
    const out = [];
    const push = (t0, t1, v) => {
      const a = Math.max(t0, from), b = Math.min(t1, to);
      if (b <= a) return;
      const last = out[out.length - 1];
      if (last && last.v === v && last.t1 === a) last.t1 = b;
      else out.push({ t0: a, t1: b, v });
    };
    const withValue = rs.filter((r) => Number.isFinite(r[val]));
    withValue.forEach((r, i) => {
      const end = i + 1 < withValue.length ? withValue[i + 1].time : to;
      const rst = Number(r[reset]) || 0;
      if (rst > r.time && rst < end) { push(r.time, rst, r[val]); push(rst, end, 0); } else push(r.time, end, r[val]);
    });
    return out;
  };
  return { five: series('five', 'fiveResetsAt'), week: series('week', 'weekResetsAt') };
}

/** The steps' value at [t] (null outside them). */
export function stepAt(steps, t) {
  const s = steps.find((x) => t >= x.t0 && t < x.t1) ?? (steps.length && t === steps[steps.length - 1].t1 ? steps[steps.length - 1] : null);
  return s ? s.v : null;
}

const FAMILY_ORDER = ['fable', 'opus', 'sonnet', 'haiku'];

/** "Opus 5.6" from "claude-opus-5-6", "Haiku 4.5" from "claude-haiku-4-5-20251001"; an alias ("opus") → "Opus"; else as given. */
export function modelLabel(id) {
  const s = String(id ?? '');
  const m = /^claude-([a-z]+)-(\d+)(?:-(\d{1,2}))?(?:-\d{8})?$/.exec(s);
  const cap = (f) => f.charAt(0).toUpperCase() + f.slice(1);
  if (m) return `${cap(m[1])} ${m[2]}${m[3] != null ? `.${m[3]}` : ''}`;
  if (/^[a-z]+$/.test(s)) return cap(s);
  return s || 'unknown';
}

/** Sort key for models: family order (Fable, Opus, Sonnet, Haiku, others), newer versions first. */
function modelOrder(label) {
  const [fam, ver] = label.split(' ');
  const f = FAMILY_ORDER.indexOf(fam.toLowerCase());
  return [f < 0 ? FAMILY_ORDER.length : f, fam, -(Number(ver) || 0)];
}

/**
 * Cost-equivalent per model over [from, to] (the turns' `modelUsage[id].costUSD`, this turn's per
 * model, so a sub-agent on another model counts to it; a turn without it counts to its `model`).
 * [{label, costUsd, share (0–1)}], in a fixed order (family, then newer first) so colours follow
 * the model, not its rank; at most [max] slices, the rest as "Other". [resolve] maps an alias
 * ("opus", a turn's `model`) to the id it ran as (the catalog's `resolvedModel`), so both name one model.
 */
export function costByModel(turns, from, to, max = 6, resolve = (v) => v) {
  const by = new Map();
  for (const t of turns ?? []) {
    if (!(t.start >= from && t.start <= to)) continue;
    const mu = t.modelUsage && typeof t.modelUsage === 'object' ? Object.entries(t.modelUsage) : [];
    const parts = mu.map(([id, u]) => [id, Number(u?.costUSD) || 0]).filter(([, c]) => c > 0);
    if (!parts.length && (Number(t.costUsd) || 0) > 0) parts.push([resolve(t.model) ?? t.model ?? 'unknown', Number(t.costUsd)]);
    for (const [id, c] of parts) {
      const label = modelLabel(id);
      by.set(label, (by.get(label) ?? 0) + c);
    }
  }
  const total = [...by.values()].reduce((a, b) => a + b, 0);
  let rows = [...by.entries()].map(([label, costUsd]) => ({ label, costUsd }));
  if (rows.length > max) {
    const keep = new Set([...rows].sort((a, b) => b.costUsd - a.costUsd).slice(0, max - 1).map((r) => r.label));
    const other = rows.filter((r) => !keep.has(r.label)).reduce((a, r) => a + r.costUsd, 0);
    rows = rows.filter((r) => keep.has(r.label));
    rows.sort((a, b) => cmp(modelOrder(a.label), modelOrder(b.label)));
    rows.push({ label: 'Other', costUsd: other });
  } else rows.sort((a, b) => cmp(modelOrder(a.label), modelOrder(b.label)));
  return rows.map((r) => ({ ...r, share: total > 0 ? r.costUsd / total : 0 }));
}

function cmp(a, b) {
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return a[i] < b[i] ? -1 : 1;
  return 0;
}
