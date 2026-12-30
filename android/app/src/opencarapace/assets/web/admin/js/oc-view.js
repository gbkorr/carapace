// OpenCarapace's admin page: the account card (OpenRouter's sign-in), the
// OpenRouter allowlist's rows and token counts instead of plan usage. There's
// no account toggle: OpenCode's free models are always offered, and signing in to
// OpenRouter adds the allowlist to them. Pure (node --test, tests/web/admin.test.mjs); oc.js puts it on the page.

/**
 * The account card and the Models card's OpenRouter part. status: GET /api/admin/status ({signedIn,
 * auth, openrouter: {state, message, url}}). → {pool (OpenRouter's models are offered: signed in,
 * the key not refused), title, state: in|out|rejected|waiting, detail, signIn: label or null,
 * signOut, cancel, note, hint (the Models card's OpenRouter part, when it's off)}.
 */
export function accountView(status) {
  const or = status?.openrouter ?? {};
  const signedIn = !!status?.signedIn;
  const rejected = signedIn && !!status?.auth?.rejected;
  const v = { pool: signedIn && !rejected, signOut: signedIn, cancel: false, detail: '', note: '', hint: null };
  if (or.state === 'waiting' || or.state === 'exchanging') {
    Object.assign(v, { state: 'waiting', title: or.state === 'exchanging' ? 'Getting the key from OpenRouter…' : 'Waiting for OpenRouter…',
      detail: 'Sign in on OpenRouter’s page in the browser and allow access; it comes back here by itself.', signIn: null, cancel: true });
  } else if (rejected) {
    Object.assign(v, { state: 'rejected', title: 'OpenRouter refused the saved key — sign in again',
      detail: status.auth.message ? `OpenRouter said: ${status.auth.message}` : '', signIn: 'Sign in again' });
  } else if (signedIn) {
    Object.assign(v, { state: 'in', title: 'Signed in to OpenRouter', detail: 'The OpenRouter models you allow (Models) are offered beside OpenCode’s.', signIn: 'Sign in again' });
  } else {
    Object.assign(v, { state: 'out', title: 'Not signed in to OpenRouter',
      detail: 'OpenCode’s own models need no sign-in. Sign in to OpenRouter to offer its models too: a separate, larger quota.', signIn: 'Sign in with OpenRouter' });
  }
  if (or.state === 'failed' && or.message) v.note = or.message;
  else if (or.state === 'success' && signedIn) v.note = 'Signed in. OpenRouter’s models are offered from now on.';
  if (!v.pool) v.hint = rejected ? 'OpenRouter refused the saved key, so its models aren’t offered: ' : 'To offer OpenRouter’s models too, sign in first: ';
  return v;
}

/**
 * The allowlist search's rows: GET openrouter/models's `models` ([{id, name, context, prompt,
 * completion, free, known, allowed}]) → [{id, name, detail, allowed, canAdd, why}].
 */
export function searchRows(models) {
  return (models ?? []).map((m) => ({
    // No "(free)": every model offered is.
    id: m.id, name: String(m.name ?? m.id).replace(/\s*\(free\)$/i, ''), allowed: !!m.allowed, canAdd: !!m.known || !!m.allowed,
    why: m.known ? '' : 'OpenCode doesn’t know this model (or it can’t use tools)',
    detail: [m.free ? '' : priceText(m.prompt, m.completion), m.context ? `${fmtK(m.context)} context` : ''].filter(Boolean).join(' · '),
  }));
}

function priceText(p, c) {
  if (p == null && c == null) return '';
  const f = (n) => (n < 0.1 ? String(Number(n.toFixed(3))) : n.toFixed(2).replace(/\.00$/, ''));
  return `$${f(p ?? 0)}/$${f(c ?? 0)} per M tokens`;
}

/** 1000 → "1k", 1048576 → "1M". */
export function fmtK(n) {
  if (n >= 1e6) return `${Math.round(n / 1e5) / 10}M`.replace('.0M', 'M');
  if (n >= 1e3) return `${Math.round(n / 1e3)}k`;
  return String(n);
}

/** The allowlist with [id] turned on or off (order kept; a new one goes last). */
export function toggled(list, id, on) {
  const l = (list ?? []).filter((x) => x !== id);
  return on ? [...l, id] : l;
}

/**
 * Tokens (in + out) grouped by [key] over the stats model's per-session rows ([{tokensIn,
 * tokensOut, …}]), as donut slices: [{label, costUsd (the tokens: charts.js's field), share}],
 * the biggest first, at most [max] (the rest as "Other").
 */
export function tokensBy(rows, key, max = 6) {
  const by = new Map();
  for (const r of rows ?? []) {
    const n = (Number(r.tokensIn) || 0) + (Number(r.tokensOut) || 0);
    if (!n) continue;
    const k = key(r) ?? 'unknown';
    by.set(k, (by.get(k) ?? 0) + n);
  }
  let out = [...by.entries()].map(([label, costUsd]) => ({ label, costUsd })).sort((a, b) => b.costUsd - a.costUsd);
  if (out.length > max) {
    const other = out.slice(max - 1).reduce((a, r) => a + r.costUsd, 0);
    out = [...out.slice(0, max - 1), { label: 'Other', costUsd: other }];
  }
  const total = out.reduce((a, r) => a + r.costUsd, 0);
  return out.map((r) => ({ ...r, share: total ? r.costUsd / total : 0 }));
}

/** The Server card's token facts: turns of the last 24 h ([{start, tokens: {input, output, cacheRead, cacheCreation}}]). */
export function tokenFacts(turns, now) {
  let tin = 0, tout = 0, n = 0;
  for (const t of turns ?? []) {
    if (!(t.start >= now - 86_400_000)) continue;
    const k = t.tokens ?? {};
    tin += (Number(k.input) || 0) + (Number(k.cacheRead) || 0) + (Number(k.cacheCreation) || 0);
    tout += Number(k.output) || 0;
    n++;
  }
  return { in: tin, out: tout, turns: n };
}
