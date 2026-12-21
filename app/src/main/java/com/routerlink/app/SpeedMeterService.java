package com.routerlink.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.Locale;

/**
 * Realtime bandwidth meter: a foreground-service notification that
 * updates every second with the phone's current download/upload
 * rate (all networks, from TrafficStats counters).
 */
public final class SpeedMeterService extends Service {

    public static final String ACTION_STOP = "com.routerlink.app.SPEED_STOP";
    private static final String CHANNEL_ID = "speed_meter";
    private static final int NOTIFICATION_ID = 4202;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long lastRx = -1;
    private long lastTx = -1;
    private long lastTimeMs;
    private long sessionRx;
    private long sessionTx;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateNotification();
            handler.postDelayed(this, 1000);
        }
    };

    public static boolean isRunning(Context context) {
        return context.getSharedPreferences("routerlink", MODE_PRIVATE)
                .getBoolean("speed_meter_on", false);
    }

    public static void setRunningFlag(Context context, boolean on) {
        context.getSharedPreferences("routerlink", MODE_PRIVATE)
                .edit().putBoolean("speed_meter_on", on).apply();
    }

    /** Current rates in bits/sec: {download, upload}, or null. */
    public static long[] currentRates(long[] previous, long[] now,
                                      long elapsedMs) {
        if (previous == null || elapsedMs <= 0) {
            return null;
        }
        long rx = Math.max(0, now[0] - previous[0]);
        long tx = Math.max(0, now[1] - previous[1]);
        return new long[]{rx * 8 * 1000 / elapsedMs,
                tx * 8 * 1000 / elapsedMs};
    }

    public static long[] totalBytes() {
        long rx = TrafficStats.getTotalRxBytes();
        long tx = TrafficStats.getTotalTxBytes();
        if (rx == TrafficStats.UNSUPPORTED || tx == TrafficStats.UNSUPPORTED) {
            int uid = android.os.Process.myUid();
            rx = TrafficStats.getUidRxBytes(uid);
            tx = TrafficStats.getUidTxBytes(uid);
        }
        return new long[]{Math.max(0, rx), Math.max(0, tx)};
    }

    public static String formatRate(long bitsPerSecond) {
        if (bitsPerSecond >= 1_000_000) {
            return String.format(Locale.ROOT, "%.1f Mbps",
                    bitsPerSecond / 1_000_000.0);
        }
        if (bitsPerSecond >= 1_000) {
            return String.format(Locale.ROOT, "%.0f Kbps",
                    bitsPerSecond / 1_000.0);
        }
        return bitsPerSecond + " bps";
    }

    public static String formatBytes(long bytes) {
        if (bytes >= 1_000_000_000L) {
            return String.format(Locale.ROOT, "%.2f GB", bytes / 1e9);
        }
        if (bytes >= 1_000_000L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
        }
        if (bytes >= 1_000L) {
            return String.format(Locale.ROOT, "%.0f KB", bytes / 1e3);
        }
        return bytes + " B";
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null
                && manager.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Speed meter",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(
                    "Realtime download / upload bandwidth");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            setRunningFlag(this, false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        setRunningFlag(this, true);
        long[] now = totalBytes();
        lastRx = now[0];
        lastTx = now[1];
        lastTimeMs = System.currentTimeMillis();
        sessionRx = 0;
        sessionTx = 0;
        Notification notification = buildNotification(0, 0);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo
                            .FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 1000);
        return START_STICKY;
    }

    private void updateNotification() {
        long[] now = totalBytes();
        long nowMs = System.currentTimeMillis();
        long elapsed = nowMs - lastTimeMs;
        long[] rates = currentRates(new long[]{lastRx, lastTx}, now, elapsed);
        if (rates == null) {
            return;
        }
        sessionRx += Math.max(0, now[0] - lastRx);
        sessionTx += Math.max(0, now[1] - lastTx);
        lastRx = now[0];
        lastTx = now[1];
        lastTimeMs = nowMs;
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID,
                    buildNotification(rates[0], rates[1]));
        }
    }

    private Notification buildNotification(long downBps, long upBps) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, SpeedMeterService.class)
                .setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("↓ " + formatRate(downBps)
                        + "   ↑ " + formatRate(upBps))
                .setContentText("RouterLink speed meter · session ↓ "
                        + formatBytes(sessionRx) + " ↑ "
                        + formatBytes(sessionTx))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openIntent)
                .addAction(new Notification.Action.Builder(null, "Stop",
                        stopIntent).build())
                .build();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(tick);
        setRunningFlag(this, false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
