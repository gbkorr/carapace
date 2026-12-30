// Playwright for the browser E2E tests (e2e.mjs, phone-e2e.mjs): loading it from PW_DIR, the
// browser from BROWSER, and failing loudly (exit 2, before anything starts) when either is missing,
// so a broken setup never looks like a pass.
//
//   PW_DIR                    a directory with node_modules/playwright (npm i playwright)
//   PLAYWRIGHT_BROWSERS_PATH  where `npx playwright install chromium firefox` put the browsers
//                             (Playwright's own variable; default ~/.cache/ms-playwright)
//   BROWSER                   chromium (default) or firefox; anything else is refused (it's
//                             often a desktop setting like "firefox %s" or a path)

import { existsSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

export const BROWSERS = ['chromium', 'firefox'];

export function die(msg) {
  console.error(`e2e: ${msg}`);
  process.exit(2);
}

/** The Playwright module from $PW_DIR (or ./). */
export async function loadPlaywright() {
  const dir = process.env.PW_DIR ?? '.';
  const entry = join(dir, 'node_modules/playwright/index.mjs');
  if (!existsSync(entry)) die(`Playwright not found: ${entry} doesn't exist. Set PW_DIR to a directory where \`npm i playwright\` ran.`);
  try {
    return await import(pathToFileURL(entry).href);
  } catch (e) {
    return die(`couldn't load Playwright from ${entry}: ${e.message}`);
  }
}

/** The browser to test: BROWSER, checked; chromium when unset. */
export function browserName(env = process.env) {
  const b = (env.BROWSER ?? '').trim();
  if (!b) return 'chromium';
  if (BROWSERS.includes(b)) return b;
  return die(`BROWSER=${JSON.stringify(b)}: use BROWSER=chromium or BROWSER=firefox.`);
}

/** Launches [name]; a failure exits 2 with Playwright's reason and where it looked. */
export async function launch(pw, name) {
  try {
    return await pw[name].launch();
  } catch (e) {
    const where = process.env.PLAYWRIGHT_BROWSERS_PATH ? `PLAYWRIGHT_BROWSERS_PATH=${process.env.PLAYWRIGHT_BROWSERS_PATH}` : 'PLAYWRIGHT_BROWSERS_PATH unset (Playwright looks in ~/.cache/ms-playwright)';
    return die(`couldn't launch ${name} (${where}; install it with \`npx playwright install ${name}\` in PW_DIR):\n${String(e.message).split('\n').slice(0, 8).join('\n')}`);
  }
}

/**
 * Makes a browser crash, an unhandled error or a signal end the run with a failure: [cleanup]
 * (kill the mock servers) runs, then the process exits 1. Returns a function to call before
 * closing the browser on purpose.
 */
export function failOnCrash(browser, cleanup) {
  let closing = false;
  const fail = (why) => {
    if (closing) return;
    closing = true;
    console.log(`FAIL  ${why}`);
    try { cleanup(); } finally { process.exit(1); }
  };
  browser.on('disconnected', () => fail(`the browser disconnected (crashed?)`));
  process.on('unhandledRejection', (e) => fail(`unhandled rejection: ${e?.stack ?? e}`));
  process.on('uncaughtException', (e) => fail(`uncaught exception: ${e?.stack ?? e}`));
  for (const sig of ['SIGINT', 'SIGTERM']) process.on(sig, () => fail(`interrupted (${sig})`));
  process.on('exit', () => { try { cleanup(); } catch {} });
  return () => { closing = true; };
}
