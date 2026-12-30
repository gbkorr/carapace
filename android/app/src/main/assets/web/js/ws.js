// The session WebSocket: reconnects with backoff, pings to notice dead links (a phone asleep,
// Wi-Fi gone), and stops for good when the session is gone (4404 / 4410).

import { api } from './api.js';

export const GONE_CODES = new Set([4404, 4410]);

/** Reconnect delay for attempt [n] (0-based): 0.5 s doubling to 30 s, with jitter. */
export function backoff(n, rand = Math.random) {
  const base = Math.min(30000, 500 * 2 ** n);
  return Math.round(base * (0.75 + rand() * 0.5));
}

export class SessionSocket {
  /**
   * handlers: onHello(msg), onEvent(msg), onGone(code), onState('connecting'|'open'|'closed'|'gone')
   */
  constructor(sessionId, handlers) {
    this.id = sessionId;
    this.h = handlers;
    this.ws = null;
    this.attempt = 0;
    this.timer = null;
    this.pingTimer = null;
    this.pongDeadline = null;
    this.closed = false;
    this.state = 'closed';
    this._onWake = () => { if (!this.closed && this.state !== 'open') this.reconnectNow(); };
    window.addEventListener('online', this._onWake);
    document.addEventListener('visibilitychange', this._onVisible = () => {
      if (document.visibilityState === 'visible') {
        if (this.state === 'open') this._ping(); else this._onWake();
      }
    });
    this.connect();
  }

  _setState(s) {
    this.state = s;
    this.h.onState?.(s);
  }

  connect() {
    if (this.closed) return;
    clearTimeout(this.timer);
    this._setState('connecting');
    let ws;
    try { ws = new WebSocket(api.wsUrl(this.id)); } catch { this._retry(); return; }
    this.ws = ws;
    ws.onopen = () => {
      this.attempt = 0;
      this._setState('open');
      this._startPings();
    };
    ws.onmessage = (e) => {
      let msg;
      try { msg = JSON.parse(e.data); } catch { return; }
      this.pongDeadline = null;
      if (msg.type === 'hello') this.h.onHello?.(msg);
      else this.h.onEvent?.(msg);
    };
    ws.onclose = (e) => {
      if (this.ws !== ws) return;
      this._stopPings();
      this.ws = null;
      if (this.closed) return;
      if (GONE_CODES.has(e.code)) {
        this.closed = true;
        this._setState('gone');
        this.h.onGone?.(e.code);
        return;
      }
      if (e.code === 4408) this.attempt = 0; // fell behind: reconnect at once, the replay catches up
      this._retry();
    };
  }

  _retry() {
    this._setState('closed');
    this.timer = setTimeout(() => this.connect(), backoff(this.attempt));
    this.attempt++;
  }

  reconnectNow() {
    this.attempt = 0;
    if (this.ws) { try { this.ws.close(); } catch { /* ignore */ } this.ws = null; }
    this.connect();
  }

  _startPings() {
    this._stopPings();
    this.pingTimer = setInterval(() => this._ping(), 20000);
  }

  _ping() {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) return;
    if (this.pongDeadline && Date.now() > this.pongDeadline) {
      // No answer to the last ping: the link is dead even if the browser hasn't noticed.
      this.reconnectNow();
      return;
    }
    try { this.ws.send(JSON.stringify({ type: 'ping' })); } catch { /* ignore */ }
    if (!this.pongDeadline) this.pongDeadline = Date.now() + 10000;
  }

  _stopPings() {
    clearInterval(this.pingTimer);
    this.pingTimer = null;
    this.pongDeadline = null;
  }

  send(obj) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) { this.ws.send(JSON.stringify(obj)); return true; }
    return false;
  }

  close() {
    this.closed = true;
    clearTimeout(this.timer);
    this._stopPings();
    window.removeEventListener('online', this._onWake);
    document.removeEventListener('visibilitychange', this._onVisible);
    if (this.ws) { try { this.ws.close(1000); } catch { /* ignore */ } }
    this.ws = null;
  }
}
