// OpenCarapace's own browser checks (split out of e2e.mjs):
// its admin page on a mock with its model pool and a fake OpenRouter (mock_server.py --oc-models,
// mock_opencarapace.py), and its chat's own turns. e2e.mjs calls ocAdmin when FLAVOR=opencarapace.

import { join } from 'node:path';

/**
 * OpenCarapace's admin page and chat on a mock with its models and accounts:
 * e2e.mjs runs this with FLAVOR=opencarapace, giving it its browser and helpers ([t]).
 */
export async function ocAdmin(t) {
  const { browser, startMock, freePort, check, SHOTS, turns, waitIdle, answer } = t;
  const port3 = await freePort();
  const mock3 = await startMock(port3, '--oc-models');
  const B = `http://127.0.0.1:${port3}`;
  const ctx = await browser.newContext({ viewport: { width: 1200, height: 900 } });
  try {
    const a = await ctx.newPage();
    await a.goto(`${B}/mock/admin`);
    await a.waitForSelector('.mgroup[data-source="OpenRouter"][data-off=true]');
    await a.waitForFunction(() => /Big Pickle/.test(document.querySelector('#models-list').textContent));
    const acc = () => a.textContent('#sec-account');
    const orGroup = '.mgroup[data-source="OpenRouter"]';
    check('oc admin: Account card, no Claude sign-in', await a.isHidden('#login-idle')
      && (await a.textContent('#h-account')) === 'Account' && /Not signed in to OpenRouter/.test(await acc()));
    // The Models list in two groups, OpenCode's then OpenRouter's (greyed out with a sign-in hint, its search off); no Save/Revert.
    check('oc admin: no account toggle; OpenCode\'s group, then OpenRouter\'s greyed out with a sign-in hint', (await a.locator('[data-mode]').count()) === 0
      && (await a.locator('#models-list .mgroup-title').allTextContents()).join() === 'OpenCode,OpenRouter'
      && await a.isVisible('.oc-hint') && await a.isDisabled('#oc-add input[type=search]') && (await a.locator(`${orGroup} .mrow`).count()) === 0
      && (await a.locator('#save-models, #revert-models').count()) === 0
      && (await a.inputValue('#default-model')) === 'big-pickle');
    check('oc admin: efforts only where a model has levels (no dashes)', (await a.locator('.mrow[data-family="big-pickle"] select').count()) === 0
      && (await a.locator('.mrow[data-family="deepseek-v4.1-flash-free"] select').count()) === 2 && !/—/.test(await a.textContent('#models-list')));
    if (SHOTS) await a.locator('#sec-models').screenshot({ path: join(SHOTS, 'oc-models-signed-out.png') });
    check('oc admin: no Claude words, AGENTS.md editor, two first-run steps', !/Claude/.test(await a.textContent('main')) && /AGENTS\.md/.test(await a.textContent('#sec-claudemd'))
      && /Two steps/.test(await a.textContent('#sec-firstrun .lead')));
    check('oc admin: free models by name, no "older models"', /Big Pickle/.test(await a.textContent('#models-list')) && await a.isHidden('#allow-older'));
    check('oc admin: token facts instead of the plan\'s windows', /Tokens in \(24 h\)/.test(await a.textContent('#sec-server')) && !/5h limit/.test(await a.textContent('#sec-server')));
    check('oc admin: no usage-share settings', (await a.locator('#set-usageShareFixed').count()) === 0 && (await a.locator('#set-idleDeleteHours').count()) === 1);
    // Carapace's admin checks that apply here too: the AGENTS.md editor, the settings, the Models table.
    await a.waitForFunction(() => document.querySelector('#claudemd').value.length > 0);
    await a.fill('#claudemd', '# Global\n\nBe brief.\n');
    await a.click('#save-claudemd');
    await a.waitForFunction(() => /Saved/.test(document.querySelector('#claudemd-msg').textContent));
    const md = await a.evaluate(async () => (await (await fetch('/api/admin/claude-md')).json()).text);
    check('oc admin: AGENTS.md saved', md === '# Global\n\nBe brief.\n', JSON.stringify(md));
    const keys = (await a.locator('#settings-form .field').evaluateAll((els) => els.map((e) => e.dataset.key))).join();
    check('oc admin: settings are idle deletion, storage, largest upload (none of Claude Code\'s)', keys === 'idleDeleteHours,storageCapMb,uploadMaxMb', keys);
    await a.fill('#set-uploadMaxMb', '0');
    check('oc admin: bad setting shows an error, Save disabled', await a.isVisible('#err-uploadMaxMb') && await a.isDisabled('#save-settings'));
    await a.fill('#set-uploadMaxMb', '256');
    await a.click('#save-settings');
    await a.waitForFunction(() => /Saved/.test(document.querySelector('#settings-msg').textContent));
    const set = await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()));
    check('oc admin: settings saved, no account setting', set.uploadMaxMb === 256 && set.idleDeleteHours === 36 && !('account' in set), JSON.stringify(set));
    const saved = async (act) => {
      await a.evaluate(() => { document.querySelector('#models-msg').textContent = ''; });
      await act();
      await a.waitForFunction(() => /Saved/.test(document.querySelector('#models-msg').textContent), null, { timeout: 5000 });
    };
    const rows = await a.locator('#models-list .mrow').count();
    const fam = await a.locator('#models-list .mrow').nth(1).getAttribute('data-family');
    await saved(() => a.click(`[id="mfam-${fam}"]`));
    check('oc admin: a free model turns off at once (its efforts greyed)', (await a.locator(`.mrow[data-family="${fam}"][data-on="false"]`).count()) === 1 && rows > 1, `${rows} ${fam}`);
    await a.reload();
    await a.waitForSelector('#models-list .mrow');
    check('oc admin: the model stays off after a reload', (await a.locator(`.mrow[data-family="${fam}"][data-on="false"]`).count()) === 1);
    await saved(() => a.click(`[id="mfam-${fam}"]`));
    const [popup] = await Promise.all([a.waitForEvent('popup'), a.click('#oc-account .btn-primary')]);
    await a.waitForFunction(() => /Waiting for OpenRouter/.test(document.querySelector('#sec-account').textContent));
    check('oc admin: sign-in opens OpenRouter and waits', true);
    const bad = await (await fetch(`${B}/openrouter/callback/wrong?code=x`)).status;
    check('oc mock: a wrong state is refused', bad === 400, String(bad));
    await popup.waitForLoadState();
    await popup.click('#allow');
    await popup.waitForSelector('text=Return to OpenCarapace');
    await popup.close();
    await a.waitForFunction(() => /Signed in to OpenRouter/.test(document.querySelector('#sec-account').textContent), null, { timeout: 8000 });
    await a.waitForSelector(`${orGroup}[data-off=false]`);
    check('oc admin: back from OpenRouter → signed in, no credits shown, the OpenRouter group on', await a.isVisible('#oc-account .btn-stop')
      && !/\$|credit/.test(await acc()) && await a.isHidden('.oc-hint') && await a.isEnabled('#oc-add input[type=search]'), await acc());
    await a.waitForFunction(() => /Gemma 4 31B/.test(document.querySelector('#models-list').textContent));
    const ocNames = await a.locator('.mgroup[data-source=""] .mrow-name').allTextContents();
    const orNames = await a.locator(`${orGroup} .mrow-name`).allTextContents();
    check('oc admin: signed in → the pool by group: OpenCode\'s, then the allowlist with Remove, no "(free)"; one default', ocNames[0] === 'Big Pickle'
      && orNames.join() === 'Nemotron 3.5 Lightning,GLM 5.3,Gemma 4 31B,INTELLECT-4' && !/free|Sonnet/i.test(ocNames.join() + orNames.join())
      && (await a.locator(`${orGroup} .mrow .oc-remove`).count()) === 4 && (await a.locator('.mgroup[data-source=""] .oc-remove').count()) === 0
      && /^1M context$/.test(await a.textContent(`${orGroup} .mrow[data-family="openrouter/z-ai/glm-5.3:free"] .mrow-detail`))
      && (await a.inputValue('#default-model')) === 'big-pickle'
      && /Nemotron 3\.5 Lightning · OpenRouter/.test(await a.textContent('#default-model')), `${ocNames} | ${orNames}`);
    if (SHOTS) await a.locator('#sec-models').screenshot({ path: join(SHOTS, 'oc-models-openrouter.png') });
    if (SHOTS) await a.locator('#sec-account').screenshot({ path: join(SHOTS, 'oc-account-signed-in.png') });
    const put = await a.evaluate(async () => (await fetch('/api/admin/settings', { method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ openRouterModels: ['z-ai/glm-5.3:free', 'anthropic/claude-sonnet-5.6'] }) })).status);
    check('oc mock: a paid OpenRouter model isn\'t saved', put === 400, String(put));
    await a.fill('#oc-add input[type=search]', 'qwen');
    await a.waitForFunction(() => /No free model matches/.test(document.querySelector('#oc-add').textContent));
    check('oc admin: the search leaves paid models out', (await a.locator('.oc-row').count()) === 0);
    // The "Revert" bug can't come back: no Save/Revert; an OpenRouter row's switch and an added model are both saved at once.
    const glm = '[id="mfam-openrouter/z-ai/glm-5.3:free"]';
    await saved(() => a.click(glm));
    await a.fill('#oc-add input[type=search]', 'nemotron');
    await a.waitForSelector('.oc-row:has-text("nvidia/nemotron-3-ultra-550b-a55b:free")');
    check('oc admin: a model already added says so', await a.locator('.oc-row:has-text("nvidia/nemotron-3.5-lightning:free") button').isDisabled()
      && (await a.textContent('.oc-row:has-text("nvidia/nemotron-3.5-lightning:free") button')) === 'Added');
    await a.locator('.oc-row:has-text("nvidia/nemotron-3-ultra-550b-a55b:free") button').click();
    await a.waitForFunction(() => /Nemotron 3 Ultra/.test(document.querySelector('.mgroup[data-source="OpenRouter"] .mrows').textContent));
    const set2 = await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()));
    check('oc admin: Add saves at once and the model joins its group; the switch turned off earlier stays off', !(await a.isChecked(glm))
      && set2.models['openrouter/z-ai/glm-5.3:free']?.enabled === false && set2.openRouterModels.includes('nvidia/nemotron-3-ultra-550b-a55b:free')
      && (await a.textContent('.oc-row:has-text("nvidia/nemotron-3-ultra-550b-a55b:free") button')) === 'Added', JSON.stringify(set2.openRouterModels));
    await saved(() => a.click(glm));
    await a.click('.mrow[data-family="openrouter/nvidia/nemotron-3-ultra-550b-a55b:free"] .oc-remove');
    await a.waitForFunction(() => !/Nemotron 3 Ultra/.test(document.querySelector('.mgroup[data-source="OpenRouter"] .mrows').textContent));
    check('oc admin: Remove takes it out of the allowlist (saved) and the group', !(await a.evaluate(async () => (await (await fetch('/api/admin/settings')).json()).openRouterModels))
      .includes('nvidia/nemotron-3-ultra-550b-a55b:free') && await a.isChecked(glm));
    if (SHOTS) await a.locator('#sec-models').screenshot({ path: join(SHOTS, 'oc-models-signed-in.png') });
    await a.fill('#oc-add input[type=search]', 'lfm');
    await a.waitForSelector('.oc-row:has-text("liquid/")');
    check('oc admin: a model OpenCode lacks can\'t be added', await a.locator('.oc-row:has-text("liquid/") button').isDisabled());
    await a.fill('#oc-add input[type=search]', '');
    await a.click('#oc-add button:text("Show all")');
    await a.waitForFunction(() => /of 6 free models/.test(document.querySelector('#oc-add').textContent));
    check('oc admin: Show all lists every free model', (await a.locator('.oc-row').count()) === 6);
    // The chat on OpenRouter: the allowlist in the picker, the conversation's tokens instead of the meter.
    const c = await ctx.newPage();
    await c.goto(`${B}/pair?token=mock`);
    await c.waitForSelector('#prompt');
    check('oc chat: "Message OpenCode…"', (await c.getAttribute('#prompt', 'placeholder')) === 'Message OpenCode…');
    await c.fill('#prompt', 'edit');
    await c.keyboard.press('Enter');
    await c.waitForFunction(() => /in · .* out/.test(document.querySelector('#usage-meter').textContent), null, { timeout: 20000 });
    check('oc chat: the conversation\'s tokens, no usage meter, OpenCode\'s default model', !/resets/.test(await c.textContent('#usage-meter')) && /Big Pickle/.test(await c.textContent('#conv-model')),
      `${await c.textContent('#usage-meter')} | ${await c.textContent('#conv-model')}`);
    // OpenCode retrying, then its free models' limit (fixtures/oc-free-limit.jsonl).
    await waitIdle(c);
    await c.fill('#prompt', 'free limit');
    await c.keyboard.press('Enter');
    const retry = await c.waitForFunction(() => /Retrying \(attempt 2\) in \d s: Rate limited/.test(document.querySelector('#statusline').textContent), null, { timeout: 8000 })
      .then(() => true, () => false);
    check('oc chat: OpenCode\'s retry in the status line', retry, await c.textContent('#statusline'));
    await waitIdle(c);
    const last = await turns(c).last().textContent();
    check('oc chat: the free limit in plain words', /OpenCode’s free usage limit is reached: try again later, or pick an OpenRouter model/.test(last.replace(/'/g, '’'))
      && !/Retrying/.test(await c.textContent('#statusline')), last.slice(-300));
    // An OpenRouter free model overloaded upstream, given up after two retries:
    // in a later turn the prompt goes back into the composer with the busy words.
    await waitIdle(c);
    const nTurns = await turns(c).count();
    await c.fill('#prompt', 'overloaded');
    await c.keyboard.press('Enter');
    const busy = await c.waitForFunction(() => /Retrying \(attempt 2\) in \d s: z-ai\/glm-5\.3:free is temporarily rate-limited upstream\./.test(document.querySelector('#statusline').textContent), null, { timeout: 8000 })
      .then(() => true, () => false);
    check('oc chat: OpenRouter\'s reason in the retry', busy, await c.textContent('#statusline'));
    await c.waitForFunction(() => document.querySelector('#prompt').value === 'overloaded', null, { timeout: 15000 });
    check('oc chat: busy in a later turn → the prompt back in the composer with the busy words, the turn gone', (await turns(c).count()) === nTurns
      && /is busy right now\. Pick another model and resend\./.test(await c.textContent('#composer-note')) && await c.isHidden('#pickers'),
    `${await turns(c).count()}/${nTurns} ${await c.textContent('#composer-note')}`);
    // The first turn on a busy OpenRouter model: back to the new conversation, another model can be picked.
    await c.fill('#prompt', '');
    await c.click('#new-btn');
    await c.waitForSelector('#pickers:not([hidden])');
    await c.click('#model-btn');
    const menu = await c.locator('#model-menu .mm-item').evaluateAll((els) => els.map((e) => e.textContent));
    check('oc chat: the picker lists OpenCode\'s models, then OpenRouter\'s tagged, no "(free)"', menu[0] === 'Big Pickle' && menu.includes('Nemotron 3.5 Lightning')
      && menu.includes('Nemotron 3.5 LightningOpenRouter') && menu.includes('GLM 5.3OpenRouter') && !menu.some((m) => /free/i.test(m)), menu.join('|'));
    if (SHOTS) await c.screenshot({ path: join(SHOTS, 'oc-picker-pool.png') });
    await c.click('#model-menu .mm-item[data-value="openrouter/z-ai/glm-5.3:free"]');
    const convs = await c.locator('.conv-item').count();
    await c.fill('#prompt', 'busy first');
    await c.keyboard.press('Enter');
    await c.waitForSelector('.user-msg:has-text("busy first")');
    if (SHOTS) { await c.waitForFunction(() => /Retrying/.test(document.querySelector('#statusline').textContent), null, { timeout: 8000 }).catch(() => {}); await c.screenshot({ path: join(SHOTS, 'oc-busy-retrying.png') }); }
    await c.waitForFunction(() => document.querySelector('#prompt').value === 'busy first', null, { timeout: 15000 });
    const left = await c.evaluate(async () => (await (await fetch('/api/sessions')).json()).sessions.map((x) => x.title));
    check('oc chat: busy on the first turn → the new-conversation screen, the prompt and the busy words back, no conversation left',
      await c.isVisible('#empty') && await c.isVisible('#pickers') && (await c.getAttribute('#model-btn', 'data-value')) === 'openrouter/z-ai/glm-5.3:free'
      && /GLM 5\.3 is busy right now\. Pick another model and resend\./.test(await c.textContent('#composer-note'))
      && (await c.locator('.conv-item').count()) === convs && !left.includes('busy first'), `${convs} ${JSON.stringify(left)} ${await c.textContent('#composer-note')}`);
    if (SHOTS) await c.screenshot({ path: join(SHOTS, 'oc-busy-retracted.png') });
    await c.click('#model-btn');
    await c.click('#model-menu .mm-item[data-value="big-pickle"]');
    await c.focus('#prompt');
    await c.keyboard.press('Enter');
    await c.waitForSelector('.user-msg:has-text("busy first")');
    check('oc chat: resent on another model', /Big Pickle/.test(await c.textContent('#conv-model')));
    // Sign out asks in an in-page dialog: Cancel keeps the sign-in, OK signs out.
    await a.click('#oc-account .btn-stop');
    await answer(a, false);
    check('oc admin: sign out asks first; Cancel keeps it', /Signed in to OpenRouter/.test(await acc()));
    await a.click('#oc-account .btn-stop');
    await answer(a);
    await a.waitForFunction(() => /Not signed in to OpenRouter/.test(document.querySelector('#sec-account').textContent));
    await a.waitForSelector(`${orGroup}[data-off=true]`);
    const back = await a.waitForFunction(() => !document.querySelector('.mgroup[data-source="OpenRouter"] .mrow'), null, { timeout: 5000 }).then(() => true, () => false);
    check('oc admin: sign out → OpenRouter\'s models leave the pool, its group greyed out', back && /Big Pickle/.test(await a.textContent('#models-list')) && await a.isVisible('.oc-hint'),
      (await a.textContent('#models-list')).slice(0, 160));
  } catch (e) {
    check(`oc: exception: ${e.message.split('\n')[0]}`, false);
  } finally {
    await ctx.close();
    mock3.kill();
  }
}

