// What this app's pages do beyond the name, per flavor. Another flavor's
// copy (src/<flavor>/assets/web/js/flavor.js) replaces this one in its APK, as brand.css does; the
// words "Claude" and "Claude Code" are rewritten as served (core/StaticAssets.kt → WebBrand), so
// only what differs beyond the name is here. The admin page's own hooks: admin/js/flavor.js.

/** The agent the sessions run ("claude"; BuildConfig.BACKEND). */
export const BACKEND = 'claude';

/** The plan's usage windows and per-browser shares exist: the usage meter. Without, the conversation's tokens. */
export const PLAN_USAGE = true;

/** Turns cost money: a turn's footer shows its cost, $0 too (else only a cost above zero). */
export const COSTS = true;

/**
 * Where a model comes from when that isn't the agent's own (the pickers show it as a small tag),
 * or null. Carapace's are all Claude Code's.
 */
export function modelSource(value) { return null; }
