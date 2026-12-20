package com.routerlink.app;

import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * Sends one HTTP GET to the router's web panel through the given WiFi {@link Network}.
 *
 * <p>Safety rules enforced on the first request and on every redirect hop:
 * <ul>
 *   <li>host must be a private IPv4 literal (10.x, 172.16-31.x, 192.168.x)</li>
 *   <li>scheme must be http or https</li>
 *   <li>port must be one of 80, 443, 8080, 8443</li>
 * </ul>
 */
public final class RouterProbe {

    private static final int TIMEOUT_MS = 5000;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final int MAX_TITLE_CHARS = 120;
    private static final Pattern TITLE_PATTERN =
            Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CHARSET_PATTERN =
            Pattern.compile("charset=([\\w\\-]+)", Pattern.CASE_INSENSITIVE);

    /** Outcome of a probe. {@code reachable} is true for any HTTP response, including 401. */
    public static final class Result {
        public final boolean reachable;
        public final int status;
        public final String finalUrl;
        public final String title;
        public final long timeMs;
        public final String note;
        public final String error;

        private Result(boolean reachable, int status, String finalUrl, String title,
                       long timeMs, String note, String error) {
            this.reachable = reachable;
            this.status = status;
            this.finalUrl = finalUrl;
            this.title = title;
            this.timeMs = timeMs;
            this.note = note;
            this.error = error;
        }

        static Result success(int status, String finalUrl, String title, long timeMs, String note) {
            return new Result(true, status, finalUrl, title, timeMs, note, null);
        }

        static Result failure(String error, long timeMs) {
            return new Result(false, 0, null, null, timeMs, null, error);
        }
    }

    public interface Callback {
        /** Called on a background thread. */
        void onResult(Result result);
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public void probe(final Network network, final String host, final Callback callback) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                callback.onResult(probeBlocking(network, host));
            }
        });
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    /** Blocking version, must not be called on the main thread. */
    public static Result probeBlocking(Network network, String host) {
        long start = System.nanoTime();
        if (!IpUtils.isPrivateIpv4(host)) {
            return Result.failure("Refused: " + host + " is not a private IPv4 address.", 0);
        }

        String current = "http://" + host + "/";
        int lastStatus = 0;
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                URL url = new URL(current);
                String problem = checkUrl(url);
                if (problem != null) {
                    return Result.failure(problem, elapsedMs(start));
                }

                HttpURLConnection conn = (HttpURLConnection) network.openConnection(url);
                try {
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(TIMEOUT_MS);
                    conn.setReadTimeout(TIMEOUT_MS);
                    conn.setRequestMethod("GET");
                    conn.setRequestProperty("User-Agent", "RouterLink/0.1");
                    conn.setRequestProperty("Accept", "text/html,*/*;q=0.8");

                    int code = conn.getResponseCode();
                    lastStatus = code;

                    if (code >= 300 && code < 400) {
                        String location = conn.getHeaderField("Location");
                        if (location == null || location.isEmpty()) {
                            return Result.success(code, current, null, elapsedMs(start),
                                    "Redirect without a Location header.");
                        }
                        if (hop == MAX_REDIRECTS) {
                            return Result.success(code, current, null, elapsedMs(start),
                                    "Stopped after " + MAX_REDIRECTS + " redirects.");
                        }
                        current = new URL(url, location).toString();
                        continue;
                    }

                    String title = extractTitle(readBody(conn));
                    String note = null;
                    if (code == 401) {
                        note = "Router asks for a login (HTTP authentication). This is expected.";
                    }
                    return Result.success(code, current, title, elapsedMs(start), note);
                } finally {
                    conn.disconnect();
                }
            }
            // Unreachable: the loop always returns, but keeps the compiler satisfied.
            return Result.failure("Too many redirects.", elapsedMs(start));
        } catch (SSLException e) {
            if (lastStatus != 0) {
                return Result.success(lastStatus, current, null, elapsedMs(start),
                        "Router redirects to HTTPS, but its certificate is not trusted by "
                                + "Android. Self-signed certificates are handled in Phase 5.");
            }
            return Result.failure("TLS error: " + e.getMessage(), elapsedMs(start));
        } catch (SocketTimeoutException e) {
            return Result.failure("Timed out after " + (TIMEOUT_MS / 1000) + " s. "
                    + "The router did not answer at " + host + ".", elapsedMs(start));
        } catch (IOException e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return Result.failure("Connection failed: " + msg, elapsedMs(start));
        }
    }

    /** Returns a refusal message, or null when the URL is allowed. */
    static String checkUrl(URL url) {
        String protocol = url.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            return "Refused: scheme " + protocol + " is not allowed.";
        }
        if (!IpUtils.isPrivateIpv4(url.getHost())) {
            return "Refused: " + url.getHost() + " is not a private IPv4 address.";
        }
        int port = url.getPort() != -1 ? url.getPort() : url.getDefaultPort();
        if (port != 80 && port != 443 && port != 8080 && port != 8443) {
            return "Refused: port " + port + " is not allowed.";
        }
        return null;
    }

    private static String readBody(HttpURLConnection conn) throws IOException {
        InputStream in = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while (out.size() < MAX_BODY_BYTES && (n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), charsetOf(conn.getContentType()));
    }

    private static Charset charsetOf(String contentType) {
        if (contentType != null) {
            Matcher m = CHARSET_PATTERN.matcher(contentType);
            if (m.find()) {
                try {
                    return Charset.forName(m.group(1));
                } catch (IllegalArgumentException ignored) {
                    // Unknown charset name: fall through to UTF-8.
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    static String extractTitle(String html) {
        if (html == null) {
            return null;
        }
        Matcher m = TITLE_PATTERN.matcher(html);
        if (!m.find()) {
            return null;
        }
        String title = m.group(1)
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replaceAll("\\s+", " ")
                .trim();
        if (title.isEmpty()) {
            return null;
        }
        if (title.length() > MAX_TITLE_CHARS) {
            title = title.substring(0, MAX_TITLE_CHARS) + "…";
        }
        return title;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
