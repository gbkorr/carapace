// Carapace's web UI: wires the API, the session socket, the reducer, the queue, the store and the
// panes together. See README.md beside index.html for the design.

import { api, ApiError, setUnauthorizedHandler } from './api.js';
import { SessionSocket } from './ws.js';
import { newConversation, newLive, apply, applyHello, addPendingTurn, removePendingTurn, retraction, retract } from './reduce.js';
import * as Q from './queue.js';
import { Store } from './store.js';
import { buildResumePrompt } from './resume.js';
import { el, icon, renderTurn, fmtBytes, fmtAgo, fmtDuration } from './render.js';
import { FilesPane } from './files.js';
import { slashCommand, SLASH_MESSAGE, findModel, pickChoice, effortLabel, choiceLabel, pickerGroups, highestFirst, modelSource } from './models.js';
import { snapPixelArt } from './pixels.js';
import * as U from './usage.js';
import { PLAN_USAGE } from './flavor.js';
import { confirmDialog } from './dialog.js';

snapPixelArt();

const $ = (sel) => document.querySelector(sel);
const app = $('#app');
const turnsEl = $('#turns');
const messagesEl = $('#messages');
const promptEl = $('#prompt');
const sendBtn = $('#send-btn');
const stopBtn = $('#stop-btn');
const queueEl = $('#queue');
const statusEl = $('#statusline');
const connEl = $('#conn');

const store = new Store(safeStorage());
const coarse = matchMedia('(pointer: coarse)').matches;

const state = {
  conv: null, // the open conversation (full model)
  socket: null,
  queue: Q.initial(),
  attachments: [], // {file, name, size, progress, error}
  serverSessions: null, // [Session] from the API, or null if unknown
  open: new Set(), // expanded cards
  renderedKeys: [], // turn keys in the DOM, in order
  renderedSig: [], // each turn's state when rendered ('d<rev>' if finished; finished turns aren't redrawn unless their rev moved)
  resumeArmed: false,
  busyUploading: false,
  models: null, // GET /api/models, or null if unknown (then the server picks)
  note: null, // the composer's inline note (a refused slash command)
  usage: null, // GET /api/usage: the plan's windows, this browser's use and share
  hold: null, // {code: 'usage_limit' | 'plan_limit'} while the queue waits for usage
  lastHold: null, // what the last hold was for ('maintenance' | 'usage'): an unreachable retry keeps it
  sentFiles: null, // {text, typed, atts}: the last prompt sent with attachments (a retracted first turn gets them back)
};

const files = new FilesPane($('#files'), { toast, onExpired: () => expire(state.conv) });

function safeStorage() {
  try {
    const s = window.localStorage;
    s.getItem('x');
    return s;
  } catch {
    // Storage disabled: keep conversations in memory for this page only.
    const m = new Map();
    return { getItem: (k) => (m.has(k) ? m.get(k) : null), setItem: (k, v) => m.set(k, String(v)), removeItem: (k) => m.delete(k) };
  }
}

// ---- toasts ---------------------------------------------------------------------------------

function toast(msg, isError = false) {
  const t = el('div', { class: `toast${isError ? ' err' : ''}`, text: msg });
  $('#toasts').append(t);
  setTimeout(() => t.remove(), isError ? 7000 : 3500);
}

// ---- pairing --------------------------------------------------------------------------------

let paired = true;
setUnauthorizedHandler(() => {
  if (!paired) return;
  paired = false;
  $('#pair').hidden = false;
  $('#pair-retry').focus();
});
$('#pair-retry').addEventListener('click', async () => {
  try {
    await api.whoami();
    paired = true;
    $('#pair').hidden = true;
    boot();
  } catch {
    toast('Still not paired. Open the pairing link from the Carapace app on this device.', true);
  }
});

// ---- conversations --------------------------------------------------------------------------

function newId() {
  const b = new Uint8Array(9);
  crypto.getRandomValues(b);
  return 'c' + Array.from(b, (x) => x.toString(36).padStart(2, '0')).join('').slice(0, 14);
}

function hydrate(c) {
  c.live = newLive();
  c.sessions = c.sessions ?? (c.sessionId ? [c.sessionId] : []);
  c.queue = c.queue ?? [];
  for (const t of c.turns) { t.partial = null; t.pending = false; t.items = t.items ?? []; }
  return c;
}

let saveTimer = null;
function saveSoon() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(saveNow, 800);
}
function saveNow() {
  clearTimeout(saveTimer);
  const c = state.conv;
  if (!c || (!c.turns.length && !c.sessionId)) return;
  c.queue = state.queue.items.map((i) => ({ id: i.id, text: i.text }));
  if (store.prefs().last !== c.id) store.setPrefs({ ...store.prefs(), last: c.id });
  if (!store.save(c) && !c.warnedQuota) {
    c.warnedQuota = true;
    toast('This browser’s storage is full: the conversation isn’t being saved.', true);
  }
  renderList();
}

function closeSocket() {
  if (state.socket) { state.socket.close(); state.socket = null; }
  setConn(null);
}

function openConversation(id) {
  if (state.conv && state.conv.id === id) { closeSidebar(); return; }
  saveNow();
  closeSocket();
  const stored = id ? store.load(id) : null;
  const c = stored ? hydrate(stored) : newConversation(newId());
  state.conv = c;
  state.queue = Q.initial(c.queue);
  if (c.queue.length) state.queue = { ...state.queue, paused: true };
  state.resumeArmed = false;
  state.note = null;
  state.open = new Set();
  state.renderedKeys = [];
  state.renderedSig = [];
  turnsEl.replaceChildren();
  store.setPrefs({ ...store.prefs(), last: stored ? c.id : null });
  files.setSession(c.sessionId, c.expired);
  if (c.sessionId && !c.expired) connect(c);
  renderAll();
  scrollToBottom(true);
  closeSidebar();
  if (!coarse) promptEl.focus();
}

/** A session the server has but this browser has no conversation for (e.g. storage cleared). */
function adoptSession(s) {
  saveNow();
  closeSocket();
  const c = newConversation(newId());
  c.sessionId = s.id;
  c.sessions = [s.id];
  c.title = s.title ?? '';
  state.conv = c;
  state.queue = Q.initial();
  state.renderedKeys = [];
  state.renderedSig = [];
  turnsEl.replaceChildren();
  files.setSession(s.id, false);
  connect(c);
  saveNow();
  renderAll();
  closeSidebar();
}

function connect(c) {
  const sid = c.sessionId;
  closeSocket();
  state.socket = new SessionSocket(sid, {
    onHello: (m) => {
      if (state.conv !== c || c.sessionId !== sid) return;
      handleEffects(c, applyHello(c, sid, m));
      // The queue follows what the server says now.
      queueStep(Q.onStatus(state.queue, m.session?.status === 'idle' ? 'idle' : 'running'));
      scheduleRender();
    },
    onEvent: (m) => {
      if (state.conv !== c || c.sessionId !== sid) return;
      const before = c.lastSeq;
      const replaying = c.live?.replayLeft > 0;
      const effects = apply(c, sid, m);
      const fresh = typeof m.seq !== 'number' || c.lastSeq !== before;
      // A turn stopped (or given up as busy) before any output: its prompt goes back, and what waits stays.
      const back = fresh && !replaying && m.type === 'status' && m.status === 'idle' ? retraction(c) : null;
      if (back) state.queue = Q.retracted(state.queue);
      if (fresh && m.type === 'status') queueStep(Q.onStatus(state.queue, m.status));
      handleEffects(c, effects);
      if (back) takeBack(c, back);
      else if (fresh) { scheduleRender(); saveSoon(); }
    },
    onGone: () => { if (state.conv === c) expire(c); },
    onState: (s) => { if (state.conv === c) setConn(s); },
  });
}

function handleEffects(c, effects) {
  for (const e of effects) {
    if (e === 'files') refreshFilesSoon();
    else if (e === 'redraw') { /* a finished turn changed: its rev moved, renderTurns sees it */ }
    else if (e === 'idle') { refreshFilesSoon(200); relinkPathsSoon(); saveNow(); loadUsageSoon(); }
    else if (e === 'expired') expire(c);
    else if (e === 'usage') renderUsage();
    // (The page sends prompts over REST; a socket refusal for maintenance or usage gets the same words.)
    else if (e?.type === 'rejected' && e.code === 'maintenance') toast(Q.MAINTENANCE_NOTE);
    else if (e?.type === 'rejected' && (e.code === 'usage_limit' || e.code === 'plan_limit')) toast(e.message, true);
    else if (e?.type === 'rejected') toast(`Refused: ${e.message}`, true);
  }
}

let filesTimer = null;
function refreshFilesSoon(ms = 600) {
  clearTimeout(filesTimer);
  filesTimer = setTimeout(() => files.refresh(), ms);
}

// A turn has ended: the paths in the conversation are looked up again (it may have made files).
let linkTimer = null;
function relinkPathsSoon() {
  clearTimeout(linkTimer);
  linkTimer = setTimeout(() => { files.forgetListings(); files.linkPaths([...turnsEl.children]); }, 300);
}

/** The session is gone (deleted after idling, or by the storage cap). */
function expire(c) {
  if (!c) return;
  c.expired = true; // (the reducer may have set it already)
  if (state.serverSessions) state.serverSessions = state.serverSessions.filter((s) => s.id !== c.sessionId);
  c.live.status = 'idle';
  for (const t of c.turns) if (!t.done && !t.pending) t.done = true;
  if (state.conv === c) {
    closeSocket();
    setConn('gone');
    queueStep(Q.onStatus(state.queue, 'deleted'));
    files.setSession(c.sessionId, true);
  }
  saveNow();
  renderAll();
}

// ---- sending ----------------------------------------------------------------------------------

/** The conversation's live session, creating one (a resume, if it has history) if needed. */
async function ensureSession(c) {
  if (c.sessionId && !c.expired && !(c.modelOff && state.resumeArmed)) return c.sessionId;
  // A new conversation: the pickers' choice. A resumed one: its own choice if still allowed,
  // else the defaults.
  const resuming = c.turns.some((t) => !t.pending);
  const choice = resuming ? pickChoice(state.models, c.modelOff ? null : { model: c.model, effort: c.effort })
    : pickChoice(state.models, { model: c.model, effort: c.effort });
  // A resumed conversation keeps its title (the server's would come from the first prompt,
  // which starts with the old transcript).
  let s;
  try {
    s = await api.createSession(c.title, choice?.model, choice?.effort);
  } catch (e) {
    if (e.code === 'model_not_allowed') loadModels(); // the owner changed the list since
    throw e;
  }
  c.model = s.model ?? null;
  c.effort = s.effort ?? null;
  c.modelName = findModel(state.models, s.model)?.displayName ?? c.modelName;
  c.modelOff = false;
  if (c.turns.some((t) => !t.pending)) c.needsContext = true;
  c.sessionId = s.id;
  c.sessions = [...(c.sessions ?? []), s.id];
  c.expired = false;
  c.lastSeq = 0;
  c.seqSid = s.id;
  c.live = newLive();
  state.resumeArmed = false;
  if (state.conv === c) {
    files.setSession(s.id, false);
    connect(c);
  }
  saveNow();
  renderAll();
  return s.id;
}

function queueStep(r) {
  state.queue = r.state;
  for (const a of r.actions) {
    if (a.send != null) sendPrompt(a.send);
    if (a.interrupt) interrupt();
  }
  // Held (maintenance or usage): a retry is scheduled unless a try is on its way; not held: none.
  if (state.queue.held && state.queue.inflight == null) scheduleRetry();
  else if (!state.queue.held) retryNow();
  renderQueue();
  renderStatus();
}

// While the server refuses prompts for maintenance (a Linux system reinstall: ~20 minutes), the
// refused prompt is retried with backoff; its answer is the status check. For usage (this
// browser's share used up, or the plan at its limit), just after the window resets and at least
// every 5 minutes (U.holdRetryMs).
let retryTimer = null;
let retries = 0;
function scheduleRetry() {
  if (retryTimer) return;
  const ms = state.queue.held === 'usage' ? U.holdRetryMs(state.hold?.code, state.usage, Date.now()) : Q.retryDelay(retries);
  retryTimer = setTimeout(() => {
    retryTimer = null;
    retries++;
    if (state.queue.held) queueStep(Q.retry(state.queue));
  }, ms);
}
/** Drops the retry timer ("Try now" sends at once; a prompt accepted needs none). */
function retryNow() {
  clearTimeout(retryTimer);
  retryTimer = null;
}

async function sendPrompt(text) {
  const c = state.conv;
  let sid;
  try {
    sid = await ensureSession(c);
  } catch (e) {
    toast(`Couldn’t start a session: ${e.message}`, true);
    if (state.conv === c) queueStep(Q.onSendResult(state.queue, text, 'failed'));
    return;
  }
  const withContext = !!c.needsContext;
  const full = withContext ? buildResumePrompt(c, text) : text;
  const pending = addPendingTurn(c, sid, text, withContext);
  scheduleRender();
  scrollToBottom(true);
  try {
    await api.prompt(sid, full);
    retries = 0;
    state.hold = null;
    state.lastHold = null;
    if (withContext) c.needsContext = false;
    if (state.conv === c) queueStep(Q.onSendResult(state.queue, text, 'ok'));
    saveSoon();
  } catch (e) {
    if (e.code === 'slash_command') {
      // Shown on the message itself; the queue moves on.
      pending.pending = false;
      pending.refused = true;
      pending.done = true;
      pending.items.push({ k: 'error', text: SLASH_MESSAGE });
      scheduleRender();
      if (state.conv === c) queueStep(Q.onSendResult(state.queue, text, 'ok'));
      return;
    }
    removePendingTurn(c, pending);
    scheduleRender();
    if (state.conv !== c) return;
    // The phone out of reach while it was refusing for maintenance (the app restarted mid-reinstall):
    // still maintenance, so the prompt keeps waiting instead of going on hold. (Likewise for usage.)
    if (e.code === 'usage_limit' || e.code === 'plan_limit' || (e.status === 0 && retries > 0 && state.lastHold === 'usage')) {
      if (e.code) state.hold = { code: e.code };
      if (e.data?.usage) state.usage = e.data.usage;
      state.lastHold = 'usage';
      queueStep(Q.onSendResult(state.queue, text, 'usage'));
      renderUsage();
    } else if (e.code === 'maintenance' || (e.status === 0 && retries > 0)) {
      state.lastHold = 'maintenance';
      queueStep(Q.onSendResult(state.queue, text, 'maintenance'));
    } else if (e.code === 'model_disabled') {
      c.modelOff = true;
      queueStep(Q.onSendResult(state.queue, text, 'failed'));
      renderAll();
      toast(e.message, true);
    } else if (e.status === 409) {
      queueStep(Q.onSendResult(state.queue, text, 'busy'));
    } else if (e.status === 404) {
      queueStep(Q.onSendResult(state.queue, text, 'failed'));
      expire(c);
    } else {
      queueStep(Q.onSendResult(state.queue, text, 'failed'));
      toast(`Couldn’t send: ${e.message}`, true);
    }
  }
}

/**
 * A turn stopped or given up as busy before the agent said anything goes
 * back into the composer. The conversation's first turn starts it over: the new-conversation
 * screen with its pickers (another model can be picked), without the empty session (deleted, so
 * nothing lingers in the sidebar; a prompt sent with files gets them back, as its uploads went with
 * it). A later turn just leaves the conversation; the agent's own history still has the prompt.
 */
function takeBack(c, r) {
  if (state.conv !== c) return;
  let text = r.text;
  if (r.first) {
    const sid = c.sessionId;
    closeSocket();
    store.remove(c.id);
    if (sid) api.deleteSession(sid).catch(() => { /* the reaper deletes it anyway */ });
    if (state.serverSessions) state.serverSessions = state.serverSessions.filter((s) => s.id !== sid);
    const fresh = newConversation(newId());
    fresh.model = c.model;
    fresh.effort = c.effort;
    const waiting = state.queue.items;
    state.conv = fresh;
    state.queue = { ...Q.initial(waiting), paused: waiting.length > 0 };
    state.resumeArmed = false;
    state.open = new Set();
    state.renderedKeys = [];
    state.renderedSig = [];
    turnsEl.replaceChildren();
    store.setPrefs({ ...store.prefs(), last: null });
    files.setSession(null, false);
    const sent = state.sentFiles;
    if (sent && sent.text === r.text && !state.attachments.length) {
      text = sent.typed;
      state.attachments = sent.atts.map((a) => ({ ...a, progress: 0 }));
    }
  } else {
    retract(c, r.turn);
    saveNow();
  }
  state.sentFiles = null;
  const typed = promptEl.value.trim();
  promptEl.value = typed ? `${text}\n\n${typed}` : text;
  state.note = r.note;
  autosize();
  renderAll();
  if (!coarse) promptEl.focus();
}

/** The Stop button / Esc: the turn is marked, so one stopped before any output goes back into the composer. */
function stopTurn() {
  const t = state.conv?.turns.at(-1);
  if (t && !t.done) t.stopped = true;
  queueStep(Q.stop(state.queue));
}

async function interrupt() {
  const c = state.conv;
  if (!c?.sessionId || c.expired) return;
  if (!state.socket?.send({ type: 'interrupt' })) {
    try { await api.interrupt(c.sessionId); } catch (e) { toast(`Couldn’t interrupt: ${e.message}`, true); }
  }
}

async function submit() {
  await booted;
  const c = state.conv;
  let text = promptEl.value;
  const atts = state.attachments.filter((a) => !a.error);
  if (!text.trim() && !atts.length) return;
  if (state.busyUploading) return;
  if (slashCommand(text)) {
    // The server would refuse it: say so here and keep the text for editing.
    state.note = `${SLASH_MESSAGE} To start a message with a path, put a word before it.`;
    renderComposer();
    return;
  }
  if (!c.sessionId && !c.turns.length && state.models && !state.models.models.length) return;
  if (atts.length) {
    state.busyUploading = true;
    renderComposer();
    try {
      const sid = await ensureSession(c);
      const names = await uniqueNames(sid, atts.map((a) => a.name));
      atts.forEach((a, i) => { a.file.uploadName = names[i]; });
      const saved = await api.upload(sid, 'uploads', atts.map((a) => a.file), (p) => {
        for (const a of atts) a.progress = p;
        renderAttachments();
      });
      const paths = saved.map((f) => `/work/${f.path}`);
      const typed = text;
      text = `${text.trim()}\n\nAttached files: ${paths.join(', ')}`.trim();
      state.sentFiles = { text, typed, atts };
      state.attachments = [];
      refreshFilesSoon(100);
    } catch (e) {
      for (const a of atts) a.progress = 0;
      toast(`Upload failed: ${e.message}`, true);
      state.busyUploading = false;
      renderAttachments();
      renderComposer();
      return;
    }
    state.busyUploading = false;
  }
  promptEl.value = '';
  autosize();
  renderAttachments();
  queueStep(Q.submit(state.queue, text));
  renderComposer();
}

/** Names that don't overwrite earlier uploads in /work/uploads. */
async function uniqueNames(sid, names) {
  let existing = new Set();
  try { existing = new Set(((await api.list(sid, 'uploads')).entries ?? []).map((e) => e.name)); } catch { /* none yet */ }
  return names.map((n) => {
    let name = n;
    const dot = n.lastIndexOf('.');
    const stem = dot > 0 ? n.slice(0, dot) : n;
    const ext = dot > 0 ? n.slice(dot) : '';
    for (let i = 2; existing.has(name); i++) name = `${stem}-${i}${ext}`;
    existing.add(name);
    return name;
  });
}

// ---- attachments ------------------------------------------------------------------------------

function addFiles(list) {
  for (const f of list) {
    if (!f || f.size == null) continue;
    let name = (f.name || 'file').replace(/[\\/]/g, '_').replace(/^\.+/, '_');
    if (/^image\.(png|jpe?g|gif|webp)$/i.test(name)) {
      // Pasted images all arrive as "image.png".
      const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
      name = `pasted-${stamp}${name.slice(5)}`;
    }
    state.attachments.push({ file: f, name, size: f.size, progress: 0 });
  }
  renderAttachments();
  renderComposer();
}

function renderAttachments() {
  const box = $('#attachments');
  box.replaceChildren();
  state.attachments.forEach((a, i) => {
    const bar = el('span', { class: 'att-bar' });
    bar.style.width = `${Math.round(a.progress * 100)}%`;
    box.append(el('span', { class: 'att' }, el('span', { class: 'att-name', text: a.name, title: a.name }),
      el('span', { class: 'att-size', text: fmtBytes(a.size) }),
      el('button', { class: 'icon-btn', type: 'button', 'aria-label': `Remove ${a.name}`, disabled: state.busyUploading,
        onclick: () => { state.attachments.splice(i, 1); renderAttachments(); renderComposer(); } }, icon('x')),
      bar));
  });
}

$('#attach-btn').addEventListener('click', () => $('#file-input').click());
$('#file-input').addEventListener('change', (e) => { addFiles([...e.target.files]); e.target.value = ''; });
promptEl.addEventListener('paste', (e) => {
  const fl = [...(e.clipboardData?.files ?? [])];
  if (fl.length) {
    addFiles(fl);
    if (!e.clipboardData.getData('text/plain')) e.preventDefault();
  }
});
let dragDepth = 0;
const chatEl = $('#chat');
const hasFiles = (e) => [...(e.dataTransfer?.types ?? [])].includes('Files');
chatEl.addEventListener('dragenter', (e) => { if (!hasFiles(e)) return; e.preventDefault(); dragDepth++; $('#drop-overlay').hidden = false; });
chatEl.addEventListener('dragover', (e) => { if (hasFiles(e)) e.preventDefault(); });
chatEl.addEventListener('dragleave', () => { dragDepth = Math.max(0, dragDepth - 1); if (!dragDepth) $('#drop-overlay').hidden = true; });
chatEl.addEventListener('drop', (e) => {
  if (!hasFiles(e)) return;
  e.preventDefault();
  dragDepth = 0;
  $('#drop-overlay').hidden = true;
  addFiles([...e.dataTransfer.files]);
});

// ---- composer -------------------------------------------------------------------------------

function autosize() {
  promptEl.style.height = 'auto';
  promptEl.style.height = `${Math.min(promptEl.scrollHeight, window.innerHeight * 0.4)}px`;
}

promptEl.addEventListener('input', () => {
  autosize();
  if (state.note && !slashCommand(promptEl.value)) state.note = null;
  renderComposer();
});
promptEl.addEventListener('keydown', (e) => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && !coarse) {
    e.preventDefault();
    submit();
  }
});
$('#composer').addEventListener('submit', (e) => { e.preventDefault(); submit(); });
stopBtn.addEventListener('click', stopTurn);
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Escape' || e.defaultPrevented) return;
  if (app.classList.contains('side-open')) { closeSidebar(); return; }
  if (state.queue.turn !== 'idle' || state.queue.inflight != null) {
    e.preventDefault();
    stopTurn();
  }
});
$('#resume-btn').addEventListener('click', () => {
  state.resumeArmed = true;
  renderComposer();
  if (promptEl.value.trim() || state.attachments.length) submit();
  else promptEl.focus();
});

function renderComposer() {
  const c = state.conv;
  const running = state.queue.turn !== 'idle' || state.queue.inflight != null;
  stopBtn.hidden = !running || c?.expired;
  stopBtn.disabled = state.queue.turn === 'interrupting';
  stopBtn.lastChild.textContent = state.queue.turn === 'interrupting' ? 'Stopping…' : 'Stop';
  const hasInput = promptEl.value.trim() || state.attachments.length;
  sendBtn.disabled = !hasInput || state.busyUploading;
  sendBtn.setAttribute('aria-label', running ? 'Queue message' : 'Send');
  sendBtn.title = running ? 'Queue (sent when the current turn ends)' : 'Send';
  promptEl.placeholder = c?.expired ? 'Message (resumes in a new session)…' : running ? 'Queue a message…' : 'Message Claude…';
  const moveOn = !c?.expired && c?.modelOff;
  $('#expired').hidden = !c?.expired && !moveOn;
  if (moveOn) {
    const next = pickChoice(state.models);
    $('#expired-text').replaceChildren(el('strong', { text: `${choiceLabel(state.models, c.model, null, c.modelName)} has been turned off` }),
      ` for Carapace sessions, so this session can’t continue.${next ? ` A new session would use ${choiceLabel(state.models, next.model, next.effort)}.` : ' No model is enabled right now.'}`);
    $('#resume-btn').textContent = 'Continue in a new session';
  } else if (c?.expired) {
    $('#expired-text').replaceChildren(el('strong', { text: 'This session was deleted' }), ' after it sat idle; its files are gone. The conversation is saved in this browser.');
    $('#resume-btn').textContent = 'Resume in a new session';
  }
  $('#resume-hint').hidden = !state.resumeArmed;
  $('#resume-btn').hidden = state.resumeArmed;
  if (moveOn) promptEl.placeholder = state.resumeArmed ? 'Message (continues in a new session)…' : 'Message Claude…';
  const note = $('#composer-note');
  note.hidden = !state.note;
  note.textContent = state.note ?? '';
  renderPickers();
}

// ---- model and effort ---------------------------------------------------------------------

const modelBtn = $('#model-btn');
const modelMenu = $('#model-menu');
const effortSel = $('#effort-select');

/** Fetches the allowed models (at boot, on a new conversation, after a refusal). */
async function loadModels() {
  try {
    state.models = await api.models();
  } catch {
    return; // unknown: the server picks
  }
  renderPickers();
  renderHeader();
}

/** The pickers show only before a conversation's first prompt (then the choice is fixed). */
function renderPickers() {
  const c = state.conv;
  const list = state.models;
  const fresh = !!c && !c.sessionId && !c.turns.length;
  const none = fresh && !!list && !list.models.length;
  $('#no-models').hidden = !none;
  $('#pickers').hidden = !fresh || !list || none;
  if (none) sendBtn.disabled = true;
  if ($('#pickers').hidden) { closeModelMenu(); return; }
  const prefs = store.prefs();
  const choice = pickChoice(list, { model: c.model, effort: c.effort }, { model: prefs.model, effort: prefs.effort });
  c.model = choice.model;
  c.effort = choice.effort;
  const m = findModel(list, choice.model);
  modelBtn.textContent = m?.displayName ?? choice.model;
  const src = modelSource(choice.model);
  if (src) modelBtn.append(el('span', { class: 'src-tag', text: src }));
  modelBtn.dataset.value = choice.model;
  modelBtn.title = m?.description ? `Model: ${m.description}` : 'Model for this conversation';
  modelBtn.setAttribute('aria-label', `Model: ${m?.displayName ?? choice.model}${src ? ` (${src})` : ''}`);
  if (!modelMenu.hidden) renderModelMenu();
  const efforts = m?.supportsEffort ? m.efforts : [];
  effortSel.hidden = !efforts.length;
  effortSel.parentElement.hidden = !efforts.length;
  effortSel.replaceChildren(...highestFirst(efforts).map((e) => el('option', { value: e, text: `${effortLabel(e)} effort` })));
  if (choice.effort) effortSel.value = choice.effort;
}

function pick(model, effort) {
  const c = state.conv;
  if (!c || c.sessionId) return;
  const m = findModel(state.models, model);
  c.model = m?.value ?? null;
  c.effort = m ? (effort && m.efforts.includes(effort) ? effort : m.defaultEffort) : null;
  c.modelName = m?.displayName ?? null;
  store.setPrefs({ ...store.prefs(), model: c.model, effort: c.effort });
  renderPickers();
}
// The model menu: the current models, then "Older models" (when the owner allows them and the
// account can use some), a disclosure that opens a nested list grouped by family. A popover of
// plain buttons (not a native <select>, which can't nest), the same on phones and desktops.
let olderOpen = false;
function renderModelMenu() {
  const c = state.conv;
  const { current, older } = pickerGroups(state.models);
  const item = (x, cls = 'mm-item') => el('button', {
    type: 'button', class: cls, 'data-value': x.value, 'aria-pressed': String(x.value === c?.model), title: x.description || null,
    onclick: () => { closeModelMenu(true); pick(x.value, null); },
  }, x.displayName, ...(modelSource(x.value) ? [el('span', { class: 'src-tag', text: modelSource(x.value) })] : []));
  const kids = current.map((x) => item(x));
  if (older.length) {
    kids.push(el('button', {
      type: 'button', id: 'mm-older-btn', class: 'mm-item mm-sub', 'aria-expanded': String(olderOpen), 'aria-controls': 'mm-older',
      onclick: () => { olderOpen = !olderOpen; renderModelMenu(); $('#mm-older-btn')?.focus(); },
    }, 'Older models'));
    if (olderOpen) {
      kids.push(el('div', { id: 'mm-older', class: 'mm-older', role: 'group', 'aria-label': 'Older models' },
        ...older.map((g) => el('div', { class: 'mm-group', role: 'group', 'aria-label': g.title },
          el('div', { class: 'mm-group-label', 'aria-hidden': 'true', text: g.title }),
          ...g.models.map((x) => item(x, 'mm-item mm-nested'))))));
    }
  }
  modelMenu.replaceChildren(...kids);
}
function openModelMenu() {
  olderOpen = !!findModel(state.models, state.conv?.model)?.legacy;
  renderModelMenu();
  modelMenu.hidden = false;
  modelBtn.setAttribute('aria-expanded', 'true');
  (modelMenu.querySelector('[aria-pressed="true"]') ?? modelMenu.querySelector('button'))?.focus();
}
function closeModelMenu(focusBtn = false) {
  if (modelMenu.hidden) return;
  modelMenu.hidden = true;
  modelBtn.setAttribute('aria-expanded', 'false');
  if (focusBtn) modelBtn.focus();
}
modelBtn.addEventListener('click', () => (modelMenu.hidden ? openModelMenu() : closeModelMenu()));
modelMenu.addEventListener('keydown', (e) => {
  const items = [...modelMenu.querySelectorAll('button')];
  const i = items.indexOf(document.activeElement);
  if (e.key === 'Escape') { e.preventDefault(); closeModelMenu(true); }
  else if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault();
    items[(i + (e.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length]?.focus();
  } else if (e.key === 'Tab' && ((e.shiftKey && i === 0) || (!e.shiftKey && i === items.length - 1))) closeModelMenu();
});
document.addEventListener('pointerdown', (e) => { if (!modelMenu.hidden && !e.target.closest('.model-pick')) closeModelMenu(); });
effortSel.addEventListener('change', () => pick(state.conv?.model, effortSel.value));

// ---- rendering --------------------------------------------------------------------------------

let renderQueued = false;
function scheduleRender() {
  if (renderQueued) return;
  renderQueued = true;
  requestAnimationFrame(() => { renderQueued = false; renderTurns(); renderStatus(); renderHeader(); renderComposer(); renderUsage(); });
}

function renderAll() {
  renderTurns(true);
  renderQueue();
  renderStatus();
  renderHeader();
  renderComposer();
  renderAttachments();
  renderList();
  renderUsage();
}

const turnKey = (t, i) => (t.n != null ? `${t.sid}:${t.n}` : `pending:${i}`);

/** Re-renders turns that may have changed: new ones and the last (live) one. */
function renderTurns(full = false) {
  const c = state.conv;
  const atBottom = stick || nearBottom();
  $('#empty').hidden = !!c?.turns.length;
  if (!c) return;
  if (full) { turnsEl.replaceChildren(); state.renderedKeys = []; state.renderedSig = []; }
  const keys = c.turns.map(turnKey);
  // Re-render from the first turn whose key changed (a refused pending prompt disappears) or
  // that wasn't finished when it was last rendered (it may have changed since).
  let from = 0;
  const sigs = c.turns.map((t) => (t.done ? `d${t.rev ?? 0}` : null));
  while (from < keys.length && from < state.renderedKeys.length && keys[from] === state.renderedKeys[from] && sigs[from] && sigs[from] === state.renderedSig[from]) from++;
  while (turnsEl.children.length > from) turnsEl.lastChild.remove();
  const ctx = { open: state.open, onOpenFile: openFile };
  const fresh = [];
  for (let i = from; i < c.turns.length; i++) {
    const t = c.turns[i];
    const prev = c.turns[i - 1];
    fresh.push(turnsEl.appendChild(renderTurn(t, keys[i], { ...ctx, divider: !!prev && prev.sid !== t.sid })));
  }
  if (fresh.length) files.linkPaths(fresh);
  state.renderedKeys = keys;
  state.renderedSig = sigs;
  if (atBottom) scrollToBottom();
}

// Stay at the bottom while the user is there, also when the panes below change size (the
// queue, the expired banner, the on-screen keyboard).
let stick = true;
messagesEl.addEventListener('scroll', () => { stick = nearBottom(); }, { passive: true });
new ResizeObserver(() => { if (stick) messagesEl.scrollTop = messagesEl.scrollHeight; }).observe(messagesEl);

function nearBottom() {
  return messagesEl.scrollHeight - messagesEl.scrollTop - messagesEl.clientHeight < 80;
}
function scrollToBottom(force = false) {
  if (force || stick || nearBottom()) { messagesEl.scrollTop = messagesEl.scrollHeight; stick = true; }
}

function renderQueue() {
  const q = state.queue;
  queueEl.hidden = q.items.length === 0;
  if (!q.items.length) { queueEl.replaceChildren(); return; }
  const running = q.turn !== 'idle' || q.inflight != null;
  const inner = el('div', { class: 'queue-inner' });
  if (q.held === 'maintenance') inner.append(el('p', { class: 'queue-held queue-maintenance', role: 'status', text: Q.MAINTENANCE_NOTE }));
  if (q.held === 'usage') inner.append(el('p', { class: 'queue-held queue-usage', role: 'status', text: U.holdNote(state.hold?.code, state.usage, Date.now(), fmtTime) }));
  const when = q.held === 'maintenance' ? 'sent when the phone is ready' : q.held === 'usage' ? 'sent when the usage frees up' : 'sent when the current turn ends';
  const head = el('div', { class: 'queue-head' },
    el('span', { class: 'grow', text: q.paused && !q.held ? `${q.items.length} queued, on hold (you pressed Stop)` : `${q.items.length} queued: ${when}` }));
  if (q.paused) head.append(el('button', { class: 'btn btn-small', type: 'button', onclick: () => queueStep(Q.resume(state.queue)) }, 'Resume queue'));
  inner.append(head);
  for (const item of q.items) {
    const box = el('div', { class: `queued${q.sendNow === item.id && !q.held ? ' armed' : ''}` });
    if (item.editing) {
      const ta = el('textarea', { 'aria-label': 'Edit queued message' });
      ta.value = item.text;
      const saveEdit = () => { item.editing = false; queueStep(Q.edit(state.queue, item.id, ta.value.trim() ? ta.value : item.text)); };
      ta.addEventListener('keydown', (e) => {
        if (e.key === 'Enter' && !e.shiftKey && !coarse) { e.preventDefault(); saveEdit(); }
        if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); item.editing = false; renderQueue(); }
      });
      box.append(ta, el('div', { class: 'queued-actions' },
        el('button', { class: 'btn btn-small', type: 'button', onclick: saveEdit }, 'Save'),
        el('button', { class: 'btn-link', type: 'button', onclick: () => { item.editing = false; renderQueue(); } }, 'Cancel')));
      queueMicrotask(() => ta.focus());
    } else {
      box.append(el('div', { class: 'queued-text', text: item.text }));
      const waiting = q.sendNow === item.id && !q.held;
      const nowLabel = q.held && !running ? 'Try now' : waiting ? 'Sending after the interrupt…' : running ? 'Interrupt and send now' : 'Send now';
      box.append(el('div', { class: 'queued-actions' },
        el('button', { class: 'btn-link send-now', type: 'button', disabled: waiting, onclick: () => { if (q.held) retryNow(); queueStep(Q.sendNow(state.queue, item.id)); } }, nowLabel),
        el('button', { class: 'btn-link', type: 'button', onclick: () => { item.editing = true; renderQueue(); } }, 'Edit'),
        el('button', { class: 'btn-link', type: 'button', onclick: () => queueStep(Q.remove(state.queue, item.id)) }, 'Remove')));
    }
    inner.append(box);
  }
  queueEl.replaceChildren(inner);
  saveSoon();
}

let tick = null;
function renderStatus() {
  const c = state.conv;
  const live = c?.live;
  // Between turns with sub-agents in the background the line holds a Stop button: it's left as
  // is while it says the same (re-created on every event, a click could land between two copies).
  const n = live?.background?.length ?? 0;
  const bgKey = c && !c.expired && live?.status === 'idle' && state.queue.inflight == null && n
    ? `bg:${n}:${live.background[0]?.description ?? ''}:${live.rateLimit?.status ?? ''}` : null;
  if (bgKey && statusEl.dataset.key === bgKey) return;
  statusEl.dataset.key = bgKey ?? '';
  statusEl.replaceChildren();
  clearInterval(tick);
  tick = null;
  if (!c || c.expired || !live) return;
  const q = state.queue;
  const spin = () => el('span', { class: 'spinner', 'aria-hidden': 'true' });
  const active = c.turns.at(-1);
  if (q.inflight != null && live.status === 'idle') { statusEl.append(spin(), el('span', { text: 'Sending…' })); return; }
  switch (live.status) {
    case 'queued': {
      const qq = live.queue;
      const why = !qq ? 'Waiting to start…'
        : qq.reason === 'memory' ? 'Waiting for free memory on the phone…'
          : `Waiting for a free slot (position ${qq.position ?? '?'})…`;
      statusEl.append(spin(), el('span', { text: why }));
      break;
    }
    case 'running': {
      const label = el('span');
      // The memory guard's pause and the wait for an execution slot come before "working"
      // (android/README.md → the session WebSocket: exec, memory).
      const what = () => live.paused ? 'Paused: the phone is low on memory; it continues when memory frees up'
        : live.compacting ? 'Compacting the conversation (Claude Code summarizes it to make room)'
        : live.retry ? `Retrying${live.retry.attempt ? ` (attempt ${live.retry.attempt})` : ''}${live.retry.at > Date.now() ? ` in ${Math.ceil((live.retry.at - Date.now()) / 1000)} s` : ''}${live.retry.error ? `: ${live.retry.error}` : ''}`
        : live.exec ? `Waiting for a free slot to run a command${live.exec.position ? ` (position ${live.exec.position})` : ''}`
          : active?.unprompted ? 'Claude is taking up a background sub-agent’s report'
            : live.started ? 'Claude is working' : live.process === 'resumed' ? 'Resuming Claude Code' : 'Starting Claude Code';
      const update = () => {
        const secs = active?.t0 ? fmtDuration(Date.now() - active.t0) : '';
        label.textContent = what() + (secs ? ` · ${secs}` : '');
      };
      update();
      tick = setInterval(update, 1000);
      statusEl.append(live.paused ? el('span', { class: 'pause-mark', 'aria-hidden': 'true', text: '❚❚' }) : spin(), label);
      break;
    }
    case 'interrupting': statusEl.append(spin(), el('span', { text: 'Stopping…' })); break;
    default: {
      // Between turns: sub-agents still working in the background. Messages go
      // to Claude as usual meanwhile; their reports come as turns of their own. Stop ends them.
      if (n) {
        const one = live.background[0]?.description;
        statusEl.append(spin(), el('span', { class: 'bg-status', text: n === 1
          ? `A sub-agent is working in the background${one ? `: ${one}` : ''}`
          : `${n} sub-agents are working in the background` }),
        el('button', { class: 'btn-link bg-stop', type: 'button', title: 'Stop the background sub-agents (Claude Code restarts at the next message)',
          onclick: async () => { if (await confirmDialog(n === 1 ? 'Stop the background sub-agent?' : `Stop the ${n} background sub-agents?`, { ok: 'Stop', danger: true })) interrupt(); } }, 'Stop'));
      }
      break;
    }
  }
  messagesEl.setAttribute('aria-busy', String(live.status !== 'idle' || !!live.background?.length));
}

function renderHeader() {
  const c = state.conv;
  const chip = $('#conv-model');
  const fixed = !!c?.model && (!!c.sessionId || c.turns.length > 0);
  chip.hidden = !fixed;
  // After the first prompt a phone's top bar has no room for the name next to the badge.
  $('#app').classList.toggle('conv-started', fixed);
  if (fixed) {
    chip.textContent = choiceLabel(state.models, c.model, c.effort, c.modelName);
    chip.classList.toggle('off', !!c.modelOff && !c.expired);
    chip.title = c.modelOff && !c.expired ? 'This model has been turned off for Carapace sessions'
      : `Model and effort of this conversation (chosen before its first message)`;
  }
  const running = c && !c.expired && (c.live?.status !== 'idle' || !!c.live?.background?.length);
  document.title = `${running ? '● ' : ''}${c?.title ? `${c.title} · ` : ''}Carapace`;
}

// ---- usage and context ------------------------------------------------------

/** "21:30" today, "Mon 07:00" another day. */
function fmtTime(ms) {
  const d = new Date(ms);
  const time = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  return d.toDateString() === new Date().toDateString() ? time : `${d.toLocaleDateString([], { weekday: 'short' })} ${time}`;
}

let usageTimer = null;
async function loadUsage() {
  try {
    state.usage = await api.usage();
  } catch {
    return; // unknown: shown as before
  }
  renderUsage();
  if (state.queue.held === 'usage') renderQueue();
}
function loadUsageSoon() {
  clearTimeout(usageTimer);
  usageTimer = setTimeout(loadUsage, 400);
}

// On a phone the top bar has no room: the meters go into the composer bar (after the pickers,
// which hide them before the first message).
const phoneMq = matchMedia('(max-width: 760px)');
function placeMeters() {
  const m = $('#meters');
  if (phoneMq.matches) $('#pickers').after(m);
  else $('#conv-model').after(m);
}
phoneMq.addEventListener('change', placeMeters);
placeMeters();

const usageMeter = $('#usage-meter');
function renderUsage() {
  const c = state.conv;
  const ctx = U.contextView(c?.context);
  const ctxEl = $('#conv-ctx');
  ctxEl.hidden = !ctx;
  if (ctx) {
    ctxEl.textContent = ctx.text;
    ctxEl.dataset.level = ctx.level;
    ctxEl.title = ctx.line;
  }
  const now = Date.now();
  if (!PLAN_USAGE) {
    // No plan windows (OpenCarapace): the conversation's tokens.
    const tv = U.tokensView(c);
    usageMeter.hidden = !tv;
    if (!tv) return;
    usageMeter.replaceChildren(el('span', { class: 'u-text', 'aria-hidden': 'true', text: tv.text }));
    usageMeter.dataset.level = 'ok';
    usageMeter.title = tv.line;
    usageMeter.setAttribute('aria-label', tv.line);
    return;
  }
  const u = U.merge(state.usage, c?.live?.plan);
  const v = U.usageView(u, now, fmtTime);
  usageMeter.hidden = !v;
  if (!v) return;
  // One figure: the part of this device's allowance used, a small bar, when it
  // resets. Nothing happens on a click; the sentences are its label and tooltip.
  const fill = el('span', { class: 'u-fill' });
  fill.style.width = `${Math.max(v.used > 0 ? 4 : 0, Math.min(100, v.used))}%`;
  usageMeter.replaceChildren(el('span', { class: 'u-bar', 'aria-hidden': 'true' }, fill), el('span', { class: 'u-text', 'aria-hidden': 'true', text: v.text }));
  usageMeter.dataset.level = v.level;
  usageMeter.title = v.lines.join(' ');
  usageMeter.setAttribute('aria-label', `Usage: ${v.lines.join(' ')}`);
}
// "resets in …" counts down: redrawn every 30 s while visible (and the held note with it).
setInterval(() => {
  if (document.visibilityState !== 'visible') return;
  renderUsage();
  if (state.queue.held === 'usage') renderQueue();
}, 30_000);

function setConn(s) {
  connEl.dataset.state = s ?? '';
  connEl.textContent = s === 'open' ? 'connected' : s === 'connecting' ? 'connecting…' : s === 'closed' ? 'reconnecting…' : s === 'gone' ? 'session ended' : '';
  connEl.title = connEl.textContent;
}

// ---- sidebar ------------------------------------------------------------------------------

function renderList() {
  const nav = $('#conv-list');
  nav.replaceChildren();
  const list = store.list();
  const cur = state.conv?.id;
  const known = new Set(list.map((e) => e.sessionId).filter(Boolean));
  for (const id of state.conv?.sessions ?? []) known.add(id);
  const items = list.slice();
  if (state.conv && !items.some((e) => e.id === cur) && state.conv.turns.length) {
    items.unshift({ id: cur, title: state.conv.title, updated: state.conv.updated, sessionId: state.conv.sessionId, expired: state.conv.expired });
  }
  if (!items.length) nav.append(el('p', { class: 'storage-info', text: 'No saved conversations yet.' }));
  for (const e of items) {
    const isCur = e.id === cur;
    const running = isCur && (state.conv?.live?.status !== 'idle' || !!state.conv?.live?.background?.length) && !state.conv?.expired;
    const srv = state.serverSessions?.find((s) => s.id === e.sessionId);
    const meta = el('span', { class: 'conv-meta' }, el('span', { text: fmtAgo(e.updated) }));
    if (running || srv?.status === 'running' || srv?.status === 'queued') meta.append(el('span', { class: 'badge badge-run', text: 'working' }));
    if (e.expired) meta.append(el('span', { class: 'badge badge-exp', text: 'files gone' }));
    nav.append(el('div', { class: 'conv-item', 'aria-current': isCur ? 'true' : 'false' },
      el('button', { class: 'conv-open', type: 'button', onclick: () => openConversation(e.id) },
        el('span', { class: 'conv-name', text: e.title || 'Untitled' }), meta),
      el('button', { class: 'icon-btn conv-del', type: 'button', 'aria-label': `Delete “${e.title || 'Untitled'}”`, title: 'Delete', onclick: () => deleteConversation(e) }, icon('trash'))));
  }
  const orphans = (state.serverSessions ?? []).filter((s) => !known.has(s.id));
  if (orphans.length) {
    nav.append(el('h2', { class: 'conv-group', text: 'Other sessions on the phone' }));
    for (const s of orphans) {
      nav.append(el('div', { class: 'conv-item' },
        el('button', { class: 'conv-open', type: 'button', title: 'Not saved in this browser: opens its latest turn', onclick: () => adoptSession(s) },
          el('span', { class: 'conv-name', text: s.title || s.id }),
          el('span', { class: 'conv-meta' }, el('span', { text: `${fmtAgo(s.lastActivity)} · ${s.turns} turn${s.turns === 1 ? '' : 's'}` })))));
    }
  }
  $('#storage-info').textContent = `Saved in this browser: ${fmtBytes(store.usage() * 2)}`;
}

async function deleteConversation(e) {
  const live = e.sessionId && !e.expired;
  if (!(await confirmDialog(`Delete “${e.title || 'Untitled'}”${live ? ' and its session (its files on the phone)' : ''}?`, { ok: 'Delete', danger: true }))) return;
  if (live) {
    try { await api.deleteSession(e.sessionId); } catch (err) { if (err.status !== 404) { toast(`Couldn’t delete the session: ${err.message}`, true); return; } }
  }
  store.remove(e.id);
  if (state.conv?.id === e.id) {
    state.conv = null;
    openConversation(null);
  }
  refreshServerSessions();
  renderList();
}

async function refreshServerSessions() {
  try {
    state.serverSessions = await api.sessions();
  } catch {
    return;
  }
  const alive = new Set(state.serverSessions.map((s) => s.id));
  const gone = store.list().filter((e) => e.sessionId && !e.expired && !alive.has(e.sessionId)).map((e) => e.id);
  if (gone.length) store.markExpired(gone);
  if (state.conv?.sessionId && !state.conv.expired && !alive.has(state.conv.sessionId) && state.conv.turns.length) expire(state.conv);
  renderList();
}

function openSidebar() {
  app.classList.add('side-open');
  $('#menu-btn').setAttribute('aria-expanded', 'true');
  $('#backdrop').hidden = false;
  refreshServerSessions();
  queueMicrotask(() => $('#new-btn').focus());
}
function closeSidebar() {
  if (!app.classList.contains('side-open')) return;
  app.classList.remove('side-open');
  $('#menu-btn').setAttribute('aria-expanded', 'false');
  $('#backdrop').hidden = true;
}
$('#menu-btn').addEventListener('click', () => (app.classList.contains('side-open') ? closeSidebar() : openSidebar()));
$('#backdrop').addEventListener('click', closeSidebar);
$('#new-btn').addEventListener('click', () => { saveNow(); state.conv = null; openConversation(null); loadModels(); });

// ---- view tabs (phone) ------------------------------------------------------------------------

function setView(v) {
  app.dataset.view = v;
  $('#tab-chat').setAttribute('aria-selected', String(v === 'chat'));
  $('#tab-files').setAttribute('aria-selected', String(v === 'files'));
  if (v === 'files') files.refresh();
}
$('#tab-chat').addEventListener('click', () => setView('chat'));
$('#tab-files').addEventListener('click', () => setView('files'));

function openFile(path, kind = 'file') {
  if (matchMedia('(max-width: 760px)').matches) setView('files');
  if (kind === 'dir') files.reveal(path); else files.open(path);
}
// A path in a message that names a file in /work: opens it as the files pane would.
turnsEl.addEventListener('click', (ev) => {
  const a = ev.target.closest('a.path-link[data-path]');
  if (!a) return;
  ev.preventDefault();
  openFile(a.dataset.path, a.dataset.kind);
});

window.addEventListener('storage', (e) => { if (e.key?.startsWith('carapace.')) renderList(); });
window.addEventListener('pagehide', saveNow);
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') saveNow(); else { refreshServerSessions(); loadUsage(); } });

// ---- boot -------------------------------------------------------------------------------------

let bootDone;
const booted = new Promise((res) => { bootDone = res; });

let refreshTimer = null;
async function boot() {
  try {
    const me = await api.whoami();
    files.sitePort = me?.sitePort ?? null;
  } catch (e) {
    if (e instanceof ApiError && e.status === 401) return; // the pairing screen is up
    toast(e.message, true);
  }
  await Promise.all([refreshServerSessions(), loadModels(), loadUsage()]);
  const last = store.prefs().last;
  openConversation(last && store.load(last) ? last : null);
  bootDone();
  if (!refreshTimer) refreshTimer = setInterval(() => { refreshServerSessions(); if (document.visibilityState === 'visible') loadUsage(); }, 60000);
}

// For tests and debugging in the browser console.
globalThis.carapaceDebug = () => ({ queue: state.queue, live: state.conv?.live, conv: state.conv, usage: state.usage, hold: state.hold, retrying: !!retryTimer });

autosize();
boot();
