// Paths in the agent's messages (js/paths.js): which mentions are candidates, and matching them
// against directory listings.
import test from 'node:test';
import assert from 'node:assert/strict';
import { pathCandidate, dirOf, kindIn } from '../../android/app/src/main/assets/web/js/paths.js';

test('relative and /work paths are candidates, normalised to /work-relative', () => {
  assert.equal(pathCandidate('demo/preview.png'), 'demo/preview.png');
  assert.equal(pathCandidate('/work/demo/preview.png'), 'demo/preview.png');
  assert.equal(pathCandidate('./demo/preview.png'), 'demo/preview.png');
  assert.equal(pathCandidate(' index.html '), 'index.html');
  assert.equal(pathCandidate('.gitignore'), '.gitignore');
  assert.equal(pathCandidate('demo/'), 'demo');
  assert.equal(pathCandidate('/work/demo/'), 'demo');
  assert.equal(pathCandidate('src/a/../app.js'), 'src/app.js');
  assert.equal(pathCandidate('src/app.js:42'), 'src/app.js');
  assert.equal(pathCandidate('src/app.js:42:7'), 'src/app.js');
  assert.equal(pathCandidate('notes/report.md#usage'), 'notes/report.md');
});

test('URLs, paths outside /work, commands and bare words are not', () => {
  for (const s of ['https://example.com/a.png', 'http://x/y', 'mailto:a@b.c', 'file:///work/a.txt', 'data:image/png;base64,xx',
    '//cdn.example/x.js', '~/x.txt', '/etc/passwd', '/workshop/a.txt', '/work', '/work/', '../secret.txt', 'a/../../b.txt',
    'npm run build', 'ls -la', 'README', 'npm', '*.png', 'src/*.js', '$HOME/x', 'a|b.txt', '<div>', 'f(x).y', "'a.txt'", '',
    'src\\app.js', '[a](b.md)', 'x'.repeat(401)]) {
    assert.equal(pathCandidate(s), null, s);
  }
  assert.equal(pathCandidate(null), null);
});

test('dirOf', () => {
  assert.equal(dirOf('a.txt'), '');
  assert.equal(dirOf('demo/preview.png'), 'demo');
  assert.equal(dirOf('a/b/c'), 'a/b');
});

test('kindIn matches against the directory listing', () => {
  const dirs = new Map([
    ['', [{ name: 'demo', type: 'dir' }, { name: 'index.html', type: 'file' }, { name: 'escape', type: 'symlink' }]],
    ['demo', [{ name: 'preview.png', type: 'file' }]],
    ['gone', null],
  ]);
  const listing = (d) => dirs.get(d);
  assert.equal(kindIn(listing, 'index.html'), 'file');
  assert.equal(kindIn(listing, 'demo'), 'dir');
  assert.equal(kindIn(listing, 'demo/preview.png'), 'file');
  assert.equal(kindIn(listing, 'demo/missing.png'), null);
  assert.equal(kindIn(listing, 'escape'), null); // a link out of /work isn't openable
  assert.equal(kindIn(listing, 'gone/a.txt'), null);
  assert.equal(kindIn(listing, 'unlisted/a.txt'), null);
});
