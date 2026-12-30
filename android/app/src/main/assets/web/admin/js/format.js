// Pure formatting helpers for the admin page (node --test tests/web/admin.test.mjs).

/** "45 s", "12 min", "3 h 5 min", "2 d 4 h". */
export function duration(ms) {
  if (!Number.isFinite(ms) || ms < 0) return '–';
  const s = Math.round(ms / 1000);
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min`;
  const h = Math.floor(m / 60);
  if (h < 48) return m % 60 ? `${h} h ${m % 60} min` : `${h} h`;
  const d = Math.floor(h / 24);
  return h % 24 ? `${d} d ${h % 24} h` : `${d} d`;
}

/** US dollars: "$0.00", "$0.034", "$1.25", "$12.3", "$1,234". */
export function usd(x) {
  if (!Number.isFinite(x)) return '–';
  if (x === 0) return '$0.00';
  if (Math.abs(x) < 0.1) return `$${x.toFixed(3)}`;
  if (Math.abs(x) < 10) return `$${x.toFixed(2)}`;
  if (Math.abs(x) < 1000) return `$${x.toFixed(1)}`;
  return `$${Math.round(x).toLocaleString('en-US')}`;
}

/** Counts: 1,284 below 10 000, then 12.9K, 4.2M. */
export function compact(n) {
  if (!Number.isFinite(n)) return '–';
  const a = Math.abs(n);
  if (a < 10000) return Math.round(n).toLocaleString('en-US');
  if (a < 1e6) return `${trim(n / 1e3)}K`;
  if (a < 1e9) return `${trim(n / 1e6)}M`;
  return `${trim(n / 1e9)}B`;
}

function trim(x) {
  const s = Math.abs(x) < 100 ? x.toFixed(1) : x.toFixed(0);
  return s.endsWith('.0') ? s.slice(0, -2) : s;
}

export function bytes(n) {
  if (!Number.isFinite(n)) return '–';
  if (n < 1024) return `${n} B`;
  if (n < 1024 ** 2) return `${trim(n / 1024)} KB`;
  if (n < 1024 ** 3) return `${trim(n / 1024 ** 2)} MB`;
  return `${trim(n / 1024 ** 3)} GB`;
}

/** "just now", "5 min ago", "3 h ago", "2 d ago". */
export function ago(t, now) {
  const d = now - t;
  if (d < 45000) return 'just now';
  return `${duration(d)} ago`;
}

const pad = (n) => String(n).padStart(2, '0');

/** Local "HH:MM". */
export function clock(t) {
  const d = new Date(t);
  return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** Local "Dec 23". */
export function day(t) {
  const d = new Date(t);
  return `${MONTHS[d.getMonth()]} ${d.getDate()}`;
}

/** Local "Dec 23, 14:05". */
export function dateTime(t) {
  return `${day(t)}, ${clock(t)}`;
}

/** A client id shown short (they're random; the remote address says more). */
export function shortId(id) {
  return id ? String(id).slice(0, 6) : '?';
}
