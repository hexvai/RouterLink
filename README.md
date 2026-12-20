# RouterLink

Open-source Android app and relay server that lets ISP support securely open a
customer's router admin page **through the customer's phone**, with the customer's
consent. The router does not need internet access.

> **Status: Phase 1 of 7.** Local router reachability proof of concept. The relay,
> proxy and consent flow are not built yet.

## How it will work

```
Router (LAN web UI) <-WiFi-> Phone app <-mobile data WebSocket-> Relay server <-> Office browser
```

1. The phone is connected to the router's WiFi (even if that WiFi has no internet).
2. The phone reaches the relay server over mobile data.
3. Support gets a 6-digit code, the customer taps **Allow**, and support opens the
   router's web panel from an office browser.

Only the router's web panel is reachable. Nothing else on the phone or the home
network is exposed. See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## What Phase 1 does

- Detects the WiFi network and its gateway IP, without depending on the default network
  (works when WiFi has no internet and Android prefers mobile data).
- Sends one HTTP GET to the router through the WiFi network and shows the status code,
  page title and response time.
- Refuses anything that is not a private IPv4 address (10.x, 172.16-31.x, 192.168.x),
  on the first request and on every redirect.

## Build and run

Requirements: Android Studio (Koala or newer) with JDK 17, Android SDK 35.

1. Open the project root in Android Studio and let Gradle sync.
2. Run the `app` configuration on a physical phone (an emulator cannot join a real router's WiFi).

Or from the command line: `./gradlew assembleDebug`

Project facts: Java only, minSdk 29, targetSdk 35, package `com.routerlink.app`,
dependencies are only AppCompat and Material.

## Testing on a phone

1. Connect to a router's WiFi. Open the app: WiFi and gateway should show up.
2. Tap **Test router**: expect status `200` (or `401`/`302` chain) and the page title.
3. Repeat on a router **with no internet** (WAN unplugged) while mobile data is on.
   This is the important case: the test must still work.
4. Android may ask "Stay connected?" for a WiFi without internet. Choose yes.

## Roadmap

| Phase | Scope |
|---|---|
| 1 | Foundation and local router reachability proof of concept (this) |
| 2 | Reverse HTTP proxy through the phone (relay <-> phone WebSocket) |
| 3 | Relay server on Cloudflare Worker + Durable Object, 6-digit code sessions |
| 4 | Consent flow (Allow), timeout, foreground service, activity log |
| 5 | Router page rewriting (redirects, cookies, absolute URLs, self-signed HTTPS) |
| 6 | Security hardening and rate limiting |
| 7 | Office web panel and release |

## Contributing

Issues and pull requests are welcome. Please keep the app Java-only, avoid new
dependencies unless needed, and keep the security rules in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) intact.

## License

See [LICENSE](LICENSE).
