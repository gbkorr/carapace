// The admin page's Models section: a draft of the policy (settings.json → models, defaultModel,
// olderModels) edited per model family, and the PUT body for it. Pure (node --test). `state` is
// GET /api/admin/models: {models: [{value, displayName, description, resolvedModel, family,
// legacy, supportsEffort, effortLevels, enabled, …}], families: [{family, displayName, enabled,
// defaultEffort, maxEffort, effortLevels, current, models}], defaultModel, olderModels,
// olderCount, unavailable: [{name, reason}], catalog, policy}.
//
// A family (Fable, Opus, Sonnet, Haiku, in that order) is turned on and off for
// all its versions; its default and max effort apply to each version within the levels that
// version supports. The default model is a dropdown beside "Allow older models". Rules saved for
// single models (API-only) are kept as they are.
//
// A list instead of a table, one switch per family
// and its efforts only where it has levels, grouped by source where the flavor has several
// (OpenCarapace: OpenCode, OpenRouter); every change is saved at once (no Save/Revert).

import { modelSource } from '../../js/models.js';

export const LEVELS = ['low', 'medium', 'high', 'xhigh', 'max'];
const rank = (l) => LEVELS.indexOf(l);
// A family's max effort is high unless set (core/Models.kt Effort.DEFAULT_MAX).
const DEFAULT_RULE = { enabled: true, defaultEffort: 'medium', maxEffort: 'high' };

/** The draft: {defaultModel, olderModels, families: {family: {enabled, defaultEffort, maxEffort}}, other: {key: rule}}. */
export function draftFrom(state, settings) {
  const families = {};
  for (const f of state?.families ?? []) {
    families[f.family] = { enabled: f.enabled !== false, defaultEffort: f.defaultEffort ?? 'medium', maxEffort: f.maxEffort ?? DEFAULT_RULE.maxEffort };
  }
  const other = {};
  for (const [k, v] of Object.entries(state?.policy?.models ?? {})) if (!(k in families)) other[k] = v;
  return { defaultModel: state?.defaultModel ?? null, olderModels: (settings?.olderModels ?? state?.olderModels) !== false, families, other };
}

/** The family's Max effort choices: the levels any of its versions supports. */
export function maxOptions(f) {
  return f.effortLevels ?? [];
}

/** Its Default effort choices: those levels up to the max. */
export function defaultOptions(f, maxEffort) {
  return (f.effortLevels ?? []).filter((l) => rank(l) <= rank(maxEffort));
}

/** The versions line: "Opus 5.6; older: 5.5, 5, 4.8". */
export function versionsText(f, state) {
  const ms = (state?.models ?? []).filter((m) => m.family === f.family);
  const cur = ms.filter((m) => !m.legacy).map((m) => m.description?.split(' · ')[0] || m.displayName);
  const old = ms.filter((m) => m.legacy).map((m) => m.displayName.replace(new RegExp(`^${f.displayName}\\s*`, 'i'), ''));
  return [cur.join(', '), old.length ? `older: ${old.join(', ')}` : ''].filter(Boolean).join('; ');
}

/**
 * The row's detail line: a family's versions ("Opus 5.6; older: 5.5, 5") when it has several, else
 * its model's description without the words its group already says ([drop], e.g. "OpenRouter").
 */
export function detailText(f, state, drop = []) {
  const ms = (state?.models ?? []).filter((m) => m.family === f.family);
  if (ms.length !== 1) return versionsText(f, state);
  return String(ms[0].description ?? '').split(' · ').map((x) => x.trim()).filter((x) => x && !drop.includes(x)).join(' · ');
}

/**
 * The families by group: [groups] ([{source, …}], in order; Carapace: one, source null) each with
 * its `families`, those whose current model's [sourceOf] is its source (null: the agent's own).
 */
export function grouped(state, groups, sourceOf) {
  return groups.map((g) => ({ ...g, families: (state?.families ?? []).filter((f) => (sourceOf(f.current) ?? null) === (g.source ?? null)) }));
}

/** Turns a family on or off (moves the default model off a family that's turned off; picks one if there's none). */
export function setEnabled(draft, state, family, on) {
  draft.families[family].enabled = on;
  const fam = (state?.families ?? []).find((f) => f.family === family);
  const inFamily = (v) => (state?.models ?? []).some((m) => m.value === v && m.family === family);
  if (!on && inFamily(draft.defaultModel)) draft.defaultModel = firstEnabled(draft, state);
  if (on && !draft.defaultModel) draft.defaultModel = fam?.current ?? null;
  return draft;
}

export function setMax(draft, family, maxEffort) {
  const r = draft.families[family];
  r.maxEffort = maxEffort;
  if (rank(r.defaultEffort) > rank(maxEffort)) r.defaultEffort = maxEffort;
  return draft;
}

export function setDefaultEffort(draft, family, effort) {
  const r = draft.families[family];
  r.defaultEffort = effort;
  if (rank(effort) > rank(r.maxEffort)) r.maxEffort = effort;
  return draft;
}

/** The current model of the first family that's on, or null. */
export function firstEnabled(draft, state) {
  return (state?.families ?? []).find((f) => draft.families[f.family]?.enabled && f.current)?.current ?? null;
}

const same = (a, b) => a.enabled === b.enabled && a.defaultEffort === b.defaultEffort && a.maxEffort === b.maxEffort;

/** The `models` table to save: families that differ from the default rule, and the single-model rules as they were. */
export function modelsTable(draft) {
  const out = { ...draft.other };
  for (const [k, r] of Object.entries(draft.families)) if (!same(r, DEFAULT_RULE)) out[k] = { enabled: r.enabled, defaultEffort: r.defaultEffort, maxEffort: r.maxEffort };
  return out;
}

/**
 * The draft after the list is loaded again ([saved], its new saved form; [state] the new GET
 * /api/admin/models), keeping the edits [prev] made over [prevSaved] where they still apply:
 * changes not saved yet when the list comes back (a save still on its way, or the flavor's part
 * reloading it: OpenCarapace's allowlist). Dropping them was the old "Revert" bug.
 */
export function rebase(prev, prevSaved, saved, state) {
  const d = structuredClone(saved);
  if (!prev || !prevSaved) return d;
  for (const [f, r] of Object.entries(prev.families)) {
    const was = prevSaved.families[f];
    if (d.families[f] && was && !same(r, was)) d.families[f] = { ...r };
  }
  if (prev.defaultModel !== prevSaved.defaultModel && (state?.families ?? []).some((f) => f.current === prev.defaultModel)) d.defaultModel = prev.defaultModel;
  if (prev.olderModels !== prevSaved.olderModels) d.olderModels = prev.olderModels;
  return d;
}

/** The PUT /api/admin/settings body for what changed, or null if nothing did. The table is sent whole. */
export function patchFor(draft, saved) {
  const patch = {};
  const t = modelsTable(draft);
  if (JSON.stringify(sorted(t)) !== JSON.stringify(sorted(modelsTable(saved)))) patch.models = t;
  if (draft.defaultModel !== saved.defaultModel) patch.defaultModel = draft.defaultModel;
  if (draft.olderModels !== saved.olderModels) patch.olderModels = draft.olderModels;
  return Object.keys(patch).length ? patch : null;
}

function sorted(rows) {
  return Object.fromEntries(Object.keys(rows).sort().map((k) => [k, { enabled: rows[k].enabled !== false, defaultEffort: rows[k].defaultEffort, maxEffort: rows[k].maxEffort }]));
}

/**
 * The default-model dropdown: [value, label] for each family that's on (its current model, by
 * family name; tagged with its source when it isn't the agent's own: js/flavor.js modelSource).
 */
export function defaultModelOptions(draft, state) {
  return (state?.families ?? []).filter((f) => draft.families[f.family]?.enabled && f.current)
    .map((f) => [f.current, modelSource(f.current) ? `${f.displayName} · ${modelSource(f.current)}` : f.displayName]);
}

/** "Not in your plan: Fable (requires usage credits)." or null. */
export function unavailableText(state) {
  const u = state?.unavailable ?? [];
  if (!u.length) return null;
  const why = (r) => (/requires usage credits/i.test(r) ? 'needs usage credits' : r);
  return `Not in your plan, so not offered: ${u.map((x) => `${x.name} (${why(x.reason)})`).join(', ')}.`;
}

/** A warning for the draft (no family on), or null. */
export function warning(draft, state) {
  if ((state?.families ?? []).length && !firstEnabled(draft, state))
    return 'No model is enabled: browsers can’t start new conversations.';
  return null;
}

/** "From Claude Code 2.1.357, checked 3 min ago" etc., with `ago` from format.js. */
export function sourceText(catalog, ago, now = Date.now()) {
  if (!catalog) return '';
  if (catalog.refreshing) return 'Asking Claude Code…';
  const err = catalog.lastError ? ` Last attempt failed: ${catalog.lastError}` : '';
  if (catalog.source === 'claude')
    return `The current models Claude Code ${catalog.claudeVersion ?? ''} reports for this account, checked ${ago(catalog.fetched, now)}, and their older versions.${err}`.replace('  ', ' ');
  return `Built-in list (Claude Code ${catalog.claudeVersion ?? '?'}); Claude Code hasn’t been asked yet.${err}`;
}
