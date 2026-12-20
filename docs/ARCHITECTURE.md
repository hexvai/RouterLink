# RouterLink architecture

## Goal

RouterLink lets an ISP support team securely open a customer's router
admin web page through the customer's phone, with the user's consent. The
phone is connected to the router's Wi-Fi (the router may have **no
internet**) and talks to a relay server over mobile data. Support opens the
router page from an office browser through the relay. Only the router's
web panel is reachable — nothing else on the phone or the LAN.

## Topology

```text
Router (LAN web UI) <-WiFi-> Phone app <-mobile data WebSocket-> Relay server
(Cloudflare Worker + Durable Object) <-> Office browser
```

- **Router** — serves its admin panel over HTTP/HTTPS on the LAN, usually
  at the default gateway address (e.g. `192.168.1.1`).
- **Phone app** (this repo, `app/`) — Android app in Java. It joins the
  router's Wi-Fi and, during a session, forwards HTTP requests from the
  relay to the router and responses back. The phone is the only bridge:
  the router itself never needs internet.
- **Relay server** (`server/`, Phase 3) — Cloudflare Worker + Durable
  Object, one DO instance per session code. Pairs one phone with one
  office browser per session and relays traffic between them.
- **Office browser** — support staff open the router page through the
  relay as if they were on the customer's LAN.

## Key networking detail

When the router has no internet, Android prefers mobile data as the
default network. The app therefore never relies on the default network: it
finds the `Network` with `TRANSPORT_WIFI` through `ConnectivityManager`,
reads the gateway from that network's `LinkProperties` routes, and opens
connections with `network.openConnection(url)` so requests stay bound to
Wi-Fi. (Implemented in Phase 1: `NetworkHelper` + `RouterProbe`.)

## Security rules

These rules are part of the design from the start, not add-ons:

1. **One-time code** — a session starts with a short one-time code (planned:
   6 digits) that the customer reads to support. Codes expire quickly and
   cannot be reused.
2. **User Allow** — nothing is reachable until the customer taps **Allow**
   in the app for that specific session.
3. **30 minute timeout** — sessions end automatically after at most
   30 minutes, and the customer can stop a session at any time.
4. **Only the gateway, only web ports** — the phone only ever connects to
   the router's gateway IP, and only on whitelisted web ports
   **80, 443, 8080, 8443**. The host must be a private IPv4 address
   (10.x, 172.16–31.x, 192.168.x); public IPs and hostnames are refused,
   including in redirects. No other LAN device, port or phone service is
   reachable.
5. **Activity log** — the app shows/logs session activity (start, stop,
   requests) so the customer can see what happened.

Already enforced: rule 4's private-IP and port checks in `RouterProbe`
(Phase 1) and in `ReverseProxy` (Phase 2), where the target host is
always the configured gateway and the relay cannot choose another host.
The code, consent, timeout and log arrive with the relay phases.

## Relay protocol (Phase 2, protocol version 1)

JSON text messages over one WebSocket connection from phone to relay.
The phone connects out (so no inbound ports are needed on mobile data)
and speaks first:

```text
phone -> relay  {"type":"hello","protocol":1,"app":"RouterLink","version":"0.2.0"}
relay -> phone  {"type":"http_request","id":"<unique>","method":"GET",
                 "scheme":"http","port":80,"path":"/index.html",
                 "headers":{"Accept":["text/html"]},"body_b64":""}
phone -> relay  {"type":"http_response_start","id":"<same>","status":200,
                 "reason":"OK","headers":{"Content-Type":["text/html"]}}
phone -> relay  {"type":"http_response_chunk","id":"<same>","data_b64":"..."}
phone -> relay  {"type":"http_response_end","id":"<same>"}
```

Rules of the protocol:

- `id` correlates one browser request with its response messages;
  several requests may be in flight at once.
- Bodies are base64. Request bodies are sent whole (max 2 MiB);
  responses stream in 24 KiB chunks (max 32 MiB total).
- The relay never sends a host. The phone always connects to its
  configured gateway IP, validates it is a private IPv4 address, and
  only allows ports 80/443/8080/8443 and origin-form paths.
- Hop-by-hop headers (`Connection`, `Transfer-Encoding`,
  `Content-Length`, `Host`, ...) are stripped both ways; `Host` is set
  to the gateway. Redirects and cookies pass through untouched until
  Phase 5 rewriting.
- Failures before a response starts become a synthetic `502` (or `400`
  for a refused request) so the browser always gets an answer.
- WebSocket ping/pong every 30 s keeps the mobile-data connection alive.

`tools/mock-relay/mock_relay.py` implements the relay side of this
protocol for LAN testing without Cloudflare.

## Sessions (Phase 3)

```text
phone   POST /api/sessions                 -> { code: "123456", token, expiresAt }
phone   WSS  /phone?code=123456&token=...  (protocol messages above)
office  GET  /join -> enter code -> POST /api/join
        sets HttpOnly cookie rl_session=<code>.<join-token>, redirects to /
office  GET  / and all other paths -> proxied to the router via the phone
office  POST /api/leave                    -> join token invalidated
```

- The 6-digit code is only a pairing code. Phone and browser each hold
  a separate random 32-byte token; the DO stores only SHA-256 hashes.
- Joining requires the phone to be connected already, and a new join
  replaces the previous browser token (one office browser at a time).
- The `rl_session` cookie is stripped before requests reach the router;
  the router's own cookies pass through.
- Sessions expire 30 minutes after creation: the DO alarm closes the
  phone socket and deletes all state. The explicit Allow consent screen
  and countdown arrive in Phase 4; rate limiting in Phase 6.

## Phases

1. Foundation + local router reachability proof of concept
2. Reverse HTTP proxy through the phone (relay ↔ phone WebSocket)
3. **Relay server on Cloudflare Worker + Durable Object, 6-digit code sessions** ← current
4. Consent flow (Allow), timeout, foreground service, activity log
5. Router page rewriting (redirects, cookies, absolute URLs, self-signed HTTPS)
6. Security hardening and rate limiting
7. Office web panel and release
