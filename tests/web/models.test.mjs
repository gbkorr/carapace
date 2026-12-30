// The web UI's model/effort choice and slash-command rule (js/models.js).
import test from 'node:test';
import assert from 'node:assert/strict';
import { slashCommand, SLASH_MESSAGE, pickChoice, fitEffort, choiceLabel, findModel, pickerGroups } from '../../android/app/src/main/assets/web/js/models.js';

const L = ['low', 'medium', 'high', 'xhigh', 'max'];
const list = {
  defaultModel: 'sonnet',
  models: [
    { value: 'sonnet', displayName: 'Sonnet', supportsEffort: true, efforts: L, defaultEffort: 'medium' },
    { value: 'opus', displayName: 'Opus', supportsEffort: true, efforts: ['low', 'medium', 'high'], defaultEffort: 'low' },
    { value: 'plain', displayName: 'Plain', supportsEffort: false, efforts: [], defaultEffort: null },
  ],
};

test('slash commands: same rule as the server', () => {
  for (const t of ['/loop 5m x', '/goal ship', '/model opus', ' /effort max', '\n/compact', '/plugin:skill a', '/tmp is full', '/fast'])
    assert.ok(slashCommand(t), t);
  assert.equal(slashCommand('/model opus'), 'model');
  for (const t of ['/work/app.py is broken', '/usr/bin/x', 'run /loop', '/', '/ x', '/1abc', '//x', '', null])
    assert.equal(slashCommand(t), null, String(t));
  assert.equal(SLASH_MESSAGE, 'Slash commands are disabled.');
});

test('pickChoice: wanted if allowed, else the default', () => {
  assert.deepEqual(pickChoice(list), { model: 'sonnet', effort: 'medium' });
  assert.deepEqual(pickChoice(list, { model: 'opus', effort: 'high' }), { model: 'opus', effort: 'high' });
  // Effort above the max: the model's default.
  assert.deepEqual(pickChoice(list, { model: 'opus', effort: 'max' }), { model: 'opus', effort: 'low' });
  // A disabled model (not in the list): the next wanted, then the default.
  assert.deepEqual(pickChoice(list, { model: 'fable', effort: 'high' }, { model: 'opus' }), { model: 'opus', effort: 'low' });
  assert.deepEqual(pickChoice(list, { model: 'fable' }, null), { model: 'sonnet', effort: 'medium' });
  assert.deepEqual(pickChoice(list, { model: 'plain', effort: 'high' }), { model: 'plain', effort: null });
  // Default not in the list: the first.
  assert.deepEqual(pickChoice({ ...list, defaultModel: 'gone' }), { model: 'sonnet', effort: 'medium' });
  assert.equal(pickChoice({ defaultModel: null, models: [] }), null);
  assert.equal(pickChoice(null), null);
});

test('fitEffort and labels', () => {
  assert.equal(fitEffort(findModel(list, 'sonnet'), 'xhigh'), 'xhigh');
  assert.equal(fitEffort(findModel(list, 'opus'), 'xhigh'), 'low');
  assert.equal(fitEffort(findModel(list, 'plain'), 'low'), null);
  assert.equal(choiceLabel(list, 'opus', 'high'), 'Opus · high');
  assert.equal(choiceLabel(list, 'plain', null), 'Plain');
  assert.equal(choiceLabel(list, 'fable', 'max', 'Fable'), 'Fable · max');
  assert.equal(choiceLabel(null, 'fable', 'max'), 'fable · max');
  assert.equal(choiceLabel(list, null, null), '');
});

test('pickerGroups: the current models, and the older ones by family for the "Older models" submenu', () => {
  const old = (v, name, family) => ({ value: v, displayName: name, family, legacy: true, supportsEffort: true, efforts: L, defaultEffort: 'medium' });
  const withOld = { defaultModel: 'opus', models: [...list.models, old('claude-opus-4-8', 'Opus 4.8', 'opus'), old('claude-opus-4-6', 'Opus 4.6', 'opus'), old('claude-sonnet-5', 'Sonnet 5', 'sonnet')] };
  const g = pickerGroups(withOld);
  assert.deepEqual(g.current.map((m) => m.value), ['sonnet', 'opus', 'plain']);
  assert.deepEqual(g.older.map((x) => [x.title, x.models.map((m) => m.value)]), [['Opus', ['claude-opus-4-8', 'claude-opus-4-6']], ['Sonnet', ['claude-sonnet-5']]]);
  // An older pick stays the choice (the server's list says what's allowed).
  assert.deepEqual(pickChoice(withOld, { model: 'claude-opus-4-8', effort: 'high' }), { model: 'claude-opus-4-8', effort: 'high' });
  assert.deepEqual(pickerGroups(list).older, []);
  assert.deepEqual(pickerGroups(null), { current: [], older: [] });
});

// ---- the admin page's Models section (admin/js/models-view.js) ----
import * as MV from '../../android/app/src/main/assets/web/admin/js/models-view.js';

const NO_X = ['low', 'medium', 'high', 'max'];
const adminState = {
  defaultModel: 'sonnet',
  catalog: { source: 'claude', claudeVersion: '2.1.357', fetched: 1000, refreshing: false, lastError: null },
  models: [
    ...['sonnet', 'fable', 'opus', 'haiku'].map((v) => ({ value: v, family: v, legacy: false, displayName: v[0].toUpperCase() + v.slice(1),
      description: `${v[0].toUpperCase() + v.slice(1)} 5.6 · x`, supportsEffort: true, effortLevels: L })),
    { value: 'claude-opus-4-8', family: 'opus', legacy: true, displayName: 'Opus 4.8', supportsEffort: true, effortLevels: L },
    { value: 'claude-opus-4-6', family: 'opus', legacy: true, displayName: 'Opus 4.6', supportsEffort: true, effortLevels: NO_X },
    { value: 'claude-haiku-4-5-20251001', family: 'haiku', legacy: true, displayName: 'Haiku 4.5', supportsEffort: false, effortLevels: [] },
  ],
  families: ['sonnet', 'fable', 'opus', 'haiku'].map((f) => ({ family: f, displayName: f[0].toUpperCase() + f.slice(1), enabled: true,
    defaultEffort: 'medium', maxEffort: 'high', effortLevels: L, current: f })),
  policy: { defaultModel: null, models: { 'claude-opus-4-6': { enabled: false, defaultEffort: 'medium', maxEffort: 'max' } } },
};

test('admin draft: families on/off, effort coupling, the default model moves off a family turned off', () => {
  const saved = MV.draftFrom(adminState, { disableSkills: true, olderModels: true });
  assert.equal(saved.olderModels, true);
  assert.ok(!('disableSkills' in saved)); // not on the page any more (settings.json / API only)
  assert.deepEqual(saved.families.opus, { enabled: true, defaultEffort: 'medium', maxEffort: 'high' });
  // Max effort high unless set.
  assert.equal(MV.draftFrom({ families: [{ family: 'opus' }] }, {}).families.opus.maxEffort, 'high');
  assert.deepEqual(Object.keys(saved.other), ['claude-opus-4-6']); // a single-model rule (API) is kept
  const d = structuredClone(saved);
  assert.equal(MV.patchFor(d, saved), null);
  MV.setMax(d, 'opus', 'low');
  assert.deepEqual(d.families.opus, { enabled: true, defaultEffort: 'low', maxEffort: 'low' });
  assert.deepEqual(MV.defaultOptions(adminState.families[2], 'high'), ['low', 'medium', 'high']);
  MV.setEnabled(d, adminState, 'sonnet', false);
  assert.equal(d.defaultModel, 'fable');
  MV.setDefaultEffort(d, 'haiku', 'xhigh');
  assert.equal(d.families.haiku.maxEffort, 'xhigh');
  const p = MV.patchFor(d, saved);
  assert.equal(p.defaultModel, 'fable');
  assert.deepEqual(p.models.sonnet, { enabled: false, defaultEffort: 'medium', maxEffort: 'high' }); // efforts kept while off
  assert.deepEqual(Object.keys(p.models).sort(), ['claude-opus-4-6', 'haiku', 'opus', 'sonnet']); // only what differs from the defaults, + single-model rules
  assert.ok(!('fable' in p.models));
  assert.ok(!('disableSkills' in p));
  assert.ok(!('olderModels' in p));
  d.olderModels = false;
  assert.equal(MV.patchFor(d, saved).olderModels, false);
  for (const f of ['fable', 'opus', 'haiku']) MV.setEnabled(d, adminState, f, false);
  assert.equal(d.defaultModel, null);
  assert.match(MV.warning(d, adminState), /No model is enabled/);
  MV.setEnabled(d, adminState, 'haiku', true);
  assert.equal(d.defaultModel, 'haiku');
  assert.equal(MV.warning(d, adminState), null);
  // A legacy default (set by the API) moves off when its family goes off.
  const d2 = structuredClone(saved);
  d2.defaultModel = 'claude-opus-4-8';
  MV.setEnabled(d2, adminState, 'opus', false);
  assert.equal(d2.defaultModel, 'sonnet');
});

test('admin: options, versions and source line', () => {
  assert.deepEqual(MV.maxOptions(adminState.families[0]), L);
  assert.equal(MV.versionsText(adminState.families[2], adminState), 'Opus 5.6; older: 4.8, 4.6');
  assert.equal(MV.versionsText(adminState.families[1], adminState), 'Fable 5.6');
  // The default-model dropdown: the families that are on, by family name.
  const d = MV.draftFrom(adminState, {});
  MV.setEnabled(d, adminState, 'fable', false);
  assert.deepEqual(MV.defaultModelOptions(d, adminState), [['sonnet', 'Sonnet'], ['opus', 'Opus'], ['haiku', 'Haiku']]);
  assert.equal(MV.unavailableText(adminState), null);
  assert.equal(MV.unavailableText({ unavailable: [{ name: 'Fable', reason: 'Requires usage credits' }, { name: 'Opus 4.6', reason: 'gone' }] }),
    'Not in your plan, so not offered: Fable (needs usage credits), Opus 4.6 (gone).');
  const ago = () => '3 min ago';
  assert.match(MV.sourceText(adminState.catalog, ago), /Claude Code 2\.1\.357 reports .* checked 3 min ago/);
  assert.match(MV.sourceText({ source: 'builtin', claudeVersion: '2.1.357', lastError: 'boom' }, ago), /Built-in .*failed: boom/);
  assert.equal(MV.sourceText({ refreshing: true }, ago), 'Asking Claude Code…');
});

test('effort pickers list the highest level first', async () => {
  const { highestFirst } = await import('../../android/app/src/main/assets/web/js/models.js');
  assert.deepEqual(highestFirst(['low', 'medium', 'high', 'xhigh', 'max']), ['max', 'xhigh', 'high', 'medium', 'low']);
  assert.deepEqual(highestFirst(['medium', 'low', 'high']), ['high', 'medium', 'low']);
  assert.deepEqual(highestFirst(null), []);
});


test('admin: the row\'s detail line and the groups', () => {
  assert.equal(MV.detailText(adminState.families[2], adminState), 'Opus 5.6; older: 4.8, 4.6');
  const st = {
    families: [{ family: 'big-pickle', current: 'big-pickle' }, { family: 'openrouter/z-ai/glm-5.3:free', current: 'openrouter/z-ai/glm-5.3:free' }],
    models: [{ value: 'big-pickle', family: 'big-pickle', description: 'OpenCode' },
      { value: 'openrouter/z-ai/glm-5.3:free', family: 'openrouter/z-ai/glm-5.3:free', description: 'OpenRouter · 1M context' }],
  };
  // One model: its description without what the group's heading says.
  assert.equal(MV.detailText(st.families[0], st, ['OpenCode']), '');
  assert.equal(MV.detailText(st.families[1], st, ['OpenRouter']), '1M context');
  const src = (v) => (String(v).startsWith('openrouter/') ? 'OpenRouter' : null);
  const g = MV.grouped(st, [{ source: null, title: 'OpenCode' }, { source: 'OpenRouter', title: 'OpenRouter' }], src);
  assert.deepEqual(g.map((x) => x.families.map((f) => f.family)), [['big-pickle'], ['openrouter/z-ai/glm-5.3:free']]);
  assert.equal(g[1].title, 'OpenRouter');
  // Carapace: one untitled group with everything.
  assert.equal(MV.grouped(adminState, [{ source: null }], () => null)[0].families.length, adminState.families.length);
});

test('admin: a change saved while another is on its way keeps the newer edit (rebase)', () => {
  const saved = MV.draftFrom(adminState, {});
  const d = structuredClone(saved);
  MV.setEnabled(d, adminState, 'haiku', false); // being saved
  MV.setMax(d, 'opus', 'low'); // made meanwhile
  const after = structuredClone(saved);
  after.families.haiku.enabled = false; // the server's word after the first save
  const r = MV.rebase(d, saved, after, adminState);
  assert.equal(r.families.haiku.enabled, false);
  assert.equal(r.families.opus.maxEffort, 'low');
  assert.deepEqual(MV.patchFor(r, after).models.opus, { enabled: true, defaultEffort: 'low', maxEffort: 'low' });
});
