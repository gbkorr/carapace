// OpenCarapace's flavor of the pages: this copy replaces main's js/flavor.js
// (the same exports) in OpenCarapace's APK. The admin page's own: admin/js/flavor.js beside this.

/** The agent the sessions run (BuildConfig.BACKEND). */
export const BACKEND = 'opencode';

/** No plan windows: the chat's meter shows the conversation's tokens. */
export const PLAN_USAGE = false;

/** Every model served is free: a turn's footer leaves out a zero cost. */
export const COSTS = false;

/**
 * "OpenRouter" for OpenRouter's models (`openrouter/…`): they sit beside OpenCode's own in one
 * pool, and both may offer the same model.
 */
export function modelSource(value) {
  return String(value ?? '').startsWith('openrouter/') ? 'OpenRouter' : null;
}
