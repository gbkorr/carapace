// Pure: what the setup card and checklist show about the Linux system and Claude Code, for
// GET /api/admin/system (android/README.md → The Linux system, Claude Code). node --test.
import { AGENT } from './flavor.js';

import { bytes, duration, day } from './format.js';

const PHASES = {
  // Claude Code's install
  checksum: 'Getting the checksum…',
  downloading: 'Downloading…',
  verifying: 'Checking the SHA-256…',
  unpacking: 'Unpacking…',
  testing: 'Testing Claude Code…',
  installing: 'Installing…',
  checking: 'Testing it…',
};

/** The Linux system's build and update phases (core/LinuxBuild.kt, rootfs/bootstrap/guest.sh). */
const LINUX_PHASES = {
  preparing: 'Preparing…',
  stopping: 'Stopping Claude Code…',
  deleting: 'Deleting the old system…',
  unpacking: 'Unpacking the seed…',
  starting: 'Starting…',
  recovering: 'Finishing an interrupted install…',
  updating: 'Asking Debian for its package lists…',
  downloading: 'Downloading packages',
  installing: 'Installing packages',
  configuring: 'Configuring…',
  finishing: 'Tidying up…',
  waiting: 'Waiting',
  checking: 'Testing it…',
};

/**
 * A job ({phase, running, done, total, detail, message}) as a progress line:
 * {visible, text, percent (0–100 or null: indeterminate), kind: ''|'ok'|'error', cancellable, closable}.
 */
export function jobView(job) {
  const j = job ?? { phase: 'idle' };
  if (j.phase === 'idle' || !j.phase) return { visible: false, text: '', percent: null, kind: '', cancellable: false, closable: false };
  if (!j.running) return finished(j);
  let text = PHASES[j.phase] ?? `${j.phase}…`;
  let percent = null;
  if (j.total > 0 && ['downloading', 'verifying', 'unpacking'].includes(j.phase)) {
    percent = Math.max(0, Math.min(100, Math.floor((j.done / j.total) * 100)));
    text += ` ${percent} % (${bytes(j.done)} of ${bytes(j.total)})`;
  } else if (j.done > 0) {
    text += ` ${bytes(j.done)}`;
  }
  // Testing and installing aren't cancellable (they're short).
  const cancellable = !['checking', 'testing', 'installing'].includes(j.phase);
  return { visible: true, text, percent, kind: '', cancellable, closable: false };
}

function finished(j) {
  const kind = j.phase === 'done' ? 'ok' : j.phase === 'failed' ? 'error' : '';
  const text = j.phase === 'failed' ? `Failed: ${j.message || 'unknown error'}` : (j.message || (j.phase === 'done' ? 'Done.' : 'Cancelled.'));
  return { visible: true, text, percent: null, kind, cancellable: false, closable: true };
}

/**
 * The Linux system's build (first install or Reinstall: the same, in place) or in-place update as a progress line, as
 * jobView: apt's phases carry `done`/`total` per mille of the whole, `download`/`install`
 * percents and the package dpkg is on. `now` for the elapsed time.
 */
export function linuxJobView(job, now = Date.now()) {
  const j = job ?? { phase: 'idle' };
  if ((j.phase === 'idle' || !j.phase) && j.resumable && j.stored) {
    // An unfinished build from before the server started (or after Close): what it stopped at.
    const st = j.stored;
    const text = st.status === 'stopped' ? 'Stopped. Retry carries on where it stopped.' : `Failed: ${st.message || 'interrupted'}`;
    return { visible: true, text, percent: null, kind: st.status === 'stopped' ? '' : 'error', cancellable: false, closable: false };
  }
  if (j.phase === 'idle' || !j.phase) return { visible: false, text: '', percent: null, kind: '', cancellable: false, closable: false };
  if (!j.running) return finished(j);
  let text = LINUX_PHASES[j.phase] ?? `${j.phase}…`;
  if (j.phase === 'waiting') text = `Waiting: ${j.detail || 'for running turns to finish'}…`;
  let percent = null;
  if (j.phase === 'unpacking' && j.total > 0) percent = Math.floor((j.done / j.total) * 100);
  else if (j.total === 1000) percent = Math.floor(j.done / 10);
  if (j.phase === 'downloading') text += ` ${j.download ?? 0} %…`;
  if (j.phase === 'installing') text += ` ${j.install ?? 0} %${j.current ? ` (${j.current})` : ''}…`;
  const started = j.buildStartedAt || j.startedAt;
  if (started && now > started) text += ` · ${duration(now - started)}`;
  if (percent != null) percent = Math.max(0, Math.min(100, percent));
  const cancellable = !['stopping', 'deleting', 'checking'].includes(j.phase);
  return { visible: true, text, percent, kind: '', cancellable, closable: false };
}

const ymd = (iso) => (typeof iso === 'string' ? iso.slice(0, 10) : null);

/** "Debian trixie, built on this phone 2026-12-25", "…, image 20261224" for a host-built image (rootfs/build.sh), or a fallback. */
export function rootfsLabel(rootfs) {
  if (!rootfs?.present) return 'Not installed';
  const i = rootfs.info;
  if (!i) return 'Installed (no version: made by hand)';
  const suite = i.suite ? `Debian ${i.suite}` : 'Debian';
  if (i.builder === 'phone' && i.built) return `${suite}, built on this phone ${ymd(i.built)}`;
  return `${suite}, image ${i.version ?? '?'}`;
}

/** The header's short date: when Debian's packages were last updated (or the system built). */
export function debianDate(info) {
  const d = ymd(info?.upgraded) ?? ymd(info?.built);
  return d ? `Debian ${d}` : '';
}

/** A system is there and no build of it is unfinished (GET /system's `ready`; the stopped server's status has only `present`). */
export const rootfsReady = (rootfs) => !!(rootfs?.ready ?? (rootfs?.present && !rootfs.job?.running && !rootfs.job?.resumable));
// A build over a present system is a Reinstall, but the first build makes the system present as it
// starts: its job (running, or stored when stopped) says `kind: 'install'`.
const reinstalling = (r) => !!r.present && (r.job?.kind ?? r.job?.stored?.kind) !== 'install';

/**
 * The Linux system for the checklist (it updates itself: core/LinuxUpdate.kt, and is reinstalled
 * when it's broken): {state: ok|todo|unknown, why, action: null|'setup'|'linux-retry', actionLabel}.
 * `rootfs`: GET /system's rootfs {present, ready, info, job, update}; `ago(ms, now)` from format.js.
 */
export function linuxStatus(rootfs, ago, now = Date.now()) {
  const r = rootfs ?? {};
  const j = r.job ?? {};
  const u = r.update ?? {};
  const uj = u.job ?? {};
  if (!rootfsReady(r)) {
    const verb = reinstalling(r) ? 'Reinstalling' : 'Installing';
    if (j.running) return { state: 'todo', why: `${verb}: ${linuxJobView(j, now).text}`, action: 'setup', actionLabel: 'Show' };
    const st = j.stored?.status;
    if (st === 'failed') return { state: 'todo', why: `${verb} stopped: ${j.stored.message || 'unknown error'}.`, action: 'setup', actionLabel: 'Retry' };
    if (st === 'stopped') return { state: 'todo', why: `${verb} stopped (you pressed Stop).`, action: 'setup', actionLabel: 'Retry' };
    return { state: 'todo', why: 'Sessions run in a Debian system the app builds on this phone from Debian’s servers.', action: 'setup', actionLabel: 'Show' };
  }
  const label = rootfsLabel(r);
  if (uj.running) return { state: 'ok', why: `${label}. Updating: ${linuxJobView(uj, now).text}`, action: null };
  const upgraded = u.upgradedAt ? `; last updated ${day(u.upgradedAt)} (${u.upgradedPackages} packages)` : '';
  if (u.result === 'failed') {
    return { state: 'unknown', why: `${label}. The last update failed (${ago(u.checkedAt, now)}): ${u.message || 'unknown error'}. It’s tried again within an hour.`, action: 'linux-retry', actionLabel: 'Try now' };
  }
  const checked = u.checkedAt ? ` (checked ${ago(u.checkedAt, now)}${upgraded})` : '';
  return { state: 'ok', why: `${label}; updates itself from deb.debian.org${checked}.`, action: null };
}

/**
 * Claude Code for the setup checklist (it installs and updates itself: core/ClaudeAutoUpdate.kt):
 * {state: ok|todo|unknown, why, retry (offer "Try now")}. `claude`: {installed, version, channel,
 * job, auto: {checkedAt, result, message, version, nextAt}}; `ago(ms, now)` from format.js;
 * [agent]: where it comes from (admin/js/flavor.js).
 */
export function claudeStatus(claude, rootfsPresent, ago, now = Date.now(), agent = AGENT) {
  const c = claude ?? {};
  const src = agent.source;
  const a = c.auto ?? {};
  const j = c.job ?? {};
  if (j.running) {
    const v = jobView(j);
    return { state: c.installed ? 'ok' : 'todo', why: `${c.installed ? 'Updating' : 'Downloading'}${j.version ? ` ${j.version}` : ''}: ${v.text}`, retry: false };
  }
  const failed = a.result === 'failed';
  const failNote = failed ? `The last attempt failed (${ago(a.checkedAt, now)}): ${a.message || 'unknown error'}. It’s tried again within an hour.` : '';
  if (!c.installed) {
    if (!rootfsPresent) return { state: 'todo', why: `Downloaded from ${src} once the Linux system is installed.`, retry: false };
    return { state: 'todo', why: failNote || `Downloading from ${src} by itself…`, retry: failed };
  }
  const checked = a.checkedAt ? `, checked ${ago(a.checkedAt, now)}` : '';
  const ver = c.version ? `Version ${c.version}` : 'Installed';
  if (failed) return { state: 'unknown', why: `${ver}. ${failNote}`, retry: true };
  return { state: 'ok', why: `${ver}; updates itself from ${agent.updates(c.channel, checked)}.`, retry: false };
}

/**
 * What the build's buttons offer for GET /system's rootfs.job: {stop, retry, startOver, close}.
 * A build that failed or was stopped can be resumed (Retry) or begun again (Start over).
 */
export function buildActions(job) {
  const j = job ?? {};
  const v = linuxJobView(j);
  const resumable = !j.running && !!j.resumable;
  return {
    stop: !!j.running && v.cancellable,
    retry: resumable,
    startOver: resumable,
    close: !j.running && !resumable && v.closable,
  };
}

/**
 * The first-run steps: [{id, title, state: done|todo|blocked, detail}], and whether the card shows
 * (something's left to do, or a job is running in it). [agent]: admin/js/flavor.js's (the download's
 * words; without a sign-in, two steps).
 */
export function setupSteps(system, signedIn, rejected = false, agent = AGENT) {
  const r = system?.rootfs ?? {};
  const c = system?.claude ?? {};
  const rootfsDone = rootfsReady(r);
  const reinstall = reinstalling(r) && !rootfsDone;
  const claudeDone = !!c.installed;
  const steps = [
    { id: 'rootfs', title: reinstall ? 'Reinstall the Linux system' : 'Install the Linux system', state: rootfsDone ? 'done' : 'todo',
      detail: rootfsDone ? rootfsLabel(r) : reinstall ? 'Built anew from Debian’s servers: about 20 minutes. Claude Code is offered again when it’s done; sessions keep their files.' : 'Debian 13 with Python, Node, compilers, Chromium, LibreOffice and more, built on this phone from Debian’s servers: about 20 minutes and 1 GB to download, and about 6 GB free. Keep the phone on Wi-Fi and charging.' },
    { id: 'claude', title: 'Claude Code', state: claudeDone ? 'done' : rootfsDone ? 'todo' : 'blocked',
      detail: claudeDone ? (c.version ? `Version ${c.version}` : 'Installed') : agent.download },
    { id: 'signin', title: 'Sign in to Claude', state: signedIn ? 'done' : claudeDone ? 'todo' : 'blocked',
      detail: signedIn ? 'Signed in.' : rejected ? 'Your sign-in was revoked or has expired — sign in again.' : 'With your Claude subscription (Pro or Max).' },
  ];
  if (!agent.signIn) steps.pop(); // nothing to sign in to (OpenCarapace: OpenCode's free models)
  const running = !!((!rootfsDone && r.job?.running) || c.job?.running);
  return { steps, show: running || steps.some((s) => s.state !== 'done') };
}
