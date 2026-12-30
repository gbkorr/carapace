// Pure: what the account and setup sections show for a given state (node --test).
import { AGENT } from './flavor.js';

import { linuxStatus, claudeStatus, rootfsReady } from './system-view.js';
import { ago } from './format.js';

/**
 * The sign-in panel for GET /api/admin/login's state:
 * {state: idle|starting|waiting_code|submitting|success|failed|cancelled, url, message, signedIn}.
 */
export function loginView(l) {
  const st = l?.state ?? 'idle';
  const active = st === 'starting' || st === 'waiting_code' || st === 'submitting';
  const v = {
    flow: active || st === 'failed',
    linkReady: (st === 'waiting_code' || st === 'submitting') && !!l?.url,
    codeEnabled: st === 'waiting_code',
    linkDone: st === 'submitting',
    cancel: active ? 'Cancel' : 'Close',
    status: '', kind: '',
  };
  switch (st) {
    case 'starting': v.status = 'Starting Claude Code’s sign-in…'; break;
    case 'waiting_code': v.status = 'Waiting for the code.'; break;
    case 'submitting': v.status = 'Checking the code…'; break;
    case 'failed': v.status = `Sign-in failed: ${l?.message || 'unknown error'}. Try again.`; v.kind = 'error'; break;
    case 'success': v.status = 'Signed in.'; v.kind = 'ok'; break;
    default: break;
  }
  return v;
}

/**
 * The account line for the sign-in state: `signedIn` (a token is saved) and `auth` (whether
 * Anthropic still accepts it: {rejected, message, at}). Returns {state: in|out|rejected, title,
 * detail, signInLabel, primary}.
 */
export function accountView(signedIn, auth) {
  if (!signedIn) return { state: 'out', title: 'Not signed in', detail: '', signInLabel: 'Sign in', primary: true };
  if (auth?.rejected) {
    return {
      state: 'rejected', title: 'Your sign-in was revoked or has expired — sign in again',
      detail: auth.message ? `Anthropic said: ${auth.message}` : '', signInLabel: 'Sign in again', primary: true,
    };
  }
  return { state: 'in', title: 'Signed in', detail: '', signInLabel: 'Sign in again (switch account)', primary: false };
}

/**
 * The setup checklist: Android's side from the bridge (null outside the app), the server's
 * from /api/admin/status. Items: {id, title, why, state: ok|todo|unknown, action?, actionLabel?}.
 */
export function checklist(android, status, now = Date.now(), agent = AGENT) {
  const items = [];
  const a = android ?? null;
  const sys = status?.system;
  const rootfs = sys?.rootfs ? rootfsReady(sys.rootfs) : !!status?.rootfsPresent;
  const claude = sys?.claude?.installed ?? status?.claudeInstalled ?? false;
  const ls = linuxStatus(sys?.rootfs ?? { present: rootfs }, ago, now);
  items.push({ id: 'rootfs', title: 'Linux system installed', why: ls.why, state: ls.state, action: ls.action, actionLabel: ls.actionLabel });
  const cs = claudeStatus(sys?.claude ?? { installed: claude }, rootfs, ago, now, agent);
  items.push({
    id: 'claude', title: 'Claude Code installed', why: cs.why, state: cs.state,
    action: cs.retry ? 'claude-retry' : null, actionLabel: 'Try now',
  });
  const signedOk = !!status?.signedIn && !status?.auth?.rejected;
  // Only when the agent needs one (admin/js/flavor.js; OpenCarapace: none for OpenCode's free models).
  if (agent.signIn) items.push({
    id: 'signin', title: 'Signed in to Claude',
    why: status?.signedIn && !signedOk ? 'Anthropic refused the saved sign-in (revoked or expired): sign in again.' : 'Sessions use your Claude subscription.',
    state: signedOk ? 'ok' : 'todo', action: signedOk || !claude ? null : 'signin', actionLabel: signedOk || !status?.signedIn ? 'Sign in' : 'Sign in again',
  });
  if (!a) {
    items.push({ id: 'android', title: 'Android settings', why: 'Open this page in the Carapace app to check notifications, battery and child processes.', state: 'unknown' });
    return items;
  }
  items.push({
    id: 'notifications', title: 'Notifications allowed', why: 'The ongoing “Carapace is serving” notification keeps Android from stopping the server.',
    state: a.notifications ? 'ok' : 'todo', action: a.notifications ? null : 'notifications', actionLabel: 'Open settings',
  });
  items.push({
    id: 'battery', title: 'Battery: unrestricted (recommended)', why: 'Otherwise Android may pause the server while the screen is off.',
    state: a.batteryUnrestricted ? 'ok' : 'todo', action: a.batteryUnrestricted ? null : 'battery', actionLabel: 'Allow',
  });
  if (a.sdk >= 31) {
    const lim = a.childProcessLimit;
    let why = 'Android 12+ stops an app’s child processes past 32; Claude’s tools can start many.';
    if (lim !== false) {
      why += a.sdk >= 34
        ? (a.developerOptions ? ' In Developer options, turn on “Disable child process restrictions”.'
          : ' Turn on Developer options first (tap “Build number” 7 times in About phone), then “Disable child process restrictions”.')
        : ' On Android 12/13 this needs adb: adb shell device_config put activity_manager max_phantom_processes 2147483647';
    }
    items.push({
      id: 'phantom', title: 'Child process restrictions off', why,
      state: lim === false ? 'ok' : lim === true ? 'todo' : 'unknown',
      action: lim !== false && a.sdk >= 34 ? 'developer' : null,
      actionLabel: a.developerOptions ? 'Developer options' : 'About phone',
    });
  }
  return items;
}

/**
 * The pairing card's encryption part. tls: the status's {https, plainHttp,
 * fingerprint, notAfter, error}. → {https, plain, text, fingerprint: [lines of 8 pairs] or null, short}.
 */
export function tlsView(tls) {
  if (!tls) return { https: false, plain: false, text: '', fingerprint: null, short: null };
  const pairs = tls.fingerprint ? tls.fingerprint.split(':') : [];
  const lines = [];
  for (let i = 0; i < pairs.length; i += 8) lines.push(pairs.slice(i, i + 8).join(':'));
  const fingerprint = tls.https && lines.length ? lines : null;
  const short = fingerprint ? pairs.slice(0, 4).join(':') : null;
  let text;
  if (tls.https) text = 'Encrypted (HTTPS). Browsers warn that they can’t check the certificate: go ahead if its SHA-256 fingerprint is this one.';
  else if (tls.error) text = `Not encrypted: HTTPS isn’t available (${tls.error}).`;
  else text = 'Not encrypted (plain HTTP): anything on your network can read and change the traffic.';
  return { https: !!tls.https, plain: !!tls.plainHttp, text, fingerprint, short };
}
