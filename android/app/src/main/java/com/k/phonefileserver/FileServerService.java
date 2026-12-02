package com.k.phonefileserver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;

import com.k.phonefileserver.server.FileApi;
import com.k.phonefileserver.server.HttpServer;
import com.k.phonefileserver.server.NetUtil;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** Foreground service that keeps the HTTP file server alive while the app is in the background. */
public class FileServerService extends Service {

    public static final String ACTION_START = "com.k.phonefileserver.START";
    public static final String ACTION_STOP = "com.k.phonefileserver.STOP";
    public static final String EXTRA_ROOT = "root";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_READ_ONLY = "readOnly";

    private static final String CHANNEL_ID = "file_server";
    private static final int NOTIFICATION_ID = 1001;

    // State read by FileServerPlugin.
    public static volatile boolean running;
    public static volatile int port;
    public static volatile String root;
    public static volatile String lastError;
    public static volatile HttpServer.Metrics metrics;
    /** Incremented every time a start attempt finishes (success or failure). */
    public static volatile int startGeneration;

    private HttpServer server;
    private boolean readOnlyMode = true;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (intent == null || ACTION_STOP.equals(action)) {
            shutdown();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        shutdown();
        lastError = null;
        String rootPath = intent.getStringExtra(EXTRA_ROOT);
        int p = intent.getIntExtra(EXTRA_PORT, 8080);
        String token = intent.getStringExtra(EXTRA_TOKEN);
        boolean readOnly = intent.getBooleanExtra(EXTRA_READ_ONLY, true);
        readOnlyMode = readOnly;

        // Must be called promptly after startForegroundService().
        startForegroundCompat(buildNotification(p, null));

        try {
            FileApi api = new FileApi(new File(rootPath), token, readOnly, Build.MODEL, new FileApi.Assets() {
                @Override
                public byte[] read(String path) throws IOException {
                    try (InputStream in = getAssets().open("public/" + path)) {
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                        return bos.toByteArray();
                    } catch (FileNotFoundException e) {
                        return null;
                    }
                }
            }, new AndroidThumbnailer(getCacheDir()), new FileApi.ChangeListener() {
                @Override
                public void changed(String... paths) {
                    // Keep Gallery / Files in sync with uploads, renames and deletes.
                    MediaScannerConnection.scanFile(getApplicationContext(), paths, null, null);
                }
            });
            server = new HttpServer(p, api);
            api.setMetrics(server.getMetrics());
            server.start();
            metrics = server.getMetrics();
            acquireLocks();
            root = rootPath;
            port = p;
            running = true;
            updateNotification(p);
        } catch (Exception e) {
            running = false;
            lastError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            shutdown();
            startGeneration++;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        startGeneration++;
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private void shutdown() {
        running = false;
        if (server != null) {
            server.stop();
            server = null;
        }
        metrics = null;
        releaseLocks();
    }

    // --------------------------------------------------------------- locks

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonefileserver:serving");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wm.createWifiLock(mode, "phonefileserver:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (RuntimeException ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (RuntimeException ignored) {
        }
        wakeLock = null;
        wifiLock = null;
    }

    // -------------------------------------------------------- notification

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification(int p) {
        List<NetUtil.Addr> addrs = NetUtil.list();
        String first = addrs.isEmpty() ? null : addrs.get(0).ip;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(p, first));
    }

    private Notification buildNotification(int p, String ip) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "檔案伺服器", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("伺服器執行中時顯示");
            nm.createNotificationChannel(ch);
        }

        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, FileServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String text = ip == null ? "啟動中…" : "http://" + ip + ":" + p + (readOnlyMode ? "" : "（可修改檔案）");
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(getApplicationInfo().icon)
                .setContentTitle("檔案伺服器執行中")
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "停止", stopPi)
                .build();
    }
}
