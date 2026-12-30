// Plan usage and the context's size for the top bar (android/README.md → Usage).
// Pure (node --test): the app passes GET /api/usage's answer, the socket's latest reading (the
// reducer's live.plan) and the conversation's context; times are formatted by a function it gives.

import { fmtTokens as fmtK } from './reduce.js';

/** "23 %", "1.2 %", "<0.1 %", "0 %". */
export function fmtPct(p) {
  const v = Number(p) || 0;
  if (v <= 0) return '0 %';
  if (v < 0.05) return '<0.1 %';
  if (v < 10) return `${+v.toFixed(1)} %`;
  return `${Math.round(v)} %`;
}

/**
 * The server's answer with the socket's newer reading merged in (a rate_limit_event comes with a
 * turn, before the next GET). `plan` = {fiveHour, sevenDay: {percent, resetsAt, status}, at}.
 */
export function merge(usage, plan) {
  if (!plan) return usage;
  if (usage && usage.at != null && plan.at <= usage.at) return usage;
  const u = { ...(usage ?? {}) };
  if (plan.fiveHour) u.fiveHour = { ...plan.fiveHour, over: false };
  if (plan.sevenDay) u.sevenDay = { ...plan.sevenDay, over: false };
  u.at = plan.at;
  u.stale = false;
  return u;
}

/** "2h 13m", "45m", "3d 4h", "under a minute": how long until [ms] from now (android's Api.kt fmtIn). */
export function inText(ms) {
  const m = Math.ceil(ms / 60_000);
  if (m <= 0) return 'under a minute';
  if (m < 60) return `${m}m`;
  if (m < 48 * 60) return `${Math.floor(m / 60)}h ${String(m % 60).padStart(2, '0')}m`;
  return `${Math.floor(m / 1440)}d ${Math.floor(m / 60) % 24}h`;
}

/** "5 %", "<1 %", "100 %": the share of this device's allowance used, in whole percents. */
export function fmtUsed(p) {
  const v = Number(p) || 0;
  if (v <= 0) return '0 %';
  if (v < 1) return '<1 %';
  return `${Math.min(100, Math.round(v))} %`;
}

/**
 * This browser's standing (one figure): {used (0–100: the part of its
 * allowance used up; the allowance is its share less the points kept back, so 100 % is exactly
 * when prompts wait), out, resetsAt (when it frees up), plan (the plan's window at its limit, if
 * that's why: 'five_hour' | 'seven_day')}; null without the server's figures. The plan at its
 * 5-hour or weekly limit counts as this device being out of usage, until that window resets.
 */
export function standing(u, now) {
  if (!u?.you) return null;
  const plan = u.plan && u.plan.resetsAt > now ? u.plan : null;
  if (plan) return { used: 100, out: true, resetsAt: plan.resetsAt, plan: plan.window };
  const you = u.you;
  const fiveReset = u.fiveHour?.resetsAt > now ? u.fiveHour.resetsAt : null;
  // The window reset since the answer: its use starts again.
  if (u.fiveHour?.resetsAt && u.fiveHour.resetsAt <= now && (u.now ?? 0) < u.fiveHour.resetsAt) return { used: 0, out: false, resetsAt: null, plan: null };
  const used = you.blocked || !(you.limit > 0) ? 100 : Math.min(100, (Number(you.percent) || 0) / you.limit * 100);
  return { used, out: used >= 100 || !!you.blocked, resetsAt: fiveReset, plan: null };
}

/**
 * What the usage meter shows: {used (0–100), text: "5 % · resets in 2h 13m", level ('ok' |
 * 'warn' from 80 % | 'full'), lines (the meter's label and tooltip)}; null without the server's figures.
 */
export function usageView(u, now, fmtTime) {
  const st = standing(u, now);
  if (!st) return null;
  const resets = st.resetsAt ? `resets in ${inText(st.resetsAt - now)}` : null;
  const level = st.out ? 'full' : st.used >= 80 ? 'warn' : 'ok';
  const lines = [];
  lines.push(st.out ? 'This device has used up its usage.' : `This device has used ${fmtUsed(st.used)} of its usage.`);
  if (st.resetsAt) lines.push(`It resets in ${inText(st.resetsAt - now)} (at ${fmtTime(st.resetsAt)}).`);
  if (st.plan) lines.push(`The Claude plan’s ${st.plan === 'seven_day' ? 'weekly' : '5-hour'} limit is reached (your other Claude apps count too).`);
  else {
    const you = u.you;
    lines.push(you.fixed ? 'Each device gets a fixed share of the plan’s 5-hour usage, set on the phone.'
      : you.browsers > 1 ? `The plan’s 5-hour usage is shared by the ${you.browsers} devices used in the past 5 hours.`
        : 'This is the only device used in the past 5 hours, so it may use all of the plan’s 5-hour usage.');
  }
  return { used: st.used, text: [fmtUsed(st.used), resets].filter(Boolean).join(' · '), level, lines };
}

/**
 * The token chip where there are no plan windows (js/flavor.js PLAN_USAGE): the
 * conversation's tokens so far, from its turns' results. {text: "84k in · 2.1k out", line}; null
 * before the first result.
 */
export function tokensView(conv) {
  let tin = 0, tout = 0, n = 0;
  for (const t of conv?.turns ?? []) {
    const k = t.stats?.tokens;
    if (!k) continue;
    tin += (k.input ?? 0) + (k.cacheRead ?? 0) + (k.cacheCreation ?? 0);
    tout += k.output ?? 0;
    n++;
  }
  if (!n) return null;
  return { text: `${fmtK(tin)} in · ${fmtK(tout)} out`,
    line: `This conversation: ${tin.toLocaleString('en-US')} tokens in (with the cache), ${tout.toLocaleString('en-US')} out, over ${n} turn${n === 1 ? '' : 's'}.` };
}

/** The context chip: {text: "84k / 400k", line, level}; null without a size. */
export function contextView(ctx) {
  if (!ctx || ctx.tokens == null) return null;
  const w = Number(ctx.window) || null;
  const text = w ? `${fmtK(ctx.tokens)} / ${fmtK(w)}` : fmtK(ctx.tokens);
  const frac = w ? ctx.tokens / w : 0;
  return {
    text,
    line: w ? `Context: ${fmtK(ctx.tokens)} of ${fmtK(w)} tokens (Claude Code compacts the conversation as it nears ${fmtK(w)})`
      : `Context: ${fmtK(ctx.tokens)} tokens`,
    level: frac >= 0.85 ? 'warn' : 'ok',
  };
}

/**
 * The queue's note while prompts wait for usage (code: `usage_limit` or `plan_limit`): both read
 * as this device being out of usage, with when it resets.
 */
export function holdNote(code, u, now, fmtTime) {
  const st = standing(u, now);
  const at = code === 'plan_limit' ? (u?.plan?.resetsAt > now ? u.plan.resetsAt : null) : st?.resetsAt;
  const when = at ? ` It resets in ${inText(at - now)} (at ${fmtTime(at)}); your message will be sent then.` : ' Your message will be sent when it resets.';
  return `This device has used up its usage.${when}`;
}

/**
 * When to try a held prompt again: just after the window resets (by the server's clock: the
 * answer's `now`, so a device whose clock is off doesn't wait for nothing), but at least every 5
 * minutes (a share can grow when another device goes quiet, or the owner changes it) and not
 * sooner than 10 s. A refused try costs nothing.
 */
export function holdRetryMs(code, u, now) {
  const at = code === 'plan_limit' ? u?.plan?.resetsAt : u?.fiveHour?.resetsAt;
  if (!at) return 5 * 60_000;
  const left = at - (u?.now ?? now);
  return Math.max(10_000, Math.min(5 * 60_000, left + 5_000));
}
