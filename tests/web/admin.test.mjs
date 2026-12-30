import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import * as F from '../../android/app/src/main/assets/web/admin/js/format.js';
import { SETTINGS, FORM_KEYS, validate, diff, loadFact, usageFacts } from '../../android/app/src/main/assets/web/admin/js/settings-meta.js';
import { model, buckets, niceTicks, timeTicks, sinceFor } from '../../android/app/src/main/assets/web/admin/js/statsmodel.js';
import * as SM from '../../android/app/src/main/assets/web/admin/js/statsmodel.js';
import { loginView, checklist, accountView, tlsView } from '../../android/app/src/main/assets/web/admin/js/views.js';
import { matrix } from '../../android/app/src/main/assets/web/admin/js/qr.js';
import * as SV from '../../android/app/src/main/assets/web/admin/js/system-view.js';
import { spanRows } from '../../android/app/src/main/assets/web/admin/js/tiles.js';

const H = 3600e3, D = 24 * H;

test('format', () => {
  assert.equal(F.duration(45e3), '45 s');
  assert.equal(F.duration(12 * 60e3), '12 min');
  assert.equal(F.duration(3 * H + 5 * 60e3), '3 h 5 min');
  assert.equal(F.duration(2 * H), '2 h');
  assert.equal(F.duration(52 * H), '2 d 4 h');
  assert.equal(F.duration(-1), '–');
  assert.equal(F.usd(0), '$0.00');
  assert.equal(F.usd(0.0342), '$0.034');
  assert.equal(F.usd(1.254), '$1.25');
  assert.equal(F.usd(1234.4), '$1,234');
  assert.equal(F.compact(1284), '1,284');
  assert.equal(F.compact(12900), '12.9K');
  assert.equal(F.compact(4_200_000), '4.2M');
  assert.equal(F.compact(250_000), '250K');
  assert.equal(F.bytes(48213), '47.1 KB');
  assert.equal(F.ago(1000, 20000), 'just now');
  assert.equal(F.ago(0, 5 * 60e3), '5 min ago');
});

test('settings: the three on the page, Claude Code\'s two, the usage share, validation like core/Settings.kt', () => {
  assert.deepEqual(SETTINGS.map((s) => s.key), ['idleDeleteHours', 'storageCapMb', 'uploadMaxMb', 'autoCompactWindow', 'subagentCache1h', 'usageShareFixed', 'usageSharePercent']);
  assert.deepEqual(FORM_KEYS, ['idleDeleteHours', 'storageCapMb', 'uploadMaxMb', 'autoCompactWindow', 'subagentCache1h', 'usageShareFixed', 'usageSharePercent']);
  const m = (k) => SETTINGS.find((s) => s.key === k);
  assert.equal(validate(m('uploadMaxMb'), '3').value, 3);
  assert.match(validate(m('uploadMaxMb'), '0').error, /at least 1/);
  assert.match(validate(m('storageCapMb'), '1.5').error, /whole/);
  assert.match(validate(m('storageCapMb'), 'abc').error, /number/);
  assert.match(validate(m('idleDeleteHours'), '0').error, /more than 0/);
  assert.equal(validate(m('idleDeleteHours'), '0.5').value, 0.5);
  assert.match(validate(m('uploadMaxMb'), String(2 ** 20 + 1)).error, /at most/);
  assert.match(validate(m('storageCapMb'), '').error, /Required/);
  assert.match(validate(m('idleDeleteHours'), 'auto').error, /number/);
  const cur = { idleDeleteHours: 36, storageCapMb: 4096, uploadMaxMb: 512, maxConcurrentTurns: 'auto' };
  assert.deepEqual(diff({ idleDeleteHours: '36', storageCapMb: '2048', uploadMaxMb: '512' }, cur), { patch: { storageCapMb: 2048 }, errors: {} });
  assert.equal(diff({ uploadMaxMb: '0' }, cur).errors.uploadMaxMb !== undefined, true);
  // Autocompaction: 200k–1M (no off); Haiku's is fixed at 100k and not shown; the cache a switch.
  const ac = m('autoCompactWindow');
  assert.deepEqual(ac.options.map((o) => o.label), ['200k', '400k', '600k', '800k', '1M']);
  assert.ok(!ac.also && !/haiku/i.test(ac.help));
  // "Messages stop 2 points…" is gone.
  assert.ok(!SETTINGS.some((x) => /2 points/.test(x.help)));
  assert.equal(validate(ac, '1000000').value, 1_000_000);
  assert.match(validate(ac, '100000').error, /Pick/);
  assert.equal(validate(m('subagentCache1h'), false).value, false);
  const cc = { ...cur, autoCompactWindow: 400000, subagentCache1h: true };
  assert.deepEqual(diff({ autoCompactWindow: '600000', subagentCache1h: false }, cc),
    { patch: { autoCompactWindow: 600000, subagentCache1h: false }, errors: {} });
  // The fixed usage share: a switch, and 1–100 % (shown while it's on).
  assert.equal(m('usageSharePercent').showIf, 'usageShareFixed');
  assert.equal(validate(m('usageSharePercent'), '1').value, 1);
  assert.match(validate(m('usageSharePercent'), '101').error, /at most 100/);
  assert.match(validate(m('usageSharePercent'), '0').error, /at least 1/);
  assert.deepEqual(diff({ usageShareFixed: true, usageSharePercent: '25' }, { usageShareFixed: false, usageSharePercent: 30 }),
    { patch: { usageShareFixed: true, usageSharePercent: 25 }, errors: {} });
});

test('the Server card\'s usage: the 5h and weekly limits, each with when it resets', () => {
  const now = new Date(2026, 11, 25, 20, 0).getTime();
  const u = { fiveHour: { percent: 23, resetsAt: now + 90 * 60e3, over: false }, sevenDay: { percent: 31.2, resetsAt: new Date(2026, 11, 28, 7, 0).getTime(), over: false },
    plan: null, browsers: [] };
  assert.deepEqual(usageFacts(u, now), {
    five: { value: '23 %', sub: 'resets 21:30', full: false },
    week: { value: '31 %', sub: 'resets Mon Dec 28, 07:00', full: false } });
  assert.deepEqual(usageFacts({ fiveHour: null, sevenDay: null, plan: null }, now).five, { value: '–', sub: 'not read yet', full: false });
  assert.deepEqual(usageFacts(null, now).week, { value: '–', sub: 'not read yet', full: false });
  // At the plan's limit (the weekly one here): that field says so, in red.
  const full = usageFacts({ ...u, sevenDay: { ...u.sevenDay, percent: 100 }, plan: { window: 'seven_day', resetsAt: u.sevenDay.resetsAt } }, now);
  assert.deepEqual(full.week, { value: '100 % · at the limit', sub: 'resets Mon Dec 28, 07:00', full: true });
  assert.equal(full.five.full, false);
  // A window that reset since the reading: 0 %, no reset time.
  assert.deepEqual(usageFacts({ ...u, fiveHour: { percent: 60, resetsAt: now - 1, over: true } }, now).five, { value: '0 %', sub: '', full: false });
});

test('Server card: a line only when something is held back', () => {
  assert.equal(loadFact(null), '');
  const idle = { strategy: 'exec', exec: { max: 2, holders: [], waiting: [], background: [] }, guard: { on: true, frozen: [], kills: 0 } };
  assert.equal(loadFact(idle), '');
  const busy = { strategy: 'exec', exec: { max: 2, holders: ['a', 'b'], waiting: ['c'], background: ['d'] }, guard: { on: true, levelMb: 1234, frozen: ['c', 'e'], kills: 1 } };
  assert.equal(loadFact(busy), '1 session waiting to run a command · 2 sessions paused (low memory) · 1 command stopped for memory since start');
  assert.equal(loadFact({ strategy: 'turns', exec: { waiting: ['x'] }, guard: { on: false } }), '');
});

test('stats model: totals, buckets, per session', () => {
  const now = new Date(2026, 11, 23, 15, 0).getTime();
  const turn = (session, start, cost, extra = {}) => ({ session, client: 'c1', start, durationMs: 4000, costUsd: cost,
    tokens: { input: 5, output: 100, cacheRead: 1000, cacheCreation: 10 }, ...extra });
  const stats = {
    turns: [turn('s1', now - 2 * H, 0.02), turn('s1', now - H, 0.03), turn('s2', now - 3 * D, 0.5),
      turn('s1', now - 30 * 60e3, 0.01, { unprompted: true }), turn('old', now - 40 * D, 9)],
    sessions: [{ event: 'created', session: 's1', time: now - 2 * H }, { event: 'created', session: 's2', time: now - 3 * D }],
    connections: [], openConnections: [],
  };
  // s1 has a turn running now; s2 is kept (its files exist) but idle: no badge.
  const live = [{ id: 's1', title: 'Primes', status: 'running' }, { id: 's2', status: 'idle' }];
  const day = model(stats, live, '24h', now);
  assert.equal(day.totals.turns, 2); // the unprompted result isn't a turn
  assert.equal(Math.round(day.totals.costUsd * 100), 6);
  assert.equal(day.totals.tokensIn, 3 * 1015);
  assert.equal(day.totals.tokensOut, 300);
  assert.equal(day.totals.sessionsCreated, 1);
  assert.equal(day.buckets[0].unit, 'hour');
  assert.equal(day.perSession.length, 1);
  assert.equal(day.perSession[0].title, 'Primes');
  assert.equal(day.perSession[0].running, true);
  const week = model(stats, live, '7d', now);
  assert.equal(week.buckets[0].unit, 'day');
  assert.equal(week.totals.turns, 3);
  assert.deepEqual(week.perSession.map((p) => [p.session, p.running]), [['s2', false], ['s1', true]]); // by cost
  assert.equal(model(stats, [{ id: 's1', status: 'queued' }], '24h', now).perSession[0].running, true); // waiting for a slot counts
  const all = model(stats, live, 'all', now);
  assert.equal(all.totals.turns, 4);
  assert.equal(all.from, now - 40 * D);
  assert.equal(sinceFor('all', now), 0);
  assert.equal(sinceFor('24h', now), now - D);
});

test('stats model: connections merged per client, open ones end now', () => {
  const now = new Date(2026, 11, 23, 15, 0).getTime();
  const stats = {
    turns: [], sessions: [],
    connections: [
      { client: 'A', remote: '192.168.1.2', session: 's1', connected: now - 5 * H, disconnected: now - 4 * H },
      { client: 'A', remote: '192.168.1.2', session: 's2', connected: now - 4.5 * H, disconnected: now - 3 * H }, // overlaps
      { client: 'A', remote: '192.168.1.9', session: 's1', connected: now - H, disconnected: now - 0.5 * H }, // new address
      { client: 'B', remote: '192.168.1.3', session: 's3', connected: now - 30 * D, disconnected: now - 30 * D + H }, // out of range
      { event: 'pair', client: 'A', remote: '192.168.1.2', time: now - 10 * D },
    ],
    openConnections: [{ client: 'B', remote: '192.168.1.3', session: 's3', connected: now - 10 * 60e3 }],
  };
  const m = model(stats, [], '24h', now);
  assert.deepEqual(m.clients.map((c) => c.client), ['B', 'A']); // most recently seen first
  const a = m.clients[1];
  assert.equal(a.remote, '192.168.1.9');
  assert.equal(a.spans.length, 2);
  assert.deepEqual([a.spans[0].count, a.spans[0].sessions, a.spans[0].t1 - a.spans[0].t0], [2, 2, 2 * H]);
  assert.equal(a.totalMs, 2.5 * H);
  assert.equal(a.paired, now - 10 * D);
  const b = m.clients[0];
  assert.equal(b.open, 1);
  assert.deepEqual([b.spans.length, b.spans[0].open, b.spans[0].t1], [1, true, now]);
  assert.equal(m.totals.connections, 4);
  assert.equal(m.totals.clients, 2);
});

test('stats model: a session\'s address is its latest connection\'s (an open one first), else its browser\'s', () => {
  const now = new Date(2026, 11, 26, 15, 0).getTime();
  const turn = (session, client) => ({ session, client, start: now - H, durationMs: 1000, costUsd: 0.01, tokens: {} });
  const stats = {
    turns: [turn('s1', 'A'), turn('s2', 'A'), turn('s3', 'B'), turn('s4', 'C')],
    sessions: [],
    connections: [
      { client: 'A', remote: '192.168.1.2', session: 's1', connected: now - 3 * H, disconnected: now - 2 * H },
      { client: 'A', remote: '192.168.1.9', session: 's1', connected: now - 2 * H, disconnected: now - H }, // newer
      { client: 'A', remote: '192.168.1.5', session: 's2', connected: now - 40 * D, disconnected: now - 40 * D + H }, // out of range: still its address
      { client: 'B', remote: '192.168.1.3', session: 's9', connected: now - 5 * H, disconnected: now - 4 * H }, // B elsewhere
    ],
    openConnections: [{ client: 'A', remote: '192.168.1.7', session: 's2', connected: now - 4 * H }],
  };
  const m = model(stats, [{ id: 's1' }], '24h', now);
  const ip = Object.fromEntries(m.perSession.map((p) => [p.session, p.remote]));
  assert.deepEqual(ip, { s1: '192.168.1.9', s2: '192.168.1.7', s3: '192.168.1.3', s4: null });
});

test('tiles: a card spans its height plus the gap, in whole rows', () => {
  assert.equal(spanRows(100, 8, 16), 15); // 116 / 8 = 14.5
  assert.equal(spanRows(104, 8, 16), 15);
  assert.equal(spanRows(0, 8, 16), 2);
  assert.equal(spanRows(0, 8, 0), 1);
});

test('axis helpers', () => {
  assert.deepEqual(niceTicks(0.83), [0, 0.25, 0.5, 0.75, 1]);
  assert.deepEqual(niceTicks(14), [0, 5, 10, 15]);
  assert.deepEqual(niceTicks(0), [0, 1]);
  const from = new Date(2026, 11, 16, 15, 0).getTime(), to = new Date(2026, 11, 23, 15, 0).getTime();
  const days = buckets(from, to);
  assert.equal(days.length, 8);
  assert.equal(new Date(days[0].t0).getHours(), 0);
  const t = timeTicks(from, to, 7);
  assert.ok(t.length >= 4 && t.length <= 8, String(t.length));
  assert.ok(t.every((x) => x.t >= from && x.t <= to && new Date(x.t).getHours() === 0));
  const hours = timeTicks(to - D, to, 6);
  assert.ok(hours.every((x) => new Date(x.t).getHours() % 6 === 0 && new Date(x.t).getMinutes() === 0));
  assert.equal(buckets(to - D, to).length, 24);
});

test('login view', () => {
  assert.equal(loginView({ state: 'idle' }).flow, false);
  const s = loginView({ state: 'starting' });
  assert.deepEqual([s.flow, s.linkReady, s.codeEnabled, s.cancel], [true, false, false, 'Cancel']);
  const w = loginView({ state: 'waiting_code', url: 'https://claude.ai/oauth/authorize?x' });
  assert.deepEqual([w.linkReady, w.codeEnabled], [true, true]);
  const sub = loginView({ state: 'submitting', url: 'https://claude.ai/oauth/authorize?x' });
  assert.deepEqual([sub.codeEnabled, sub.linkDone], [false, true]);
  const f = loginView({ state: 'failed', message: 'OAuth error' });
  assert.deepEqual([f.flow, f.kind, f.cancel], [true, 'error', 'Close']);
  assert.match(f.status, /OAuth error/);
  assert.equal(loginView({ state: 'success' }).flow, false);
});

test('setup checklist', () => {
  const st = { signedIn: false, rootfsPresent: true, claudeInstalled: true };
  const browser = checklist(null, st);
  assert.deepEqual(browser.map((i) => [i.id, i.state]), [['rootfs', 'ok'], ['claude', 'ok'], ['signin', 'todo'], ['android', 'unknown']]);
  assert.equal(browser.find((i) => i.id === 'signin').action, 'signin');
  const a16 = { sdk: 36, notifications: true, batteryUnrestricted: false, developerOptions: true, childProcessLimit: true };
  const items = checklist(a16, { ...st, signedIn: true });
  const by = Object.fromEntries(items.map((i) => [i.id, i]));
  assert.equal(by.signin.state, 'ok');
  assert.equal(by.notifications.state, 'ok');
  assert.deepEqual([by.battery.state, by.battery.action], ['todo', 'battery']);
  assert.deepEqual([by.phantom.state, by.phantom.action, by.phantom.actionLabel], ['todo', 'developer', 'Developer options']);
  assert.equal(checklist({ ...a16, childProcessLimit: false }, st).find((i) => i.id === 'phantom').state, 'ok');
  assert.equal(checklist({ ...a16, sdk: 30 }, st).some((i) => i.id === 'phantom'), false);
  assert.match(checklist({ ...a16, sdk: 32, childProcessLimit: null }, st).find((i) => i.id === 'phantom').why, /adb/);
  // First run: the system's state (status.system) wins over the old flags; sign-in waits for Claude Code.
  const first = checklist(null, { signedIn: false, system: { rootfs: { present: false }, claude: { installed: false } } });
  assert.deepEqual(first.slice(0, 3).map((i) => [i.id, i.state, i.action]), [['rootfs', 'todo', 'setup'], ['claude', 'todo', null], ['signin', 'todo', null]]);
  const half = checklist(null, { signedIn: false, system: { rootfs: { present: true }, claude: { installed: false } } });
  assert.deepEqual(half.slice(0, 3).map((i) => [i.id, i.state, i.action]), [['rootfs', 'ok', null], ['claude', 'todo', null], ['signin', 'todo', null]]);
  const retry = checklist(null, { system: { rootfs: { present: true }, claude: { installed: false, auto: { result: 'failed', message: 'x' } } } });
  assert.deepEqual([retry[1].action, retry[1].actionLabel], ['claude-retry', 'Try now']);
  assert.match(checklist(null, { system: { rootfs: { present: true }, claude: { installed: true, version: '2.1.358' } } })[1].why, /2\.1\.358/);
});

test('system: jobs, labels, Claude Code, setup steps', () => {
  assert.equal(SV.jobView(null).visible, false);
  assert.equal(SV.jobView({ phase: 'idle' }).visible, false);
  const dl = SV.jobView({ phase: 'downloading', running: true, done: 45 * 2 ** 20, total: 90 * 2 ** 20 });
  assert.equal(dl.percent, 50);
  assert.match(dl.text, /^Downloading… 50 % \(45(\.0)? MB of 90(\.0)? MB\)$/);
  assert.equal(dl.cancellable, true);
  const testing = SV.jobView({ phase: 'testing', running: true, done: 0, total: -1 });
  assert.deepEqual([testing.percent, testing.cancellable], [null, false]);
  const failed = SV.jobView({ phase: 'failed', running: false, message: 'x.tar.xz doesn’t match its .sha256' });
  assert.deepEqual([failed.kind, failed.closable, failed.cancellable], ['error', true, false]);
  assert.match(failed.text, /^Failed: x\.tar\.xz/);
  assert.equal(SV.jobView({ phase: 'done', running: false, message: 'Installed.' }).kind, 'ok');

  assert.equal(SV.rootfsLabel({ present: false }), 'Not installed');
  assert.equal(SV.rootfsLabel({ present: true, info: null }), 'Installed (no version: made by hand)');
  assert.equal(SV.rootfsLabel({ present: true, info: { version: '20261224', suite: 'trixie' } }), 'Debian trixie, image 20261224');

  // Claude Code installs and updates itself: the checklist line.
  const ago = () => '2 h ago';
  const ok = SV.claudeStatus({ installed: true, version: '2.1.358', channel: 'latest', auto: { checkedAt: 1, result: 'up_to_date' } }, true, ago);
  assert.deepEqual([ok.state, ok.retry], ['ok', false]);
  assert.match(ok.why, /^Version 2\.1\.358; updates itself .*latest channel, checked 2 h ago/);
  const failedUpd = SV.claudeStatus({ installed: true, version: '2.1.357', auto: { checkedAt: 1, result: 'failed', message: 'HTTP 503' } }, true, ago);
  assert.deepEqual([failedUpd.state, failedUpd.retry], ['unknown', true]);
  assert.match(failedUpd.why, /failed \(2 h ago\): HTTP 503.*within an hour/);
  const dling = SV.claudeStatus({ installed: false, job: { running: true, phase: 'downloading', done: 13 * 2 ** 20, total: 130 * 2 ** 20, version: '2.1.358' } }, true, ago);
  assert.equal(dling.state, 'todo');
  assert.match(dling.why, /^Downloading 2\.1\.358: Downloading… 10 %/);
  assert.match(SV.claudeStatus({ installed: true, version: '2.1.357', job: { running: true, phase: 'testing' } }, true, ago).why, /^Updating: Testing/);
  assert.match(SV.claudeStatus({ installed: false }, false, ago).why, /once the Linux system is installed/);
  assert.equal(SV.claudeStatus({ installed: false, auto: { result: 'failed', message: 'no space' } }, true, ago).retry, true);
  assert.match(SV.claudeStatus({ installed: true, version: null }, true, ago).why, /^Installed; updates itself/); // the app's own status while the server is stopped
  assert.match(SV.setupSteps({ rootfs: { present: true }, claude: { installed: true } }, false, true).steps[2].detail, /revoked or has expired/);

  const none = SV.setupSteps({ rootfs: { present: false }, claude: { installed: false } }, false);
  assert.deepEqual(none.steps.map((s) => s.state), ['todo', 'blocked', 'blocked']);
  assert.equal(none.show, true);
  const two = SV.setupSteps({ rootfs: { present: true, info: { version: '1' } }, claude: { installed: false } }, false);
  assert.deepEqual(two.steps.map((s) => s.state), ['done', 'todo', 'blocked']);
  const all = SV.setupSteps({ rootfs: { present: true }, claude: { installed: true, version: '2.1.358' } }, true);
  assert.equal(all.show, false);
  assert.equal(SV.setupSteps({ rootfs: { present: true }, claude: { installed: true, job: { running: true } } }, true).show, true);
});

test('the Linux system: build progress, buttons, the checklist line, the header date', () => {
  const now = 10 * 60e3 + 1e6;
  // Build phases from guest.sh: per-mille progress, apt's percents, the package, the elapsed time.
  const dl = SV.linuxJobView({ phase: 'downloading', running: true, done: 85, total: 1000, download: 34, buildStartedAt: 1e6 }, now);
  assert.equal(dl.percent, 8);
  assert.equal(dl.text, 'Downloading packages 34 %… · 10 min');
  assert.equal(dl.cancellable, true);
  const inst = SV.linuxJobView({ phase: 'installing', running: true, done: 500, total: 1000, install: 34, current: 'Unpacking golang-1.24-src', startedAt: 1e6 }, now);
  assert.equal(inst.percent, 50);
  assert.match(inst.text, /^Installing packages 34 % \(Unpacking golang-1\.24-src\)… · 10 min$/);
  assert.equal(SV.linuxJobView({ phase: 'unpacking', running: true, done: 5, total: 10 }).percent, 50);
  assert.deepEqual(['stopping', 'deleting', 'checking'].map((phase) => SV.linuxJobView({ phase, running: true }).cancellable), [false, false, false]);
  assert.match(SV.linuxJobView({ phase: 'deleting', running: true }).text, /^Deleting the old system…/);
  assert.match(SV.linuxJobView({ phase: 'waiting', running: true, detail: 'a turn is running' }).text, /^Waiting: a turn is running…/);
  assert.match(SV.linuxJobView({ phase: 'failed', running: false, message: 'downloading the packages failed' }).text, /^Failed: downloading/);

  // Buttons: Stop while it runs; Retry / Start over after a failure or a stop (a Reinstall too: no Discard).
  assert.deepEqual(SV.buildActions({ phase: 'installing', running: true }), { stop: true, retry: false, startOver: false, close: false });
  assert.deepEqual(SV.buildActions({ phase: 'failed', running: false, resumable: true, stored: { kind: 'install', status: 'failed' } }),
    { stop: false, retry: true, startOver: true, close: false });
  assert.deepEqual(SV.buildActions({ phase: 'done', running: false, resumable: false, message: 'Installed.' }).close, true);
  assert.equal(SV.buildActions({ phase: 'idle' }).close, false);
  // After a server restart the job is idle but the stored build waits for Retry: still shown, with its buttons.
  const waiting = { phase: 'idle', running: false, resumable: true, stored: { kind: 'reinstall', status: 'stopped' } };
  assert.deepEqual([SV.linuxJobView(waiting).visible, SV.linuxJobView(waiting).text], [true, 'Stopped. Retry carries on where it stopped.']);
  assert.deepEqual(SV.buildActions(waiting), { stop: false, retry: true, startOver: true, close: false });
  assert.match(SV.linuxJobView({ phase: 'idle', resumable: true, stored: { status: 'failed', message: 'no network' } }).text, /^Failed: no network/);

  // Labels: built on the phone, or a host-built image.
  const phone = { present: true, info: { suite: 'trixie', builder: 'phone', built: '2026-12-25T09:15:21Z', version: '20261225', upgraded: '2026-12-27T08:00:00Z' } };
  assert.equal(SV.rootfsLabel(phone), 'Debian trixie, built on this phone 2026-12-25');
  assert.equal(SV.debianDate(phone.info), 'Debian 2026-12-27');
  assert.equal(SV.debianDate({ built: '2026-12-25T09:15:21Z' }), 'Debian 2026-12-25');
  assert.equal(SV.debianDate(null), '');

  // The checklist line: updates itself; a failed update offers Try now; a Reinstall (after a failed check, or the owner's) shows its progress.
  const ago = () => '3 h ago';
  const ok = SV.linuxStatus({ ...phone, job: { phase: 'idle' }, update: { result: 'up_to_date', checkedAt: 1, upgradedAt: Date.parse('2026-12-27T08:00:00Z'), upgradedPackages: 14 } }, ago);
  assert.equal(ok.state, 'ok');
  assert.match(ok.why, /^Debian trixie, built on this phone 2026-12-25; updates itself from deb\.debian\.org \(checked 3 h ago; last updated Dec 2\d \(14 packages\)\)\.$/);
  const failed = SV.linuxStatus({ ...phone, update: { result: 'failed', checkedAt: 1, message: 'apt-get update failed' } }, ago);
  assert.deepEqual([failed.state, failed.action], ['unknown', 'linux-retry']);
  assert.match(failed.why, /The last update failed \(3 h ago\): apt-get update failed/);
  assert.match(SV.linuxStatus({ ...phone, update: { job: { phase: 'installing', running: true, install: 40 } } }, ago).why, /Updating: Installing packages 40 %/);
  const re = SV.linuxStatus({ ...phone, ready: false, job: { phase: 'downloading', running: true, download: 3 } }, ago);
  assert.deepEqual([re.state, re.action], ['todo', 'setup']);
  assert.match(re.why, /^Reinstalling: Downloading packages 3 %/);
  assert.match(SV.linuxStatus({ ...phone, job: { phase: 'idle', resumable: true, stored: { status: 'stopped' } } }, ago).why, /^Reinstalling stopped \(you pressed Stop\)/);
  const none = SV.linuxStatus({ present: false, job: { phase: 'idle' } }, ago);
  assert.deepEqual([none.state, none.action, none.actionLabel], ['todo', 'setup', 'Show']);
  assert.equal(SV.linuxStatus({ present: false, job: { phase: 'failed', stored: { status: 'failed', message: 'no network' } } }, ago).actionLabel, 'Retry');
  assert.match(SV.linuxStatus({ present: false, job: { phase: 'installing', running: true, install: 5 } }, ago).why, /^Installing: Installing packages 5 %/);
  // The first-run card shows a Reinstall in progress (Claude Code isn't offered meanwhile), and a failed one.
  const rs = SV.setupSteps({ rootfs: { present: true, ready: false, job: { running: true } }, claude: { installed: true } }, true);
  assert.deepEqual([rs.show, rs.steps[0].title, rs.steps[0].state], [true, 'Reinstall the Linux system', 'todo']);
  assert.match(rs.steps[0].detail, /offered again when it’s done/);
  assert.equal(SV.setupSteps({ rootfs: { present: true, job: { phase: 'idle', resumable: true, stored: { status: 'failed' } } }, claude: { installed: true } }, true).show, true);
  assert.equal(SV.setupSteps({ rootfs: { present: true, ready: true }, claude: { installed: true } }, true).show, false);
  assert.equal(SV.setupSteps({ rootfs: { present: false, job: { running: true } }, claude: { installed: false } }, false).show, true);
  assert.match(SV.setupSteps({ rootfs: { present: false }, claude: {} }, false).steps[0].detail, /about 20 minutes .* 6 GB free/);
  // The first build makes the system present as it starts: still an Install, running or stopped.
  const first = SV.setupSteps({ rootfs: { present: true, ready: false, job: { running: true, kind: 'install' } }, claude: {} }, false);
  assert.deepEqual([first.steps[0].title, /6 GB free/.test(first.steps[0].detail)], ['Install the Linux system', true]);
  assert.equal(SV.setupSteps({ rootfs: { present: true, job: { phase: 'idle', resumable: true, stored: { kind: 'install', status: 'stopped' } } }, claude: {} }, false).steps[0].title, 'Install the Linux system');
  assert.match(SV.linuxStatus({ present: true, job: { phase: 'installing', running: true, install: 5, kind: 'install' } }, ago).why, /^Installing: /);
  assert.match(SV.linuxStatus({ present: true, job: { phase: 'idle', resumable: true, stored: { kind: 'install', status: 'stopped' } } }, ago).why, /^Installing stopped/);
});

test('QR matrix decodes back to the pairing link', (t) => {
  const url = 'http://192.168.1.5:8642/pair?token=0123456789abcdef0123456789abcdef0123456789abcdef';
  const { size, dark } = matrix(url);
  assert.ok(size >= 21);
  let zbar = true;
  try { execFileSync('zbarimg', ['--version'], { stdio: 'ignore' }); } catch { zbar = false; }
  if (!zbar) { t.skip('zbarimg not installed'); return; }
  // A PGM image (8 px per module, 4-module quiet zone) through zbarimg.
  const scale = 8, q = 4, n = (size + 2 * q) * scale;
  const px = Buffer.alloc(n * n, 255);
  for (let r = 0; r < size; r++) for (let c = 0; c < size; c++) {
    if (!dark(r, c)) continue;
    for (let y = 0; y < scale; y++) for (let x = 0; x < scale; x++) px[((r + q) * scale + y) * n + (c + q) * scale + x] = 0;
  }
  const pgm = Buffer.concat([Buffer.from(`P5\n${n} ${n}\n255\n`), px]);
  const out = execFileSync('zbarimg', ['-q', '--raw', 'pgm:-'], { input: pgm }).toString().trim();
  assert.equal(out, url);
});

test('account: a revoked or expired sign-in is not "signed in"', () => {
  assert.equal(accountView(false, null).state, 'out');
  assert.equal(accountView(true, { rejected: false }).state, 'in');
  const r = accountView(true, { rejected: true, message: 'OAuth access token has been revoked.' });
  assert.equal(r.state, 'rejected');
  assert.match(r.title, /revoked or has expired — sign in again/);
  assert.match(r.detail, /has been revoked/);
  assert.ok(r.primary);
  const st = { system: { rootfs: { present: true }, claude: { installed: true, version: '2.1.358' } }, signedIn: true, auth: { rejected: true } };
  const item = checklist(null, st).find((i) => i.id === 'signin');
  assert.equal(item.state, 'todo');
  assert.equal(item.action, 'signin');
  assert.match(item.why, /revoked or expired/);
  assert.equal(checklist(null, { ...st, auth: { rejected: false } }).find((i) => i.id === 'signin').state, 'ok');
});

test('tlsView: the pairing card\'s encryption line and fingerprint', () => {
  const fp = Array.from({ length: 32 }, (_, i) => i.toString(16).toUpperCase().padStart(2, '0')).join(':');
  const on = tlsView({ https: true, plainHttp: false, fingerprint: fp, notAfter: 1, error: null });
  assert.equal(on.https, true);
  assert.equal(on.plain, false);
  assert.deepEqual(on.fingerprint, ['00:01:02:03:04:05:06:07', '08:09:0A:0B:0C:0D:0E:0F', '10:11:12:13:14:15:16:17', '18:19:1A:1B:1C:1D:1E:1F']);
  assert.equal(on.short, '00:01:02:03');
  assert.match(on.text, /^Encrypted \(HTTPS\)/);
  const plain = tlsView({ https: false, plainHttp: true, fingerprint: fp, error: null });
  assert.equal(plain.fingerprint, null);
  assert.equal(plain.plain, true);
  assert.match(plain.text, /read and change the traffic/);
  const broken = tlsView({ https: false, plainHttp: false, fingerprint: null, error: 'couldn’t make the certificate' });
  assert.match(broken.text, /HTTPS isn’t available \(couldn’t make the certificate\)/);
  assert.equal(tlsView(null).text, '');
});

test('stats: the plan\'s usage as steps, resets drawn from the readings', () => {
  const H = 3600e3, T = 1_798_200_000_000;
  const recs = [
    { time: T - 2 * H, five: 10, fiveResetsAt: T - H, week: 30, weekResetsAt: T + 100 * H }, // before the range: its start level
    { time: T + H, five: 12, fiveResetsAt: T + 6 * H, week: 31, weekResetsAt: T + 100 * H },
    { time: T + 2 * H, five: 15, fiveResetsAt: T + 3 * H, week: 31, weekResetsAt: T + 100 * H }, // resets at T+3h, nothing after
  ];
  const st = SM.usageSteps(recs, T, T + 5 * H);
  // 10 until its reset at T−1h is before the range: 0 from T to the next reading.
  assert.deepEqual(st.five, [{ t0: T, t1: T + H, v: 0 }, { t0: T + H, t1: T + 2 * H, v: 12 }, { t0: T + 2 * H, t1: T + 3 * H, v: 15 }, { t0: T + 3 * H, t1: T + 5 * H, v: 0 }]);
  assert.deepEqual(st.week, [{ t0: T, t1: T + H, v: 30 }, { t0: T + H, t1: T + 5 * H, v: 31 }]);
  assert.equal(SM.stepAt(st.five, T + 2.5 * H), 15);
  assert.equal(SM.stepAt(st.five, T + 5 * H), 0);
  assert.equal(SM.stepAt([], T), null);
  assert.deepEqual(SM.usageSteps([], T, T + H), { five: [], week: [] });
  // Nothing before the first reading.
  assert.equal(SM.usageSteps([recs[1]], T, T + 5 * H).five[0].t0, T + H);
});

test('stats: cost by model, named by family and version, in a fixed order', () => {
  assert.deepEqual(['claude-opus-5-6', 'claude-haiku-4-5-20251001', 'claude-opus-5', 'sonnet', 'claude-fable-5-2', 'odd-model'].map(SM.modelLabel),
    ['Opus 5.6', 'Haiku 4.5', 'Opus 5', 'Sonnet', 'Fable 5.2', 'odd-model']);
  const turns = [
    { start: 10, costUsd: 0.5, model: 'opus', modelUsage: { 'claude-opus-5-6': { costUSD: 0.4 }, 'claude-haiku-5-5': { costUSD: 0.1 } } },
    { start: 20, costUsd: 0.3, model: 'sonnet' }, // no modelUsage: its model
    { start: 30, costUsd: 0.2, model: 'haiku', modelUsage: { 'claude-haiku-5-5': { costUSD: 0.2 } } },
    { start: 999, costUsd: 5, model: 'opus' }, // out of range
  ];
  const rows = SM.costByModel(turns, 0, 100);
  assert.deepEqual(rows.map((r) => r.label), ['Opus 5.6', 'Sonnet', 'Haiku 5.5']);
  assert.deepEqual(rows.map((r) => Math.round(r.costUsd * 100)), [40, 30, 30]);
  assert.ok(Math.abs(rows.reduce((a, r) => a + r.share, 0) - 1) < 1e-9);
  // More than six: the smallest fold into "Other", last.
  const many = ['claude-opus-5-6', 'claude-opus-5-5', 'claude-opus-5', 'claude-sonnet-5-6', 'claude-sonnet-5-5', 'claude-haiku-5-5', 'claude-haiku-4-5']
    .map((id, i) => ({ start: 1, modelUsage: { [id]: { costUSD: i + 1 } } }));
  const m = SM.costByModel(many, 0, 2);
  assert.equal(m.length, 6);
  assert.equal(m.at(-1).label, 'Other');
  assert.equal(m.at(-1).costUsd, 3); // Opus 5.6 ($1) and Opus 5.5 ($2)
  assert.deepEqual(SM.costByModel([], 0, 1), []);
  // An alias resolves to the id it ran as, so it joins that model's slice.
  assert.deepEqual(SM.costByModel(turns, 0, 100, 6, (v) => ({ sonnet: 'claude-sonnet-5-6' })[v] ?? v).map((r) => r.label), ['Opus 5.6', 'Sonnet 5.6', 'Haiku 5.5']);
});
