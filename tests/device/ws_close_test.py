"""Host-only check of the device tests' WebSocket helper (no phone; stdlib + the openssl CLI).

concurrency_test.py reads each session's socket on a thread of its own and, at the end, closes the
socket and sends the session's DELETE at once. Closing a socket another thread is still reading
let that thread go on reading the descriptor's *number*, which the DELETE's new connection was
given: it stole that handshake (WRONG_VERSION_NUMBER or an EOF in the client; the phone's front
logged BAD_DECRYPT from the stale TLS object's alert) and aborted the run.
WS.close(reader=...) shuts the socket down and waits for the reader first. This runs that pattern
against a local TLS server: zero failures expected; `--old` closes the old way (expect many).

    python3 -I tests/device/ws_close_test.py [--old] [cycles]
"""
import os
import socket
import socketserver
import ssl
import subprocess
import sys
import tempfile
import threading

HERE = os.path.dirname(os.path.abspath(__file__))


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        s = self.request
        head = b""
        try:
            while b"\r\n\r\n" not in head:
                c = s.recv(4096)
                if not c:
                    return
                head += c
            if head.startswith(b"GET /ws"):
                s.sendall(b"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")
                s.recv(1)  # the client's close frame: the server closes, as the phone's does
                return
            s.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
        except OSError:
            pass


def main():
    old = "--old" in sys.argv
    args = [a for a in sys.argv[1:] if a != "--old"]
    cycles = int(args[0]) if args else 100
    tmp = tempfile.mkdtemp()
    cert, key = os.path.join(tmp, "c.pem"), os.path.join(tmp, "k.pem")
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "1",
                    "-subj", "/CN=ws-close-test", "-keyout", key, "-out", cert], check=True, capture_output=True)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(cert, key)

    class Server(socketserver.ThreadingTCPServer):
        daemon_threads = True
        allow_reuse_address = True

        def get_request(self):
            s, a = self.socket.accept()
            return ctx.wrap_socket(s, server_side=True), a

        def handle_error(self, request, addr):
            pass

    srv = Server(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    os.environ.update(CARAPACE_URL=f"https://127.0.0.1:{srv.server_address[1]}", CARAPACE_TOKEN="t", CARAPACE_ADMIN_TOKEN="t")
    sys.path.insert(0, HERE)
    import session_api_test as T

    failures = []
    for k in range(cycles):
        ws = T.WS("/ws")

        def read():
            while True:
                try:
                    ws.recv(timeout=600)
                except (EOFError, OSError, ValueError):
                    return

        reader = threading.Thread(target=read, daemon=True)
        reader.start()
        try:
            if old:
                ws._send_frame(8, b"\x03\xe8")
                ws.sock.close()
            else:
                ws.close(reader=reader)
            r = T.http("DELETE", "/api/sessions/x")
            if r.status != 200:
                failures.append(f"{k}: {r.status}")
        except Exception as e:  # noqa: BLE001
            failures.append(f"{k}: {e!r}"[:160])
    srv.shutdown()
    print(f"{'old close' if old else 'WS.close(reader=...)'}: {len(failures)} of {cycles} requests after a close failed")
    for f in failures[:3]:
        print("  ", f)
    sys.exit(0 if old or not failures else 1)


if __name__ == "__main__":
    main()
