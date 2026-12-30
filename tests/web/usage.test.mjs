import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fixture } from './helpers.mjs';
import * as U from '../../android/app/src/main/assets/web/js/usage.js';
import { newConversation, apply, applyHello, planFromRateLimit, contextTokens, fmtTokens } from '../../android/app/src/main/assets/web/js/reduce.js';

const NOW = 1_798_220_000_000;
const H = 3_600_000;
const fmt = (ms) => `T${(ms - NOW) / 60000}`;
const usage = (over = {}) => ({
  fiveHour: { percent: 23, resetsAt: NOW + 2 * H, status: 'allowed', over: false },
  sevenDay: { percent: 31, resetsAt: NOW + 50 * H, status: 'allowed', over: false },
  at: NOW - 60_000, source: 'turn', stale: false, plan: null,
  you: { percent: 1.24, costUsd: 0.21, turns: 3, share: 50, limit: 48, fixed: false, browsers: 2, blocked: false },
  ...over,
});

test('percent and token formats', () => {
  assert.deepEqual([0, 0.02, 0.44, 9.96, 23.4, 100].map(U.fmtPct), ['0 %', '<0.1 %', '0.4 %', '10 %', '23 %', '100 %']);
  assert.deepEqual([512, 21_215, 79_652, 400_000, 1_000_000].map(fmtTokens), ['512', '21.2k', '79.7k', '400k', '1M']);
});

test('the usage meter: one figure, this device\'s allowance used, and when it resets', () => {
  // 1.24 % of a 48 % allowance (the 50 % share less the 2 points kept back): 3 %.
  const v = U.usageView(usage(), NOW, fmt);
  assert.equal(v.text, '3 % · resets in 2h 00m');
  assert.equal(v.level, 'ok');
  assert.ok(Math.abs(v.used - 1.24 / 48 * 100) < 1e-9);
  assert.deepEqual(v.lines, ['This device has used 3 % of its usage.', 'It resets in 2h 00m (at T120).',
    'The plan’s 5-hour usage is shared by the 2 devices used in the past 5 hours.']);
  assert.equal(U.usageView(usage({ you: { ...usage().you, percent: 0.1 } }), NOW, fmt).text, '<1 % · resets in 2h 00m');
  // From 80 % amber; used up red at 100 %.
  assert.equal(U.usageView(usage({ you: { ...usage().you, percent: 40 } }), NOW, fmt).level, 'warn');
  const out = U.usageView(usage({ you: { ...usage().you, percent: 48, blocked: true } }), NOW, fmt);
  assert.equal(out.level, 'full');
  assert.equal(out.text, '100 % · resets in 2h 00m');
  assert.equal(out.lines[0], 'This device has used up its usage.');
  // A share of 1–2 % leaves no allowance: out at once.
  assert.equal(U.usageView(usage({ you: { ...usage().you, percent: 0, share: 2, limit: 0, blocked: true } }), NOW, fmt).used, 100);
  // The plan at its limit reads as this device being out, with that window's reset (the week's for the weekly limit).
  const week = U.usageView(usage({ plan: { window: 'seven_day', resetsAt: NOW + 50 * H } }), NOW, fmt);
  assert.equal(week.text, '100 % · resets in 2d 2h');
  assert.equal(week.level, 'full');
  assert.ok(week.lines.includes('The Claude plan’s weekly limit is reached (your other Claude apps count too).'));
  assert.equal(U.usageView(usage({ plan: { window: 'five_hour', resetsAt: NOW + H } }), NOW, fmt).text, '100 % · resets in 1h 00m');
  // A fixed share; the window reset since the answer: 0 %, no reset time.
  const fixed = U.usageView(usage({ you: { ...usage().you, fixed: true, share: 30, percent: 20 }, fiveHour: { percent: 60, resetsAt: NOW - 1 }, now: NOW - H }), NOW, fmt);
  assert.equal(fixed.text, '0 %');
  assert.match(fixed.lines.at(-1), /fixed share/);
  assert.equal(U.usageView(null, NOW, fmt), null);
  assert.equal(U.usageView({ fiveHour: null, sevenDay: null }, NOW, fmt), null);
  assert.deepEqual([0, 30e3, 59 * 60e3, 65 * 60e3, 47 * H, 50 * H].map(U.inText), ['under a minute', '1m', '59m', '1h 05m', '47h 00m', '2d 2h']);
});

test('the socket\'s newer reading wins over the last GET', () => {
  const plan = { fiveHour: { percent: 40, resetsAt: NOW + H, status: 'allowed' }, sevenDay: { percent: 33, resetsAt: NOW + 50 * H, status: 'allowed' }, at: NOW };
  const m = U.merge(usage(), plan);
  assert.equal(m.fiveHour.percent, 40);
  assert.equal(m.you.percent, 1.24); // the browser's own share stays the server's
  assert.equal(U.merge(usage({ at: NOW + 1 }), plan).fiveHour.percent, 23);
  assert.equal(U.merge(null, plan).sevenDay.percent, 33);
  assert.equal(U.merge(usage(), null).fiveHour.percent, 23);
});

test('the context chip', () => {
  assert.deepEqual(U.contextView({ tokens: 84_210, window: 400_000 }), { text: '84.2k / 400k', level: 'ok',
    line: 'Context: 84.2k of 400k tokens (Claude Code compacts the conversation as it nears 400k)' });
  assert.equal(U.contextView({ tokens: 90_000, window: 100_000 }).level, 'warn');
  assert.equal(U.contextView({ tokens: null, window: 400_000 }), null);
  assert.equal(U.contextView(null), null);
});

test('held prompts: the note and when to try again', () => {
  // Both read as this device being out of usage, with when it resets (the plan's window for plan_limit).
  assert.equal(U.holdNote('usage_limit', usage({ you: { ...usage().you, percent: 48.3, blocked: true } }), NOW, fmt),
    'This device has used up its usage. It resets in 2h 00m (at T120); your message will be sent then.');
  assert.equal(U.holdNote('plan_limit', usage({ plan: { window: 'seven_day', resetsAt: NOW + 50 * H } }), NOW, fmt),
    'This device has used up its usage. It resets in 2d 2h (at T3000); your message will be sent then.');
  assert.equal(U.holdNote('usage_limit', null, NOW, fmt), 'This device has used up its usage. Your message will be sent when it resets.');
  // Just after the reset (by the server's clock), but at least every 5 minutes and not before 10 s.
  assert.equal(U.holdRetryMs('usage_limit', usage(), NOW), 5 * 60_000);
  assert.equal(U.holdRetryMs('usage_limit', usage({ fiveHour: { percent: 50, resetsAt: NOW + 60_000 } }), NOW), 65_000);
  assert.equal(U.holdRetryMs('usage_limit', usage({ fiveHour: { percent: 50, resetsAt: NOW + 60_000 }, now: NOW + 50_000 }), NOW), 15_000);
  assert.equal(U.holdRetryMs('plan_limit', usage({ plan: { resetsAt: NOW + 1000 } }), NOW), 10_000);
  assert.equal(U.holdRetryMs('plan_limit', usage({ plan: { resetsAt: NOW - 1000 } }), NOW), 10_000);
  assert.equal(U.holdRetryMs('plan_limit', usage(), NOW), 5 * 60_000);
  assert.equal(U.holdRetryMs('usage_limit', null, NOW), 5 * 60_000);
});

test('the reducer: the plan from rate_limit_event, the context from messages, compaction (recorded)', () => {
  const info = { status: 'allowed', unifiedWindows: { five_hour: { utilization: 0.51, resetsAt: 1798227000, status: 'allowed' }, seven_day: { utilization: 0.27, resetsAt: 1798437600, status: 'allowed' } } };
  assert.deepEqual(planFromRateLimit(info, 5), { fiveHour: { percent: 51, resetsAt: 1798227000000, status: 'allowed' },
    sevenDay: { percent: 27, resetsAt: 1798437600000, status: 'allowed' }, status: 'allowed', at: 5 });
  assert.equal(planFromRateLimit({ status: 'allowed' }), null);
  assert.equal(contextTokens({ message: { usage: { input_tokens: 2, cache_creation_input_tokens: 35048, cache_read_input_tokens: 14660 } } }), 49710);
  assert.equal(contextTokens({ parent_tool_use_id: 'x', message: { usage: { input_tokens: 9 } } }), null);
  // The compaction recording (Haiku, window 100k): sizes, the note, the status line's state.
  const sid = 's1';
  const c = newConversation('c1');
  applyHello(c, sid, { type: 'hello', session: { status: 'idle', context: { tokens: null, window: 100_000 } }, replay: 0, seq: 0 });
  const msgs = fixture('compaction');
  let sawCompacting = false;
  const effects = [];
  for (const m of msgs) {
    effects.push(...apply(c, sid, m));
    if (c.live.compacting) sawCompacting = true;
  }
  assert.ok(sawCompacting);
  assert.equal(c.live.compacting, false);
  assert.ok(effects.includes('usage'));
  assert.equal(c.live.plan.fiveHour.percent, 35);
  const note = c.turns.flatMap((t) => t.items).find((i) => i.k === 'note' && /compacted/.test(i.text));
  assert.equal(note.text, 'The conversation was compacted (79.7k → 3.7k tokens): Claude continues from a summary of it.');
  assert.equal(c.context.window, 100_000); // the model's 1M is larger
  assert.equal(c.context.tokens, 21_215); // as /context said after it
});
