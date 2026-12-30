// OpenCarapace's parts of the admin page: the account card's OpenRouter sign-in
// (OAuth in the phone's browser), the Models card's OpenRouter group (free models only;
// the shared list's rows with Remove, and a search to add more),
// and token counts where Carapace shows plan usage. There's no account
// toggle: OpenCode's models are always offered, and while signed in the allowlist joins them.
// Only in OpenCarapace's APK (src/opencarapace/assets/web): its admin/js/flavor.js
// hands these to admin.js. The pure parts are in oc-view.js; the styles in ../flavor.css.

import * as bridge from './bridge.js';
import { ago } from './format.js';
import { modelSource } from '../../js/flavor.js';
import { confirmDialog } from '../../js/dialog.js';
import { accountView, searchRows, toggled, tokenFacts, tokensBy } from './oc-view.js';

const $ = (s) => document.querySelector(s);

/** The page's static words and Claude-only parts (once, at load). */
export function setupPage() {
  document.documentElement.dataset.backend = 'opencode';
  $('#h-account').textContent = 'Account';
  $('#sec-firstrun .lead').textContent = 'Two steps, once: the Linux system sessions run in, and OpenCode.';
  $('#sec-claudemd .lead').innerHTML = 'Your global <code>AGENTS.md</code>: OpenCode reads it in every session (read-only there).';
  $('label[for="claudemd"]').textContent = 'Global AGENTS.md';
  for (const id of ['#account-state', '#account-detail', '#login-idle', '#login-flow']) $(id).hidden = true;
  $('#allow-older').closest('label').hidden = true;
  // The Server card: tokens of the last 24 hours instead of the plan's windows.
  const five = $('#usage-five'), week = $('#usage-week');
  five.previousElementSibling.textContent = 'Tokens in (24 h)';
  week.previousElementSibling.textContent = 'Tokens out (24 h)';
  // Statistics: tokens instead of cost and plan usage.
  const usageBox = $('#chart-usage').parentElement;
  usageBox.querySelector('h3').textContent = 'Tokens by browser';
  usageBox.querySelector('details').hidden = true;
  const modelsBox = $('#chart-models').parentElement;
  modelsBox.querySelector('h3').textContent = 'Tokens by model';
  modelsBox.querySelector('.chart-note').textContent = 'Tokens in and out per model, as OpenCode reports them.';
}

export function createOc({ call, el, icon, errText, compact, shortId, reloadModels, settingsChanged }) {
  let status = null;
  let poll = null;
  let settings = null;
  let query = '';
  let searchTimer = null;
  let results = null;

  /** OpenRouter's models are in the pool (signed in, the key not refused); null before the first status. */
  let pool = null;

  // ---- the account card: OpenRouter's sign-in ----
  const box = el('div', { id: 'oc-account', class: 'oc-account' });
  $('#account-note').before(box);
  const orState = el('p', { class: 'account-state' });
  const orDetail = el('p', { class: 'note account-detail' });
  const signIn = el('button', { class: 'btn btn-primary', type: 'button', text: 'Sign in with OpenRouter', onclick: start });
  const reopen = el('button', { class: 'btn', type: 'button', onclick: () => status?.openrouter?.url && bridge.openUrl(status.openrouter.url) },
    icon('open'), document.createTextNode('Open again'));
  const cancel = el('button', { class: 'btn', type: 'button', text: 'Cancel', onclick: () => act('openrouter/cancel') });
  const signOut = el('button', { class: 'btn btn-stop', type: 'button', text: 'Sign out', onclick: doSignOut });
  const note = el('p', { class: 'note', role: 'status', 'aria-live': 'polite' });
  const orBlock = el('div', { class: 'oc-or' }, orState, orDetail,
    el('div', { class: 'actions' }, signIn, reopen, cancel, signOut), note);
  box.replaceChildren(orBlock);

  async function act(path) {
    try { status = { ...status, openrouter: await call('POST', path) }; render(); } catch (e) { note.textContent = errText(e); }
  }

  async function start() {
    note.textContent = '';
    try {
      const r = await call('POST', 'openrouter/start');
      status = { ...status, openrouter: r };
      render();
      bridge.openUrl(r.url);
    } catch (e) { note.textContent = `Couldn’t start: ${errText(e)}`; }
  }

  async function doSignOut() {
    if (!(await confirmDialog('This deletes the key on the phone; OpenRouter’s models aren’t offered any more '
      + '(OpenCode’s keep working).\n\nTo revoke the key itself, delete it at openrouter.ai/settings/keys.', { title: 'Sign out of OpenRouter?', ok: 'Sign out', danger: true }))) return;
    try {
      const r = await call('POST', 'signout');
      status = { ...status, signedIn: false, auth: r.auth ?? { rejected: false } };
      render();
      note.textContent = 'Signed out. To revoke the key itself, delete it at https://openrouter.ai/settings/keys.';
    } catch (e) { note.textContent = errText(e); }
  }

  /** Whether OpenRouter still takes the key (the server asks at most once a minute). */
  async function check() {
    if (!status?.signedIn) return;
    try {
      const r = await call('POST', 'openrouter/check');
      status = { ...status, auth: r.auth ?? status.auth };
      render();
    } catch { /* the status poll reports errors */ }
  }

  function render() {
    if (!status) return;
    const v = accountView(status);
    // The Models card's OpenRouter group: greyed out with a hint until signed in.
    search.disabled = !v.pool;
    showAll.disabled = !v.pool;
    hint.hidden = v.pool;
    hintText.textContent = v.hint ?? '';
    if (pool !== v.pool) {
      const first = pool == null;
      pool = v.pool;
      loadResults();
      if (!first) reloadModels?.(); // other models in the pool: the list follows
    }
    orState.dataset.state = v.state;
    orState.replaceChildren(icon(v.state === 'in' ? 'ok' : 'todo'), document.createTextNode(v.title));
    orDetail.textContent = v.detail;
    orDetail.hidden = !v.detail;
    signIn.hidden = !v.signIn;
    signIn.textContent = v.signIn ?? '';
    signIn.className = v.state === 'in' ? 'btn' : 'btn btn-primary';
    reopen.hidden = !v.cancel;
    cancel.hidden = !v.cancel;
    signOut.hidden = !v.signOut || v.cancel;
    if (v.note) note.textContent = v.note;
    const waiting = v.state === 'waiting';
    if (waiting && !poll) poll = setInterval(async () => {
      try {
        const s = await call('GET', 'status');
        const was = status?.openrouter?.state;
        status = s;
        render();
        if (s.openrouter?.state === 'success' && was !== 'success') check();
      } catch { /* shown by the status poll */ }
    }, 1000);
    if (!waiting && poll) { clearInterval(poll); poll = null; }
  }

  // ---- the Models card's OpenRouter group: its rows are the shared list's
  // (switch and efforts), each with Remove; under them a search to add OpenRouter's free models.
  // Adding and removing are saved at once, like every change in the card. Signed out: greyed out
  // with a sign-in hint. ----
  const search = el('input', { class: 'input', type: 'search', placeholder: 'Search to add (e.g. gemma)',
    'aria-label': 'Search OpenRouter’s free models to add', autocomplete: 'off', spellcheck: 'false' });
  const showAll = el('button', { class: 'btn', type: 'button', text: 'Show all', onclick: () => { search.value = ''; query = ''; all = true; loadResults(); } });
  const rows = el('ul', { class: 'oc-rows', 'aria-label': 'OpenRouter’s free models', hidden: true });
  const listNote = el('p', { class: 'note', role: 'status', 'aria-live': 'polite' });
  const hintText = document.createTextNode('');
  const hint = el('p', { class: 'note oc-hint' }, hintText,
    el('a', { href: '#sec-account', text: 'Sign in with OpenRouter', onclick: (e) => { e.preventDefault(); $('#sec-account').scrollIntoView({ behavior: 'smooth' }); } }),
    document.createTextNode(' (Account).'));
  const list = el('div', { id: 'oc-add', class: 'oc-add' }, hint, el('div', { class: 'oc-search' }, search, showAll), rows, listNote);
  let all = false;
  search.addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => { query = search.value.trim(); all = false; loadResults(); }, 250);
  });

  async function loadResults() {
    if (!pool || (!query && !all)) { results = null; renderRows(); listNote.textContent = ''; return; }
    listNote.textContent = 'Loading…';
    try {
      const r = await call('GET', `openrouter/models${query ? `?q=${encodeURIComponent(query)}` : ''}`);
      results = r.models;
      listNote.textContent = `${results.length >= 100 ? 'The first 100' : results.length} of ${r.total} free models.`;
      renderRows();
    } catch (e) { listNote.textContent = `Couldn’t load OpenRouter’s models: ${errText(e)}`; }
  }

  function renderRows() {
    rows.hidden = !results;
    if (!results) { rows.replaceChildren(); return; }
    const allowed = new Set(settings?.openRouterModels ?? []);
    rows.replaceChildren(...searchRows(results).map((r) => {
      const on = allowed.has(r.id);
      const add = el('button', { class: 'btn btn-small', type: 'button', text: on ? 'Added' : 'Add', disabled: on || !r.canAdd,
        'aria-label': on ? `${r.name} is added` : `Add ${r.name}`, onclick: () => setAllowed(r.id, true) });
      return el('li', { class: 'oc-row', 'data-on': String(on) },
        el('span', { class: 'oc-name', text: r.name }), add,
        el('span', { class: 'oc-detail' }, el('span', { class: 'mono', text: r.id }), document.createTextNode(r.why ? ` · ${r.why}` : r.detail ? ` · ${r.detail}` : '')));
    }));
    if (!results.length) rows.append(el('li', { class: 'muted', text: 'No free model matches.' }));
  }

  /** Adds [id] to the allowlist or takes it out, saved at once; the shared list then reloads. */
  async function setAllowed(id, on) {
    try {
      settings = await call('PUT', 'settings', { openRouterModels: toggled(settings?.openRouterModels, id, on) });
      listNote.textContent = on ? `${id} added.` : `${id} removed.`;
      renderRows();
      settingsChanged?.(settings);
    } catch (e) { listNote.textContent = `Not changed: ${errText(e)}`; }
  }

  // The hooks admin.js calls (main's admin/js/flavor.js → createPart).
  return {
    /** The account card: OpenRouter's sign-in instead of Claude's. */
    account(s) { status = s; render(); },
    setSettings(s) {
      settings = s;
      if (results) renderRows();
    },
    /** The Models card's groups: OpenCode's models, then OpenRouter's with the search to add more. */
    modelGroups() {
      return [{ source: null, title: 'OpenCode' },
        { source: 'OpenRouter', title: 'OpenRouter', extra: list, off: !pool,
          empty: pool ? 'None added yet: search below to add some of OpenRouter’s free models.' : null }];
    },
    /** An OpenRouter row's Remove (takes it out of the allowlist). */
    modelExtra(f) {
      if (!modelSource(f.current)) return null;
      const id = f.current.replace(/^openrouter\//, '');
      return el('button', { class: 'btn-link oc-remove', type: 'button', text: 'Remove', 'aria-label': `Remove ${f.displayName}`,
        onclick: () => setAllowed(id, false) });
    },
    checkSignIn: check,
    /** The Server card's two token fields, from the stats' turns. */
    serverFacts(turns, now) {
      const f = tokenFacts(turns, now);
      $('#usage-five').textContent = compact(f.in);
      $('#usage-week').textContent = compact(f.out);
    },
    /** Statistics: tokens per bucket, by browser and by model (the stats model's rows). */
    stats(m, { columns, donut, modelName }) {
      const unit = m.buckets[0]?.unit ?? 'day';
      $('#h-cost').textContent = `Tokens per ${unit}`;
      columns($('#chart-cost'), m.buckets, (b) => b.tokensIn + b.tokensOut, compact, 'Tokens');
      donut($('#chart-usage'), tokensBy(m.perSession, (s) => s.remote ?? shortId(s.client)), compact, 'tokens');
      donut($('#chart-models'), tokensBy(m.perSession, (s) => (s.model ? modelName(s.model) : null)), compact, 'tokens');
    },
    /** The Models card's source line. */
    sourceText(st, now) {
      const c = st.catalog ?? {};
      const err = c.lastError ? ` The last check failed: ${c.lastError}.` : '';
      if (c.refreshing) return 'Asking OpenCode…';
      const or = (st.families ?? []).some((f) => modelSource(f.current)) ? ' OpenRouter’s: the ones you added, with OpenCode’s effort levels.' : '';
      return c.source === 'builtin' ? `OpenCode hasn’t been asked yet.${err}` : `OpenCode’s own models, checked ${ago(c.fetched, now)}.${or}${err}`;
    },
  };
}
