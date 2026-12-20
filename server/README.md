# RouterLink relay server (Phase 3)

Cloudflare Worker + Durable Object relay with 6-digit code sessions.
One Durable Object instance per session code holds the phone WebSocket
and pairs office-browser HTTP requests with phone responses.

```text
phone   POST /api/sessions                 -> { code: "123456", token, ... }
phone   WSS  /phone?code=123456&token=...  (reverse proxy channel)
office  GET  /join  -> enter code -> POST /api/join (sets HttpOnly cookie)
office  GET  /      -> router admin page, proxied through the phone
```

Sessions expire after 30 minutes. The code is only a pairing code: the
phone and the browser each get a separate random token, and only token
hashes are stored. See `../docs/ARCHITECTURE.md` for the protocol.

## Deploy option A — Wrangler CLI (recommended)

Needs Node.js on your PC.

```bash
cd server
npm install
npx wrangler login
npx wrangler deploy
```

Wrangler prints the relay URL, e.g.
`https://routerlink-relay.<your-subdomain>.workers.dev`.
Enter that URL in the RouterLink app and tap **Get code & connect**.

Local development without deploying:

```bash
npx wrangler dev        # http://localhost:8787
```

## Deploy option B — Cloudflare dashboard (no Node/Python needed)

1. Cloudflare dashboard → **Workers & Pages** → **Create** → **Worker**,
   name it `routerlink-relay`, deploy the starter, then **Edit code**,
   replace everything with the contents of `src/index.js`, and deploy.
2. Open the worker → **Settings** → **Bindings** → **Add** →
   **Durable Object**: variable name `SESSIONS`, class `RelaySession`.
   If the dashboard asks for a migration, choose SQLite storage for the
   new class.
3. Deploy again. Your relay URL is
   `https://routerlink-relay.<your-subdomain>.workers.dev`.
4. Check `https://routerlink-relay.<your-subdomain>.workers.dev/health`
   shows `{"ok":true,...}`.

> Note: dashboard-only deploys can be overwritten by a later
> `wrangler deploy`, and vice versa. Pick one route and stay with it.

## Use

1. Customer: phone on the router Wi-Fi → open RouterLink → enter the
   relay URL → **Get code & connect** → read the 6-digit code to support.
2. Support: open the relay URL in a browser → enter the code →
   the router admin page loads through the customer's phone.
3. Session ends after 30 minutes, or when the customer disconnects.

## Limits (this phase)

- Consent **Allow** screen, countdown and foreground service: Phase 4.
- Router pages that redirect to absolute LAN URLs
  (`http://192.168.1.1/...`) or need cookie/path rewriting: Phase 5.
- Rate limiting / abuse hardening beyond token checks: Phase 6.
- Works on the Workers Free plan (SQLite-backed Durable Objects).
