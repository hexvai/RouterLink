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
            "https://relay.hexbhai.cyou";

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
    private TextView greetingText;
    private TextView onlinePill;
    private TextView downloadText;
    private TextView uploadText;
    private TextView signalQualityText;
    private TextView signalDetailText;
    private TextView sessionLinkText;
    private View[] signalBars;
    private View homePage;
    private View settingsPage;
    private volatile boolean speedTesting;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private NetworkHelper.WifiState wifiState;
    private WebSocketClient relayClient;
    private ReverseProxy reverseProxy;
    private TcpTunnel tcpTunnel;
    private volatile long sessionExpiresAt;
    private String baseStatus = "";
    private android.app.AlertDialog consentDialog;
    private volatile boolean relayConnecting;
    private volatile int relayGeneration;
    // Auto-reconnect state: while the user wants the relay connected,
    // a dropped WebSocket reconnects itself with the same session.
    private volatile boolean relayWanted;
    private int reconnectAttempt;
    private Runnable reconnectRunnable;
    private String lastRelayWsUrl;
    private String lastSessionCode;
    private String lastGatewayIp;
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
        greetingText = findViewById(R.id.greetingText);
        onlinePill = findViewById(R.id.onlinePill);
        downloadText = findViewById(R.id.downloadText);
        uploadText = findViewById(R.id.uploadText);
        signalQualityText = findViewById(R.id.signalQualityText);
        signalDetailText = findViewById(R.id.signalDetailText);
        sessionLinkText = findViewById(R.id.sessionLinkText);
        signalBars = new View[]{findViewById(R.id.signalBar1),
                findViewById(R.id.signalBar2), findViewById(R.id.signalBar3),
                findViewById(R.id.signalBar4)};
        homePage = findViewById(R.id.homePage);
        settingsPage = findViewById(R.id.settingsPage);
        int hour = java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY);
        greetingText.setText(hour < 12 ? "Good morning"
                : hour < 18 ? "Good afternoon" : "Good evening");
        findViewById(R.id.navHome).setOnClickListener(v -> showPage(true));
        findViewById(R.id.navSettings).setOnClickListener(v -> showPage(false));
        findViewById(R.id.bellButton).setOnClickListener(v -> refreshWifiState());
        findViewById(R.id.speedTestCard).setOnClickListener(v -> { showPage(false); openTool(3); runLiveSpeed(); });
        findViewById(R.id.rangeTestCard).setOnClickListener(v -> {
            showPage(false);
            openTool(4);
        });

        if (savedInstanceState != null) {
            String savedResult = savedInstanceState.getString(STATE_RESULT);
            if (savedResult != null) {
                resultText.setText(savedResult);
            }
        }

        String savedRelayUrl = getSharedPreferences("routerlink", MODE_PRIVATE)
                .getString("relay_url", DEFAULT_RELAY_URL);
        // Migrate off the old workers.dev relay (route disabled,
        // media blocked) to the custom domain automatically.
        if (savedRelayUrl != null && savedRelayUrl.contains("workers.dev")) {
            savedRelayUrl = DEFAULT_RELAY_URL;
            getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                    .putString("relay_url", savedRelayUrl)
                    .remove("session_base").remove("session_code")
                    .remove("session_token").remove("session_expires")
                    .apply();
        }
        relayInput.setText(savedRelayUrl);

        setupTools();
        setupToolUpgrades();
        animateHomeCards();
        pressAnimation(connectButton);
        pressAnimation(findViewById(R.id.speedTestCard));
        pressAnimation(findViewById(R.id.rangeTestCard));
        pulseOnlinePill();
        testButton.setOnClickListener(v -> runProbe());
        connectButton.setOnClickListener(v -> toggleRelay());
        findViewById(R.id.speedMeterToggle)
                .setOnClickListener(v -> toggleSpeedMeter());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshWifiState();
        speedPrevBytes = null;
        speedHandler.removeCallbacks(speedTick);
        speedHandler.post(speedTick);
        updateSpeedMeterToggle();
    }

    @Override
    protected void onPause() {
        speedHandler.removeCallbacks(speedTick);
        super.onPause();
    }

    private void updateLiveSpeedMeter() {
        long[] now = SpeedMeterService.totalBytes();
        long nowMs = System.currentTimeMillis();
        long[] rates = SpeedMeterService.currentRates(
                speedPrevBytes, now, nowMs - speedPrevMs);
        speedPrevBytes = now;
        speedPrevMs = nowMs;
        if (rates == null) {
            return;
        }
        ((TextView) findViewById(R.id.liveDownText))
                .setText(SpeedMeterService.formatRate(rates[0]));
        ((TextView) findViewById(R.id.liveUpText))
                .setText(SpeedMeterService.formatRate(rates[1]));
    }

    private void updateSpeedMeterToggle() {
        ((MaterialButton) findViewById(R.id.speedMeterToggle)).setText(
                SpeedMeterService.isRunning(this)
                        ? "Notification: On" : "Notification: Off");
    }

    private void toggleSpeedMeter() {
        if (SpeedMeterService.isRunning(this)) {
            startService(new android.content.Intent(
                    this, SpeedMeterService.class)
                    .setAction(SpeedMeterService.ACTION_STOP));
        } else {
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.POST_NOTIFICATIONS}, 7);
            }
            startForegroundService(new android.content.Intent(
                    this, SpeedMeterService.class));
        }
        speedHandler.postDelayed(this::updateSpeedMeterToggle, 300);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_RESULT, resultText.getText().toString());
    }

    @Override
    public void onBackPressed() {
        if (openToolIndex >= 0
                && settingsPage.getVisibility() == View.VISIBLE) {
            closeTool();
            return;
        }
        if (relayWanted) {
            // Leaving to send the PIN/link must not end the session:
            // go to background, foreground service keeps it alive.
            moveTaskToBack(true);
            android.widget.Toast.makeText(this,
                    "Session cholche — notification theke Stop dite parben",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        // Do not kill a live session just because the activity went
        // away (back, recents, system reclaim of the UI). The
        // foreground service + auto-reconnect keep it running;
        // Disconnect button / notification Stop ends it.
        if (!relayWanted) {
            disconnectRelay();
            executor.shutdownNow();
        }
        super.onDestroy();
    }

    private void showPage(boolean home) {
        if (home) wifiMonitorRunning = false;
        View target = home ? homePage : settingsPage;
        target.setAlpha(0f);
        target.setTranslationX(home ? -dp(24) : dp(24));
        target.animate().alpha(1f).translationX(0f).setDuration(320)
                .setInterpolator(
                        new android.view.animation.DecelerateInterpolator())
                .start();
        if (home) {
            animateHomeCards();
        } else if (openToolIndex < 0) {
            animateToolList();
        }
        homePage.setVisibility(home ? View.VISIBLE : View.GONE);
        settingsPage.setVisibility(home ? View.GONE : View.VISIBLE);
        int active = 0xFFB7A8FF;
        int idle = 0xFF929AAA;
        ((android.widget.ImageView) findViewById(R.id.navHomeIcon))
                .setColorFilter(home ? active : idle);
        ((android.widget.ImageView) findViewById(R.id.navSettingsIcon))
                .setColorFilter(home ? idle : active);
        ((TextView) findViewById(R.id.navHomeLabel))
                .setTextColor(home ? active : idle);
        ((TextView) findViewById(R.id.navSettingsLabel))
                .setTextColor(home ? idle : active);
    }

    private void setSignalBars(int level) {
        for (int i = 0; i < signalBars.length; i++) {
            signalBars[i].setBackgroundResource(
                    i < level ? R.drawable.bar_on : R.drawable.bar_off);
        }
    }

    private void updateSignal() {
        int rssi = wifiState.rssiDbm;
        if (rssi == 0) {
            signalQualityText.setText("—");
            signalDetailText.setText(wifiState.linkSpeedMbps > 0
                    ? "Link speed " + wifiState.linkSpeedMbps + " Mbps"
                    : "Signal unknown");
            setSignalBars(0);
            return;
        }
        String quality;
        int level;
        int color;
        if (rssi >= -55) { quality = "Excellent"; level = 4; color = 0xFF32D583; }
        else if (rssi >= -65) { quality = "Good"; level = 3; color = 0xFF32D583; }
        else if (rssi >= -75) { quality = "Fair"; level = 2; color = 0xFFF5B942; }
        else { quality = "Weak"; level = 1; color = 0xFFF97066; }
        signalQualityText.setText(quality);
        signalQualityText.setTextColor(color);
        String band = wifiState.frequencyMhz >= 4900 ? "5 GHz"
                : wifiState.frequencyMhz > 0 ? "2.4 GHz" : "";
        double metres = Math.pow(10, (-40.0 - rssi) / 25.0);
        metres = Math.max(1, Math.min(60, metres));
        signalDetailText.setText(rssi + " dBm"
                + (band.isEmpty() ? "" : " · " + band)
                + " · about " + Math.round(metres) + " m away");
        setSignalBars(level);
    }

    /** Real download/upload measurement against Cloudflare's speed endpoint. */
    private void runSpeedTest() {
        if (speedTesting) return;
        speedTesting = true;
        downloadText.setText("… Mbps");
        uploadText.setText("… Mbps");
        new Thread(() -> {
            try {
                double down = measureDownload();
                runOnUiThread(() -> downloadText.setText(
                        Math.round(down) + " Mbps"));
                double up = measureUpload();
                runOnUiThread(() -> uploadText.setText(
                        Math.round(up) + " Mbps"));
            } catch (Exception e) {
                runOnUiThread(() -> {
                    downloadText.setText("— Mbps");
                    uploadText.setText("— Mbps");
                    setProxyStatus("Speed test failed: " + e.getMessage());
                });
            } finally {
                speedTesting = false;
            }
        }, "routerlink-speedtest").start();
    }

    private double measureDownload() throws Exception {
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                new java.net.URL("https://speed.cloudflare.com/__down?bytes=10000000")
                        .openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        long start = System.nanoTime();
        long total = 0;
        byte[] buffer = new byte[65536];
        try (java.io.InputStream in = conn.getInputStream()) {
            int read;
            while ((read = in.read(buffer)) != -1) total += read;
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        return total * 8.0 / seconds / 1e6;
    }

    private double measureUpload() throws Exception {
        byte[] payload = new byte[2_000_000];
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                new java.net.URL("https://speed.cloudflare.com/__up")
                        .openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setFixedLengthStreamingMode(payload.length);
        long start = System.nanoTime();
        try (java.io.OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        conn.getResponseCode();
        double seconds = (System.nanoTime() - start) / 1e9;
        return payload.length * 8.0 / seconds / 1e6;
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
            onlinePill.setText("● Offline");
            onlinePill.setTextColor(0xFFF97066);
            onlinePill.setBackgroundResource(R.drawable.pill_offline);
            signalQualityText.setText("No signal");
            signalQualityText.setTextColor(0xFFF97066);
            signalDetailText.setText("Connect to router Wi-Fi");
            setSignalBars(0);
            return;
        }
        onlinePill.setText("● Online");
        onlinePill.setTextColor(0xFF32D583);
        onlinePill.setBackgroundResource(R.drawable.pill_online);
        updateSignal();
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
        if (relayWanted || relayConnecting
                || (relayClient != null && relayClient.isOpen())) {
            // Manual disconnect: next Connect gets a fresh code.
            clearSavedSession();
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
            sessionExpiresAt = savedExpires;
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
                if (generation != relayGeneration) {
                    return; // user disconnected while creating
                }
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
                    sessionExpiresAt = expiresAt;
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
        java.net.URL url = new java.net.URL(base + "/api/sessions");
        android.net.Network cellular =
                NetworkHelper.getCellularNetwork(this);
        java.net.HttpURLConnection connection =
                (java.net.HttpURLConnection) (cellular != null
                        ? cellular.openConnection(url)
                        : url.openConnection());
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
        relayConnecting = true;
        if (relayClient != null) {
            try { relayClient.close(); } catch (Exception ignored) {}
            relayClient = null;
        }
        lastRelayWsUrl = wsUrl;
        lastSessionCode = sessionCode;
        lastGatewayIp = target;
        if (tcpTunnel != null) {
            tcpTunnel.shutdown();
        }
        tcpTunnel = new TcpTunnel(target,
                frame -> relayClient != null && relayClient.sendBinary(frame),
                () -> network.getSocketFactory().createSocket(),
                this::appendProxyLog);
        reverseProxy = new ReverseProxy(target,
                android.webkit.WebSettings.getDefaultUserAgent(this),
                json -> relayClient != null && relayClient.sendText(json),
                url -> (java.net.HttpURLConnection) network.openConnection(url),
                this::appendProxyLog);

        final WebSocketClient[] self = new WebSocketClient[1];
        // Relay must ride mobile data, never the (possibly
        // internet-less) router Wi-Fi. Re-evaluated on every
        // (re)connect so a data switch is picked up.
        final android.net.Network cellular =
                NetworkHelper.getCellularNetwork(this);
        if (cellular != null) {
            appendProxyLog("Relay bound to mobile data network");
        } else {
            appendProxyLog("No mobile data network; relay uses default");
        }
        WebSocketClient.SocketFactory relaySockets = cellular == null
                ? null
                : (host, port, timeoutMs) -> {
                    java.net.InetAddress[] addresses =
                            cellular.getAllByName(host);
                    java.io.IOException last = null;
                    for (java.net.InetAddress address : addresses) {
                        java.net.Socket socket = cellular.getSocketFactory()
                                .createSocket();
                        try {
                            socket.connect(new java.net.InetSocketAddress(
                                    address, port), timeoutMs);
                            return socket;
                        } catch (java.io.IOException e) {
                            last = e;
                            try { socket.close(); } catch (java.io.IOException ignored) {}
                        }
                    }
                    throw last != null ? last
                            : new java.io.IOException("Cannot resolve " + host
                                    + " on mobile data");
                };
        try {
            relayClient = new WebSocketClient(wsUrl,
                    new WebSocketClient.Listener() {
                @Override
                public void onOpen() {
                    if (generation != relayGeneration
                            || relayClient != self[0]) {
                        return;
                    }
                    reconnectAttempt = 0;
                    relayClient.sendText(ReverseProxy.helloMessage("0.6.0"));
                    runOnUiThread(() -> {
                        relayConnecting = false;
                        connectButton.setText(R.string.disconnect_relay);
                        startTunnelService();
                        startCountdown();
                        setProxyStatus(sessionCode != null
                                ? "Connected. Read code " + sessionCode
                                        + " to support. Session lasts 30 minutes; "
                                        + "app theke ber holeo session cholbe."
                                : "Connected to relay. Proxying to router "
                                        + target + " over Wi-Fi. Keep the app open.");
                    });
                    appendProxyLog("Connected to relay"
                            + (sessionCode != null ? ", code " + sessionCode : ""));
                }

                @Override
                public void onMessage(String text) {
                    if (text.contains("\"helper_joined\"")) {
                        runOnUiThread(() -> showConsentDialog(generation));
                        return;
                    }
                    if (text.contains("\"helper_left\"")) {
                        if (tcpTunnel != null) {
                            tcpTunnel.setConsent(false);
                        }
                        appendProxyLog("Technician disconnected");
                        runOnUiThread(() -> {
                            if (consentDialog != null) {
                                consentDialog.dismiss();
                            }
                            setProxyStatus("Technician disconnected. "
                                    + "Session still active until it expires.");
                        });
                        return;
                    }
                    if (reverseProxy != null) {
                        reverseProxy.handleMessage(text);
                    }
                }

                @Override
                public void onBinary(byte[] data) {
                    if (tcpTunnel != null) {
                        tcpTunnel.handleFrame(data);
                    }
                }

                @Override
                public void onClosed(String reason) {
                    if (generation != relayGeneration
                            || relayClient != self[0]) {
                        // Stale socket replaced by a newer connection:
                        // its close must not trigger another reconnect.
                        return;
                    }
                    appendProxyLog(reason);
                    if (relayWanted) {
                        // Dropped (mobile-data switch, NAT timeout, ...):
                        // reconnect with the same session/code so the
                        // browser never has to re-enter the PIN.
                        long delay = Math.min(15_000L,
                                2_000L << Math.min(reconnectAttempt++, 3));
                        runOnUiThread(() -> {
                            relayConnecting = true;
                            connectButton.setText(R.string.disconnect_relay);
                            setProxyStatus("Connection lost. Reconnecting in "
                                    + (delay / 1000) + "s …");
                        });
                        reconnectRunnable = () -> reconnectRelay(generation);
                        mainHandler.postDelayed(reconnectRunnable, delay);
                        return;
                    }
                    runOnUiThread(() -> {
                        relayConnecting = false;
                        connectButton.setText(R.string.connect_relay);
                        setProxyStatus(reason);
                    });
                }
            }, relaySockets);
            self[0] = relayClient;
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
                    relayWanted = false;
                    connectButton.setText(R.string.connect_relay);
                    setProxyStatus("Could not connect to relay: "
                            + e.getMessage() + " Tap Connect to retry.");
                });
            }
        }, "routerlink-relay-connect").start();
    }

    private void showSessionCode(String code) {
        sessionCodeLabel.setVisibility(View.VISIBLE);
        sessionCodeText.setVisibility(View.VISIBLE);
        sessionCodeText.setText(code);
        String relay = relayInput.getText() != null
                ? relayInput.getText().toString().trim() : DEFAULT_RELAY_URL;
        while (relay.endsWith("/")) relay = relay.substring(0, relay.length() - 1);
        sessionLinkText.setText(relay + "/" + code);
        sessionLinkText.setVisibility(View.VISIBLE);
    }

    private void hideSessionCode() {
        if (sessionCodeLabel != null) {
            sessionCodeLabel.setVisibility(View.GONE);
            sessionCodeText.setVisibility(View.GONE);
            sessionCodeText.setText("");
            sessionLinkText.setVisibility(View.GONE);
            sessionLinkText.setText("");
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
            reconnectRunnable = () -> reconnectRelay(generation);
            mainHandler.postDelayed(reconnectRunnable, 5_000);
            return;
        }
        appendProxyLog("Auto-reconnecting to relay …");
        startRelayConnection(lastRelayWsUrl, wifiState.gatewayIp,
                wifiState.network, generation, lastSessionCode, null);
    }

    private void disconnectRelay() {
        relayWanted = false;
        reconnectAttempt = 0;
        if (reconnectRunnable != null) {
            mainHandler.removeCallbacks(reconnectRunnable);
            reconnectRunnable = null;
        }
        relayGeneration++;
        relayConnecting = false;
        try {
            if (relayClient != null) relayClient.close();
        } catch (Exception ignored) {
        }
        relayClient = null;
        try {
            if (reverseProxy != null) reverseProxy.shutdown();
        } catch (Exception ignored) {
        }
        reverseProxy = null;
        try {
            if (tcpTunnel != null) tcpTunnel.shutdown();
        } catch (Exception ignored) {
        }
        tcpTunnel = null;
        mainHandler.removeCallbacks(countdownRunnable);
        TunnelService.stopListener = null;
        try {
            TunnelService.stop(this);
        } catch (Exception ignored) {
            // Service may not have started yet; disconnect continues.
        }
        if (consentDialog != null) {
            try {
                consentDialog.dismiss();
            } catch (Exception ignored) {
                // Dialog window already gone.
            }
            consentDialog = null;
        }
        if (connectButton != null) {
            connectButton.setText(R.string.connect_relay);
        }
        hideSessionCode();
    }

    private void setProxyStatus(String status) {
        baseStatus = status;
        proxyStatusText.setText(status);
    }

    private void startTunnelService() {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 7);
        }
        TunnelService.stopListener = () -> runOnUiThread(() -> {
            clearSavedSession();
            disconnectRelay();
            setProxyStatus("Session stopped.");
        });
        try {
            TunnelService.start(this);
        } catch (Exception e) {
            appendProxyLog("Foreground service failed: " + e.getMessage());
        }
    }

    private final Runnable countdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!relayWanted || sessionExpiresAt <= 0) {
                return;
            }
            long remaining = sessionExpiresAt - System.currentTimeMillis();
            if (remaining <= 0) {
                disconnectRelay();
                setProxyStatus("Session expired. Get a new code to reconnect.");
                return;
            }
            long minutes = remaining / 60_000;
            long seconds = (remaining % 60_000) / 1000;
            proxyStatusText.setText(baseStatus + "  •  "
                    + minutes + ":" + String.format(java.util.Locale.ROOT,
                            "%02d", seconds) + " left");
            mainHandler.postDelayed(this, 1000);
        }
    };

    private void startCountdown() {
        mainHandler.removeCallbacks(countdownRunnable);
        if (sessionExpiresAt > 0) {
            mainHandler.post(countdownRunnable);
        }
    }

    /** Explicit customer consent before any tunnel connection opens. */
    private void showConsentDialog(int generation) {
        if (generation != relayGeneration || isFinishing()) {
            return;
        }
        if (consentDialog != null && consentDialog.isShowing()) {
            return;
        }
        appendProxyLog("Technician joined, waiting for your approval");
        consentDialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Allow router access?")
                .setMessage("A technician entered your code and wants to "
                        + "open your router page through this phone. "
                        + "Only the router page is reachable. You can stop "
                        + "access any time with Disconnect.")
                .setPositiveButton("Allow", (dialog, which) -> {
                    if (tcpTunnel != null) {
                        tcpTunnel.setConsent(true);
                    }
                    if (relayClient != null) {
                        relayClient.sendText(
                                "{\"type\":\"consent\",\"allowed\":true,"
                                        + "\"gateway\":\""
                                        + (lastGatewayIp != null
                                                ? lastGatewayIp : "")
                                        + "\"}");
                    }
                    appendProxyLog("You allowed technician access");
                    setProxyStatus("Technician connected. Router access "
                            + "allowed until you disconnect or time runs out.");
                })
                .setNegativeButton("Deny", (dialog, which) -> {
                    if (tcpTunnel != null) {
                        tcpTunnel.setConsent(false);
                    }
                    if (relayClient != null) {
                        relayClient.sendText(
                                "{\"type\":\"consent\",\"allowed\":false}");
                    }
                    appendProxyLog("You denied technician access");
                    setProxyStatus("Access denied. Session still active; "
                            + "disconnect when done.");
                })
                .setCancelable(false)
                .show();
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

    // ---- Network tools (Settings screen removed) ----

    private View[] toolPanels;
    private boolean wifiMonitorRunning;

    private void setupTools() {
        // Hide every old Settings control; keep the views (relay URL,
        // gateway override, log) alive for existing logic, just not shown.
        android.view.ViewGroup page = (android.view.ViewGroup) settingsPage;
        for (int i = 0; i < page.getChildCount(); i++) {
            View child = page.getChildAt(i);
            if (child.getId() != R.id.toolsContainer) {
                child.setVisibility(View.GONE);
            }
        }
        toolPanels = new View[]{
                findViewById(R.id.panelDns),
                findViewById(R.id.panelWifiAnalyzer),
                findViewById(R.id.panelDiagnostics),
                findViewById(R.id.panelLiveSpeed),
                findViewById(R.id.panelWifiMonitor),
                findViewById(R.id.panelDevices),
                findViewById(R.id.panelReport)};
        String[][] tools = {
                {"DNS Checker", "Resolution, response time, DNS servers"},
                {"Wi-Fi Analyzer", "Nearby channels and congestion"},
                {"Network Diagnostics", "Ping, jitter, packet loss, traceroute"},
                {"Live Internet Speed", "Live download / upload speed"},
                {"Wi-Fi Monitor", "Signal, channel, RSSI, quality"},
                {"Connected Devices", "LAN scan: which devices are online"},
                {"Report to ISP", "One-tap outage / slow-net report"}};
        android.view.ViewGroup list = findViewById(R.id.toolList);
        for (int i = 0; i < tools.length; i++) {
            final int index = i;
            android.widget.LinearLayout card = new android.widget.LinearLayout(this);
            card.setOrientation(android.widget.LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.card_dark);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            card.setLayoutParams(lp);
            card.setClickable(true);
            card.setFocusable(true);
            android.util.TypedValue ripple = new android.util.TypedValue();
            getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackground, ripple, true);
            card.setForeground(getDrawable(ripple.resourceId));
            TextView title = new TextView(this);
            title.setText(tools[i][0]);
            title.setTextColor(0xFFF5F7FA);
            title.setTextSize(15);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            TextView sub = new TextView(this);
            sub.setText(tools[i][1]);
            sub.setTextColor(0xFF929AAA);
            sub.setTextSize(12);
            card.addView(title);
            card.addView(sub);
            card.setOnClickListener(v -> openTool(index));
            list.addView(card);
        }
        ((MaterialButton) findViewById(R.id.dnsButton))
                .setOnClickListener(v -> runDnsCheckV2());
        ((MaterialButton) findViewById(R.id.wifiScanButton))
                .setOnClickListener(v -> runWifiScan());
        ((MaterialButton) findViewById(R.id.diagButton))
                .setOnClickListener(v -> runDiagnostics());
        ((MaterialButton) findViewById(R.id.liveSpeedButton))
                .setOnClickListener(v -> runLiveSpeed());
        ((MaterialButton) findViewById(R.id.devicesScanButton))
                .setOnClickListener(v -> runLanScan());
        ((MaterialButton) findViewById(R.id.reportOutageButton))
                .setOnClickListener(v -> sendIspReport(false));
        ((MaterialButton) findViewById(R.id.reportSlowButton))
                .setOnClickListener(v -> sendIspReport(true));
        String savedIsp = getSharedPreferences("routerlink", MODE_PRIVATE)
                .getString("isp_number", "");
        ((TextView) findViewById(R.id.ispNumberInput)).setText(savedIsp);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int openToolIndex = -1;
    private long[] speedPrevBytes;
    private long speedPrevMs;
    private final android.os.Handler speedHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable speedTick = new Runnable() {
        @Override
        public void run() {
            updateLiveSpeedMeter();
            speedHandler.postDelayed(this, 1000);
        }
    };
    private final String[] toolTitles = {"DNS Checker", "Wi-Fi Analyzer",
            "Network Diagnostics", "Live Internet Speed", "Wi-Fi Monitor",
            "Connected Devices", "Report to ISP"};

    private void openTool(int index) {
        openToolIndex = index;
        // Separate screen: hide the tools list, show only this tool.
        findViewById(R.id.toolList).setVisibility(View.GONE);
        findViewById(R.id.toolBackBar).setVisibility(View.VISIBLE);
        ((TextView) findViewById(R.id.toolTitleText))
                .setText(toolTitles[index]);
        for (int i = 0; i < toolPanels.length; i++) {
            toolPanels[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        wifiMonitorRunning = index == 4;
        View panel = toolPanels[index];
        panel.setAlpha(0f);
        panel.setTranslationX(dp(40));
        panel.animate().alpha(1f).translationX(0f).setDuration(340)
                .setInterpolator(
                        new android.view.animation.DecelerateInterpolator())
                .start();
        animateIn(findViewById(R.id.toolBackBar), 0);
        if (wifiMonitorRunning) {
            updateWifiMonitor();
        }
    }


    // ---- Connected devices (LAN scan) ----

    private void runLanScan() {
        setToolResult(R.id.devicesResult, "Scanning LAN…");
        executor.execute(() -> {
            NetworkHelper.WifiState wifi = NetworkHelper.getWifiState(this);
            if (!wifi.isConnected() || wifi.phoneIp == null) {
                setToolResult(R.id.devicesResult,
                        "Connect to the router Wi-Fi first.");
                return;
            }
            String prefix = wifi.phoneIp.substring(
                    0, wifi.phoneIp.lastIndexOf('.') + 1);
            java.util.concurrent.ConcurrentLinkedQueue<String> found =
                    new java.util.concurrent.ConcurrentLinkedQueue<>();
            java.util.concurrent.ExecutorService pool =
                    java.util.concurrent.Executors.newFixedThreadPool(32);
            java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(254);
            for (int i = 1; i <= 254; i++) {
                final String ip = prefix + i;
                pool.execute(() -> {
                    try {
                        if (isHostAlive(wifi, ip)) {
                            found.add(ip);
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            try {
                done.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            pool.shutdownNow();
            java.util.Map<String, String> arp = readArpTable();
            java.util.List<String> ips = new java.util.ArrayList<>(found);
            ips.sort((a, b) -> Integer.compare(
                    Integer.parseInt(a.substring(a.lastIndexOf('.') + 1)),
                    Integer.parseInt(b.substring(b.lastIndexOf('.') + 1))));
            StringBuilder out = new StringBuilder();
            out.append(ips.size()).append(" device(s) online on ")
                    .append(prefix).append("0/24\n\n");
            for (String ip : ips) {
                out.append("● ").append(ip);
                if (ip.equals(wifi.gatewayIp)) {
                    out.append("  (router)");
                }
                if (ip.equals(wifi.phoneIp)) {
                    out.append("  (this phone)");
                }
                String mac = arp.get(ip);
                if (mac != null) {
                    out.append("\n   MAC ").append(mac);
                }
                out.append("\n");
            }
            if (ips.isEmpty()) {
                out.append("No device replied. Some devices ignore ping;\n")
                        .append("try again or check the router client list.");
            }
            setToolResult(R.id.devicesResult, out.toString());
        });
    }

    private boolean isHostAlive(NetworkHelper.WifiState wifi, String ip) {
        // ICMP first (fast), then a few common TCP ports for devices
        // that ignore ping. Sockets are bound to the Wi-Fi network.
        String ping = shell("/system/bin/ping", "-c", "1", "-W", "1", ip);
        if (ping.contains("1 received") || ping.contains("bytes from")) {
            return true;
        }
        for (int port : new int[]{80, 443, 53, 22, 445, 8080}) {
            try (java.net.Socket socket =
                         wifi.network.getSocketFactory().createSocket()) {
                socket.connect(new java.net.InetSocketAddress(ip, port), 250);
                return true;
            } catch (Exception ignored) {
                // Refused also proves the host is up.
                String message = String.valueOf(ignored.getMessage());
                if (message.contains("ECONNREFUSED")
                        || message.contains("Connection refused")) {
                    return true;
                }
            }
        }
        return false;
    }

    private java.util.Map<String, String> readArpTable() {
        java.util.Map<String, String> arp = new java.util.HashMap<>();
        try {
            java.util.List<String> lines = java.nio.file.Files.readAllLines(
                    java.nio.file.Paths.get("/proc/net/arp"));
            for (String line : lines) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 4 && parts[3].contains(":")
                        && !"00:00:00:00:00:00".equals(parts[3])) {
                    arp.put(parts[0], parts[3]);
                }
            }
        } catch (Exception ignored) {
            // ARP table may be restricted; MACs are best-effort.
        }
        return arp;
    }

    // ---- One-tap ISP report ----

    private void sendIspReport(boolean slow) {
        String number = inputText(R.id.ispNumberInput);
        getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                .putString("isp_number", number).apply();
        setToolResult(R.id.reportResult, "Collecting diagnostics…");
        executor.execute(() -> {
            String report = buildIspReport(slow);
            runOnUiThread(() -> {
                ((TextView) findViewById(R.id.reportResult)).setText(report);
                String digits = normalizeIspNumber(number);
                if (!digits.isEmpty()) {
                    // WhatsApp first, SMS fallback.
                    try {
                        android.content.Intent wa =
                                new android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse("https://wa.me/+"
                                                + digits + "?text="
                                                + android.net.Uri.encode(report)));
                        startActivity(wa);
                        return;
                    } catch (Exception ignored) {
                    }
                    try {
                        android.content.Intent sms =
                                new android.content.Intent(
                                        android.content.Intent.ACTION_SENDTO,
                                        android.net.Uri.parse("smsto:" + digits));
                        sms.putExtra("sms_body", report);
                        startActivity(sms);
                        return;
                    } catch (Exception ignored) {
                    }
                }
                // No number saved: open WhatsApp so the user picks
                // the ISP chat themselves; report text is prefilled.
                for (String pkg : new String[]{"com.whatsapp",
                        "com.whatsapp.w4b"}) {
                    try {
                        android.content.Intent wa =
                                new android.content.Intent(
                                        android.content.Intent.ACTION_SEND);
                        wa.setType("text/plain");
                        wa.setPackage(pkg);
                        wa.putExtra(android.content.Intent.EXTRA_TEXT,
                                report);
                        startActivity(wa);
                        return;
                    } catch (Exception ignored) {
                    }
                }
                android.content.Intent share = new android.content.Intent(
                        android.content.Intent.ACTION_SEND);
                share.setType("text/plain");
                share.putExtra(android.content.Intent.EXTRA_TEXT, report);
                startActivity(android.content.Intent.createChooser(
                        share, "Send report to ISP"));
            });
        });
    }

    /**
     * Accepts a local number without country code: 01712345678,
     * 1712345678, +8801712345678 and 8801712345678 all become
     * 8801712345678 (Bangladesh). Other country codes typed with
     * a leading + are kept as-is.
     */
    private String normalizeIspNumber(String raw) {
        if (raw == null) {
            return "";
        }
        boolean hadPlus = raw.trim().startsWith("+");
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) {
            return "";
        }
        if (hadPlus) {
            return digits;
        }
        if (digits.startsWith("880")) {
            return digits;
        }
        if (digits.startsWith("0")) {
            return "880" + digits.substring(1);
        }
        if (digits.length() == 10 && digits.startsWith("1")) {
            return "880" + digits;
        }
        return digits;
    }

    private String buildIspReport(boolean slow) {
        NetworkHelper.WifiState wifi = NetworkHelper.getWifiState(this);
        StringBuilder out = new StringBuilder();
        out.append(slow ? "Slow internet report" : "No internet report")
                .append(" — RouterLink\n");
        out.append("Time: ").append(new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
                .format(new java.util.Date())).append("\n");
        if (wifi.isConnected()) {
            out.append("Wi-Fi signal: ").append(wifi.rssiDbm).append(" dBm");
            if (wifi.frequencyMhz > 0) {
                out.append(" · ").append(wifi.frequencyMhz >= 5000
                        ? "5 GHz" : "2.4 GHz");
            }
            out.append("\nRouter (gateway): ")
                    .append(wifi.gatewayIp != null ? wifi.gatewayIp : "?")
                    .append("\nPhone IP: ")
                    .append(wifi.phoneIp != null ? wifi.phoneIp : "?")
                    .append("\n");
        } else {
            out.append("Wi-Fi: not connected\n");
        }
        if (wifi.gatewayIp != null) {
            out.append("Ping router: ")
                    .append(pingSummary(wifi.gatewayIp)).append("\n");
        }
        out.append("Ping internet (1.1.1.1): ")
                .append(pingSummary("1.1.1.1")).append("\n");
        long dnsStart = System.currentTimeMillis();
        try {
            java.net.InetAddress.getByName("one.one.one.one");
            out.append("DNS: ok (")
                    .append(System.currentTimeMillis() - dnsStart)
                    .append(" ms)\n");
        } catch (Exception e) {
            out.append("DNS: failed\n");
        }
        android.content.SharedPreferences prefs =
                getSharedPreferences("routerlink", MODE_PRIVATE);
        float down = prefs.getFloat("health_down", -1f);
        float latency = prefs.getFloat("health_latency", -1f);
        if (down >= 0) {
            out.append("Last speed test: ")
                    .append(Math.round(down)).append(" Mbps down");
            if (latency >= 0) {
                out.append(", ").append(Math.round(latency)).append(" ms ping");
            }
            out.append("\n");
        }
        out.append("Please check my line. Thank you.");
        return out.toString();
    }

    private String pingSummary(String target) {
        String ping = shell("/system/bin/ping", "-c", "4", "-W", "2", target);
        java.util.regex.Matcher loss = java.util.regex.Pattern
                .compile("(\\d+)% packet loss").matcher(ping);
        java.util.regex.Matcher rtt = java.util.regex.Pattern
                .compile("= ([0-9.]+)/([0-9.]+)/").matcher(ping);
        if (!rtt.find()) {
            return "no reply";
        }
        String lossText = loss.find() ? loss.group(1) : "?";
        return rtt.group(2) + " ms avg, " + lossText + "% loss";
    }

    private void closeTool() {
        openToolIndex = -1;
        wifiMonitorRunning = false;
        findViewById(R.id.toolList).setVisibility(View.VISIBLE);
        findViewById(R.id.toolBackBar).setVisibility(View.GONE);
        for (View panel : toolPanels) {
            panel.setVisibility(View.GONE);
        }
        animateToolList();
    }

    private String inputText(int id) {
        TextView view = findViewById(id);
        return view.getText() != null ? view.getText().toString().trim() : "";
    }

    private void setToolResult(int id, String text) {
        runOnUiThread(() -> ((TextView) findViewById(id)).setText(text));
    }

    private void runDnsCheck() {
        String domain = inputText(R.id.dnsInput);
        if (domain.isEmpty()) domain = "google.com";
        setToolResult(R.id.dnsResult, "Resolving " + domain + " …");
        final String target = domain;
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            try {
                long start = System.nanoTime();
                java.net.InetAddress[] addresses =
                        java.net.InetAddress.getAllByName(target);
                long ms = (System.nanoTime() - start) / 1_000_000;
                out.append("Domain: ").append(target).append('\n');
                out.append("Response time: ").append(ms).append(" ms\n");
                for (java.net.InetAddress address : addresses) {
                    out.append(address instanceof java.net.Inet6Address
                            ? "AAAA " : "A    ")
                            .append(address.getHostAddress()).append('\n');
                }
            } catch (Exception e) {
                out.append("Resolution failed: ").append(e.getMessage()).append('\n');
            }
            out.append("\nDNS servers:\n");
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    getSystemService(CONNECTIVITY_SERVICE);
            boolean any = false;
            if (cm != null) {
                for (android.net.Network network : cm.getAllNetworks()) {
                    android.net.LinkProperties props =
                            cm.getLinkProperties(network);
                    if (props == null) continue;
                    for (java.net.InetAddress dns : props.getDnsServers()) {
                        out.append("• ").append(dns.getHostAddress()).append('\n');
                        any = true;
                    }
                }
            }
            if (!any) out.append("• (none reported)\n");
            setToolResult(R.id.dnsResult, out.toString());
        }, "routerlink-dns").start();
    }

    private static int channelFromFrequency(int frequencyMhz) {
        if (frequencyMhz >= 2412 && frequencyMhz <= 2472) {
            return (frequencyMhz - 2412) / 5 + 1;
        }
        if (frequencyMhz == 2484) return 14;
        if (frequencyMhz >= 5000 && frequencyMhz <= 5900) {
            return (frequencyMhz - 5000) / 5;
        }
        if (frequencyMhz >= 5955) return (frequencyMhz - 5955) / 5 + 1;
        return 0;
    }

    private void runWifiScan() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.ACCESS_FINE_LOCATION}, 11);
            setToolResult(R.id.wifiScanResult,
                    "Location permission needed for Wi-Fi scan. "
                            + "Allow it, turn Location on, then scan again.");
            return;
        }
        android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm == null) {
            setToolResult(R.id.wifiScanResult, "Wi-Fi not available.");
            return;
        }
        setToolResult(R.id.wifiScanResult, "Scanning …");
        android.content.BroadcastReceiver receiver =
                new android.content.BroadcastReceiver() {
                    @Override
                    public void onReceive(android.content.Context context,
                                          android.content.Intent intent) {
                        unregisterReceiver(this);
                        showWifiScanResults(wm);
                    }
                };
        registerReceiver(receiver, new android.content.IntentFilter(
                android.net.wifi.WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
        if (!wm.startScan()) {
            // Throttled: show the last cached results instead.
            try { unregisterReceiver(receiver); } catch (Exception ignored) {}
            showWifiScanResults(wm);
        }
    }

    @SuppressWarnings("MissingPermission")
    private void showWifiScanResults(android.net.wifi.WifiManager wm) {
        java.util.List<android.net.wifi.ScanResult> results;
        try {
            results = wm.getScanResults();
        } catch (SecurityException e) {
            setToolResult(R.id.wifiScanResult,
                    "Scan blocked. Allow location permission and turn Location on.");
            return;
        }
        if (results == null || results.isEmpty()) {
            setToolResult(R.id.wifiScanResult,
                    "No networks found. Turn Location on and scan again.");
            return;
        }
        java.util.Collections.sort(results,
                (a, b) -> Integer.compare(b.level, a.level));
        int[] channelCount = new int[15];
        int maxCount = 0;
        for (android.net.wifi.ScanResult r : results) {
            int channel = channelFromFrequency(r.frequency);
            if (r.frequency < 3000 && channel >= 1 && channel <= 14) {
                channelCount[channel]++;
                maxCount = Math.max(maxCount, channelCount[channel]);
            }
        }
        StringBuilder out = new StringBuilder();
        out.append(results.size()).append(" networks nearby")
                .append(" (cached scan, Android throttles new scans)\n\n");
        out.append("2.4 GHz channel distribution:\n");
        for (int ch = 1; ch <= 13; ch++) {
            if (channelCount[ch] > 0) {
                out.append(String.format(java.util.Locale.ROOT, "ch %-3d %s %d\n",
                        ch, barGraph(channelCount[ch], maxCount),
                        channelCount[ch]));
            }
        }
        out.append("\n2.4 GHz networks (strongest first):\n");
        for (android.net.wifi.ScanResult r : results) {
            if (r.frequency >= 3000) continue;
            String ssid = r.SSID == null || r.SSID.isEmpty() ? "(hidden)" : r.SSID;
            out.append(ssid).append("  •  ch ")
                    .append(channelFromFrequency(r.frequency))
                    .append("  •  ").append(r.level).append(" dBm\n");
        }
        out.append("\n5 GHz networks:\n");
        boolean any5 = false;
        for (android.net.wifi.ScanResult r : results) {
            if (r.frequency < 3000) continue;
            any5 = true;
            String ssid = r.SSID == null || r.SSID.isEmpty() ? "(hidden)" : r.SSID;
            out.append(ssid).append("  •  ch ")
                    .append(channelFromFrequency(r.frequency))
                    .append("  •  ").append(r.level).append(" dBm\n");
        }
        if (!any5) out.append("(none)\n");
        // Overlap: non-1/6/11 channels overlap neighbours.
        StringBuilder overlap = new StringBuilder();
        for (int ch = 1; ch <= 13; ch++) {
            if (channelCount[ch] > 0 && ch != 1 && ch != 6 && ch != 11) {
                overlap.append(ch).append(' ');
            }
        }
        if (overlap.length() > 0) {
            out.append("\nOverlapping channels in use: ")
                    .append(overlap.toString().trim())
                    .append(" (these interfere with 1/6/11)\n");
        }
        int bestChannel = 1;
        int bestScore = Integer.MAX_VALUE;
        for (int ch : new int[]{1, 6, 11}) {
            int score = 0;
            for (int other = Math.max(1, ch - 4);
                 other <= Math.min(13, ch + 4); other++) {
                score += channelCount[other] * (5 - Math.abs(ch - other));
            }
            if (score < bestScore) {
                bestScore = score;
                bestChannel = ch;
            }
        }
        out.append("\nRecommended 2.4 GHz channel: ").append(bestChannel)
                .append(" — least overlap from nearby networks.");
                setToolResult(R.id.wifiScanResult, out.toString());
    }

    private String shell(String... command) {
        StringBuilder out = new StringBuilder();
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true).start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            process.waitFor();
        } catch (Exception e) {
            out.append(e.getMessage());
        }
        return out.toString();
    }

    private void runDiagnostics() {
        String host = inputText(R.id.diagInput);
        if (host.isEmpty()) host = "8.8.8.8";
        setToolResult(R.id.diagResult, "Running diagnostics for " + host + " …");
        final String target = host;
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            // DNS lookup timing
            try {
                long start = System.nanoTime();
                java.net.InetAddress address =
                        java.net.InetAddress.getByName(target);
                long ms = (System.nanoTime() - start) / 1_000_000;
                out.append("DNS lookup: ").append(address.getHostAddress())
                        .append(" in ").append(ms).append(" ms\n\n");
            } catch (Exception e) {
                out.append("DNS lookup failed: ").append(e.getMessage())
                        .append("\n\n");
            }
            // Ping: loss, avg, jitter (mdev)
            String ping = shell("/system/bin/ping", "-c", "10", "-W", "2", target);
            java.util.regex.Matcher loss = java.util.regex.Pattern
                    .compile("(\\d+)% packet loss").matcher(ping);
            java.util.regex.Matcher rtt = java.util.regex.Pattern
                    .compile("= ([0-9.]+)/([0-9.]+)/([0-9.]+)/([0-9.]+) ms")
                    .matcher(ping);
            out.append("Ping (10 packets):\n");
            if (loss.find()) {
                out.append("Packet loss: ").append(loss.group(1)).append("%\n");
                saveMeasurement("health_loss",
                        Double.parseDouble(loss.group(1)));
            }
            if (rtt.find()) {
                out.append("Min/Avg/Max: ").append(rtt.group(1)).append(" / ")
                        .append(rtt.group(2)).append(" / ")
                        .append(rtt.group(3)).append(" ms\n");
                out.append("Jitter: ").append(rtt.group(4)).append(" ms\n");
                saveMeasurement("health_latency",
                        Double.parseDouble(rtt.group(2)));
            } else {
                out.append("No reply (host unreachable or ICMP blocked)\n");
            }
            // Traceroute via increasing TTL
            out.append("\nTraceroute:\n");
            for (int ttl = 1; ttl <= 15; ttl++) {
                String hop = shell("/system/bin/ping", "-c", "1", "-W", "1",
                        "-t", String.valueOf(ttl), target);
                java.util.regex.Matcher from = java.util.regex.Pattern
                        .compile("From ([0-9.]+)").matcher(hop);
                java.util.regex.Matcher time = java.util.regex.Pattern
                        .compile("time=([0-9.]+) ms").matcher(hop);
                if (time.find()) {
                    double hopMs = Double.parseDouble(time.group(1));
                    out.append(ttl).append("  ").append(target)
                            .append("  ").append(time.group(1))
                            .append(" ms ").append(barGraph(
                                    (int) Math.min(50, hopMs), 50))
                            .append(" (reached)\n");
                    break;
                } else if (from.find()) {
                    out.append(ttl).append("  ").append(from.group(1)).append('\n');
                } else {
                    out.append(ttl).append("  *\n");
                }
                setToolResult(R.id.diagResult, out.toString());
            }
            setToolResult(R.id.diagResult, out.toString());
        }, "routerlink-diag").start();
    }

    private void runLiveSpeed() {
        if (speedTesting) return;
        speedTesting = true;
        TextView big = findViewById(R.id.liveSpeedText);
        TextView phase = findViewById(R.id.liveSpeedPhase);
        setToolResult(R.id.liveSpeedResult, "");
        speedSamples.clear();
        new Thread(() -> {
            try {
                runOnUiThread(() -> phase.setText("Ping …"));
                String ping = shell("/system/bin/ping", "-c", "5", "-W", "2",
                        "1.1.1.1");
                java.util.regex.Matcher rtt = java.util.regex.Pattern
                        .compile("= ([0-9.]+)/([0-9.]+)/([0-9.]+)/([0-9.]+) ms")
                        .matcher(ping);
                String pingLine = rtt.find()
                        ? "Ping: " + rtt.group(2) + " ms · Jitter: "
                                + rtt.group(4) + " ms\n"
                        : "Ping: no reply\n";
                if (rtt.reset().find()) {
                    saveMeasurement("health_latency",
                            Double.parseDouble(rtt.group(2)));
                }
                runOnUiThread(() -> phase.setText("Downloading …"));
                double down = measureLive(true, big);
                runOnUiThread(() -> {
                    big.setText(Math.round(down) + " Mbps");
                    phase.setText("Uploading …");
                });
                double up = measureLive(false, big);
                runOnUiThread(() -> {
                    big.setText(Math.round(up) + " Mbps");
                    phase.setText("Done");
                });
                saveMeasurement("health_down", down);
                android.content.SharedPreferences prefs =
                        getSharedPreferences("routerlink", MODE_PRIVATE);
                String history = prefs.getString("speed_history", "");
                String entry = new java.text.SimpleDateFormat(
                        "dd MMM HH:mm", java.util.Locale.ROOT)
                        .format(new java.util.Date())
                        + "  ↓" + Math.round(down) + " ↑" + Math.round(up)
                        + " Mbps";
                String[] old = history.isEmpty()
                        ? new String[0] : history.split("\n");
                StringBuilder kept = new StringBuilder(entry);
                for (int i = 0; i < Math.min(4, old.length); i++) {
                    kept.append("\n").append(old[i]);
                }
                prefs.edit().putString("speed_history", kept.toString())
                        .apply();
                setToolResult(R.id.liveSpeedResult,
                        pingLine
                                + "Download: " + Math.round(down) + " Mbps\n"
                                + "Upload:   " + Math.round(up) + " Mbps\n"
                                + "Live graph: " + sparkline(speedSamples)
                                + "\n\nHistory:\n" + kept);
                runOnUiThread(() -> {
                    downloadText.setText(Math.round(down) + " Mbps");
                    uploadText.setText(Math.round(up) + " Mbps");
                });
            } catch (Exception e) {
                runOnUiThread(() -> phase.setText("Failed: " + e.getMessage()));
            } finally {
                speedTesting = false;
            }
        }, "routerlink-livespeed").start();
    }

    private double measureLive(boolean download, TextView big) throws Exception {
        if (download) {
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    new java.net.URL(
                            "https://speed.cloudflare.com/__down?bytes=25000000")
                            .openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(30000);
            long start = System.nanoTime();
            long total = 0;
            long lastUi = 0;
            byte[] buffer = new byte[65536];
            try (java.io.InputStream in = conn.getInputStream()) {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    long now = System.nanoTime();
                    if (now - lastUi > 250_000_000L) {
                        lastUi = now;
                        double mbps = total * 8.0
                                / ((now - start) / 1e9) / 1e6;
                        speedSamples.add(mbps);
                        runOnUiThread(() -> big.setText(
                                Math.round(mbps) + " Mbps"));
                    }
                }
            }
            return total * 8.0 / ((System.nanoTime() - start) / 1e9) / 1e6;
        }
        byte[] payload = new byte[5_000_000];
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                new java.net.URL("https://speed.cloudflare.com/__up")
                        .openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setFixedLengthStreamingMode(payload.length);
        long start = System.nanoTime();
        long sent = 0;
        long lastUi = 0;
        try (java.io.OutputStream out = conn.getOutputStream()) {
            int offset = 0;
            while (offset < payload.length) {
                int chunk = Math.min(65536, payload.length - offset);
                out.write(payload, offset, chunk);
                offset += chunk;
                sent += chunk;
                long now = System.nanoTime();
                if (now - lastUi > 250_000_000L) {
                    lastUi = now;
                    double mbps = sent * 8.0 / ((now - start) / 1e9) / 1e6;
                    runOnUiThread(() -> big.setText(Math.round(mbps) + " Mbps"));
                }
            }
        }
        conn.getResponseCode();
        return payload.length * 8.0 / ((System.nanoTime() - start) / 1e9) / 1e6;
    }

    private void updateWifiMonitor() {
        if (!wifiMonitorRunning) return;
        refreshWifiState();
        StringBuilder out = new StringBuilder();
        if (!wifiState.isConnected()) {
            out.append("Not connected to Wi-Fi");
        } else {
            int channel = channelFromFrequency(wifiState.frequencyMhz);
            String quality = wifiState.rssiDbm >= -55 ? "Excellent"
                    : wifiState.rssiDbm >= -65 ? "Good"
                    : wifiState.rssiDbm >= -75 ? "Fair" : "Weak";
            out.append("Signal:      ").append(wifiState.rssiDbm)
                    .append(" dBm (").append(quality).append(")\n");
            out.append("Frequency:   ").append(wifiState.frequencyMhz)
                    .append(" MHz (")
                    .append(wifiState.frequencyMhz >= 4900 ? "5 GHz" : "2.4 GHz")
                    .append(")\n");
            out.append("Channel:     ").append(channel).append('\n');
            out.append("Link speed:  ").append(wifiState.linkSpeedMbps)
                    .append(" Mbps\n");
            out.append("Router IP:   ").append(wifiState.gatewayIp).append('\n');
            out.append("Phone IP:    ").append(wifiState.phoneIp).append('\n');
            out.append("Internet:    ")
                    .append(wifiState.internetValidated ? "OK" : "No / not validated")
                    .append("\n");
            if (wifiState.rssiDbm != 0) {
                rssiHistory.add(wifiState.rssiDbm);
                while (rssiHistory.size() > 40) rssiHistory.remove(0);
            }
            out.append("RSSI history: ").append(sparkline(rssiHistory))
                    .append("\n");
            if (rssiHistory.size() > 2) {
                double mean = 0;
                for (int v : rssiHistory) mean += v;
                mean /= rssiHistory.size();
                double variance = 0;
                for (int v : rssiHistory) variance += (v - mean) * (v - mean);
                double deviation = Math.sqrt(variance / rssiHistory.size());
                out.append("Stability:   ")
                        .append(deviation < 2 ? "Stable"
                                : deviation < 5 ? "Mostly stable" : "Unstable")
                        .append(" (±").append(String.format(
                                java.util.Locale.ROOT, "%.1f", deviation))
                        .append(" dB)");
            }
        }
        ((TextView) findViewById(R.id.wifiMonitorResult)).setText(out.toString());
        mainHandler.postDelayed(this::updateWifiMonitor, 1000);
    }


    // ---- Tool upgrades: records, graphs, history, health ----

    private final java.util.List<Integer> rssiHistory =
            new java.util.ArrayList<>();
    private final java.util.List<Double> speedSamples =
            new java.util.ArrayList<>();

    private void copyText(String label, String text) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
            android.widget.Toast.makeText(this, "Copied",
                    android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void shareText(String title, String text) {
        android.content.Intent intent = new android.content.Intent(
                android.content.Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(android.content.Intent.EXTRA_SUBJECT, title);
        intent.putExtra(android.content.Intent.EXTRA_TEXT, text);
        startActivity(android.content.Intent.createChooser(intent, title));
    }

    private String resultTextOf(int id) {
        CharSequence text = ((TextView) findViewById(id)).getText();
        return text != null ? text.toString() : "";
    }

    private void setupToolUpgrades() {
        findViewById(R.id.dnsCopyButton).setOnClickListener(v ->
                copyText("DNS results", resultTextOf(R.id.dnsResult)));
        findViewById(R.id.diagShareButton).setOnClickListener(v ->
                shareText("RouterLink diagnostic report",
                        resultTextOf(R.id.diagResult)));
        findViewById(R.id.speedShareButton).setOnClickListener(v ->
                shareText("RouterLink speed test",
                        resultTextOf(R.id.liveSpeedResult)));
        findViewById(R.id.monitorCopyButton).setOnClickListener(v ->
                copyText("Wi-Fi information",
                        resultTextOf(R.id.wifiMonitorResult)));
        // Gateway override / relay URL / log section removed from UI
        // (views stay hidden, existing logic keeps using defaults).
        findViewById(R.id.toolBackButton)
                .setOnClickListener(v -> closeTool());
        updateHealthScore();
    }

    private String dohQuery(String endpoint, String name, String type)
            throws Exception {
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                new java.net.URL(endpoint + "?name="
                        + java.net.URLEncoder.encode(name, "UTF-8")
                        + "&type=" + type).openConnection();
        conn.setRequestProperty("Accept", "application/dns-json");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setUseCaches(false);
        StringBuilder body = new StringBuilder();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) body.append(line);
        }
        return body.toString();
    }

    private void runDnsCheckV2() {
        String domain = inputText(R.id.dnsInput);
        if (domain.isEmpty()) domain = "google.com";
        setToolResult(R.id.dnsResult, "Checking " + domain + " …");
        final String target = domain;
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            out.append("Domain: ").append(target).append("\n\n");
            // Records via Cloudflare DoH (real DNS data).
            for (String type : new String[]{"A", "AAAA", "CNAME", "MX", "NS", "TXT"}) {
                try {
                    long start = System.nanoTime();
                    String json = dohQuery(
                            "https://cloudflare-dns.com/dns-query", target, type);
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    org.json.JSONObject root = new org.json.JSONObject(json);
                    org.json.JSONArray answers = root.optJSONArray("Answer");
                    out.append(type).append(" (").append(ms).append(" ms):");
                    if (answers == null || answers.length() == 0) {
                        out.append(" —\n");
                    } else {
                        out.append('\n');
                        for (int i = 0; i < answers.length(); i++) {
                            org.json.JSONObject a = answers.getJSONObject(i);
                            out.append("  ").append(a.optString("data"))
                                    .append("  TTL ").append(a.optInt("TTL"))
                                    .append('\n');
                        }
                    }
                } catch (Exception e) {
                    out.append(type).append(": failed (")
                            .append(e.getMessage()).append(")\n");
                }
                setToolResult(R.id.dnsResult, out.toString());
            }
            // Preset comparison: same A query, three resolvers.
            out.append("\nResolver comparison (A record):\n");
            String[][] presets = {
                    {"Cloudflare 1.1.1.1", "https://cloudflare-dns.com/dns-query"},
                    {"Google 8.8.8.8", "https://dns.google/resolve"},
                    {"Quad9 9.9.9.9", "https://dns.quad9.net/dns-query"}};
            for (String[] preset : presets) {
                try {
                    long start = System.nanoTime();
                    dohQuery(preset[1], target, "A");
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    out.append("• ").append(preset[0]).append(": ")
                            .append(ms).append(" ms\n");
                } catch (Exception e) {
                    out.append("• ").append(preset[0]).append(": failed\n");
                }
            }
            out.append("\nSystem DNS servers:\n");
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager)
                            getSystemService(CONNECTIVITY_SERVICE);
            boolean any = false;
            if (cm != null) {
                for (android.net.Network network : cm.getAllNetworks()) {
                    android.net.LinkProperties props =
                            cm.getLinkProperties(network);
                    if (props == null) continue;
                    for (java.net.InetAddress dns : props.getDnsServers()) {
                        out.append("• ").append(dns.getHostAddress()).append('\n');
                        any = true;
                    }
                }
            }
            if (!any) out.append("• (none reported)\n");
            setToolResult(R.id.dnsResult, out.toString());
        }, "routerlink-dns2").start();
    }

    private static String barGraph(int count, int max) {
        int blocks = max <= 0 ? 0 : Math.round(count * 12f / max);
        StringBuilder bar = new StringBuilder();
        for (int i = 0; i < blocks; i++) bar.append('█');
        return bar.toString();
    }

    private static String sparkline(java.util.List<? extends Number> values) {
        if (values.isEmpty()) return "";
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (Number v : values) {
            min = Math.min(min, v.doubleValue());
            max = Math.max(max, v.doubleValue());
        }
        String blocks = "▁▂▃▄▅▆▇█";
        StringBuilder out = new StringBuilder();
        for (Number v : values) {
            int level = max <= min ? 3
                    : (int) Math.round((v.doubleValue() - min)
                            / (max - min) * 7);
            out.append(blocks.charAt(Math.max(0, Math.min(7, level))));
        }
        return out.toString();
    }

    private void saveMeasurement(String key, double value) {
        getSharedPreferences("routerlink", MODE_PRIVATE).edit()
                .putFloat(key, (float) value).apply();
        runOnUiThread(this::updateHealthScore);
    }

    private void updateHealthScore() {
        TextView score = findViewById(R.id.healthScoreText);
        TextView detail = findViewById(R.id.healthDetailText);
        if (score == null || detail == null) return;
        android.content.SharedPreferences prefs =
                getSharedPreferences("routerlink", MODE_PRIVATE);
        float latency = prefs.getFloat("health_latency", -1);
        float loss = prefs.getFloat("health_loss", -1);
        float down = prefs.getFloat("health_down", -1);
        refreshWifiStateQuiet();
        int rssi = wifiState != null ? wifiState.rssiDbm : 0;
        if (latency < 0 || loss < 0 || down < 0 || rssi == 0) {
            score.setText("—");
            detail.setText("Run Speed test + Diagnostics to measure");
            return;
        }
        double signalScore = Math.max(0, Math.min(100, (rssi + 90) * 100.0 / 50));
        double latencyScore = Math.max(0, 100 - latency);
        double lossScore = Math.max(0, 100 - loss * 5);
        double speedScore = Math.min(100, down);
        int total = (int) Math.round(signalScore * 0.3 + latencyScore * 0.3
                + lossScore * 0.2 + speedScore * 0.2);
        score.setText(String.valueOf(total));
        score.setTextColor(total >= 80 ? 0xFF32D583
                : total >= 55 ? 0xFFF5B942 : 0xFFF97066);
        detail.setText((total >= 80 ? "Excellent" : total >= 55 ? "Good" : "Poor")
                + " · latency " + Math.round(latency) + " ms"
                + " · loss " + Math.round(loss) + "%"
                + " · signal " + rssi + " dBm");
    }

    private void refreshWifiStateQuiet() {
        wifiState = NetworkHelper.getWifiState(this);
    }


    // ---- Animations ----

    private void animateIn(View view, int delayMs) {
        view.setAlpha(0f);
        view.setTranslationY(dp(28));
        view.animate().alpha(1f).translationY(0f)
                .setStartDelay(delayMs).setDuration(480)
                .setInterpolator(
                        new android.view.animation.DecelerateInterpolator())
                .start();
    }

    private void animateHomeCards() {
        android.view.ViewGroup page = (android.view.ViewGroup) homePage;
        for (int i = 0; i < page.getChildCount(); i++) {
            animateIn(page.getChildAt(i), i * 90);
        }
    }

    private void animateToolList() {
        android.view.ViewGroup list = findViewById(R.id.toolList);
        for (int i = 0; i < list.getChildCount(); i++) {
            animateIn(list.getChildAt(i), i * 70);
        }
    }

    private void pressAnimation(View view) {
        view.setOnTouchListener((v, event) -> {
            if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.97f).scaleY(0.97f)
                        .setDuration(110).start();
            } else if (event.getAction()
                    == android.view.MotionEvent.ACTION_UP
                    || event.getAction()
                    == android.view.MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(160)
                        .setInterpolator(
                                new android.view.animation.OvershootInterpolator(2f))
                        .start();
            }
            return false;
        });
    }

    private void pulseOnlinePill() {
        onlinePill.animate().cancel();
        onlinePill.setScaleX(1f);
        onlinePill.setScaleY(1f);
        onlinePill.animate().scaleX(1.06f).scaleY(1.06f)
                .setDuration(700)
                .setInterpolator(
                        new android.view.animation.AccelerateDecelerateInterpolator())
                .withEndAction(() -> onlinePill.animate()
                        .scaleX(1f).scaleY(1f).setDuration(700)
                        .setInterpolator(new android.view.animation
                                .AccelerateDecelerateInterpolator())
                        .withEndAction(this::pulseOnlinePill)
                        .start())
                .start();
    }

}
