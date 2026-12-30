// OpenCarapace's page modules: its overlay's (src/opencarapace/assets/web)
// pure parts, and the shared modules under its flavor hooks (admin/js/flavor.js's AGENT).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { flavorWeb } from './helpers.mjs';
import * as MAIN_SETTINGS from '../../android/app/src/main/assets/web/admin/js/settings-meta.js';

const root = flavorWeb('opencarapace');
const load = (rel) => import(pathToFileURL(join(root, rel)).href);
const OV = await load('admin/js/oc-view.js');
const { AGENT } = await load('admin/js/flavor.js');
const { modelSource, PLAN_USAGE, COSTS } = await load('js/flavor.js');
const { SETTINGS, settingsFor } = await load('admin/js/settings-meta.js');
const { setupSteps, claudeStatus } = await load('admin/js/system-view.js');
const { checklist } = await load('admin/js/views.js');
const { tokensView } = await load('js/usage.js');

test('OpenCarapace: the account card in each state', () => {
  assert.equal(OV.accountView({ signedIn: false }).state, 'out');
  const w = OV.accountView({ openrouter: { state: 'waiting', url: 'https://openrouter.ai/auth?x' } });
  assert.equal(w.state, 'waiting'); assert.equal(w.cancel, true); assert.equal(w.signIn, null);
  const inn = OV.accountView({ signedIn: true, auth: { rejected: false } });
  assert.equal(inn.state, 'in'); assert.doesNotMatch(inn.detail, /\$|credit/);
  const rej = OV.accountView({ signedIn: true, auth: { rejected: true, message: 'User not found.' } });
  assert.equal(rej.state, 'rejected'); assert.match(rej.detail, /User not found/);
  // No toggle; signed in (the key not refused) adds OpenRouter's models, else the Models card says how.
  assert.equal(OV.accountView({ signedIn: false }).pool, false);
  assert.match(OV.accountView({ signedIn: false }).hint, /sign in first/);
  assert.equal(inn.pool, true); assert.equal(inn.hint, null);
  assert.equal(rej.pool, false); assert.match(rej.hint, /refused/);
  assert.equal(OV.MODES, undefined);
  assert.match(OV.accountView({ openrouter: { state: 'failed', message: 'OpenRouter refused the sign-in: x' } }).note, /refused/);
});

test('OpenCarapace: allowlist rows, toggling, tokens', () => {
  const rows = OV.searchRows([{ id: 'z-ai/glm-5.3:free', name: 'GLM (free)', context: 1048576, prompt: 0, completion: 0, free: true, known: true },
    { id: 'x/y', name: 'Y', context: 32768, prompt: 0.5, completion: 1.5, known: false, allowed: false }]);
  assert.deepEqual(rows.map((r) => [r.canAdd, r.detail]), [[true, '1M context'], [false, '$0.50/$1.50 per M tokens · 33k context']]);
  assert.equal(rows[0].name, 'GLM'); // no "(free)": every model offered is
  assert.match(rows[1].why, /doesn’t know/);
  assert.deepEqual(OV.toggled(['a/b', 'c/d'], 'e/f', true), ['a/b', 'c/d', 'e/f']);
  assert.deepEqual(OV.toggled(['a/b', 'c/d'], 'a/b', false), ['c/d']);
  const t = OV.tokensBy([{ tokensIn: 10, tokensOut: 5, remote: 'A' }, { tokensIn: 30, tokensOut: 0, remote: 'B' }, { tokensIn: 1, tokensOut: 0, remote: 'A' }], (r) => r.remote);
  assert.deepEqual(t.map((x) => [x.label, x.costUsd]), [['B', 30], ['A', 16]]);
  const now = 10 * 86_400_000;
  assert.deepEqual(OV.tokenFacts([{ start: now - 1000, tokens: { input: 5, cacheRead: 10, output: 2 } }, { start: now - 2 * 86_400_000, tokens: { input: 99 } }], now),
    { in: 15, out: 2, turns: 1 });
  assert.equal(tokensView({ turns: [{ stats: { tokens: { input: 1000, cacheRead: 36000, output: 120 } } }, { stats: null }] }).text, '37k in · 120 out');
  assert.equal(tokensView({ turns: [] }), null);
});

test('OpenCarapace: settings, setup steps and the agent\'s source', () => {
  const keys = settingsFor(AGENT.hiddenSettings).map((m) => m.key);
  assert.ok(keys.includes('idleDeleteHours') && !keys.includes('usageShareFixed') && !keys.includes('autoCompactWindow'));
  assert.deepEqual(SETTINGS.map((m) => m.key), keys); // the page's own list, under its flavor
  assert.equal(settingsFor().length, MAIN_SETTINGS.SETTINGS.length);
  const sys = { rootfs: { present: true, ready: true, info: {} }, claude: { installed: false } };
  assert.deepEqual(setupSteps(sys, false, false, AGENT).steps.map((s) => s.id), ['rootfs', 'claude']);
  assert.match(setupSteps(sys, false, false, AGENT).steps[1].detail, /GitHub/);
  assert.deepEqual(setupSteps(sys, false).steps.map((s) => s.id), ['rootfs', 'claude']); // the page's default, under its flavor
  assert.match(claudeStatus({ installed: false }, true, () => '', Date.now(), AGENT).why, /GitHub/);
  assert.equal(checklist(null, { system: sys }, Date.now(), AGENT).some((i) => i.id === 'signin'), false);
  assert.match(claudeStatus({ installed: true, version: '2.6.7', auto: { checkedAt: 1 } }, true, () => '1 min ago', Date.now(), AGENT).why,
    /^Version 2\.6\.7; updates itself from its GitHub releases, checked 1 min ago\.$/);
  // The chat page's hooks: OpenRouter's models tagged, no meter, no $0.
  assert.equal(modelSource('openrouter/z-ai/glm-5.3:free'), 'OpenRouter');
  assert.equal(modelSource('big-pickle'), null);
  assert.equal(PLAN_USAGE, false); assert.equal(COSTS, false);
});
