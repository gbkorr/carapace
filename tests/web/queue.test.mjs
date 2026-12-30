import { test } from 'node:test';
import assert from 'node:assert/strict';
import * as Q from '../../android/app/src/main/assets/web/js/queue.js';

// Runs steps [fn, ...args]; returns the final state and all actions.
function steps(s, ...ops) {
  const actions = [];
  for (const [fn, ...args] of ops) { const r = fn(r0(s), ...args); s = r.state; actions.push(...r.actions); }
  return { s, actions };
  function r0(x) { return x; }
}

test('idle: a prompt is sent at once', () => {
  const { s, actions } = steps(Q.initial(), [Q.submit, 'one']);
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.equal(s.inflight, 'one');
  assert.equal(s.turn, 'busy');
  assert.equal(s.items.length, 0);
});

test('busy: prompts queue, then go one per idle, in order', () => {
  let { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'],
    [Q.submit, 'two'], [Q.submit, 'three']);
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.deepEqual(s.items.map((i) => i.text), ['two', 'three']);
  ({ s, actions } = steps(s, [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'two' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'two', 'ok'], [Q.onStatus, 'running'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'three' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'three', 'ok'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []);
  assert.equal(s.turn, 'idle');
});

test('a prompt typed while ours is in flight queues', () => {
  const { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.submit, 'two']);
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.deepEqual(s.items.map((i) => i.text), ['two']);
});

test('send now: interrupts, then sends that prompt first when the turn ends', () => {
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'],
    [Q.submit, 'two'], [Q.submit, 'three']);
  const three = s.items[1].id;
  let actions;
  ({ s, actions } = steps(s, [Q.sendNow, three]));
  assert.deepEqual(actions, [{ interrupt: true }]);
  assert.equal(s.turn, 'interrupting');
  ({ s, actions } = steps(s, [Q.onStatus, 'interrupting'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'three' }]);
  assert.deepEqual(s.items.map((i) => i.text), ['two']);
  // Pressing it twice doesn't interrupt twice.
  ({ s } = steps(s, [Q.onSendResult, 'three', 'ok'], [Q.onStatus, 'running']));
  const two = s.items[0].id;
  ({ s, actions } = steps(s, [Q.sendNow, two], [Q.sendNow, two]));
  assert.deepEqual(actions, [{ interrupt: true }]);
});

test('send now while idle and paused sends at once', () => {
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onStatus, 'running'], [Q.submit, 'two'], [Q.stop], [Q.onStatus, 'idle']);
  assert.ok(s.paused);
  const { actions } = steps(s, [Q.sendNow, s.items[0].id]);
  assert.deepEqual(actions, [{ send: 'two' }]);
});

test('stop: interrupts and holds the queue until resumed', () => {
  let { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'],
    [Q.submit, 'two'], [Q.stop]);
  assert.deepEqual(actions, [{ send: 'one' }, { interrupt: true }]);
  assert.ok(s.paused);
  ({ s, actions } = steps(s, [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []);
  assert.deepEqual(s.items.map((i) => i.text), ['two']);
  // Typing while paused and idle sends the new prompt; the held one stays.
  ({ s, actions } = steps(s, [Q.submit, 'fresh']));
  assert.deepEqual(actions, [{ send: 'fresh' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'fresh', 'ok'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []);
  ({ s, actions } = steps(s, [Q.resume]));
  assert.deepEqual(actions, [{ send: 'two' }]);
  assert.equal(s.paused, false);
});

test('stop with nothing queued does not pause; stop when idle does nothing', () => {
  let { s, actions } = steps(Q.initial(), [Q.stop]);
  assert.deepEqual(actions, []);
  ({ s, actions } = steps(s, [Q.submit, 'one'], [Q.onStatus, 'running'], [Q.stop], [Q.onStatus, 'idle']));
  assert.equal(s.paused, false);
  assert.equal(s.turn, 'idle');
});

test('busy answer: the prompt goes back to the front and waits for idle', () => {
  let { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.submit, 'two'], [Q.onSendResult, 'one', 'busy']);
  assert.deepEqual(s.items.map((i) => i.text), ['one', 'two']);
  assert.equal(s.turn, 'busy');
  assert.equal(s.inflight, null);
  ({ s, actions } = steps(s, [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'one' }]);
});

test('failed send: back to the front, paused (no retry loop)', () => {
  const { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'failed']);
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.ok(s.paused);
  assert.equal(s.turn, 'idle');
  assert.deepEqual(s.items.map((i) => i.text), ['one']);
});

test('idle before the send answer (a turn that ended at once) keeps idle', () => {
  const { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onStatus, 'idle'], [Q.onSendResult, 'one', 'ok']);
  assert.equal(s.turn, 'idle');
  assert.equal(s.inflight, null);
});

test('edit and remove', () => {
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.submit, 'two'], [Q.submit, 'three']);
  const [two, three] = s.items;
  ({ s } = steps(s, [Q.edit, two.id, 'TWO'], [Q.remove, three.id]));
  assert.deepEqual(s.items.map((i) => i.text), ['TWO']);
});

test('deleted session: the queue is kept, paused', () => {
  const { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onStatus, 'running'], [Q.submit, 'two'], [Q.onStatus, 'deleted']);
  assert.ok(s.paused);
  assert.equal(s.turn, 'idle');
  assert.equal(s.items.length, 1);
});

test('maintenance: the refused prompt waits at the front; new ones queue behind it; retry sends it', () => {
  let { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'maintenance']);
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.equal(s.held, 'maintenance');
  assert.equal(s.turn, 'idle');
  assert.equal(s.inflight, null);
  assert.deepEqual(s.items.map((i) => i.text), ['one']);
  assert.equal(s.paused, false);
  // Typing more while the server is updating: queued behind it, nothing sent.
  ({ s, actions } = steps(s, [Q.submit, 'two']));
  assert.deepEqual(actions, []);
  assert.deepEqual(s.items.map((i) => i.text), ['one', 'two']);
  // An idle status (e.g. after a reconnect) doesn't send while maintenance holds.
  ({ s, actions } = steps(s, [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []);
  // Still updating: refused again, still first.
  ({ s, actions } = steps(s, [Q.retry]));
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.equal(s.held, null);
  ({ s, actions } = steps(s, [Q.onSendResult, 'one', 'maintenance']));
  assert.equal(s.held, 'maintenance');
  assert.deepEqual(s.items.map((i) => i.text), ['one', 'two']);
  // Back: sent, then the next one goes at the end of the turn as usual.
  ({ s, actions } = steps(s, [Q.retry], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running']));
  assert.deepEqual(actions, [{ send: 'one' }]);
  assert.equal(s.held, null);
  assert.deepEqual(s.items.map((i) => i.text), ['two']);
  ({ s, actions } = steps(s, [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'two' }]);
});

test('maintenance: retry is a no-op otherwise; a Stop hold keeps the others but not the refused prompt', () => {
  assert.deepEqual(Q.retry(Q.initial()).actions, []);
  // Prompts on hold after a Stop; the user sends a new one, which the server refuses for maintenance.
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'],
    [Q.submit, 'held'], [Q.stop], [Q.onStatus, 'idle']);
  assert.equal(s.paused, true);
  let actions;
  ({ s, actions } = steps(s, [Q.submit, 'new']));
  assert.deepEqual(actions, [{ send: 'new' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'new', 'maintenance'], [Q.retry]));
  assert.deepEqual(actions, [{ send: 'new' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'new', 'ok'], [Q.onStatus, 'running'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []); // 'held' stays on hold
  assert.deepEqual(s.items.map((i) => i.text), ['held']);
  assert.equal(s.paused, true);
});

test('maintenance: removing the refused prompt; a deleted session clears it', () => {
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'maintenance']);
  const id = s.items[0].id;
  ({ s } = steps(s, [Q.remove, id]));
  assert.equal(s.sendNow, null);
  assert.equal(Q.retry(s).actions.length, 0);
  ({ s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'maintenance'], [Q.onStatus, 'deleted']));
  assert.equal(s.held, null);
  assert.equal(s.paused, true);
});

test('usage: a prompt over the share waits at the front like maintenance; a turn still running finishes; retry sends it', () => {
  // A turn runs; the next prompt queues; the turn ends and the queued one is refused for usage.
  let { s, actions } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'], [Q.submit, 'two'], [Q.onStatus, 'idle']);
  assert.deepEqual(actions, [{ send: 'one' }, { send: 'two' }]);
  ({ s, actions } = steps(s, [Q.onSendResult, 'two', 'usage'], [Q.submit, 'three'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, []);
  assert.equal(s.held, 'usage');
  assert.deepEqual(s.items.map((i) => i.text), ['two', 'three']);
  // When the window resets (the app's timer): the refused one first, then the rest as usual.
  ({ s, actions } = steps(s, [Q.retry], [Q.onSendResult, 'two', 'ok'], [Q.onStatus, 'running'], [Q.onStatus, 'idle']));
  assert.deepEqual(actions, [{ send: 'two' }, { send: 'three' }]);
  assert.equal(s.held, null);
});

test('a retracted prompt: what waits after it is held, not sent', () => {
  let { s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok'], [Q.onStatus, 'running'], [Q.submit, 'two']);
  s = Q.retracted(s);
  const r = Q.onStatus(s, 'idle');
  assert.deepEqual(r.actions, []);
  assert.equal(r.state.paused, true);
  assert.deepEqual(r.state.items.map((i) => i.text), ['two']);
  // Nothing waiting: not paused, the next prompt goes at once.
  ({ s } = steps(Q.initial(), [Q.submit, 'one'], [Q.onSendResult, 'one', 'ok']));
  s = Q.onStatus(Q.retracted(s), 'idle').state;
  assert.equal(s.paused, false);
  assert.deepEqual(Q.submit(s, 'again').actions, [{ send: 'again' }]);
});
