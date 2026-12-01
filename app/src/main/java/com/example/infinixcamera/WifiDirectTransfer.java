package com.example.infinixcamera;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import androidx.core.content.ContextCompat;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class WifiDirectTransfer {
    private static final int PORT = 8988;
    private final Context context;
    private final Consumer<String> status;
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private boolean receiving = false, sending = false, registered = false;
    private ServerSocket server;
    private Uri selectedFile;
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(i.getAction()) && permitted()) {
                manager.requestConnectionInfo(channel, info -> {
                    if (!info.groupFormed) return;
                    if (receiving) status.accept("تم اتصال الهاتف الآخر — انتظار الملف");
                    if (sending && !busy.get()) io.execute(() -> send(info));
                });
            }
        }
    };

    WifiDirectTransfer(Context context, Consumer<String> status) {
        this.context = context.getApplicationContext();
        this.status = status;
        manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = manager == null ? null : manager.initialize(context, context.getMainLooper(), null);
        if (manager != null && channel != null) {
            IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(receiver, f);
            registered = true;
        }
    }

    void startReceiver() {
        if (!ready()) return;
        receiving = true; sending = false;
        manager.createGroup(channel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                status.accept("الهاتف في وضع الاستقبال — قرّب هاتف الإرسال");
                io.execute(WifiDirectTransfer.this::acceptFile);
            }
            @Override public void onFailure(int reason) {
                status.accept("تعذر تفعيل Wi-Fi Direct للاستقبال (رمز " + reason + ")");
            }
        });
    }

    void startSender() {
        if (!ready()) return;
        String uri = context.getSharedPreferences("qabda", Context.MODE_PRIVATE).getString("selected_uri", null);
        if (uri == null) { status.accept("اختر الملف من التطبيق أولاً، ثم أظهر القبضة"); return; }
        selectedFile = Uri.parse(uri);
        receiving = false; sending = true;
        manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                status.accept("جارٍ البحث عن هاتف وضع الاستقبال...");
                new Handler(Looper.getMainLooper()).postDelayed(() ->
                        manager.requestPeers(channel, WifiDirectTransfer.this::connectToPeer), 2200);
            }
            @Override public void onFailure(int reason) {
                status.accept("فشل البحث عن الأجهزة (رمز " + reason + ")");
            }
        });
    }

    private void connectToPeer(WifiP2pDeviceList peers) {
        if (!sending) return;
        if (peers.getDeviceList().isEmpty()) {
            status.accept("لم يظهر هاتف الاستقبال. افتح الكف على الهاتف الآخر ثم أعد القبضة");
            return;
        }
        WifiP2pDevice peer = peers.getDeviceList().iterator().next();
        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = peer.deviceAddress;
        manager.connect(channel, config, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { status.accept("جارٍ الاتصال بـ " + peer.deviceName); }
            @Override public void onFailure(int reason) { status.accept("فشل الاتصال (رمز " + reason + ")"); }
        });
    }

    private void acceptFile() {
        if (!busy.compareAndSet(false, true)) return;
        try (ServerSocket ss = new ServerSocket(PORT)) {
            server = ss;
            ss.setSoTimeout(180000);
            status.accept("بانتظار الملف الوارد — أبقِ الكف مفتوحاً");
            try (Socket socket = ss.accept(); DataInputStream in = new DataInputStream(socket.getInputStream())) {
                int n = in.readInt();
                if (n < 1 || n > 512) throw new IllegalArgumentException("اسم الملف غير صالح");
                byte[] nameBytes = new byte[n]; in.readFully(nameBytes);
                String name = new String(nameBytes, StandardCharsets.UTF_8)
                        .replaceAll("[^\\p{L}\\p{N}._ -]", "_");
                long expected = in.readLong();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/QABDA");
                Uri outUri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (outUri == null) throw new IllegalStateException("تعذر إنشاء ملف في التنزيلات");
                try (OutputStream out = context.getContentResolver().openOutputStream(outUri)) {
                    if (out == null) throw new IllegalStateException("تعذر فتح ملف الوجهة");
                    byte[] buffer = new byte[65536]; long total = 0; int count;
                    while ((count = in.read(buffer)) != -1) {
                        out.write(buffer, 0, count); total += count;
                        if (expected >= 0 && total >= expected) break;
                    }
                    out.flush();
                    if (expected >= 0 && total != expected) throw new IllegalStateException("وصل الملف ناقصاً");
                }
                status.accept("اكتمل الاستقبال — حُفظ الملف في التنزيلات / QABDA");
            }
        } catch (Exception e) { status.accept("تعذر استقبال الملف: " + e.getMessage()); }
        finally {
            server = null; busy.set(false);
            if (receiving) io.execute(this::acceptFile);
        }
    }

    private void send(WifiP2pInfo info) {
        if (!busy.compareAndSet(false, true) || selectedFile == null) return;
        try {
            Thread.sleep(1200);
            String name = "QABDA_file";
            try (android.database.Cursor c = context.getContentResolver().query(selectedFile,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception ignored) {}
            long length = -1;
            try (android.content.res.AssetFileDescriptor afd =
                         context.getContentResolver().openAssetFileDescriptor(selectedFile, "r")) {
                if (afd != null) length = afd.getLength();
            } catch (Exception ignored) {}
            try (InputStream in = context.getContentResolver().openInputStream(selectedFile);
                 Socket socket = new Socket()) {
                if (in == null) throw new IllegalStateException("تعذر قراءة الملف");
                socket.connect(new InetSocketAddress(info.groupOwnerAddress, PORT), 20000);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
                out.writeInt(nameBytes.length); out.write(nameBytes); out.writeLong(length);
                byte[] buffer = new byte[65536]; int count; long total = 0;
                while ((count = in.read(buffer)) != -1) { out.write(buffer, 0, count); total += count; }
                out.flush();
                status.accept("اكتمل إرسال الملف (" + total + " بايت)");
            }
        } catch (Exception e) { status.accept("فشل الإرسال: " + e.getMessage()); }
        finally { busy.set(false); sending = false; }
    }

    private boolean permitted() {
        String permission = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean ready() {
        if (manager == null || channel == null) { status.accept("هذا الهاتف لا يدعم Wi-Fi Direct"); return false; }
        if (!permitted()) { status.accept("امنح إذن الأجهزة القريبة لتشغيل النقل"); return false; }
        return true;
    }

    void close() {
        receiving = false; sending = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        try { if (registered) context.unregisterReceiver(receiver); } catch (Exception ignored) {}
        try { if (manager != null && channel != null) manager.removeGroup(channel, null); } catch (Exception ignored) {}
        io.shutdownNow();
    }
}
