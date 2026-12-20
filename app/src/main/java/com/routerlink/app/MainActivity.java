package com.routerlink.app;

import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

public class MainActivity extends AppCompatActivity {

    /** Content column is capped to this width on tablets and wide landscape screens. */
    private static final int MAX_CONTENT_WIDTH_DP = 560;
    private static final int WIDE_SCREEN_DP = 600;
    /** Several network callbacks usually fire together, so refreshes are debounced. */
    private static final long REFRESH_DELAY_MS = 250;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshWifiState();
        }
    };

    private NetworkHelper networkHelper;
    private RouterProbe routerProbe;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private NetworkHelper.WifiState wifiState;
    private boolean testing;

    private TextView tvWifi;
    private TextView tvGateway;
    private TextView tvResult;
    private TextInputLayout tilGateway;
    private TextInputEditText etGateway;
    private MaterialButton btnTest;
    private LinearProgressIndicator progress;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvWifi = findViewById(R.id.tvWifi);
        tvGateway = findViewById(R.id.tvGateway);
        tvResult = findViewById(R.id.tvResult);
        tilGateway = findViewById(R.id.tilGateway);
        etGateway = findViewById(R.id.etGateway);
        btnTest = findViewById(R.id.btnTest);
        progress = findViewById(R.id.progress);

        applyWindowInsets();
        capContentWidth();

        networkHelper = new NetworkHelper(this);
        routerProbe = new RouterProbe();

        btnTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onTestClicked();
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        refreshWifiState();
        wifiCallback = networkHelper.startWatching(new Runnable() {
            @Override
            public void run() {
                scheduleRefresh();
            }
        });
    }

    @Override
    protected void onStop() {
        networkHelper.stopWatching(wifiCallback);
        wifiCallback = null;
        mainHandler.removeCallbacks(refreshRunnable);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        routerProbe.shutdown();
        super.onDestroy();
    }

    private void applyWindowInsets() {
        View root = findViewById(R.id.root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    private void capContentWidth() {
        if (getResources().getConfiguration().screenWidthDp > WIDE_SCREEN_DP) {
            View content = findViewById(R.id.content);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) content.getLayoutParams();
            lp.width = (int) (MAX_CONTENT_WIDTH_DP * getResources().getDisplayMetrics().density);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            content.setLayoutParams(lp);
        }
    }

    private void scheduleRefresh() {
        mainHandler.removeCallbacks(refreshRunnable);
        mainHandler.postDelayed(refreshRunnable, REFRESH_DELAY_MS);
    }

    private void refreshWifiState() {
        wifiState = networkHelper.getWifiState();

        if (wifiState.network == null) {
            tvWifi.setText(R.string.wifi_not_connected);
        } else if (wifiState.hasInternet) {
            tvWifi.setText(R.string.wifi_connected_internet);
        } else {
            tvWifi.setText(R.string.wifi_connected_no_internet);
        }

        if (wifiState.gateway != null) {
            tvGateway.setText(wifiState.gateway);
        } else {
            tvGateway.setText(R.string.gateway_unknown);
        }
    }

    private void onTestClicked() {
        if (testing) {
            return;
        }
        tilGateway.setError(null);
        refreshWifiState();

        String override = etGateway.getText() == null ? "" : etGateway.getText().toString().trim();
        final String host;
        if (!override.isEmpty()) {
            if (!IpUtils.isPrivateIpv4(override)) {
                tilGateway.setError(getString(R.string.error_invalid_ip));
                return;
            }
            host = override;
        } else if (wifiState.gateway != null) {
            host = wifiState.gateway;
        } else {
            showFailure(getString(R.string.err_no_gateway));
            return;
        }

        if (wifiState.network == null) {
            showFailure(getString(R.string.err_no_wifi));
            return;
        }

        setTesting(true);
        routerProbe.probe(wifiState.network, host, new RouterProbe.Callback() {
            @Override
            public void onResult(final RouterProbe.Result result) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isDestroyed()) {
                            return;
                        }
                        setTesting(false);
                        showResult(result);
                    }
                });
            }
        });
    }

    private void setTesting(boolean value) {
        testing = value;
        btnTest.setEnabled(!value);
        btnTest.setText(value ? R.string.button_testing : R.string.button_test);
        progress.setVisibility(value ? View.VISIBLE : View.INVISIBLE);
    }

    private void showResult(RouterProbe.Result r) {
        StringBuilder sb = new StringBuilder();
        if (r.reachable) {
            sb.append(getString(R.string.result_ok)).append('\n');
            sb.append(getString(R.string.result_status, r.status)).append('\n');
            sb.append(getString(R.string.result_title,
                    r.title != null ? r.title : getString(R.string.result_title_none))).append('\n');
            sb.append(getString(R.string.result_final_url, r.finalUrl)).append('\n');
            sb.append(getString(R.string.result_time, r.timeMs));
            if (r.note != null) {
                sb.append('\n').append(getString(R.string.result_note, r.note));
            }
        } else {
            sb.append(getString(R.string.result_failed)).append('\n');
            sb.append(getString(R.string.result_error, r.error)).append('\n');
            sb.append(getString(R.string.result_time, r.timeMs));
        }
        tvResult.setText(sb.toString());
    }

    private void showFailure(String error) {
        StringBuilder sb = new StringBuilder(getString(R.string.result_failed)).append('\n');
        sb.append(getString(R.string.result_error, error));
        tvResult.setText(sb.toString());
    }
}
