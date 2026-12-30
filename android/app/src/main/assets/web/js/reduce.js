// Session WebSocket events → the conversation view model. Pure (no DOM, no storage), so it runs
// under `node --test` (tests/web/). The model is mutated in place; apply() returns effects for
// the app (refresh files, turn ended, session gone, a refused message).
//
// Conversation: {v, id, title, created, updated, sessionId, sessions: [ids], expired, needsContext,
//                lastSeq, seqSid, turns: [Turn], queue: [{id, text}], live (not stored),
//                context: {tokens, window} (the context's size)}
// Turn: {sid, n (server turn number; null while our prompt is on its way), prompt, context
//        (resumed with the earlier transcript), t0, t1, items: [Item], partial (streaming block,
//        not stored), done, cancelled, stats, model, pending, unprompted (Claude Code's own turn:
//        answering a background sub-agent's report), rev (bumped when a finished turn changes)}
// Item: {k: 'text', text} | {k: 'thinking', text} | {k: 'note', text, tone ('warn')}
//       | {k: 'error', text, detail} | {k: 'tool', id, name, input, result, isError, patch,
//          sub: [Item] (a sub-agent's messages), task (a sub-agent's: {id, bg, status, progress, usage})}
//       | {k: 'report', toolUseId, description, status, summary} (a background sub-agent's report)

import { FILE_TOOLS, resultText, cap } from './tools.js';

export const RESUME_OPEN = '<previous_conversation>';
export const RESUME_CLOSE = '</previous_conversation>';

/** What the page says when Anthropic refuses the phone's sign-in (a revoked or expired token). */
export const AUTH_MESSAGE = 'The phone’s Claude sign-in was revoked or has expired; sign in again in the Carapace app.';

/** A stream-json line about a refused token: 401 / authentication_error (Claude Code 2.1.358, a revoked token). */
export function isAuthError(ev) {
  return ev?.api_error_status === 401 || ev?.api_error_type === 'authentication_error' || ev?.error === 'authentication_failed';
}

function pushAuthError(t, raw) {
  if (t.items.some((i) => i.k === 'error' && i.text === AUTH_MESSAGE)) return;
  t.items.push({ k: 'error', text: AUTH_MESSAGE, detail: raw ? cap(String(raw), 4000) : undefined });
}

const MAX_RESULT = 20000; // characters of a tool result kept in memory (storage keeps fewer)
const MAX_SUB = 200; // items of a sub-agent's transcript kept per Agent card
const MAX_REPORT = 20000; // characters of a sub-agent's report kept

/** The tools that run a sub-agent (Claude Code 2.1.358 calls it Agent; Task before). */
export const AGENT_TOOLS = new Set(['Agent', 'Task']);

export function newConversation(id, now = Date.now()) {
  return {
    v: 1, id, title: '', created: now, updated: now, sessionId: null, sessions: [], expired: false,
    needsContext: false, lastSeq: 0, seqSid: null, turns: [], queue: [], live: newLive(),
    model: null, effort: null, modelName: null, // chosen before the first prompt, fixed after
  };
}

export function newLive() {
  // exec: {position} while waiting for an execution slot; paused: {reason} while the memory guard
  // holds the session (android/README.md → the session WebSocket).
  // background: the session's sub-agents working in the background ([{taskId, description}]).
  // plan: the plan's windows from the last rate_limit_event ({fiveHour, sevenDay, status, at}; the
  // app merges it into GET /api/usage's answer); compacting: Claude Code is summarizing the conversation.
  return { status: 'idle', queue: null, process: null, replayLeft: 0, rateLimit: null, started: false, exec: null, paused: null,
    background: [], plan: null, compacting: false, retry: null };
}

/** A rate_limit_event's `rate_limit_info` as the page keeps it: {fiveHour, sevenDay: {percent, resetsAt (ms), status}, status}. */
export function planFromRateLimit(info, now = Date.now()) {
  const w = (x) => (x && typeof x.utilization === 'number'
    ? { percent: x.utilization * 100, resetsAt: (Number(x.resetsAt) || 0) * 1000, status: x.status ?? null } : null);
  const u = info?.unifiedWindows ?? {};
  const fiveHour = w(u.five_hour);
  const sevenDay = w(u.seven_day);
  if (!fiveHour && !sevenDay) return null;
  return { fiveHour, sevenDay, status: info.status ?? null, at: now };
}

/** The context's size an assistant message shows (input + cache tokens), or null (a sub-agent's, or no usage). */
export function contextTokens(ev) {
  if (ev?.parent_tool_use_id) return null;
  const u = ev?.message?.usage;
  if (!u) return null;
  const n = (u.input_tokens ?? 0) + (u.cache_read_input_tokens ?? 0) + (u.cache_creation_input_tokens ?? 0);
  return n > 0 || (u.output_tokens ?? 0) > 0 ? n : null;
}

/** "79.7k", "1.2M": token counts for the context. */
export function fmtTokens(n) {
  const v = Number(n) || 0;
  if (v >= 1e6) return `${+(v / 1e6).toFixed(v >= 1e7 ? 0 : 1)}M`;
  if (v >= 1000) return `${+(v / 1000).toFixed(v >= 100_000 ? 0 : 1)}k`;
  return String(v);
}

/** "12 s", "3 min 5 s": how long the memory guard paused a session. */
export function pauseLength(ms) {
  const s = Math.max(1, Math.round((Number(ms) || 0) / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  return s % 60 ? `${m} min ${s % 60} s` : `${m} min`;
}

/** Splits a resume prompt into {context: bool, text: what the user typed}. */
export function splitResumeContext(text) {
  const t = String(text ?? '');
  if (t.startsWith(RESUME_OPEN)) {
    const end = t.indexOf(RESUME_CLOSE);
    if (end >= 0) return { context: true, text: t.slice(end + RESUME_CLOSE.length).replace(/^\s+/, '') };
  }
  return { context: false, text: t };
}

export function findTurn(conv, sid, n) {
  for (let i = conv.turns.length - 1; i >= 0; i--) {
    const t = conv.turns[i];
    if (t.sid === sid && t.n === n) return t;
  }
  return null;
}

function newTurn(sid, n, prompt, now) {
  return { sid, n, prompt: prompt ?? '', context: false, t0: now, t1: null, items: [], partial: null,
    done: false, cancelled: false, stats: null, model: null, pending: false, rev: 0 };
}

/** Our own prompt, shown before the server confirms it (matched by the `prompt` event). */
export function addPendingTurn(conv, sid, displayText, context, now = Date.now()) {
  const t = newTurn(sid, null, displayText, now);
  t.pending = true;
  t.context = !!context;
  conv.turns.push(t);
  touchTitle(conv, displayText);
  return t;
}

export function removePendingTurn(conv, turn) {
  const i = conv.turns.indexOf(turn);
  if (i >= 0 && turn.pending) conv.turns.splice(i, 1);
}

function touchTitle(conv, text) {
  if (conv.title) return;
  const line = String(text ?? '').split('\n').find((l) => l.trim()) ?? '';
  conv.title = line.trim().slice(0, 80);
}

/** The turn [n] of session [sid]: an existing one, our pending prompt, or a new one. */
function turnFor(conv, sid, n, now, prompt) {
  let t = findTurn(conv, sid, n);
  if (t) return t;
  if (prompt !== undefined) {
    t = conv.turns.find((x) => x.pending && (x.sid === sid || x.sid == null));
    if (t) { t.n = n; t.sid = sid; t.pending = false; return t; }
  }
  t = newTurn(sid, n, '', now);
  // Keep turns in order for this session (a replay can arrive after a pending prompt).
  conv.turns.push(t);
  return t;
}

/** A `hello`: resets sequence tracking for a new session or a restarted server. */
export function applyHello(conv, sid, hello) {
  const live = conv.live ?? (conv.live = newLive());
  if (conv.seqSid !== sid) { conv.seqSid = sid; conv.lastSeq = 0; }
  const seq = Number(hello.seq) || 0;
  const replay = Number(hello.replay) || 0;
  // The server keeps seq in memory: after an app restart it starts again from 0.
  if (seq < conv.lastSeq) conv.lastSeq = Math.max(0, seq - replay);
  const st = hello.session?.status ?? 'idle';
  live.status = st;
  live.queue = null;
  live.process = hello.session?.processAlive ? 'alive' : null;
  live.replayLeft = replay;
  live.exec = null;
  live.paused = null;
  live.background = Array.isArray(hello.session?.background) ? hello.session.background.map(bgTask) : [];
  // The session's model and effort are the server's (fixed at creation; the effort can follow
  // the owner's max down); modelOff: the owner has disabled the model since.
  const ses = hello.session;
  if (ses?.model) { conv.model = ses.model; conv.effort = ses.effort ?? null; }
  if (ses && 'modelAllowed' in ses) conv.modelOff = ses.modelAllowed === false;
  if (ses?.context) {
    conv.context = { tokens: ses.context.tokens ?? conv.context?.tokens ?? null, window: ses.context.window ?? conv.context?.window ?? null };
  }
  live.compacting = false;
  const effects = [];
  if (replay === 0) settle(conv, sid, effects);
  return effects;
}

/**
 * After the replay: if the session is idle but our last turn of it never saw its end (it
 * finished while we were away and the server has since forgotten it), close it.
 */
function settle(conv, sid, effects) {
  // Sub-agents the cards still show as running that the session no longer has ended while we
  // were away (their report, if any, came in a turn we missed).
  endLostTasks(conv, sid, new Set(conv.live.background.map((b) => b.taskId)), effects);
  if (conv.live.status !== 'idle') return;
  for (let i = conv.turns.length - 1; i >= 0; i--) {
    const t = conv.turns[i];
    if (t.sid !== sid || t.pending) continue;
    if (!t.done) {
      finalizePartial(t);
      t.done = true;
      if (!t.stats) t.items.push({ k: 'note', text: 'This turn ended while this page was away; part of it may be missing.' });
      effects.push('idle');
    }
    break;
  }
}

/** One event (not `hello`) from session [sid]'s socket. Returns effects (strings or objects). */
export function apply(conv, sid, msg, now = Date.now()) {
  const effects = [];
  const live = conv.live ?? (conv.live = newLive());
  const replaying = live.replayLeft > 0;
  if (replaying) live.replayLeft--;
  if (msg.type === 'rejected') { effects.push({ type: 'rejected', code: msg.code, message: msg.message }); return effects; }
  if (msg.type === 'pong') return effects;
  if (typeof msg.seq === 'number') {
    if (conv.seqSid !== sid) { conv.seqSid = sid; conv.lastSeq = 0; }
    if (msg.seq <= conv.lastSeq) { if (replaying && live.replayLeft === 0) settle(conv, sid, effects); return effects; }
    conv.lastSeq = msg.seq;
  }
  conv.updated = now;
  const n = msg.turn;
  switch (msg.type) {
    case 'prompt': {
      const t = turnFor(conv, sid, n, now, msg.text);
      if (!t.prompt) {
        const p = splitResumeContext(msg.text);
        t.prompt = p.text;
        t.context = p.context;
      }
      t.client = msg.client;
      touchTitle(conv, t.prompt);
      live.status = 'queued';
      live.started = false;
      break;
    }
    case 'status': statusEvent(conv, sid, msg, now, effects); break;
    case 'error': {
      const t = n != null ? turnFor(conv, sid, n, now) : conv.turns.at(-1);
      if (t) t.items.push({ k: 'error', text: msg.message ?? 'error', detail: msg.stderr ? cap(msg.stderr, 4000) : undefined });
      break;
    }
    case 'unprompted': {
      // Claude Code's own turn: it answers background sub-agents' reports.
      const t = turnFor(conv, sid, n, now);
      t.unprompted = true;
      for (const r of Array.isArray(msg.reports) ? msg.reports : []) {
        addReport(t, r);
        const found = findToolDeep(conv, sid, r.toolUseId, t);
        if (found) finishTask(found, r.status, r.summary, null, effects);
      }
      live.status = 'queued';
      live.started = false;
      break;
    }
    case 'stdout': {
      const t = turnFor(conv, sid, n, now);
      t.items.push({ k: 'note', text: cap(msg.text, 2000) });
      break;
    }
    case 'claude': {
      const t = turnFor(conv, sid, n, now);
      const wasDone = t.done;
      const ev = msg.event ?? {};
      claudeEvent(conv, sid, t, ev, now, effects);
      // After the turn's end: Claude Code working on its own (a background sub-agent's messages
      // go to its card, wherever that is). Finished turns aren't redrawn by themselves.
      if (wasDone && ['assistant', 'user', 'result'].includes(ev.type)) touch(t, effects);
      break;
    }
    case 'exec': execEvent(conv, msg); break;
    case 'memory': memoryEvent(conv, sid, msg, now, effects); break;
    default: break;
  }
  if (replaying && live.replayLeft === 0) settle(conv, sid, effects);
  return effects;
}

/** Execution slots: waiting (with its place in line) until "running". */
function execEvent(conv, msg) {
  const live = conv.live;
  live.exec = msg.state === 'waiting' ? { position: Number(msg.position) || null } : null;
}

/**
 * The memory guard: "frozen" pauses the session (the status line says so), "thawed" resumes it
 * and leaves a note with how long; "killed" leaves a note with what Claude was told.
 */
function memoryEvent(conv, sid, msg, now, effects) {
  const live = conv.live;
  const t = msg.turn != null ? findTurn(conv, sid, msg.turn) : null;
  const note = (text) => {
    if (!t) return;
    t.items.push({ k: 'note', tone: 'warn', text });
    if (t.done) touch(t, effects); // (finished turns aren't redrawn by themselves)
  };
  if (msg.state === 'frozen') {
    live.paused = { reason: msg.reason ?? null };
  } else if (msg.state === 'thawed') {
    live.paused = null;
    // Shown only for pauses inside a turn that's still running (a background job's pause after
    // the turn has nothing to show).
    if (t && !t.done) note(`Paused for ${pauseLength(msg.pausedMs)} while the phone was low on memory.`);
  } else if (msg.state === 'killed') {
    const what = msg.process ? `\`${msg.process}\`${msg.rssMb ? ` (${msg.rssMb} MB)` : ''}` : 'a command';
    note(msg.message || `Carapace stopped ${what} because the phone was about to run out of memory.`);
  }
}

function statusEvent(conv, sid, msg, now, effects) {
  const live = conv.live;
  switch (msg.status) {
    case 'queued':
      live.status = 'queued';
      live.queue = { reason: msg.reason, position: msg.position };
      break;
    case 'running': {
      live.status = 'running';
      live.queue = null;
      live.process = msg.process ?? 'alive';
      const t = findTurn(conv, sid, msg.turn);
      if (t && !t.t0) t.t0 = now;
      effects.push('running');
      break;
    }
    case 'interrupting': live.status = 'interrupting'; break;
    case 'idle': {
      live.status = 'idle';
      live.queue = null;
      live.exec = null;
      const t = findTurn(conv, sid, msg.turn);
      if (t) {
        finalizePartial(t);
        t.done = true;
        t.t1 = now;
        if (msg.interrupted) { t.cancelled = true; t.items.push({ k: 'note', text: 'Cancelled before it started.' }); }
        if (msg.turnStats) t.stats = compactStats(msg.turnStats);
      }
      effects.push('idle');
      break;
    }
    case 'exited':
      live.process = null;
      // Claude Code is gone, and any sub-agent inside it (Stop, a crash, maintenance).
      live.background = [];
      endLostTasks(conv, sid, new Set(), effects, msg.reason === 'stopped' ? 'stopped' : 'ended');
      break;
    case 'deleted':
      live.status = 'idle';
      if (conv.sessionId === sid) conv.expired = true;
      for (const t of conv.turns) if (t.sid === sid && !t.done && !t.pending) { finalizePartial(t); t.done = true; }
      effects.push('expired');
      break;
    default: break;
  }
}

export function compactStats(s) {
  const tk = s.tokens ?? {};
  return {
    durationMs: s.durationMs ?? null, costUsd: s.costUsd ?? null, numTurns: s.numTurns ?? null,
    tokens: { input: tk.input ?? 0, output: tk.output ?? 0, cacheRead: tk.cacheRead ?? 0, cacheCreation: tk.cacheCreation ?? 0 },
    terminalReason: s.terminalReason ?? null, subtype: s.subtype ?? null, isError: !!s.isError,
  };
}

function finalizePartial(t) {
  const p = t.partial;
  t.partial = null;
  if (p && p.type === 'text' && p.text.trim()) t.items.push({ k: 'text', text: p.text, cut: true });
}

/** A finished turn changed (a late sub-agent message, a note): it's redrawn. */
function touch(t, effects) {
  t.rev = (t.rev ?? 0) + 1;
  if (t.done) effects.push('redraw');
}

/** The tool item [id] among [items], sub-agents' transcripts included. */
function findIn(items, id) {
  for (let i = items.length - 1; i >= 0; i--) {
    const it = items[i];
    if (it.k !== 'tool') continue;
    if (it.id === id) return it;
    if (Array.isArray(it.sub) && it.sub.length) {
      const inner = findIn(it.sub, id);
      if (inner) return inner;
    }
  }
  return null;
}

/**
 * The tool item [id] of session [sid]: in turn [t] first, then the session's earlier turns (a
 * background sub-agent outlives its turn). {tool, turn} or null.
 */
function findToolDeep(conv, sid, id, t) {
  if (!id) return null;
  if (t) { const tool = findIn(t.items, id); if (tool) return { tool, turn: t }; }
  for (let i = conv.turns.length - 1; i >= 0; i--) {
    const u = conv.turns[i];
    if (u === t || (u.sid !== sid && u.sid != null)) continue;
    const tool = findIn(u.items, id);
    if (tool) return { tool, turn: u };
  }
  return null;
}

function bgTask(b) {
  return { taskId: b?.taskId ?? b?.task_id ?? null, description: b?.description ?? '' };
}

/** The report item for a background sub-agent's report in turn [t] (once per sub-agent). */
function addReport(t, r) {
  if (!r?.toolUseId || t.items.some((i) => i.k === 'report' && i.toolUseId === r.toolUseId)) return;
  t.items.push({ k: 'report', toolUseId: r.toolUseId, description: r.description ?? '', status: r.status ?? 'completed',
    summary: cap(String(r.summary ?? ''), MAX_REPORT) });
}

/** A sub-agent ended: its card's status and, for a background one, its report as the result. */
function finishTask({ tool, turn }, status, summary, usage, effects) {
  tool.task = tool.task ?? { id: null, bg: false, status: 'running', progress: null };
  tool.task.status = status || 'completed';
  tool.task.progress = null;
  if (usage) tool.task.usage = usage;
  if (summary != null && (tool.task.bg || tool.result == null)) {
    tool.result = cap(String(summary), MAX_REPORT);
    tool.isError = tool.task.status === 'failed';
  }
  touch(turn, effects);
}

/** Running sub-agents of session [sid] that aren't in [alive] (task ids): ended (or stopped). */
function endLostTasks(conv, sid, alive, effects, status = 'ended') {
  const walk = (items, turn) => {
    for (const it of items) {
      if (it.k !== 'tool') continue;
      if (it.task?.status === 'running' && it.task.bg && !alive.has(it.task.id)) {
        it.task.status = status;
        it.task.progress = null;
        touch(turn, effects);
      }
      if (Array.isArray(it.sub)) walk(it.sub, turn);
    }
  };
  for (const t of conv.turns) if (t.sid === sid) walk(t.items, t);
}

/** Text of a sub-agent's hand-back (`tool_use_result.content`), or null. */
function agentReport(tur) {
  const c = tur?.content;
  if (!Array.isArray(c)) return null;
  const text = c.filter((b) => b?.type === 'text').map((b) => b.text ?? '').join('\n');
  return text || null;
}

/** An assistant message's blocks as items (the main conversation's or a sub-agent's). */
function blocksToItems(content, out, max = Infinity) {
  for (const b of content) {
    if (out.length >= max) break;
    if (b.type === 'text') { if (b.text) out.push({ k: 'text', text: b.text }); }
    else if (b.type === 'thinking') { if (b.thinking) out.push({ k: 'thinking', text: b.thinking }); }
    else if (b.type === 'redacted_thinking') out.push({ k: 'thinking', text: '(redacted)' });
    else if (b.type === 'tool_use' || b.type === 'server_tool_use') {
      out.push({ k: 'tool', id: b.id, name: b.name, input: b.input ?? {}, result: null, isError: false });
    }
  }
}

/** A tool_result for [tool]: its text, error flag, diff; an Agent call's launch or hand-back. */
function fillResult(tool, b, ev, single, effects) {
  const tur = ev.tool_use_result;
  if (AGENT_TOOLS.has(tool.name) && tur && typeof tur === 'object') {
    tool.task = tool.task ?? { id: null, bg: false, status: 'running', progress: null };
    if (tur.isAsync || tur.status === 'async_launched') {
      // "Async agent launched…": Claude Code's internal note, not a result. The report comes later.
      tool.task.bg = true;
      return;
    }
    const report = agentReport(tur);
    if (report != null && !b.is_error) {
      tool.result = cap(report, MAX_RESULT);
      tool.isError = false;
      if (tool.task.status === 'running') tool.task.status = 'completed';
      tool.task.usage = tool.task.usage ?? { total_tokens: tur.totalTokens, tool_uses: tur.totalToolUseCount, duration_ms: tur.totalDurationMs };
      return;
    }
  }
  tool.result = cap(resultText(b.content), MAX_RESULT);
  tool.isError = !!b.is_error;
  if (tool.task && tool.task.status === 'running' && !tool.task.bg) tool.task.status = tool.isError ? 'failed' : 'completed';
  const patch = tur?.structuredPatch;
  if (Array.isArray(patch) && single) tool.patch = patch;
  if (FILE_TOOLS.has(tool.name)) effects.push('files');
}

function claudeEvent(conv, sid, t, ev, now, effects) {
  const parent = ev.parent_tool_use_id;
  switch (ev.type) {
    case 'system':
      if (ev.subtype === 'init') { t.model = ev.model ?? t.model; conv.live.started = true; }
      else if (ev.subtype === 'status') {
        // Compaction: status "compacting", then status null with compact_result.
        conv.live.compacting = ev.status === 'compacting';
        if (ev.compact_result === 'failed') conv.live.compacting = false;
      } else if (ev.subtype === 'retry') {
        // The agent waits to try the request again (OpenCarapace's adapter sends it).
        conv.live.retry = { attempt: ev.attempt ?? null, at: ev.retry_at ?? null, error: ev.error ?? null };
      } else if (ev.subtype === 'compact_boundary') {
        const m = ev.compact_metadata ?? {};
        conv.live.compacting = false;
        if (m.post_tokens != null) conv.context = { ...(conv.context ?? {}), tokens: m.post_tokens };
        t.items.push({ k: 'note', text: m.pre_tokens != null && m.post_tokens != null
          ? `The conversation was compacted (${fmtTokens(m.pre_tokens)} → ${fmtTokens(m.post_tokens)} tokens): Claude continues from a summary of it.`
          : 'The conversation was compacted: Claude continues from a summary of it.' });
        if (t.done) touch(t, effects);
      }
      else if (ev.subtype === 'background_tasks_changed') {
        conv.live.background = (Array.isArray(ev.tasks) ? ev.tasks : []).filter((x) => x?.task_type === 'local_agent').map(bgTask);
      } else if (ev.subtype === 'task_started' && ev.task_type === 'local_agent') {
        const found = findToolDeep(conv, sid, ev.tool_use_id, t);
        if (found) {
          const task = found.tool.task ?? (found.tool.task = { id: null, bg: false, status: 'running', progress: null });
          task.id = ev.task_id ?? task.id;
          task.bg = task.bg || !!ev.is_backgrounded;
          if (found.turn !== t) touch(found.turn, effects);
        }
      } else if (ev.subtype === 'task_progress') {
        const found = findToolDeep(conv, sid, ev.tool_use_id, t);
        if (found?.tool.task && found.tool.task.status === 'running') {
          found.tool.task.progress = ev.description ? cap(String(ev.description), 200) : found.tool.task.progress;
          if (found.turn !== t || found.turn.done) touch(found.turn, effects);
        }
      } else if (ev.subtype === 'task_notification') {
        const found = findToolDeep(conv, sid, ev.tool_use_id, t);
        if (!found?.tool.task || !AGENT_TOOLS.has(found.tool.name)) break; // a command's end (its card has the result)
        finishTask(found, ev.status, found.tool.task.bg ? ev.summary : null, ev.usage, effects);
        // Its report block comes with the turn that answers it (the server's `unprompted` event):
        // Claude Code answers a report after the running turn, also when it came during it.
      }
      break;
    case 'stream_event': {
      conv.live.retry = null;
      if (parent) break; // a sub-agent's stream: its messages show inside the tool card
      const e = ev.event ?? {};
      if (e.type === 'content_block_start') {
        const cb = e.content_block ?? {};
        t.partial = { index: e.index, type: cb.type, text: cb.type === 'text' ? (cb.text ?? '') : '', name: cb.name };
      } else if (e.type === 'content_block_delta' && t.partial && t.partial.index === e.index) {
        const d = e.delta ?? {};
        if (d.type === 'text_delta') t.partial.text += d.text ?? '';
        else if (d.type === 'thinking_delta') t.partial.text += d.thinking ?? '';
        else if (d.type === 'input_json_delta') t.partial.text += d.partial_json ?? '';
      }
      break;
    }
    case 'assistant': {
      const content = ev.message?.content ?? [];
      if (parent) {
        // A sub-agent's message: into its Agent card's transcript (wherever that card is).
        const found = findToolDeep(conv, sid, parent, t);
        if (found) {
          const tool = found.tool;
          tool.sub = (tool.sub ?? []).filter((x) => x.k); // (cards stored by older versions held {name, input})
          blocksToItems(content.filter((b) => b.type !== 'thinking' && b.type !== 'redacted_thinking'), tool.sub, MAX_SUB);
          if (found.turn !== t) touch(found.turn, effects);
        }
        break;
      }
      t.partial = null;
      const ctxTokens = contextTokens(ev);
      if (ctxTokens != null) conv.context = { ...(conv.context ?? {}), tokens: ctxTokens };
      // Claude Code's own message for a refused token ("Failed to authenticate: …"): one clear
      // error instead, with its words as the details.
      if (isAuthError(ev)) {
        pushAuthError(t, content.filter((b) => b.type === 'text').map((b) => b.text).join('\n') || ev.error);
        break;
      }
      blocksToItems(content, t.items);
      if (ev.error) t.items.push({ k: 'error', text: String(ev.error) });
      break;
    }
    case 'user': {
      const content = ev.message?.content;
      if (!Array.isArray(content)) break;
      for (const b of content) {
        if (b.type === 'tool_result') {
          // (A sub-agent's own tool results carry its Agent call as parent; the tool is in its transcript.)
          const found = findToolDeep(conv, sid, b.tool_use_id, t);
          if (!found) continue;
          fillResult(found.tool, b, ev, content.length === 1, effects);
          if (found.turn !== t) touch(found.turn, effects);
        } else if (!parent && b.type === 'text' && /^\[Request interrupted/.test(b.text ?? '')) {
          t.items.push({ k: 'note', text: 'Interrupted.' });
        }
      }
      break;
    }
    case 'result': {
      finalizePartial(t);
      conv.live.compacting = false;
      conv.live.retry = null;
      // The model's own context window, if smaller than the autocompaction window.
      const mu = ev.modelUsage?.[ev.model ?? t.model];
      const cw = Number(mu?.contextWindow) || null;
      if (cw && (!conv.context?.window || cw < conv.context.window)) conv.context = { ...(conv.context ?? {}), window: cw };
      // Claude Code's empty turn before the one that answers the reports (the server lists them
      // again with that one): its report blocks go.
      if (t.unprompted && ev.num_turns === 0) t.items = t.items.filter((i) => i.k !== 'report');
      t.result = { subtype: ev.subtype, isError: !!ev.is_error, terminalReason: ev.terminal_reason ?? null };
      const aborted = /^aborted/.test(ev.terminal_reason ?? '');
      if (aborted || ev.subtype === 'error_during_execution') {
        if (!t.items.some((i) => i.k === 'note' && i.text === 'Interrupted.')) t.items.push({ k: 'note', text: 'Interrupted.' });
      } else if (ev.is_error && isAuthError(ev)) {
        pushAuthError(t, ev.result || ev.api_error);
      } else if (ev.is_error) {
        const why = ev.result || (Array.isArray(ev.errors) ? ev.errors.join('\n') : '') || ev.subtype || 'error';
        t.items.push({ k: 'error', text: cap(String(why), 4000) });
      }
      break;
    }
    case 'rate_limit_event': {
      const info = ev.rate_limit_info ?? {};
      conv.live.rateLimit = info.status && info.status !== 'allowed'
        ? { status: info.status, type: info.rateLimitType, resetsAt: info.resetsAt } : null;
      const plan = planFromRateLimit(info, now);
      if (plan) { conv.live.plan = plan; effects.push('usage'); }
      if (conv.live.rateLimit && info.status === 'rejected') {
        const when = info.resetsAt ? new Date(info.resetsAt * 1000).toLocaleTimeString([], { weekday: 'short', hour: '2-digit', minute: '2-digit' }) : 'later';
        const which = info.rateLimitType === 'seven_day' ? 'weekly' : '5-hour';
        t.items.push({ k: 'error', text: `The Claude plan has reached its ${which} limit (your other Claude apps count too); it resets ${when}.` });
      }
      break;
    }
    default: break;
  }
}

/** The terminal reason of a turn the app gave up as busy (an adapter's, after its retries: OpenCarapace's OpenCodeTranslator.BUSY). */
export const BUSY_REASON = 'provider.busy';

/** Whether turn [t] has anything from the agent: text, thinking, a tool call, a report. */
export function hasOutput(t) {
  return !!t?.partial?.text?.trim?.() || (t?.items ?? []).some((i) => i.k === 'text' || i.k === 'thinking' || i.k === 'tool' || i.k === 'report');
}

/**
 * The prompt to take back into the composer once a turn ended: the last
 * turn, stopped by this page (`stopped`, set by the app's Stop) or given up as busy, with nothing
 * from the agent. → {turn, first (the conversation's only turn: it starts over), text, note (the
 * busy words, for the composer)} or null. A turn with output keeps its "Interrupted." as before.
 */
export function retraction(conv) {
  const t = conv?.turns?.at(-1);
  if (!t || !t.done || t.pending || t.unprompted || t.refused || hasOutput(t)) return null;
  const busy = t.result?.terminalReason === BUSY_REASON;
  if (!busy && !t.stopped) return null;
  const note = busy ? (t.items.find((i) => i.k === 'error')?.text ?? null) : null;
  return { turn: t, first: conv.turns.length === 1, text: t.prompt ?? '', note };
}

/** Takes [turn] out of the conversation (its title goes with its last turn). */
export function retract(conv, turn) {
  const i = conv.turns.indexOf(turn);
  if (i >= 0) conv.turns.splice(i, 1);
  if (!conv.turns.length) conv.title = '';
}

/** The last turn still running in session [sid], or null. */
export function activeTurn(conv) {
  const t = conv.turns.at(-1);
  return t && !t.done ? t : null;
}
