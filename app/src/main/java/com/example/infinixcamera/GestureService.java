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
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions;
import android.graphics.Bitmap;
import android.os.SystemClock;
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
    private ExecutorService analysisExecutor;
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
        analysisExecutor = Executors.newSingleThreadExecutor();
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
                analysis.setAnalyzer(analysisExecutor, this::analyzeFrame);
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
            if (landmarker == null) return;
            Bitmap bitmap = proxy.toBitmap();
            MPImage image = new BitmapImageBuilder(bitmap).build();
            ImageProcessingOptions processing = ImageProcessingOptions.builder()
                    .setRotationDegrees(proxy.getImageInfo().getRotationDegrees()).build();
            long timestamp = SystemClock.uptimeMillis();
            if (timestamp <= lastTimestamp) timestamp = lastTimestamp + 1;
            lastTimestamp = timestamp;
            landmarker.detectAsync(image, processing, timestamp);
        } catch (Exception e) {
            Log.w(TAG, "Frame analysis", e);
        } finally {
            proxy.close();
        }
    }

