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
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 1 reachability probe: one HTTP GET to {@code http://<gateway>/}
 * over the Wi-Fi network.
 *
 * <p>Safety rules enforced here, before any socket is opened:
 * <ul>
 *   <li>The host must be a private IPv4 address (see {@link PrivateIp}).
 *       Public IPs and hostnames are refused, including in redirects.</li>
 *   <li>Only web ports 80, 443, 8080 and 8443 are allowed.</li>
 *   <li>At most {@value #MAX_REDIRECTS} redirects are followed.</li>
 * </ul>
 *
 * <p>Call {@link #probe} from a background thread; it blocks on network I/O.
 */
public final class RouterProbe {

    public static final int MAX_REDIRECTS = 3;
    private static final int TIMEOUT_MS = 5000;
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Pattern TITLE_PATTERN = Pattern.compile(
            "<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** Outcome of a probe. Exactly one of the two shapes is used. */
    public static final class Result {
        /** True when an HTTP response was received (any status code). */
        public final boolean success;
        /** HTTP status code, or -1 when no response was received. */
        public final int statusCode;
        /** URL of the final response after redirects, or null on error. */
        public final String finalUrl;
        /** Text of the page {@code <title>}, or null when absent/on error. */
        public final String title;
        /** How many redirects were followed. */
        public final int redirectCount;
        /** Total time for the whole probe, in milliseconds. */
        public final long elapsedMs;
        /** Readable error message, or null on success. */
        public final String error;

        private Result(boolean success, int statusCode, String finalUrl, String title,
                       int redirectCount, long elapsedMs, String error) {
            this.success = success;
            this.statusCode = statusCode;
            this.finalUrl = finalUrl;
            this.title = title;
            this.redirectCount = redirectCount;
            this.elapsedMs = elapsedMs;
            this.error = error;
        }

        static Result ok(int statusCode, String finalUrl, String title,
                         int redirectCount, long elapsedMs) {
            return new Result(true, statusCode, finalUrl, title, redirectCount, elapsedMs, null);
        }

        static Result error(String error, int redirectCount, long elapsedMs) {
            return new Result(false, -1, null, null, redirectCount, elapsedMs, error);
        }
    }

    private RouterProbe() {
    }

    /**
     * Probes {@code http://<gatewayIp>/} through the given Wi-Fi network.
     *
     * @param wifiNetwork network from {@link NetworkHelper}; must not be
     *                    null, so the request can never leak onto mobile data
     * @param gatewayIp   private IPv4 address of the router
     */
    public static Result probe(Network wifiNetwork, String gatewayIp) {
        long startMs = System.currentTimeMillis();

        if (!PrivateIp.isPrivateIpv4(gatewayIp)) {
            return Result.error(
                    "Refused: \"" + gatewayIp + "\" is not a private IPv4 address "
                            + "(10.x, 172.16–31.x, 192.168.x).",
                    0, elapsed(startMs));
        }
        if (wifiNetwork == null) {
            return Result.error(
                    "No Wi-Fi network. Connect the phone to the router's Wi-Fi first.",
                    0, elapsed(startMs));
        }

        String urlText = "http://" + gatewayIp.trim() + "/";
        int redirects = 0;
        try {
            while (true) {
                URL url = new URL(urlText);
                String refusal = checkUrlAllowed(url);
                if (refusal != null) {
                    return Result.error(refusal, redirects, elapsed(startMs));
                }

                HttpURLConnection connection =
                        (HttpURLConnection) wifiNetwork.openConnection(url);
                try {
                    connection.setConnectTimeout(TIMEOUT_MS);
                    connection.setReadTimeout(TIMEOUT_MS);
                    connection.setInstanceFollowRedirects(false);
                    connection.setRequestMethod("GET");
                    connection.setRequestProperty("User-Agent", "RouterLink/0.1 (Phase 1 probe)");
                    connection.setRequestProperty("Accept", "text/html,*/*");

                    int status = connection.getResponseCode();

                    if (isRedirect(status)) {
                        String location = connection.getHeaderField("Location");
                        if (location == null || location.trim().isEmpty()) {
                            return Result.ok(status, urlText, null, redirects, elapsed(startMs));
                        }
                        if (redirects >= MAX_REDIRECTS) {
                            return Result.error(
                                    "Too many redirects (more than " + MAX_REDIRECTS
                                            + "). Last URL: " + urlText,
                                    redirects, elapsed(startMs));
                        }
                        // Resolve relative redirects against the current URL.
                        urlText = new URL(url, location.trim()).toString();
                        redirects++;
                        continue;
                    }

                    String body = readBody(connection, status);
                    String title = extractTitle(body);
                    return Result.ok(status, urlText, title, redirects, elapsed(startMs));
                } finally {
                    connection.disconnect();
                }
            }
        } catch (SocketTimeoutException e) {
            return Result.error(
                    "Timed out after " + (TIMEOUT_MS / 1000) + "s waiting for " + urlText
                            + ". Is this the router's IP, and is the phone on its Wi-Fi?",
                    redirects, elapsed(startMs));
        } catch (IOException e) {
            String detail = e.getMessage();
            return Result.error(
                    "Could not reach " + urlText
                            + (detail != null ? " (" + detail + ")" : "")
                            + ". Check the Wi-Fi connection and gateway IP.",
                    redirects, elapsed(startMs));
        }
    }

    /** Returns a refusal message when the URL is not allowed, else null. */
    private static String checkUrlAllowed(URL url) {
        String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return "Refused: only http/https URLs are allowed, not \"" + scheme + "\".";
        }
        String host = url.getHost();
        if (!PrivateIp.isPrivateIpv4(host)) {
            return "Refused: host \"" + host + "\" is not a private IPv4 address "
                    + "(10.x, 172.16–31.x, 192.168.x).";
        }
        int port = url.getPort() != -1 ? url.getPort() : url.getDefaultPort();
        if (port != 80 && port != 443 && port != 8080 && port != 8443) {
            return "Refused: port " + port + " is not a whitelisted web port "
                    + "(80, 443, 8080, 8443).";
        }
        return null;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303
                || status == 307 || status == 308;
    }

    /** Reads up to {@value #MAX_BODY_BYTES} bytes; enough for the title. */
    private static String readBody(HttpURLConnection connection, int status) {
        InputStream stream = null;
        try {
            stream = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            if (stream == null) {
                return "";
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while (buffer.size() < MAX_BODY_BYTES
                    && (read = stream.read(chunk)) != -1) {
                buffer.write(chunk, 0, Math.min(read, MAX_BODY_BYTES - buffer.size()));
            }
            return new String(buffer.toByteArray(), charsetOf(connection));
        } catch (IOException e) {
            // A body we cannot read should not hide the status code.
            return "";
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (IOException ignored) {
                    // Nothing useful to do while closing.
                }
            }
        }
    }

    private static Charset charsetOf(HttpURLConnection connection) {
        String contentType = connection.getContentType();
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String trimmed = part.trim();
                if (trimmed.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                    try {
                        return Charset.forName(trimmed.substring("charset=".length()).trim());
                    } catch (Exception ignored) {
                        break;
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    /** Extracts and cleans the {@code <title>} text, or returns null. */
    static String extractTitle(String html) {
        if (html == null || html.isEmpty()) {
            return null;
        }
        Matcher matcher = TITLE_PATTERN.matcher(html);
        if (!matcher.find()) {
            return null;
        }
        String title = matcher.group(1)
                .replaceAll("<[^>]+>", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return title.isEmpty() ? null : title;
    }

    private static long elapsed(long startMs) {
        return System.currentTimeMillis() - startMs;
    }
}
