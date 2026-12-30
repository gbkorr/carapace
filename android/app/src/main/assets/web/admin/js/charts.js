// Hand-rolled SVG charts for the stats section: a connection timeline (one row per client, a bar
// per connection span) and single-series column charts (cost, turns per day/hour). Colours come
// from CSS (admin.css: --series-1, grid and text tokens); every value is also in the data table
// under each chart; hover and keyboard focus show a tooltip. Labels are set as textContent.

import { niceTicks, stepAt, timeTicks } from './statsmodel.js';
import { clock, day, dateTime, duration, shortId, usd } from './format.js';

const NS = 'http://www.w3.org/2000/svg';

function svgEl(name, attrs = {}, ...kids) {
  const e = document.createElementNS(NS, name);
  for (const [k, v] of Object.entries(attrs)) if (v != null) e.setAttribute(k, String(v));
  for (const k of kids) e.append(k);
  return e;
}

function text(x, y, s, cls, anchor = 'start') {
  const t = svgEl('text', { x, y, class: cls, 'text-anchor': anchor });
  t.textContent = s;
  return t;
}

/** A tooltip div inside [box]: lines of [value, label]. */
function tooltip(box) {
  let tip = box.querySelector(':scope > .tip');
  if (!tip) {
    tip = document.createElement('div');
    tip.className = 'tip';
    tip.hidden = true;
    tip.setAttribute('role', 'status');
    box.append(tip);
  }
  return {
    show(rows, x, y) {
      tip.replaceChildren(...rows.map(([v, l]) => {
        const r = document.createElement('div');
        const b = document.createElement('strong');
        b.textContent = v;
        r.append(b);
        if (l) { const s = document.createElement('span'); s.textContent = ` ${l}`; r.append(s); }
        return r;
      }));
      tip.hidden = false;
      const bw = box.clientWidth;
      const tw = tip.offsetWidth;
      const left = Math.max(4, Math.min(bw - tw - 4, x - tw / 2));
      tip.style.left = `${left}px`;
      tip.style.top = `${Math.max(0, y - tip.offsetHeight - 10)}px`;
    },
    hide() { tip.hidden = true; },
  };
}

/** Wires hover and focus on [target] to the tooltip with [rows()]. */
function hover(box, target, rows) {
  const tip = tooltip(box);
  const at = () => {
    const br = box.getBoundingClientRect();
    const r = target.getBoundingClientRect();
    return [r.left - br.left + r.width / 2, r.top - br.top];
  };
  target.addEventListener('pointerenter', () => { target.classList.add('hot'); tip.show(rows(), ...at()); });
  target.addEventListener('pointerleave', () => { target.classList.remove('hot'); tip.hide(); });
  target.addEventListener('focus', () => { target.classList.add('hot'); tip.show(rows(), ...at()); });
  target.addEventListener('blur', () => { target.classList.remove('hot'); tip.hide(); });
}

function xAxis(svg, x0, x1, y, from, to, scale) {
  svg.append(svgEl('line', { x1: x0, x2: x1, y1: y, y2: y, class: 'axis' }));
  const ticks = timeTicks(from, to, Math.max(2, Math.floor((x1 - x0) / 80)));
  for (const tk of ticks) {
    const x = scale(tk.t);
    if (x < x0 - 1 || x > x1 + 1) continue;
    svg.append(svgEl('line', { x1: x, x2: x, y1: y, y2: y + 4, class: 'axis' }));
    const s = tk.unit === 'hour' ? (new Date(tk.t).getHours() === 0 ? day(tk.t) : clock(tk.t)) : day(tk.t);
    svg.append(text(x, y + 16, s, 'tick', 'middle'));
  }
}

/**
 * The connection timeline. rows: model().clients; [from, to] the time range.
 * Each row: the client's address and short id, its spans as bars; open ones end in a ring.
 */
export function timeline(box, rows, from, to) {
  box.replaceChildren();
  if (!rows.length) {
    const p = document.createElement('p');
    p.className = 'muted empty';
    p.textContent = 'No connections in this period.';
    box.append(p);
    return;
  }
  const width = Math.max(280, box.clientWidth || 600);
  const labelW = width < 520 ? 104 : 150;
  const rowH = 40;
  const top = 6;
  const plotX0 = labelW + 8;
  const plotX1 = width - 10;
  const height = top + rows.length * rowH + 28;
  const scale = (t) => plotX0 + ((t - from) / (to - from)) * (plotX1 - plotX0);
  const svg = svgEl('svg', { viewBox: `0 0 ${width} ${height}`, width, height, class: 'chart-svg', role: 'img',
    'aria-label': `Connections per device, ${rows.length} devices` });
  // Gridlines at the time ticks.
  for (const tk of timeTicks(from, to, Math.max(2, Math.floor((plotX1 - plotX0) / 80)))) {
    const x = scale(tk.t);
    if (x >= plotX0 && x <= plotX1) svg.append(svgEl('line', { x1: x, x2: x, y1: top, y2: top + rows.length * rowH, class: 'grid' }));
  }
  rows.forEach((row, i) => {
    const y = top + i * rowH;
    if (i > 0) svg.append(svgEl('line', { x1: 0, x2: plotX1, y1: y, y2: y, class: 'grid' }));
    svg.append(text(0, y + 17, row.remote || 'unknown address', 'row-label'));
    svg.append(text(0, y + 32, `${shortId(row.client)} · ${duration(row.totalMs)}`, 'row-sub'));
    const cy = y + rowH / 2;
    for (const s of row.spans) {
      const x0 = scale(s.t0);
      const w = Math.max(3, scale(s.t1) - x0);
      const g = svgEl('g', { class: s.open ? 'span open' : 'span', tabindex: 0,
        'aria-label': `${row.remote ?? ''} ${dateTime(s.t0)}, ${duration(s.t1 - s.t0)}${s.open ? ', still open' : ''}` });
      g.append(svgEl('rect', { x: x0 - 2, y: y + 4, width: w + 4, height: rowH - 8, class: 'hit' }));
      g.append(svgEl('rect', { x: x0, y: cy - 6, width: w, height: 12, rx: Math.min(4, w / 2), class: 'bar' }));
      if (s.open) g.append(svgEl('circle', { cx: x0 + w, cy, r: 5, class: 'end' }));
      svg.append(g);
      hover(box, g, () => [
        [duration(s.t1 - s.t0), s.open ? 'so far (still connected)' : 'connected'],
        [`${dateTime(s.t0)} – ${s.open ? 'now' : clock(s.t1)}`, ''],
        [String(s.count), s.count === 1 ? 'connection' : 'connections (merged)'],
        [String(s.sessions), s.sessions === 1 ? 'session' : 'sessions'],
        [row.remote ?? '?', `client ${shortId(row.client)}`],
      ]);
    }
  });
  xAxis(svg, plotX0, plotX1, top + rows.length * rowH, from, to, scale);
  box.append(svg);
}

/**
 * A column chart of one measure per bucket. buckets: model().buckets; value(b) → number;
 * fmt(v) → label; name: what's measured ("Cost").
 */
export function columns(box, buckets, value, fmt, name) {
  box.replaceChildren();
  const width = Math.max(280, box.clientWidth || 600);
  const height = 190;
  const left = 52, right = 8, top = 10, bottom = 26;
  const plotH = height - top - bottom;
  const vals = buckets.map(value);
  const max = Math.max(0, ...vals);
  const ticks = niceTicks(max || 1);
  const ymax = ticks[ticks.length - 1];
  const y = (v) => top + plotH - (v / ymax) * plotH;
  const svg = svgEl('svg', { viewBox: `0 0 ${width} ${height}`, width, height, class: 'chart-svg', role: 'img',
    'aria-label': `${name} per ${buckets[0]?.unit ?? 'day'}` });
  for (const tv of ticks) {
    svg.append(svgEl('line', { x1: left, x2: width - right, y1: y(tv), y2: y(tv), class: tv === 0 ? 'axis' : 'grid' }));
    svg.append(text(left - 6, y(tv) + 4, fmt(tv), 'tick', 'end'));
  }
  const n = buckets.length || 1;
  const slot = (width - left - right) / n;
  const bw = Math.max(1, Math.min(24, slot * 0.7));
  const from = buckets[0]?.t0 ?? 0;
  const to = buckets[buckets.length - 1]?.t1 ?? 1;
  buckets.forEach((b, i) => {
    const v = vals[i];
    const cx = left + slot * (i + 0.5);
    const g = svgEl('g', { class: 'col', tabindex: v > 0 ? 0 : -1,
      'aria-label': `${label(b)}: ${fmt(v)}` });
    g.append(svgEl('rect', { x: cx - slot / 2, y: top, width: slot, height: plotH, class: 'hit' }));
    if (v > 0) {
      const h = Math.max(1, y(0) - y(v));
      const r = Math.min(4, bw / 2, h);
      const x0 = cx - bw / 2, x1 = cx + bw / 2, yb = y(0), yt = yb - h;
      // Rounded at the data end, square at the baseline.
      g.append(svgEl('path', { class: 'bar', d: `M${x0},${yb} V${yt + r} Q${x0},${yt} ${x0 + r},${yt} H${x1 - r} Q${x1},${yt} ${x1},${yt + r} V${yb} Z` }));
    }
    svg.append(g);
    hover(box, g, () => [[fmt(v), name.toLowerCase()], [label(b), '']]);
  });
  const scale = (t) => left + ((t - from) / (to - from)) * (width - left - right);
  xAxis(svg, left, width - right, y(0), from, to, scale);
  box.append(svg);
}

function empty(box, msg) {
  const p = document.createElement('p');
  p.className = 'muted empty';
  p.textContent = msg;
  box.append(p);
}

const pctText = (v) => (v == null ? '–' : `${Math.round(v)} %`);

/**
 * The plan's 5-hour and weekly usage over [from, to] as two step lines (statsmodel's
 * usageSteps: a reading holds until the next or its window's reset), 0–100 %. One axis, a legend
 * above, the lines' names at their ends; a crosshair with both values on hover, touch and the
 * arrow keys (the records are also in the table under it).
 */
export function usageLines(box, steps, from, to) {
  box.replaceChildren();
  const series = [
    { key: 'five', name: '5-hour', cls: 's1', steps: steps?.five ?? [] },
    { key: 'week', name: 'Weekly', cls: 's2', steps: steps?.week ?? [] },
  ];
  if (!series.some((s) => s.steps.length)) {
    empty(box, 'No usage readings in this period yet (they’re recorded from now on, as turns report them).');
    return;
  }
  const legend = document.createElement('div');
  legend.className = 'legend';
  for (const s of series) {
    const item = document.createElement('span');
    const sw = document.createElement('span');
    sw.className = `swatch line ${s.cls}`;
    item.append(sw, document.createTextNode(`${s.name} window`));
    legend.append(item);
  }
  box.append(legend);
  const width = Math.max(280, box.clientWidth || 600);
  const height = 190;
  const left = 44, right = 54, top = 10, bottom = 26;
  const plotH = height - top - bottom;
  const x = (t) => left + ((t - from) / (to - from)) * (width - left - right);
  const y = (v) => top + plotH - (Math.min(100, Math.max(0, v)) / 100) * plotH;
  const svg = svgEl('svg', { viewBox: `0 0 ${width} ${height}`, width, height, class: 'chart-svg', role: 'img',
    'aria-label': 'The plan’s 5-hour and weekly usage over time, in percent' });
  for (const tv of [0, 25, 50, 75, 100]) {
    svg.append(svgEl('line', { x1: left, x2: width - right, y1: y(tv), y2: y(tv), class: tv === 0 ? 'axis' : 'grid' }));
    svg.append(text(left - 6, y(tv) + 4, `${tv} %`, 'tick', 'end'));
  }
  const ends = [];
  for (const s of series) {
    if (!s.steps.length) continue;
    // A step line: level until the next reading or the reset, then straight down or up; gaps stay gaps.
    let d = '';
    let prev = null;
    for (const st of s.steps) {
      d += prev && prev.t1 === st.t0 ? ` V${y(st.v)} H${x(st.t1)}` : ` M${x(st.t0)},${y(st.v)} H${x(st.t1)}`;
      prev = st;
    }
    svg.append(svgEl('path', { d: d.trim(), class: `line ${s.cls}` }));
    const last = s.steps[s.steps.length - 1];
    // A dot at the latest value, so a line that has only just begun still shows.
    svg.append(svgEl('circle', { cx: x(last.t1), cy: y(last.v), r: 3.5, class: `dot ${s.cls}` }));
    ends.push({ s, v: last.v, y: y(last.v), x: x(last.t1) });
  }
  // The names at the lines' ends (text ink, not the series colour), apart if they'd collide.
  ends.sort((a, b) => a.y - b.y);
  if (ends.length === 2 && ends[1].y - ends[0].y < 13) { const mid = (ends[0].y + ends[1].y) / 2; ends[0].y = mid - 7; ends[1].y = mid + 7; }
  for (const e of ends) svg.append(text(e.x + 6, e.y + 4, `${e.s.key === 'five' ? '5h' : 'week'} ${pctText(e.v)}`, 'end-label'));
  const scale = (t) => x(t);
  xAxis(svg, left, width - right, y(0), from, to, scale);
  // Crosshair.
  const cross = svgEl('line', { x1: 0, x2: 0, y1: top, y2: top + plotH, class: 'crosshair', visibility: 'hidden' });
  const dots = series.map((s) => svgEl('circle', { r: 4, class: `dot ${s.cls}`, visibility: 'hidden' }));
  svg.append(cross, ...dots);
  const hit = svgEl('rect', { x: left, y: top, width: width - left - right, height: plotH, class: 'hit-area', tabindex: 0,
    'aria-label': 'Usage over time: use the arrow keys to read the values' });
  svg.append(hit);
  box.append(svg);
  const tip = tooltip(box);
  let at = null;
  const show = (t) => {
    t = Math.max(from, Math.min(to, t));
    at = t;
    const px = x(t);
    cross.setAttribute('x1', px); cross.setAttribute('x2', px); cross.setAttribute('visibility', 'visible');
    const vals = series.map((s) => stepAt(s.steps, t));
    vals.forEach((v, i) => {
      if (v == null) { dots[i].setAttribute('visibility', 'hidden'); return; }
      dots[i].setAttribute('cx', px); dots[i].setAttribute('cy', y(v)); dots[i].setAttribute('visibility', 'visible');
    });
    tip.show([[pctText(vals[0]), '5-hour window'], [pctText(vals[1]), 'weekly'], [dateTime(t), '']], px, svg.offsetTop + top + 70);
  };
  const hide = () => { cross.setAttribute('visibility', 'hidden'); dots.forEach((d) => d.setAttribute('visibility', 'hidden')); tip.hide(); };
  const fromEvent = (ev) => {
    const r = svg.getBoundingClientRect();
    const px = ((ev.clientX - r.left) / r.width) * width;
    return from + ((px - left) / (width - left - right)) * (to - from);
  };
  hit.addEventListener('pointermove', (ev) => show(fromEvent(ev)));
  hit.addEventListener('pointerdown', (ev) => show(fromEvent(ev)));
  hit.addEventListener('pointerleave', hide);
  hit.addEventListener('blur', hide);
  hit.addEventListener('focus', () => show(at ?? to));
  hit.addEventListener('keydown', (ev) => {
    const stepMs = (to - from) / 48;
    if (ev.key === 'ArrowLeft') { ev.preventDefault(); show((at ?? to) - stepMs); }
    else if (ev.key === 'ArrowRight') { ev.preventDefault(); show((at ?? to) + stepMs); }
    else if (ev.key === 'Escape') hide();
  });
}

/**
 * A donut of parts of a whole: slices [{label, costUsd, share}] (statsmodel's costByModel, in a
 * fixed order so each model keeps its colour, --series-1…6), with a 2 px surface gap between them;
 * the legend beside it names each with its value and share (the slices' colours alone don't).
 */
export function donut(box, slices, fmt = usd, what = 'cost') {
  box.replaceChildren();
  const parts = (slices ?? []).filter((s) => s.costUsd > 0);
  if (!parts.length) { empty(box, 'No turns in this period.'); return; }
  const size = 150, r = 64, inner = 40, c = size / 2;
  const total = parts.reduce((a, s) => a + s.costUsd, 0);
  const svg = svgEl('svg', { viewBox: `0 0 ${size} ${size}`, width: size, height: size, class: 'chart-svg donut', role: 'img',
    'aria-label': `${what === 'cost' ? 'Cost by model' : `${what[0].toUpperCase()}${what.slice(1)}`}: ${parts.map((s) => `${s.label} ${Math.round(s.share * 100)} %`).join(', ')}` });
  const pt = (a, rad) => [c + rad * Math.sin(a), c - rad * Math.cos(a)];
  let a0 = 0;
  parts.forEach((s, i) => {
    const sweep = (s.costUsd / total) * Math.PI * 2;
    const a1 = a0 + sweep;
    const cls = `slice s${(i % 6) + 1}`;
    let shape;
    if (parts.length === 1) {
      shape = svgEl('path', { class: cls, 'fill-rule': 'evenodd',
        d: `M${c},${c - r} A${r},${r} 0 1 1 ${c - 0.01},${c - r} Z M${c},${c - inner} A${inner},${inner} 0 1 0 ${c + 0.01},${c - inner} Z` });
    } else {
      const big = sweep > Math.PI ? 1 : 0;
      const [x0, y0] = pt(a0, r), [x1, y1] = pt(a1, r), [x2, y2] = pt(a1, inner), [x3, y3] = pt(a0, inner);
      shape = svgEl('path', { class: cls, d: `M${x0},${y0} A${r},${r} 0 ${big} 1 ${x1},${y1} L${x2},${y2} A${inner},${inner} 0 ${big} 0 ${x3},${y3} Z` });
    }
    const g = svgEl('g', { class: 'col', tabindex: 0, 'aria-label': `${s.label}: ${fmt(s.costUsd)}, ${Math.round(s.share * 100)} %` }, shape);
    svg.append(g);
    hover(box, g, () => [[fmt(s.costUsd), s.label], [`${Math.round(s.share * 100)} %`, `of the ${what}`]]);
    a0 = a1;
  });
  const legend = document.createElement('ul');
  legend.className = 'legend legend-list';
  parts.forEach((s, i) => {
    const li = document.createElement('li');
    const sw = document.createElement('span');
    sw.className = `swatch s${(i % 6) + 1}`;
    const name = document.createElement('span');
    name.className = 'name';
    name.textContent = s.label;
    const val = document.createElement('span');
    val.className = 'val';
    val.textContent = `${fmt(s.costUsd)} · ${Math.round(s.share * 100)} %`;
    li.append(sw, name, val);
    legend.append(li);
  });
  const wrap = document.createElement('div');
  wrap.className = 'donut-wrap';
  wrap.append(svg, legend);
  box.append(wrap);
}

function label(b) {
  if (b.unit === 'hour') return `${day(b.t0)}, ${clock(b.t0)}–${clock(b.t1)}`;
  if (b.unit === 'week') return `week of ${day(b.t0)}`;
  return day(b.t0);
}

export { label as bucketLabel };
