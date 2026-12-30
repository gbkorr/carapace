// Models, effort and slash commands for the web UI. Pure (no DOM, no storage): tested under
// `node --test` (tests/web/models.test.mjs). `list` is GET /api/models:
// {defaultModel, models: [{value, displayName, description, family, legacy, supportsEffort, efforts, defaultEffort}]}
// (`legacy`: an older version, in the picker's "Older models" submenu).

/** The server's text for a refused slash command (android/README.md → Slash commands). */
export const SLASH_MESSAGE = 'Slash commands are disabled.';

// The server's rule: `/`, a letter, then letters, digits, `_ - . :` up to whitespace or the end.
// A path with a second `/` doesn't match.
const SLASH_RE = /^\s*\/([A-Za-z][A-Za-z0-9_.:-]*)(?=\s|$)/;

/** The command name if the server would refuse [text] as a slash command, else null. */
export function slashCommand(text) {
  const m = SLASH_RE.exec(String(text ?? ''));
  return m ? m[1] : null;
}

/** Where a model comes from when that isn't the agent's own (a small tag in the pickers), or null: the flavor's (js/flavor.js). */
export { modelSource } from './flavor.js';

export function findModel(list, value) {
  return list?.models?.find((m) => m.value === value) ?? null;
}

/** [effort] if the model allows it, else its default (null for a model without effort). */
export function fitEffort(model, effort) {
  if (!model || !model.supportsEffort || !model.efforts?.length) return null;
  if (effort && model.efforts.includes(effort)) return effort;
  return model.defaultEffort ?? model.efforts[0];
}

/**
 * The choice to show or use: the first of [wanted] ({model, effort}, e.g. the browser's last
 * pick or a resumed conversation's) whose model is allowed (its effort fitted to the model),
 * else the default model with its default effort. Null when no model is allowed.
 */
export function pickChoice(list, ...wanted) {
  if (!list?.models?.length) return null;
  for (const w of wanted) {
    const m = w?.model ? findModel(list, w.model) : null;
    if (m) return { model: m.value, effort: fitEffort(m, w.effort) };
  }
  const m = findModel(list, list.defaultModel) ?? list.models[0];
  return { model: m.value, effort: fitEffort(m, null) };
}

/**
 * The model picker's two tiers: the current models, and the older versions (`legacy`) grouped by
 * family for its "Older models" submenu ([{family, title, models}], in the server's order; empty
 * when the owner doesn't allow older models or none is available).
 */
export function pickerGroups(list) {
  const models = list?.models ?? [];
  const older = [];
  for (const m of models.filter((x) => x.legacy)) {
    const fam = m.family || 'other';
    let g = older.find((x) => x.family === fam);
    if (!g) older.push(g = { family: fam, title: fam[0].toUpperCase() + fam.slice(1), models: [] });
    g.models.push(m);
  }
  return { current: models.filter((x) => !x.legacy), older };
}

const EFFORT_LABELS = { low: 'Low', medium: 'Medium', high: 'High', xhigh: 'Extra high', max: 'Max' };
export function effortLabel(e) { return EFFORT_LABELS[e] ?? e; }

const RANK = ['low', 'medium', 'high', 'xhigh', 'max'];
/** Effort levels as the pickers list them: highest at the top: max, xhigh, high, medium, low. */
export function highestFirst(levels) {
  return [...(levels ?? [])].sort((a, b) => RANK.indexOf(b) - RANK.indexOf(a));
}

/** "Opus · high" for the header; [name] (or the raw value) when the list doesn't have the model. */
export function choiceLabel(list, model, effort, name = null) {
  if (!model) return '';
  name = findModel(list, model)?.displayName ?? name ?? model;
  return effort ? `${name} · ${effort}` : name;
}
