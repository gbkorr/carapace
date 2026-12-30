// The in-page dialogs (js/dialog.js) with a small fake DOM, and the viewer's first
// view (js/viewmode.js).
import test from 'node:test';
import assert from 'node:assert/strict';
import { showDialog, confirmDialog, alertDialog, paragraphs, keyAction } from '../../android/app/src/main/assets/web/js/dialog.js';
import { viewFor, toggleLabel } from '../../android/app/src/main/assets/web/js/viewmode.js';

class FakeEl {
  constructor(doc, tag) { this.doc = doc; this.tagName = tag.toUpperCase(); this.children = []; this.attrs = {}; this.listeners = {}; this.textContent = ''; this.parent = null; }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  getAttribute(k) { return this.attrs[k] ?? null; }
  append(...kids) { for (const k of kids) { k.parent = this; this.children.push(k); } }
  remove() { if (this.parent) this.parent.children = this.parent.children.filter((c) => c !== this); this.parent = null; }
  addEventListener(t, f) { (this.listeners[t] ??= []).push(f); }
  dispatch(t, ev = {}) { const e = { preventDefault() { e.defaultPrevented = true; }, ...ev }; for (const f of this.listeners[t] ?? []) f(e); return e; }
  click() { this.dispatch('click'); }
  focus() { this.doc.activeElement = this; }
  showModal() { this.open = true; }
  close() { this.open = false; }
  all(pred, out = []) { for (const c of this.children) { if (pred(c)) out.push(c); c.all(pred, out); } return out; }
}
function fakeDoc() {
  const doc = { activeElement: null, createElement: (t) => new FakeEl(doc, t) };
  doc.body = new FakeEl(doc, 'body');
  return doc;
}
const dialogOf = (doc) => doc.body.children.find((c) => c.tagName === 'DIALOG');
const buttons = (doc) => dialogOf(doc).all((c) => c.tagName === 'BUTTON');

test('dialog: OK, Cancel, Esc, Enter; modal, labelled, removed after', async () => {
  let doc = fakeDoc();
  let p = showDialog('Delete it?\n\nIts files go too.', { title: 'Delete', ok: 'Delete', danger: true }, doc);
  const d = dialogOf(doc);
  assert.equal(d.open, true);
  assert.equal(d.getAttribute('aria-modal'), 'true');
  assert.equal(d.getAttribute('role'), 'dialog');
  const title = d.children.find((c) => c.tagName === 'H2');
  assert.equal(d.getAttribute('aria-labelledby'), title.id);
  assert.equal(title.textContent, 'Delete');
  const msg = d.all((c) => c.tagName === 'P').map((c) => c.textContent);
  assert.deepEqual(msg, ['Delete it?', 'Its files go too.']);
  const [cancel, ok] = buttons(doc);
  assert.deepEqual([cancel.textContent, ok.textContent], ['Cancel', 'Delete']);
  assert.match(ok.className, /btn-stop/);
  assert.equal(doc.activeElement, ok); // OK has the focus, as confirm()'s
  ok.click();
  assert.equal(await p, true);
  assert.equal(dialogOf(doc), undefined);

  doc = fakeDoc();
  p = confirmDialog('Sure?', {}, doc);
  buttons(doc)[0].click();
  assert.equal(await p, false);

  doc = fakeDoc();
  p = confirmDialog('Sure?', {}, doc);
  const esc = dialogOf(doc).dispatch('cancel');
  assert.ok(esc.defaultPrevented);
  assert.equal(await p, false);

  doc = fakeDoc();
  p = confirmDialog('Sure?', {}, doc);
  doc.activeElement = null; // e.g. the dialog itself
  dialogOf(doc).dispatch('keydown', { key: 'Enter' });
  assert.equal(await p, true);

  // Tab wraps inside the dialog.
  doc = fakeDoc();
  p = confirmDialog('Sure?', {}, doc);
  const [c2, o2] = buttons(doc);
  o2.focus();
  dialogOf(doc).dispatch('keydown', { key: 'Tab' });
  assert.equal(doc.activeElement, c2);
  dialogOf(doc).dispatch('keydown', { key: 'Tab', shiftKey: true });
  assert.equal(doc.activeElement, o2);
  o2.click();
  await p;
});

test('dialog: alert has one button and resolves when closed', async () => {
  const doc = fakeDoc();
  const p = alertDialog('Failed: no network', {}, doc);
  assert.equal(dialogOf(doc).getAttribute('role'), 'alertdialog');
  assert.deepEqual(buttons(doc).map((b) => b.textContent), ['OK']);
  buttons(doc)[0].click();
  assert.equal(await p, undefined);
});

test('dialog: paragraphs and keys', () => {
  assert.deepEqual(paragraphs('a\n\n b \n\n\nc\nd'), ['a', 'b', 'c\nd']);
  assert.deepEqual(paragraphs(null), []);
  assert.equal(keyAction('Enter'), 'ok');
  assert.equal(keyAction('Enter', { onButton: true }), null); // the button's own click
  assert.equal(keyAction('Tab', { index: 1, count: 2 }), 'wrap-first');
  assert.equal(keyAction('Tab', { shift: true, index: 0, count: 2 }), 'wrap-last');
  assert.equal(keyAction('Tab', { index: 0, count: 2 }), null);
  assert.equal(keyAction('Escape'), null); // the dialog's cancel event
});

test('viewer: HTML and Markdown open as their preview, other text as source', () => {
  assert.deepEqual(viewFor('page.html'), { kind: 'html', start: 'preview' });
  assert.deepEqual(viewFor('INDEX.HTM'), { kind: 'html', start: 'preview' });
  assert.deepEqual(viewFor('notes/report.md'), { kind: 'markdown', start: 'preview' });
  assert.deepEqual(viewFor('README.markdown'), { kind: 'markdown', start: 'preview' });
  assert.deepEqual(viewFor('hello.py'), { kind: 'text', start: 'source' });
  assert.deepEqual(viewFor('chart.png'), { kind: 'image', start: 'preview' });
  assert.equal(toggleLabel('preview'), 'Show source');
  assert.equal(toggleLabel('source'), 'Show preview');
});
