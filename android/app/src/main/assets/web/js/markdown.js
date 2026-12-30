// Markdown and code rendering. Everything Claude writes and every file is untrusted: Markdown is
// turned into HTML by marked and then sanitized by DOMPurify before it touches the DOM; code is
// highlighted by highlight.js, which escapes its input.

import { Marked } from '../vendor/marked.esm.js';
import '../vendor/purify.min.js';
import hljs from '../vendor/highlight/core.min.js';
import bash from '../vendor/highlight/languages/bash.min.js';
import c from '../vendor/highlight/languages/c.min.js';
import cpp from '../vendor/highlight/languages/cpp.min.js';
import css from '../vendor/highlight/languages/css.min.js';
import diff from '../vendor/highlight/languages/diff.min.js';
import dockerfile from '../vendor/highlight/languages/dockerfile.min.js';
import go from '../vendor/highlight/languages/go.min.js';
import ini from '../vendor/highlight/languages/ini.min.js';
import java from '../vendor/highlight/languages/java.min.js';
import javascript from '../vendor/highlight/languages/javascript.min.js';
import json from '../vendor/highlight/languages/json.min.js';
import kotlin from '../vendor/highlight/languages/kotlin.min.js';
import makefile from '../vendor/highlight/languages/makefile.min.js';
import markdown from '../vendor/highlight/languages/markdown.min.js';
import plaintext from '../vendor/highlight/languages/plaintext.min.js';
import python from '../vendor/highlight/languages/python.min.js';
import rust from '../vendor/highlight/languages/rust.min.js';
import shell from '../vendor/highlight/languages/shell.min.js';
import sql from '../vendor/highlight/languages/sql.min.js';
import typescript from '../vendor/highlight/languages/typescript.min.js';
import xml from '../vendor/highlight/languages/xml.min.js';
import yaml from '../vendor/highlight/languages/yaml.min.js';

const DOMPurify = globalThis.DOMPurify;

for (const [name, lang] of Object.entries({ bash, c, cpp, css, diff, dockerfile, go, ini, java, javascript, json,
  kotlin, makefile, markdown, plaintext, python, rust, shell, sql, typescript, xml, yaml })) {
  hljs.registerLanguage(name, lang);
}
hljs.configure({ ignoreUnescapedHTML: true });

const marked = new Marked({ gfm: true, breaks: false });

/** File extension → highlight.js language (null: plain text). */
const EXT = {
  sh: 'bash', bash: 'bash', zsh: 'bash', c: 'c', h: 'c', cc: 'cpp', cpp: 'cpp', cxx: 'cpp', hpp: 'cpp', css: 'css',
  diff: 'diff', patch: 'diff', go: 'go', ini: 'ini', toml: 'ini', cfg: 'ini', conf: 'ini', java: 'java',
  js: 'javascript', mjs: 'javascript', cjs: 'javascript', jsx: 'javascript', json: 'json', ipynb: 'json',
  kt: 'kotlin', kts: 'kotlin', md: 'markdown', markdown: 'markdown', py: 'python', pyw: 'python', rs: 'rust',
  sql: 'sql', ts: 'typescript', tsx: 'typescript', html: 'xml', htm: 'xml', xml: 'xml', svg: 'xml',
  yaml: 'yaml', yml: 'yaml', txt: null, log: null, csv: null,
};
const NAMES = { Dockerfile: 'dockerfile', Makefile: 'makefile', makefile: 'makefile', GNUmakefile: 'makefile' };

export function languageFor(path) {
  const base = path.split('/').pop();
  if (NAMES[base]) return NAMES[base];
  const ext = base.includes('.') ? base.split('.').pop().toLowerCase() : '';
  return EXT[ext] ?? null;
}

/** Highlighted HTML for [code] (escaped either way). */
export function highlight(code, lang) {
  if (lang && hljs.getLanguage(lang) && code.length < 300000) {
    try { return hljs.highlight(code, { language: lang, ignoreIllegals: true }).value; } catch { /* fall through */ }
  }
  return escapeHtml(code);
}

export function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[ch]);
}

// Links open elsewhere, never as this page; images only from this origin (the CSP enforces it
// too), with relative ones resolved against the file being viewed.
let imageBase = null; // {sessionId, dir, urlFor(path)} while rendering a file, else null
DOMPurify.addHook('afterSanitizeAttributes', (node) => {
  if (node.tagName === 'A') {
    const href = node.getAttribute('href') ?? '';
    if (/^(https?:|mailto:)/i.test(href)) {
      node.setAttribute('target', '_blank');
      node.setAttribute('rel', 'noopener noreferrer');
    } else if (href.startsWith('#')) {
      // in-page anchors: fine
    } else if (imageBase && href && !/^[a-z][a-z0-9+.-]*:/i.test(href)) {
      node.setAttribute('data-path', joinPath(imageBase.dir, href.split('#')[0]));
      node.setAttribute('href', '#');
    } else {
      // In a message: a relative or /work target is kept aside; js/files.js links it if the
      // file is there.
      if (!imageBase && href && !/^[a-z][a-z0-9+.-]*:/i.test(href) && !href.startsWith('//')) node.setAttribute('data-ref', href.slice(0, 400));
      node.removeAttribute('href');
    }
  }
  if (node.tagName === 'IMG') {
    const src = node.getAttribute('src') ?? '';
    if (imageBase && src && !/^[a-z][a-z0-9+.-]*:/i.test(src) && !src.startsWith('//') && !src.startsWith('/')) {
      node.setAttribute('src', imageBase.urlFor(joinPath(imageBase.dir, src)));
    } else if (!/^data:image\//i.test(src)) {
      node.setAttribute('data-blocked-src', src.slice(0, 200));
      node.removeAttribute('src');
      node.setAttribute('alt', `[image not loaded: ${node.getAttribute('alt') || src.slice(0, 80)}]`);
    }
    node.setAttribute('loading', 'lazy');
  }
});

/** Resolves [rel] against directory [dir] inside /work (no escaping above it). */
export function joinPath(dir, rel) {
  const out = dir ? dir.split('/').filter(Boolean) : [];
  for (const seg of decodeURIComponentSafe(rel).split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') out.pop(); else out.push(seg);
  }
  return out.join('/');
}

function decodeURIComponentSafe(s) {
  try { return decodeURIComponent(s); } catch { return s; }
}

const PURIFY = {
  USE_PROFILE: { html: true },
  FORBID_TAGS: ['style', 'form', 'input', 'button', 'textarea', 'select', 'option', 'iframe', 'frame', 'object', 'embed', 'link', 'meta', 'base'],
  FORBID_ATTR: ['style', 'srcset', 'action', 'formaction'],
  ALLOW_DATA_ATTR: false,
  RETURN_DOM_FRAGMENT: true,
};

/**
 * Markdown → a sanitized DocumentFragment, code blocks highlighted. [base]: when rendering a
 * file, {dir, urlFor} so its relative images and links resolve inside the session.
 */
export function renderMarkdown(text, base = null) {
  let html;
  try { html = marked.parse(String(text ?? '')); } catch { html = `<pre>${escapeHtml(text)}</pre>`; }
  imageBase = base;
  let frag;
  try { frag = DOMPurify.sanitize(html, PURIFY); } finally { imageBase = null; }
  // Images that weren't allowed to load: say so in text instead of a broken-image box.
  for (const img of frag.querySelectorAll('img[data-blocked-src]')) {
    const span = document.createElement('span');
    span.className = 'blocked-img';
    span.textContent = img.getAttribute('alt') || '[image]';
    span.title = img.getAttribute('data-blocked-src') || '';
    img.replaceWith(span);
  }
  for (const code of frag.querySelectorAll('pre > code')) {
    const m = /(?:^|\s)language-([\w+-]+)/.exec(code.className);
    const lang = m && hljs.getLanguage(m[1]) ? m[1] : null;
    if (lang) {
      // highlight() escapes its input, so this HTML holds only hljs's own spans.
      code.innerHTML = highlight(code.textContent, lang);
      code.classList.add('hljs');
    }
  }
  return frag;
}
