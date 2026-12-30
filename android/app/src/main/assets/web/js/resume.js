// "Resume in a new session": the first prompt of the new session carries the old conversation
// as context (its files are gone). Pure.

import { RESUME_OPEN, RESUME_CLOSE } from './reduce.js';
import { toolSummary } from './tools.js';

export const RESUME_MAX = 60000; // characters of transcript sent

function turnText(t) {
  const out = [];
  if (t.prompt) out.push(`[User]\n${t.prompt.trim()}`);
  const parts = [];
  for (const it of t.items) {
    if (it.k === 'text') parts.push(it.text.trim());
    else if (it.k === 'tool') {
      parts.push(`(tool ${it.name}: ${toolSummary(it.name, it.input)}${it.isError ? ' — failed' : ''})`);
      // A sub-agent's report is what Claude went on (cut short: the transcript is a summary).
      if (it.task && !it.task.bg && it.result) parts.push(`(sub-agent report: ${it.result.trim().slice(0, 2000)})`);
    } else if (it.k === 'report') parts.push(`(background sub-agent "${it.description}" reported: ${String(it.summary ?? '').trim().slice(0, 2000)})`);
    else if (it.k === 'error') parts.push(`(error: ${it.text.split('\n')[0]})`);
    else if (it.k === 'note' && it.text === 'Interrupted.') parts.push('(interrupted by the user)');
  }
  if (parts.length) out.push(`[Claude]\n${parts.join('\n')}`);
  return out.join('\n\n');
}

/** The first prompt of a resumed conversation: the transcript, then what the user typed. */
export function buildResumePrompt(conv, userText, max = RESUME_MAX) {
  const blocks = conv.turns.filter((t) => !t.pending && (t.prompt || t.items.length)).map(turnText);
  // Keep the most recent turns that fit.
  const kept = [];
  let size = 0;
  for (let i = blocks.length - 1; i >= 0; i--) {
    if (size + blocks[i].length > max && kept.length) break;
    kept.unshift(blocks[i].length > max ? blocks[i].slice(0, max) + '\n…' : blocks[i]);
    size += blocks[i].length;
  }
  const omitted = blocks.length - kept.length + (conv.dropped ?? 0);
  const head = 'This continues an earlier conversation from a Carapace session that was deleted after it sat idle. ' +
    'Its files in /work are gone: anything below that was in /work no longer exists unless it is re-created. ' +
    'The transcript follows (tool calls in brief), then my new message.' +
    (omitted > 0 ? ` (${omitted} earlier turn${omitted === 1 ? '' : 's'} omitted.)` : '');
  return `${RESUME_OPEN}\n${head}\n\n${kept.join('\n\n')}\n${RESUME_CLOSE}\n\n${userText}`;
}
