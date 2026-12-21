# RouterLink TCP Tunnel & SOCKS5 Migration Plan

## Why

The HTTP reverse proxy rewrites the router's world: the office browser
talks to the relay hostname, cookies/redirects/CSRF tokens belong to
the wrong origin, and some routers (TP-Link in particular) reject the
resulting requests as suspicious. A transparent TCP tunnel removes the
whole class of problems: Chrome opens the router's real private IP,
speaks native HTTP/HTTPS end to end, and nothing is rewritten.

## What exists today (inspected before changing anything)

- **Android app** (Java, `com.routerlink.app`): Wi-Fi network detection
  via `ConnectivityManager`, gateway detection from `LinkProperties`
  routes, hand-written RFC 6455 WebSocket client (text frames),
  `ReverseProxy` executing JSON `http_request` messages against the
  gateway with `HttpURLConnection` bound to the Wi-Fi network.
  Private-IPv4-only target, port whitelist 80/443/8080/8443.
- **Cloudflare Worker + Durable Object** (`server/src/index.js`): one DO
  per 6-digit code, phone token + browser join token stored as SHA-256
  hashes, 30-minute expiry via DO alarm, hibernatable phone WebSocket,
  browser HTTP requests forwarded to the phone as JSON, streamed back.
- **Browser interface**: `/join` PIN page, join cookie, waiting page,
  fresh-PIN-on-URL-open.

## Design: protocol v2 (binary, multiplexed)

Text JSON messages stay for control and for the legacy HTTP browser
flow (backward compatibility). TCP data moves in **binary WebSocket
frames**, no Base64:

```text
byte 0      frame type
bytes 1..4  connection id (uint32, big-endian)
bytes 5..   payload
```

| Type | Name      | Direction       | Payload                     |
|------|-----------|-----------------|-----------------------------|
| 0x01 | OPEN      | helper → phone  | port (uint16 BE)            |
| 0x02 | OPEN_OK   | phone → helper  | —                           |
| 0x03 | OPEN_FAIL | phone → helper  | UTF-8 reason                |
| 0x04 | DATA      | both            | raw TCP bytes (≤ 32 KiB)    |
| 0x05 | CLOSE     | both            | —                           |

Rules:

- The OPEN frame carries **only a port**. The target host is always
  the gateway the phone detected on its Wi-Fi; neither the relay nor
  the helper can choose a host. Ports are whitelisted:
  80, 443, 8080, 8443.
- Connection ids are chosen by the helper, unique per session.
- The phone opens the router socket with the Wi-Fi network's
  `SocketFactory` (`Network.getSocketFactory()`), so traffic goes
  over Wi-Fi even when mobile data is the default network.
- Either side closing a connection sends CLOSE; the peer closes its
  socket. Socket EOF/error also sends CLOSE.
- Backpressure: 32 KiB frames; each side reads its socket only as
  fast as it can hand frames to the WebSocket. (A credit-window
  scheme is a possible later refinement; see limitations.)

## Session flow

1. Customer taps **Get code & connect**; app creates a session
   (6-digit PIN + phone token), connects the phone WebSocket, starts
   the foreground service, shows the PIN and a session countdown.
2. Technician runs the desktop helper, enters the PIN. Helper calls
   `POST /api/join` (same endpoint as the browser; response now also
   returns the join token as JSON for non-browser clients), then
   opens `wss://<relay>/helper?code=…&token=…`.
3. Relay notifies the phone (`{"type":"helper_joined"}`). The app
   shows **Allow / Deny**. Until the customer taps Allow, the phone
   refuses every OPEN. Deny closes the helper connection.
4. Technician points Chrome at the SOCKS5 proxy
   (`127.0.0.1:1080`) and opens `http://192.168.0.1/` (the real
   router IP). Chrome → helper → relay → phone → router, native
   HTTP/HTTPS, native cookies/CSRF/redirects, no rewriting.
5. Customer taps Disconnect (or the 30-minute session expires):
   phone closes the WebSocket, all tunnel sockets close, helper
   connections drop, session state is deleted by the DO alarm.

## Component changes

### Worker / Durable Object
- New `/helper` WebSocket endpoint, authenticated with code + join
  token hash; one helper at a time (a new join replaces the old).
- Sockets tagged `phone` / `helper` via `acceptWebSocket(ws, [tag])`
  so hibernation keeps roles; session data stays in DO storage.
- Binary frames forwarded verbatim between phone and helper.
  Connection-id set kept only for cleanup (volatile is fine: if the
  DO hibernates, live TCP connections are already gone).
- On phone/helper disconnect: notify the peer, close the other side.
- Rate limiting: session creation and join attempts limited per IP
  (best-effort, in-isolate counters + existing join delay).
- Audit log lines (session created/joined/ended, connection counts)
  without payloads or credentials.

### Android
- `WebSocketClient`: binary frame send/receive.
- New `TcpTunnel`: OPEN/DATA/CLOSE handling, concurrent connections,
  Wi-Fi-bound sockets, consent gate, idle timeout per connection.
- New `TunnelService`: foreground service + notification while
  connected, with a Stop action.
- `MainActivity`: Allow/Deny consent dialog, session countdown,
  connection status; Disconnect stops everything immediately.
- Legacy HTTP proxy kept working for the browser flow.

### Desktop helper (Rust, `helper/`)
- SOCKS5 server on `127.0.0.1:1080`, CONNECT only.
- Only private-IPv4 destinations on whitelisted ports are accepted
  (defense in depth; the phone enforces the real target anyway).
- WebSocket client (TLS) to the relay with the join token.
- Multiplexes SOCKS connections over the one WebSocket with
  connection ids; closes everything when the session ends.
- Windows build via GitHub Actions (`windows-latest`); the binary is
  a single lightweight exe.

## Security invariants (unchanged or stronger)

- PIN is only a pairing code; phone and helper/browser tokens are
  random, stored hashed, session expires in 30 minutes.
- Customer consent is explicit (Allow) and revocable instantly
  (Disconnect / notification Stop).
- The phone can only ever connect to its detected gateway on
  80/443/8080/8443 — no arbitrary LAN/internet access.
- Tunnel is WSS (TLS) phone↔relay and helper↔relay; router-side
  HTTPS stays end-to-end between Chrome and the router.
- No payload or credential logging anywhere.

## Testing

- Local E2E: fake router TCP server ← phone harness (real
  `TcpTunnel` code on JVM) ← local Worker (wrangler dev) ← Rust
  helper ← `curl --socks5` HTTP and HTTPS requests, parallel
  connections, consent deny, disconnect cleanup.
- APK builds; on-device + real TP-Link testing is the customer's
  step — TP-Link compatibility is **not** claimed until then.
