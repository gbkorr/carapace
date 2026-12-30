// The conversation view model (reduce.js) → DOM. Text from Claude goes through renderMarkdown
// (sanitized); everything else is set as textContent.

import { renderMarkdown, highlight, languageFor } from './markdown.js';
import { toolSummary, relWork } from './tools.js';
import { COSTS } from './flavor.js';

/** The tools that run a sub-agent (as reduce.js). */
const AGENT_TOOLS = new Set(['Agent', 'Task']);

export function el(tag, attrs = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v == null || v === false) continue;
    if (k === 'class') e.className = v;
    else if (k === 'text') e.textContent = v;
    else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else e.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children) if (c != null && c !== false) e.append(c);
  return e;
}

export function icon(name, cls) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('aria-hidden', 'true');
  if (cls) svg.setAttribute('class', cls);
  const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
  use.setAttribute('href', `#i-${name}`);
  svg.append(use);
  return svg;
}

export function fmtBytes(n) {
  if (n == null) return '';
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(n < 10240 ? 1 : 0)} KB`;
  if (n < 1024 ** 3) return `${(n / 1024 / 1024).toFixed(1)} MB`;
  return `${(n / 1024 ** 3).toFixed(2)} GB`;
}

export function fmtDuration(ms) {
  if (ms == null) return '';
  if (ms < 1000) return `${ms} ms`;
  const s = ms / 1000;
  if (s < 60) return `${s.toFixed(s < 10 ? 1 : 0)} s`;
  const m = Math.floor(s / 60);
  return `${m} min ${Math.round(s % 60)} s`;
}

function fmtTokens(n) {
  if (!n) return '0';
  return n >= 1000 ? `${(n / 1000).toFixed(n >= 100000 ? 0 : 1)}k` : String(n);
}

export function fmtAgo(ms, now = Date.now()) {
  const s = Math.max(0, (now - ms) / 1000);
  if (s < 60) return 'just now';
  if (s < 3600) return `${Math.floor(s / 60)} min ago`;
  if (s < 86400) return `${Math.floor(s / 3600)} h ago`;
  const d = new Date(ms);
  return d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
}

const ATTACH_RE = /\n*Attached files(?: \([^)]*\))?: (.+)$/;

/** Splits the "Attached files: …" line our uploads add to a prompt. */
export function splitAttachments(text) {
  const m = ATTACH_RE.exec(text);
  if (!m) return { text, files: [] };
  return { text: text.slice(0, m.index), files: m[1].split(', ').map((s) => s.trim()).filter(Boolean) };
}

/**
 * One turn as an <article>. ctx: {open: Set (expanded cards), onOpenFile(path), live (this turn is
 * running), divider (a new session starts here)}.
 */
export function renderTurn(turn, key, ctx) {
  const art = el('article', { class: 'turn' + (turn.unprompted ? ' unprompted' : ''), 'data-key': key, 'data-sid': turn.sid ?? null });
  // Claude Code's own turn that ended with nothing to show (two reports taken into one turn).
  if (turn.unprompted && turn.done && !turn.items.length && !turn.partial && !ctx.divider) { art.hidden = true; return art; }
  if (ctx.divider) {
    art.append(el('div', { class: 'session-divider', role: 'separator' },
      turn.context ? 'New session: the earlier conversation was sent as context; its files are gone' : 'New session'));
  }
  if (turn.prompt || turn.pending) art.append(renderPrompt(turn, ctx));
  else if (turn.unprompted && !turn.items.some((i) => i.k === 'report')) {
    art.append(el('p', { class: 'unprompted-note', text: 'Claude continued on its own after a background task finished' }));
  }
  const body = el('div', { class: 'assistant' });
  turn.items.forEach((it, i) => {
    const node = renderItem(it, `${key}:${i}`, turn, ctx);
    if (node) body.append(node);
  });
  if (turn.partial) body.append(renderPartial(turn.partial, key, ctx));
  if (body.childNodes.length) art.append(body);
  if (turn.done && turn.stats) art.append(renderFooter(turn));
  return art;
}

function renderPrompt(turn, ctx) {
  const { text, files } = splitAttachments(turn.prompt ?? '');
  const box = el('div', { class: 'user-msg' + (turn.pending ? ' pending' : '') });
  if (turn.context) box.append(el('div', { class: 'context-note', text: '↩ with the earlier conversation as context' }));
  if (text.trim()) box.append(el('p', { class: 'user-text', text: text.trim() }));
  if (files.length) {
    const chips = el('div', { class: 'chips' });
    for (const f of files) {
      const rel = relWork(f);
      chips.append(el('button', { class: 'chip', type: 'button', title: `Open ${f}`, onclick: () => ctx.onOpenFile?.(rel) }, icon('clip'), rel.split('/').pop()));
    }
    box.append(chips);
  }
  return box;
}

function renderItem(it, key, turn, ctx) {
  switch (it.k) {
    case 'text': {
      // data-links: its paths may become links to the files (FilesPane.linkPaths).
      const d = el('div', { class: 'md', 'data-links': '' });
      d.append(renderMarkdown(it.text));
      if (it.cut) d.append(el('p', { class: 'cut-note', text: '(cut off)' }));
      return d;
    }
    case 'thinking': return details('thinking', key, ctx, [el('span', { text: 'Thinking' })], () => [el('div', { class: 'thinking-text', text: it.text })]);
    case 'tool': return AGENT_TOOLS.has(it.name) && (it.task || Array.isArray(it.sub)) ? renderAgent(it, key, turn, ctx) : renderTool(it, key, turn, ctx);
    case 'report': return renderReport(it, key, ctx);
    case 'note': return el('p', { class: it.tone === 'warn' ? 'note note-warn' : 'note', text: it.text });
    case 'error': {
      const box = el('div', { class: 'error-msg', role: 'alert' }, el('span', { text: it.text }));
      if (it.detail) box.append(el('details', {}, el('summary', { text: 'Details' }), el('pre', { text: it.detail })));
      return box;
    }
    default: return null;
  }
}

/** A <details> whose open state survives re-renders (kept in ctx.open by key). */
function details(cls, key, ctx, summaryKids, bodyFn) {
  const d = el('details', { class: cls, 'data-key': key });
  const open = ctx.open.has(key);
  if (open) d.open = true;
  d.append(el('summary', {}, ...summaryKids));
  // The body is built lazily, the first time it's opened.
  const fill = () => { if (!d.dataset.filled) { d.dataset.filled = '1'; d.append(...bodyFn()); } };
  if (open) fill();
  d.addEventListener('toggle', () => {
    if (d.open) { ctx.open.add(key); fill(); } else ctx.open.delete(key);
  });
  return d;
}

function toolState(it, turn, ctx) {
  if (it.result == null) {
    // (A call inside a sub-agent's transcript is live while that sub-agent runs.)
    const live = ctx?.subLive ?? !turn.done;
    return !live ? el('span', { class: 'tool-state', text: 'no result' }) : el('span', { class: 'tool-state', 'aria-label': 'running' }, el('span', { class: 'spinner' }));
  }
  return it.isError ? el('span', { class: 'tool-state err', text: '✗ failed' }) : el('span', { class: 'tool-state ok', 'aria-label': 'done', text: '✓' });
}

function renderTool(it, key, turn, ctx) {
  const sum = toolSummary(it.name, it.input);
  return details('tool', `tool:${it.id ?? key}`, ctx, [
    el('span', { class: 'tool-name', text: it.name }),
    el('span', { class: 'tool-sum', text: sum, title: sum }),
    toolState(it, turn, ctx),
  ], () => toolBody(it, ctx));
}

/** "12.9k tokens · 3 tool uses · 2.7 s" from a sub-agent's usage. */
function agentUsage(u) {
  if (!u) return '';
  const parts = [];
  if (u.total_tokens) parts.push(`${fmtTokens(u.total_tokens)} tokens`);
  if (u.tool_uses != null) parts.push(`${u.tool_uses} tool use${u.tool_uses === 1 ? '' : 's'}`);
  if (u.duration_ms) parts.push(fmtDuration(u.duration_ms));
  return parts.join(' · ');
}

function agentState(it, turn) {
  const st = it.task?.status ?? (it.result != null ? (it.isError ? 'failed' : 'completed') : turn.done ? 'ended' : 'running');
  if (st === 'running') {
    return el('span', { class: 'tool-state', 'aria-label': it.task?.bg ? 'working in the background' : 'running' },
      it.task?.bg ? el('span', { class: 'bg-label', text: 'background' }) : null, el('span', { class: 'spinner' }));
  }
  if (st === 'completed') return el('span', { class: 'tool-state ok', 'aria-label': 'done', text: '✓' });
  if (st === 'failed') return el('span', { class: 'tool-state err', text: '✗ failed' });
  return el('span', { class: 'tool-state', text: st === 'stopped' ? 'stopped' : 'ended' });
}

/**
 * A sub-agent's card: its description and progress, then (opened) its prompt, its
 * own messages and tool calls nested, and its report as the result (a background one's arrives
 * with its end, instead of Claude Code's "Async agent launched…").
 */
function renderAgent(it, key, turn, ctx) {
  const running = (it.task?.status ?? (it.result == null && !turn.done ? 'running' : '')) === 'running';
  const desc = it.input?.description || toolSummary(it.name, it.input);
  const progress = running && it.task?.progress ? it.task.progress : '';
  const k = `tool:${it.id ?? key}`;
  return details('tool agent', k, ctx, [
    el('span', { class: 'tool-name', text: 'Sub-agent' }),
    el('span', { class: 'tool-sum agent-sum', text: progress ? `${desc} · ${progress}` : desc, title: desc }),
    agentState(it, turn),
  ], () => {
    const out = [];
    const inp = it.input ?? {};
    if (typeof inp.prompt === 'string' && inp.prompt) {
      out.push(el('div', { class: 'tool-label', text: inp.subagent_type && inp.subagent_type !== 'general-purpose' ? `Prompt (${inp.subagent_type})` : 'Prompt' }));
      out.push(el('div', { class: 'agent-prompt', text: inp.prompt }));
    }
    const sub = Array.isArray(it.sub) ? it.sub : [];
    if (sub.length) {
      const box = el('div', { class: 'agent-sub' });
      const subCtx = { ...ctx, subLive: running };
      sub.forEach((x, i) => {
        const node = x.k ? renderItem(x, `${k}:${i}`, turn, subCtx)
          : el('div', { class: 'tool-sub', text: `${x.name}: ${toolSummary(x.name, x.input)}` }); // stored by older versions
        if (node) box.append(node);
      });
      out.push(el('div', { class: 'tool-label', text: 'What it did' }), box);
    }
    if (it.result != null) {
      out.push(el('div', { class: 'tool-label', text: it.isError ? 'Error' : 'Report' }));
      if (it.isError) out.push(pre(it.result || '(no output)', 'err'));
      else { const d = el('div', { class: 'md agent-report' }); d.append(renderMarkdown(it.result || '(no report)')); out.push(d); }
    } else if (running && it.task?.bg) {
      out.push(el('p', { class: 'note', text: 'Working in the background; its report comes when it finishes.' }));
    }
    const usage = agentUsage(it.task?.usage);
    if (usage) out.push(el('div', { class: 'agent-usage', text: usage }));
    return [el('div', { class: 'tool-body' }, ...out)];
  });
}

/** A background sub-agent's report, where Claude takes it up (its own block in the conversation). */
function renderReport(it, key, ctx) {
  const title = it.status === 'completed' || !it.status ? 'Sub-agent finished' : it.status === 'failed' ? 'Sub-agent failed' : 'Sub-agent stopped';
  const first = String(it.summary ?? '').split('\n').find((l) => l.trim())?.trim() ?? '';
  return details('tool report', `report:${it.toolUseId ?? key}`, ctx, [
    el('span', { class: 'tool-name', text: title }),
    el('span', { class: 'tool-sum', text: it.description ? `${it.description}${first ? ` · ${first}` : ''}` : first, title: it.description || null }),
  ], () => {
    const d = el('div', { class: 'md agent-report' });
    d.append(renderMarkdown(it.summary || '(no report)'));
    return [el('div', { class: 'tool-body' }, d)];
  });
}

function pre(text, cls = '', html = null) {
  const p = el('pre', { class: `tool-pre ${cls}` });
  if (html != null) p.innerHTML = html; else p.textContent = text;
  return p;
}

function toolBody(it, ctx) {
  const out = [];
  const inp = it.input ?? {};
  const path = inp.file_path ?? inp.notebook_path;
  if (path && typeof path === 'string' && path.startsWith('/work/') && it.name !== 'Read') {
    out.push(el('div', {}, el('button', { class: 'btn-link', type: 'button', onclick: () => ctx.onOpenFile?.(relWork(path)) }, `Open ${relWork(path)} in Files`)));
  }
  if (it.name === 'Bash' && typeof inp.command === 'string') {
    if (inp.description) out.push(el('div', { class: 'tool-label', text: inp.description }));
    out.push(pre(null, '', highlight(inp.command, 'bash')));
  } else if ((it.name === 'Edit' || it.name === 'MultiEdit') && (it.patch || inp.old_string != null || inp.edits)) {
    out.push(el('div', { class: 'tool-label', text: 'Change' }), renderDiff(it));
  } else if (it.name === 'Write' && typeof inp.content === 'string') {
    out.push(el('div', { class: 'tool-label', text: 'Content' }), pre(null, '', highlight(inp.content, languageFor(path ?? ''))));
  } else if (Object.keys(inp).length) {
    let json;
    try { json = JSON.stringify(inp, null, 2); } catch { json = String(inp); }
    out.push(el('div', { class: 'tool-label', text: 'Input' }), pre(null, '', highlight(json, 'json')));
  }
  if (it.result != null && !(it.name === 'Edit' && !it.isError && it.patch)) {
    out.push(el('div', { class: 'tool-label', text: it.isError ? 'Error' : 'Result' }));
    out.push(pre(it.result || '(no output)', it.isError ? 'err' : ''));
  }
  return [el('div', { class: 'tool-body' }, ...out)];
}

/** An Edit as a diff: Claude Code's structuredPatch if we have it, else old/new strings. */
function renderDiff(it) {
  const p = el('pre', { class: 'tool-pre diff' });
  const line = (cls, text) => p.append(el('span', { class: cls, text }));
  if (Array.isArray(it.patch) && it.patch.length) {
    for (const h of it.patch) {
      line('hunk', `@@ -${h.oldStart},${h.oldLines} +${h.newStart},${h.newLines} @@`);
      for (const l of h.lines ?? []) line(l.startsWith('+') ? 'add' : l.startsWith('-') ? 'del' : 'ctx-line', l);
    }
    return p;
  }
  const edits = Array.isArray(it.input?.edits) ? it.input.edits : [it.input ?? {}];
  for (const e of edits) {
    for (const l of String(e.old_string ?? '').split('\n')) line('del', `-${l}`);
    for (const l of String(e.new_string ?? '').split('\n')) line('add', `+${l}`);
  }
  return p;
}

function renderPartial(p, key, ctx) {
  if (p.type === 'text') {
    const d = el('div', { class: 'md streaming' });
    d.append(renderMarkdown(p.text || ' '));
    return d;
  }
  if (p.type === 'thinking') {
    return details('thinking', `${key}:partial-thinking`, ctx, [el('span', { text: 'Thinking…' })], () => [el('div', { class: 'thinking-text', text: p.text })]);
  }
  if (p.type === 'tool_use' || p.type === 'server_tool_use') {
    let input = {};
    try { input = JSON.parse(p.text); } catch { /* still streaming */ }
    const sum = toolSummary(p.name, input);
    return el('details', { class: 'tool' }, el('summary', {}, el('span', { class: 'tool-name', text: p.name ?? 'tool' }),
      el('span', { class: 'tool-sum', text: sum || '…' }), el('span', { class: 'tool-state' }, el('span', { class: 'spinner' }))));
  }
  return el('span');
}

function renderFooter(turn) {
  const s = turn.stats;
  const parts = [];
  if (s.durationMs != null) parts.push(fmtDuration(s.durationMs));
  if (s.costUsd != null && (COSTS || s.costUsd)) parts.push(`$${s.costUsd < 0.01 ? s.costUsd.toFixed(4) : s.costUsd.toFixed(3)}`);
  const tk = s.tokens ?? {};
  const inTok = (tk.input ?? 0) + (tk.cacheRead ?? 0) + (tk.cacheCreation ?? 0);
  if (inTok || tk.output) parts.push(`${fmtTokens(inTok)} in · ${fmtTokens(tk.output)} out`);
  if (turn.model) parts.push(turn.model.replace(/^claude-/, ''));
  const foot = el('div', { class: 'turn-foot', title: `input ${tk.input ?? 0}, cache read ${tk.cacheRead ?? 0}, cache write ${tk.cacheCreation ?? 0}, output ${tk.output ?? 0}` });
  for (const p of parts) foot.append(el('span', { text: p }));
  return foot;
}
