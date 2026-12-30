// The admin page's flavor hooks. Another flavor's copy
// (src/<flavor>/assets/web/admin/js/flavor.js) replaces this one in its APK, as js/flavor.js does
// for both pages. Carapace's page has nothing of its own beyond AGENT's words.

/** What the setup card, checklist and licenses page say about the agent (Claude Code). */
export const AGENT = {
  /** The owner signs in before sessions run: the checklist's item, the first run's third step. */
  signIn: true,
  /** "Downloaded from … once the Linux system is installed." */
  source: 'Anthropic (downloads.claude.ai)',
  /** "…; updates itself from …." [checked]: ", checked 2 min ago" or "". */
  updates: (channel, checked) => `downloads.claude.ai (${channel ?? 'latest'} channel${checked})`,
  /** The first run's step while it isn't installed yet. */
  download: 'Anthropic’s Linux build from downloads.claude.ai (about 130 MB): downloaded by itself once the Linux system is in, and kept up to date.',
  /** The licenses page's words for where it comes from; null: the page's own (Claude Code's). */
  license: null,
  /** Settings the page doesn't show (settings-meta.js keys). */
  hiddenSettings: [],
};

/** Once at load, before the cards are tiled: the flavor's changes to the page's static parts. */
export function setupPage() {}

/**
 * The flavor's own part of the page, or null (Carapace: none). Given the page's helpers ({call,
 * el, icon, flash, errText, compact, shortId, reloadModels, settingsChanged}), it may answer
 * (admin.js asks for each it has): account(status) draws the account card instead of Claude's
 * sign-in; checkSignIn(); serverFacts(turns, now) fills the Server card's usage fields;
 * stats(model, {columns, donut, modelName}) after the statistics; setSettings(settings);
 * sourceText(models, now) the Models card's source line; modelGroups(models) the Models list's
 * groups ([{source (js/flavor.js modelSource; null: the agent's own), title, extra (a node after
 * its rows), off (greyed out), empty (the text when it has none)}]; Carapace: one, untitled);
 * modelExtra(family) a node at the end of its row.
 */
export function createPart() { return null; }
