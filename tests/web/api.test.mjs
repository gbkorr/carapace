// js/api.js's URL builders (the site URL on the second port).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { api } from '../../android/app/src/main/assets/web/js/api.js';

const at = (protocol, hostname, fn) => {
  globalThis.location = { protocol, hostname, host: `${hostname}:8642` };
  try { return fn(); } finally { delete globalThis.location; }
};

test('site URL: the page\'s scheme and host, the site port, the key, each path segment encoded', () => {
  assert.equal(at('https:', '192.168.1.50', () => api.siteUrl(8643, 'Wf3mK0q1Zx-_abcdEFGH12', 'site/index.html')),
    'https://192.168.1.50:8643/Wf3mK0q1Zx-_abcdEFGH12/site/index.html');
  assert.equal(at('http:', 'phone.lan', () => api.siteUrl(8643, 'k'.repeat(22), 'my site/page #2?.html')),
    `http://phone.lan:8643/${'k'.repeat(22)}/my%20site/page%20%232%3F.html`);
  // IPv6: location.hostname keeps its brackets.
  assert.equal(at('https:', '[fd00::5]', () => api.siteUrl(8643, 'k'.repeat(22), 'a.html')), `https://[fd00::5]:8643/${'k'.repeat(22)}/a.html`);
});

test('file and zip URLs stay on the app\'s origin', () => {
  assert.equal(api.fileUrl('s1', 'site/index.html'), '/api/sessions/s1/file?path=site%2Findex.html');
  assert.equal(api.fileUrl('s1', 'a b.txt', true), '/api/sessions/s1/file?path=a%20b.txt&download=1');
  assert.equal(api.zipUrl('s1', ['a', 'b/c']), '/api/sessions/s1/zip?path=a&path=b%2Fc');
});
