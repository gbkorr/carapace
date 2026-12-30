// The admin page's "Open-source licenses" (notices.html): licenses/index.json, which the build
// makes (android/app/notices.gradle), as a list; an entry's license text is fetched when it's
// first opened. Text only (textContent), never HTML from the files.

import { AGENT } from './flavor.js';

const $ = (s) => document.querySelector(s);

// The flavor's words for where its agent comes from (admin/js/flavor.js; the page says Claude Code's).
if (AGENT.license) $('#agent-source').textContent = AGENT.license;

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

function entry(n) {
  const li = el('li', 'notice');
  const d = el('details');
  const s = el('summary');
  s.append(el('span', 'notice-name', n.name), el('span', 'notice-license', n.license));
  d.append(s);
  if (n.note) d.append(el('p', 'note', n.note));
  if (n.url) {
    const p = el('p', 'note');
    const a = el('a', null, n.url);
    a.href = n.url; // opens in the browser (MainActivity: links off the admin page go outside)
    a.rel = 'noopener';
    p.append(a);
    d.append(p);
  }
  if (n.text) {
    const pre = el('pre', 'license-text', 'Loading…');
    d.append(pre);
    let loaded = false;
    d.addEventListener('toggle', async () => {
      if (!d.open || loaded) return;
      loaded = true;
      try {
        const r = await fetch(`licenses/${encodeURIComponent(n.text)}`);
        if (!r.ok) throw new Error(`HTTP ${r.status}`);
        pre.textContent = await r.text();
      } catch (e) {
        loaded = false;
        pre.textContent = `The license text couldn’t be loaded (${e.message}).`;
      }
    });
  }
  li.append(d);
  return li;
}

async function main() {
  try {
    const r = await fetch('licenses/index.json');
    if (!r.ok) throw new Error(`HTTP ${r.status}`);
    const index = await r.json();
    if (index.app) $('#notices-lead').textContent = `${index.app} and the open-source software in it, with their licenses. Tap one for its license text.`;
    $('#notices').replaceChildren(...(index.entries ?? []).map(entry));
  } catch (e) {
    const b = $('#notices-error');
    b.textContent = `The list couldn’t be loaded (${e.message}).`;
    b.hidden = false;
  }
}

main();
