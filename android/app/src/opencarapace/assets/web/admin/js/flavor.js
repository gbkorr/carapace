// OpenCarapace's admin page hooks: this copy replaces main's
// admin/js/flavor.js (the same exports). Its part of the page is oc.js (the OpenRouter sign-in,
// the allowlist, token counts), its pure parts oc-view.js; styles in ../flavor.css.

import { setupPage, createOc } from './oc.js';

/** OpenCode: from GitHub's releases, no sign-in for its free models. */
export const AGENT = {
  signIn: false,
  source: 'GitHub (anomalyco/opencode)',
  updates: (channel, checked) => `its GitHub releases${checked}`,
  download: 'OpenCode’s Linux build from its GitHub releases (about 130 MB): downloaded by itself once the Linux system is in, and kept up to date.',
  license: 'OpenCode (downloaded from its GitHub releases, under its MIT license)',
  // Claude Code's settings and the plan's usage share.
  hiddenSettings: ['autoCompactWindow', 'subagentCache1h', 'usageShareFixed', 'usageSharePercent'],
};

export { setupPage };

export function createPart(helpers) { return createOc(helpers); }
