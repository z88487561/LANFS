package com.k.phonefileserver;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.util.Base64;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.k.phonefileserver.server.HttpServer;
import com.k.phonefileserver.server.FileApi;
import com.k.phonefileserver.server.NetUtil;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.ByteArrayOutputStream;
import java.util.EnumMap;
import java.util.Map;
import java.security.SecureRandom;

@CapacitorPlugin(
        name = "FileServer",
        permissions = {
                @Permission(alias = "notifications", strings = {Manifest.permission.POST_NOTIFICATIONS}),
                @Permission(alias = "legacyStorage", strings = {
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE})
        })
public class FileServerPlugin extends Plugin {

    private static final String PREFS = "pfs";
    private static final String TOKEN_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------ status

    private boolean storageGranted() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return getPermissionState("legacyStorage") == PermissionState.GRANTED;
    }

    private boolean notificationGranted() {
        if (Build.VERSION.SDK_INT < 33) return true;
        return getPermissionState("notifications") == PermissionState.GRANTED;
    }

    private String ensureToken(SharedPreferences p) {
        String t = p.getString("token", null);
        if (t == null) t = newToken(p);
        return t;
    }

    private String newToken(SharedPreferences p) {
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) sb.append(TOKEN_ALPHABET.charAt(rnd.nextInt(TOKEN_ALPHABET.length())));
        p.edit().putString("token", sb.toString()).apply();
        return sb.toString();
    }

    private JSObject buildStatus() {
        SharedPreferences p = prefs();
        int port = p.getInt("port", 8080);
        String token = ensureToken(p);
        int shownPort = FileServerService.running ? FileServerService.port : port;
        JSObject o = new JSObject();
        o.put("running", FileServerService.running);
        o.put("readOnly", p.getBoolean("readOnly", true));
        o.put("port", shownPort);
        o.put("token", token);
        o.put("root", Environment.getExternalStorageDirectory().getAbsolutePath());
        o.put("storageGranted", storageGranted());
        o.put("notificationGranted", notificationGranted());
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("disconnected", FileApi.isDisconnected());
        o.put("connectedDevices", FileApi.connectedSessionCount());
        if (FileServerService.lastError != null) o.put("error", FileServerService.lastError);
        JSArray approvals = new JSArray();
        for (FileApi.PendingApproval pending : FileApi.pendingApprovals()) {
            JSObject a = new JSObject();
            a.put("id", pending.id);
            a.put("address", pending.address);
            a.put("userAgent", pending.userAgent);
            approvals.put(a);
        }
        o.put("approvals", approvals);

        JSArray urls = new JSArray();
        for (NetUtil.Addr a : NetUtil.list()) {
            JSObject u = new JSObject();
            u.put("iface", a.iface);
            u.put("ip", a.ip);
            u.put("kind", a.kind);
            u.put("url", "http://" + a.ip + ":" + shownPort + "/");
            urls.put(u);
        }
        o.put("urls", urls);
        return o;
    }

    @PluginMethod
    public void approveConnection(PluginCall call) {
        String id = call.getString("id");
        boolean writable = call.getBoolean("writable", false);
        int minutes = call.getInt("minutes", 10);
        if (id == null || !FileApi.approve(id, writable, minutes)) {
            call.reject("找不到這筆待核准連線", "NOT_FOUND");
            return;
        }
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void rejectConnection(PluginCall call) {
        String id = call.getString("id");
        if (id == null || !FileApi.reject(id)) {
            call.reject("找不到這筆待核准連線", "NOT_FOUND");
            return;
        }
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void disconnectAllConnections(PluginCall call) {
        FileApi.disconnectAll();
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void allowConnections(PluginCall call) {
        FileApi.allowConnections();
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void getTrafficStatus(PluginCall call) {
        HttpServer.Metrics metrics = FileServerService.metrics;
        JSObject result = new JSObject();
        result.put("sentBytes", metrics == null ? 0 : metrics.getSentBytes());
        result.put("receivedBytes", metrics == null ? 0 : metrics.getReceivedBytes());
        result.put("clients", metrics == null ? 0 : metrics.getClientCount());
        call.resolve(result);
    }

    @PluginMethod
    public void generateQrCode(PluginCall call) {
        String text = call.getString("text");
        if (text == null || text.isEmpty()) {
            call.reject("QR Code 內容不可為空", "BAD_QR_CONTENT");
            return;
        }

        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 2);
        try {
            BitMatrix matrix = new MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, 480, 480, hints);
            Bitmap bitmap = Bitmap.createBitmap(matrix.getWidth(), matrix.getHeight(), Bitmap.Config.ARGB_8888);
            try {
                for (int y = 0; y < matrix.getHeight(); y++) {
                    for (int x = 0; x < matrix.getWidth(); x++) {
                        bitmap.setPixel(x, y, matrix.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
                    }
                }
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    call.reject("無法編碼 QR Code 圖片", "QR_GENERATION_FAILED");
                    return;
                }
                JSObject result = new JSObject();
                result.put("dataUrl", "data:image/png;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
                call.resolve(result);
            } finally {
                bitmap.recycle();
            }
        } catch (WriterException e) {
            call.reject("無法產生 QR Code：" + e.getMessage(), "QR_GENERATION_FAILED", e);
        }
    }

    // ------------------------------------------------------- permissions

    @PluginMethod
    public void requestAccess(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "afterNotifications");
            return;
        }
        continueStorage(call);
    }

    @PermissionCallback
    private void afterNotifications(PluginCall call) {
        continueStorage(call);
    }

    private void continueStorage(PluginCall call) {
        if (storageGranted()) {
            call.resolve(buildStatus());
            return;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            getActivity().runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getContext().getPackageName()));
                    getActivity().startActivity(i);
                } catch (Exception e) {
                    getActivity().startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                }
            });
            JSObject s = buildStatus();
            s.put("openedSettings", true);
            call.resolve(s);
        } else {
            requestPermissionForAlias("legacyStorage", call, "afterStorage");
        }
    }

    @PermissionCallback
    private void afterStorage(PluginCall call) {
        call.resolve(buildStatus());
    }

    // ------------------------------------------------------ start / stop

    @PluginMethod
    public void start(PluginCall call) {
        if (!storageGranted()) {
            call.reject("尚未取得檔案存取權限", "NO_STORAGE_ACCESS");
            return;
        }
        SharedPreferences p = prefs();
        int port = call.getInt("port", p.getInt("port", 8080));
        if (port < 1024 || port > 65535) {
            call.reject("埠號需介於 1024 到 65535", "BAD_PORT");
            return;
        }
        boolean readOnly = call.getBoolean("readOnly", p.getBoolean("readOnly", true));
        p.edit().putInt("port", port).putBoolean("readOnly", readOnly).apply();
        String token = ensureToken(p);

        Context ctx = getContext();
        Intent i = new Intent(ctx, FileServerService.class).setAction(FileServerService.ACTION_START);
        i.putExtra(FileServerService.EXTRA_ROOT, Environment.getExternalStorageDirectory().getAbsolutePath());
        i.putExtra(FileServerService.EXTRA_PORT, port);
        i.putExtra(FileServerService.EXTRA_TOKEN, token);
        i.putExtra(FileServerService.EXTRA_READ_ONLY, readOnly);

        int gen = FileServerService.startGeneration;
        try {
            ContextCompat.startForegroundService(ctx, i);
        } catch (Exception e) {
            call.reject("無法啟動服務：" + e.getMessage(), "START_FAILED");
            return;
        }
        long deadline = System.currentTimeMillis() + 5000;
        while (FileServerService.startGeneration == gen && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        if (FileServerService.lastError != null) {
            String msg = FileServerService.lastError;
            if (msg.contains("Address already in use") || msg.contains("EADDRINUSE")) {
                msg = "埠 " + port + " 已被占用，請換一個埠號";
            }
            call.reject(msg, "START_FAILED");
            return;
        }
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void stop(PluginCall call) {
        Context ctx = getContext();
        ctx.stopService(new Intent(ctx, FileServerService.class));
        long deadline = System.currentTimeMillis() + 3000;
        while (FileServerService.running && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        call.resolve(buildStatus());
    }

    @PluginMethod
    public void regenerateToken(PluginCall call) {
        if (FileServerService.running) {
            call.reject("請先停止伺服器再重新產生連結", "RUNNING");
            return;
        }
        newToken(prefs());
        call.resolve(buildStatus());
    }
}
