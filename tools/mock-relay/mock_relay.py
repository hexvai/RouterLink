#!/usr/bin/env python3
"""RouterLink mock relay for Phase 2 testing (Python 3, stdlib only).

Stands in for the real relay server (Phase 3) so the phone's reverse
proxy can be tested end to end on a LAN:

    office browser -> http://<this-pc>:8080/  (this script)
    phone app      -> ws://<this-pc>:8765/    (this script)
    phone          -> router admin page over Wi-Fi

Usage:
    python3 mock_relay.py [--bind 0.0.0.0] [--http-port 8080] [--ws-port 8765]

Then open http://localhost:8080/ in a browser. Every request is forwarded
to the connected phone as a JSON http_request message; the phone's
http_response_start/chunk/end messages become the browser response.

This is a test tool, not the production relay: one phone at a time, no
authentication, no session codes. Do not expose it to the internet.
"""

import argparse
import base64
import hashlib
import json
import socket
import struct
import sys
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_MESSAGE = 8 * 1024 * 1024
RESPONSE_TIMEOUT = 60

# --------------------------------------------------------------------------
# WebSocket framing (server side, RFC 6455 subset)
# --------------------------------------------------------------------------

def ws_accept_key(key):
    digest = hashlib.sha1((key + WS_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def read_exact(conn, count):
    data = b""
    while len(data) < count:
        chunk = conn.recv(count - len(data))
        if not chunk:
            raise ConnectionError("socket closed")
        data += chunk
    return data


def read_frame(conn):
    """Returns (fin, opcode, payload)."""
    b0, b1 = read_exact(conn, 2)
    fin = bool(b0 & 0x80)
    opcode = b0 & 0x0F
    masked = bool(b1 & 0x80)
    length = b1 & 0x7F
    if length == 126:
        length = struct.unpack(">H", read_exact(conn, 2))[0]
    elif length == 127:
        length = struct.unpack(">Q", read_exact(conn, 8))[0]
    if length > MAX_MESSAGE:
        raise ConnectionError(f"frame too large: {length}")
    mask = read_exact(conn, 4) if masked else None
    payload = read_exact(conn, length) if length else b""
    if mask:
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return fin, opcode, payload


def encode_frame(opcode, payload):
    header = bytes([0x80 | opcode])
    length = len(payload)
    if length < 126:
        header += bytes([length])
    elif length <= 0xFFFF:
        header += bytes([126]) + struct.pack(">H", length)
    else:
        header += bytes([127]) + struct.pack(">Q", length)
    return header + payload


# --------------------------------------------------------------------------
# Phone connection + pending browser requests
# --------------------------------------------------------------------------

class PhoneLink:
    def __init__(self):
        self.conn = None
        self.send_lock = threading.Lock()
        self.pending = {}          # request id -> dict with event/parts
        self.pending_lock = threading.Lock()

    @property
    def connected(self):
        return self.conn is not None

    def send_json(self, message):
        data = encode_frame(0x1, json.dumps(message).encode("utf-8"))
        with self.send_lock:
            if self.conn is None:
                raise ConnectionError("phone not connected")
            self.conn.sendall(data)

    def dispatch(self, message):
        msg_type = message.get("type")
        if msg_type == "hello":
            print(f"[phone] hello: {message}", flush=True)
            return
        request_id = message.get("id")
        with self.pending_lock:
            entry = self.pending.get(request_id)
        if entry is None:
            print(f"[phone] message for unknown id {request_id}: {msg_type}",
                  flush=True)
            return
        if msg_type == "http_response_start":
            entry["status"] = message.get("status", 502)
            entry["reason"] = message.get("reason", "")
            entry["headers"] = message.get("headers", {})
        elif msg_type == "http_response_chunk":
            entry["body"] += base64.b64decode(message.get("data_b64", ""))
        elif msg_type == "http_response_end":
            entry["event"].set()

    def fail_all_pending(self):
        with self.pending_lock:
            entries = list(self.pending.values())
        for entry in entries:
            entry["status"] = 502
            entry["reason"] = "Bad Gateway"
            entry["body"] = b"Phone disconnected from the mock relay.\n"
            entry["event"].set()


PHONE = PhoneLink()


def handle_phone(conn, addr):
    print(f"[phone] connecting from {addr}", flush=True)
    try:
        # HTTP upgrade handshake.
        request = b""
        while b"\r\n\r\n" not in request:
            chunk = conn.recv(4096)
            if not chunk:
                return
            request += chunk
            if len(request) > 16384:
                return
        headers = {}
        for line in request.decode("iso-8859-1").split("\r\n")[1:]:
            if ":" in line:
                name, value = line.split(":", 1)
                headers[name.strip().lower()] = value.strip()
        key = headers.get("sec-websocket-key")
        if not key:
            conn.sendall(b"HTTP/1.1 400 Bad Request\r\n\r\n")
            return
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {ws_accept_key(key)}\r\n"
            "\r\n"
        )
        conn.sendall(response.encode("ascii"))

        if PHONE.conn is not None:
            print("[phone] replacing previous phone connection", flush=True)
            try:
                PHONE.conn.close()
            except OSError:
                pass
        PHONE.conn = conn
        print("[phone] connected; open the HTTP port in a browser", flush=True)

        fragments = b""
        while True:
            fin, opcode, payload = read_frame(conn)
            if opcode == 0x9:      # ping -> pong
                with PHONE.send_lock:
                    conn.sendall(encode_frame(0xA, payload))
            elif opcode == 0xA:    # pong
                continue
            elif opcode == 0x8:    # close
                try:
                    conn.sendall(encode_frame(0x8, payload))
                except OSError:
                    pass
                break
            elif opcode in (0x1, 0x2):
                if fin:
                    PHONE.dispatch(json.loads(payload.decode("utf-8")))
                else:
                    fragments = payload
            elif opcode == 0x0:    # continuation
                fragments += payload
                if fin:
                    PHONE.dispatch(json.loads(fragments.decode("utf-8")))
                    fragments = b""
    except (ConnectionError, OSError, ValueError) as exc:
        print(f"[phone] disconnected: {exc}", flush=True)
    finally:
        if PHONE.conn is conn:
            PHONE.conn = None
            PHONE.fail_all_pending()
        try:
            conn.close()
        except OSError:
            pass


def ws_server(bind, port):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((bind, port))
    server.listen(5)
    print(f"[relay] WebSocket listening on ws://{bind}:{port}/", flush=True)
    while True:
        conn, addr = server.accept()
        threading.Thread(target=handle_phone, args=(conn, addr),
                         daemon=True).start()


# --------------------------------------------------------------------------
# Browser-facing HTTP server
# --------------------------------------------------------------------------

class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        print(f"[browser] {self.command} {self.path}", flush=True)

    def _proxy(self):
        if not PHONE.connected:
            body = (b"RouterLink mock relay: no phone connected yet.\n"
                    b"Open the app, enter this PC's ws:// address and tap "
                    b"\"Connect to relay\".\n")
            self.send_response(503)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            return

        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        headers = {}
        for name, value in self.headers.items():
            headers.setdefault(name, []).append(value)

        request_id = uuid.uuid4().hex
        entry = {"event": threading.Event(), "status": 502, "reason": "",
                 "headers": {}, "body": b""}
        with PHONE.pending_lock:
            PHONE.pending[request_id] = entry
        try:
            PHONE.send_json({
                "type": "http_request",
                "id": request_id,
                "method": self.command,
                "scheme": "http",
                "port": 80,
                "path": self.path,
                "headers": headers,
                "body_b64": base64.b64encode(body).decode("ascii"),
            })
            if not entry["event"].wait(RESPONSE_TIMEOUT):
                entry["status"] = 504
                entry["reason"] = "Gateway Timeout"
                entry["body"] = b"Phone did not answer in time.\n"
        except (ConnectionError, OSError) as exc:
            entry["status"] = 502
            entry["reason"] = "Bad Gateway"
            entry["body"] = f"Mock relay error: {exc}\n".encode()
        finally:
            with PHONE.pending_lock:
                PHONE.pending.pop(request_id, None)

        self.send_response(entry["status"], entry["reason"] or None)
        for name, values in entry["headers"].items():
            if name.lower() in ("content-length", "transfer-encoding",
                                "connection"):
                continue
            for value in values:
                self.send_header(name, value)
        self.send_header("Content-Length", str(len(entry["body"])))
        self.end_headers()
        if self.command != "HEAD" and entry["body"]:
            self.wfile.write(entry["body"])

    do_GET = _proxy
    do_POST = _proxy
    do_HEAD = _proxy
    do_PUT = _proxy
    do_DELETE = _proxy
    do_PATCH = _proxy
    do_OPTIONS = _proxy


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--http-port", type=int, default=8080)
    parser.add_argument("--ws-port", type=int, default=8765)
    args = parser.parse_args()

    threading.Thread(target=ws_server, args=(args.bind, args.ws_port),
                     daemon=True).start()
    http = ThreadingHTTPServer((args.bind, args.http_port), ProxyHandler)
    print(f"[relay] Browser HTTP on http://{args.bind}:{args.http_port}/",
          flush=True)
    print("[relay] In the app enter ws://<this-pc-lan-ip>:%d and connect, "
          "then open http://localhost:%d/ in a browser."
          % (args.ws_port, args.http_port), flush=True)
    try:
        http.serve_forever()
    except KeyboardInterrupt:
        print("\n[relay] stopped")
        sys.exit(0)


if __name__ == "__main__":
    main()
