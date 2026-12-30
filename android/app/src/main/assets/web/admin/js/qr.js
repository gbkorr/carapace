// A QR code as an SVG element (one path of dark modules), from the vendored qrcode-generator
// (../../vendor/qrcode.mjs, vendor/README.md). Built with the DOM: no innerHTML, no inline styles.

import qrcode from '../../vendor/qrcode.mjs';

/** The dark modules of [text] (error correction M): {size, dark(r, c)}. */
export function matrix(text) {
  const q = qrcode(0, 'M');
  q.addData(text, 'Byte');
  q.make();
  const size = q.getModuleCount();
  return { size, dark: (r, c) => q.isDark(r, c) };
}

/** An <svg> of [text] with a 4-module quiet zone. */
export function qrSvg(text) {
  const { size, dark } = matrix(text);
  const quiet = 4;
  const n = size + quiet * 2;
  let d = '';
  for (let r = 0; r < size; r++) {
    for (let c = 0; c < size; c++) if (dark(r, c)) d += `M${c + quiet},${r + quiet}h1v1h-1z`;
  }
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', `0 0 ${n} ${n}`);
  svg.setAttribute('shape-rendering', 'crispEdges');
  svg.setAttribute('aria-hidden', 'true');
  const bg = document.createElementNS(NS, 'rect');
  bg.setAttribute('width', n); bg.setAttribute('height', n); bg.setAttribute('fill', '#fff');
  const p = document.createElementNS(NS, 'path');
  p.setAttribute('d', d);
  p.setAttribute('class', 'qr-dark');
  svg.append(bg, p);
  return svg;
}
