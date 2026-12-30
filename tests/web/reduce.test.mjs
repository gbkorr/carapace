import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fixture } from './helpers.mjs';
import { newConversation, apply, applyHello, addPendingTurn, splitResumeContext, pauseLength, RESUME_OPEN, RESUME_CLOSE, AUTH_MESSAGE, isAuthError,
  retraction, retract, hasOutput, BUSY_REASON } from '../../android/app/src/main/assets/web/js/reduce.js';

const SID = 'Lpq5Ep5FNZHj2Zkz';

function run(conv, msgs) {
  const effects = [];
  for (const m of msgs) effects.push(...(m.type === 'hello' ? applyHello(conv, SID, m) : apply(conv, SID, m)));
  return effects;
}

test('a turn with a tool call: prompt, streaming, tool card with result, final text, stats', () => {
  const c = newConversation('c1');
  const msgs = fixture('turn-tools');
  // Mid-stream: the partial text grows from the deltas.
  const cut = msgs.findIndex((m) => m.event?.type === 'stream_event' && m.event.event?.delta?.text === ' `/work` and ran it');
  const eff = run(c, [fixture('hello')[0], ...msgs.slice(0, cut + 1)]);
  const t = c.turns[0];
  assert.equal(t.partial.type, 'text');
  assert.equal(t.partial.text, 'I created `hello.py` in `/work` and ran it');
  assert.equal(c.live.status, 'running');
  eff.push(...run(c, msgs.slice(cut + 1)));
  assert.equal(c.turns.length, 1);
  assert.equal(t.n, 1);
  assert.match(t.prompt, /^Create hello.py/);
  assert.equal(c.title, t.prompt.slice(0, 80));
  assert.equal(t.partial, null);
  assert.deepEqual(t.items.map((i) => i.k), ['tool', 'text']);
  assert.equal(t.items[0].name, 'Bash');
  assert.equal(t.items[0].result, 'hi from carapace');
  assert.equal(t.items[0].isError, false);
  assert.equal(t.items[1].text, 'I created `hello.py` in `/work` and ran it, and it printed `hi from carapace`.');
  assert.ok(t.done);
  assert.equal(t.model, 'claude-sonnet-5-6');
  assert.equal(t.stats.tokens.output, 138);
  assert.ok(t.stats.costUsd > 0);
  assert.ok(eff.includes('files'));
  assert.ok(eff.includes('idle'));
  assert.equal(c.live.status, 'idle');
  assert.equal(c.lastSeq, msgs.at(-1).seq);
});

test('Edit keeps its structured patch; Read is not a file-changing tool', () => {
  const c = newConversation('c1');
  run(c, fixture('turn-tools'));
  const eff = run(c, fixture('turn-edit'));
  const t = c.turns[1];
  const [read, edit, text] = t.items;
  assert.equal(read.name, 'Read');
  assert.equal(edit.name, 'Edit');
  assert.deepEqual(edit.patch[0].lines, ["-print('hi from carapace')", "+print('hello, crab')"]);
  assert.equal(text.text, 'ok');
  assert.equal(eff.filter((e) => e === 'files').length, 1);
});

test('an interrupted turn: tool result is an error, one "Interrupted." note, no error banner', () => {
  const c = newConversation('c1');
  run(c, [...fixture('turn-tools'), ...fixture('turn-edit')]);
  const msgs = fixture('turn-interrupt');
  const statuses = [];
  for (const m of msgs) { apply(c, SID, m); statuses.push(c.live.status); }
  assert.ok(statuses.includes('interrupting'));
  const t = c.turns[2];
  assert.equal(t.items[0].name, 'Bash');
  assert.equal(t.items[0].isError, true);
  assert.deepEqual(t.items.filter((i) => i.k === 'note').map((i) => i.text), ['Interrupted.']);
  assert.equal(t.items.filter((i) => i.k === 'error').length, 0);
  assert.equal(t.stats.terminalReason, 'aborted_tools');
  assert.ok(t.done);
});

test('reconnect replay does not duplicate anything', () => {
  const c = newConversation('c1');
  run(c, [...fixture('turn-tools'), ...fixture('turn-edit'), ...fixture('turn-interrupt')]);
  const before = JSON.stringify(c.turns);
  const eff = run(c, fixture('reconnect'));
  assert.equal(JSON.stringify(c.turns), before);
  assert.deepEqual(eff, []);
  assert.equal(c.live.replayLeft, 0);
});

test('a fresh browser gets the last turn from the replay', () => {
  const c = newConversation('c2');
  run(c, fixture('reconnect'));
  assert.equal(c.turns.length, 1);
  assert.equal(c.turns[0].n, 3);
  assert.ok(c.turns[0].done);
  assert.equal(c.live.status, 'idle');
});

test('server restart (seq back to 0) is detected', () => {
  const c = newConversation('c1');
  run(c, fixture('turn-tools'));
  applyHello(c, SID, { type: 'hello', session: { status: 'idle' }, replay: 0, seq: 0 });
  assert.equal(c.lastSeq, 0);
  apply(c, SID, { type: 'prompt', text: 'again', seq: 1, turn: 2 });
  assert.equal(c.turns.length, 2);
  assert.equal(c.turns[1].prompt, 'again');
});

test('a turn left unfinished while away is closed after an empty replay', () => {
  const c = newConversation('c1');
  const msgs = fixture('turn-tools');
  run(c, msgs.slice(0, 10));
  assert.equal(c.turns[0].done, false);
  const eff = applyHello(c, SID, { type: 'hello', session: { status: 'idle' }, replay: 0, seq: 0 });
  assert.ok(c.turns[0].done);
  assert.ok(eff.includes('idle'));
});

test('pending prompt is matched by the prompt event', () => {
  const c = newConversation('c1');
  const p = addPendingTurn(c, SID, 'hello there', false);
  apply(c, SID, { type: 'prompt', text: 'hello there', seq: 1, turn: 1, client: 'x' });
  assert.equal(c.turns.length, 1);
  assert.equal(p.n, 1);
  assert.equal(p.pending, false);
});

test('deleted marks the conversation expired', () => {
  const c = newConversation('c1');
  c.sessionId = SID;
  run(c, fixture('turn-tools'));
  const eff = run(c, fixture('deleted').filter((m) => m.type));
  assert.ok(c.expired);
  assert.ok(eff.includes('expired'));
});

test('queued status, errors, cancelled-while-queued', () => {
  const c = newConversation('c1');
  apply(c, SID, { type: 'prompt', text: 'x', seq: 1, turn: 1 });
  apply(c, SID, { type: 'status', status: 'queued', reason: 'slots', position: 2, seq: 2, turn: 1 });
  assert.deepEqual(c.live.queue, { reason: 'slots', position: 2 });
  apply(c, SID, { type: 'status', status: 'idle', interrupted: true, turnStats: null, seq: 3, turn: 1 });
  assert.ok(c.turns[0].cancelled);
  apply(c, SID, { type: 'prompt', text: 'y', seq: 4, turn: 2 });
  apply(c, SID, { type: 'error', message: 'Claude Code exited (code 1) during the turn', stderr: 'boom', seq: 5, turn: 2 });
  assert.equal(c.turns[1].items[0].k, 'error');
  assert.deepEqual(apply(c, SID, { type: 'rejected', code: 'busy', message: 'm' }), [{ type: 'rejected', code: 'busy', message: 'm' }]);
});

test('thinking blocks stream and are kept', () => {
  const c = newConversation('c1');
  apply(c, SID, { type: 'prompt', text: 'x', seq: 1, turn: 1 });
  const ev = (e, seq) => apply(c, SID, { type: 'claude', seq, turn: 1, event: e });
  ev({ type: 'stream_event', event: { type: 'content_block_start', index: 0, content_block: { type: 'thinking', thinking: '' } } }, 2);
  ev({ type: 'stream_event', event: { type: 'content_block_delta', index: 0, delta: { type: 'thinking_delta', thinking: 'hmm' } } }, 3);
  assert.equal(c.turns[0].partial.text, 'hmm');
  ev({ type: 'assistant', message: { content: [{ type: 'thinking', thinking: 'hmm.' }] } }, 4);
  assert.deepEqual(c.turns[0].items, [{ k: 'thinking', text: 'hmm.' }]);
  // A text cut off by an interrupt (no assistant message) survives the result.
  ev({ type: 'stream_event', event: { type: 'content_block_start', index: 1, content_block: { type: 'text', text: '' } } }, 5);
  ev({ type: 'stream_event', event: { type: 'content_block_delta', index: 1, delta: { type: 'text_delta', text: 'partial answ' } } }, 6);
  ev({ type: 'result', subtype: 'error_during_execution', is_error: true, terminal_reason: 'aborted_streaming' }, 7);
  assert.deepEqual(c.turns[0].items.slice(1), [{ k: 'text', text: 'partial answ', cut: true }, { k: 'note', text: 'Interrupted.' }]);
});

test('resume context is split off the prompt', () => {
  const s = `${RESUME_OPEN}\nold stuff\n${RESUME_CLOSE}\n\nnew question`;
  assert.deepEqual(splitResumeContext(s), { context: true, text: 'new question' });
  assert.deepEqual(splitResumeContext('plain'), { context: false, text: 'plain' });
  const c = newConversation('c1');
  apply(c, SID, { type: 'prompt', text: s, seq: 1, turn: 1 });
  assert.equal(c.turns[0].prompt, 'new question');
  assert.ok(c.turns[0].context);
});

test('execution slots and the memory guard: waiting, paused, resumed, killed', () => {
  const c = newConversation('c1');
  apply(c, SID, { type: 'prompt', text: 'x', seq: 1, turn: 1 });
  apply(c, SID, { type: 'status', status: 'running', process: 'started', seq: 2, turn: 1 });
  apply(c, SID, { type: 'exec', state: 'waiting', position: 2, seq: 3, turn: 1 });
  assert.deepEqual(c.live.exec, { position: 2 });
  apply(c, SID, { type: 'exec', state: 'waiting', position: 1 }); // a position notice (unbuffered, no seq)
  assert.deepEqual(c.live.exec, { position: 1 });
  apply(c, SID, { type: 'exec', state: 'running', position: 0, seq: 4, turn: 1 });
  assert.equal(c.live.exec, null);
  apply(c, SID, { type: 'memory', state: 'frozen', reason: 'memory 120 MiB above lmkd\'s floor', ms: 14, seq: 5, turn: 1 });
  assert.ok(c.live.paused);
  assert.deepEqual(c.turns[0].items, []); // the status line says it, no note yet
  apply(c, SID, { type: 'memory', state: 'thawed', reason: 'memory recovered', pausedMs: 12400, seq: 6, turn: 1 });
  assert.equal(c.live.paused, null);
  assert.deepEqual(c.turns[0].items, [{ k: 'note', tone: 'warn', text: 'Paused for 12 s while the phone was low on memory.' }]);
  const msg = 'Carapace (the app running this session) stopped `python3` (812 MB) because the phone was about to run out of memory.';
  apply(c, SID, { type: 'memory', state: 'killed', process: 'python3', rssMb: 812, reason: 'memory -120 MiB', message: msg, seq: 7, turn: 1 });
  assert.equal(c.turns[0].items[1].text, msg);
  // Without a message: a plain one.
  apply(c, SID, { type: 'memory', state: 'killed', process: 'node', rssMb: 300, seq: 8, turn: 1 });
  assert.match(c.turns[0].items[2].text, /stopped `node` \(300 MB\)/);
  // The turn's end clears a stale wait.
  apply(c, SID, { type: 'exec', state: 'waiting', position: 1, seq: 9, turn: 1 });
  apply(c, SID, { type: 'status', status: 'idle', seq: 10, turn: 1 });
  assert.equal(c.live.exec, null);
  // A background job killed after the turn: a note on that (finished) turn, and a redraw.
  const eff = apply(c, SID, { type: 'memory', state: 'killed', process: 'python3', rssMb: 500, message: 'm', seq: 11, turn: 1 });
  assert.ok(eff.includes('redraw'));
  assert.equal(c.turns[0].items.at(-1).text, 'm');
  // A pause after the turn (a background job) leaves no note; a reconnect's hello forgets live state.
  apply(c, SID, { type: 'memory', state: 'frozen', seq: 12, turn: 1 });
  const n = c.turns[0].items.length;
  apply(c, SID, { type: 'memory', state: 'thawed', pausedMs: 3000, seq: 13, turn: 1 });
  assert.equal(c.turns[0].items.length, n);
  apply(c, SID, { type: 'memory', state: 'frozen', seq: 14, turn: 1 });
  applyHello(c, SID, { type: 'hello', session: { status: 'idle' }, replay: 0, seq: 14 });
  assert.equal(c.live.paused, null);
});

test('pause lengths', () => {
  assert.equal(pauseLength(400), '1 s');
  assert.equal(pauseLength(12400), '12 s');
  assert.equal(pauseLength(125000), '2 min 5 s');
  assert.equal(pauseLength(120000), '2 min');
});

test('a revoked sign-in (recorded on the phone): one clear error, Claude Code\'s words as details', () => {
  const c = newConversation('c1');
  run(c, [fixture('hello')[0], ...fixture('turn-revoked')]);
  const t = c.turns[0];
  assert.ok(t.done);
  assert.deepEqual(t.items.map((i) => i.k), ['error']);
  assert.equal(t.items[0].text, AUTH_MESSAGE);
  assert.match(t.items[0].detail, /OAuth token revoked/);
  assert.ok(isAuthError({ api_error_status: 401 }) && isAuthError({ api_error_type: 'authentication_error' }) && !isAuthError({ api_error_status: 529 }));
});

test('a sub-agent reporting after the turn ended (recorded on the phone): its answer is added and the turn redrawn', () => {
  // Claude Code 2.1.358 runs Agent-tool sub-agents in the background by default: the turn's result
  // comes first ("still running"), the sub-agent's report later as an unprompted turn.
  const c = newConversation('c1');
  const msgs = fixture('subagent-report');
  const idle = msgs.findIndex((m) => m.type === 'status' && m.status === 'idle');
  run(c, msgs.slice(0, idle + 1));
  const t = c.turns[0];
  assert.ok(t.done);
  assert.deepEqual(t.items.map((i) => i.k), ['tool', 'text']);
  const eff = run(c, msgs.slice(idle + 1));
  assert.deepEqual(t.items.map((i) => i.k), ['tool', 'text', 'text']);
  assert.equal(t.items[2].text, 'kumquat');
  assert.ok(eff.includes('redraw'));
  assert.equal(c.live.status, 'idle');
});

test('sub-agent and compaction recordings: every final answer shows, the turn ends idle', () => {
  for (const name of ['subagent-foreground', 'subagent-parallel', 'subagent-bash', 'subagent-nested',
    'subagent-background-resume', 'subagent-background-three', 'compaction']) {
    const c = newConversation('c1');
    const msgs = fixture(name);
    run(c, msgs);
    const texts = c.turns.flatMap((t) => t.items.filter((i) => i.k === 'text').map((i) => i.text));
    const finals = msgs.filter((m) => m.event?.type === 'result' && m.event.result && !m.event.result.startsWith('## Context'))
      .map((m) => m.event.result);
    for (const f of finals) assert.ok(texts.includes(f), `${name}: ${f}`);
    assert.equal(c.live.status, 'idle', name);
  }
});

// ---- sub-agents (fixtures recorded on the BLU) ----------

function runAs(conv, msgs, sid) {
  const effects = [];
  for (const m of msgs) effects.push(...(m.type === 'hello' ? applyHello(conv, sid, m) : apply(conv, sid, m)));
  return effects;
}
const sidOf = (msgs) => msgs[0].session.id;
const agents = (t) => t.items.filter((i) => i.k === 'tool' && i.name === 'Agent');

test('a background sub-agent: card in the background, live state, its report as a turn of its own', () => {
  const msgs = fixture('subagent-bg-report');
  const sid = sidOf(msgs);
  const c = newConversation('c1');
  const idle = msgs.findIndex((m) => m.type === 'status' && m.status === 'idle');
  runAs(c, msgs.slice(0, idle + 1), sid);
  const t1 = c.turns[0];
  const card = agents(t1)[0];
  assert.equal(card.task.bg, true);
  assert.equal(card.task.status, 'running');
  assert.equal(card.result, null); // not Claude Code's "Async agent launched…"
  assert.equal(c.live.status, 'idle');
  assert.deepEqual(c.live.background.map((b) => b.description), ['Reply with kumquat']);
  // The sub-agent's own message goes into its card, after the turn ended (the turn redraws).
  const unprompted = msgs.findIndex((m) => m.type === 'unprompted');
  const eff = runAs(c, msgs.slice(idle + 1, unprompted), sid);
  assert.deepEqual(card.sub.map((x) => x.k), ['text']);
  assert.equal(card.sub[0].text, 'kumquat');
  assert.equal(card.task.status, 'completed');
  assert.equal(card.result, 'kumquat');
  assert.ok(eff.includes('redraw'));
  assert.equal(c.live.background.length, 0);
  // The report: turn 2, unprompted, the report block then Claude's answer; idle after.
  runAs(c, msgs.slice(unprompted), sid);
  assert.equal(c.turns.length, 2);
  const t2 = c.turns[1];
  assert.equal(t2.n, 2);
  assert.ok(t2.unprompted);
  assert.equal(t2.prompt, '');
  assert.deepEqual(t2.items.map((i) => i.k), ['report', 'text']);
  assert.equal(t2.items[0].summary, 'kumquat');
  assert.equal(t2.items[0].description, 'Reply with kumquat');
  assert.match(t2.items[1].text, /kumquat/);
  assert.ok(t2.done && t2.stats.costUsd > 0);
  assert.equal(t1.items.filter((i) => i.k === 'text').length, 1); // nothing appended to the old turn
  assert.equal(c.live.status, 'idle');
});

test('a prompt while a sub-agent works in the background is answered as usual; the report comes after', () => {
  const msgs = fixture('subagent-bg-prompt');
  const sid = sidOf(msgs);
  const c = newConversation('c1');
  runAs(c, msgs, sid);
  assert.deepEqual(c.turns.map((t) => [t.n, !!t.unprompted]), [[1, false], [2, false], [3, true]]);
  assert.equal(c.turns[1].items.filter((i) => i.k === 'text').at(-1).text, 'meanwhile');
  const card = agents(c.turns[0])[0];
  // The sub-agent's Bash call is nested in its card, with its result.
  const bash = card.sub.find((x) => x.k === 'tool' && x.name === 'Bash');
  assert.equal(bash.result, 'bg-done');
  assert.equal(card.result, 'bg-done');
  assert.deepEqual(c.turns[2].items.map((i) => i.k), ['report', 'text']);
});

test('three background sub-agents (recorded on the BLU): every card done, each report with the turn that answers it', () => {
  const msgs = fixture('subagent-bg-three');
  const sid = sidOf(msgs);
  const c = newConversation('c1');
  runAs(c, msgs, sid);
  const cards = agents(c.turns[0]);
  assert.equal(cards.length, 3);
  for (const card of cards) {
    assert.equal(card.task.status, 'completed');
    assert.equal(card.result, 'z');
    assert.equal(card.sub.find((x) => x.name === 'Bash').result, 'z');
  }
  // Turns 2–4 answer one report each (the others came while the turn before ran: not shown there).
  assert.deepEqual(c.turns.slice(1).map((t) => [t.unprompted, t.items.map((i) => i.k).join()]),
    [[true, 'report,text'], [true, 'report,text'], [true, 'report,text']]);
  assert.equal(new Set(c.turns.slice(1).map((t) => t.items[0].toolUseId)).size, 3);
  assert.equal(c.live.background.length, 0);
});

test('nested and parallel sub-agents: the inner one inside the outer card; parallel ones done in their own turn', () => {
  let msgs = fixture('subagent-bg-nested');
  let c = newConversation('c1');
  runAs(c, msgs, sidOf(msgs));
  const outer = agents(c.turns[0])[0];
  const inner = outer.sub.find((x) => x.k === 'tool' && x.name === 'Agent');
  assert.ok(inner, 'inner agent in the outer card');
  assert.equal(inner.result, 'nested-ok');
  assert.equal(inner.task.status, 'completed');
  assert.equal(outer.result, 'nested-ok');
  assert.equal(c.turns[1].items.filter((i) => i.k === 'report').length, 1); // only the outer reports to Claude
  msgs = fixture('subagent-bg-parallel');
  c = newConversation('c2');
  runAs(c, msgs, sidOf(msgs));
  const both = agents(c.turns[0]);
  assert.deepEqual(both.map((a) => a.result).sort(), ['alpha', 'beta']);
  // Both reported while their own turn ran (recorded on the BLU; an older server showed only
  // "Claude continued on its own…"): Claude Code's empty turn 2 shows nothing, turn 3 answers
  // both, with both reports.
  assert.equal(c.turns[1].items.length, 0);
  const t3 = c.turns[2];
  assert.ok(t3.unprompted);
  assert.deepEqual(t3.items.map((i) => i.k), ['report', 'report', 'text']);
  assert.deepEqual(t3.items.slice(0, 2).map((i) => i.summary).sort(), ['alpha', 'beta']);
  assert.match(t3.items.at(-1).text, /alpha beta/);
});

test('reconnecting: the hello restores the background state; a Stop (exited) ends the cards', () => {
  const msgs = fixture('subagent-bg-report');
  const sid = sidOf(msgs);
  const c = newConversation('c1');
  const idle = msgs.findIndex((m) => m.type === 'status' && m.status === 'idle');
  runAs(c, msgs.slice(0, idle + 1), sid);
  c.live = undefined; // a reload
  const bg = [{ taskId: agents(c.turns[0])[0].task.id, description: 'Reply with kumquat', toolUseId: agents(c.turns[0])[0].id }];
  applyHello(c, sid, { type: 'hello', session: { status: 'idle', processAlive: true, background: bg }, replay: 0, seq: c.lastSeq });
  assert.deepEqual(c.live.background.map((b) => b.description), ['Reply with kumquat']);
  assert.equal(agents(c.turns[0])[0].task.status, 'running');
  const eff = apply(c, sid, { type: 'status', status: 'exited', code: 0, reason: 'stopped', seq: c.lastSeq + 1, turn: 1 });
  assert.equal(c.live.background.length, 0);
  assert.equal(agents(c.turns[0])[0].task.status, 'stopped');
  assert.ok(eff.includes('redraw'));
  // A hello without it after a reload: the card's sub-agent ended while the page was away.
  const c2 = newConversation('c2');
  runAs(c2, msgs.slice(0, idle + 1), sid);
  applyHello(c2, sid, { type: 'hello', session: { status: 'idle', processAlive: false, background: [] }, replay: 0, seq: c2.lastSeq });
  assert.equal(agents(c2.turns[0])[0].task.status, 'ended');
});

// ---- A turn stopped or given up as busy before any output goes back into the composer ----

/** A turn of session [SID] whose agent says nothing: init, then [end] (a result event's fields), then idle. */
function silentTurn(c, n, prompt, end, { stopped = false, seq = 1000 + n * 10 } = {}) {
  apply(c, SID, { type: 'prompt', text: prompt, seq, turn: n });
  apply(c, SID, { type: 'status', status: 'running', process: 'warm', seq: seq + 1, turn: n });
  if (stopped) c.turns.at(-1).stopped = true; // the app's Stop
  apply(c, SID, { type: 'claude', seq: seq + 2, turn: n, event: { type: 'system', subtype: 'init', session_id: 'x', model: 'm' } });
  apply(c, SID, { type: 'claude', seq: seq + 3, turn: n, event: { type: 'result', num_turns: 0, ...end } });
  apply(c, SID, { type: 'status', status: 'idle', turnStats: { terminalReason: end.terminal_reason }, seq: seq + 4, turn: n });
  return c.turns.at(-1);
}
const ABORTED = { subtype: 'error_during_execution', is_error: true, result: '', terminal_reason: 'aborted_tools' };
const BUSY = { subtype: 'error', is_error: true, result: 'GLM 5.3 is busy right now. Pick another model and resend.', terminal_reason: BUSY_REASON };

test('retraction: the first turn stopped before any output starts the conversation over', () => {
  const c = newConversation('c1');
  const t = silentTurn(c, 1, 'hello there', ABORTED, { stopped: true });
  assert.deepEqual(t.items.map((i) => i.text), ['Interrupted.']); // what Claude's handling leaves
  assert.equal(hasOutput(t), false);
  const r = retraction(c);
  assert.deepEqual({ first: r.first, text: r.text, note: r.note }, { first: true, text: 'hello there', note: null });
  assert.equal(r.turn, t);
  retract(c, t);
  assert.equal(c.turns.length, 0);
  assert.equal(c.title, '');
});

test('retraction: a busy turn goes back with its words; a later one leaves the rest', () => {
  const c = newConversation('c1');
  run(c, fixture('turn-tools'));
  const t = silentTurn(c, 2, 'and now?', BUSY);
  const r = retraction(c);
  assert.equal(r.first, false);
  assert.equal(r.text, 'and now?');
  assert.equal(r.note, 'GLM 5.3 is busy right now. Pick another model and resend.');
  retract(c, t);
  assert.equal(c.turns.length, 1);
  assert.match(c.title, /^Create hello.py/);
});

test('retraction: not for a turn with output, one not stopped here, a failure of another kind, or a running turn', () => {
  // Claude's Interrupted after output stays (the recorded interrupt has a Bash call).
  const c = newConversation('c1');
  run(c, [...fixture('turn-tools'), ...fixture('turn-edit')]);
  const msgs = fixture('turn-interrupt');
  for (const m of msgs) { apply(c, SID, m); if (m.type === 'status' && m.status === 'running') c.turns.at(-1).stopped = true; }
  assert.deepEqual(c.turns.at(-1).items.filter((i) => i.k === 'note').map((i) => i.text), ['Interrupted.']);
  assert.equal(retraction(c), null);
  // Interrupted, but not by this page's Stop (another browser, the server).
  const d = newConversation('d');
  silentTurn(d, 1, 'x', ABORTED);
  assert.equal(retraction(d), null);
  // Another failure (OpenCode's free limit): shown in the conversation as before.
  const e = newConversation('e');
  silentTurn(e, 1, 'x', { subtype: 'error', is_error: true, result: 'limit', terminal_reason: 'provider.free-limit' });
  assert.equal(retraction(e), null);
  // Still running.
  const f = newConversation('f');
  apply(f, SID, { type: 'prompt', text: 'x', seq: 1, turn: 1 });
  f.turns[0].stopped = true;
  assert.equal(retraction(f), null);
  // Cancelled while queued (Stop before it started): back too.
  apply(f, SID, { type: 'status', status: 'idle', interrupted: true, turnStats: null, seq: 2, turn: 1 });
  assert.equal(retraction(f).text, 'x');
  // Streamed text not finished yet counts as output.
  assert.equal(hasOutput({ items: [], partial: { type: 'text', text: 'Hel' } }), true);
});
