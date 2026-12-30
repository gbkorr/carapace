// In-page dialogs instead of the browser's alert/confirm: browsers dislike native
// dialogs (some suppress them, they block the page, and they can't follow the theme). Both pages
// use it (the chat page and the admin page in the app's WebView). A modal <dialog> (the page
// behind is inert), labelled by its title and message; Tab stays inside, Esc cancels, Enter
// confirms (on a button: that button). Styles: theme.css (.dlg).

let seq = 0;

/** The message's paragraphs (split at blank lines; single newlines kept as line breaks). */
export function paragraphs(message) {
  return String(message ?? '').split(/\n\s*\n/).map((p) => p.trim()).filter(Boolean);
}

/**
 * What a key does in an open dialog: 'ok' (Enter outside a button), 'wrap-first' / 'wrap-last'
 * (Tab past the last or Shift+Tab before the first control), or null (left to the browser; Esc
 * is the dialog's own `cancel` event).
 */
export function keyAction(key, { shift = false, onButton = false, index = -1, count = 0 } = {}) {
  if (key === 'Enter' && !onButton) return 'ok';
  if (key === 'Tab' && count) {
    if (!shift && index === count - 1) return 'wrap-first';
    if (shift && index <= 0) return 'wrap-last';
  }
  return null;
}

/**
 * Shows a dialog; resolves with true (OK) or false (Cancel, Esc). opts: {title, ok ('OK'),
 * cancel ('Cancel'; null: no Cancel button, an alert), danger (OK styled as a destructive
 * action)}. [doc]: the document (tests pass a fake one).
 */
export function showDialog(message, { title = null, ok = 'OK', cancel = 'Cancel', danger = false } = {}, doc = globalThis.document) {
  return new Promise((resolve) => {
    const id = `dlg-${++seq}`;
    const mk = (tag, cls, text) => {
      const e = doc.createElement(tag);
      if (cls) e.className = cls;
      if (text != null) e.textContent = text;
      return e;
    };
    const d = mk('dialog', 'dlg');
    d.setAttribute('role', cancel == null ? 'alertdialog' : 'dialog');
    d.setAttribute('aria-modal', 'true');
    const body = mk('div', 'dlg-body');
    body.id = `${id}-msg`;
    for (const p of paragraphs(message)) body.append(mk('p', null, p));
    d.setAttribute('aria-describedby', body.id);
    if (title) {
      const h = mk('h2', 'dlg-title', title);
      h.id = `${id}-title`;
      d.setAttribute('aria-labelledby', h.id);
      d.append(h);
    } else d.setAttribute('aria-labelledby', body.id);
    const okBtn = mk('button', `btn ${danger ? 'btn-stop' : 'btn-primary'}`, ok);
    okBtn.type = 'button';
    const buttons = [okBtn];
    const row = mk('div', 'dlg-actions');
    if (cancel != null) {
      const no = mk('button', 'btn', cancel);
      no.type = 'button';
      no.addEventListener('click', () => done(false));
      row.append(no);
      buttons.unshift(no);
    }
    row.append(okBtn);
    d.append(body, row);
    let settled = false;
    const done = (v) => {
      if (settled) return;
      settled = true;
      d.close?.();
      d.remove();
      resolve(v);
    };
    okBtn.addEventListener('click', () => done(true));
    // Esc (the dialog's cancel event; also the Android back gesture in some WebViews).
    d.addEventListener('cancel', (ev) => { ev.preventDefault(); done(false); });
    d.addEventListener('keydown', (ev) => {
      const index = buttons.indexOf(doc.activeElement);
      const a = keyAction(ev.key, { shift: ev.shiftKey, onButton: index >= 0, index, count: buttons.length });
      if (!a) return;
      ev.preventDefault();
      if (a === 'ok') done(true);
      else (a === 'wrap-first' ? buttons[0] : buttons.at(-1)).focus();
    });
    doc.body.append(d);
    if (d.showModal) d.showModal(); else d.setAttribute('open', '');
    okBtn.focus();
  });
}

/** confirm(): true for OK. */
export function confirmDialog(message, opts = {}, doc = globalThis.document) {
  return showDialog(message, opts, doc);
}

/** alert(): one button; resolves when it's closed. */
export function alertDialog(message, opts = {}, doc = globalThis.document) {
  return showDialog(message, { ...opts, cancel: null }, doc).then(() => undefined);
}
