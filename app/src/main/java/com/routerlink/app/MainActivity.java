package com.routerlink.app;

import android.os.Bundle;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen: Wi-Fi state and detected gateway, the Phase 1
 * {@link RouterProbe} test, and the Phase 2 relay connection that runs
 * the {@link ReverseProxy} while the app is open (a foreground service
 * arrives in Phase 4).
 */
public class MainActivity extends AppCompatActivity {

    private static final String STATE_RESULT = "result_text";
    private static final String DEFAULT_RELAY_URL =
            "https://routerlink-relay.hexvai56.workers.dev";

    private TextView wifiStatusText;
    private TextView gatewayText;
    private TextInputLayout gatewayInputLayout;
    private TextInputEditText gatewayInput;
    private MaterialButton testButton;
    private ProgressBar progressBar;
    private TextView resultText;
    private TextInputLayout relayInputLayout;
    private TextInputEditText relayInput;
    private MaterialButton connectButton;
    private TextView sessionCodeLabel;
    private TextView sessionCodeText;
    private TextView proxyStatusText;
    private TextView proxyLogText;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private NetworkHelper.WifiState wifiState;
    private WebSocketClient relayClient;
    private ReverseProxy reverseProxy;
    private volatile boolean relayConnecting;
    private volatile int relayGeneration;
    // Auto-reconnect state: while the user wants the relay connected,
    // a dropped WebSocket reconnects itself with the same session.
    private volatile boolean relayWanted;
    private String lastRelayWsUrl;
    private String lastSessionCode;
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applyWindowInsets();

        wifiStatusText = findViewById(R.id.wifiStatusText);
        gatewayText = findViewById(R.id.gatewayText);
        gatewayInputLayout = findViewById(R.id.gatewayInputLayout);
        gatewayInput = findViewById(R.id.gatewayInput);
        testButton = findViewById(R.id.testButton);
        progressBar = findViewById(R.id.progressBar);
        resultText = findViewById(R.id.resultText);
        relayInputLayout = findViewById(R.id.relayInputLayout);
        relayInput = findViewById(R.id.relayInput);
        connectButton = findViewById(R.id.connectButton);
        sessionCodeLabel = findViewById(R.id.sessionCodeLabel);
        sessionCodeText = findViewById(R.id.sessionCodeText);
        proxyStatusText = findViewById(R.id.proxyStatusText);
        proxyLogText = findViewById(R.id.proxyLogText);

        if (savedInstanceState != null) {
            String savedResult = savedInstanceState.getString(STATE_RESULT);
            if (savedResult != null) {
                resultText.setText(savedResult);
            }
        }

        String savedRelayUrl = getSharedPreferences("routerlink", MODE_PRIVATE)
                .getString("relay_url", DEFAULT_RELAY_URL);
        relayInput.setText(savedRelayUrl);

        testButton.setOnClickListener(v -> runProbe());
        connectButton.setOnClickListener(v -> toggleRelay());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshWifiState();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_RESULT, resultText.getText().toString());
    }

    @Override
    protected void onDestroy() {
        disconnectRelay();
        executor.shutdownNow();
        super.onDestroy();
    }

    /** Target SDK 35 draws edge-to-edge; keep content clear of the bars. */
    private void applyWindowInsets() {
        View root = findViewById(R.id.rootScroll);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars =
                        insets.getInsets(android.view.WindowInsets.Type.systemBars());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
    }

    private void refreshWifiState() {
        wifiState = NetworkHelper.getWifiState(this);
        if (!wifiState.isConnected()) {
            wifiStatusText.setText("Not connected to Wi-Fi");
            gatewayText.setText("—");
            return;
        }
        StringBuilder status = new StringBuilder("Connected");
        if (wifiState.phoneIp != null) {
            status.append("  •  phone IP ").append(wifiState.phoneIp);
        }
        status.append(wifiState.internetValidated
                ? "  •  internet OK"
                : "  •  no internet on this Wi-Fi (that is fine)");
        wifiStatusText.setText(status.toString());
        gatewayText.setText(wifiState.gatewayIp != null ? wifiState.gatewayIp : "Not detected");
    }

    private void runProbe() {
        // Re-detect right before probing so the Network object is fresh.
        refreshWifiState();

        String override = gatewayInput.getText() != null
                ? gatewayInput.getText().toString().trim() : "";
        String target;
        if (!override.isEmpty()) {
            if (!PrivateIp.isPrivateIpv4(override)) {
                gatewayInputLayout.setError(
                        "Enter a private IPv4 address (10.x, 172.16–31.x, 192.168.x).");
                return;
            }
            target = override;
        } else {
            target = wifiState.gatewayIp;
            if (target == null) {
                resultText.setText(wifiState.isConnected()
                        ? "No gateway was detected on this Wi-Fi. "
                                + "Type the router IP above and try again."
                        : "Not connected to Wi-Fi. Connect to the router's Wi-Fi, "
                                + "then tap Test router again.");
                return;
            }
            if (!PrivateIp.isPrivateIpv4(target)) {
                resultText.setText("Detected gateway " + target
                        + " is not a private IPv4 address, so it was refused. "
                        + "Type the router IP above if it is different.");
                return;
            }
        }
        gatewayInputLayout.setError(null);

        setBusy(true);
        resultText.setText("Testing http://" + target + "/ over Wi-Fi…");
        final int generation = ++relayGeneration;
        final android.net.Network network = wifiState.network;
        executor.execute(() -> {
            RouterProbe.Result result = RouterProbe.probe(network, target);
            runOnUiThread(() -> {
                setBusy(false);
                resultText.setText(formatResult(target, result));
            });
        });
    }

    private void setBusy(boolean busy) {
        testButton.setEnabled(!busy);
        progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private String formatResult(String target, RouterProbe.Result result) {
        StringBuilder text = new StringBuilder();
        if (result.success) {
            text.append("Router reachable ✓\n\n");
            text.append("HTTP status: ").append(result.statusCode).append('\n');
            text.append("Title: ")
                    .append(result.title != null ? result.title : "(no title)")
                    .append('\n');
            text.append("Final URL: ").append(result.finalUrl).append('\n');
            if (result.redirectCount > 0) {
                text.append("Redirects followed: ").append(result.redirectCount).append('\n');
            }
            text.append("Response time: ").append(result.elapsedMs).append(" ms");
        } else {
            text.append("Could not reach the router at ").append(target).append(".\n\n");
            text.append(result.error).append('\n');
            text.append("Time: ").append(result.elapsedMs).append(" ms");
        }
        return text.toString();
    }

    // ---- Relay connection + reverse proxy (Phase 2/3) ----

    private void toggleRelay() {
        if (relayConnecting || (relayClient != null && relayClient.isOpen())) {
            disconnectRelay();
            setProxyStatus("Disconnected");
            return;
        }
        connectRelay();
    }

    private void connectRelay() {
        refreshWifiState();

        String relayUrl = relayInput.getText() != null
                ? relayInput.getText().toString().trim() : "";
        boolean cloudRelay = relayUrl.startsWith("https://") || relayUrl.startsWith("http://");
        boolean directWs = relayUrl.startsWith("ws://") || relayUrl.startsWith("wss://");
        if (!cloudRelay && !directWs) {
            relayInputLayout.setError(
                    "Enter the relay server URL (https://...workers.dev)");
            return;
        }
        relayInputLayout.setError(null);
        getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                .putString("relay_url", relayUrl).apply();

        if (!wifiState.isConnected()) {
            setProxyStatus("Not connected to Wi-Fi. Connect to the router's Wi-Fi first.");
            return;
        }
        // Auto-detect: the Wi-Fi default gateway IS the router IP.
        // The override field is only for unusual setups.
        String override = gatewayInput.getText() != null
                ? gatewayInput.getText().toString().trim() : "";
        String target = !override.isEmpty() ? override : wifiState.gatewayIp;
        if (override.isEmpty() && target != null) {
            appendProxyLog("Router IP auto-detected: " + target);
        }
        if (target == null || !PrivateIp.isPrivateIpv4(target)) {
            setProxyStatus("No valid private gateway IP. Run Test router first, "
                    + "or type the router IP above.");
            return;
        }

        final int generation = ++relayGeneration;
        final android.net.Network network = wifiState.network;
        relayConnecting = true;
        connectButton.setText(R.string.disconnect_relay);
        hideSessionCode();

        if (directWs) {
            // Mock relay / direct WebSocket (Phase 2 test path).
            startRelayConnection(relayUrl, target, network, generation, null, null);
            return;
        }

        // Phase 3: Cloudflare relay session. Reuse the saved session
        // while it is still valid, so reconnecting the phone does not
        // change the code and the office browser does not have to
        // re-enter the PIN after a reload/reconnect.
        String base = relayUrl.endsWith("/")
                ? relayUrl.substring(0, relayUrl.length() - 1) : relayUrl;
        android.content.SharedPreferences prefs =
                getSharedPreferences("routerlink", MODE_PRIVATE);
        String savedCode = prefs.getString("session_code", null);
        String savedToken = prefs.getString("session_token", null);
        long savedExpires = prefs.getLong("session_expires", 0);
        if (base.equals(prefs.getString("session_base", null))
                && savedCode != null && savedToken != null
                && savedExpires > System.currentTimeMillis() + 60_000) {
            showSessionCode(savedCode);
            setProxyStatus("Reconnecting with code " + savedCode + " …");
            startRelayConnection(phoneWsUrl(base, savedCode, savedToken),
                    target, network, generation, savedCode,
                    () -> {
                        // Saved session is gone on the server; make a new one.
                        clearSavedSession();
                        createSessionAndConnect(base, target, network, generation);
                    });
            return;
        }
        createSessionAndConnect(base, target, network, generation);
    }

    private String phoneWsUrl(String base, String code, String token) {
        String wsBase = base.startsWith("https://")
                ? "wss://" + base.substring("https://".length())
                : "ws://" + base.substring("http://".length());
        try {
            return wsBase + "/phone?code=" + code + "&token="
                    + java.net.URLEncoder.encode(token, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return wsBase + "/phone?code=" + code + "&token=" + token;
        }
    }

    private void clearSavedSession() {
        getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                .remove("session_base").remove("session_code")
                .remove("session_token").remove("session_expires")
                .apply();
    }

    private void createSessionAndConnect(String base, String target,
                                         android.net.Network network,
                                         int generation) {
        // Session creation uses the default network (mobile data when
        // the router Wi-Fi has no internet), never the Wi-Fi network.
        setProxyStatus("Asking relay for a session code …");
        new Thread(() -> {
            try {
                org.json.JSONObject session = createRelaySession(base);
                String code = session.getString("code");
                String token = session.getString("token");
                long expiresAt = session.optLong("expiresAt",
                        System.currentTimeMillis() + 30 * 60 * 1000L);
                getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                        .putString("session_base", base)
                        .putString("session_code", code)
                        .putString("session_token", token)
                        .putLong("session_expires", expiresAt)
                        .apply();
                runOnUiThread(() -> {
                    if (generation != relayGeneration) {
                        return;
                    }
                    showSessionCode(code);
                    startRelayConnection(phoneWsUrl(base, code, token),
                            target, network, generation, code, null);
                });
            } catch (Exception e) {
                if (generation != relayGeneration) {
                    return;
                }
                runOnUiThread(() -> {
                    relayConnecting = false;
                    connectButton.setText(R.string.connect_relay);
                    setProxyStatus("Could not get a session code: " + e.getMessage());
                });
                appendProxyLog("Session create failed: " + e.getMessage());
            }
        }, "routerlink-session-create").start();
    }

    /** POST {base}/api/sessions on the default network. Blocking. */
    private org.json.JSONObject createRelaySession(String base) throws Exception {
        java.net.HttpURLConnection connection =
                (java.net.HttpURLConnection) new java.net.URL(base + "/api/sessions")
                        .openConnection();
        try {
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(15_000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream os = connection.getOutputStream()) {
                os.write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            java.io.InputStream stream = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            String body = "";
            if (stream != null) {
                java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int read;
                while ((read = stream.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                }
                body = buffer.toString("UTF-8");
            }
            if (status != 200) {
                throw new java.io.IOException("relay answered HTTP " + status
                        + (body.isEmpty() ? "" : ": " + body));
            }
            return new org.json.JSONObject(body);
        } finally {
            connection.disconnect();
        }
    }

    private void startRelayConnection(String wsUrl, String target,
                                      android.net.Network network,
                                      int generation, String sessionCode,
                                      Runnable onConnectFailure) {
        relayWanted = true;
        lastRelayWsUrl = wsUrl;
        lastSessionCode = sessionCode;
        reverseProxy = new ReverseProxy(target,
                android.webkit.WebSettings.getDefaultUserAgent(this),
                json -> relayClient != null && relayClient.sendText(json),
                url -> (java.net.HttpURLConnection) network.openConnection(url),
                this::appendProxyLog);

        try {
            relayClient = new WebSocketClient(wsUrl, new WebSocketClient.Listener() {
                @Override
                public void onOpen() {
                    if (generation != relayGeneration) {
                        return;
                    }
                    relayClient.sendText(ReverseProxy.helloMessage("0.3.5"));
                    runOnUiThread(() -> {
                        relayConnecting = false;
                        connectButton.setText(R.string.disconnect_relay);
                        setProxyStatus(sessionCode != null
                                ? "Connected. Read code " + sessionCode
                                        + " to support. Session lasts 30 minutes; "
                                        + "keep the app open."
                                : "Connected to relay. Proxying to router "
                                        + target + " over Wi-Fi. Keep the app open.");
                    });
                    appendProxyLog("Connected to relay"
                            + (sessionCode != null ? ", code " + sessionCode : ""));
                }

                @Override
                public void onMessage(String text) {
                    if (reverseProxy != null) {
                        reverseProxy.handleMessage(text);
                    }
                }

                @Override
                public void onClosed(String reason) {
                    if (generation != relayGeneration) {
                        return;
                    }
                    appendProxyLog(reason);
                    if (relayWanted) {
                        // Dropped (mobile-data switch, NAT timeout, ...):
                        // reconnect with the same session/code so the
                        // browser never has to re-enter the PIN.
                        runOnUiThread(() -> setProxyStatus(
                                "Connection lost. Reconnecting automatically …"));
                        mainHandler.postDelayed(
                                () -> reconnectRelay(generation), 3_000);
                        return;
                    }
                    runOnUiThread(() -> {
                        relayConnecting = false;
                        connectButton.setText(R.string.connect_relay);
                        setProxyStatus(reason);
                    });
                }
            });
        } catch (IllegalArgumentException e) {
            relayConnecting = false;
            connectButton.setText(R.string.connect_relay);
            relayInputLayout.setError(e.getMessage());
            return;
        }

        setProxyStatus("Connecting to relay …");
        final WebSocketClient client = relayClient;
        new Thread(() -> {
            try {
                client.connect();
                if (generation != relayGeneration) {
                    client.close();
                }
            } catch (Exception e) {
                if (generation != relayGeneration) {
                    return;
                }
                appendProxyLog("Connect failed: " + e.getMessage());
                if (onConnectFailure != null) {
                    runOnUiThread(onConnectFailure);
                    return;
                }
                runOnUiThread(() -> {
                    relayConnecting = false;
                    connectButton.setText(R.string.connect_relay);
                    setProxyStatus("Could not connect to relay: " + e.getMessage());
                });
            }
        }, "routerlink-relay-connect").start();
    }

    private void showSessionCode(String code) {
        sessionCodeLabel.setVisibility(View.VISIBLE);
        sessionCodeText.setVisibility(View.VISIBLE);
        sessionCodeText.setText(code);
    }

    private void hideSessionCode() {
        if (sessionCodeLabel != null) {
            sessionCodeLabel.setVisibility(View.GONE);
            sessionCodeText.setVisibility(View.GONE);
            sessionCodeText.setText("");
        }
    }

    private void reconnectRelay(int generation) {
        if (!relayWanted || generation != relayGeneration
                || lastRelayWsUrl == null) {
            return;
        }
        refreshWifiState();
        if (!wifiState.isConnected() || wifiState.gatewayIp == null
                || !PrivateIp.isPrivateIpv4(wifiState.gatewayIp)) {
            setProxyStatus("Waiting for router Wi-Fi to reconnect …");
            mainHandler.postDelayed(() -> reconnectRelay(generation), 5_000);
            return;
        }
        appendProxyLog("Auto-reconnecting to relay …");
        startRelayConnection(lastRelayWsUrl, wifiState.gatewayIp,
                wifiState.network, generation, lastSessionCode, null);
    }

    private void disconnectRelay() {
        relayWanted = false;
        relayGeneration++;
        relayConnecting = false;
        if (relayClient != null) {
            relayClient.close();
            relayClient = null;
        }
        if (reverseProxy != null) {
            reverseProxy.shutdown();
            reverseProxy = null;
        }
        if (connectButton != null) {
            connectButton.setText(R.string.connect_relay);
        }
        hideSessionCode();
    }

    private void setProxyStatus(String status) {
        proxyStatusText.setText(status);
    }

    /** Keeps the last few proxy log lines on screen. Any thread. */
    private void appendProxyLog(String line) {
        runOnUiThread(() -> {
            String time = new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.ROOT).format(new java.util.Date());
            String current = proxyLogText.getText().toString();
            String updated = current.isEmpty()
                    ? time + "  " + line
                    : current + "\n" + time + "  " + line;
            String[] lines = updated.split("\n");
            if (lines.length > 8) {
                StringBuilder trimmed = new StringBuilder();
                for (int i = lines.length - 8; i < lines.length; i++) {
                    if (trimmed.length() > 0) {
                        trimmed.append('\n');
                    }
                    trimmed.append(lines[i]);
                }
                updated = trimmed.toString();
            }
            proxyLogText.setText(updated);
        });
    }
}
