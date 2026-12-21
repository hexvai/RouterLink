# RouterLink

Open-source Android app and relay server that lets ISP support securely open a customer's router admin page through the customer's phone, with user consent and no router internet needed.

## How it will work

```text
Router (LAN web UI) <-WiFi-> Phone app <-mobile data WebSocket-> Relay server
(Cloudflare Worker + Durable Object) <-> Office browser
```

The phone is connected to the router's Wi-Fi (the router may have **no
internet**) and talks to a relay server over mobile data. Support opens the
router page from an office browser through the relay. Only the router's web
panel is reachable — nothing else on the phone or the LAN.

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full design and
the security rules.

## Status

**Phase 3 + TCP tunnel — Cloudflare relay, 6-digit PIN sessions,
transparent SOCKS5 access from desktop Chrome.**

The app currently:

- Finds the Wi-Fi network explicitly (even when that Wi-Fi has no internet
  and Android prefers mobile data as the default network).
- Detects the Wi-Fi default gateway IP from the network's routes.
- Lets you override the gateway IP (private IPv4 addresses only).
- Probes `http://<gateway>/` over Wi-Fi and shows the HTTP status code,
  page title, final URL and response time — or a readable error.
- Refuses any host that is not a private IPv4 address
  (10.x, 172.16–31.x, 192.168.x), including redirect targets.
- Connects to a relay over WebSocket (`ws://`/`wss://`, hand-written
  RFC 6455 client, no extra dependency) and reverse-proxies HTTP
  requests from the relay to the router over Wi-Fi: methods, headers,
  request bodies and streamed responses, several requests in parallel.
  The relay can never choose the target host — it is always the
  detected/entered gateway on a whitelisted web port.

The relay server lives in `server/` (Cloudflare Worker + Durable
Object, works on the Workers Free plan). Deploy it with Wrangler —
see `server/README.md` (the dashboard alone cannot create the
Durable Object namespace the first time). Then:

1. Customer enters the relay URL (`https://routerlink-relay.<you>.workers.dev`)
   in the app and taps **Get code & connect**.
2. The app shows a 6-digit code; the customer reads it to support.
3. Support opens the relay URL in a browser, enters the code, and the
   router admin page loads through the customer's phone.
4. The session expires after 30 minutes.

A Python mock relay (`tools/mock-relay/`) is still included for LAN
testing without Cloudflare.

## TCP tunnel (recommended for router configuration)

The HTTP browser flow above rewrites the router's origin, which some
routers (TP-Link) reject. The TCP tunnel avoids that entirely:

1. Customer taps **Get code & connect** and reads the PIN out.
2. Technician runs the Rust SOCKS5 helper (`helper/`):
   `routerlink-helper https://routerlink-relay.<you>.workers.dev 123456`
3. Customer taps **Allow** on the phone (explicit consent; Deny or
   Disconnect ends access immediately). A foreground service keeps
   the session alive with a Stop action in the notification, and the
   app shows a session countdown.
4. Technician opens Chrome with
   `--proxy-server="socks5://127.0.0.1:1080"` and browses to the
   router's real IP (`http://192.168.0.1/`). Native HTTP/HTTPS,
   cookies, CSRF tokens and redirects — nothing is rewritten.

Design and protocol: [docs/TCP_TUNNEL_MIGRATION.md](docs/TCP_TUNNEL_MIGRATION.md).
Helper build/use: [helper/README.md](helper/README.md).

Field fixes already included: router gzip pages are decompressed on
the phone (even when the router sends no `Content-Encoding` header),
the app auto-reconnects with the same session code after a drop, the
browser waiting page reloads itself when the phone reconnects,
opening the relay URL in a browser always asks for a fresh PIN, and
requests reach the router with the phone's own identity (phone
User-Agent, local Referer/Origin, no relay/forwarding headers), so
the router sees what looks like the customer browsing locally.

## Build and run

Requirements: Android Studio (or JDK 17 + Android SDK 35) and a phone or
emulator running Android 10 (API 29) or newer.

```bash
git clone https://github.com/hexvai/RouterLink.git
cd RouterLink
./gradlew :app:assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on the phone, connect
the phone to the router's Wi-Fi, open RouterLink and tap **Test router**.

> Tip: test once with a router that has internet and once with the
> router's internet disconnected. Both should work — the probe is bound to
> the Wi-Fi network, so mobile data being the default network does not
> matter.

## Roadmap

1. Foundation + local router reachability proof of concept
2. Reverse HTTP proxy through the phone (relay ↔ phone WebSocket)
3. **Relay server on Cloudflare Worker + Durable Object, 6-digit code sessions** ← current
4. Consent flow (Allow), timeout, foreground service, activity log
5. Router page rewriting (redirects, cookies, absolute URLs, self-signed HTTPS)
6. Security hardening and rate limiting
7. Office web panel and release

## Contributing

Issues and pull requests are welcome. Please keep changes small and scoped
to one phase at a time, use Java (no Kotlin), and avoid new dependencies
unless they are truly necessary. Security-sensitive changes should explain
how the rules in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) still hold.

## License

Apache-2.0. See [LICENSE](LICENSE).
