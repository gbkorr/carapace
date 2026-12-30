// The first-run card's "Install the Linux system" (a build in progress: the first install or a
// Reinstall) and the setup card's "Reinstall the Linux system…" (android/README.md → The Linux system, Claude Code): rendering GET /api/admin/status's
// `system` and the buttons' API calls. The Linux system and Claude Code update themselves
// (core/LinuxUpdate.kt, core/ClaudeAutoUpdate.kt); "Try now" retries a failure. The views
// themselves are pure (system-view.js).

import { jobView, linuxJobView, buildActions, claudeStatus, setupSteps, rootfsReady } from './system-view.js';
import { ago } from './format.js';
import { confirmDialog, alertDialog } from '../../js/dialog.js';

const $ = (s) => document.querySelector(s);

/**
 * deps: {call(method, path, body), el(tag, attrs, ...kids), icon(id), errText(e), refresh() (re-reads the
 * status), startLogin()}.
 */
export function createSystemUi(deps) {
  const { call, el, icon, errText } = deps;
  let system = null;
  let signedIn = false;
  let rejected = false;

  async function act(path, body, confirmText) {
    if (confirmText && !(await confirmDialog(confirmText, { danger: true }))) return;
    try { update(await call('POST', path, body), signedIn); } catch (e) { await alertDialog(errText(e)); }
  }

  /** The build's panel: Install (if nothing started it), the progress line, and Stop / Retry / Start over. */
  function buildPanel() {
    const main = el('button', { class: 'btn btn-primary', type: 'button', text: 'Install', onclick: () => act('rootfs/install', {}) });
    const job = el('div', { class: 'job', hidden: true, role: 'status', 'aria-live': 'polite' });
    const box = el('div', { class: 'build-panel' }, el('div', { class: 'actions' }, main), job);
    function render(j) {
      const v = linuxJobView(j);
      const a = buildActions(j);
      main.hidden = !!j?.running || a.retry;
      main.disabled = !!system?.rootfs?.update?.job?.running;
      job.hidden = !v.visible;
      if (!v.visible) { job.replaceChildren(); return; }
      const bar = el('progress', { max: '100', 'aria-label': 'Progress' });
      if (v.percent != null) bar.value = v.percent;
      const btn = (text, onclick, cls = 'btn') => el('button', { class: cls, type: 'button', text, onclick });
      job.dataset.kind = v.kind;
      job.replaceChildren(...[v.kind ? null : bar, el('span', { class: 'job-text', text: v.text }),
        a.stop ? btn('Stop', () => act('rootfs/cancel')) : null,
        a.retry ? btn('Retry', () => act('rootfs/install', {}), 'btn btn-primary') : null,
        a.startOver ? btn('Start over', () => act('rootfs/install', { startOver: true }, 'Start the build again from the beginning? What it downloaded so far is deleted.')) : null,
        a.close ? btn('Close', () => act('rootfs/reset')) : null].filter(Boolean));
    }
    return { box, render };
  }

  function renderJob(box, job, kind) {
    const v = jobView(job);
    box.hidden = !v.visible;
    if (!v.visible) { box.replaceChildren(); return; }
    const bar = el('progress', { max: '100', 'aria-label': 'Progress' });
    if (v.percent != null) bar.value = v.percent;
    const btn = v.cancellable || v.closable
      ? el('button', { class: 'btn', type: 'button', text: v.cancellable ? 'Cancel' : 'Close',
        onclick: () => act(`${kind}/${v.cancellable ? 'cancel' : 'reset'}`) })
      : null;
    box.dataset.kind = v.kind;
    box.replaceChildren(...[v.kind ? null : bar, el('span', { class: 'job-text', text: v.text }), btn].filter(Boolean));
  }

  // ---- first-run card ----

  const install = buildPanel();
  const claudeJobSetup = el('div', { class: 'job', hidden: true });
  const claudeBtnSetup = el('button', { class: 'btn btn-primary', type: 'button', text: 'Try now', onclick: () => installClaude() });
  const claudeNoteSetup = el('p', { class: 'note', role: 'status' });
  const signinBtn = el('button', { class: 'btn btn-primary', type: 'button', text: 'Sign in', onclick: () => deps.startLogin() });
  const stepEls = {};

  /** One step's contents (rebuilt only when its state changes). */
  function stepBody(s) {
    if (s.id === 'rootfs') return s.state === 'todo' ? [install.box] : [];
    if (s.id === 'claude') return s.state === 'todo' ? [claudeNoteSetup, el('div', { class: 'actions' }, claudeBtnSetup), claudeJobSetup] : s.state === 'done' ? [claudeJobSetup] : [];
    if (s.id === 'signin' && s.state === 'todo') return [el('div', { class: 'actions' }, signinBtn)];
    return [];
  }

  function renderSetup() {
    const { steps, show } = setupSteps(system, signedIn, rejected);
    $('#sec-firstrun').hidden = !show;
    if (!show) return;
    const r = system?.rootfs ?? {};
    const c = system?.claude ?? {};
    steps.forEach((s, i) => {
      let e = stepEls[s.id];
      if (!e) {
        e = { num: el('span', { class: 'step-num', 'aria-hidden': 'true' }), title: el('span', { class: 'step-title' }),
          note: el('p', { class: 'note' }), body: el('div', { class: 'step-extra' }) };
        e.li = el('li', { class: 'setup-step', 'data-id': s.id }, e.num, el('div', { class: 'step-body' }, e.title, e.note, e.body));
        $('#setup-steps').append(e.li);
        stepEls[s.id] = e;
      }
      e.li.dataset.state = s.state;
      e.num.replaceChildren(s.state === 'done' ? icon('ok') : document.createTextNode(String(i + 1)));
      e.title.textContent = s.title;
      e.note.textContent = s.detail;
      if (e.key !== s.state) { e.key = s.state; e.body.replaceChildren(...stepBody(s)); }
    });
    if (!rootfsReady(r)) install.render(r.job);
    const cs = claudeStatus(c, rootfsReady(r), ago);
    claudeNoteSetup.textContent = c.job?.running ? '' : cs.why;
    claudeBtnSetup.hidden = !cs.retry;
    claudeBtnSetup.disabled = !!c.job?.running;
    renderJob(claudeJobSetup, c.job, 'claude');
  }

  // ---- the setup card: Reinstall ----

  $('#rootfs-reinstall-btn').addEventListener('click', () => act('rootfs/install', {},
    'Reinstall the Linux system now? Claude Code stops until it’s done (about 20 minutes): running turns are stopped and new messages wait. Sessions keep their files; anything installed outside them is gone.'));

  function renderSystem() {
    const r = system?.rootfs ?? {};
    // While a build is unfinished the first-run card shows it.
    $('#rootfs-reinstall').hidden = !rootfsReady(r);
  }

  /** "Try now" after a failed automatic download or update. */
  async function installClaude() { await act('claude/install', {}); }
  /** "Try now" after a failed Debian update. */
  async function updateLinux() { await act('rootfs/update'); }

  /** New state: `sys` = GET /api/admin/system (or status.system); [isRejected]: Anthropic refused the saved sign-in. */
  function update(sys, isSignedIn, isRejected = rejected) {
    if (sys) system = sys;
    signedIn = !!isSignedIn;
    rejected = !!isRejected;
    renderSetup();
    renderSystem();
  }

  const running = () => !!(system?.rootfs?.job?.running || system?.rootfs?.update?.job?.running || system?.claude?.job?.running);
  return { update, installClaude, updateLinux, running };
}
