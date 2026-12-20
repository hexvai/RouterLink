# RouterLink architecture

## Goal

Let an ISP support team fix a customer's router settings from the office, using the
customer's phone as a bridge, even when the router has no working internet.

## Components

```
Router (LAN web UI) <-WiFi-> Phone app <-mobile data WebSocket-> Relay server <-> Office browser
```

| Component | Role | Phase |
|---|---|---|
| Phone app (`/app`, Java) | Binds to the router WiFi, forwards HTTP requests to the router, keeps a WebSocket to the relay over mobile data | 1-5 |
| Relay server (`/server`, Cloudflare Worker + Durable Object) | Creates sessions from 6-digit codes, passes requests and responses between the office browser and the phone | 3 |
| Office web panel | Support opens the router page through the relay | 7 |

## Networking notes (phone)

- When the router WiFi has no internet, Android prefers mobile data for normal traffic.
  The app therefore never relies on the default network.
- Router requests use the WiFi `Network` object explicitly (`network.openConnection(url)`),
  while the relay WebSocket uses mobile data.

## Security rules

These apply from Phase 1 and must not be weakened.

1. **One-time code.** A session starts from a 6-digit code that works for one session and one phone.
2. **User consent.** Nothing starts until the phone user taps **Allow**. Support cannot start a session on its own.
3. **Time limit.** A session ends automatically after 30 minutes.
4. **Gateway only.** The app may only talk to the router's gateway IP, a private IPv4 address (10.x, 172.16-31.x, 192.168.x). No hostnames, no public IPs, also not after redirects.
5. **Web ports only.** Only ports 80, 443, 8080 and 8443. No SSH, Telnet, file sharing or other ports.
6. **Router login still required.** The app never bypasses the router's admin password.
7. **Activity log.** Every session action (page opened, setting saved, session ended) is recorded and visible to the phone user.
8. **Phone stays private.** No screen sharing, camera, microphone, location, contacts, files or access to other devices on the LAN.
9. **Easy stop.** The user can end the session at any time. It also ends when the app is closed, goes to the background for about a minute, or the phone leaves the router WiFi.

## Phase 1 implementation

| File | Purpose |
|---|---|
| `NetworkHelper` | Finds the WiFi `Network` and gateway, watches for WiFi changes |
| `RouterProbe` | One GET through the WiFi network, max 3 redirects, 5 s timeouts, enforces rules 4 and 5 |
| `IpUtils` | Strict IPv4 parsing and private-range check (no DNS, no octal forms) |
| `MainActivity` | Minimal UI: WiFi status, gateway, optional override, test button, result |
