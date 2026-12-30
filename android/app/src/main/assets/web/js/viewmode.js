// What the file viewer shows first for a file (pure; node --test):
// HTML and Markdown open as their preview (HTML as its page of the session's site, in a frame;
// Markdown rendered and sanitized), with "Show source" beside it; other text opens as code.

export const IMAGE = /\.(png|jpe?g|gif|webp|svg|bmp|ico|avif)$/i;
export const HTML = /\.(html?|xhtml)$/i;
export const MD = /\.(md|markdown|mdown)$/i;

/** {kind: 'html'|'markdown'|'image'|'text', start: 'preview'|'source'} for a file name. */
export function viewFor(name) {
  if (IMAGE.test(name)) return { kind: 'image', start: 'preview' };
  if (HTML.test(name)) return { kind: 'html', start: 'preview' };
  if (MD.test(name)) return { kind: 'markdown', start: 'preview' };
  return { kind: 'text', start: 'source' };
}

/** The toggle's label while [showing] is shown. */
export function toggleLabel(showing) {
  return showing === 'preview' ? 'Show source' : 'Show preview';
}
