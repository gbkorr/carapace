// Puppeteer-core with the system Chromium (PUPPETEER_EXECUTABLE_PATH from the managed settings).
const puppeteer = require('puppeteer-core');
(async () => {
  const browser = await puppeteer.launch({ executablePath: process.env.PUPPETEER_EXECUTABLE_PATH || '/usr/local/bin/chromium' });
  const page = await browser.newPage();
  const logs = [];
  page.on('console', m => logs.push(m.text()));
  await page.goto(process.argv[2], { waitUntil: 'load' });
  console.log('OK puppeteer', await browser.version(), await page.$eval('#out', e => e.textContent), logs.join(','));
  await page.screenshot({ path: '/work/t/pptr.png' });
  await browser.close();
})().catch(e => { console.error('FAIL puppeteer', e); process.exit(1); });
