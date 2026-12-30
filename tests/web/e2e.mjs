// End-to-end test of the web UI in headless Chromium or Firefox against the mock server.
//
//   PW_DIR=<dir with node_modules/playwright> PLAYWRIGHT_BROWSERS_PATH=<browsers> \
//     BROWSER=chromium|firefox [FLAVOR=opencarapace] node tests/web/e2e.mjs [--shots <dir>]
//
// FLAVOR: the app whose pages the mock serves (mock_server.py --flavor); for
// opencarapace its default turn is one recorded through OpenCode (fixtures/oc-turn-tools.jsonl).
//
// Playwright isn't part of the repo: install it anywhere (npm i playwright; npx playwright
// install chromium firefox) and point PW_DIR there (pw.mjs). Starts tests/web/mock_server.py on
// a free port. Exit status: 0 all checks passed, 1 a check failed or the browser crashed, 2 the
// setup is broken (no Playwright, an unknown BROWSER, a browser that won't launch, no mock).

import { spawn, execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, readFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createServer } from 'node:net';
import { loadPlaywright, browserName, launch, failOnCrash, die } from './pw.mjs';
import { ocAdmin } from './e2e-opencarapace.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const BROWSER = browserName();
/** The app's name as its pages say it (WebBrand). */
const APP = process.env.FLAVOR === 'opencarapace' ? 'OpenCarapace' : 'Carapace';
/**
 * OpenCarapace: the chat checks run as Carapace's (the mock keeps Claude's
 * catalog), with "OpenCode" for Claude in the pages; the plan usage, Claude's sign-in and the
 * Carapace admin block are Carapace's only. OpenCarapace's own checks (the pool, the fake
 * OpenRouter sign-in, the allowlist, tokens, the AGENTS.md editor, settings, the Models table, the
 * free limit and a retry, busy models) are in e2e-opencarapace.mjs, on a second mock
 * (--oc-models); the first run runs for both (two steps in OpenCarapace).
 */
const OC = process.env.FLAVOR === 'opencarapace';
const pw = await loadPlaywright();
const shotsArg = process.argv.indexOf('--shots');
const SHOTS = shotsArg > 0 ? process.argv[shotsArg + 1] : null;
if (SHOTS) mkdirSync(SHOTS, { recursive: true });

let failures = 0;
let passes = 0;
function check(name, ok, detail = '') {
  if (ok) passes++; else failures++;
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${detail})` : ''}`);
}

async function freePort() {
  return new Promise((res) => { const s = createServer(); s.listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => res(p)); }); });
}

const tmp = mkdtempSync(join(process.env.TMPDIR ?? tmpdir(), 'carapace-e2e-'));
const mocks = new Set();
/** Starts mock_server.py on [port] and waits for its ready line (exit 2 if it dies first). */
async function startMock(port, ...args) {
  const flavor = process.env.FLAVOR ? ['--flavor', process.env.FLAVOR] : [];
  const m = spawn('python3', ['-I', join(here, 'mock_server.py'), '--port', String(port), '--speed', '3', ...flavor, ...args], {
    stdio: ['ignore', 'pipe', 'inherit'], env: { ...process.env, TMPDIR: tmp },
  });
  mocks.add(m);
  m.on('exit', () => mocks.delete(m));
  await new Promise((res, rej) => {
    m.stdout.once('data', res);
    m.once('exit', (code) => rej(new Error(`mock_server.py exited (${code}) before it was ready`)));
    m.once('error', rej);
  }).catch((e) => { killMocks(); die(e.message); });
  return m;
}
function killMocks() { for (const m of mocks) m.kill(); }

// The browser first: if it can't start, nothing else has been started.
const browser = await launch(pw, BROWSER);
const closingOnPurpose = failOnCrash(browser, killMocks);
// The main mock serves HTTPS with a throwaway self-signed certificate, as the app
// does; the browser contexts accept it (ignoreHTTPSErrors), node's fetch to the mock too.
const certPem = join(tmp, 'mock-cert.pem');
const keyPem = join(tmp, 'mock-key.pem');
try {
  execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-days', '2', '-subj', '/CN=Carapace mock',
    '-addext', 'subjectAltName=IP:127.0.0.1', '-keyout', keyPem, '-out', certPem], { stdio: 'ignore' });
} catch (e) { killMocks(); die(`openssl couldn't make the mock's certificate: ${e.message}`); }
const certFingerprint = execFileSync('openssl', ['x509', '-in', certPem, '-noout', '-fingerprint', '-sha256']).toString().trim().split('=')[1];
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0'; // node's fetch to the mock on 127.0.0.1 only
const port = await freePort();
const mock = await startMock(port, '--tls-cert', certPem, '--tls-key', keyPem);
const BASE = `https://127.0.0.1:${port}`;
// The in-page dialogs' texts (js/dialog.js: answered by clicking them, `answer`), and
// any native dialog (there should be none: a script from Claude's Markdown, or a leftover confirm()).
const dialogs = [];
const nativeDialogs = [];
const pageErrors = [];

async function newPage(opts = {}) {
  const ctx = await browser.newContext({ viewport: { width: 1400, height: 900 }, acceptDownloads: true, ignoreHTTPSErrors: true, ...opts });
  const page = await ctx.newPage();
  page.on('dialog', (d) => { nativeDialogs.push(d.message()); d.dismiss(); });
  page.on('pageerror', (e) => pageErrors.push(e.message));
  // The attack page in the preview frame (site-attack.html) logs what the browser refused.
  page.on('console', (m) => { if (m.type() === 'error' && !/\/site\/attack\.html/.test(m.location()?.url ?? '') && !/Cross-Origin Request Blocked.*\/api\//.test(m.text()) && !/401|Failed to load resource|Blocked script execution.*sandboxed/.test(m.text())
    // A sandboxed preview's relative stylesheet (the preview is the file alone: static sites have the folder).
    && !/(Content.Security.Policy|Cross-Origin-Resource-Policy).*\/api\/sessions\/|\/api\/sessions\/.*Content.Security.Policy/.test(m.text())) pageErrors.push(m.text()); });
  return { ctx, page };
}

/** Answers the page's in-page dialog (OK, or Cancel), keeping its text in `dialogs`; checks it's a labelled modal with the focus on OK. */
async function answer(page, accept = true) {
  const d = page.locator('dialog.dlg[open]');
  await d.waitFor({ timeout: 5000 });
  dialogs.push(await d.innerText());
  const ok = await d.evaluate((e) => e.matches(':modal') && e.getAttribute('aria-modal') === 'true' && !!e.getAttribute('aria-labelledby')
    && document.activeElement === e.querySelector('.dlg-actions .btn:last-child'));
  if (!ok) dialogs.push('(not a labelled modal with OK focused)');
  await (accept ? d.locator('.dlg-actions .btn').last() : d.locator('.dlg-actions .btn').first()).click();
  await d.waitFor({ state: 'detached', timeout: 3000 });
}

async function shot(page, name) {
  if (SHOTS) await page.screenshot({ path: join(SHOTS, `${BROWSER === 'chromium' ? '' : `${BROWSER}-`}${name}.png`) });
}

const turns = (page) => page.locator('#turns > .turn');
const waitIdle = (page, timeout = 20000) => page.waitForFunction(() => !document.querySelector('#statusline .spinner, #statusline .pause-mark') && !document.querySelector('.user-msg.pending'), null, { timeout });

/** Back to the tree if a file is open (the viewer takes the pane's place on every screen). */
async function toTree(p) { if (await p.isVisible('.viewer-back')) await p.click('.viewer-back'); }
async function openRow(p, name) { await toTree(p); await p.click(`.row-name:text("${name}")`); }

/**
 * Shared by both apps: Stop before the agent said anything puts the prompt
 * back into the composer (the first turn: the new-conversation screen, the session deleted; a
 * later one: just that turn), while a Stop after output keeps the turn and its "Interrupted.".
 */
async function retractChecks() {
  const { ctx, page } = await newPage();
  try {
    await page.goto(`${BASE}/pair?token=mock`);
    await page.waitForSelector('#pickers:not([hidden])');
    const working = () => page.waitForFunction(() => /is working|Starting/.test(document.querySelector('#statusline')?.textContent ?? ''), null, { timeout: 8000 });
    const serverTitles = () => page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions.map((x) => x.title));
    await send(page, 'quiet please');
    await working();
    if (SHOTS) await shot(page, 'retract-before-stop');
    await page.click('#stop-btn');
    await page.waitForFunction(() => document.querySelector('#prompt').value === 'quiet please', null, { timeout: 10000 }).catch(() => {});
    await waitIdle(page);
    check('Stop before any output, first turn: the new-conversation screen with the prompt back, no conversation or session left',
      await page.inputValue('#prompt') === 'quiet please' && await page.isVisible('#empty') && await page.isVisible('#pickers')
      && (await page.locator('.conv-item').count()) === 0 && (await serverTitles()).length === 0 && await page.isHidden('#composer-note'),
    `${await page.inputValue('#prompt')} ${JSON.stringify(await serverTitles())}`);
    await shot(page, 'retract-first-turn');
    await page.fill('#prompt', '');
    await send(page, 'hello');
    await page.waitForSelector('.user-msg:has-text("hello")');
    await waitIdle(page);
    await send(page, 'quiet again');
    await working();
    await page.click('#stop-btn');
    await page.waitForFunction(() => document.querySelector('#prompt').value === 'quiet again', null, { timeout: 10000 }).catch(() => {});
    await waitIdle(page);
    check('Stop before any output, a later turn: that prompt back, the conversation stays', await page.inputValue('#prompt') === 'quiet again'
      && (await turns(page).count()) === 1 && (await page.locator('.conv-item').count()) === 1 && !/Interrupted/.test(await page.textContent('#turns')),
    `${await turns(page).count()} ${await page.inputValue('#prompt')}`);
    await shot(page, 'retract-later-turn');
    await page.fill('#prompt', '');
    await send(page, 'long one');
    await page.waitForSelector('.tool:has(.tool-name:text("Bash")) .spinner');
    await page.click('#stop-btn');
    await waitIdle(page);
    check('Stop after output: the turn stays with its "Interrupted."', (await turns(page).count()) === 2 && /Interrupted\./.test(await turns(page).last().textContent())
      && await page.inputValue('#prompt') === '');
  } catch (e) {
    check(`retract: exception: ${e.message.split('\n')[0]}`, false);
  } finally {
    await ctx.close();
  }
}

async function send(page, text) {
  await page.fill('#prompt', text);
  await page.keyboard.press('Enter');
}

try {
  const { ctx, page } = await newPage();

  // ---- pairing ----
  await page.goto(BASE + '/');
  await page.waitForSelector('#pair:not([hidden])');
  check('unpaired: pairing screen', await page.isVisible('#pair h1'));
  await shot(page, 'desktop-pair');
  await page.goto(BASE + '/pair?token=mock');
  await page.waitForSelector('#pair', { state: 'hidden' });
  check('paired: main UI, empty state', await page.isVisible('#empty'));
  check('served over HTTPS: a secure context', await page.evaluate(() => location.protocol === 'https:' && window.isSecureContext));
  await shot(page, 'desktop-empty-light');

  // ---- model and effort pickers, slash commands ----
  await page.waitForSelector('#pickers:not([hidden])');
  const menuValues = (pg, sel) => pg.locator(sel).evaluateAll((els) => els.map((e) => e.dataset.value));
  check('pickers: the default preselected', await page.getAttribute('#model-btn', 'data-value') === 'sonnet'
    && await page.textContent('#model-btn') === 'Sonnet' && await page.inputValue('#effort-select') === 'medium');
  await page.click('#model-btn');
  check('pickers: the menu lists the current models (Fable, Opus, Sonnet, Haiku), then "Older models" (closed)',
    (await menuValues(page, '#model-menu > .mm-item[data-value]')).join() === 'fable,opus,sonnet,haiku'
    && await page.getAttribute('#mm-older-btn', 'aria-expanded') === 'false' && (await page.locator('#mm-older').count()) === 0
    && await page.getAttribute('#model-menu .mm-item[data-value="sonnet"]', 'aria-pressed') === 'true');
  await page.click('#mm-older-btn');
  check('pickers: "Older models" opens a nested list by family', await page.getAttribute('#mm-older-btn', 'aria-expanded') === 'true'
    && (await page.locator('#mm-older .mm-item').count()) === 11
    && (await page.locator('#mm-older .mm-group-label').allTextContents()).join() === 'Fable,Opus,Sonnet,Haiku');
  await shot(page, 'desktop-model-menu-older-light');
  await page.click('#mm-older .mm-item[data-value="claude-haiku-4-5-20251001"]');
  check('pickers: an older model without effort levels hides the effort picker', await page.isHidden('#model-menu')
    && await page.textContent('#model-btn') === 'Haiku 4.5' && await page.isHidden('#effort-select'));
  await page.click('#model-btn');
  check('pickers: the menu opens on the older list when an older model is picked', await page.getAttribute('#mm-older-btn', 'aria-expanded') === 'true'
    && await page.evaluate(() => document.activeElement?.dataset.value) === 'claude-haiku-4-5-20251001');
  await page.keyboard.press('Escape');
  check('pickers: Escape closes the menu, focus back on the button', await page.isHidden('#model-menu')
    && await page.evaluate(() => document.activeElement?.id) === 'model-btn');
  await page.click('#model-btn');
  await page.click('#mm-older .mm-item[data-value="claude-opus-4-6"]');
  check('pickers: an older model offers its own levels, highest first, up to the default max (high)', (await page.locator('#effort-select option').allTextContents()).join() === 'High effort,Medium effort,Low effort');
  await page.reload();
  await page.waitForSelector('#pickers:not([hidden])');
  check('pickers: the last pick (an older model) is remembered', await page.getAttribute('#model-btn', 'data-value') === 'claude-opus-4-6');
  await page.click('#model-btn');
  await page.mouse.click(5, 5);
  check('pickers: a click outside closes the menu', await page.isHidden('#model-menu'));
  await page.click('#model-btn');
  await page.click('#model-menu > .mm-item[data-value="sonnet"]');
  check('pickers: back to a current model', await page.getAttribute('#model-btn', 'data-value') === 'sonnet');
  check('pickers: effort up to high by default, highest first', (await page.locator('#effort-select option').allTextContents()).join() === 'High effort,Medium effort,Low effort');
  check('no model chip before the first message', await page.isHidden('#conv-model'));
  await page.click('#model-btn');
  await page.click('#model-menu > .mm-item[data-value="opus"]');
  await page.selectOption('#effort-select', 'high');
  await shot(page, 'desktop-new-pickers-light');
  await page.emulateMedia({ colorScheme: 'dark' });
  await shot(page, 'desktop-new-pickers-dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await send(page, '/loop 5m check the build');
  await page.waitForSelector('#composer-note:not([hidden])');
  check('slash command refused in the page, text kept', /^Slash commands are disabled\./.test(await page.textContent('#composer-note'))
    && await page.inputValue('#prompt') === '/loop 5m check the build' && (await turns(page).count()) === 0);
  await page.fill('#prompt', 'never mind');
  check('the note goes once the text is no longer a command', await page.isHidden('#composer-note'));
  const refused = await page.evaluate(async () => {
    const r = await fetch('/api/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ prompt: '/goal ship it' }) });
    const r2 = await fetch('/api/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ model: 'opus', effort: 'bogus' }) });
    return [r.status, (await r.json()).code, r2.status, (await r2.json()).code, (await (await fetch('/api/sessions')).json()).sessions.length];
  });
  check('server: slash prompt and bad effort refused, nothing created', JSON.stringify(refused) === '[400,"slash_command",400,"model_not_allowed",0]', JSON.stringify(refused));

  // ---- a turn with a tool call ----
  await send(page, 'Create hello.py and run it');
  await page.waitForSelector('.user-msg');
  // The spinner comes first with "Waiting to start…" (queued): wait for the running words.
  check('status line while running', await page.waitForFunction(() => /Starting (Claude Code|OpenCode)|(Claude|OpenCode) is working/
    .test(document.querySelector('#statusline')?.textContent ?? ''), null, { timeout: 5000 }).then(() => true, () => false),
  await page.textContent('#statusline'));
  await page.waitForSelector('.tool .tool-state.ok', { timeout: 15000 });
  await waitIdle(page);
  // (Claude Code's recorded turn starts with Bash, OpenCode's with Write: the Bash card, wherever it is.)
  const bashCard = page.locator('.tool', { has: page.locator('.tool-name', { hasText: /^Bash$/ }) }).first();
  check('tool card: Bash + command summary', (await bashCard.count()) === 1 && /hello\.py/.test(await bashCard.locator('.tool-sum').textContent()));
  check('final assistant text rendered', /printed/.test(await page.textContent('.turn .md')));
  check('turn footer: duration, cost, tokens, model', /\$0\.02.*in · .*out.*opus/.test(await page.textContent('.turn-foot')));
  const made = await page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions[0]);
  check('the session got the picked model and effort', made.model === 'opus' && made.effort === 'high', JSON.stringify(made));
  check('header shows the model, pickers gone', (await page.textContent('#conv-model')) === 'Opus · high' && await page.isHidden('#pickers'));
  const sr = await page.evaluate(async (id) => { const r = await fetch(`/api/sessions/${id}/prompt`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: '  /model haiku' }) }); return [r.status, (await r.json()).error]; }, made.id);
  check('server: /model prompt refused with the message', sr[0] === 400 && sr[1] === 'Slash commands are disabled.', JSON.stringify(sr));
  check('sidebar lists the conversation', /Create hello\.py/.test(await page.textContent('#conv-list')));
  await page.click('.tool summary');
  check('tool card expands with input and result', /hi from carapace/.test(await page.textContent('.tool .tool-body')));
  await page.waitForSelector('.row-name:text("hello.py")', { timeout: 5000 });
  check('file tree refreshed after the turn', true);
  await openRow(page, 'hello.py');
  await page.waitForSelector('.viewer .code .src code');
  check('code viewer: highlighted python with line numbers',
    (await page.locator('.viewer .src .hljs-built_in, .viewer .src .hljs-string').count()) > 0 && (await page.textContent('.viewer .gutter')).trim() === '1');
  await shot(page, 'desktop-turn-light');

  // ---- an Edit shows as a diff ----
  await send(page, 'Use the Edit tool on hello.py');
  await page.waitForFunction(() => document.querySelectorAll('#turns > .turn').length === 2);
  await waitIdle(page);
  await page.locator('.tool:has(.tool-name:text("Edit")) summary').click();
  await page.waitForSelector('.diff .del');
  check('Edit card shows a diff', (await page.locator('.diff .del').count()) === 1 && (await page.locator('.diff .add').count()) === 1);
  await page.waitForFunction(() => /hello, crab/.test(document.querySelector('.viewer .src')?.textContent ?? ''), null, { timeout: 5000 }).then(() => check('viewer re-opens the changed file', true), () => check('viewer re-opens the changed file', false));

  // ---- queueing, interrupt and send now ----
  await send(page, 'long sleep please');
  await page.waitForSelector('#stop-btn:not([hidden])');
  await page.waitForSelector('.tool:has(.tool-name:text("Bash")) .spinner');
  check('no keyboard hint in the composer', await page.locator('#composer-hint').count() === 0);
  await send(page, 'first queued');
  await send(page, 'second queued');
  await page.waitForSelector('.queued >> nth=1');
  check('two prompts queued under the conversation', (await page.locator('.queued').count()) === 2);
  // Edit the first.
  await page.locator('.queued').nth(0).locator('button:text("Edit")').click();
  await page.fill('.queued textarea', 'first queued (edited)');
  await page.click('.queued button:text("Save")');
  check('queued prompt edited', /edited/.test(await page.textContent('.queued')));
  await shot(page, 'desktop-queue-light');
  const before = await turns(page).count();
  await page.locator('.queued').nth(1).locator('button.send-now').click();
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, before, { timeout: 15000 });
  const interrupted = turns(page).nth(before - 1);
  const itext = await interrupted.textContent();
  check('interrupted turn shows "Interrupted."', /Interrupted\./.test(itext), itext.slice(0, 300));
  check('"interrupt and send now" sent that prompt next', /second queued/.test(await turns(page).nth(before).locator('.user-msg').textContent()));
  check('the other prompt is still queued', (await page.locator('.queued').count()) === 1);
  // When that turn ends, the remaining one goes by itself.
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 2, before, { timeout: 20000 });
  check('queue continues after the turn ends', /first queued \(edited\)/.test(await turns(page).nth(before + 1).locator('.user-msg').textContent()));
  await waitIdle(page);
  check('queue empty afterwards', await page.isHidden('#queue'));

  // ---- Stop (Esc) holds the queue ----
  await send(page, 'long again');
  await page.waitForSelector('.tool:has(.tool-name:text("Bash")) .spinner');
  await send(page, 'held prompt');
  await page.waitForSelector('.queued');
  await page.keyboard.press('Escape');
  await page.waitForSelector('#queue:has-text("on hold")', { timeout: 15000 });
  await waitIdle(page);
  check('Esc stops the turn', /Interrupted\./.test(await turns(page).last().textContent()));
  check('after Stop the queue is on hold', (await page.locator('.queued').count()) === 1);
  await page.click('button:text("Resume queue")');
  await page.waitForFunction(() => /held prompt/.test([...document.querySelectorAll('.user-msg')].at(-1)?.textContent ?? ''), null, { timeout: 10000 });
  check('Resume queue sends it', true);
  await waitIdle(page);

  // ---- Markdown, images, HTML, links, sanitizing ----
  await send(page, 'write a markdown report');
  await waitIdle(page);
  check('no script ran from Claude’s Markdown (no dialogs)', nativeDialogs.length === 0 && (await page.locator('dialog').count()) === 0, nativeDialogs.join('; '));
  check('Markdown table rendered', (await turns(page).last().locator('table').count()) === 1);
  check('external link opens in a new tab, no opener', await turns(page).last().locator('a[href="https://example.com"][target="_blank"][rel~="noopener"]').count() === 1);
  // Paths in the answer that name a file in /work link to it (inline code, a Markdown link; relative or /work/…).
  const md = turns(page).last().locator('.assistant .md');
  await md.locator('a.path-link[data-path="data.json"]').waitFor({ timeout: 5000 }).catch(() => {});
  const linked = await md.evaluate((m) => [...m.querySelectorAll('a.path-link')].map((a) => `${a.dataset.kind}:${a.dataset.path}`).sort());
  check('path links: relative, /work/… and Markdown-link paths that exist link to them', ['dir:notes', 'file:data.json', 'file:notes/chart.png', 'file:notes/chart.png',
    'file:notes/report.md', 'file:page.html'].every((x) => linked.includes(x)), linked.join(' '));
  check('path links: not a missing file, a URL, a path outside /work, /work itself, or a code block',
    !linked.some((x) => /missing|example|etc|^dir:$/.test(x)) && (await md.locator('pre a.path-link').count()) === 0
    && (await md.locator('code:text-is("/work")').evaluate((c) => !c.closest('a'))), linked.join(' '));
  await shot(page, 'desktop-path-links');
  await md.locator('a.path-link[data-path="data.json"]').click();
  await page.waitForSelector('.viewer .code');
  check('path link: opens the file in the viewer, as the files pane does', (await page.textContent('.viewer-path')) === 'data.json' && /dungeness/.test(await page.textContent('.viewer .src'))
    && await page.isVisible('.viewer-back'));
  await toTree(page);
  await md.locator('a.path-link[data-kind="dir"]').click();
  await page.waitForSelector('.row-name:text("report.md")');
  check('path link: a folder opens the tree at it', await page.isVisible('#tree') && (await page.locator('.row[aria-expanded="true"] .row-name:text("notes")').count()) === 1);
  await page.click('.row-name:text("notes")'); // folded again for the steps below
  await page.waitForSelector('.row-name:text("notes")');
  await openRow(page, 'notes');
  await openRow(page, 'report.md');
  await page.waitForSelector('.viewer-body .md h1');
  const img = page.locator('.viewer-body .md img[alt="chart"]');
  await img.evaluate((i) => i.decode().catch(() => {}));
  check('Markdown viewer: relative image loads from the session', await img.evaluate((i) => i.naturalWidth > 0 && i.src.includes('/file?path=notes%2Fchart.png')));
  check('Markdown viewer: no onerror attribute survived', (await page.locator('.viewer [onerror]').count()) === 0);
  await page.click('.viewer button:text("Show source")');
  check('Markdown viewer: Show source shows the Markdown', /^# /m.test(await page.textContent('.viewer .src')) && (await page.locator('.viewer-body .md').count()) === 0);
  await page.click('.viewer button:text("Show preview")');
  await page.waitForSelector('.viewer-body .md h1');
  await shot(page, 'desktop-markdown-light');
  await openRow(page, 'chart.png');
  await page.waitForSelector('.viewer img.preview');
  check('image viewer', await page.locator('.viewer img.preview').evaluate(async (i) => { await i.decode().catch(() => {}); return i.naturalWidth === 120; }));
  await openRow(page, 'page.html');
  // HTML and Markdown open as their preview; the source is a tap away.
  const frame = page.frameLocator('.viewer iframe');
  await frame.locator('h1').waitFor();
  check('HTML viewer opens the preview (its page of the session\'s site: its script ran)', /scripts ran/.test(await frame.locator('body').innerText())
    && (await page.locator('.viewer .code').count()) === 0 && await page.isVisible('.viewer button:text("Show source")'));
  check('HTML viewer: "Open in new tab" (the session\'s site) instead of "Open raw"', (await page.locator('.viewer-head a:text("Open in new tab")').count()) === 1
    && (await page.locator('.viewer-head a:text("Open raw")').count()) === 0);
  // The HTML preview fills the pane below the head; the toggle sits in the head.
  const fill = () => page.evaluate(() => {
    const v = document.querySelector('.viewer').getBoundingClientRect();
    const h = document.querySelector('.viewer-head').getBoundingClientRect();
    const f = (document.querySelector('.viewer-body iframe') ?? document.querySelector('.viewer-body .code')).getBoundingClientRect();
    return Math.abs(f.top - h.bottom) <= 1 && Math.abs(f.bottom - v.bottom) <= 1 && Math.abs(f.left - v.left) <= 1 && Math.abs(f.right - v.right) <= 1;
  });
  check('HTML viewer: the preview fills the pane', await fill());
  check('HTML viewer: Show source sits in the head, beside "Open in new tab"', (await page.locator('.viewer-head button.viewer-toggle:text("Show source")').count()) === 1
    && await page.evaluate(() => document.querySelector('.viewer-head .viewer-toggle').nextElementSibling?.textContent === 'Open in new tab'));
  await page.click('.viewer button:text("Show source")');
  await page.waitForSelector('.viewer .code');
  check('HTML viewer: the source fills the pane too', await fill());
  await shot(page, 'desktop-html-source');
  check('HTML viewer: Show source shows the source', /<script>/.test(await page.textContent('.viewer .src')) && (await page.locator('.viewer iframe').count()) === 0
    && await page.isVisible('.viewer button:text("Show preview")'));
  await page.click('.viewer button:text("Show preview")');
  await frame.locator('h1').waitFor();
  check('link out of /work is shown but not clickable', (await page.locator('.row-name.disabled:text("escape")').count()) === 1 && (await page.locator('button.row-name:text("escape")').count()) === 0);
  await openRow(page, 'blob.bin');
  await page.waitForSelector('.viewer-note');
  check('binary file: no preview, download offered', /Binary file/.test(await page.textContent('.viewer-note')));

  // ---- uploads ----
  await page.setInputFiles('#file-input', [{ name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('upload me\n') },
    { name: 'pic.png', mimeType: 'image/png', buffer: readFileSync(join(here, '../../android/app/src/main/assets/web/apple-touch-icon.png')) }]);
  check('attachments show as chips', (await page.locator('.att').count()) === 2);
  await send(page, 'Read the attached file');
  await page.waitForFunction(() => /Attached|notes\.txt/.test([...document.querySelectorAll('.user-msg')].at(-1)?.textContent ?? ''));
  check('prompt carries the uploaded paths as chips', (await turns(page).last().locator('.user-msg .chip').count()) === 2);
  await waitIdle(page);
  await toTree(page);
  await page.waitForSelector('.row-name:text("uploads")');
  check('uploads land in /work/uploads', true);
  // Same name again: not overwritten.
  await page.setInputFiles('#file-input', [{ name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('second\n') }]);
  await send(page, 'again');
  await page.waitForFunction(() => /notes-2\.txt/.test([...document.querySelectorAll('.user-msg')].at(-1)?.textContent ?? '') || [...document.querySelectorAll('.user-msg .chip')].some((c) => c.textContent.includes('notes-2.txt')));
  check('a second upload of the same name gets a new name', true);
  await waitIdle(page);

  // ---- drop and paste ----
  const dt = await page.evaluateHandle(() => { const d = new DataTransfer(); d.items.add(new File(['dropped\n'], 'dropped.txt', { type: 'text/plain' })); return d; });
  await page.dispatchEvent('#chat', 'dragenter', { dataTransfer: dt });
  check('drag shows the drop overlay', await page.isVisible('#drop-overlay'));
  await page.dispatchEvent('#chat', 'drop', { dataTransfer: dt });
  check('dropped file attached', (await page.locator('.att-name:text("dropped.txt")').count()) === 1 && await page.isHidden('#drop-overlay'));
  // (Firefox ignores clipboardData in a scripted ClipboardEvent, so this part is Chromium only.)
  if (BROWSER === 'chromium') await page.evaluate(() => {
    const d = new DataTransfer();
    d.items.add(new File([new Uint8Array([137, 80, 78, 71])], 'image.png', { type: 'image/png' }));
    document.querySelector('#prompt').dispatchEvent(new ClipboardEvent('paste', { clipboardData: d, bubbles: true, cancelable: true }));
  });
  if (BROWSER === 'chromium') check('pasted image attached with its own name', (await page.locator('.att-name').filter({ hasText: /^pasted-\d{8}-\d{6}\.png$/ }).count()) === 1);
  const natt = await page.locator('.att').count();
  await page.locator('.att:has-text("dropped.txt") button').click();
  check('an attachment can be removed', (await page.locator('.att').count()) === natt - 1);
  while (await page.locator('.att button').count()) await page.locator('.att button').first().click();

  // ---- zip download ----
  await toTree(page);
  await page.locator('.row:has(.row-name:text("hello.py")) input[type=checkbox]').check();
  await page.locator('.row:has(.row-name:text("data.json")) input[type=checkbox]').check();
  check('download button counts the selection', /Download 2 as zip/.test(await page.textContent('#files-zip')));
  const [dl] = await Promise.all([page.waitForEvent('download'), page.click('#files-zip')]);
  const zpath = join(tmp, 'sel.zip');
  await dl.saveAs(zpath);
  const names = execFileSync('python3', ['-I', '-c', 'import sys,zipfile; print(",".join(sorted(zipfile.ZipFile(sys.argv[1]).namelist())))', zpath]).toString().trim();
  check('zip has the selected files', names === 'data.json,hello.py', names);
  await openRow(page, 'data.json');
  const [dl2] = await Promise.all([page.waitForEvent('download'), page.click('.viewer-head a[download]')]);
  check('single-file download', dl2.suggestedFilename() === 'data.json', dl2.suggestedFilename());

  // ---- the file view: the viewer takes over, one selected file downloads as itself, spinners ----
  check('desktop: the open file takes the tree\'s place, with a back button', await page.isHidden('#tree') && await page.isVisible('.viewer-back'));
  await page.click('.viewer-back');
  check('desktop: back shows the tree (and no viewer)', await page.isVisible('#tree') && await page.isHidden('#viewer'));
  await page.locator('.row:has(.row-name:text("data.json")) input[type=checkbox]').uncheck();
  check('one selected file: the button says Download', (await page.textContent('#files-zip')).trim() === 'Download');
  const [dl3] = await Promise.all([page.waitForEvent('download'), page.click('#files-zip')]);
  check('one selected file downloads as itself, not a zip', dl3.suggestedFilename() === 'hello.py', dl3.suggestedFilename());
  await page.locator('.row:has(.row-name:text("uploads")) input[type=checkbox]').check();
  check('a file and a folder: a zip again', /Download 2 as zip/.test(await page.textContent('#files-zip')));
  await page.locator('.row:has(.row-name:text("uploads")) input[type=checkbox]').uncheck();
  await page.locator('.row:has(.row-name:text("hello.py")) input[type=checkbox]').uncheck();

  // ---- static sites: opened from the file view, and what a site page can't do ----
  {
    await send(page, 'build a website');
    await waitIdle(page);
    await toTree(page);
    await page.waitForSelector('.row-name:text("photo-slow.png")', { timeout: 5000 });
    // A slow image: a spinner until it's there (the mock serves *slow* files after 1.5 s).
    await openRow(page, 'photo-slow.png');
    check('viewer: a spinner while an image loads', await page.waitForSelector('.viewer .viewer-loading', { timeout: 1200 }).then(() => true, () => false));
    await page.waitForFunction(() => (document.querySelector('.viewer img.preview')?.complete && document.querySelector('.viewer img.preview')?.naturalWidth === 400), null, { timeout: 8000 });
    check('viewer: the spinner goes when it has loaded', (await page.locator('.viewer .viewer-loading').count()) === 0);
    await openRow(page, 'site');
    await page.click('.row-name:text("index.html")');
    await page.waitForSelector('.viewer-head a:text("Open in new tab")');
    const sid = await page.evaluate(() => carapaceDebug().conv.sessionId);
    const sess = await page.evaluate(async (id) => (await (await fetch(`/api/sessions/${id}`)).json()), sid);
    const SITE = `https://127.0.0.1:${port + 1}`;
    const siteUrl = `${SITE}/${sess.siteKey}/site/index.html`;
    const link = page.locator('.viewer-head a:text("Open in new tab")');
    check('"Open in new tab": the site URL (site port, site key), no opener', await link.getAttribute('href') === siteUrl && /noopener/.test(await link.getAttribute('rel')),
      await link.getAttribute('href'));
    check('the site key isn\'t the session id', sess.siteKey && sess.siteKey !== sid && sess.siteKey.length === 22);
    // The preview: the site's page in a frame (its CSS, image, script, fetch and localStorage).
    await page.frameLocator('.viewer iframe').locator('#legs:text("10")').waitFor({ timeout: 8000 }).catch(() => {});
    const pf = page.frames().find((f) => f.url() === siteUrl);
    check('HTML preview: the site page in a frame, sandboxed (scripts, its own origin; no top navigation, no popups)',
      !!pf && await page.getAttribute('.viewer iframe', 'sandbox') === 'allow-scripts allow-same-origin allow-forms allow-modals allow-downloads',
      `${pf?.url()} ${await page.getAttribute('.viewer iframe', 'sandbox')}`);
    check('HTML preview: its script ran, fetch() of the folder\'s JSON, localStorage', !!pf && await pf.evaluate(() => document.getElementById('legs').textContent === '10'
      && document.getElementById('visits').textContent === '1'));
    check('HTML preview: its CSS and image', !!pf && await pf.evaluate(async () => {
      const i = document.getElementById('crab'); await i.decode().catch(() => {});
      return getComputedStyle(document.querySelector('h1')).color === 'rgb(192, 67, 43)' && i.naturalWidth === 120;
    }));
    check('HTML preview: no "Previews run no scripts" note, no certificate card', (await page.locator('.viewer .site-cert').count()) === 0 && !/no scripts/.test(await page.textContent('.viewer-body')));
    await shot(page, 'desktop-site-preview');
    const [site] = await Promise.all([ctx.waitForEvent('page'), link.click()]);
    await site.waitForFunction(() => document.getElementById('legs')?.textContent === '10', null, { timeout: 8000 }).catch(() => {});
    // Its localStorage is the preview's (one origin; the app's page is same-site, so not partitioned away).
    check('site: its script ran, fetch() of the folder\'s JSON, localStorage (shared with the preview)', await site.evaluate(() => document.getElementById('legs').textContent === '10'
      && document.getElementById('visits').textContent === '2'));
    check('site: its CSS and image', await site.evaluate(async () => {
      const i = document.getElementById('crab'); await i.decode().catch(() => {});
      return getComputedStyle(document.querySelector('h1')).color === 'rgb(192, 67, 43)' && i.naturalWidth === 120;
    }));
    check('site: opened without an opener, on its own origin (the site port)', await site.evaluate(() => window.opener === null) && new URL(site.url()).port === String(port + 1),
      site.url());
    await site.click('#next');
    await site.waitForSelector('#two');
    check('site: a link to its second page', /page2\.html$/.test(site.url()));
    await site.goto(siteUrl);
    const before = Number(await site.evaluate(() => localStorage.getItem('visits')));
    const siteResp = await site.goto(siteUrl);
    await site.waitForFunction((n) => document.getElementById('visits')?.textContent === String(n), before + 1, { timeout: 5000 }).catch(() => {});
    check('site: localStorage kept across loads', await site.textContent('#visits') === String(before + 1), `${before} → ${await site.textContent('#visits')}`);
    check('site: framed only by its own pages and the app\'s web UI on this host (frame-ancestors)',
      siteResp.headers()['content-security-policy'] === `frame-ancestors 'self' https://127.0.0.1:${port}`, siteResp.headers()['content-security-policy']);
    const folder = await site.goto(`${SITE}/${sess.siteKey}/site`);
    check('site: a folder without its slash redirects to its index.html', folder.status() === 200 && site.url().endsWith('/site/') && (await site.textContent('h1')) === 'Crabs');
    await shot(site, 'desktop-site');

    // Another browser (its own pairing) has a session too; neither it nor an unpaired one can open this site.
    const other = await newPage();
    await other.page.goto(`${BASE}/pair?token=mock`);
    const otherSess = await other.page.evaluate(async () => (await (await fetch('/api/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' })).json()));
    const ro = await other.page.goto(siteUrl);
    check('another paired browser can\'t open the site (404)', ro.status() === 404, String(ro.status()));
    const un = await newPage();
    const ru = await un.page.goto(siteUrl);
    check('an unpaired browser can\'t open the site (401)', ru.status() === 401, String(ru.status()));
    await un.ctx.close();

    // The attack page in the owner's browser (tests/web/site-attack.html).
    const up = await page.evaluate(async ([id, html]) => {
      const f = new FormData();
      f.append('file', new Blob([html], { type: 'text/html' }), 'attack.html');
      f.append('file', new Blob(['window.LEAKED = true;\n'], { type: 'text/javascript' }), 'leak.js');
      f.append('file', new Blob(['#probe { width: 77px; }\n'], { type: 'text/css' }), 'leak.css');
      return (await fetch(`/api/sessions/${id}/files?path=site`, { method: 'POST', body: f })).status;
    }, [sid, readFileSync(join(here, 'site-attack.html'), 'utf8')]);
    check('attack page uploaded into the site', up === 201, String(up));
    const atkUrl = `${SITE}/${sess.siteKey}/site/attack.html?api=${encodeURIComponent(BASE)}&sid=${sid}&other=${otherSess.siteKey}`;
    const atk = await ctx.newPage();
    await atk.goto(atkUrl);
    await atk.waitForFunction(() => document.body.dataset.done === '1', null, { timeout: 30000 });
    const R = await atk.evaluate(() => window.__results);
    for (const k of ['corsRead', 'corsReadFile', 'xhrPost', 'img', 'script', 'stylesheet', 'noCorsGet', 'websocket', 'cookies', 'opener', 'otherBrowsersSite', 'sessionIdAsKey'])
      check(`site page can't: ${k}`, /^blocked/.test(R[k] ?? ''), R[k]);
    for (const k of ['localStorage', 'sameOriginFetch']) check(`site page can: ${k}`, /^ok/.test(R[k] ?? ''), R[k]);
    const mine = await page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions.map((x) => x.title ?? ''));
    check('site page\'s POSTs (fetch no-cors, XHR, a form) made no session', !mine.some((t) => /ATTACK/.test(t)) && mine.length > 0, mine.join('|'));
    await atk.evaluate((u) => { const f = document.createElement('iframe'); f.src = u; document.body.append(f); }, `${BASE}/`);
    await atk.waitForTimeout(1500);
    let framed = false;
    for (const f of atk.frames()) if (f !== atk.mainFrame()) framed ||= await Promise.race([f.evaluate(() => !!document.querySelector('#prompt')).catch(() => false), new Promise((r) => setTimeout(() => r(false), 3000))]);
    check('site page can\'t frame the app (frame-ancestors)', !framed);
    await atk.goto(atkUrl + '&mode=nav');
    await atk.waitForURL(`${BASE}/api/sessions`, { timeout: 8000 }).catch(() => {});
    const navText = await atk.textContent('body').catch(() => '');
    check('site page navigating to the API gets a refusal, not the data', /cross-site request/.test(navText) && !/"sessions"/.test(navText), navText.slice(0, 80));
    await atk.goto(atkUrl + '&mode=toss');
    await atk.waitForFunction(() => document.body.dataset.done === '1');
    const tossed = await atk.evaluate(() => window.__results.cookies);
    await page.reload();
    await page.waitForSelector('#conv-list');
    const after = await page.evaluate(async (id) => { const r = await fetch('/api/sessions'); return [r.status, (await r.json()).sessions?.some((x) => x.id === id)]; }, sid);
    const jar = (await ctx.cookies()).filter((c) => /^carapace_/.test(c.name)).map((c) => `${c.name}=${c.value === 'tossed' || c.value.startsWith('tossed') || c.value.startsWith('overwritten') ? c.value : '…'}@${c.path}${c.httpOnly ? ' HttpOnly' : ''}`);
    check('cookie tossing from a site page: the app still knows the owner', after[0] === 200 && after[1] === true, `${after}; jar: ${jar.join(', ')}`);
    await atk.goto(atkUrl + '&mode=untoss');
    await atk.waitForFunction(() => document.body.dataset.done === '1');

    // The attack page in the file view's preview frame (its parameters beside it: no query there).
    await page.evaluate(async ([id, params]) => {
      const f = new FormData();
      f.append('file', new Blob([params], { type: 'application/json' }), 'attack-params.json');
      return (await fetch(`/api/sessions/${id}/files?path=site`, { method: 'POST', body: f })).status;
    }, [sid, JSON.stringify({ api: BASE, sid, other: otherSess.siteKey })]);
    const appUrl = page.url();
    await toTree(page);
    await page.waitForSelector('.row-name:text("site")', { timeout: 5000 }).catch(() => {});
    if (!(await page.isVisible('.row-name:text("attack.html")'))) await page.click('.row-name:text("site")');
    await page.click('.row-name:text("attack.html")');
    let af = null;
    for (let i = 0; i < 100 && !af; i++) { af = page.frames().find((f) => /\/site\/attack\.html$/.test(f.url())); if (!af) await page.waitForTimeout(100); }
    await af?.waitForFunction(() => document.body.dataset.done === '1', null, { timeout: 30000 }).catch(() => {});
    const FR = af ? await af.evaluate(() => window.__results ?? {}).catch(() => ({})) : {};
    for (const k of ['corsRead', 'xhrPost', 'img', 'noCorsGet', 'websocket', 'cookies', 'parentDom', 'parentStorage', 'parentCookies', 'appStorage', 'popup', 'topNav'])
      check(`preview frame can't: ${k}`, /^blocked/.test(FR[k] ?? ''), FR[k]);
    check('preview frame can: localStorage (its own origin)', /^ok/.test(FR.localStorage ?? ''), FR.localStorage);
    check('preview frame: the app\'s page stayed (no top navigation, no new tab)', page.url() === appUrl && ctx.pages().length === 3 && await page.isVisible('#prompt'),
      `${page.url()} pages=${ctx.pages().length}`);
    const mine2 = await page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions.map((x) => x.title ?? ''));
    check('preview frame\'s POSTs made no session', !mine2.some((t) => /ATTACK/.test(t)), mine2.join('|'));

    // Framing the site from another origin is refused (a made-up https://evil.test page in the owner's browser).
    await atk.route('https://evil.test/**', (r) => r.fulfill({ status: 200, contentType: 'text/html', body: `<!DOCTYPE html><iframe src="${siteUrl}"></iframe>` }));
    await atk.goto('https://evil.test/');
    await atk.waitForTimeout(1500);
    let evilSaw = false;
    for (const f of atk.frames()) if (f !== atk.mainFrame()) evilSaw ||= await Promise.race([f.evaluate(() => !!document.getElementById('crab')).catch(() => false), new Promise((r) => setTimeout(() => r(false), 3000))]);
    check('another origin can\'t frame the site (frame-ancestors)', !evilSaw);
    await atk.close();

    // The site port's certificate not accepted (Firefox: per port): simulated by refusing the port in a fresh page of the owner's browser.
    {
      const cp = await ctx.newPage();
      await cp.route(`${SITE}/**`, (r) => r.abort('connectionrefused'));
      await cp.goto(`${BASE}/`);
      await cp.waitForSelector('#conv-list');
      // The same conversation comes back (this browser's current one).
      await cp.waitForSelector('.row-name:text("site")', { timeout: 8000 }).catch(() => {});
      if (!(await cp.isVisible('.row-name:text("index.html")'))) await cp.click('.row-name:text("site")').catch(() => {});
      await cp.click('.row-name:text("index.html")').catch(() => {});
      const card = await cp.waitForSelector('.viewer .site-cert', { timeout: 10000 }).then(() => true, () => false);
      check('certificate card when the site port can\'t be loaded: what to do, a link to the site port, Try again',
        card && /open the site port once and accept its certificate/.test(await cp.textContent('.viewer .site-cert'))
        && await cp.getAttribute('.site-cert a', 'href') === siteUrl && await cp.getAttribute('.site-cert a', 'target') === '_blank'
        && (await cp.locator('.site-cert button:text("Try again")').count()) === 1 && (await cp.locator('.viewer iframe').count()) === 0);
      await shot(cp, 'desktop-site-cert-card');
      await cp.unroute(`${SITE}/**`);
      await cp.click('.site-cert button:text("Try again")').catch(() => {});
      await cp.frameLocator('.viewer iframe').locator('#legs:text("10")').waitFor({ timeout: 8000 }).catch(() => {});
      check('certificate card: Try again once it\'s accepted frames the site', (await cp.locator('.viewer .site-cert').count()) === 0
        && (await cp.frameLocator('.viewer iframe').locator('#legs').textContent().catch(() => '')) === '10');
      await cp.close();
    }
    await site.close();
    await other.ctx.close();
    await toTree(page);
  }

  // ---- thinking, errors ----
  await send(page, 'think about crabs');
  await waitIdle(page);
  check('thinking is collapsed', (await turns(page).last().locator('details.thinking:not([open])').count()) === 1);
  await send(page, 'cause an error');
  await waitIdle(page);
  check('error event shown', (await turns(page).last().locator('.error-msg').count()) === 1);
  await send(page, 'slots please');
  await page.waitForSelector('#statusline:has-text("free slot")');
  check('server-side queue position shown', /position 2/.test(await page.textContent('#statusline')));
  await waitIdle(page);
  // ---- execution slots and the memory guard ----
  await send(page, 'exec something');
  await page.waitForSelector('#statusline:has-text("run a command")');
  check('exec: waiting for a slot to run a command, with its position', /Waiting for a free slot to run a command \(position 2\)/.test(await page.textContent('#statusline')), await page.textContent('#statusline'));
  await page.waitForSelector('#statusline:has-text("position 1")', { timeout: 5000 }).then(() => check('exec: the position follows', true), () => check('exec: the position follows', false));
  await waitIdle(page);
  check('exec: the turn ran after its slot came', /printed/.test(await turns(page).last().textContent()));
  await send(page, 'memory heavy job');
  await page.waitForSelector('#statusline:has-text("Paused")', { timeout: 8000 });
  check('memory: paused shown calmly in the status line', /Paused: the phone is low on memory/.test(await page.textContent('#statusline')) && (await page.locator('#statusline .pause-mark').count()) === 1);
  await shot(page, 'memory-paused');
  await waitIdle(page);
  const mt = await turns(page).last().textContent();
  check('memory: resumed note with how long', /Paused for \d+ s while the phone was low on memory\./.test(mt), mt.slice(0, 300));
  check('memory: the killed command’s note (what Claude was told)', /stopped `python3` \(812 MB\) because the phone was about to run out of memory/.test(mt)
    && (await turns(page).last().locator('.note-warn').count()) === 2);
  await shot(page, 'memory-killed');

  // ---- sub-agents (recorded on the BLU) ----
  await send(page, 'subagent please');
  await page.waitForSelector('#turns > .turn:last-child details.agent');
  const agentCard = () => turns(page).last().locator('details.agent');
  await page.waitForSelector('#statusline:has-text("taking up a background sub-agent")', { timeout: 15000 });
  check('sub-agent: its report is a turn of its own (status line says so)', true);
  check('sub-agent: the card is done, its result the report (not "Async agent launched")',
    (await turns(page).nth(-2).locator('details.agent .tool-state.ok').count()) === 1);
  check('sub-agent: the report block in the new turn, no prompt', (await turns(page).last().locator('details.report').count()) === 1
    && /Sub-agent finished/.test(await turns(page).last().locator('details.report summary').textContent())
    && /Reply with kumquat · kumquat/.test(await turns(page).last().locator('details.report summary').textContent())
    && (await turns(page).last().locator('.user-msg').count()) === 0);
  await send(page, 'after the report');
  check('sub-agent: a message during the report’s turn is queued', /1 queued/.test(await page.textContent('#queue')));
  await shot(page, 'subagent-report-turn');
  await page.waitForFunction(() => [...document.querySelectorAll('#turns > .turn .user-msg')].some((u) => /after the report/.test(u.textContent)), null, { timeout: 15000 });
  await waitIdle(page);
  check('sub-agent: the queued message went after the report’s turn', /after the report/.test(await turns(page).last().locator('.user-msg').textContent())
    && /kumquat/.test(await turns(page).nth(-2).textContent()));
  await turns(page).nth(-3).locator('details.agent > summary').click();
  const body = await turns(page).nth(-3).locator('details.agent .tool-body').textContent();
  check('sub-agent: the card opens on its prompt, what it did, its report', /Prompt/.test(body) && /What it did/.test(body) && /Report/.test(body) && /kumquat/.test(body), body.slice(0, 300));
  await shot(page, 'subagent-card');
  await send(page, 'three agents in the background');
  await page.waitForSelector('#statusline:has-text("3 sub-agents are working in the background")', { timeout: 15000 });
  check('sub-agents: three in the background, the status line says so with a Stop', (await page.locator('#statusline .bg-stop').count()) === 1
    && (await turns(page).last().locator('details.agent .bg-label').count()) === 3);
  check('sub-agents: the composer stays open (messages go to Claude meanwhile)', await page.isHidden('#stop-btn'));
  await shot(page, 'subagents-background');
  await page.click('#statusline .bg-stop');
  await answer(page);
  // (The status line follows the event at once, the turns at the next animation frame.)
  await page.waitForFunction(() => !document.querySelector('#statusline .bg-stop')
    && [...document.querySelectorAll('#turns > .turn:last-child details.agent .tool-state')].every((e) => e.textContent === 'stopped'), null, { timeout: 5000 }).catch(() => {});
  const stopped = await turns(page).last().locator('details.agent .tool-state').allTextContents();
  check('sub-agents: Stop asks, then ends them (cards say stopped)', dialogs.some((d) => /Stop the 3 background sub-agents/.test(d))
    && stopped.join() === 'stopped,stopped,stopped', `${dialogs.at(-1)} ${stopped.join()}`);

  // ---- reload: from localStorage + replay, no duplicates ----
  const count = await turns(page).count();
  await page.reload();
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length >= n, count);
  await page.waitForTimeout(1000);
  check('reload restores the conversation without duplicates', (await turns(page).count()) === count, `${await turns(page).count()} vs ${count}`);

  // ---- going offline and back ----
  await ctx.setOffline(true);
  await page.waitForSelector('#conn[data-state="closed"], #conn[data-state="connecting"]', { timeout: 10000 }).catch(() => {});
  await ctx.setOffline(false);
  await page.waitForSelector('#conn[data-state="open"]', { timeout: 15000 }).then(() => check('reconnects after going offline', true), () => check('reconnects after going offline', false));

  // ---- maintenance (a Reinstall of the Linux system): the prompt waits in the queue and goes when it's over ----
  await fetch(`${BASE}/mock/maintenance?on=1`, { method: 'POST' });
  const beforeMaint = await turns(page).count();
  await send(page, 'Say hi after the update');
  await page.waitForSelector('.queue-maintenance', { timeout: 5000 }).catch(() => {});
  check('maintenance: inline note, the message stays queued', /reinstalling its Linux system \(about 20 minutes\)/.test(await page.textContent('#queue'))
    && /Say hi after the update/.test(await page.textContent('#queue .queued-text')) && /Try now/.test(await page.textContent('#queue')));
  check('maintenance: no "Refused" toast', !/Refused|Couldn’t send/.test(await page.textContent('#toasts')));
  check('maintenance: not shown as a turn', (await turns(page).count()) === beforeMaint);
  await shot(page, 'desktop-maintenance-light');
  await page.waitForTimeout(2600); // the first retry (2 s) is refused too
  check('maintenance: still queued after a retry', await page.isVisible('.queue-maintenance') && (await turns(page).count()) === beforeMaint);
  // The phone out of reach for a moment (the app restarted mid-reinstall): still waiting, not on hold.
  await fetch(`${BASE}/mock/maintenance?on=1&unreachable=1`, { method: 'POST' });
  await page.waitForTimeout(4000); // the next retry (3.2 s) gets no answer
  check('maintenance: a retry the phone doesn\'t answer keeps it waiting (not on hold)', await page.isVisible('.queue-maintenance')
    && !/on hold/.test(await page.textContent('#queue')) && (await turns(page).count()) === beforeMaint, await page.textContent('#queue'));
  await fetch(`${BASE}/mock/maintenance?on=1`, { method: 'POST' });
  await fetch(`${BASE}/mock/maintenance?on=0`, { method: 'POST' });
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, beforeMaint, { timeout: 15000 })
    .catch(() => {});
  await waitIdle(page);
  check('maintenance over: the queued message was sent by itself', /Say hi after the update/.test(await turns(page).last().locator('.user-text').textContent())
    && await page.isHidden('#queue'));

  // ---- plan usage, this browser's share, the context ----
  if (!OC) {
    const chip = () => page.textContent('#usage-meter');
    const label = (pg = page) => pg.getAttribute('#usage-meter', 'aria-label');
    const FIGURE = /^(\d+|<1) % · resets in \d+h \d\dm$/;
    await page.waitForFunction(() => /resets in/.test(document.querySelector('#usage-meter').textContent));
    check('usage: one figure in the top bar, this browser\'s allowance used and when it resets, with a bar',
      FIGURE.test(await chip()) && (await page.locator('#usage-meter .u-bar .u-fill').count()) === 1 && !/5 h|wk|you/.test(await chip()), await chip());
    check('usage: the header is just "Carapace"', (await page.textContent('.topbar h1')).trim() === APP && (await page.locator('#conv-title').count()) === 0);
    check('usage: the context size of the autocompaction window', /^[\d.]+k \/ 400k$/.test(await page.textContent('#conv-ctx')), await page.textContent('#conv-ctx'));
    // No popover: not a button, nothing opens on a click; the sentences are its label and tooltip.
    await page.click('#usage-meter');
    check('usage: the meter is a plain figure: no button, no popover', (await page.locator('button#usage-meter, #usage-pop, .usage-pop').count()) === 0
      && await page.evaluate(() => document.activeElement?.id !== 'usage-meter'));
    const lab = await label();
    check('usage: its label says how much is used, when it resets, why the share', /This device has used (\d+|<1) % of its usage\./.test(lab)
      && /It resets in \d+h \d\dm \(at /.test(lab) && /the only device used in the past 5 hours/.test(lab) && (await page.getAttribute('#usage-meter', 'title')) === lab.replace(/^Usage: /, ''), lab);
    // A second browser (its own pairing) runs a turn: each gets half.
    const b2 = await newPage();
    await b2.page.goto(`${BASE}/pair?token=mock`);
    await b2.page.waitForSelector('#prompt');
    await send(b2.page, 'Say hi from the second browser');
    await b2.page.waitForSelector('.turn-foot', { timeout: 20000 });
    await waitIdle(b2.page);
    await b2.page.waitForFunction(() => /shared by the 2 devices/.test(document.querySelector('#usage-meter').getAttribute('aria-label')), null, { timeout: 5000 }).catch(() => {});
    check('usage: two browsers with turns split the share (the second one)', FIGURE.test(await b2.page.textContent('#usage-meter'))
      && /shared by the 2 devices used in the past 5 hours/.test(await label(b2.page)), await label(b2.page));
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange'))); // coming back reloads the numbers
    await page.waitForFunction(() => /shared by the 2 devices/.test(document.querySelector('#usage-meter').getAttribute('aria-label')), null, { timeout: 5000 }).catch(() => {});
    check('usage: … and the first one', /shared by the 2 devices used in the past 5 hours/.test(await label()), await label());
    await b2.ctx.close();
    // The fixed share at 1 %: nothing left after the 2-point margin, so the next prompt is held.
    const adm = await newPage();
    await adm.page.goto(`${BASE}/mock/admin`);
    const putSettings = (o) => adm.page.evaluate(async (body) => (await fetch('/api/admin/settings', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })).status, o);
    check('usage: the fixed share saved', await putSettings({ usageShareFixed: true, usageSharePercent: 1 }) === 200);
    const n0 = await turns(page).count();
    await send(page, 'Say hi over the share');
    await page.waitForSelector('.queue-usage', { timeout: 5000 }).catch(() => {});
    check('usage: over the share the prompt is held, saying when the usage resets',
      /This device has used up its usage\. It resets in \d+h \d\dm \(at [^)]+\); your message will be sent then\./.test(await page.textContent('#queue'))
      && /Say hi over the share/.test(await page.textContent('#queue .queued-text')) && /Try now/.test(await page.textContent('#queue')), await page.textContent('#queue'));
    check('usage: not a turn, no failure toast; the meter at 100 %, red', (await turns(page).count()) === n0 && !/Refused|Couldn’t send/.test(await page.textContent('#toasts'))
      && await page.getAttribute('#usage-meter', 'data-level') === 'full' && /^100 % · resets in/.test(await chip()), await chip());
    await shot(page, 'desktop-usage-held');
    await page.click('#queue .send-now');
    await page.waitForTimeout(800);
    check('usage: Try now while still over: held again', await page.isVisible('.queue-usage') && (await turns(page).count()) === n0);
    await putSettings({ usageShareFixed: false, usageSharePercent: 30 });
    await page.click('#queue .send-now');
    await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, n0, { timeout: 8000 }).catch(() => {});
    await waitIdle(page);
    check('usage: back under the share, Try now sends it', /Say hi over the share/.test(await turns(page).last().locator('.user-text').textContent()) && await page.isHidden('#queue'));
    // The plan's weekly limit reached: like this device being out of usage until the week resets; then sent by itself.
    await fetch(`${BASE}/mock/usage?rejected=1&window=seven_day&seven=100&week_reset_in=4`, { method: 'POST' });
    const n1 = await turns(page).count();
    await send(page, 'Say hi after the reset');
    await page.waitForSelector('.queue-usage', { timeout: 5000 }).catch(() => {});
    check('usage: the weekly limit: held with the same note, the week\'s reset', /This device has used up its usage\. It resets in (1m|under a minute) \(at [^)]+\); your message will be sent then\./.test(await page.textContent('#queue'))
      && (await turns(page).count()) === n1 && /^100 % · resets in (1m|under a minute)$/.test(await chip()), `${await page.textContent('#queue')} | ${await chip()}`);
    check('usage: the label names the weekly limit', /weekly limit is reached/.test(await label()), await label());
    await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, n1, { timeout: 20000 }).catch(() => {});
    await waitIdle(page);
    await page.waitForFunction(() => document.querySelector('#usage-meter').dataset.level !== 'full', null, { timeout: 5000 }).catch(() => {});
    check('usage: after the reset the held prompt was sent by itself', /Say hi after the reset/.test(await turns(page).last().locator('.user-text').textContent())
      && await page.isHidden('#queue') && await page.getAttribute('#usage-meter', 'data-level') !== 'full',
      `${await turns(page).last().locator('.user-text').textContent()} | ${await page.textContent('#queue')} | ${await page.getAttribute('#usage-meter', 'data-level')}`);
    await adm.ctx.close();
  }

  // ---- dark mode, phone width ----
  await page.emulateMedia({ colorScheme: 'dark' });
  await openRow(page, 'report.md').catch(() => {});
  await page.waitForTimeout(300);
  await shot(page, 'desktop-markdown-dark');
  await page.emulateMedia({ colorScheme: 'light' });

  // ---- expiry and resume ----
  const sid = await page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions[0].id);
  await fetch(`${BASE}/mock/expire?id=${sid}`, { method: 'POST' });
  await page.waitForSelector('#expired:not([hidden])', { timeout: 5000 });
  check('expired session: banner offers resume', await page.isVisible('#resume-btn'));
  check('files pane says the files are gone', /deleted/.test(await page.textContent('#tree')));
  check('sidebar marks it "files gone"', /files gone/.test(await page.textContent('#conv-list')));
  await shot(page, 'desktop-expired-light');
  await page.click('#resume-btn');
  check('resume hint shown', await page.isVisible('#resume-hint'));
  const turnsBefore = await turns(page).count();
  await send(page, 'Continue please');
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, turnsBefore, { timeout: 10000 });
  await waitIdle(page);
  check('resumed: a new-session divider', (await page.locator('.session-divider').count()) === 1);
  check('resumed prompt shows as the typed text, marked with context', /Continue please/.test(await turns(page).last().locator('.user-text').textContent()) && /earlier conversation/.test(await turns(page).last().locator('.context-note').textContent()));
  const newSess = await page.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions);
  const convTitle = await page.evaluate(() => JSON.parse(localStorage.getItem('carapace.v1.index'))[0]?.title);
  check('the new session is titled like the conversation', newSess.length === 1 && newSess[0].id !== sid && newSess[0].title === convTitle && !/previous_conversation/.test(newSess[0].title), `${newSess[0]?.title} vs ${convTitle}`);
  check('expired banner gone after resume', await page.isHidden('#expired'));
  check('resumed session keeps the conversation’s model', newSess[0].model === 'opus' && newSess[0].effort === 'high' && (await page.textContent('#conv-model')) === 'Opus · high');
  await shot(page, 'desktop-resumed-light');

  // ---- phone ----
  const mobile = BROWSER === 'chromium' ? { isMobile: true } : {};
  const phone = await newPage({ viewport: { width: 412, height: 915 }, ...mobile, hasTouch: true, storageState: await ctx.storageState() });
  const p = phone.page;
  await p.goto(BASE + '/');
  await p.waitForSelector('#turns > .turn');
  check('phone: tabs visible, files pane hidden', await p.isVisible('#tab-files') && await p.isHidden('#files'));
  await shot(p, 'phone-chat-light');
  await p.click('#tab-files');
  await p.waitForSelector('.row-name:text("hello.py")');
  check('phone: Files tab shows the tree', await p.isVisible('#tree'));
  await shot(p, 'phone-files-light');
  await openRow(p, 'hello.py');
  await p.waitForSelector('.viewer .code');
  check('phone: viewer replaces the tree, with a back button', await p.isHidden('#tree') && await p.isVisible('.viewer-back'));
  await shot(p, 'phone-viewer-light');
  await p.click('.viewer-back');
  check('phone: back to the tree', await p.isVisible('#tree'));
  await p.click('#tab-chat');
  await p.click('#menu-btn');
  await p.waitForTimeout(250);
  check('phone: conversations drawer', await p.isVisible('#sidebar .conv-item'));
  await shot(p, 'phone-drawer-light');
  await p.click('#backdrop', { position: { x: 380, y: 400 } });
  await p.emulateMedia({ colorScheme: 'dark' });
  await p.waitForTimeout(200);
  await shot(p, 'phone-chat-dark');
  // Queue on the phone: the send button (no Enter-to-send on touch).
  await p.fill('#prompt', 'long on phone');
  await p.click('#send-btn');
  await p.waitForSelector('#stop-btn:not([hidden])');
  await p.fill('#prompt', 'queued on phone');
  await p.click('#send-btn');
  await p.waitForSelector('.queued');
  await shot(p, 'phone-queue-dark');
  await p.click('#stop-btn');
  await p.waitForSelector('#queue:has-text("on hold")');
  await waitIdle(p);
  check('phone: Stop button interrupts, queue on hold', /Interrupted\./.test(await turns(p).last().textContent()));
  await p.locator('.queued button:text("Remove")').click();
  await p.fill('#prompt', 'markdown on the phone');
  await p.click('#send-btn');
  await p.waitForSelector('.user-msg:has-text("markdown on the phone")');
  await waitIdle(p);
  await shot(p, 'phone-markdown-chat-dark');
  await turns(p).last().locator('a.path-link[data-path="page.html"]').click();
  await p.frameLocator('.viewer iframe').locator('h1').waitFor();
  check('phone: a path link opens the file in the files pane', await p.isVisible('#files') && await p.isHidden('#tree') && (await p.textContent('.viewer-path')) === 'page.html');
  check('phone: the HTML preview fills the pane', await p.evaluate(() => {
    const v = document.querySelector('.viewer').getBoundingClientRect();
    const f = document.querySelector('.viewer-body iframe').getBoundingClientRect();
    return Math.abs(f.bottom - v.bottom) <= 1 && Math.abs(f.right - v.right) <= 1 && f.height > 500;
  }));
  await shot(p, 'phone-html-preview-dark');
  await p.click('.viewer button:text("Show source")');
  await p.waitForSelector('.viewer .code');
  await shot(p, 'phone-html-source-dark');
  await p.click('.viewer-back');
  await p.click('#tab-chat');
  await turns(p).last().locator('a.path-link[data-path="data.json"]').scrollIntoViewIfNeeded();
  await shot(p, 'phone-path-links-dark');
  await p.click('#tab-files');
  await openRow(p, 'notes');
  await openRow(p, 'report.md');
  await p.waitForSelector('.viewer-body .md h1');
  await shot(p, 'phone-markdown-dark');
  await p.click('.viewer-back');
  await openRow(p, 'chart.png');
  await p.waitForSelector('.viewer img.preview');
  await p.emulateMedia({ colorScheme: 'light' });
  await shot(p, 'phone-image-light');
  await p.click('#tab-chat');
  await p.click('#menu-btn');
  await p.waitForTimeout(250);
  await p.click('#new-btn');
  await p.waitForSelector('#pickers:not([hidden])');
  await p.waitForTimeout(350); // the drawer closing
  check('phone: pickers in a new conversation, the last choice remembered', await p.getAttribute('#model-btn', 'data-value') === 'opus' && await p.inputValue('#effort-select') === 'high');
  const fits = await p.evaluate(() => { const b = document.querySelector('.composer-bar').getBoundingClientRect(); return [...document.querySelectorAll('.composer-bar > *:not([hidden])')].every((e) => { const r = e.getBoundingClientRect(); return r.width === 0 || (r.right <= b.right + 1 && r.left >= b.left - 1); }); });
  check('phone: pickers fit the composer bar', fits);
  await shot(p, 'phone-new-pickers-light');
  await p.emulateMedia({ colorScheme: 'dark' });
  await shot(p, 'phone-new-pickers-dark');
  await p.emulateMedia({ colorScheme: 'light' });
  await phone.ctx.close();
  // Narrow phones: the model badge clipped the name; once the first prompt is
  // sent the name goes (the logo stays) and the top bar's items fit without overlapping.
  const narrow = await newPage({ viewport: { width: 360, height: 800 }, ...mobile, hasTouch: true });
  const np = narrow.page;
  await np.goto(`${BASE}/pair?token=mock`); // its own browser: its conversations stay out of the desktop's list
  await np.waitForSelector('#prompt');
  const topbar = () => np.evaluate(() => {
    const r = (e) => e.getBoundingClientRect();
    const name = r(document.querySelector('.topbar .brand span'));
    const items = ['#menu-btn', '.topbar .brand .logo', '#conv-model', '#conn', '.tabs'].map((q) => document.querySelector(q))
      .filter((e) => e && !e.hidden && r(e).width > 0).map(r);
    const overlap = items.some((a, i) => items.some((b, j) => j > i && a.right > b.left + 0.5 && b.right > a.left + 0.5));
    return { nameShown: name.width > 1, overlap, fits: items.every((x) => x.left >= -0.5 && x.right <= innerWidth + 0.5), chip: !document.querySelector('#conv-model').hidden };
  });
  for (const width of [360, 390]) {
    await np.setViewportSize({ width, height: 800 });
    if (width === 390) { await np.click('#menu-btn'); await np.waitForTimeout(250); await np.click('#new-btn'); await np.waitForTimeout(350); }
    const before = await topbar();
    check(`phone ${width} px: before the first prompt, the name shows`, before.nameShown && !before.chip && !before.overlap && before.fits, JSON.stringify(before));
    await shot(np, `phone-${width}-topbar-before`);
    await np.fill('#prompt', `hi at ${width} px`);
    await np.click('#send-btn');
    await np.waitForSelector('#conv-model:not([hidden])');
    await waitIdle(np);
    const after = await topbar();
    check(`phone ${width} px: after it, the badge in the name's place, nothing overlaps or clips`, !after.nameShown && after.chip && !after.overlap && after.fits, JSON.stringify(after));
    await shot(np, `phone-${width}-topbar-after`);
  }
  await narrow.ctx.close();

  // ---- a new conversation, then delete ----
  await page.click('#new-btn');
  check('new conversation: empty', await page.isVisible('#empty'));
  await page.locator('.conv-item').first().locator('.conv-del').click();
  await answer(page);
  await page.waitForTimeout(300);
  check('delete asks first and removes it', dialogs.some((d) => /Delete/.test(d)) && (await page.locator('.conv-item').count()) === 0);
  await ctx.close();

  await retractChecks();
  if (OC) await ocAdmin({ browser, startMock, freePort, check, SHOTS, turns, waitIdle, answer });
  // ---- the admin page (the app's WebView gets the admin cookie from CookieManager; here /mock/admin) ----
  if (!OC) {
    const lan = await newPage({ viewport: { width: 1100, height: 900 } });
    const anon = await lan.page.goto(`${BASE}/api/admin/status`);
    check('admin API without the admin token → 403', anon.status() === 403);
    await lan.page.goto(`${BASE}/pair?token=mock`);
    const withApi = await lan.page.evaluate(async () => (await fetch('/api/admin/settings')).status);
    check('admin API with only the API token (a paired browser) → 403', withApi === 403);
    const { ctx: actx, page: a } = await newPage({ viewport: { width: 412, height: 915 } });
    await a.goto(`${BASE}/mock/admin`);
    await a.waitForSelector('#server-pill[data-state="running"]');
    check('admin: server status shown', /Serving/.test(await a.textContent('#server-pill')) && /127\.0\.0\.1/.test(await a.textContent('#lan-url')));
    check('admin: QR code and pairing link', (await a.locator('#qr svg path.qr-dark').count()) === 1 && /^https:\/\/.*pair\?token=mock$/.test(await a.textContent('#pair-url')));
    // HTTPS: the certificate's fingerprint under the QR code, in rows of 8 pairs; the plain HTTP switch with its warning.
    const fpShown = (await a.textContent('#tls-fp')).split('\n');
    check('admin: the certificate\'s SHA-256 fingerprint, as the browser shows it', fpShown.length === 4 && fpShown.join(':') === certFingerprint
      && /^Encrypted \(HTTPS\)/.test(await a.textContent('#tls-text')) && !(await a.isChecked('#plain-http')), fpShown.join(':'));
    await shot(a, 'admin-phone-pairing-https');
    const nDialogs = dialogs.length;
    await a.click('#plain-http');
    await answer(a, false);
    await a.waitForTimeout(300);
    check('admin: plain HTTP asks first (warning), Cancel keeps HTTPS', dialogs.length === nDialogs + 1 && /read and change the traffic/.test(dialogs.at(-1))
      && !(await a.isChecked('#plain-http')) && /^https:/.test(await a.textContent('#pair-url')));
    await a.click('#plain-http');
    await answer(a);
    await a.waitForFunction(() => /^http:/.test(document.querySelector('#pair-url').textContent));
    const plainSaved = await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()).plainHttp);
    check('admin: plain HTTP on: saved, the link is http://, the fingerprint hidden, the warning shown',
      plainSaved === true && await a.isChecked('#plain-http') && await a.isHidden('#tls-fp') && /^Not encrypted \(plain HTTP\)/.test(await a.textContent('#tls-text')));
    await shot(a, 'admin-phone-pairing-plain');
    const nDialogs2 = dialogs.length;
    await a.click('#plain-http');
    await a.waitForFunction(() => /^https:/.test(document.querySelector('#pair-url').textContent));
    check('admin: back to HTTPS without asking', dialogs.length === nDialogs2 && (await a.locator('dialog.dlg').count()) === 0 && !(await a.isChecked('#plain-http')) && await a.isVisible('#tls-fp'));
    check('admin: checklist outside the app says so', (await a.locator('.check[data-id="android"][data-state="unknown"]').count()) === 1);
    // The server stopped (the app answers the status itself): what needs it is greyed out, then it comes back live.
    await a.evaluate(async () => fetch('/mock/server?running=0', { method: 'POST' }));
    await a.waitForSelector('#server-pill[data-state="stopped"]', { timeout: 8000 });
    check('admin: stopped: the page still shows, server facts hidden, the rest greyed with a note',
      await a.isHidden('#server-facts') && await a.evaluate(() => document.querySelector('#sec-models').inert && document.querySelector('#sec-settings').inert
        && document.querySelector('#sec-account').inert && !document.querySelector('#sec-setup').inert)
      && await a.isVisible('#sec-models .offline-note') && (await a.locator('#checklist .check').count()) >= 3
      && /^Stopped/.test(await a.textContent('#server-note')));
    check('admin: stopped: the checklist still names Claude Code\'s version', /^Version 2\.1\.35\d/.test(await a.textContent('.check[data-id="claude"] .check-why'))
      && /Claude Code 2\.1\.35\d/.test(await a.textContent('#versions')), await a.textContent('.check[data-id="claude"] .check-why'));
    await a.waitForSelector('#tiles .tile', { timeout: 8000 }).catch(() => {});
    check('admin: stopped: the statistics still show (the app reads their files), the settings read-only',
      (await a.locator('#tiles .tile').count()) === 6 && (await a.locator('#chart-conns .row-label').count()) >= 2
      && await a.evaluate(() => !document.querySelector('#sec-stats').inert && document.querySelector('#sec-settings').inert)
      && await a.inputValue('#set-idleDeleteHours') !== '' && /Start the server to change these/.test(await a.textContent('#sec-settings .offline-note'))
      && /^Kept: /.test(await a.textContent('#stats-files')), await a.textContent('#tiles'));
    await shot(a, 'admin-phone-stopped');
    await a.evaluate(async () => fetch('/mock/server?running=1', { method: 'POST' }));
    await a.waitForSelector('#server-pill[data-state="running"]', { timeout: 8000 });
    await a.waitForSelector('#models-list .mrow', { timeout: 8000 });
    check('admin: started again: the page reloads into the live state', await a.evaluate(() => !document.querySelector('#sec-models').inert) && await a.isVisible('#server-facts'));
    // Server card, header, checklist (no "Linux system and Claude Code" card; Claude Code updates itself)
    check('admin: no setup card once everything is set up', await a.isHidden('#sec-firstrun'));
    check('admin: Server card: address; browsers connected, turns now; the 5h and weekly limits; running for on its own row',
      (await a.locator('#server-facts dt').allTextContents()).join() === 'Address,Browsers connected,Turns now,5h limit,Weekly limit,Running for'
      && await a.evaluate(() => { const r = (id) => document.getElementById(id).getBoundingClientRect(); return Math.abs(r('count-conns').top - r('count-turns').top) < 2
        && Math.abs(r('usage-five').top - r('usage-week').top) < 2 && r('usage-five').top > r('count-turns').bottom && r('uptime').top > r('usage-five').bottom; }),
      (await a.locator('#server-facts dt').allTextContents()).join());
    check('admin: Instructions card without the "New turns see changes" line', !/New turns see/.test(await a.textContent('#sec-claudemd .lead')));
    await a.waitForFunction(() => /Claude Code 2\.1\.357/.test(document.querySelector('#versions').textContent));
    check('admin: versions in the header, with Debian\'s last update', /^0\.0\.1-mock \(debug\) · Claude Code 2\.1\.357 · Debian 2026-12-27$/.test(await a.textContent('#versions')), await a.textContent('#versions'));
    check('admin: no Linux system/Claude Code card, no channel picker', (await a.locator('#sec-system, #claude-channel').count()) === 0);
    check('admin: checklist has the system (built on the phone, updating itself) and Claude Code (updating itself)',
      /Debian trixie, built on this phone 2026-12-25; updates itself from deb\.debian\.org \(checked .*; last updated .* \(14 packages\)\)/.test(await a.textContent('.check[data-id="rootfs"]'))
      && (await a.locator('.check[data-id="claude"][data-state="ok"]').count()) === 1 && /updates itself/.test(await a.textContent('.check[data-id="claude"]')));
    await a.evaluate(async () => fetch('/mock/auto-fail', { method: 'POST' }));
    await a.waitForSelector('.check[data-id="claude"][data-state="unknown"]', { timeout: 6000 });
    check('admin: a failed automatic update shows in the checklist with Try now', /failed .*HTTP 503.*within an hour/.test(await a.textContent('.check[data-id="claude"]'))
      && await a.isVisible('.check[data-id="claude"] button:has-text("Try now")'));
    await a.locator('#sec-setup').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-claude-update-failed');
    await a.click('.check[data-id="claude"] button:has-text("Try now")');
    await a.waitForFunction(() => /Updating 2\.1\.358: Downloading… \d+ %/.test(document.querySelector('.check[data-id="claude"]').textContent), null, { timeout: 8000 });
    check('admin: the update shows its progress in the checklist', true);
    await a.waitForFunction(() => /Claude Code 2\.1\.358/.test(document.querySelector('#versions').textContent), null, { timeout: 20000 });
    check('admin: Claude Code updated', (await a.locator('.check[data-id="claude"][data-state="ok"]').count()) === 1);
    // No image import any more: Reinstall builds anew; nothing offers an older system.
    check('admin: no image URL field, file picker or previous system', (await a.locator('input[type="url"], button:has-text("Choose a file"), button:has-text("previous Linux system")').count()) === 0);
    await a.emulateMedia({ colorScheme: 'dark' });
    await a.locator('#sec-setup').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-system-dark');
    await a.emulateMedia({ colorScheme: 'light' });
    await shot(a, 'admin-phone-system-light');
    // Reinstall = crash recovery: a running turn is stopped, prompts wait until it's done.
    const nd0 = dialogs.length;
    const wu = await newPage({ viewport: { width: 1100, height: 900 } });
    await wu.page.goto(`${BASE}/pair?token=mock`);
    await wu.page.waitForSelector('#prompt');
    await send(wu.page, 'long sleep during the reinstall');
    await wu.page.waitForSelector('.tool:has(.tool-name:text("Bash")) .spinner');
    await a.click('#rootfs-reinstall summary');
    await a.click('#rootfs-reinstall-btn');
    await answer(a);
    check('admin: Reinstall asks first', dialogs.length === nd0 + 1 && /Reinstall the Linux system now\?.*Claude Code stops/.test(dialogs[nd0]));
    await a.waitForFunction(() => /Installing packages \d+ % \(Unpacking/.test(document.querySelector('#sec-firstrun .job')?.textContent ?? ''), null, { timeout: 15000 });
    check('admin: the reinstall shows in the Get started card with apt\'s progress and Stop; the Reinstall section is hidden',
      await a.isVisible('#sec-firstrun .job button:has-text("Stop")') && !/null|undefined/.test(await a.textContent('#sec-firstrun .job'))
      && /^Reinstall the Linux system/.test(await a.textContent('.setup-step[data-id="rootfs"] .step-title'))
      && /Reinstalling: Installing packages/.test(await a.textContent('.check[data-id="rootfs"]')) && await a.isHidden('#rootfs-reinstall'));
    await a.locator('#sec-firstrun').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-reinstall-progress');
    await waitIdle(wu.page);
    check('web UI: the running turn was stopped when the reinstall began', /Interrupted\./.test(await turns(wu.page).last().textContent()));
    const nwu = await turns(wu.page).count();
    await send(wu.page, 'Say hi after the reinstall');
    await wu.page.waitForSelector('.queue-maintenance', { timeout: 8000 }).catch(() => {});
    check('web UI: a prompt during the reinstall waits with the reinstalling note', /reinstalling its Linux system \(about 20 minutes\)/.test(await wu.page.textContent('#queue'))
      && (await turns(wu.page).count()) === nwu);
    await shot(wu.page, 'desktop-reinstalling');
    await a.click('#sec-firstrun .job button:has-text("Stop")');
    await a.waitForFunction(() => /Stopped\. Retry carries on/.test(document.querySelector('#sec-firstrun .job').textContent), null, { timeout: 8000 });
    check('admin: a stopped reinstall offers Retry and Start over (no Discard), and Claude Code stays unoffered',
      await a.isVisible('#sec-firstrun .job button:has-text("Retry")') && await a.isVisible('#sec-firstrun .job button:has-text("Start over")')
      && (await a.locator('button:has-text("Discard")').count()) === 0 && (await a.evaluate(async () => (await fetch('/api/admin/system')).json())).maintenance === true);
    await a.click('#sec-firstrun .job button:has-text("Retry")');
    await a.waitForSelector('#sec-firstrun[hidden]', { state: 'attached', timeout: 20000 });
    check('admin: Retry resumes it to the end; the card goes, the Reinstall section is back', /2026-12-28/.test(await a.textContent('#versions'))
      && /built on this phone 2026-12-28/.test(await a.textContent('.check[data-id="rootfs"]')) && await a.isVisible('#rootfs-reinstall'));
    await wu.page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length === n + 1, nwu, { timeout: 25000 }).catch(() => {});
    await waitIdle(wu.page);
    check('web UI: the held prompt was sent by itself once the reinstall was done', /Say hi after the reinstall/.test(await turns(wu.page).last().locator('.user-text').textContent())
      && await wu.page.isHidden('#queue'));
    await wu.ctx.close();
    await a.click('#rootfs-reinstall summary');
    // Open-source licenses: the footer link, the list, a license text, back.
    await a.click('footer.foot a');
    await a.waitForSelector('#notices .notice');
    const nNotices = await a.locator('#notices .notice').count();
    await a.locator('#notices .notice summary').first().click();
    await a.waitForFunction(() => /GNU GENERAL PUBLIC LICENSE/.test(document.querySelector('#notices .license-text')?.textContent ?? ''), null, { timeout: 5000 });
    const firstNotice = await a.textContent('#notices .notice-name');
    await shot(a, 'admin-phone-notices');
    check('admin: "Open-source licenses" lists the app and what it contains, with the license texts', nNotices >= 2 && /Carapace/.test(firstNotice), `${nNotices} entries, first ${firstNotice}`);
    await a.click('.top .back');
    await a.waitForSelector('#claudemd');
    // CLAUDE.md
    await a.waitForFunction(() => document.querySelector('#claudemd').value.length > 0);
    await a.fill('#claudemd', '# Global\n\nBe brief.\n');
    check('admin: CLAUDE.md edit enables Save', await a.isEnabled('#save-claudemd'));
    await a.click('#save-claudemd');
    await a.waitForFunction(() => /Saved/.test(document.querySelector('#claudemd-msg').textContent));
    const md = await a.evaluate(async () => (await (await fetch('/api/admin/claude-md')).json()).text);
    check('admin: CLAUDE.md saved', md === '# Global\n\nBe brief.\n');
    // settings: the three the owner cares about, then Claude Code's two
    await a.waitForFunction(() => document.querySelector('#set-idleDeleteHours').value !== '');
    check('admin: Settings shows idle deletion, storage, largest upload, autocompaction, the sub-agent cache, the fixed usage share (its percentage hidden while off)',
      (await a.locator('#settings-form .field').evaluateAll((els) => els.map((e) => e.dataset.key))).join() === 'idleDeleteHours,storageCapMb,uploadMaxMb,autoCompactWindow,subagentCache1h,usageShareFixed,usageSharePercent'
      && !(await a.isChecked('#set-usageShareFixed')) && await a.isHidden('#set-usageSharePercent'));
    const facts = await a.locator('#server-facts dt').allTextContents();
    check('admin: the Server card: browsers and turns, then the 5h and weekly limits with their resets, then running for',
      facts.join() === 'Address,Browsers connected,Turns now,5h limit,Weekly limit,Running for'
      && /^[<\d.]+ %resets \d\d:\d\d$/.test(await a.textContent('#usage-five')) && /^0 %resets \w{3} \w{3} \d+, \d\d:\d\d$/.test(await a.textContent('#usage-week'))
      && (await a.locator('#usage-browsers').count()) === 0, `${facts} | ${await a.textContent('#usage-five')} | ${await a.textContent('#usage-week')}`);
    check('admin: autocompaction 400k (200k–1M, no off), no Haiku setting, the 1-hour sub-agent cache on, no "2 points" sentence',
      await a.inputValue('#set-autoCompactWindow') === '400000' && (await a.locator('#set-haikuAutoCompactWindow').count()) === 0
      && (await a.locator('#set-autoCompactWindow option').allTextContents()).join() === '200k,400k,600k,800k,1M'
      && await a.isChecked('#set-subagentCache1h') && !/2 points/.test(await a.textContent('#sec-settings')));
    check('admin: Server card without the concurrency lines while nothing waits', await a.isHidden('#load'));
    await a.locator('#sec-settings').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-settings');
    await a.fill('#set-uploadMaxMb', '0');
    check('admin: bad setting shows an error, Save disabled', await a.isVisible('#err-uploadMaxMb') && await a.isDisabled('#save-settings'));
    await a.fill('#set-uploadMaxMb', '256');
    await a.fill('#set-storageCapMb', '2048');
    await a.selectOption('#set-autoCompactWindow', '600000');
    await a.locator('#set-subagentCache1h').click();
    await a.click('#save-settings');
    await a.waitForFunction(() => /Saved/.test(document.querySelector('#settings-msg').textContent));
    const set = await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()));
    check('admin: settings saved (only changed keys); the others keep their (automatic) defaults',
      set.uploadMaxMb === 256 && set.storageCapMb === 2048 && set.idleDeleteHours === 36 && set.maxConcurrentTurns === 'auto' && set.memoryGuard === true
      && set.autoCompactWindow === 600000 && !('haikuAutoCompactWindow' in set) && set.subagentCache1h === false, JSON.stringify(set));
    await a.selectOption('#set-autoCompactWindow', '400000');
    await a.locator('#set-subagentCache1h').click();
    await a.click('#save-settings');
    await a.waitForFunction(async () => { const s = await (await fetch('/api/admin/settings')).json(); return s.autoCompactWindow === 400000 && s.subagentCache1h; });
    // The fixed usage share: the switch shows its percentage.
    await a.locator('#set-usageShareFixed').click();
    check('admin: turning the fixed share on shows its percentage (30 %)', await a.isVisible('#set-usageSharePercent') && await a.inputValue('#set-usageSharePercent') === '30');
    await a.fill('#set-usageSharePercent', '25');
    await a.locator('#sec-settings').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-settings-usage');
    await a.click('#save-settings');
    await a.waitForFunction(async () => { const s = await (await fetch('/api/admin/settings')).json(); return s.usageShareFixed && s.usageSharePercent === 25; }, null, { timeout: 5000 })
      .then(() => check('admin: the fixed share saved', true), () => check('admin: the fixed share saved', false));
    await a.locator('#set-usageShareFixed').click();
    await a.click('#save-settings');
    await a.waitForFunction(async () => !(await (await fetch('/api/admin/settings')).json()).usageShareFixed);
    // models: a list, one switch per family, efforts where it has levels, every change saved at once
    await a.waitForSelector('#models-list .mrow');
    check('admin: models list, one row per family, named by family, Fable → Opus → Sonnet → Haiku, no Save/Revert, one untitled group',
      (await a.locator('#models-list .mrow').count()) === 4
      && (await a.locator('#models-list .mrow-name').allTextContents()).join() === 'Fable,Opus,Sonnet,Haiku'
      && (await a.locator('#save-models, #revert-models, #models-list .mgroup-title').count()) === 0
      && /^Opus 5\.6; older: /.test(await a.textContent('.mrow[data-family="opus"] .mrow-detail')));
    check('admin: Models card: says changes are saved at once, no skills switch', /Changes are saved at once/.test(await a.textContent('#sec-models .lead'))
      && (await a.locator('#disable-skills').count()) === 0);
    check('admin: defaults (on, medium, max high, Sonnet default, older models allowed); efforts listed highest first, no Refresh button',
      await a.isChecked('#mfam-opus') && (await a.getAttribute('#mfam-opus', 'role')) === 'switch'
      && await a.inputValue('#mdef-opus') === 'medium' && await a.inputValue('#mmax-opus') === 'high' && await a.inputValue('#default-model') === 'sonnet'
      && (await a.locator('#mmax-opus option').allTextContents()).join() === 'max,xhigh,high,medium,low'
      && (await a.locator('#mdef-opus option').allTextContents()).join() === 'high,medium,low' && (await a.locator('#refresh-models').count()) === 0
      && await a.isChecked('#allow-older') && (await a.getAttribute('#allow-older', 'role')) === 'switch');
    check('admin: the default-model dropdown names families', (await a.locator('#default-model option').allTextContents()).join() === 'Fable,Opus,Sonnet,Haiku');
    const settle = async (act) => {
      await a.evaluate(() => { document.querySelector('#models-msg').textContent = ''; });
      await act();
      await a.waitForFunction(() => /Saved/.test(document.querySelector('#models-msg').textContent), null, { timeout: 5000 });
    };
    const adminSettings = () => a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()));
    await settle(() => a.selectOption('#mmax-opus', 'medium'));
    check('admin: default effort offers levels up to the max; the change is saved at once', (await a.locator('#mdef-opus option').allTextContents()).join() === 'medium,low'
      && (await adminSettings()).models.opus?.maxEffort === 'medium');
    await settle(() => a.click('#mfam-fable'));
    check('admin: the switch turns the family off (its efforts greyed, gone from the default dropdown), saved', (await a.locator('.mrow[data-family="fable"][data-on="false"]').count()) === 1
      && !(await a.isChecked('#mfam-fable')) && await a.isDisabled('#mmax-fable')
      && (await a.locator('#default-model option').allTextContents()).join() === 'Opus,Sonnet,Haiku'
      && await a.evaluate(() => document.activeElement?.id) === 'mfam-fable' && (await adminSettings()).models.fable?.enabled === false);
    // Quick changes one after another: each saved, none lost.
    await a.selectOption('#mmax-opus', 'xhigh');
    await a.selectOption('#default-model', 'haiku');
    await a.selectOption('#mdef-haiku', 'low');
    await a.waitForFunction(async () => { const s = await (await fetch('/api/admin/settings')).json(); return s.defaultModel === 'haiku' && s.models.haiku?.defaultEffort === 'low'; }, null, { timeout: 5000 }).catch(() => {});
    await a.waitForTimeout(300);
    await a.locator('#sec-models').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-models-light');
    const ms = await adminSettings();
    check('admin: model policy saved (families), quick changes in a row all kept', ms.defaultModel === 'haiku' && ms.models.fable.enabled === false && ms.models.opus.maxEffort === 'xhigh'
      && ms.models.haiku.defaultEffort === 'low' && !('sonnet' in ms.models) && ms.olderModels === true
      && await a.inputValue('#mmax-opus') === 'xhigh' && await a.inputValue('#mdef-haiku') === 'low' && await a.inputValue('#default-model') === 'haiku',
    JSON.stringify({ d: ms.defaultModel, m: ms.models }));
    const pub = await lan.page.evaluate(async () => (await (await fetch('/api/models')).json()));
    const cur = pub.models.filter((m) => !m.legacy);
    check('web UI list follows the policy: a family off takes every version, efforts per version', pub.defaultModel === 'haiku'
      && cur.map((m) => m.value).join() === 'opus,sonnet,haiku' && !pub.models.some((m) => m.family === 'fable')
      && pub.models.find((m) => m.value === 'opus').efforts.join() === 'low,medium,high,xhigh'
      && pub.models.find((m) => m.value === 'claude-opus-4-8').efforts.join() === 'low,medium,high,xhigh'
      && pub.models.find((m) => m.value === 'claude-opus-4-6').efforts.join() === 'low,medium,high'
      && pub.models.find((m) => m.value === 'claude-haiku-4-5-20251001').efforts.length === 0, JSON.stringify(pub.models.map((m) => [m.value, m.efforts.length])));
    // "Allow older models" off: the web UI gets only the current models (no "Older models" entry).
    await settle(() => a.click('#allow-older'));
    const pubNoOld = await lan.page.evaluate(async () => (await (await fetch('/api/models')).json()));
    check('admin: "Allow older models" off → only current models offered', (await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()).olderModels)) === false
      && !pubNoOld.models.some((m) => m.legacy) && pubNoOld.models.length === 3);
    await settle(() => a.click('#allow-older'));
    // A Pro plan: Claude Code says Fable "Requires usage credits": not offered, named under the table.
    // (No Refresh button: the list refreshes at startup, after sign-in and when Claude Code changes; the API route stays.)
    const refreshModels = async () => { await a.evaluate(async () => fetch('/api/admin/models/refresh', { method: 'POST' })); await a.reload(); await a.waitForSelector('#models-list .mrow'); };
    await a.evaluate(async () => fetch('/mock/plan?pro=1', { method: 'POST' }));
    await refreshModels();
    await a.waitForFunction(() => !document.querySelector('#models-unavailable').hidden);
    check('admin: a family the plan doesn\'t include isn\'t offered (Pro: Fable)', (await a.locator('#models-list .mrow-name').allTextContents()).join() === 'Opus,Sonnet,Haiku'
      && /Not in your plan, so not offered: Fable \(needs usage credits\)/.test(await a.textContent('#models-unavailable'))
      && !(await lan.page.evaluate(async () => (await (await fetch('/api/models')).json()).models.some((m) => m.family === 'fable'))));
    await a.evaluate(async () => fetch('/mock/plan?pro=0', { method: 'POST' }));
    await refreshModels();
    await a.waitForFunction(() => /Claude Code 2\.1\.358 reports/.test(document.querySelector("#models-source").textContent));
    check('admin: the list asked again (API)', true);
    await a.emulateMedia({ colorScheme: 'dark' });
    await a.locator('#sec-models').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-models-dark');
    await a.emulateMedia({ colorScheme: 'light' });
    // A session on a model the owner then turns off: prompts refused, the page offers a new session.
    const old = await lan.page.evaluate(async () => (await (await fetch('/api/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ model: 'sonnet', title: 'On Sonnet' }) })).json()));
    await settle(() => a.click('#mfam-sonnet'));
    const off = await lan.page.evaluate(async (id) => {
      const r = await fetch(`/api/sessions/${id}/prompt`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: 'hi' }) });
      const r2 = await fetch('/api/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ model: 'sonnet' }) });
      return [r.status, (await r.json()).code, r2.status, (await r2.json()).code];
    }, old.id);
    check('disabled model: prompts refused, new sessions refused', JSON.stringify(off) === '[409,"model_disabled",400,"model_not_allowed"]', JSON.stringify(off));
    await lan.page.goto(`${BASE}/`);
    await lan.page.click('.conv-open:has-text("On Sonnet")').catch(async () => { await lan.page.click('#menu-btn'); await lan.page.click('.conv-open:has-text("On Sonnet")'); });
    await lan.page.waitForSelector('#expired:not([hidden])', { timeout: 5000 }).catch(() => {});
    check('web UI: model turned off → banner offers a new session, chip struck out',
      /turned off/.test(await lan.page.textContent('#expired-text')) && /Continue in a new session/.test(await lan.page.textContent('#resume-btn'))
      && (await lan.page.locator('#conv-model.off').count()) === 1);
    await lan.page.evaluate(() => localStorage.clear()); // (no socket left open on it for the unpairing below)
    await lan.page.goto(`${BASE}/`);
    // stats
    check('admin: stat tiles', (await a.locator('#tiles .tile').count()) === 6);
    check('admin: connection timeline has rows and bars', (await a.locator('#chart-conns .row-label').count()) >= 2 && (await a.locator('#chart-conns .span .bar').count()) >= 2);
    check('admin: cost and turn columns', (await a.locator('#chart-cost .col .bar').count()) >= 1 && (await a.locator('#chart-turns .col .bar').count()) >= 1);
    await a.locator('#chart-cost .col .bar').first().hover();
    check('admin: column tooltip', await a.isVisible('#chart-cost .tip') && /\$/.test(await a.textContent('#chart-cost .tip')));
    await a.click('#range button:text("30 days")');
    await a.waitForFunction(() => document.querySelector('#range [aria-checked="true"]').textContent === '30 days');
    await a.waitForTimeout(300);
    check('admin: 30-day range lists more sessions', (await a.locator('#table-sessions tbody tr').count()) > 5);
    check('admin: session table shows model and effort', /Opus · high|Sonnet · medium|Haiku · low/.test(await a.textContent('#table-sessions')));
    // The plan's usage over time: both lines, a legend, a crosshair tooltip with both values; a table of the readings.
    check('admin: plan usage: the 5-hour and weekly lines with a legend', (await a.locator('#chart-usage path.line.s1').count()) === 1
      && (await a.locator('#chart-usage path.line.s2').count()) === 1 && /5-hour window.*Weekly window/.test(await a.textContent('#chart-usage .legend')));
    const box = await a.locator('#chart-usage .hit-area').boundingBox();
    await a.locator('#chart-usage .hit-area').hover({ position: { x: box.width * 0.97, y: 20 } });
    check('admin: plan usage: the crosshair tooltip shows both values', await a.isVisible('#chart-usage .tip')
      && /\d+ % 5-hour window.*\d+ % weekly/.test(await a.textContent('#chart-usage .tip')), await a.textContent('#chart-usage .tip').catch(() => ''));
    check('admin: plan usage: the readings as a table', (await a.locator('#table-usage tbody tr').count()) > 10);
    // Usage by model: a donut with a legend naming each model with its cost and share.
    const legend = await a.locator('#chart-models .legend-list li').allTextContents();
    check('admin: usage by model: slices and a legend with values (family and version)', (await a.locator('#chart-models .slice').count()) >= 3
      && legend.some((t) => /^Opus 5\.6\$[\d.]+ · \d+ %$/.test(t)) && legend.some((t) => /^Haiku 5\.5/.test(t)), legend.join(' | '));
    await a.locator('#chart-models g.col').first().hover();
    check('admin: usage by model: a slice\'s tooltip', await a.isVisible('#chart-models .tip') && /\$/.test(await a.textContent('#chart-models .tip')));
    await a.locator('#chart-usage').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-stats');
    // Sessions table: the Session column is the browser's address; no "deleted" badge, no client id column.
    check('admin: sessions table: Session is the IP, no "deleted" badge',
      (await a.locator('#table-sessions thead th').allTextContents()).join() === 'Session,Model,Turns,Cost,Tokens in,Tokens out,Last turn'
      && (await a.locator('#table-sessions tbody tr td:first-child').allTextContents()).every((t) => /^(\d{1,3}\.){3}\d{1,3}( running)?$|^–$/.test(t.trim()))
      && !/deleted/.test(await a.textContent('#table-sessions')),
      (await a.locator('#table-sessions tbody tr td:first-child').allTextContents()).slice(0, 4).join(' | '));
    // Landscape: the cards tile, each column packed top to bottom, in DOM (= focus) order.
    {
      const { ctx: lctx, page: l } = await newPage({ viewport: { width: 1280, height: 800 } });
      await l.goto(`${BASE}/mock/admin`);
      await l.waitForSelector('#models-list .mrow', { timeout: 8000 });
      await l.waitForSelector('#table-sessions tbody tr', { timeout: 8000 });
      await l.waitForTimeout(400);
      const tiles = await l.evaluate(() => {
        const cards = [...document.querySelectorAll('#main > .card:not([hidden])')];
        const rs = cards.map((c) => ({ id: c.id, wide: c.classList.contains('wide'), ...c.getBoundingClientRect().toJSON() }));
        const cols = {};
        for (const r of rs.filter((x) => !x.wide)) (cols[Math.round(r.left)] ??= []).push(r);
        const gaps = Object.values(cols).flatMap((c) => c.sort((a, b) => a.top - b.top).slice(1).map((r, i) => Math.round(r.top - c[i].bottom)));
        const tops = Object.values(cols).map((c) => Math.round(c[0].top));
        return { tiled: document.querySelector('#main').classList.contains('tiled'), columns: Object.keys(cols).length, gaps, tops,
          inOrder: rs.every((r, i) => i === 0 || r.top >= rs[i - 1].top - 0.5) };
      });
      check('admin landscape: the cards tile in two columns, each packed (gaps ~1rem), in DOM order', tiles.tiled && tiles.columns === 2
        && tiles.gaps.every((g) => g >= 12 && g <= 26) && Math.abs(tiles.tops[0] - tiles.tops[1]) < 2 && tiles.inOrder, JSON.stringify(tiles));
      await shot(l, 'admin-landscape');
      await l.locator('#sec-stats').scrollIntoViewIfNeeded();
      await shot(l, 'admin-landscape-stats');
      await l.setViewportSize({ width: 800, height: 1200 });
      await l.waitForTimeout(200);
      check('admin portrait: one column again', await l.evaluate(() => !document.querySelector('#main').classList.contains('tiled')
        && new Set([...document.querySelectorAll('#main > .card:not([hidden])')].map((c) => Math.round(c.getBoundingClientRect().left))).size === 1));
      await lctx.close();
    }
    // a revoked sign-in: the web UI says what to do, the admin page shows it, sign-in clears it
    const rv = await newPage({ viewport: { width: 1100, height: 900 } });
    await rv.page.goto(`${BASE}/pair?token=mock`);
    await rv.page.waitForSelector('#prompt');
    await send(rv.page, 'revoked token test');
    await rv.page.waitForSelector('.error-msg', { timeout: 15000 });
    await waitIdle(rv.page);
    const errs = await rv.page.locator('.error-msg').allTextContents();
    check('web UI: a revoked sign-in is one clear error with the raw text under Details',
      errs.length === 1 && new RegExp(`sign-in was revoked or has expired; sign in again in the ${APP} app`).test(errs[0]) && /OAuth token revoked/.test(errs[0]), JSON.stringify(errs));
    await shot(rv.page, 'desktop-revoked');
    await rv.ctx.close();
    await a.waitForSelector('#account-state[data-state="rejected"]', { timeout: 6000 }).catch(() => {});
    check('admin: a revoked sign-in shows as rejected, with Sign in again',
      /revoked or has expired — sign in again/.test(await a.textContent('#account-state')) && (await a.textContent('#sign-in')) === 'Sign in again'
      && await a.getAttribute('#checklist [data-id="signin"]', 'data-state') === 'todo');
    await a.locator('#sec-account').scrollIntoViewIfNeeded();
    await shot(a, 'admin-phone-revoked');
    // sign in: a wrong code, then the right one
    await a.click('#sign-in');
    await a.waitForSelector('#login-link:not([hidden])');
    check('admin: sign-in shows the link and enables the code field', /claude\.ai\/oauth\/authorize/.test(await a.textContent('#login-url')) && await a.isEnabled('#code'));
    await shot(a, 'admin-phone-signin');
    await a.fill('#code', 'wrong-code');
    await a.click('#submit-code');
    await a.waitForSelector('#login-status[data-kind="error"]', { timeout: 5000 });
    check('admin: a wrong code fails with the message', /Invalid code/.test(await a.textContent('#login-status')));
    await a.click('#cancel-login');
    await a.waitForSelector('#login-flow', { state: 'hidden' });
    await a.click('#sign-in');
    await a.waitForSelector('#login-link:not([hidden])');
    await a.fill('#code', 'mock-code');
    await a.click('#submit-code');
    await a.waitForSelector('#account-state[data-state="in"]');
    await a.waitForFunction(() => /Signed in\. Sessions/.test(document.querySelector('#account-note').textContent), null, { timeout: 5000 });
    check('admin: the right code signs in', true);
    // cancel mid-flow
    await a.click('#sign-in');
    await a.waitForSelector('#login-link:not([hidden])');
    await a.click('#cancel-login');
    await a.waitForSelector('#login-flow', { state: 'hidden' });
    const ls = await a.evaluate(async () => (await (await fetch('/api/admin/login')).json()).state);
    check('admin: cancel ends the attempt', ls === 'idle', ls);
    // sign out (confirm)
    const nd = dialogs.length;
    await a.click('#sign-out');
    await answer(a);
    await a.waitForSelector('#account-state[data-state="out"]');
    check('admin: sign out asks first, mentions revoking', dialogs.length === nd + 1 && /claude\.ai\/settings\/claude-code/.test(dialogs[nd]));
    // unpair all devices: the paired browser falls back to the pairing screen
    await lan.page.goto(`${BASE}/`);
    await lan.page.waitForSelector('#composer, #prompt');
    await a.click('#sec-pair .danger-zone summary');
    await a.click('#unpair');
    await answer(a);
    await a.waitForFunction(() => !/token=mock$/.test(document.querySelector('#pair-url').textContent));
    check('admin: unpair makes a new link', /token=[0-9a-f]{48}$/.test(await a.textContent('#pair-url')));
    await lan.page.reload();
    await lan.page.waitForSelector('#pair:not([hidden])', { timeout: 5000 }).then(() => check('unpaired browser shows the pairing screen', true), () => check('unpaired browser shows the pairing screen', false));
    await lan.ctx.close();
    await actx.close();
  }

  // ---- first run: no Linux system, no Claude Code, not signed in (a second mock) ----
  // OpenCarapace: the same with two steps, the Linux system and OpenCode (no sign-in).
  {
    const port2 = await freePort();
    const mock2 = await startMock(port2, '--first-run');
    try {
      const B2 = `http://127.0.0.1:${port2}`;
      const { ctx: fctx, page: f } = await newPage({ viewport: { width: 412, height: 915 } });
      await f.goto(`${B2}/mock/admin`);
      await f.waitForSelector('#server-pill[data-state="stopped"]', { timeout: 8000 });
      check('first run: the app opens with the server stopped, nothing built yet', await f.isHidden('#sec-firstrun'));
      // Starting the server starts the build by itself (a first install is a Reinstall with nothing to delete).
      await f.evaluate(async () => fetch('/mock/server?running=1', { method: 'POST' }));
      await f.waitForSelector('#sec-firstrun:not([hidden])', { timeout: 10000 });
      const states = await f.$$eval('.setup-step', (els) => els.map((e) => `${e.dataset.id}:${e.dataset.state}`).join());
      check(`first run: the setup card, ${OC ? 'two' : 'three'} steps`, states === (OC ? 'rootfs:todo,claude:blocked' : 'rootfs:todo,claude:blocked,signin:blocked'), states);
      check('first run: checklist says what is missing', (await f.locator('.check[data-id="rootfs"][data-state="todo"]').count()) === 1);
      check('first run: no file picker outside the app', (await f.locator('#sec-firstrun button:has-text("Choose a file")').count()) === 0);
      await shot(f, 'admin-phone-setup-light');
      await f.emulateMedia({ colorScheme: 'dark' });
      await shot(f, 'admin-phone-setup-dark');
      await f.emulateMedia({ colorScheme: 'light' });
      check('first run: the install says how long, how much, and to stay on Wi-Fi', /about 20 minutes .*6 GB free.*Wi-Fi and charging/.test(await f.textContent('.setup-step[data-id="rootfs"]')));
      await f.waitForFunction(() => /Downloading packages \d+ %/.test(document.querySelector('#sec-firstrun .job').textContent), null, { timeout: 8000 });
      await shot(f, 'admin-phone-setup-progress');
      check('first run: the checklist follows the install', /^Installing: /.test(await f.textContent('.check[data-id="rootfs"] .check-why')));
      await f.waitForFunction(() => /Failed: downloading the packages failed/.test(document.querySelector('#sec-firstrun .job').textContent), null, { timeout: 15000 });
      check('first run: started by itself (no Install button); a lost network fails with apt\'s words, Retry and Start over', /Temporary failure resolving/.test(await f.textContent('#sec-firstrun .job'))
        && await f.isVisible('#sec-firstrun .job button:has-text("Retry")') && await f.isVisible('#sec-firstrun .job button:has-text("Start over")')
        && (await f.locator('#sec-firstrun button:visible:has-text("Install"), #sec-firstrun .job button:has-text("Discard")').count()) === 0);
      await shot(f, 'admin-phone-setup-failed');
      await f.click('#sec-firstrun .job button:has-text("Retry")');
      await f.waitForFunction(() => /Installing packages/.test(document.querySelector('#sec-firstrun .job').textContent), null, { timeout: 15000 });
      check('first run: Retry resumes (no seed again)', !/Unpacking the seed/.test(await f.textContent('#sec-firstrun .job')));
      await f.waitForSelector('.setup-step[data-id="rootfs"][data-state="done"]', { timeout: 15000 });
      check('first run: step 1 done; Claude Code downloads by itself (no button)', /Debian trixie/.test(await f.textContent('.setup-step[data-id="rootfs"]'))
        && (await f.locator('.setup-step[data-id="claude"] button:visible:has-text("Try now"), .setup-step[data-id="claude"] button:has-text("Download")').count()) === 0);
      if (OC) {
        // Done once OpenCode is in: the card goes (its last step never shows as done).
        await f.waitForSelector('#sec-firstrun[hidden]', { state: 'attached', timeout: 25000 }).catch(() => {});
        check('oc first run: OpenCode installed → the setup card goes away (no sign-in)', await f.isHidden('#sec-firstrun')
          && !/Claude|Anthropic/.test(await f.textContent('#sec-setup')), await f.textContent('#sec-setup'));
      } else {
        await f.waitForSelector('.setup-step[data-id="claude"][data-state="done"]', { timeout: 20000 });
        check('first run: Claude Code downloaded, sign-in next', (await f.locator('.setup-step[data-id="signin"][data-state="todo"]').count()) === 1
          && /2\.1\.358/.test(await f.textContent('.setup-step[data-id="claude"]')));
        await shot(f, 'admin-phone-setup-signin');
        await f.click('.setup-step[data-id="signin"] button');
        await f.waitForFunction(() => /claude\.ai\/oauth\/authorize/.test(document.querySelector('#login-url').textContent));
        await f.fill('#code', 'mock-code');
        await f.click('#submit-code');
        await f.waitForSelector('#sec-firstrun[hidden]', { state: 'attached', timeout: 10000 });
        check('first run: signed in → the setup card goes away', await f.isHidden('#sec-firstrun'));
      }
      await fctx.close();
    } finally {
      mock2.kill();
    }
  }

  check('no page errors', pageErrors.length === 0, pageErrors.join(' | '));
  check('no native dialogs (in-page ones only)', nativeDialogs.length === 0 && !dialogs.some((d) => /not a labelled modal/.test(d)), nativeDialogs.join(' | '));
} catch (e) {
  failures++;
  console.log('FAIL  exception:', e.message);
} finally {
  closingOnPurpose();
  await browser.close().catch(() => {});
  killMocks();
}
console.log(`\n${passes} passed, ${failures} failed`);
process.exit(failures || !passes ? 1 : 0);
