import { test } from 'node:test';
import assert from 'node:assert/strict';
import { MemStorage, fixture } from './helpers.mjs';
import { Store, compact, LIMITS } from '../../android/app/src/main/assets/web/js/store.js';
import { newConversation, apply, retract } from '../../android/app/src/main/assets/web/js/reduce.js';
import { buildResumePrompt } from '../../android/app/src/main/assets/web/js/resume.js';
import { toolSummary, relWork } from '../../android/app/src/main/assets/web/js/tools.js';
import { RESUME_OPEN, RESUME_CLOSE, splitResumeContext } from '../../android/app/src/main/assets/web/js/reduce.js';

const SID = 'Lpq5Ep5FNZHj2Zkz';

function realConversation(id = 'c1', updated = 1000) {
  const c = newConversation(id, updated);
  c.sessionId = SID; c.sessions = [SID];
  for (const name of ['turn-tools', 'turn-edit', 'turn-interrupt']) for (const m of fixture(name)) apply(c, SID, m, updated);
  c.updated = updated;
  return c;
}

test('compact form keeps what the UI shows and drops live state', () => {
  const c = realConversation();
  c.turns[0].partial = { type: 'text', text: 'x' };
  const k = compact(c);
  assert.equal(k.turns.length, 3);
  assert.equal(k.live, undefined);
  assert.equal(k.turns[0].partial, undefined);
  assert.deepEqual(k.turns[0].items.map((i) => i.k), ['tool', 'text']);
  assert.equal(k.turns[1].items[1].patch[0].lines.length, 2);
  assert.equal(k.turns[0].stats.tokens.output, 138);
  assert.ok(JSON.stringify(k).length < 8000);
  // The memory guard's notes keep their tone; plain notes stay plain.
  c.turns[0].items.push({ k: 'note', tone: 'warn', text: 'Paused for 3 s while the phone was low on memory.' }, { k: 'note', text: 'Interrupted.' });
  assert.deepEqual(compact(c).turns[0].items.slice(-2), [{ k: 'note', tone: 'warn', text: 'Paused for 3 s while the phone was low on memory.' }, { k: 'note', text: 'Interrupted.' }]);
});

test('save, list, load, remove', () => {
  const st = new Store(new MemStorage());
  assert.ok(st.save(realConversation('a', 1)));
  assert.ok(st.save(realConversation('b', 2)));
  assert.deepEqual(st.list().map((e) => e.id), ['b', 'a']);
  assert.equal(st.load('a').turns.length, 3);
  assert.equal(st.list()[0].title.slice(0, 12), 'Create hello');
  st.remove('a');
  assert.deepEqual(st.list().map((e) => e.id), ['b']);
  assert.equal(st.load('a'), null);
});

test('large texts are capped; an oversized conversation sheds old turns', () => {
  const c = newConversation('big', 1);
  for (let n = 1; n <= 60; n++) {
    c.turns.push({ sid: SID, n, prompt: 'p'.repeat(30000), items: [{ k: 'text', text: 'x'.repeat(50000) },
      { k: 'tool', id: 't' + n, name: 'Bash', input: { command: 'c'.repeat(9000) }, result: 'r'.repeat(9000) }], done: true });
  }
  const k = compact(c);
  const size = JSON.stringify(k).length;
  assert.ok(size <= LIMITS.conversation, `size ${size}`);
  assert.ok(k.dropped > 0);
  assert.equal(k.turns.at(-1).n, 60);
  assert.ok(k.turns.at(-1).items[1].input._truncated);
});

test('total budget prunes the oldest conversations', () => {
  const lim = { ...LIMITS, total: 20000 };
  const st = new Store(new MemStorage(), lim);
  for (let i = 0; i < 10; i++) assert.ok(st.save(realConversation('c' + i, i + 1)));
  const ids = st.list().map((e) => e.id);
  assert.ok(ids.length < 10 && ids.length >= 1);
  assert.equal(ids[0], 'c9');
  assert.ok(st.usage() <= 20000);
});

test('quota errors prune and never throw; false when nothing fits', () => {
  const mem = new MemStorage(30000);
  const st = new Store(mem);
  for (let i = 0; i < 8; i++) st.save(realConversation('c' + i, i + 1));
  assert.ok(st.list().some((e) => e.id === 'c7'));
  const tiny = new Store(new MemStorage(100));
  assert.equal(tiny.save(realConversation('x', 1)), false);
  // Broken JSON in storage is ignored.
  mem.setItem('carapace.v1.index', '{nope');
  assert.deepEqual(st.list(), []);
});

test('markExpired', () => {
  const st = new Store(new MemStorage());
  st.save(realConversation('a', 1));
  st.markExpired(['a']);
  assert.equal(st.list()[0].expired, true);
  assert.equal(st.load('a').expired, true);
});

test('resume prompt: transcript in the marker block, newest turns kept', () => {
  const c = realConversation();
  const p = buildResumePrompt(c, 'And now?');
  assert.ok(p.startsWith(RESUME_OPEN));
  assert.ok(p.includes(RESUME_CLOSE));
  assert.ok(p.endsWith('And now?'));
  assert.match(p, /files in \/work are gone/);
  assert.match(p, /\[User\]\nCreate hello.py/);
  assert.match(p, /\(tool Bash: echo/);
  assert.match(p, /\(interrupted by the user\)/);
  assert.deepEqual(splitResumeContext(p), { context: true, text: 'And now?' });
  const short = buildResumePrompt(c, 'x', 300);
  assert.match(short, /earlier turns? omitted/);
  assert.ok(!short.includes('Create hello.py'));
});

test('tool summaries', () => {
  assert.equal(toolSummary('Bash', { command: '\n  ls -la\nmore' }), 'ls -la');
  assert.equal(toolSummary('Write', { file_path: '/work/src/a.py' }), 'src/a.py');
  assert.equal(toolSummary('Edit', { file_path: '/tmp/x' }), '/tmp/x');
  assert.equal(toolSummary('Grep', { pattern: 'foo', path: '/work/src' }), 'foo  in src');
  assert.equal(toolSummary('TodoWrite', { todos: [1, 2] }), '2 items');
  assert.equal(toolSummary('Mystery', { a: 1, b: 'hello' }), 'hello');
  assert.equal(toolSummary('Bash', null), '');
  assert.equal(relWork('/work'), '.');
  assert.equal(toolSummary('Bash', { command: 'x'.repeat(300) }).length, 160);
});

test('the model choice is stored; refused prompts are not', () => {
  const c = newConversation('cM');
  c.model = 'opus'; c.effort = 'high'; c.modelName = 'Opus';
  c.turns.push({ sid: 's', n: null, prompt: '/loop 5m x', items: [{ k: 'error', text: 'Slash commands are disabled.' }], done: true, refused: true });
  const out = compact(c);
  assert.equal(out.model, 'opus');
  assert.equal(out.effort, 'high');
  assert.equal(out.modelName, 'Opus');
  assert.equal(out.turns.length, 0);
});

test('sub-agents are stored: the nested transcript, the task, reports, unprompted turns; and in a resume', () => {
  const msgs = fixture('subagent-bg-prompt');
  const sid = msgs[0].session.id;
  const c = newConversation('c1');
  c.sessionId = sid; c.sessions = [sid];
  for (const m of msgs) if (m.type !== 'hello') apply(c, sid, m);
  const k = compact(c);
  const card = k.turns[0].items.find((i) => i.name === 'Agent');
  assert.equal(card.task.bg, true);
  assert.equal(card.task.status, 'completed');
  assert.equal(card.result, 'bg-done');
  assert.ok(card.sub.some((x) => x.k === 'tool' && x.name === 'Bash' && x.result === 'bg-done'));
  assert.ok(k.turns[2].unprompted);
  assert.equal(k.turns[2].items[0].k, 'report');
  assert.equal(k.turns[2].items[0].summary, 'bg-done');
  const p = buildResumePrompt(c, 'next');
  assert.match(p, /background sub-agent ".*" reported: bg-done/);
});

test('a retracted later turn: saved without it, and a resume leaves it out', () => {
  const st = new Store(new MemStorage());
  const c = realConversation();
  const last = c.turns.at(-1);
  retract(c, last);
  st.save(c);
  const back = st.load('c1');
  assert.equal(back.turns.length, 2);
  assert.equal(st.list()[0].turns, 2);
  assert.ok(!buildResumePrompt(back, 'next').includes(last.prompt));
  // A retracted first turn: the page removes the conversation itself (nothing in the sidebar).
  st.remove('c1');
  assert.equal(st.list().length, 0);
});
