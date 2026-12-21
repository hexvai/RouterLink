package com.routerlink.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 2 reverse HTTP proxy: executes HTTP requests received from the
 * relay against the router, and streams the responses back.
 *
 * <p>Protocol (JSON text messages over the WebSocket, see
 * docs/ARCHITECTURE.md):
 * <pre>
 * relay -&gt; phone  {"type":"http_request","id":"1","method":"GET",
 *                    "scheme":"http","port":80,"path":"/index.html",
 *                    "headers":{"Accept":["text/html"]},"body_b64":""}
 * phone -&gt; relay  {"type":"http_response_start","id":"1","status":200,
 *                    "reason":"OK","headers":{...}}
 * phone -&gt; relay  {"type":"http_response_chunk","id":"1","data_b64":"..."}
 * phone -&gt; relay  {"type":"http_response_end","id":"1"}
 * </pre>
 *
 * <p>Safety rules, checked for every request before any socket opens:
 * the target is always the configured gateway (the relay cannot choose a
 * host), the gateway must be a private IPv4 address, the port must be a
 * whitelisted web port, and the path must be a plain origin-form path.
 * Redirects are returned to the browser as-is (rewriting is Phase 5).
 */
public final class ReverseProxy {

    /** Sends one JSON message to the relay. */
    public interface Sender {
        boolean send(String json);
    }

    /** Opens a connection to the router; on Android this binds to Wi-Fi. */
    public interface ConnectionFactory {
        HttpURLConnection open(URL url) throws IOException;
    }

    public interface Logger {
        void log(String line);
    }

    private static final int MAX_REQUEST_BODY_BYTES = 2 * 1024 * 1024;
    private static final long MAX_RESPONSE_BYTES = 32L * 1024 * 1024;
    private static final int CHUNK_BYTES = 24 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private static final Set<String> ALLOWED_METHODS = new HashSet<>();
    private static final Set<String> HOP_BY_HOP = new HashSet<>();

    static {
        for (String m : new String[]{"GET", "POST", "HEAD", "PUT", "DELETE", "PATCH", "OPTIONS"}) {
            ALLOWED_METHODS.add(m);
        }
        for (String h : new String[]{"connection", "keep-alive", "proxy-connection",
                "proxy-authenticate", "proxy-authorization", "te", "trailer",
                "transfer-encoding", "upgrade", "content-length", "host",
                // Never forward Accept-Encoding: the phone decompresses
                // gzip/deflate itself and always sends plain bytes to the
                // relay, so the browser can never receive raw gzip.
                "accept-encoding",
                // Stealth: never let the router see the office browser
                // or the relay. These are replaced below with the
                // phone's own identity and a local-looking Referer.
                "referer", "origin",
                "x-forwarded-for", "x-forwarded-proto", "x-forwarded-host",
                "x-real-ip", "forwarded", "via"}) {
            HOP_BY_HOP.add(h);
        }
    }

    private final String gatewayIp;
    private final String userAgent;
    private final Sender sender;
    private final ConnectionFactory connectionFactory;
    private final Logger logger;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final AtomicInteger requestCount = new AtomicInteger();

    public ReverseProxy(String gatewayIp, Sender sender,
                        ConnectionFactory connectionFactory, Logger logger) {
        this(gatewayIp, null, sender, connectionFactory, logger);
    }

    public ReverseProxy(String gatewayIp, String userAgent, Sender sender,
                        ConnectionFactory connectionFactory, Logger logger) {
        this.gatewayIp = gatewayIp;
        this.userAgent = userAgent;
        this.sender = sender;
        this.connectionFactory = connectionFactory;
        this.logger = logger;
    }

    public int getRequestCount() {
        return requestCount.get();
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    /** Handles one JSON message from the relay. Safe from any thread. */
    public void handleMessage(String json) {
        final JSONObject message;
        try {
            message = new JSONObject(json);
        } catch (JSONException e) {
            logger.log("Ignored non-JSON relay message");
            return;
        }
        if (!"http_request".equals(message.optString("type"))) {
            logger.log("Ignored relay message type: " + message.optString("type"));
            return;
        }
        executor.execute(() -> execute(message));
    }

    private void execute(JSONObject request) {
        String id = request.optString("id", "");
        boolean responseStarted = false;
        try {
            String method = request.optString("method", "GET").toUpperCase(Locale.ROOT);
            String scheme = request.optString("scheme", "http").toLowerCase(Locale.ROOT);
            int port = request.optInt("port", "https".equals(scheme) ? 443 : 80);
            String path = request.optString("path", "/");

            String refusal = validate(method, scheme, port, path);
            if (refusal != null) {
                logger.log(method + " " + path + " -> refused: " + refusal);
                sendSynthetic(id, 400, "Bad Request", refusal);
                return;
            }

            byte[] body = decodeBody(request.optString("body_b64", ""));
            if (body == null) {
                sendSynthetic(id, 413, "Payload Too Large",
                        "Request body larger than " + MAX_REQUEST_BODY_BYTES + " bytes");
                return;
            }

            URL url = new URL(scheme, gatewayIp, port, path);
            HttpURLConnection connection = connectionFactory.open(url);
            try {
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod(method);
                copyRequestHeaders(request.optJSONObject("headers"), connection);
                applyPhoneIdentity(connection, scheme, port, path);
                connection.setRequestProperty("Host",
                        isDefaultPort(scheme, port) ? gatewayIp : gatewayIp + ":" + port);

                if (body.length > 0 && !method.equals("GET") && !method.equals("HEAD")) {
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(body.length);
                    try (OutputStream os = connection.getOutputStream()) {
                        os.write(body);
                    }
                }

                int status = connection.getResponseCode();
                String reason = connection.getResponseMessage();
                // Open (and if needed decompress) the body BEFORE sending
                // response_start, so headers can be corrected to match
                // the plain bytes the browser will receive. Some routers
                // send a gzip body with no Content-Encoding header at
                // all, so the gzip magic bytes are sniffed too.
                PreparedBody prepared = prepareBody(connection, status, method);
                java.io.InputStream bodyStream = prepared.stream;
                if (bodyStream != null
                        && isTextual(connection.getContentType(), path)) {
                    byte[] raw = readAll(bodyStream, 32 * 1024 * 1024);
                    if (raw.length <= 8 * 1024 * 1024) {
                        raw = rewriteBody(raw).getBytes(
                                java.nio.charset.StandardCharsets.ISO_8859_1);
                    }
                    bodyStream = new java.io.ByteArrayInputStream(raw);
                }
                sendResponseStart(id, status, reason, connection.getHeaderFields(),
                        prepared.decompressed, path);
                responseStarted = true;
                long sent = streamBody(id, bodyStream);
                sendEnd(id);
                requestCount.incrementAndGet();
                logger.log(method + " " + path + " -> " + status
                        + " (" + sent + " bytes)");
            } finally {
                connection.disconnect();
            }
        } catch (Exception e) {
            String detail = e.getMessage() != null ? e.getMessage() : e.toString();
            logger.log("Proxy error: " + detail);
            if (!responseStarted) {
                sendSynthetic(id, 502, "Bad Gateway",
                        "RouterLink could not reach the router at " + gatewayIp
                                + ": " + detail);
            } else {
                // Headers already sent; end the response so the browser
                // does not hang, even though the body is truncated.
                sendEnd(id);
            }
        }
    }

    private String validate(String method, String scheme, int port, String path) {
        if (!PrivateIp.isPrivateIpv4(gatewayIp)) {
            return "gateway " + gatewayIp + " is not a private IPv4 address";
        }
        if (!ALLOWED_METHODS.contains(method)) {
            return "method " + method + " is not allowed";
        }
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return "scheme " + scheme + " is not allowed";
        }
        if (port != 80 && port != 443 && port != 8080 && port != 8443) {
            return "port " + port + " is not a whitelisted web port";
        }
        if (path.isEmpty() || path.charAt(0) != '/' || path.startsWith("//")
                || path.length() > 8192) {
            return "path must be an origin-form path starting with a single /";
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= ' ' || c == 0x7F) {
                return "path contains illegal characters";
            }
        }
        return null;
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
    }

    private static byte[] decodeBody(String base64) {
        if (base64 == null || base64.isEmpty()) {
            return new byte[0];
        }
        byte[] body;
        try {
            body = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return null;
        }
        return body.length > MAX_REQUEST_BODY_BYTES ? null : body;
    }

    /**
     * Browser-only mode, as native as possible: the real Chrome
     * User-Agent / Accept-Language / sec-* headers are forwarded
     * untouched, the LAN source IP is the phone's, Host is the
     * gateway, and Referer/Origin point at the router itself — the
     * combination a router expects from a local desktop browser.
     * Nothing names the relay.
     */
    private void applyPhoneIdentity(HttpURLConnection connection,
                                    String scheme, int port, String path) {
        if (connection.getRequestProperty("User-Agent") == null
                && userAgent != null && !userAgent.isEmpty()) {
            connection.setRequestProperty("User-Agent", userAgent);
        }
        String origin = scheme + "://" + gatewayIp
                + (isDefaultPort(scheme, port) ? "" : ":" + port);
        connection.setRequestProperty("Referer", origin + "/");
        connection.setRequestProperty("Origin", origin);
    }

    private static void copyRequestHeaders(JSONObject headers,
                                           HttpURLConnection connection) {
        if (headers == null) {
            return;
        }
        Iterator<String> names = headers.keys();
        while (names.hasNext()) {
            String name = names.next();
            String lower = name.toLowerCase(Locale.ROOT);
            if (HOP_BY_HOP.contains(lower) || lower.startsWith("cf-")) {
                continue;
            }
            JSONArray values = headers.optJSONArray(name);
            if (values == null) {
                String single = headers.optString(name, "");
                if (!single.isEmpty()) {
                    connection.addRequestProperty(name, single);
                }
                continue;
            }
            for (int i = 0; i < values.length(); i++) {
                String value = values.optString(i, "");
                if (!value.isEmpty()) {
                    connection.addRequestProperty(name, value);
                }
            }
        }
    }

    private void sendResponseStart(String id, int status, String reason,
                                   Map<String, List<String>> headerFields,
                                   boolean bodyDecompressed, String path)
            throws JSONException {
        JSONObject headers = new JSONObject();
        String contentType = null;
        boolean htmlPath = path.toLowerCase(Locale.ROOT).contains(".htm");
        if (headerFields != null) {
            for (Map.Entry<String, List<String>> entry : headerFields.entrySet()) {
                String name = entry.getKey();
                if (name == null || HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (name.equalsIgnoreCase("content-type")
                        && !entry.getValue().isEmpty()) {
                    contentType = entry.getValue().get(0);
                }
                if (bodyDecompressed
                        && name.equalsIgnoreCase("content-encoding")) {
                    // Body is decompressed on the phone; the header
                    // would make the browser try to decode plain bytes.
                    continue;
                }
                if (name.equalsIgnoreCase("content-length")
                        || name.equalsIgnoreCase("content-security-policy")
                        || name.equalsIgnoreCase("x-frame-options")) {
                    // Body may be decompressed/rewritten; CSP and frame
                    // rules written for the router origin break the
                    // relay origin the browser actually sees.
                    continue;
                }
                if (htmlPath && name.equalsIgnoreCase("content-disposition")) {
                    // Some routers mark pages as downloads; the browser
                    // would save/show raw bytes instead of rendering.
                    continue;
                }
                JSONArray values = new JSONArray();
                for (String value : entry.getValue()) {
                    values.put(rewriteResponseHeader(name, value));
                }
                headers.put(name, values);
            }
        }
        if (bodyDecompressed && htmlPath && (contentType == null
                || contentType.toLowerCase(Locale.ROOT).contains("gzip")
                || contentType.toLowerCase(Locale.ROOT).contains("octet-stream"))) {
            headers.put("Content-Type",
                    new JSONArray().put("text/html; charset=utf-8"));
        }
        JSONObject start = new JSONObject();
        start.put("type", "http_response_start");
        start.put("id", id);
        start.put("status", status);
        start.put("reason", reason != null ? reason : "");
        start.put("headers", headers);
        sender.send(start.toString());
    }

    /**
     * Rewrites response headers that would send the browser to the
     * router IP directly (leaving the relay) or make it reject
     * cookies for the relay domain.
     */
    String rewriteResponseHeader(String name, String value) {
        if (value == null) {
            return "";
        }
        if (name.equalsIgnoreCase("location")
                || name.equalsIgnoreCase("refresh")) {
            return value.replaceAll(
                    "(?i)https?://" + java.util.regex.Pattern.quote(gatewayIp)
                            + "(:\\d+)?", "");
        }
        if (name.equalsIgnoreCase("set-cookie")) {
            // Domain=<router IP> is rejected on the relay domain;
            // Secure/SameSite=None can break the login session.
            return value
                    .replaceAll("(?i);\\s*domain=[^;]*", "")
                    .replaceAll("(?i);\\s*secure\\b", "")
                    .replaceAll("(?i);\\s*samesite=none", "; SameSite=Lax");
        }
        return value;
    }

    /**
     * Rewrites absolute router URLs in HTML/JS/CSS/JSON to relative
     * paths, so links, forms, scripts and AJAX stay on the relay
     * origin instead of jumping to the unreachable router IP.
     * ISO-8859-1 keeps a 1:1 byte mapping for any charset.
     */
    String rewriteBody(byte[] body) {
        String text = new String(body, java.nio.charset.StandardCharsets.ISO_8859_1);
        String ip = java.util.regex.Pattern.quote(gatewayIp);
        text = text.replaceAll("(?i)https?://" + ip + "(:\\d+)?", "");
        text = text.replaceAll("(?i)https?:\\\\/\\\\/" + ip + "(:\\d+)?", "");
        text = text.replaceAll("//" + ip + "(:\\d+)?", "");
        return text;
    }

    private boolean isTextual(String contentType, String path) {
        String lower = contentType == null ? ""
                : contentType.toLowerCase(Locale.ROOT);
        String p = path.toLowerCase(Locale.ROOT);
        return lower.contains("text/")
                || lower.contains("javascript")
                || lower.contains("json")
                || lower.contains("xml")
                || p.contains(".htm") || p.endsWith(".js")
                || p.endsWith(".css") || p.endsWith(".json");
    }

    /** A response body stream, already decompressed when needed. */
    private static final class PreparedBody {
        final InputStream stream;
        final boolean decompressed;

        PreparedBody(InputStream stream, boolean decompressed) {
            this.stream = stream;
            this.decompressed = decompressed;
        }
    }

    private PreparedBody prepareBody(HttpURLConnection connection,
                                     int status, String method) throws IOException {
        if (method.equals("HEAD") || status == 204 || status == 304
                || (status >= 100 && status < 200)) {
            return new PreparedBody(null, false);
        }
        InputStream raw = status >= 400
                ? connection.getErrorStream() : connection.getInputStream();
        if (raw == null) {
            return new PreparedBody(null, false);
        }
        String encoding = connection.getContentEncoding();
        String lower = encoding == null ? "" : encoding.toLowerCase(Locale.ROOT);

        // Sniff the first two bytes: gzip bodies start with 1f 8b even
        // when the router forgets the Content-Encoding header.
        java.io.PushbackInputStream pushback = new java.io.PushbackInputStream(raw, 2);
        byte[] magic = new byte[2];
        int magicRead = 0;
        while (magicRead < 2) {
            int read = pushback.read(magic, magicRead, 2 - magicRead);
            if (read == -1) {
                break;
            }
            magicRead += read;
        }
        if (magicRead > 0) {
            pushback.unread(magic, 0, magicRead);
        }
        boolean gzipMagic = magicRead == 2
                && (magic[0] & 0xFF) == 0x1F && (magic[1] & 0xFF) == 0x8B;

        if (gzipMagic || lower.contains("gzip")) {
            return new PreparedBody(new java.util.zip.GZIPInputStream(pushback), true);
        }
        if (lower.contains("deflate")) {
            return new PreparedBody(new java.util.zip.InflaterInputStream(pushback), true);
        }
        return new PreparedBody(pushback, false);
    }

    /** Reads the whole body (bounded by the response size cap). */
    private static byte[] readAll(InputStream stream, int limit)
            throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[CHUNK_BYTES];
        int read;
        try (InputStream in = stream) {
            while ((read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
                if (buffer.size() > limit) {
                    throw new IOException("Router response too large");
                }
            }
        }
        return buffer.toByteArray();
    }

    private long streamBody(String id, InputStream stream)
            throws IOException, JSONException {
        if (stream == null) {
            return 0;
        }
        long total = 0;
        byte[] buffer = new byte[CHUNK_BYTES];
        try (InputStream in = stream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Router response larger than "
                            + MAX_RESPONSE_BYTES + " bytes, aborting");
                }
                JSONObject chunk = new JSONObject();
                chunk.put("type", "http_response_chunk");
                chunk.put("id", id);
                chunk.put("data_b64", Base64.getEncoder()
                        .encodeToString(java.util.Arrays.copyOf(buffer, read)));
                if (!sender.send(chunk.toString())) {
                    throw new IOException("Relay connection lost while sending response");
                }
            }
        }
        return total;
    }

    /** Sends a complete small response generated by the phone itself. */
    private void sendSynthetic(String id, int status, String reason, String text) {
        try {
            JSONObject headers = new JSONObject();
            headers.put("Content-Type", new JSONArray().put("text/plain; charset=utf-8"));
            JSONObject start = new JSONObject();
            start.put("type", "http_response_start");
            start.put("id", id);
            start.put("status", status);
            start.put("reason", reason);
            start.put("headers", headers);
            sender.send(start.toString());

            JSONObject chunk = new JSONObject();
            chunk.put("type", "http_response_chunk");
            chunk.put("id", id);
            chunk.put("data_b64", Base64.getEncoder()
                    .encodeToString((text + "\n").getBytes(StandardCharsets.UTF_8)));
            sender.send(chunk.toString());
            sendEnd(id);
        } catch (JSONException ignored) {
            // Building JSON from plain strings cannot fail in practice.
        }
    }

    private void sendEnd(String id) {
        try {
            JSONObject end = new JSONObject();
            end.put("type", "http_response_end");
            end.put("id", id);
            sender.send(end.toString());
        } catch (JSONException ignored) {
            // See sendSynthetic.
        }
    }

    /** The hello message sent to the relay right after connecting. */
    public static String helloMessage(String appVersion) {
        try {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("protocol", 1);
            hello.put("app", "RouterLink");
            hello.put("version", appVersion);
            return hello.toString();
        } catch (JSONException e) {
            return "{\"type\":\"hello\",\"protocol\":1}";
        }
    }
}
