// The settings in files/host/settings.json (android/README.md → Settings): labels, units and the
// same ranges the server checks (core/Settings.kt), so the form can say what's wrong before
// saving. The server stays the judge: its 400 message is shown too. Pure (node --test).

// Only these three on the page. The rest (concurrency strategy,
// commands and turns at once, the memory guard, keep-warm minutes, free memory for a turn,
// statistics kept) keep their defaults, automatic where so, and stay settable in settings.json
// and through PUT /api/admin/settings.
// Claude Code's autocompaction window and the sub-agents'
// 1-hour prompt cache. (Haiku always compacts at 100k: fixed, not shown.) Fixed, no switch: telemetry, error reporting, auto memory,
// fast mode off, workflows off.
// A fixed share of the 5-hour usage for every device instead
// of the adaptive one (off by default), with its percentage (shown while it's on).
import { fmtPct } from '../../js/usage.js';
import { clock, day } from './format.js';
import { AGENT } from './flavor.js';

const K = (n) => ({ value: n, label: n >= 1_000_000 ? `${n / 1_000_000}M` : `${n / 1000}k` });
export const COMPACT_WINDOWS = [200_000, 400_000, 600_000, 800_000, 1_000_000].map(K);

const ALL_SETTINGS = [
  { key: 'idleDeleteHours', label: 'Delete idle sessions after', unit: 'hours', min: 0.0001, max: 24 * 3650, integer: false,
    help: 'A session nobody has used for this long is deleted with its files. Browsers keep the conversation and can resume it.' },
  { key: 'storageCapMb', label: 'Storage for all sessions', unit: 'MB', min: 1, max: 2 ** 30, integer: true,
    help: 'Above this, the least recently used idle sessions are deleted.' },
  { key: 'uploadMaxMb', label: 'Largest upload', unit: 'MB', min: 1, max: 2 ** 20, integer: true,
    help: 'All files of one upload together.' },
  // Claude Code's settings and the plan's usage share (a flavor may hide them: admin/js/flavor.js).
  { key: 'autoCompactWindow', kind: 'select', label: 'Autocompaction', options: COMPACT_WINDOWS,
    help: 'Claude Code summarizes a conversation when it nears this size.' },
  { key: 'subagentCache1h', kind: 'switch', label: '1-hour prompt cache for sub-agents',
    help: 'Cache writes cost a little more; sub-agent work repeated within the hour costs much less (else 5 minutes).' },
  { key: 'usageShareFixed', kind: 'switch', label: 'Fixed usage share for each device',
    help: 'Off: the plan’s 5-hour usage is split evenly among the devices used in the past 5 hours. On: each gets the share below.' },
  { key: 'usageSharePercent', label: 'Each device’s share', unit: '%', min: 1, max: 100, integer: true, showIf: 'usageShareFixed',
    help: 'Of the plan’s 5-hour usage window.' },
];

/** The settings a page shows that hides [hidden] (keys; the flavor's AGENT.hiddenSettings). */
export function settingsFor(hidden = []) { return ALL_SETTINGS.filter((m) => !hidden.includes(m.key)); }
export const SETTINGS = settingsFor(AGENT.hiddenSettings);

/** Every key the form edits. */
export const FORM_KEYS = SETTINGS.map((m) => m.key);

/** The error for a typed value, or null; and the value to send. A switch's value is a boolean; a select's one of its options. */
export function validate(meta, text) {
  if (meta.kind === 'switch') return typeof text === 'boolean' ? { error: null, value: text } : { error: 'On or off.' };
  if (meta.kind === 'select') {
    const o = meta.options.find((x) => String(x.value) === String(text));
    return o ? { error: null, value: o.value } : { error: 'Pick one.' };
  }
  const t = String(text ?? '').trim();
  if (t === '') return { error: 'Required.' };
  if (!/^-?\d+(\.\d+)?$/.test(t)) return { error: 'A number.' };
  const v = Number(t);
  if (meta.integer && !Number.isInteger(v)) return { error: 'A whole number.' };
  if (v < meta.min || v > meta.max) {
    const min = meta.min < 0.01 && meta.min > 0 ? 'more than 0' : `at least ${meta.min}`;
    return { error: `Must be ${min} and at most ${meta.max.toLocaleString('en-US')}.` };
  }
  return { error: null, value: v };
}

/**
 * The PUT body for a form: only the keys that changed. `values` = {key: text}, `current` =
 * the server's settings. Returns {patch, errors: {key: message}}.
 */
export function diff(values, current) {
  const patch = {};
  const errors = {};
  for (const meta of SETTINGS) {
    if (!(meta.key in values)) continue;
    const r = validate(meta, values[meta.key]);
    if (r.error) errors[meta.key] = r.error;
    else if (r.value !== current?.[meta.key]) patch[meta.key] = r.value;
  }
  return { patch, errors };
}

const WEEKDAYS = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

/**
 * The Server card's two usage fields, from the status's `usage`
 * (android/README.md → Usage): {five, week}, each {value: "28 %", sub: "resets 16:30" (the week's
 * with its day: "resets Mon Dec 28, 06:00"), full: the plan refuses in this window}; "–" and
 * "not read yet" without a reading.
 */
export function usageFacts(u, now) {
  const field = (w, withDay, window) => {
    if (!w) return { value: '–', sub: 'not read yet', full: false };
    const full = u?.plan?.window === window;
    const pct = w.over ? 0 : w.percent;
    let sub = '';
    if (w.resetsAt > now) {
      const d = new Date(w.resetsAt);
      sub = `resets ${withDay ? `${WEEKDAYS[d.getDay()]} ${day(w.resetsAt)}, ` : ''}${clock(w.resetsAt)}`;
    }
    return { value: full ? `${fmtPct(pct)} · at the limit` : fmtPct(pct), sub, full };
  };
  return { five: field(u?.fiveHour, false, 'five_hour'), week: field(u?.sevenDay, true, 'seven_day') };
}

/**
 * The Server card's one line about concurrency, from the status's `concurrency`
 * (android/README.md → Admin): only when something is held back (commands waiting for a slot,
 * sessions paused for memory, commands the guard stopped); '' hides it.
 */
export function loadFact(c) {
  if (!c) return '';
  const parts = [];
  const waiting = c.strategy === 'exec' ? (c.exec?.waiting?.length ?? 0) : 0;
  const frozen = c.guard?.frozen?.length ?? 0;
  const kills = c.guard?.kills ?? 0;
  if (waiting) parts.push(`${waiting} session${waiting === 1 ? '' : 's'} waiting to run a command`);
  if (frozen) parts.push(`${frozen} session${frozen === 1 ? '' : 's'} paused (low memory)`);
  if (kills) parts.push(`${kills} command${kills === 1 ? '' : 's'} stopped for memory since start`);
  return parts.join(' · ');
}
