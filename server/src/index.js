// RouterLink relay server — Cloudflare Worker + Durable Object (Phase 3).
//
// Flow:
//   1. Phone:  POST /api/sessions            -> { code: "123456", token, ... }
//   2. Phone:  WSS  /phone?code=123456&token=...   (reverse proxy channel)
//   3. Office: GET  /join, enter the 6-digit code -> POST /api/join
//              sets an HttpOnly cookie and redirects to /
//   4. Office: GET  /  (and every other path) is proxied through the
//              phone to the router admin page.
//
// One Durable Object instance per session code holds the phone WebSocket
// and pairs browser HTTP requests with phone responses using the Phase 2
// protocol (hello / http_request / http_response_start|chunk|end).
//
// Security notes:
//   - The 6-digit code is only a pairing code. The phone also gets a
//     random token (only its SHA-256 hash is stored), and the browser
//     gets a separate random join token in an HttpOnly cookie.
//   - Sessions expire after 30 minutes; the DO alarm closes the phone
//     socket and deletes all session state.
//   - The relay never chooses a target host: the phone always proxies
//     to its configured gateway (enforced in the app).

const SESSION_TTL_MS = 30 * 60 * 1000;
const REQUEST_TIMEOUT_MS = 60 * 1000;
const MAX_REQUEST_BODY_BYTES = 2 * 1024 * 1024;
const COOKIE_NAME = "rl_session";
const MAX_TUNNEL_FRAME_BYTES = 64 * 1024;

// Best-effort per-isolate rate limiting for session creation and
// join attempts (code guessing). Cloudflare may run several
// isolates, so this is a brake, not a guarantee; the join delay and
// hashed random tokens remain the real protection.
const rateBuckets = new Map();
function rateLimited(request, bucket, limit, windowMs) {
  const ip = request.headers.get("cf-connecting-ip") || "unknown";
  const key = bucket + ":" + ip;
  const now = Date.now();
  const hits = (rateBuckets.get(key) || []).filter((t) => now - t < windowMs);
  hits.push(now);
  rateBuckets.set(key, hits);
  if (rateBuckets.size > 10000) rateBuckets.clear();
  return hits.length > limit;
}

// ---------------------------------------------------------------------------
// Worker entry point
// ---------------------------------------------------------------------------

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/health") {
      return json({ ok: true, service: "routerlink-relay", protocol: 1 });
    }
    if (path === "/api/sessions" && request.method === "POST") {
      if (rateLimited(request, "create", 30, 10 * 60 * 1000)) {
        return json({ error: "rate_limited" }, 429);
      }
      return createSession(env);
    }
    if (path === "/api/join" && request.method === "POST") {
      if (rateLimited(request, "join", 20, 10 * 60 * 1000)) {
        return json({ error: "rate_limited", message: "Too many attempts. Wait a few minutes." }, 429);
      }
      return joinSession(request, env, url);
    }
    if (path === "/api/status" && request.method === "GET") {
      return sessionStatus(request, env);
    }
    if (path === "/api/leave" && request.method === "POST") {
      return leaveSession(request, env);
    }
    if (path === "/join" && request.method === "GET") {
      return html(joinPage(""));
    }
    // Direct PIN link: relay.hexbhai.cyou/123456 joins that session
    // and redirects to the router page, no form to fill in.
    if (request.method === "GET" && /^\/\d{6}$/.test(path)) {
      // Higher limit than the form: the waiting page retries this
      // link every few seconds until the phone reconnects.
      if (rateLimited(request, "pinlink", 200, 10 * 60 * 1000)) {
        return html(joinPage("Too many attempts. Wait a few minutes."), 429);
      }
      return directPinLink(request, env, url, path.slice(1));
    }
    if (path === "/phone") {
      return phoneSocket(request, env, url);
    }
    if (path === "/helper") {
      return helperSocket(request, env, url);
    }

    // Fresh open of the relay URL (typed, bookmark, new tab) always
    // asks for a new PIN: clear any old join cookie first. A reload
    // or the redirect right after joining carries a same-origin
    // Referer, so those keep the live session and do not re-ask.
    if (request.method === "GET" && path === "/"
        && (request.headers.get("accept") || "").includes("text/html")
        && !isSameOriginReferer(request, url)) {
      const response = html(joinPage(""));
      response.headers.append("set-cookie", clearCookie());
      return response;
    }

    // Everything else is a browser request for the router page.
    const session = parseSessionCookie(request);
    if (!session) {
      if (request.method === "GET" && path === "/") {
        return html(joinPage(""));
      }
      return json({ error: "not_joined", message: "Enter the 6-digit code first." }, 401);
    }
    const stub = env.SESSIONS.get(env.SESSIONS.idFromName(session.code));
    const headers = new Headers(request.headers);
    headers.set("x-rl-join-token", session.token);
    const response = await stub.fetch(new Request(request, { headers }));
    // Phone offline: serve a waiting page whose JS polls /api/status
    // and reloads itself as soon as the phone reconnects, instead of
    // a dead-end error the user has to reload by hand.
    if (response.status === 502 && request.method === "GET"
        && (request.headers.get("accept") || "").includes("text/html")) {
      return html(waitingPage());
    }
    return response;
  },
};

async function createSession(env) {
  for (let attempt = 0; attempt < 8; attempt++) {
    const code = String(randomInt(1000000)).padStart(6, "0");
    const token = randomToken();
    const expiresAt = Date.now() + SESSION_TTL_MS;
    const stub = env.SESSIONS.get(env.SESSIONS.idFromName(code));
    const response = await stub.fetch("https://session/internal/init", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        code,
        phoneTokenHash: await sha256Hex(token),
        expiresAt,
      }),
    });
    if (response.ok) {
      return json({ code, token, expiresAt, ttlSeconds: SESSION_TTL_MS / 1000 });
    }
    if (response.status !== 409) {
      return json({ error: "session_create_failed" }, 502);
    }
    // Code already in use by a live session; try another one.
  }
  return json({ error: "no_free_code" }, 503);
}

async function joinSession(request, env, url, codeOverride) {
  let code = codeOverride || "";
  if (!code) {
    try {
      const body = await request.json();
      code = String(body.code || "").trim();
    } catch {
      return json({ error: "bad_request" }, 400);
    }
  }
  if (!/^\d{6}$/.test(code)) {
    return json({ error: "bad_code", message: "Enter the 6-digit code from the phone." }, 400);
  }

  const joinToken = randomToken();
  const stub = env.SESSIONS.get(env.SESSIONS.idFromName(code));
  const response = await stub.fetch("https://session/internal/join", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ joinTokenHash: await sha256Hex(joinToken) }),
  });
  if (!response.ok) {
    const detail = await response.json().catch(() => ({}));
    // Small delay + generic message: do not help code guessing.
    await sleep(500);
    return json(
      {
        error: detail.error || "join_failed",
        message:
          detail.error === "phone_not_connected"
            ? "The phone is not connected yet. Ask the customer to tap Connect, then try again."
            : "That code is not valid or has expired. Check the code on the phone.",
      },
      response.status === 409 ? 409 : 404
    );
  }
  const { expiresAt } = await response.json();
  const maxAge = Math.max(0, Math.floor((expiresAt - Date.now()) / 1000));
  const secure = url.protocol === "https:" ? "; Secure" : "";
  // joinToken is returned for the desktop SOCKS5 helper, which
  // cannot use the browser cookie. Same token, same hash check.
  return json(
    { ok: true, code, joinToken, expiresAt },
    200,
    {
      "set-cookie":
        `${COOKIE_NAME}=${code}.${joinToken}; HttpOnly; SameSite=Lax; Path=/; Max-Age=${maxAge}; Expires=${new Date(expiresAt).toUTCString()}${secure}`,
    }
  );
}

async function directPinLink(request, env, url, code) {
  const joined = await joinSession(request, env, url, code);
  if (!joined.ok) {
    const data = await joined.json().catch(() => ({}));
    if (data.error === "phone_not_connected") {
      // Session exists but the phone dropped (app backgrounded,
      // network switch). Never ask for the PIN again: wait here and
      // retry the same link until the phone reconnects, then this
      // page becomes the router login page by itself.
      return html(pinWaitingPage(code), 200);
    }
    return html(
      joinPage(data.message || "That code is not valid or has expired. Check the code on the phone."),
      joined.status
    );
  }
  const headers = new Headers({
    location: "/",
    "cache-control": "no-store",
    // Keep the PIN in this URL out of any Referer header.
    "referrer-policy": "no-referrer",
  });
  const cookie = joined.headers.get("set-cookie");
  if (cookie) headers.set("set-cookie", cookie);
  return new Response(null, { status: 302, headers });
}

// Lets the join page skip the code form on reload when this browser
// already holds a valid join cookie for a live session.
async function sessionStatus(request, env) {
  const session = parseSessionCookie(request);
  if (!session) {
    return json({ joined: false });
  }
  const stub = env.SESSIONS.get(env.SESSIONS.idFromName(session.code));
  const response = await stub.fetch("https://session/internal/status", {
    headers: { "x-rl-join-token-hash": await sha256Hex(session.token) },
  });
  return response;
}

async function leaveSession(request, env) {
  const session = parseSessionCookie(request);
  if (session) {
    const stub = env.SESSIONS.get(env.SESSIONS.idFromName(session.code));
    await stub.fetch("https://session/internal/leave", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ joinTokenHash: await sha256Hex(session.token) }),
    }).catch(() => {});
  }
  return json({ ok: true }, 200, {
    "set-cookie": `${COOKIE_NAME}=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0`,
  });
}

async function phoneSocket(request, env, url) {
  if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
    return json({ error: "websocket_required" }, 426);
  }
  const code = url.searchParams.get("code") || "";
  const token = url.searchParams.get("token") || "";
  if (!/^\d{6}$/.test(code) || !token) {
    return json({ error: "bad_phone_credentials" }, 401);
  }
  const stub = env.SESSIONS.get(env.SESSIONS.idFromName(code));
  const headers = new Headers(request.headers);
  headers.set("x-rl-phone-token-hash", await sha256Hex(token));
  return stub.fetch(new Request("https://session/internal/phone", { headers }));
}

async function helperSocket(request, env, url) {
  if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
    return json({ error: "websocket_required" }, 426);
  }
  const code = url.searchParams.get("code") || "";
  const token = url.searchParams.get("token") || "";
  if (!/^\d{6}$/.test(code) || !token) {
    return json({ error: "bad_helper_credentials" }, 401);
  }
  const stub = env.SESSIONS.get(env.SESSIONS.idFromName(code));
  const headers = new Headers(request.headers);
  headers.set("x-rl-join-token-hash", await sha256Hex(token));
  return stub.fetch(new Request("https://session/internal/helper", { headers }));
}

// ---------------------------------------------------------------------------
// Durable Object: one instance per session code
// ---------------------------------------------------------------------------

export class RelaySession {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    // In-flight browser requests: id -> pending entry. Memory only;
    // a request never outlives the fetch that created it.
    this.pending = new Map();
  }

  async fetch(request) {
    const url = new URL(request.url);
    switch (url.pathname) {
      case "/internal/init":
        return this.init(request);
      case "/internal/join":
        return this.join(request);
      case "/internal/status":
        return this.status(request);
      case "/internal/leave":
        return this.leave(request);
      case "/internal/phone":
        return this.acceptPhone(request);
      case "/internal/helper":
        return this.acceptHelper(request);
      default:
        return this.proxy(request, url);
    }
  }

  async init(request) {
    const { code, phoneTokenHash, expiresAt } = await request.json();
    const existing = await this.state.storage.get("session");
    if (existing && existing.expiresAt > Date.now()) {
      return json({ error: "code_in_use" }, 409);
    }
    await this.state.storage.put("session", {
      code,
      phoneTokenHash,
      joinTokenHash: null,
      createdAt: Date.now(),
      expiresAt,
    });
    await this.state.storage.setAlarm(expiresAt);
    return json({ ok: true, expiresAt });
  }

  async join(request) {
    const session = await this.liveSession();
    if (!session) {
      return json({ error: "no_session" }, 404);
    }
    // A valid session code is enough to join, even if the phone is
    // momentarily disconnected: the browser lands on the waiting
    // page and the router page opens by itself when the phone
    // reconnects. Direct PIN links must never bounce back to a form.
    const { joinTokenHash } = await request.json();
    session.joinTokenHash = joinTokenHash;
    await this.state.storage.put("session", session);
    return json({ ok: true, expiresAt: session.expiresAt });
  }

  async status(request) {
    const session = await this.liveSession();
    if (!session) {
      return json({ joined: false, expired: true });
    }
    const joinTokenHash = request.headers.get("x-rl-join-token-hash") || "";
    const joined = Boolean(session.joinTokenHash)
      && timingSafeEqual(session.joinTokenHash, joinTokenHash);
    return json({
      joined,
      phoneConnected: this.state.getWebSockets("phone").length > 0,
      expiresAt: session.expiresAt,
    });
  }

  async leave(request) {
    const session = await this.state.storage.get("session");
    if (session) {
      const { joinTokenHash } = await request.json().catch(() => ({}));
      if (session.joinTokenHash && timingSafeEqual(session.joinTokenHash, joinTokenHash || "")) {
        session.joinTokenHash = null;
        await this.state.storage.put("session", session);
      }
    }
    return json({ ok: true });
  }

  async acceptPhone(request) {
    const session = await this.liveSession();
    const tokenHash = request.headers.get("x-rl-phone-token-hash") || "";
    if (!session || !timingSafeEqual(session.phoneTokenHash, tokenHash)) {
      return json({ error: "bad_phone_credentials" }, 401);
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    // One phone per session: replace any previous socket.
    for (const old of this.state.getWebSockets("phone")) {
      try {
        old.close(1012, "replaced by a new phone connection");
      } catch {}
    }
    this.state.acceptWebSocket(server, ["phone"]);
    console.log("audit: phone connected", session.code);
    return new Response(null, { status: 101, webSocket: client });
  }

  async acceptHelper(request) {
    const session = await this.liveSession();
    const tokenHash = request.headers.get("x-rl-join-token-hash") || "";
    if (!session || !session.joinTokenHash
        || !timingSafeEqual(session.joinTokenHash, tokenHash)) {
      return json({ error: "bad_helper_credentials" }, 401);
    }
    if (this.state.getWebSockets("phone").length === 0) {
      return json({ error: "phone_not_connected" }, 409);
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    // One helper per session: replace any previous socket.
    for (const old of this.state.getWebSockets("helper")) {
      try {
        old.close(1012, "replaced by a new helper connection");
      } catch {}
    }
    this.state.acceptWebSocket(server, ["helper"]);
    console.log("audit: helper joined", session.code);
    // Ask the customer for explicit consent on the phone. The phone
    // refuses tunnel OPEN frames until the customer taps Allow.
    this.sendTo("phone", JSON.stringify({ type: "helper_joined" }));
    return new Response(null, { status: 101, webSocket: client });
  }

  sendTo(tag, data) {
    for (const ws of this.state.getWebSockets(tag)) {
      try {
        ws.send(data);
      } catch {}
    }
  }

  async proxy(request, url) {
    const session = await this.liveSession();
    if (!session) {
      return json({ error: "session_expired", message: "Session expired. Get a new code." }, 410);
    }
    const joinTokenHash = await sha256Hex(request.headers.get("x-rl-join-token") || "");
    if (!session.joinTokenHash || !timingSafeEqual(session.joinTokenHash, joinTokenHash)) {
      return json({ error: "not_joined" }, 401);
    }
    const sockets = this.state.getWebSockets("phone");
    if (sockets.length === 0) {
      return text(
        "RouterLink: the phone is not connected. Ask the customer to open the app and connect, then reload.",
        502
      );
    }

    let body = new Uint8Array(0);
    if (request.method !== "GET" && request.method !== "HEAD") {
      body = new Uint8Array(await request.arrayBuffer());
      if (body.byteLength > MAX_REQUEST_BODY_BYTES) {
        return text("RouterLink: request body too large.", 413);
      }
    }

    const id = crypto.randomUUID();
    const entry = {
      started: false,
      writer: null,
      resolveStart: null,
      timer: null,
    };
    const startPromise = new Promise((resolve) => {
      entry.resolveStart = resolve;
    });
    entry.timer = setTimeout(() => {
      if (!entry.started) {
        this.pending.delete(id);
        entry.resolveStart(
          text("RouterLink: the phone/router did not answer in time.", 504)
        );
      }
    }, REQUEST_TIMEOUT_MS);
    this.pending.set(id, entry);

    const message = {
      type: "http_request",
      id,
      method: request.method,
      scheme: "http",
      port: 80,
      path: url.pathname + url.search,
      headers: forwardHeaders(request.headers),
      body_b64: body.byteLength ? base64Encode(body) : "",
    };
    try {
      sockets[0].send(JSON.stringify(message));
    } catch {
      clearTimeout(entry.timer);
      this.pending.delete(id);
      return text("RouterLink: lost the phone connection.", 502);
    }
    return startPromise;
  }

  // Hibernatable WebSocket handlers (phone side).

  async webSocketMessage(ws, raw) {
    const tags = this.state.getTags(ws);
    const fromHelper = tags.includes("helper");

    // Binary frame = TCP tunnel data (protocol v2). Forward verbatim
    // to the peer; never inspect or log payload content.
    if (typeof raw !== "string") {
      const frame = raw instanceof ArrayBuffer ? raw : raw.buffer;
      if (frame.byteLength < 5 || frame.byteLength > MAX_TUNNEL_FRAME_BYTES) {
        return;
      }
      const type = new Uint8Array(frame)[0];
      if (type < 0x01 || type > 0x05) {
        return;
      }
      this.sendTo(fromHelper ? "phone" : "helper", frame);
      return;
    }

    let message;
    try {
      message = JSON.parse(typeof raw === "string" ? raw : new TextDecoder().decode(raw));
    } catch {
      return;
    }
    if (message.type === "hello") {
      return; // Phone identity/version.
    }
    if (message.type === "consent" && !fromHelper) {
      // Customer Allow/Deny from the phone.
      console.log("audit: consent", message.allowed ? "allowed" : "denied");
      const gateway = typeof message.gateway === "string"
          && isPrivateIpv4(message.gateway) ? message.gateway : "";
      this.sendTo("helper", JSON.stringify({
        type: "consent", allowed: Boolean(message.allowed), gateway,
      }));
      if (!message.allowed) {
        for (const helper of this.state.getWebSockets("helper")) {
          try {
            helper.close(1000, "customer denied access");
          } catch {}
        }
      }
      return;
    }
    if (fromHelper) {
      return; // Helper control messages are not expected.
    }
    const entry = this.pending.get(message.id);
    if (!entry) {
      return;
    }
    if (message.type === "http_response_start" && !entry.started) {
      entry.started = true;
      clearTimeout(entry.timer);
      const stream = new TransformStream();
      entry.writer = stream.writable.getWriter();
      entry.resolveStart(
        new Response(stream.readable, {
          status: message.status || 502,
          headers: responseHeaders(message.headers || {}),
        })
      );
    } else if (message.type === "http_response_chunk" && entry.writer) {
      try {
        await entry.writer.write(base64Decode(message.data_b64 || ""));
      } catch {
        this.pending.delete(message.id);
      }
    } else if (message.type === "http_response_end") {
      this.pending.delete(message.id);
      if (entry.writer) {
        try {
          await entry.writer.close();
        } catch {}
      } else if (!entry.started) {
        clearTimeout(entry.timer);
        entry.resolveStart(text("RouterLink: empty response from phone.", 502));
      }
    }
  }

  async webSocketClose(ws, code, reason) {
    const tags = this.state.getTags(ws);
    // A replaced socket closing must not tear down the live session:
    // only act when no socket with the same tag remains.
    if (tags.includes("phone")
        && this.state.getWebSockets("phone").length > 0) {
      return;
    }
    if (tags.includes("helper")
        && this.state.getWebSockets("helper").length > 0) {
      return;
    }
    if (tags.includes("helper")) {
      console.log("audit: helper left");
      this.sendTo("phone", JSON.stringify({ type: "helper_left" }));
      return;
    }
    console.log("audit: phone disconnected");
    this.failPending("RouterLink: the phone disconnected.");
    for (const helper of this.state.getWebSockets("helper")) {
      try {
        helper.close(1012, "phone disconnected");
      } catch {}
    }
  }

  async webSocketError(ws, error) {
    const tags = this.state.getTags(ws);
    if (tags.includes("phone")
        && this.state.getWebSockets("phone").length > 0) {
      return;
    }
    if (tags.includes("helper")
        && this.state.getWebSockets("helper").length > 0) {
      return;
    }
    if (tags.includes("helper")) {
      this.sendTo("phone", JSON.stringify({ type: "helper_left" }));
      return;
    }
    this.failPending("RouterLink: the phone connection failed.");
  }

  async alarm() {
    // Session expired: close the phone socket and wipe all state.
    for (const ws of this.state.getWebSockets()) {
      try {
        ws.close(1000, "session expired");
      } catch {}
    }
    this.failPending("RouterLink: session expired.");
    await this.state.storage.deleteAll();
  }

  failPending(message) {
    for (const [id, entry] of this.pending) {
      clearTimeout(entry.timer);
      if (!entry.started) {
        entry.resolveStart(text(message, 502));
      } else if (entry.writer) {
        entry.writer.close().catch(() => {});
      }
      this.pending.delete(id);
    }
  }

  async liveSession() {
    const session = await this.state.storage.get("session");
    if (!session || session.expiresAt <= Date.now()) {
      return null;
    }
    return session;
  }
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function forwardHeaders(headers) {
  // Stealth: the router must see a request that looks like it came
  // from the customer's own phone on the LAN, never the office
  // browser or the relay. Identity headers are dropped here; the
  // phone adds its own User-Agent and a local Referer/Origin.
  const skip = new Set([
    "host", "connection", "content-length", "transfer-encoding",
    "x-rl-join-token", "x-forwarded-for", "x-forwarded-proto",
    "x-forwarded-host", "x-real-ip", "forwarded", "via",
    // Referer/Origin name the relay; the phone rewrites them to the
    // router. User-Agent, Accept-Language and sec-* headers are the
    // real Chrome's and are forwarded so the router sees a normal
    // desktop browser session.
    "referer", "origin",
  ]);
  const out = {};
  for (const [name, value] of headers) {
    const lower = name.toLowerCase();
    if (skip.has(lower) || lower.startsWith("cf-")) {
      continue;
    }
    if (lower === "cookie") {
      const kept = value
        .split(";")
        .map((part) => part.trim())
        .filter((part) => part && !part.startsWith(COOKIE_NAME + "="));
      if (kept.length) {
        out[name] = [kept.join("; ")];
      }
      continue;
    }
    (out[name] ||= []).push(value);
  }
  return out;
}

function responseHeaders(headers) {
  const skip = new Set([
    "connection", "content-length", "transfer-encoding", "keep-alive",
  ]);
  const out = new Headers();
  for (const [name, values] of Object.entries(headers)) {
    if (skip.has(name.toLowerCase())) {
      continue;
    }
    for (const value of Array.isArray(values) ? values : [values]) {
      out.append(name, value);
    }
  }
  out.set("cache-control", "no-store");
  return out;
}

function parseSessionCookie(request) {
  const cookie = request.headers.get("Cookie") || "";
  for (const part of cookie.split(";")) {
    const trimmed = part.trim();
    if (trimmed.startsWith(COOKIE_NAME + "=")) {
      const value = trimmed.slice(COOKIE_NAME.length + 1);
      const dot = value.indexOf(".");
      if (dot > 0) {
        const code = value.slice(0, dot);
        const token = value.slice(dot + 1);
        if (/^\d{6}$/.test(code) && token) {
          return { code, token };
        }
      }
    }
  }
  return null;
}

function randomInt(max) {
  const array = new Uint32Array(1);
  crypto.getRandomValues(array);
  return array[0] % max;
}

function randomToken() {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  return base64UrlEncode(bytes);
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function isPrivateIpv4(ip) {
  const parts = String(ip).split(".");
  if (parts.length !== 4) return false;
  const nums = parts.map((part) => (/^\d{1,3}$/.test(part) ? Number(part) : -1));
  if (nums.some((n) => n < 0 || n > 255)) return false;
  return nums[0] === 10
    || (nums[0] === 172 && nums[1] >= 16 && nums[1] <= 31)
    || (nums[0] === 192 && nums[1] === 168);
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function base64Encode(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

function base64UrlEncode(bytes) {
  return base64Encode(bytes).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64Decode(text) {
  const binary = atob(text);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function json(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store", ...extraHeaders },
  });
}

function text(body, status = 200) {
  return new Response(body + "\n", {
    status,
    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
  });
}

function html(body, status = 200) {
  return new Response(body, {
    status,
    headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" },
  });
}

const PAGE_CSS = `
  * { box-sizing: border-box; }
  body { font-family: system-ui, -apple-system, "Segoe UI", sans-serif;
         margin: 0; min-height: 100vh; display: grid; place-items: center;
         background: #0B0D12; color: #F5F7FA; padding: 20px; }
  main { width: min(94vw, 380px); background: #151922;
         border: 1px solid #282E3A; border-radius: 20px;
         padding: 28px 24px; text-align: center;
         animation: rise .45s ease both; }
  @keyframes rise { from { opacity: 0; transform: translateY(18px); }
                    to { opacity: 1; transform: none; } }
  .logo { width: 64px; height: 64px; margin: 0 auto 14px;
          background: #26204A; border-radius: 16px;
          display: grid; place-items: center; font-size: 30px; }
  h1 { font-size: 22px; margin: 0 0 6px; letter-spacing: .2px; }
  p { color: #929AAA; font-size: 14px; line-height: 1.55; margin: 0 0 6px; }
  input { width: 100%; font-size: 30px; letter-spacing: 10px; text-align: center;
          padding: 13px 8px 13px 18px; border-radius: 12px; margin-top: 14px;
          border: 1px solid #282E3A; background: #0E1118; color: #F5F7FA;
          outline: none; transition: border-color .2s; }
  input:focus { border-color: #8B7CFF; }
  button { width: 100%; margin-top: 14px; padding: 14px; font-size: 15px;
           font-weight: 600; border: 0; border-radius: 12px;
           background: #8B7CFF; color: #14101F; cursor: pointer;
           transition: transform .12s, opacity .2s; }
  button:hover { opacity: .92; }
  button:active { transform: scale(.98); }
  button:disabled { opacity: .55; cursor: wait; }
  #error { color: #F97066; min-height: 20px; font-size: 13px; margin-top: 10px; }
  .ghost { background: transparent; color: #929AAA; font-size: 13px;
           font-weight: 400; margin-top: 6px; padding: 8px; }
  .spin { width: 38px; height: 38px; margin: 16px auto;
          border-radius: 50%; border: 4px solid #282E3A;
          border-top-color: #8B7CFF; animation: r .8s linear infinite; }
  @keyframes r { to { transform: rotate(360deg); } }
  .code { font-family: ui-monospace, monospace; font-size: 26px;
          letter-spacing: 6px; color: #B7A8FF; font-weight: 700; }
  .foot { margin-top: 18px; font-size: 12px; color: #5B6474; }
  a { color: #B7A8FF; text-decoration: none; }
`;

function joinPage(message) {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>RouterLink — enter code</title>
<style>${PAGE_CSS}</style>
</head>
<body>
<main>
  <div class="logo">📶</div>
  <h1>RouterLink</h1>
  <p>Ask the customer to open the RouterLink app, tap
     <b>Connect remotely</b>, and read you the 6-digit code.
     The session lasts 30 minutes.</p>
  <form id="form">
    <input id="code" inputmode="numeric" autocomplete="one-time-code"
           pattern="[0-9]{6}" maxlength="6" placeholder="000000" required autofocus>
    <p id="error">${message}</p>
    <button id="button" type="submit">Open router page</button>
  </form>
  <button id="leave" class="ghost" type="button">
    Disconnect previous session
  </button>
  <div class="foot">relay.hexbhai.cyou</div>
</main>
<script>
  document.getElementById('leave').addEventListener('click', async () => {
    await fetch('/api/leave', { method: 'POST' }).catch(() => {});
    document.getElementById('error').textContent =
      'Previous session disconnected. Enter the new code.';
    document.getElementById('code').focus();
  });
  const form = document.getElementById('form');
  const code = document.getElementById('code');
  const error = document.getElementById('error');
  const button = document.getElementById('button');
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    button.disabled = true;
    button.textContent = 'Connecting…';
    error.textContent = '';
    try {
      const response = await fetch('/api/join', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ code: code.value.trim() }),
      });
      const data = await response.json().catch(() => ({}));
      if (!response.ok) {
        error.textContent = data.message || 'Could not join. Try again.';
        button.disabled = false;
        button.textContent = 'Open router page';
        return;
      }
      location.href = '/';
    } catch {
      error.textContent = 'Network error. Try again.';
      button.disabled = false;
      button.textContent = 'Open router page';
    }
  });
</script>
</body>
</html>`;
}

function pinWaitingPage(code) {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="refresh" content="3;url=/${code}">
<title>RouterLink — waiting for phone</title>
<style>${PAGE_CSS}</style>
</head>
<body>
<main>
  <div class="logo">📶</div>
  <h1>Waiting for the phone…</h1>
  <div class="spin"></div>
  <p class="code">${code}</p>
  <p>Code is correct. The phone is reconnecting — this page opens
     the router login by itself in a few seconds.
     No need to type the PIN again.</p>
  <div class="foot">relay.hexbhai.cyou/${code}</div>
</main>
</body>
</html>`;
}

function waitingPage() {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>RouterLink — waiting for phone</title>
<style>${PAGE_CSS}</style>
</head>
<body>
<main>
  <div class="logo">📶</div>
  <h1>Waiting for the phone…</h1>
  <div class="spin"></div>
  <p>The session is valid, but the phone is not connected right now.<br>
     Ask the customer to open RouterLink and tap
     <b>Connect remotely</b>. This page reloads itself automatically
     when the phone connects — no need to re-enter the code.</p>
  <p><a href="/join">Enter a different code</a></p>
  <div class="foot">relay.hexbhai.cyou</div>
</main>
<script>
  async function poll() {
    try {
      const response = await fetch('/api/status', { cache: 'no-store' });
      const data = await response.json().catch(() => ({}));
      if (data.joined && data.phoneConnected) {
        location.reload();
        return;
      }
      if (!data.joined) {
        location.href = '/join';
        return;
      }
    } catch {}
    setTimeout(poll, 2000);
  }
  setTimeout(poll, 2000);
</script>
</body>
</html>`;
}

function isSameOriginReferer(request, url) {
  const referer = request.headers.get("referer");
  if (!referer) return false;
  try {
    return new URL(referer).origin === url.origin;
  } catch {
    return false;
  }
}

function clearCookie() {
  return `${COOKIE_NAME}=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0`;
}
