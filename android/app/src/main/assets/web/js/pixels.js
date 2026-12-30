// The logo is pixel art drawn with shape-rendering: crispEdges, so each crab pixel snaps to whole
// screen pixels. At a fractional devicePixelRatio (2.75 on many phones) that makes some crab pixels
// 2 screen pixels wide and others 3. The logo sizes in the CSS are multiplied by --px-snap, which
// nudges them so a crab pixel is a whole number of screen pixels. Shared with the admin page.

/** The factor for [dpr]: round(dpr) / dpr, or 1 when that would change the size by more than 20 %. */
export function pixelSnap(dpr) {
  if (!(dpr > 0)) return 1;
  const f = Math.max(1, Math.round(dpr)) / dpr;
  return Math.abs(f - 1) <= 0.2 ? f : 1;
}

/** Sets --px-snap on the root element now and whenever the ratio changes (zoom, another screen). */
export function snapPixelArt(win = globalThis) {
  const set = () => win.document.documentElement.style.setProperty('--px-snap', String(pixelSnap(win.devicePixelRatio)));
  set();
  win.addEventListener('resize', set);
}
