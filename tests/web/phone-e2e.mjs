// The web UI against the real app on the phone, in headless Chromium: real Claude turns (tiny
// prompts, about $0.2–0.4 a run). Run by tests/web/phone-e2e.sh, which forwards the port and
// reads the API token into CARAPACE_TOKEN (never printed).
//
//   PW_DIR=… PLAYWRIGHT_BROWSERS_PATH=… CARAPACE_URL=https://127.0.0.1:8642 CARAPACE_TOKEN=… \
//     node tests/web/phone-e2e.mjs [--shots <dir>]

import { execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { loadPlaywright, launch } from './pw.mjs';

const pw = await loadPlaywright();
const BASE = process.env.CARAPACE_URL ?? 'https://127.0.0.1:8642';
const TOKEN = process.env.CARAPACE_TOKEN;
// The admin token (optional; never printed): the limit check sets a 1 % fixed share for a moment.
const ADMIN = process.env.CARAPACE_ADMIN_TOKEN;
if (!TOKEN) { console.error('CARAPACE_TOKEN?'); process.exit(2); }
const shotsArg = process.argv.indexOf('--shots');
const SHOTS = shotsArg > 0 ? process.argv[shotsArg + 1] : null;
if (SHOTS) mkdirSync(SHOTS, { recursive: true });
const tmp = mkdtempSync(join(process.env.TMPDIR ?? tmpdir(), 'carapace-phone-e2e-'));
const redact = (s) => String(s).replaceAll(TOKEN, '[token]').replaceAll(ADMIN || '\u0000', '[admin]').replace(/sk-ant-[A-Za-z0-9_-]*/g, '[redacted]');

let passes = 0;
let failures = 0;
function check(name, ok, detail = '') {
  if (ok) passes++; else failures++;
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${redact(detail).slice(0, 300)})` : ''}`);
}
const TURN = 120000;

const browser = await launch(pw, 'chromium');
// HTTPS: the phone's self-signed certificate, accepted as a browser's exception would.
const ctx = await browser.newContext({ viewport: { width: 1400, height: 900 }, acceptDownloads: true, ignoreHTTPSErrors: true });
const page = await ctx.newPage();
const errors = [];
page.on('pageerror', (e) => errors.push(e.message));
page.on('dialog', (d) => d.accept());
const shot = (name, p = page) => (SHOTS ? p.screenshot({ path: join(SHOTS, `${name}.png`) }) : null);
const turns = (p = page) => p.locator('#turns > .turn');
const lastTurn = (p = page) => turns(p).last();
const waitIdle = (p = page, timeout = TURN) => p.waitForFunction(() => {
  const d = globalThis.carapaceDebug?.();
  return d && d.queue.turn === 'idle' && d.queue.inflight == null && d.live?.status === 'idle' && !document.querySelector('.user-msg.pending');
}, null, { timeout, polling: 250 });
/** Sends [text] and waits for its turn to show (uploads first, if any). */
/** Back to the tree if a file is open (the viewer takes the pane's place on every screen). */
async function toTree(p) { if (await p.isVisible('.viewer-back')) await p.click('.viewer-back'); }
async function openRow(p, name) { await toTree(p); await p.click(`.row-name:text("${name}")`); }

async function send(text, p = page) {
  const n = await turns(p).count();
  await p.fill('#prompt', text);
  await p.keyboard.press('Enter');
  await p.waitForFunction((k) => document.querySelectorAll('#turns > .turn').length > k, n, { timeout: 60000 });
}
/** Types [text] while a turn runs: it goes into the queue. */
async function enqueue(text, p = page) {
  const n = await p.locator('.queued').count();
  await p.fill('#prompt', text);
  await p.keyboard.press('Enter');
  await p.waitForFunction((k) => document.querySelectorAll('.queued').length > k, n);
}
const spend = () => page.evaluate(() => {
  let sum = 0;
  for (const t of globalThis.carapaceDebug().conv.turns) sum += t.stats?.costUsd ?? 0;
  return sum;
});
let total = 0;
const sessionsMade = new Set();

try {
  await page.goto(`${BASE}/pair?token=${encodeURIComponent(TOKEN)}`);
  await page.waitForSelector('#pair', { state: 'hidden' });
  await page.waitForFunction(() => globalThis.carapaceDebug);
  check('paired through /pair', true);
  if (BASE.startsWith('https:')) {
    const sec = await page.evaluate(() => ({ proto: location.protocol, secure: window.isSecureContext }));
    const ck = (await ctx.cookies()).find((c) => c.name === `${process.env.CARAPACE_COOKIE ?? 'carapace'}_token`);
    check('over HTTPS: a secure context, the pairing cookie Secure', sec.proto === 'https:' && sec.secure && ck?.secure === true, JSON.stringify(sec));
  }

  // 1. A turn with tool calls; the tree and the .py viewer.
  await send('Create hello.py that prints "hi from carapace" and run it with Bash. Reply with one short sentence.');
  await page.waitForSelector('#statusline .spinner', { timeout: 15000 });
  await shot('real-desktop-running');
  await waitIdle();
  sessionsMade.add(await page.evaluate(() => globalThis.carapaceDebug().conv.sessionId));
  check('real turn: tool cards', (await lastTurn().locator('details.tool').count()) >= 1, await lastTurn().textContent());
  check('real turn: assistant text and footer', (await lastTurn().locator('.md').count()) >= 1 && /\$0\.\d+/.test(await lastTurn().locator('.turn-foot').textContent()));
  // The plan's usage from the turn, this browser's share, the context's size.
  await page.waitForFunction(() => /resets in/.test(document.querySelector('#usage-meter')?.textContent ?? ''), null, { timeout: 10000 }).catch(() => {});
  check('usage: one figure in the top bar, this browser\'s allowance used and when it resets', /^(\d+|<1) % · resets in \d+h \d\dm$/.test(await page.textContent('#usage-meter')),
    await page.textContent('#usage-meter'));
  check('the header is just "Carapace"', (await page.textContent('.topbar h1')).trim() === 'Carapace');
  await shot('real-desktop-usage');
  // At the limit: a 1 % fixed share leaves nothing after the 2 points kept back, so the
  // next prompt is held (free) with when the usage resets; removed, then the share is put back.
  if (ADMIN) {
    const putSettings = (body) => page.evaluate(async ([b, a]) => (await fetch('/api/admin/settings', { method: 'PUT',
      headers: { 'Content-Type': 'application/json', 'X-Carapace-Admin': a }, body: JSON.stringify(b) })).status, [body, ADMIN]);
    const n0 = await turns().count();
    check('limit: a 1 % fixed share set', await putSettings({ usageShareFixed: true, usageSharePercent: 1 }) === 200);
    await page.fill('#prompt', 'Reply with just: held');
    await page.keyboard.press('Enter');
    await page.waitForSelector('.queue-usage', { timeout: 15000 }).catch(() => {});
    const note = await page.textContent('#queue').catch(() => '');
    check('limit: the prompt is held, saying when the usage resets', /This device has used up its usage\. It resets in (\d+h \d\dm|\d+m|under a minute) \(at [^)]+\); your message will be sent then\./.test(note)
      && (await turns().count()) === n0 && /^100 % · resets in/.test(await page.textContent('#usage-meter')), `${note} | ${await page.textContent('#usage-meter')}`);
    await shot('real-usage-held');
    await page.locator('.queued .queued-actions button:text("Remove")').click();
    check('limit: share back to adaptive', await putSettings({ usageShareFixed: false, usageSharePercent: 30 }) === 200);
  }
  check('usage: the context size', /^[\d.]+k \/ [\d.]+[kM]$/.test(await page.textContent('#conv-ctx')), await page.textContent('#conv-ctx'));
  await page.waitForSelector('.row-name:text("hello.py")', { timeout: 10000 });
  check('file tree shows hello.py', true);
  await openRow(page, 'hello.py');
  await page.waitForSelector('.viewer .code .src');
  check('viewer: .py highlighted', /hi from carapace/.test(await page.textContent('.viewer .src')) && (await page.locator('.viewer .src .hljs-built_in, .viewer .src .hljs-string').count()) > 0);
  await shot('real-desktop-turn');

  // 2. An upload that Claude reads.
  await page.setInputFiles('#file-input', [{ name: 'word.txt', mimeType: 'text/plain', buffer: Buffer.from('The secret word is: pelican\n') }]);
  await send('What is the secret word in the attached file? Reply with just the word.');
  await waitIdle();
  check('upload: chip in the prompt', (await lastTurn().locator('.user-msg .chip').count()) === 1);
  const said = (await lastTurn().locator('.md').allTextContents()).join(' ');
  check('upload: Claude read it', /pelican/i.test(said), said);
  await toTree(page);
  await page.waitForSelector('.row-name:text("uploads")', { timeout: 10000 });

  // 3. Queue two, "interrupt and send now" on the second; the first follows by itself.
  await send('Run the shell command `sleep 30` with Bash, then reply: done');
  await page.waitForSelector('.turn:last-child details.tool .spinner', { timeout: 60000 });
  await enqueue('Reply with just: alpha');
  await enqueue('Reply with just: beta');
  await page.waitForSelector('.queued >> nth=1');
  await shot('real-desktop-queue');
  const n0 = await turns().count();
  await page.locator('.queued').nth(1).locator('button.send-now').click();
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length >= n + 2, n0, { timeout: TURN });
  check('interrupted turn says so', /Interrupted\./.test(await turns().nth(n0 - 1).textContent()), await turns().nth(n0 - 1).textContent());
  check('"interrupt and send now" sent beta next', /beta/.test(await turns().nth(n0).locator('.user-msg').textContent()));
  check('then alpha went by itself', /alpha/.test(await turns().nth(n0 + 1).locator('.user-msg').textContent()));
  await waitIdle();
  check('beta answered', /beta/i.test(await turns().nth(n0).locator('.assistant').textContent()));
  check('alpha answered', /alpha/i.test(await turns().nth(n0 + 1).locator('.assistant').textContent()));

  // 4. Stop.
  await send('Run the shell command `sleep 30` with Bash, then reply: done');
  await page.waitForSelector('.turn:last-child details.tool .spinner', { timeout: 60000 });
  await page.click('#stop-btn');
  await waitIdle();
  check('Stop interrupts the turn', /Interrupted\./.test(await lastTurn().textContent()));

  // 5. Markdown and PNG files; the viewers.
  await send('With python3 (standard library only), write report.md (a heading and a two-row Markdown table) and dot.png (a valid 8x8 solid red PNG built with zlib and struct). Reply with just: ok');
  await waitIdle();
  await toTree(page);
  await page.waitForSelector('.row-name:text("report.md")', { timeout: 15000 });
  await openRow(page, 'report.md');
  await page.waitForSelector('.viewer-body .md');
  check('viewer: Markdown rendered', (await page.locator('.viewer-body .md table').count()) === 1 && (await page.locator('.viewer-body .md h1, .viewer-body .md h2').count()) >= 1);
  await shot('real-desktop-markdown');
  await openRow(page, 'dot.png');
  await page.waitForSelector('.viewer img.preview');
  check('viewer: PNG', await page.locator('.viewer img.preview').evaluate(async (i) => { await i.decode().catch(() => {}); return i.naturalWidth === 8; }));

  // 6. Zip of a selection.
  await toTree(page);
  await page.locator('.row:has(.row-name:text("hello.py")) input[type=checkbox]').check();
  await page.locator('.row:has(.row-name:text("report.md")) input[type=checkbox]').check();
  const [dl] = await Promise.all([page.waitForEvent('download'), page.click('#files-zip')]);
  const zp = join(tmp, 'sel.zip');
  await dl.saveAs(zp);
  const names = execFileSync('python3', ['-I', '-c', 'import sys,zipfile; print(",".join(sorted(zipfile.ZipFile(sys.argv[1]).namelist())))', zp]).toString().trim();
  check('zip download of the selection', names === 'hello.py,report.md', names);

  // 7. Reload: no duplicates.
  const count = await turns().count();
  total += await spend();
  await page.reload();
  await page.waitForFunction((n) => document.querySelectorAll('#turns > .turn').length >= n, count);
  await page.waitForTimeout(1500);
  check('reload: same turns, no duplicates', (await turns().count()) === count, `${await turns().count()} vs ${count}`);

  // 8. Expiry (session deleted through the API) and resume.
  const sid = await page.evaluate(() => globalThis.carapaceDebug().conv.sessionId);
  await page.evaluate(async (id) => fetch(`/api/sessions/${id}`, { method: 'DELETE' }), sid);
  await page.waitForSelector('#expired:not([hidden])', { timeout: 10000 });
  check('deleted session: expired banner', true);
  await shot('real-desktop-expired');
  const before = await spend();
  await page.click('#resume-btn');
  await send('What was the name of the first file you created in this conversation? Reply with just the file name.');
  await page.waitForSelector('.session-divider', { timeout: 30000 });
  await waitIdle();
  const newSid = await page.evaluate(() => globalThis.carapaceDebug().conv.sessionId);
  sessionsMade.add(newSid);
  check('resumed in a new session', newSid && newSid !== sid);
  const answer = await lastTurn().locator('.assistant').textContent();
  check('resumed session knows the earlier conversation', /hello\.py/.test(answer), answer);
  await shot('real-desktop-resumed');
  total += (await spend()) - before;

  // 9. A background sub-agent, in a new conversation on Haiku at low effort: its
  // card works in the background after the turn, a prompt meanwhile is answered as usual, its
  // report comes as a turn of its own (the report block, Claude's answer), the card nests the
  // sub-agent's Bash call and shows its report.
  await page.click('#new-btn');
  await page.waitForSelector('#pickers:not([hidden])');
  await page.click('#model-btn');
  await page.click('#model-menu > .mm-item[data-value="haiku"]');
  await page.selectOption('#effort-select', 'low');
  await send('Use the Agent tool once with run_in_background set to true (subagent_type general-purpose) and the prompt '
    + "'Run `sleep 25; echo bg-done` with the Bash tool and reply with just its output.' Do not wait for it: reply right away with just: started");
  await waitIdle();
  sessionsMade.add(await page.evaluate(() => globalThis.carapaceDebug().conv.sessionId));
  await page.waitForSelector('#statusline:has-text("working in the background")', { timeout: 15000 }).catch(() => {});
  check('sub-agent: the status line says it works in the background, with Stop', /sub-agent is working in the background/.test(await page.textContent('#statusline'))
    && (await page.locator('#statusline .bg-stop').count()) === 1, await page.textContent('#statusline'));
  check('sub-agent: its card in the background (no "Async agent launched" result)', (await lastTurn().locator('details.agent .bg-label').count()) === 1
    && !/Async agent launched/.test(await lastTurn().textContent()));
  await shot('real-subagent-background');
  await send('Reply with just the word: meanwhile');
  await waitIdle();
  check('sub-agent: a prompt meanwhile is answered as usual', /meanwhile/i.test(await lastTurn().locator('.assistant').textContent())
    && await page.evaluate(() => globalThis.carapaceDebug().live.background.length) === 1);
  await page.waitForFunction(() => {
    const d = globalThis.carapaceDebug();
    return d.live.status === 'idle' && !d.live.background.length && d.conv.turns.some((t) => t.unprompted && t.done && t.items.some((i) => i.k === 'report'));
  }, null, { timeout: TURN, polling: 500 });
  const rt = page.locator('#turns > .turn:has(details.report)').last();
  check('sub-agent: its report is a turn of its own: the report block, then Claude\'s answer, no prompt',
    (await rt.locator('details.report').count()) === 1 && /bg-done/.test(await rt.locator('details.report summary').textContent())
    && (await rt.locator('.user-msg').count()) === 0 && (await rt.locator('.md').count()) >= 1, await rt.textContent());
  const card = page.locator('#turns > .turn details.agent').last();
  await card.locator('> summary').click();
  await card.locator('.tool-body').first().waitFor(); // (filled when it opens)
  const cardText = await card.textContent();
  check('sub-agent: the card is done, nests its Bash call, shows its report', (await card.locator('> summary .tool-state.ok').count()) === 1
    && (await card.locator('.agent-sub details.tool .tool-name:text("Bash")').count()) === 1 && /Report\s*bg-done/.test(cardText), cardText.slice(0, 300));
  await shot('real-subagent-report');
  total += await spend();

  // Phone width, the same conversation.
  const phone = await browser.newContext({ viewport: { width: 412, height: 915 }, isMobile: true, hasTouch: true, ignoreHTTPSErrors: true, storageState: await ctx.storageState() });
  const p = await phone.newPage();
  await p.goto(BASE + '/');
  await p.waitForSelector('#turns > .turn');
  await shot('real-phone-chat', p);
  await p.click('#tab-files');
  await p.waitForSelector('#tree .row', { timeout: 10000 }).catch(() => {});
  await shot('real-phone-files', p);
  // Narrow phones: once the conversation has started, the badge takes the name's place.
  await p.click('#tab-chat');
  for (const width of [360, 390]) {
    await p.setViewportSize({ width, height: 800 });
    await p.waitForTimeout(300);
    const name = await p.evaluate(() => document.querySelector('.topbar .brand span').getBoundingClientRect().width);
    check(`phone ${width} px: a started conversation shows the badge, not the name`, name <= 1 && await p.isVisible('#conv-model'), String(name));
    await shot(`real-phone-${width}-topbar-after`, p);
  }
  await p.click('#menu-btn');
  await p.waitForTimeout(300);
  await p.click('#new-btn');
  await p.waitForTimeout(400);
  const nameNew = await p.evaluate(() => document.querySelector('.topbar .brand span').getBoundingClientRect().width);
  check('phone 390 px: a new conversation shows the name', nameNew > 1 && await p.isHidden('#conv-model'), String(nameNew));
  await shot('real-phone-390-topbar-before', p);
  await phone.close();

  check('no page errors', errors.length === 0, errors.join(' | '));
} catch (e) {
  failures++;
  console.log('FAIL  exception:', redact(e.message));
  await shot('real-failure').catch(() => {});
} finally {
  for (const id of sessionsMade) {
    if (id) await page.evaluate(async (sid) => fetch(`/api/sessions/${sid}`, { method: 'DELETE' }), id).catch(() => {});
  }
  await browser.close();
}
console.log(`\n${passes} passed, ${failures} failed; Claude spend $${total.toFixed(4)}`);
process.exit(failures ? 1 : 0);
