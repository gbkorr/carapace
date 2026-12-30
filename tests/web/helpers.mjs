// Shared by the node tests: the fixtures recorded from the phone (record_fixtures.py).
import { readFileSync, cpSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

export const here = dirname(fileURLToPath(import.meta.url));
export const web = join(here, '../../android/app/src/main/assets/web');

/**
 * A flavor's web modules as its APK has them: main's with src/<flavor>/assets/web
 * over them, copied once into a temporary folder (scripts only), so its overlay's files import
 * main's and main's import its flavor.js. Import from the returned path.
 */
export function flavorWeb(flavor) {
  const out = mkdtempSync(join(tmpdir(), `carapace-web-${flavor}-`));
  const scripts = (src) => !src.includes('/vendor') && (!/\.[a-z0-9]+$/i.test(src) || src.endsWith('.js'));
  cpSync(web, out, { recursive: true, filter: scripts });
  cpSync(join(web, '../../..', flavor, 'assets/web'), out, { recursive: true, filter: scripts });
  return out;
}

/** A fixture's messages (the `msg` of each line). */
export function fixture(name) {
  return readFileSync(join(here, 'fixtures', name + '.jsonl'), 'utf8').trim().split('\n').map((l) => JSON.parse(l).msg);
}

/** A Map-backed localStorage with an optional quota in characters. */
export class MemStorage {
  constructor(quota = Infinity) { this.m = new Map(); this.quota = quota; }
  get length() { return this.m.size; }
  getItem(k) { return this.m.has(k) ? this.m.get(k) : null; }
  setItem(k, v) {
    v = String(v);
    let used = 0;
    for (const [key, val] of this.m) if (key !== k) used += key.length + val.length;
    if (used + k.length + v.length > this.quota) {
      const e = new Error('quota'); e.name = 'QuotaExceededError'; throw e;
    }
    this.m.set(k, v);
  }
  removeItem(k) { this.m.delete(k); }
}
