package com.example.infinixcamera;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.IBinder;
import android.provider.MediaStore;
import android.content.ContentValues;
import android.net.Uri;
import android.util.Log;

import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleService;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.mediapipe.framework.image.MediaImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class GestureService extends LifecycleService {
    public static final String ACTION_START = "com.example.infinixcamera.START";
    public static final String ACTION_STOP = "com.example.infinixcamera.STOP";
    public static final String ACTION_STATUS = "com.example.infinixcamera.STATUS";
    private static final String TAG = "QABDA";
    private static final String CHANNEL = "qabda_gesture";
    private static final int NOTIFICATION_ID = 811;
    private static final int PORT = 8988;

    private HandLandmarker landmarker;
    private ExecutorService transferExecutor;
    private WifiP2pManager wifiManager;
    private WifiP2pManager.Channel wifiChannel;
    private BroadcastReceiver wifiReceiver;
    private boolean receiverMode = false;
    private boolean senderStarted = false;
    private long lastGestureAt = 0;
    private long lastTimestamp = 0;
    private final AtomicBoolean transferBusy = new AtomicBoolean(false);
    private ServerSocket serverSocket;

    @Override public void onCreate() {
        super.onCreate();
        transferExecutor = Executors.newSingleThreadExecutor();
        createNotificationChannel();
        wifiManager = (WifiP2pManager) getSystemService(Context.WIFI_P2P_SERVICE);
        if (wifiManager != null) {
            wifiChannel = wifiManager.initialize(this, getMainLooper(), null);
            registerWifiReceiver();
        }
        initializeHandLandmarker();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification notification = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("قبضة — مشاركة بالإيماءات")
                .setContentText("الكاميرا الأمامية تعمل لاكتشاف القبضة والكف")
                .setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW).build();
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        startFrontCamera();
        broadcastStatus("الخدمة تعمل — اعرض قبضة لإرسال الملف أو كفاً مفتوحاً للاستقبال");
        return START_STICKY;
    }

    private void initializeHandLandmarker() {
        try {
            BaseOptions base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build();
            HandLandmarker.HandLandmarkerOptions options =
                    HandLandmarker.HandLandmarkerOptions.builder()
                            .setBaseOptions(base)
                            .setRunningMode(RunningMode.LIVE_STREAM)
                            .setNumHands(1)
                            .setMinHandDetectionConfidence(0.55f)
                            .setMinHandPresenceConfidence(0.55f)
                            .setMinTrackingConfidence(0.5f)
                            .setResultListener(this::onHandResult)
                            .setErrorListener(error -> broadcastStatus("خطأ التعرف: " + error.getMessage()))
                            .build();
            landmarker = HandLandmarker.createFromOptions(this, options);
        } catch (Exception e) {
            Log.e(TAG, "HandLandmarker init failed", e);
            broadcastStatus("تعذر تحميل نموذج التعرف على اليد: " + e.getMessage());
        }
    }

    private void startFrontCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            broadcastStatus("امنح إذن الكاميرا ثم شغّل الخدمة من داخل التطبيق");
            stopSelf();
            return;
        }
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysis.setAnalyzer(ContextCompat.getMainExecutor(this), this::analyzeFrame);
                provider.unbindAll();
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis);
                broadcastStatus("وجّه الكف نحو الكاميرا الأمامية");
            } catch (Exception e) {
                Log.e(TAG, "Camera start failed", e);
                broadcastStatus("تعذر تشغيل الكاميرا الأمامية: " + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void analyzeFrame(ImageProxy proxy) {
        try {
            if (landmarker == null || proxy.getImage() == null) return;
            MPImage image = new MediaImageBuilder(proxy.getImage())
                    .setRotation(proxy.getImageInfo().getRotationDegrees()).build();
            long timestamp = Math.max(System.currentTimeMillis(), lastTimestamp + 1);
            lastTimestamp = timestamp;
            landmarker.detectAsync(image, timestamp);
        } catch (Exception e) {
            Log.w(TAG, "Frame analysis", e);
        } finally {
            proxy.close();
        }
    }

    private void onHandResult(HandLandmarkerResult result, MPImage input) {
        if (result.landmarks().isEmpty()) return;
        List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark> p =
                result.landmarks().get(0);
        if (p.size() < 21) return;
        int extended = 0;
        int[][] fingers = {{8,6},{12,10},{16,14},{20,18}};
        for (int[] f : fingers) if (p.get(f[0]).y() < p.get(f[1]).y()) extended++;
        float thumbDx = Math.abs(p.get(4).x() - p.get(2).x());
        boolean openPalm = extended >= 4 && thumbDx > 0.06f;
        boolean fist = extended <= 1;
        long now = System.currentTimeMillis();
        if (now - lastGestureAt < 2600) return;
        if (openPalm && !receiverMode) {
            lastGestureAt = now;
            receiverMode = true;
            senderStarted = false;
            broadcastStatus("تم التعرف على كف مفتوح — وضع الاستقبال جاهز");
            startReceiverGroup();
        } else if (fist && !senderStarted) {
            lastGestureAt = now;
            senderStarted = true;
            receiverMode = false;
            broadcastStatus("تم التعرف على قبضة — جارٍ البحث عن هاتف للاستقبال");
            startSending();
        }
    }

    private void startReceiverGroup() {
        if (wifiManager == null || wifiChannel == null) {
            broadcastStatus("خدمة Wi-Fi Direct غير متاحة على هذا الهاتف");
            return;
        }
        if (!hasWifiPermission()) {
            broadcastStatus("يلزم منح إذن الأجهزة القريبة لتفعيل الاستقبال");
            return;
        }
        wifiManager.createGroup(wifiChannel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                broadcastStatus("وضع الاستقبال نشط — قرّب الهاتف المرسل");
                transferExecutor.execute(GestureService.this::receiveFile);
            }
            @Override public void onFailure(int reason) {
                broadcastStatus("تعذر إنشاء مجموعة Wi-Fi Direct (رمز " + reason + ")");
            }
        });
    }

    private void startSending() {
        if (wifiManager == null || wifiChannel == null || !hasWifiPermission()) {
            broadcastStatus("تعذر بدء الإرسال: تحقق من إذن الأجهزة القريبة");
            senderStarted = false;
            return;
        }
        Uri file = getSharedPreferences("qabda", MODE_PRIVATE).getString("selected_uri", null) == null
                ? null : Uri.parse(getSharedPreferences("qabda", MODE_PRIVATE).getString("selected_uri", ""));
        if (file == null) {
            broadcastStatus("اختر ملفاً من زر اختيار الملف قبل إظهار القبضة");
            senderStarted = false;
            return;
        }
        wifiManager.discoverPeers(wifiChannel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                broadcastStatus("جارٍ البحث عن أجهزة قبضة القريبة...");
                wifiManager.requestPeers(wifiChannel, peers -> connectFirstPeer(peers, file));
            }
            @Override public void onFailure(int reason) {
                broadcastStatus("فشل البحث عن الأجهزة (رمز " + reason + ")");
                senderStarted = false;
            }
        });
    }

    private void connectFirstPeer(WifiP2pDeviceList peers, Uri file) {
        if (peers.getDeviceList().isEmpty()) {
            broadcastStatus("لم يُعثر على هاتف استقبال. افتح الكف على الهاتف الآخر أولاً ثم أعد القبضة");
            senderStarted = false;
            return;
        }
        WifiP2pDevice peer = peers.getDeviceList().iterator().next();
        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = peer.deviceAddress;
        wifiManager.connect(wifiChannel, config, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { broadcastStatus("جارٍ الاتصال بـ " + peer.deviceName); }
            @Override public void onFailure(int reason) {
                broadcastStatus("فشل الاتصال بالهاتف الآخر (رمز " + reason + ")");
                senderStarted = false;
            }
        });
        wifiManager.requestConnectionInfo(wifiChannel, info -> {
            if (info.groupFormed) transferExecutor.execute(() -> sendFile(info, file));
        });
    }

    private void sendFile(WifiP2pInfo info, Uri uri) {
        if (!transferBusy.compareAndSet(false, true)) return;
        try {
            Thread.sleep(900);
            String name = "QABDA_file";
            try (android.database.Cursor c = getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Exception ignored) {}
            try (InputStream in = getContentResolver().openInputStream(uri);
                 Socket socket = new Socket()) {
                if (in == null) throw new IllegalStateException("تعذر فتح الملف المختار");
                socket.connect(new InetSocketAddress(info.groupOwnerAddress, PORT), 15000);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                byte[] nameBytes = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                out.writeInt(nameBytes.length); out.write(nameBytes);
                long size = -1;
                try (android.content.res.AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                    if (afd != null) size = afd.getLength();
                } catch (Exception ignored) {}
                out.writeLong(size);
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                out.flush();
                broadcastStatus("اكتمل إرسال الملف بنجاح");
            }
        } catch (Exception e) {
            Log.e(TAG, "send failed", e);
            broadcastStatus("فشل الإرسال: " + e.getMessage());
        } finally { transferBusy.set(false); senderStarted = false; }
    }

    private void receiveFile() {
        if (!transferBusy.compareAndSet(false, true)) return;
        try (ServerSocket server = new ServerSocket(PORT)) {
            serverSocket = server;
            server.setSoTimeout(120000);
            broadcastStatus("بانتظار ملف وارد — اترك الكف مفتوحاً");
            try (Socket socket = server.accept();
                 DataInputStream in = new DataInputStream(socket.getInputStream())) {
                int nameLength = in.readInt();
                if (nameLength < 1 || nameLength > 240) throw new IllegalStateException("اسم ملف غير صالح");
                byte[] nameBytes = new byte[nameLength]; in.readFully(nameBytes);
                String name = new String(nameBytes, java.nio.charset.StandardCharsets.UTF_8)
                        .replaceAll("[^\\p{L}\\p{N}._ -]", "_");
                long size = in.readLong();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                if (Build.VERSION.SDK_INT >= 29) values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/QABDA");
                Uri destination = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (destination == null) throw new IllegalStateException("تعذر إنشاء ملف الوجهة");
                try (OutputStream out = getContentResolver().openOutputStream(destination)) {
                    if (out == null) throw new IllegalStateException("تعذر الكتابة إلى مجلد التنزيلات");
                    byte[] buffer = new byte[64 * 1024];
                    long total = 0;
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n); total += n;
                        if (size > 0 && total > size + 1024) throw new IllegalStateException("حجم بيانات غير متوقع");
                    }
                    out.flush();
                }
                broadcastStatus("تم استقبال الملف وحفظه في التنزيلات / QABDA");
            }
        } catch (Exception e) {
            Log.e(TAG, "receive failed", e);
            broadcastStatus("تعذر الاستقبال: " + e.getMessage());
        } finally { serverSocket = null; transferBusy.set(false); }
    }

    private boolean hasWifiPermission() {
        if (Build.VERSION.SDK_INT >= 33)
            return ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void registerWifiReceiver() {
        wifiReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(intent.getAction())) {
                    if (hasWifiPermission()) wifiManager.requestConnectionInfo(wifiChannel, info -> {
                        if (info.groupFormed && !receiverMode && senderStarted) {
                            Uri file = Uri.parse(getSharedPreferences("qabda", MODE_PRIVATE)
                                    .getString("selected_uri", ""));
                            transferExecutor.execute(() -> sendFile(info, file));
                        }
                    });
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wifiReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(wifiReceiver, filter);
    }

    private void broadcastStatus(String message) {
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        i.putExtra("message", message);
        sendBroadcast(i);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "خدمة قبضة اليد",
                    NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override public void onDestroy() {
        try {
            if (serverSocket != null) serverSocket.close();
            if (wifiReceiver != null) unregisterReceiver(wifiReceiver);
            if (wifiManager != null && wifiChannel != null) wifiManager.removeGroup(wifiChannel, null);
            if (landmarker != null) landmarker.close();
            ProcessCameraProvider.getInstance(this).get().unbindAll();
        } catch (Exception ignored) {}
        if (transferExecutor != null) transferExecutor.shutdownNow();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { super.onBind(intent); return null; }
}
