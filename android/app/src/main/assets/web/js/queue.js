// The client-side prompt queue (like Claude Code's TUI): prompts typed while a turn runs wait
// here; when the turn ends the next one is sent. Pure: every function takes a state and returns
// {state, actions}; the app performs the actions ({send: text} / {interrupt: true}).
//
// State: {items: [{id, text}], turn: 'idle' | 'busy' | 'interrupting', inflight: text | null,
//         sendNow: id | null, paused: bool, held: null | 'maintenance' | 'usage'}
//   turn      what the server last said (queued/running → busy) or what we just started
//   inflight  a prompt sent and not yet confirmed (the server may still answer "busy")
//   sendNow   an item to send as soon as the interrupted turn ends
//   paused    Stop was pressed with prompts waiting: they stay until "Resume queue" or "Send now"
//   held      the server refused a prompt for a while: 'maintenance' (it's reinstalling its Linux
//             system) or 'usage' (this browser's share of the 5-hour usage is used up, or the plan
//             is at its limit). Prompts wait (the refused one at the front, as the
//             send-now item) until retry() (the app calls it: with backoff, or when the window resets)

/** Shown with the queue while the server refuses prompts for maintenance (a Linux system reinstall). */
export const MAINTENANCE_NOTE = 'The phone is reinstalling its Linux system (about 20 minutes); your message will be sent when it’s done.';

/** Delay before the nth retry after a maintenance refusal (n from 0): 2 s, growing to 15 s. */
export function retryDelay(n) {
  return Math.min(2000 * 1.6 ** Math.max(0, n), 15000);
}

let nextId = 1;
const newId = () => `q${Date.now().toString(36)}${(nextId++).toString(36)}`;

export function initial(items = []) {
  return { items: items.map((i) => ({ id: i.id ?? newId(), text: i.text })), turn: 'idle', inflight: null, sendNow: null, paused: false, held: null };
}

const idle = (s) => s.turn === 'idle' && s.inflight == null;

function send(s, text, actions) {
  actions.push({ send: text });
  return { ...s, inflight: text, turn: 'busy' };
}

/** The user pressed Enter. */
export function submit(s, text) {
  const actions = [];
  if (!String(text ?? '').trim()) return { state: s, actions };
  // Idle: send now, even if paused prompts are waiting (this is what was just typed).
  if (idle(s) && (s.items.length === 0 || s.paused)) return { state: send(s, text, actions), actions };
  return { state: { ...s, items: [...s.items, { id: newId(), text }] }, actions };
}

/** A queued prompt's "Interrupt and send now". */
export function sendNow(s, id) {
  const actions = [];
  const item = s.items.find((i) => i.id === id);
  if (!item) return { state: s, actions };
  if (idle(s)) {
    const rest = s.items.filter((i) => i.id !== id);
    return { state: send({ ...s, items: rest, sendNow: null }, item.text, actions), actions };
  }
  let st = { ...s, sendNow: id };
  if (s.turn !== 'interrupting') { actions.push({ interrupt: true }); st = { ...st, turn: 'interrupting' }; }
  return { state: st, actions };
}

/** The Stop button / Esc: interrupt the turn; waiting prompts are held (paused). */
export function stop(s) {
  const actions = [];
  if (s.turn === 'idle' && s.inflight == null) return { state: s, actions };
  actions.push({ interrupt: true });
  return { state: { ...s, turn: s.turn === 'busy' ? 'interrupting' : s.turn, paused: s.items.length > 0, sendNow: null }, actions };
}

/**
 * A turn's prompt went back into the composer (stopped or busy before any output): the
 * prompts waiting after it don't go on by themselves (as after a Stop).
 */
export function retracted(s) {
  return { ...s, paused: s.items.length > 0, sendNow: null };
}

/** "Resume queue" after a Stop. */
export function resume(s) {
  return next({ ...s, paused: false });
}

export function edit(s, id, text) {
  return { state: { ...s, items: s.items.map((i) => (i.id === id ? { ...i, text } : i)) }, actions: [] };
}

export function remove(s, id) {
  const items = s.items.filter((i) => i.id !== id);
  return { state: { ...s, items, sendNow: s.sendNow === id ? null : s.sendNow, paused: s.paused && items.length > 0 }, actions: [] };
}

/** A status from the session socket (queued, running, interrupting, idle, deleted). */
export function onStatus(s, status) {
  switch (status) {
    case 'queued': case 'running': return { state: { ...s, turn: s.turn === 'interrupting' ? 'interrupting' : 'busy' }, actions: [] };
    case 'interrupting': return { state: { ...s, turn: 'interrupting' }, actions: [] };
    case 'idle': return next({ ...s, turn: 'idle', inflight: null });
    case 'deleted': return { state: { ...s, turn: 'idle', inflight: null, paused: s.items.length > 0, sendNow: null, held: null }, actions: [] };
    default: return { state: s, actions: [] };
  }
}

/**
 * The answer to a sent prompt: 'ok' (a turn started), 'busy' (another turn is queued or running:
 * the prompt goes back to the front and waits for idle), 'maintenance' (the server is reinstalling
 * its Linux system) or 'usage' (a usage limit: this browser's share, or the plan's): back to the
 * front, everything waits for retry(); or 'failed' (back to the front, paused, so it isn't
 * retried in a loop).
 */
export function onSendResult(s, text, result) {
  if (result === 'ok') {
    // The turn may already have ended (an idle arrived before this answer): keep 'idle' then.
    return { state: { ...s, inflight: s.inflight === text ? null : s.inflight, held: null }, actions: [] };
  }
  const items = [{ id: newId(), text }, ...s.items];
  const wasInflight = s.inflight === text;
  if (result === 'busy') {
    return { state: { ...s, items, inflight: wasInflight ? null : s.inflight, turn: 'busy' }, actions: [] };
  }
  if (result === 'maintenance' || result === 'usage') {
    // It goes first when the server takes prompts again (as a send-now item, so a Stop's hold doesn't keep it).
    return { state: { ...s, items, inflight: wasInflight ? null : s.inflight, turn: wasInflight ? 'idle' : s.turn,
      sendNow: s.sendNow ?? items[0].id, held: result }, actions: [] };
  }
  return { state: { ...s, items, inflight: wasInflight ? null : s.inflight, turn: wasInflight ? 'idle' : s.turn, paused: true }, actions: [] };
}

/**
 * Try again after a 'maintenance' or 'usage' refusal (the app's timer): sends the head (or the
 * send-now item) if idle; a new refusal holds the queue again.
 */
export function retry(s) {
  if (!s.held) return { state: s, actions: [] };
  return next({ ...s, held: null });
}

/** When idle: the send-now item, else (unless paused or held) the head of the queue. */
function next(s) {
  const actions = [];
  if (!idle(s) || s.held) return { state: s, actions };
  if (s.sendNow) {
    const item = s.items.find((i) => i.id === s.sendNow);
    const rest = s.items.filter((i) => i.id !== s.sendNow);
    const st = { ...s, items: rest, sendNow: null };
    return item ? { state: send(st, item.text, actions), actions } : { state: st, actions };
  }
  if (s.paused || s.items.length === 0) return { state: s, actions };
  const [head, ...rest] = s.items;
  return { state: send({ ...s, items: rest }, head.text, actions), actions };
}
