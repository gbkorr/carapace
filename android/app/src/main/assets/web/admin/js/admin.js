// The admin page's controller (android/app/src/main/assets/web/README.md → Admin page). Runs in
// the app's WebView, which has the admin token as an HttpOnly cookie; talks to /api/admin/…
// (android/README.md → Admin). Android-only actions go through bridge.js.

import * as bridge from './bridge.js';
import { qrSvg } from './qr.js';
import { SETTINGS, FORM_KEYS, diff, usageFacts } from './settings-meta.js';
import * as MV from './models-view.js';
import { RANGES, model, sinceFor } from './statsmodel.js';
import { columns, timeline, bucketLabel, usageLines, donut } from './charts.js';
import { loginView, checklist, accountView, tlsView } from './views.js';
import { createSystemUi } from './system-ui.js';
import { debianDate } from './system-view.js';
import { ago, bytes, compact, dateTime, duration, shortId, usd } from './format.js';
import { snapPixelArt } from '../../js/pixels.js';
import { highestFirst, modelSource } from '../../js/models.js';
import { tileCards } from './tiles.js';
import { setupPage, createPart } from './flavor.js';
import { confirmDialog } from '../../js/dialog.js';

snapPixelArt();
// The flavor's changes to the page (admin/js/flavor.js; OpenCarapace's: its account card, allowlist, token counts).
setupPage();
tileCards(document.getElementById('main'));

const $ = (s) => document.querySelector(s);

const state = {
  status: null,
  login: null,
  settings: null,
  claudeMd: null, // the saved text
  range: localStorage.getItem('carapace.admin.range') || '7d',
  stats: null,
  sessions: [],
  pairUrl: null,
  loginPoll: null,
  models: null, // GET /api/admin/models
  modelsSaved: null, // the draft as saved
  modelsDraft: null,
};

// ---- API ----------------------------------------------------------------------------------

class ApiError extends Error {
  constructor(status, msg) { super(msg); this.status = status; }
}

async function call(method, path, body) {
  let r;
  try {
    r = await fetch(`/api/admin/${path}`, {
      method, credentials: 'same-origin', cache: 'no-store',
      headers: body !== undefined ? { 'Content-Type': 'application/json' } : {},
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  } catch {
    throw new ApiError(0, 'The server isn’t answering.');
  }
  let data = null;
  try { data = await r.json(); } catch { /* not JSON */ }
  if (!r.ok) throw new ApiError(r.status, data?.error || `HTTP ${r.status}`);
  return data;
}

function pageError(msg) {
  const e = $('#page-error');
  e.textContent = msg ?? '';
  e.hidden = !msg;
}

function errText(e) {
  if (e.status === 403 || e.status === 404) return 'This page only works inside the Carapace app.';
  return e.message;
}

function el(tag, attrs = {}, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v == null || v === false) continue;
    if (k === 'text') e.textContent = v;
    else if (k === 'class') e.className = v;
    else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else e.setAttribute(k, v === true ? '' : v);
  }
  for (const k of kids) if (k != null) e.append(k);
  return e;
}

function icon(id) {
  const s = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  s.setAttribute('aria-hidden', 'true');
  const u = document.createElementNS('http://www.w3.org/2000/svg', 'use');
  u.setAttribute('href', `#i-${id}`);
  s.append(u);
  return s;
}

function flash(target, msg, ms = 2500) {
  target.textContent = msg;
  clearTimeout(target._t);
  target._t = setTimeout(() => { target.textContent = ''; }, ms);
}

// ---- server -------------------------------------------------------------------------------

/** False while the server is stopped (the app answers the status itself then; nothing else can be read or saved). */
function serverUp() { return state.status?.server !== 'stopped'; }

async function refreshStatus() {
  try {
    const s = await call('GET', 'status');
    const was = state.status?.server;
    state.status = s;
    pageError(null);
    // Started or stopped (here, or from the notification): load the page afresh in the new state.
    if (was && was !== s.server) { location.reload(); return; }
    renderStatus();
    if (!serverUp()) return;
    if (!state.login || state.login.state !== s.login?.state) setLogin({ ...s.login, signedIn: s.signedIn });
  } catch (e) {
    pageError(errText(e));
    const pill = $('#server-pill');
    pill.dataset.state = 'error';
    pill.textContent = e.status ? 'No access' : 'Not answering';
  }
}

/** While the server is stopped, everything that needs it is greyed out (inert) with a short note. */
function renderOffline() {
  const off = !serverUp();
  document.body.classList.toggle('stopped', off);
  for (const sec of document.querySelectorAll('[data-needs-server]')) {
    sec.inert = off;
    let note = sec.querySelector(':scope > .offline-note');
    if (off && !note) {
      note = el('p', { class: 'offline-note', text: sec.dataset.needsServer === 'change' ? 'Start the server to change these.' : 'Start the server to see or change this.' });
      sec.querySelector('h2, .stats-head')?.after(note);
    }
    if (note) note.hidden = !off;
  }
  if (off) {
    $('#rootfs-reinstall').hidden = true;
  }
}

function renderStatus() {
  const s = state.status;
  const up = serverUp();
  const pill = $('#server-pill');
  pill.dataset.state = up ? 'running' : state.starting ? 'starting' : 'stopped';
  pill.textContent = up ? (s.lanUrl ? 'Serving' : 'Serving (no Wi-Fi)') : state.starting ? 'Starting…' : 'Stopped';
  const cv = s.system?.claude?.version;
  const deb = debianDate(s.system?.rootfs?.info);
  $('#versions').textContent = `${s.version}${s.debug ? ' (debug)' : ''}${cv ? ` · Claude Code ${cv}` : ''}${deb ? ` · ${deb}` : ''}`;
  $('#server-facts').hidden = !up;
  $('#lan-url').textContent = s.lanUrl ?? 'No Wi-Fi address';
  if (up) {
    $('#uptime').textContent = duration(s.uptimeMs);
    const c = s.counts ?? {};
    $('#count-turns').textContent = `${c.running ?? 0} running${c.queued ? `, ${c.queued} queued` : ''}`;
    $('#count-conns').textContent = String(s.openConnections ?? 0);
    if (part?.serverFacts) part.serverFacts(state.stats?.turns, s.now ?? Date.now());
    else renderUsage(s.usage, s.now ?? Date.now());
  }
  $('#stop-server').hidden = !bridge.inApp || !up;
  $('#start-server').hidden = !bridge.inApp || up;
  $('#start-server').disabled = !!state.starting;
  $('#server-note').textContent = up
    ? 'Stopping ends every session’s Claude Code (their files stay).'
    : 'Stopped: browsers on your network can’t reach Carapace.' + (bridge.inApp ? '' : ' Open the Carapace app to start it.');
  renderOffline();
  renderChecklist();
  if (s.system) system.update(s.system, s.signedIn && !s.auth?.rejected, !!(s.signedIn && s.auth?.rejected));
  if (s.stats) {
    $('#stats-files').textContent = `Kept: ${s.stats.months.length ? `${s.stats.months[0]} to ${s.stats.months[s.stats.months.length - 1]}` : 'nothing yet'}`
      + ` (${bytes(s.stats.bytes)}; the last ${s.stats.keepMonths} months are kept).`;
  }
  // Stopped: Start comes first; the checklist below says what's still missing.
  if (!up) { $('#sec-firstrun').hidden = true; renderPairing(); return; }
  if (s.pairUrl !== state.pairUrl || s.tls?.fingerprint !== state.tlsShown?.fingerprint || s.tls?.https !== state.tlsShown?.https) {
    state.pairUrl = s.pairUrl;
    state.tlsShown = s.tls;
    renderPairing();
  }
  renderAccount();
}

/** The plan's 5-hour and weekly limits (fields of their own). */
function renderUsage(u, now) {
  const f = usageFacts(u, now);
  for (const [id, x] of [['usage-five', f.five], ['usage-week', f.week]]) {
    const dd = $(`#${id}`);
    dd.classList.toggle('full', x.full);
    dd.replaceChildren(el('span', { text: x.value }), x.sub ? el('span', { class: 'dd-sub', text: x.sub }) : null);
  }
}

$('#stop-server').addEventListener('click', async () => {
  if (!(await confirmDialog('Every session’s Claude Code stops; browsers can’t reach Carapace until you start it again.', { title: 'Stop the server?', ok: 'Stop', danger: true }))) return;
  bridge.stopServer();
});
$('#start-server').addEventListener('click', () => {
  if (!bridge.startServer()) return;
  state.starting = true;
  renderStatus();
  // The status poll sees it running and reloads the page into the live state.
  setTimeout(() => { state.starting = false; if (state.status) renderStatus(); }, 30000);
});

// ---- setup checklist ----------------------------------------------------------------------

function renderChecklist() {
  const items = checklist(bridge.checklist(), state.status);
  // Stopped: the server's items can't be acted on (only Android's settings can).
  if (!serverUp()) for (const it of items) if (['setup', 'signin', 'claude-retry', 'linux-retry'].includes(it.action)) it.action = null;
  $('#checklist').replaceChildren(...items.map((it) => el('li', { class: 'check', 'data-state': it.state, 'data-id': it.id },
    icon(it.state === 'ok' ? 'ok' : it.state === 'todo' ? 'todo' : 'unknown'),
    el('span', { class: 'check-title', text: it.title }),
    it.action ? el('button', { class: 'btn', type: 'button', text: it.actionLabel, onclick: () => checkAction(it.action) }) : el('span'),
    el('span', { class: 'check-why', text: it.why }))));
}

function checkAction(name) {
  if (name === 'signin') { $('#sec-account').scrollIntoView({ behavior: 'smooth' }); startLogin(); return; }
  if (name === 'setup') { ($('#sec-firstrun').hidden ? $('#sec-setup') : $('#sec-firstrun')).scrollIntoView({ behavior: 'smooth' }); return; }
  if (name === 'claude-retry') { system.installClaude(); return; }
  if (name === 'linux-retry') { system.updateLinux(); return; }
  bridge.action(name);
}

// ---- pairing ------------------------------------------------------------------------------

function renderPairing() {
  const url = serverUp() ? state.pairUrl : null;
  $('#pair-url').textContent = url ?? (serverUp() ? 'No Wi-Fi address: connect the phone to Wi-Fi.' : '–');
  $('#qr').replaceChildren(...(url ? [qrSvg(url)] : []));
  $('#qr').hidden = !url;
  $('#copy-pair').disabled = !url;
  $('#share-pair').disabled = !url;
  const t = tlsView(serverUp() ? state.status?.tls : null);
  $('#tls-text').textContent = t.text;
  $('#tls-fp').textContent = t.fingerprint ? t.fingerprint.join('\n') : '';
  $('#tls-fp').hidden = !t.fingerprint;
  $('#plain-http').checked = t.plain;
}

$('#plain-http').addEventListener('change', async (ev) => {
  const on = ev.target.checked;
  if (on && !(await confirmDialog('Anything on your network can then read and change the traffic: your conversations, files and the pairing link.', { title: 'Use plain HTTP?', ok: 'Use plain HTTP', danger: true }))) {
    ev.target.checked = false;
    return;
  }
  try {
    state.settings = await call('PUT', 'settings', { plainHttp: on });
    await refreshStatus();
    renderPairing();
    flash($('#pair-msg'), on ? 'Plain HTTP: not encrypted. This is the new link.' : 'HTTPS again. This is the new link.', 6000);
  } catch (e) {
    ev.target.checked = !on;
    flash($('#pair-msg'), `Not changed: ${errText(e)}`, 6000);
  }
});

$('#copy-pair').addEventListener('click', async () => {
  flash($('#pair-msg'), (await bridge.copy(state.pairUrl)) ? 'Copied.' : 'Couldn’t copy: select the link and copy it.');
});
$('#share-pair').addEventListener('click', async () => {
  if (!(await bridge.share(state.pairUrl))) flash($('#pair-msg'), 'Sharing isn’t available here: copy the link instead.');
});
$('#unpair').addEventListener('click', async () => {
  if (!(await confirmDialog('Each browser has to scan the new code to use Carapace again.', { title: 'Unpair every device?', ok: 'Unpair all', danger: true }))) return;
  try {
    const r = await call('POST', 'pairing/rotate');
    state.pairUrl = r.pairUrl;
    renderPairing();
    $('#sec-pair .danger-zone').open = false;
    flash($('#pair-msg'), 'All devices unpaired. This is the new link.', 6000);
  } catch (e) { flash($('#pair-msg'), `Failed: ${errText(e)}`, 6000); }
});

// ---- account / sign-in --------------------------------------------------------------------

function setLogin(l) {
  state.login = l;
  renderAccount();
  const active = ['starting', 'waiting_code', 'submitting'].includes(l?.state);
  if (active && !state.loginPoll) state.loginPoll = setInterval(pollLogin, 1000);
  if (!active && state.loginPoll) { clearInterval(state.loginPoll); state.loginPoll = null; }
}

async function pollLogin() {
  try {
    const l = await call('GET', 'login');
    const was = state.login?.state;
    setLogin(l);
    if (l.state === 'success' && was !== 'success') {
      if (state.status) { state.status.signedIn = true; state.status.auth = l.auth ?? { rejected: false }; }
      renderChecklist();
    }
  } catch { /* the status poll reports errors */ }
}

function renderAccount() {
  if (part?.account) { part.account(state.status); return; }
  const l = state.login ?? {};
  const signedIn = l.signedIn ?? state.status?.signedIn ?? false;
  const auth = state.status?.auth ?? l.auth ?? null;
  const v = loginView(l);
  const av = accountView(signedIn, auth);
  const acc = $('#account-state');
  acc.dataset.state = av.state;
  acc.replaceChildren(icon(av.state === 'in' ? 'ok' : 'todo'), document.createTextNode(av.title));
  $('#account-detail').textContent = av.detail;
  $('#account-detail').hidden = !av.detail;
  $('#login-idle').hidden = v.flow;
  $('#sign-in').textContent = av.signInLabel;
  $('#sign-in').className = av.primary ? 'btn btn-primary' : 'btn';
  $('#sign-out').hidden = !signedIn;
  $('#login-flow').hidden = !v.flow;
  $('#login-wait').hidden = v.linkReady;
  $('#login-link').hidden = !v.linkReady;
  if (l.url) $('#login-url').textContent = l.url;
  $('#step-link').dataset.done = String(v.linkDone);
  const code = $('#code');
  code.disabled = !v.codeEnabled;
  $('#submit-code').disabled = !v.codeEnabled;
  const st = $('#login-status');
  st.textContent = v.status;
  st.dataset.kind = v.kind;
  $('#cancel-login').textContent = v.cancel;
  if (l.state === 'success') {
    $('#account-note').textContent = 'Signed in. Sessions pick up the new sign-in when their Claude Code next starts (idle ones were restarted).';
  } else if (!signedIn && !v.flow) {
    $('#account-note').textContent = 'Sign in once with your Claude subscription (Pro or Max). The app keeps a token for a year; it never leaves the phone.';
  } else if (!v.flow) {
    $('#account-note').textContent = '';
  }
}

async function startLogin() {
  $('#code').value = '';
  try {
    setLogin(await call('POST', 'login/start'));
  } catch (e) {
    setLogin({ state: 'failed', message: errText(e), signedIn: state.status?.signedIn });
  }
}

$('#sign-in').addEventListener('click', startLogin);
$('#open-login').addEventListener('click', () => { if (state.login?.url) bridge.openUrl(state.login.url); });
$('#copy-login').addEventListener('click', async () => {
  if (state.login?.url) flash($('#login-status'), (await bridge.copy(state.login.url)) ? 'Link copied.' : 'Couldn’t copy.');
});
$('#code-form').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const code = $('#code').value.trim();
  if (!code) { $('#code').setAttribute('aria-invalid', 'true'); return; }
  $('#code').removeAttribute('aria-invalid');
  try {
    setLogin(await call('POST', 'login/code', { code }));
    $('#code').value = '';
  } catch (e) {
    const st = $('#login-status');
    st.textContent = e.message;
    st.dataset.kind = 'error';
    $('#code').setAttribute('aria-invalid', 'true');
  }
});
$('#cancel-login').addEventListener('click', async () => {
  try {
    const active = ['starting', 'waiting_code', 'submitting'].includes(state.login?.state);
    setLogin(await call('POST', active ? 'login/cancel' : 'login/reset'));
    if (active) await call('POST', 'login/reset').then(setLogin);
  } catch (e) { pageError(errText(e)); }
});
$('#sign-out').addEventListener('click', async () => {
  if (!(await confirmDialog('Sessions can’t talk to Claude until you sign in again.\n\n'
    + 'This deletes the token on the phone. To revoke it everywhere, also remove it at claude.ai/settings/claude-code.', { title: 'Sign out?', ok: 'Sign out', danger: true }))) return;
  try {
    const r = await call('POST', 'signout');
    if (state.status) { state.status.signedIn = false; state.status.auth = r.auth ?? { rejected: false }; }
    setLogin(r);
    $('#account-note').textContent = `Signed out. ${r.recycled ? `${r.recycled} idle session(s) restarted without the token. ` : ''}`
      + 'A turn running right now keeps the old sign-in until its Claude Code exits. '
      + 'To revoke the token itself, remove it at https://claude.ai/settings/claude-code.';
    renderChecklist();
  } catch (e) { pageError(errText(e)); }
});

// ---- CLAUDE.md ----------------------------------------------------------------------------

async function loadClaudeMd() {
  try {
    const r = await call('GET', 'claude-md');
    state.claudeMd = r.text;
    $('#claudemd').value = r.text;
    claudeMdDirty();
  } catch (e) { flash($('#claudemd-msg'), `Couldn’t load: ${errText(e)}`, 8000); }
}

function claudeMdDirty() {
  const dirty = state.claudeMd != null && $('#claudemd').value !== state.claudeMd;
  $('#save-claudemd').disabled = !dirty;
  $('#revert-claudemd').disabled = !dirty;
  if (dirty) $('#claudemd-msg').textContent = 'Unsaved changes';
  else if ($('#claudemd-msg').textContent === 'Unsaved changes') $('#claudemd-msg').textContent = '';
}

$('#claudemd').addEventListener('input', claudeMdDirty);
$('#revert-claudemd').addEventListener('click', () => { $('#claudemd').value = state.claudeMd ?? ''; claudeMdDirty(); });
$('#save-claudemd').addEventListener('click', async () => {
  const text = $('#claudemd').value;
  try {
    await call('PUT', 'claude-md', { text });
    state.claudeMd = text;
    claudeMdDirty();
    flash($('#claudemd-msg'), 'Saved. New turns use it.');
  } catch (e) { flash($('#claudemd-msg'), `Not saved: ${errText(e)}`, 8000); }
});

// ---- settings -----------------------------------------------------------------------------

function renderSettingsForm() {
  const form = $('#settings-form');
  const select = (key, options, label) => el('select', { id: `set-${key}`, name: key, class: 'select', 'aria-label': label, onchange: settingsDirty },
    ...options.map((o) => el('option', { value: String(o.value), text: o.label })));
  form.replaceChildren(...SETTINGS.map((m) => {
    const help = el('span', { class: 'help', id: `help-${m.key}`, text: m.help });
    const err = el('span', { class: 'err', id: `err-${m.key}`, hidden: true });
    if (m.kind === 'switch') {
      return el('div', { class: 'field field-switch', 'data-key': m.key },
        el('label', { class: 'switch' }, el('input', { id: `set-${m.key}`, name: m.key, type: 'checkbox', role: 'switch', 'aria-describedby': `help-${m.key}`, onchange: settingsDirty }),
          el('span', { text: m.label })),
        help, err);
    }
    if (m.kind === 'select') {
      const ctl = el('span', { class: 'unit-input selects' }, select(m.key, m.options, m.label));
      return el('div', { class: 'field', 'data-key': m.key }, el('label', { for: `set-${m.key}`, text: m.label }), ctl, help, err);
    }
    const input = el('input', { id: `set-${m.key}`, name: m.key, class: 'input', type: 'text', inputmode: m.integer ? 'numeric' : 'decimal',
      autocomplete: 'off', 'aria-describedby': `help-${m.key}`, oninput: settingsDirty });
    return el('div', { class: 'field', 'data-key': m.key },
      el('label', { for: `set-${m.key}`, text: m.label }),
      el('span', { class: 'unit-input' }, input, el('span', { class: 'unit', text: m.unit })),
      help, err);
  }));
}

function settingsValues() {
  return Object.fromEntries(FORM_KEYS.map((k) => {
    const e = $(`#set-${k}`);
    return [k, e.type === 'checkbox' ? e.checked : e.value];
  }));
}

function settingsDirty() {
  const { patch, errors } = diff(settingsValues(), state.settings);
  for (const m of SETTINGS) {
    const e = $(`#err-${m.key}`);
    e.textContent = errors[m.key] ?? '';
    e.hidden = !errors[m.key];
    $(`#set-${m.key}`).toggleAttribute('aria-invalid', !!errors[m.key]);
    // A field that only matters while a switch is on (the fixed usage share's percentage).
    if (m.showIf) $(`#set-${m.key}`).closest('.field').hidden = !$(`#set-${m.showIf}`).checked;
  }
  $('#save-settings').disabled = !Object.keys(patch).length || Object.keys(errors).length > 0 || !serverUp();
}

function fillSettings() {
  for (const k of FORM_KEYS) {
    const e = $(`#set-${k}`);
    const v = state.settings?.[k];
    if (e.type === 'checkbox') e.checked = !!v;
    else e.value = v == null ? '' : String(v);
  }
  settingsDirty();
}

async function loadSettings() {
  try {
    state.settings = await call('GET', 'settings');
    fillSettings();
    part?.setSettings?.(state.settings);
  } catch (e) { flash($('#settings-msg'), `Couldn’t load: ${errText(e)}`, 8000); }
}

$('#settings-form').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const { patch, errors } = diff(settingsValues(), state.settings);
  if (Object.keys(errors).length || !Object.keys(patch).length) return;
  try {
    state.settings = await call('PUT', 'settings', patch);
    fillSettings();
    flash($('#settings-msg'), 'Saved.');
  } catch (e) {
    flash($('#settings-msg'), `Not saved: ${e.message}`, 8000);
  }
});

// ---- models -------------------------------------------------------------------------------

function modelName(value) {
  return state.models?.models?.find((m) => m.value === value)?.displayName ?? value;
}

/** A new list; [keepEdits]: changes not saved yet stay (a save on its way, or the flavor's part reloading it: OpenCarapace's allowlist). */
function setModels(r, keepEdits = false) {
  state.models = r;
  const saved = MV.draftFrom(r, state.settings);
  state.modelsDraft = MV.rebase(keepEdits ? state.modelsDraft : null, state.modelsSaved, saved, r);
  state.modelsSaved = saved;
  renderModels();
}

async function loadModels(keepEdits = false) {
  try {
    setModels(await call('GET', 'models'), keepEdits);
  } catch (e) { flash($('#models-msg'), `Couldn’t load: ${errText(e)}`, 8000); }
}

/**
 * Every change is saved at once, one PUT after another; the list is read back
 * after each. While more are queued, their changes stay in the draft; the last one takes the
 * server's word for everything. A failure shows why and goes back to what's saved.
 */
let modelsSaving = Promise.resolve();
let modelsPending = 0;
function changeModels(edit) {
  edit(state.modelsDraft);
  renderModels();
  modelsPending++;
  modelsSaving = modelsSaving.then(async () => {
    try {
      const patch = MV.patchFor(state.modelsDraft, state.modelsSaved);
      if (!patch) return;
      state.settings = await call('PUT', 'settings', patch);
      setModels(await call('GET', 'models'), modelsPending > 1);
      flash($('#models-msg'), 'Saved.');
    } catch (e) {
      flash($('#models-msg'), `Not saved: ${errText(e)}`, 8000);
      await loadModels();
    } finally { modelsPending--; }
  });
}

function select(id, label, options, value, onchange, disabled = false) {
  const s = el('select', { id, class: 'input select', 'aria-label': label, disabled, onchange: (ev) => onchange(ev.target.value) },
    ...options.map(([v, t]) => el('option', { value: v, text: t })));
  s.value = value;
  return s;
}

/** One model (family): its switch and name, a detail line, its efforts if it has levels, and the flavor's extra (OpenRouter's Remove). */
function modelRow(f, st, d, group) {
  const r = d.families[f.family];
  const on = r.enabled;
  const sw = el('input', { type: 'checkbox', role: 'switch', id: `mfam-${f.family}`,
    onchange: (ev) => changeModels((dd) => MV.setEnabled(dd, st, f.family, ev.target.checked)) });
  sw.checked = on;
  const maxes = MV.maxOptions(f);
  const defs = MV.defaultOptions(f, r.maxEffort);
  const effort = maxes.length ? el('span', { class: 'mrow-effort' },
    el('label', {}, 'Default', select(`mdef-${f.family}`, `${f.displayName}: default effort`, highestFirst(defs).map((l) => [l, l]),
      defs.includes(r.defaultEffort) ? r.defaultEffort : defs.at(-1), (v) => changeModels((dd) => MV.setDefaultEffort(dd, f.family, v)), !on)),
    el('label', {}, 'Max', select(`mmax-${f.family}`, `${f.displayName}: maximum effort`, highestFirst(maxes).map((l) => [l, l]), r.maxEffort,
      (v) => changeModels((dd) => MV.setMax(dd, f.family, v)), !on))) : null;
  return el('li', { class: 'mrow', 'data-family': f.family, 'data-on': String(on) },
    el('label', { class: 'switch mrow-switch' }, sw, el('span', { class: 'mrow-name', text: f.displayName })),
    el('span', { class: 'mrow-detail', text: MV.detailText(f, st, [group.title, group.source].filter(Boolean)) }),
    effort, ((x) => (x ? el('span', { class: 'mrow-extra' }, x) : null))(part?.modelExtra?.(f)));
}

/** The groups' boxes, made once (their extra parts, e.g. OpenRouter's search, keep their state). */
const modelBoxes = new Map();

function renderModels() {
  const st = state.models;
  const d = state.modelsDraft;
  const list = $('#models-list');
  if (!st || !d) return;
  const now = Date.now();
  $('#models-source').textContent = part?.sourceText?.(st, now) ?? MV.sourceText(st.catalog, ago, now);
  // Re-rendered on each change: keep the focus on the control that had it (by id).
  const focused = list.contains(document.activeElement) ? document.activeElement.id : null;
  // Carapace: one group, no heading; the flavor's part may name several (admin/js/flavor.js).
  const groups = MV.grouped(st, part?.modelGroups?.(st) ?? [{ source: null, title: null }], modelSource);
  groups.forEach((g, i) => {
    const k = g.source ?? '';
    let box = modelBoxes.get(k);
    if (!box) {
      const rows = el('ul', { class: 'mrows', 'aria-label': g.title ? `${g.title} models` : 'Models' });
      box = { sec: el('div', { class: 'mgroup', 'data-source': k }, g.title ? el('h3', { class: 'mgroup-title', text: g.title }) : null, rows, g.extra ?? null), rows };
      modelBoxes.set(k, box);
    }
    box.sec.dataset.off = String(!!g.off);
    box.rows.replaceChildren(...g.families.map((f) => modelRow(f, st, d, g)),
      ...(g.families.length || !g.empty ? [] : [el('li', { class: 'mempty', text: g.empty })]));
    box.rows.hidden = !g.families.length && !g.empty;
    if (list.children[i] !== box.sec) list.insertBefore(box.sec, list.children[i] ?? null);
  });
  if (focused && !list.contains(document.activeElement)) document.getElementById(focused)?.focus();
  const opts = MV.defaultModelOptions(d, st);
  const dm = $('#default-model');
  dm.replaceChildren(...(opts.length ? opts : [['', 'None']]).map(([v, t]) => el('option', { value: v, text: t })));
  dm.value = opts.some(([v]) => v === d.defaultModel) ? d.defaultModel : (opts[0]?.[0] ?? '');
  dm.disabled = !opts.length;
  $('#allow-older').checked = d.olderModels;
  const un = MV.unavailableText(st);
  $('#models-unavailable').textContent = un ?? '';
  $('#models-unavailable').hidden = !un;
  const warn = MV.warning(d, st);
  $('#models-warn').textContent = warn ?? '';
  $('#models-warn').hidden = !warn;
}

$('#default-model').addEventListener('change', (e) => changeModels((d) => { d.defaultModel = e.target.value || null; }));
$('#allow-older').addEventListener('change', (e) => changeModels((d) => { d.olderModels = e.target.checked; }));
// ---- stats --------------------------------------------------------------------------------

function renderRange() {
  $('#range').replaceChildren(...RANGES.map((r) => el('button', {
    type: 'button', role: 'radio', 'aria-checked': String(r.id === state.range), text: r.label,
    onclick: () => { state.range = r.id; localStorage.setItem('carapace.admin.range', r.id); renderRange(); loadStats(); },
  })));
}

async function loadStats() {
  const body = $('#stats-body');
  body.classList.add('loading'); // keeps the previous render, dimmed
  try {
    const now = Date.now();
    const [st, ss] = await Promise.all([call('GET', `stats?since=${sinceFor(state.range, now)}`), call('GET', 'sessions')]);
    state.stats = st;
    state.sessions = ss.sessions ?? [];
    renderStats();
  } catch (e) {
    $('#tiles').replaceChildren(el('p', { class: 'muted', text: `Couldn’t load statistics: ${errText(e)}` }));
  } finally {
    body.classList.remove('loading');
  }
}

function tile(label, value, sub) {
  return el('div', { class: 'tile' }, el('div', { class: 'tile-label', text: label }),
    el('div', { class: 'tile-value', text: value }), sub ? el('div', { class: 'tile-sub', text: sub }) : null);
}

function table(headers, rows) {
  return el('table', { class: 'data' },
    el('thead', {}, el('tr', {}, ...headers.map(([h, num]) => el('th', { class: num ? 'num' : null, scope: 'col', text: h })))),
    el('tbody', {}, ...rows.map((r) => el('tr', {}, ...r.map((c, i) => {
      const td = el('td', { class: headers[i][1] ? 'num' : headers[i][2] ?? null });
      if (c instanceof Node) td.append(c); else td.textContent = c;
      return td;
    })))));
}

function renderStats() {
  if (!state.stats) return;
  const now = state.stats.now ?? Date.now();
  const m = model(state.stats, state.sessions, state.range, now, (v) => state.models?.models?.find((x) => x.value === v)?.resolvedModel ?? v);
  const t = m.totals;
  $('#tiles').replaceChildren(
    tile('Turns', compact(t.turns), t.errors ? `${t.errors} failed` : null),
    tile('Cost', usd(t.costUsd), 'as Claude Code reports it'),
    tile('Tokens in', compact(t.tokensIn), 'incl. cache'),
    tile('Tokens out', compact(t.tokensOut)),
    tile('Sessions started', compact(t.sessionsCreated)),
    tile('Connected', duration(t.connectedMs), `${t.clients} device${t.clients === 1 ? '' : 's'}, ${t.connections} connection${t.connections === 1 ? '' : 's'}`),
  );
  timeline($('#chart-conns'), m.clients, m.from, m.to);
  const unit = m.buckets[0]?.unit ?? 'day';
  $('#h-cost').textContent = `Cost per ${unit}`;
  $('#h-turns').textContent = `Turns per ${unit}`;
  columns($('#chart-cost'), m.buckets, (b) => b.costUsd, usd, 'Cost');
  columns($('#chart-turns'), m.buckets, (b) => b.turns, compact, 'Turns');
  usageLines($('#chart-usage'), m.usage, m.from, m.to);
  donut($('#chart-models'), m.byModel);
  if (part?.stats) { part.stats(m, { columns, donut, modelName }); part.serverFacts?.(state.stats.turns, now); }
  const readings = (state.stats.usage ?? []).filter((r) => r.time >= m.from);
  $('#table-usage').replaceChildren(readings.length
    ? table([['Read'], ['5-hour', true], ['Resets'], ['Weekly', true], ['Resets']],
      readings.map((r) => [dateTime(r.time), r.five == null ? '–' : `${r.five} %`, r.fiveResetsAt ? dateTime(r.fiveResetsAt) : '–',
        r.week == null ? '–' : `${r.week} %`, r.weekResetsAt ? dateTime(r.weekResetsAt) : '–']))
    : el('p', { class: 'muted', text: 'No readings in this period.' }));

  $('#table-conns').replaceChildren(table(
    [['Device'], ['Client'], ['Connections', true], ['Connected', true], ['Last seen'], ['Paired']],
    m.clients.map((c) => [c.remote ?? '?', shortId(c.client), String(c.connections), duration(c.totalMs),
      c.open ? 'now' : ago(c.lastSeen, now), c.paired ? dateTime(c.paired) : '–'])));
  $('#table-buckets').replaceChildren(table(
    [[unit[0].toUpperCase() + unit.slice(1)], ['Turns', true], ['Cost', true], ['Tokens in', true], ['Tokens out', true]],
    m.buckets.filter((b) => b.turns || b.costUsd).map((b) => [bucketLabel(b), String(b.turns), usd(b.costUsd), compact(b.tokensIn), compact(b.tokensOut)])));
  const sess = m.perSession;
  $('#table-sessions').replaceChildren(sess.length
    // The Session column: the browser's address, a badge while a turn runs in it.
    ? table([['Session'], ['Model'], ['Turns', true], ['Cost', true], ['Tokens in', true], ['Tokens out', true], ['Last turn']],
      sess.map((s) => [
        el('span', {}, el('span', { class: 'mono', text: s.remote ?? '–' }),
          ...(s.running ? [' ', el('span', { class: 'badge badge-running', text: 'running' })] : [])),
        s.model ? `${modelName(s.model)}${s.effort ? ` · ${s.effort}` : ''}` : '–',
        String(s.turns), usd(s.costUsd), compact(s.tokensIn), compact(s.tokensOut), ago(s.last, now)]))
    : el('p', { class: 'muted', text: 'No turns in this period.' }));
}

let resizeTimer;
new ResizeObserver(() => { clearTimeout(resizeTimer); resizeTimer = setTimeout(renderStats, 120); }).observe($('#sec-stats'));

// ---- Linux system and Claude Code (system-ui.js) -------------------------------------------

const system = createSystemUi({
  call, el, icon, errText,
  refresh: () => refreshStatus(),
  startLogin: () => { $('#sec-account').scrollIntoView({ behavior: 'smooth' }); startLogin(); },
});

// ---- the flavor's own part (admin/js/flavor.js; null in Carapace) --------------------------

const part = createPart({
  call, el, icon, flash, errText, compact, shortId,
  // Other models now (changes on their way stay).
  reloadModels: () => loadModels(true),
  // The part saved settings itself: the page's copy, and the models they offer.
  settingsChanged: (s) => { state.settings = s; loadModels(true); },
});

// ---- boot ---------------------------------------------------------------------------------

/** MainActivity calls this when the app comes back (e.g. from Android settings). */
globalThis.carapaceAdmin = {
  onResume() { if (state.status) renderChecklist(); refreshStatus(); },
};

renderSettingsForm();
renderRange();
renderPairing();
/** Asks the server to check the saved sign-in with Anthropic (free; at most once a minute server-side). */
async function checkSignIn() {
  if (part?.checkSignIn) { part.checkSignIn(); return; }
  if (!state.status?.signedIn) return;
  try {
    const r = await call('POST', 'auth/check');
    if (state.status) state.status.auth = r.auth;
    renderAccount();
    renderChecklist();
  } catch { /* the status poll reports errors */ }
}

refreshStatus().then(async () => {
  // Stopped: the app reads the statistics and settings itself (MainActivity.offlineRead);
  // the settings stay greyed out. The status poll reloads the page once the server runs.
  if (!serverUp()) { await loadSettings(); loadStats(); return; }
  checkSignIn(); loadClaudeMd(); await loadSettings(); loadModels(); loadStats();
});
// Every 3 s; every second while the Linux system is built or updated, Claude Code downloads (their progress bars) or the server starts.
let ticks = 0;
setInterval(() => { if (!document.hidden && (system.running() || state.starting || ++ticks % 3 === 0)) refreshStatus(); }, 1000);
setInterval(() => { if (!document.hidden && serverUp()) loadStats(); }, 60000);
document.addEventListener('visibilitychange', () => { if (!document.hidden) { refreshStatus(); if (serverUp()) loadStats(); } });
