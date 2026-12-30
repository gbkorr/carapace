// The cards tile in two columns in landscape: each card goes under the column
// that ends first, so a short card next to a tall one leaves no hole. CSS grid with small rows
// (admin.css → .layout.tiled): each card spans as many as its height needs, and the grid's
// auto-placement (sparse: it never goes back up) puts it in the first column with room. The DOM
// order stays the reading and focus order (cards are placed top to bottom in it). Below 860 px,
// one column, no spans.

/** Grid rows of [rowPx] a card [height] px tall needs, with [gapPx] under it. */
export function spanRows(height, rowPx, gapPx) {
  return Math.max(1, Math.ceil((height + gapPx) / rowPx));
}

export function tileCards(layout, mq = matchMedia('(min-width: 860px)')) {
  const ROW = 8; // .layout.tiled's grid-auto-rows
  const gap = () => parseFloat(getComputedStyle(layout).columnGap) || 16;
  const place = (el) => { el.style.gridRowEnd = `span ${spanRows(el.getBoundingClientRect().height, ROW, gap())}`; };
  const all = () => {
    layout.classList.toggle('tiled', mq.matches);
    for (const el of layout.children) {
      if (mq.matches) place(el);
      else el.style.gridRowEnd = '';
    }
  };
  // A card's height changes (content loads, a table grows, the window narrows): only its span moves.
  const ro = new ResizeObserver((entries) => { if (mq.matches) for (const e of entries) place(e.target); });
  for (const el of layout.children) ro.observe(el);
  mq.addEventListener('change', all);
  all();
}
