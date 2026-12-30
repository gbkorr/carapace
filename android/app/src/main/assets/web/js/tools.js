// Tool calls: one-line summaries and which tools may change files. Pure; no DOM.

/** Tools whose results may have changed /work (the file tree refreshes after them); `execute`: a code-mode tool (OpenCarapace's agent has one). */
export const FILE_TOOLS = new Set(['Write', 'Edit', 'MultiEdit', 'NotebookEdit', 'Bash', 'Task', 'Agent', 'execute']);

/** /work/a/b → a/b (paths in the session are shown relative to /work). */
export function relWork(p) {
  if (typeof p !== 'string') return '';
  if (p === '/work') return '.';
  return p.startsWith('/work/') ? p.slice(6) : p;
}

function firstLine(s, max = 160) {
  const line = String(s ?? '').split('\n').find((l) => l.trim()) ?? '';
  const t = line.trim();
  return t.length > max ? t.slice(0, max - 1) + '…' : t;
}

/** A short summary of a tool call for its card header. */
export function toolSummary(name, input) {
  const i = input && typeof input === 'object' ? input : {};
  switch (name) {
    case 'Bash': return firstLine(i.command);
    case 'Read': case 'Write': case 'Edit': case 'MultiEdit': case 'NotebookEdit':
      return relWork(i.file_path ?? i.notebook_path ?? '');
    case 'Glob': return firstLine(i.pattern) + (i.path ? `  in ${relWork(i.path)}` : '');
    case 'Grep': return firstLine(i.pattern) + (i.path ? `  in ${relWork(i.path)}` : '');
    case 'WebFetch': return firstLine(i.url);
    case 'WebSearch': return firstLine(i.query);
    case 'Task': case 'Agent': return firstLine(i.description ?? i.prompt);
    case 'TodoWrite': return Array.isArray(i.todos) ? `${i.todos.length} item${i.todos.length === 1 ? '' : 's'}` : '';
    case 'BashOutput': case 'KillShell': case 'KillBash': return firstLine(i.bash_id ?? i.shell_id ?? '');
    default: {
      for (const v of Object.values(i)) if (typeof v === 'string' && v.trim()) return firstLine(v);
      return '';
    }
  }
}

/** Text of a tool_result's content (a string, or blocks: text kept, images noted). */
export function resultText(content) {
  if (content == null) return '';
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content.map((b) => {
      if (!b || typeof b !== 'object') return String(b ?? '');
      if (b.type === 'text') return b.text ?? '';
      if (b.type === 'image') return '[image]';
      return `[${b.type ?? 'content'}]`;
    }).join('\n');
  }
  return JSON.stringify(content);
}

/** Truncates [s] to [max] characters with a marker. */
export function cap(s, max) {
  s = String(s ?? '');
  return s.length > max ? s.slice(0, max) + `\n… (${s.length - max} more characters)` : s;
}
