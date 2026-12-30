// Playwright (Node) with the system Chromium.
const { chromium } = require('playwright-core');
(async () => {
  const browser = await chromium.launch({ executablePath: '/usr/local/bin/chromium' });
  const page = await browser.newPage();
  await page.goto(process.argv[2]);
  console.log('OK playwright-node', browser.version(), await page.textContent('#out'));
  await page.screenshot({ path: '/work/t/pw-node.png' });
  await browser.close();
})().catch(e => { console.error('FAIL playwright-node', e); process.exit(1); });
