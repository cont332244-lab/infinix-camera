package com.example.infinixcamera;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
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
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class GestureService extends LifecycleService {
    public static final String ACTION_START = "com.example.infinixcamera.START";
    public static final String ACTION_STOP = "com.example.infinixcamera.STOP";
    public static final String ACTION_STATUS = "com.example.infinixcamera.STATUS";
    private static final String TAG = "QABDA";
    private static final String CHANNEL = "qabda_gesture";
    private static final int NOTIFICATION_ID = 811;
    private HandLandmarker landmarker;
    private ExecutorService analysisExecutor;
    private WifiDirectTransfer transfer;
    private long lastTimestamp = 0, lastGestureAt = 0;
    private boolean receiverMode = false, senderStarted = false;

    @Override public void onCreate() {
        super.onCreate();
        analysisExecutor = Executors.newSingleThreadExecutor();
        transfer = new WifiDirectTransfer(this, this::broadcastStatus);
        createNotificationChannel();
        initializeLandmarker();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        super.onStartCommand(intent, flags, startId);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        NotificationCompat.Builder nb = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("قبضة — مشاركة بالإيماءات")
                .setContentText("الكاميرا الأمامية تكتشف القبضة والكف")
                .setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW);
        if (Build.VERSION.SDK_INT >= 29)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, nb.build(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        else startForeground(NOTIFICATION_ID, nb.build());
        startFrontCamera();
        broadcastStatus("الخدمة تعمل — قبضة للإرسال، وكف مفتوح للاستقبال");
        return START_STICKY;
    }

    private void initializeLandmarker() {
        try {
            HandLandmarker.HandLandmarkerOptions options =
                    HandLandmarker.HandLandmarkerOptions.builder()
                            .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").build())
                            .setRunningMode(RunningMode.LIVE_STREAM).setNumHands(1)
                            .setMinHandDetectionConfidence(0.55f).setMinHandPresenceConfidence(0.55f)
                            .setMinTrackingConfidence(0.5f)
                            .setResultListener(this::onHandResult)
                            .setErrorListener(e -> broadcastStatus("خطأ التعرف: " + e.getMessage())).build();
            landmarker = HandLandmarker.createFromOptions(this, options);
        } catch (Exception e) {
            Log.e(TAG, "MediaPipe init", e);
            broadcastStatus("فشل تحميل نموذج اليد: " + e.getMessage());
        }
    }

    private void startFrontCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            broadcastStatus("إذن الكاميرا غير ممنوح"); stopSelf(); return;
        }
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
                analysis.setAnalyzer(analysisExecutor, this::analyzeFrame);
                provider.unbindAll();
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, analysis);
                broadcastStatus("الكاميرا الأمامية جاهزة — اعرض يدك بوضوح");
            } catch (Exception e) { broadcastStatus("تعذر تشغيل الكاميرا: " + e.getMessage()); }
        }, ContextCompat.getMainExecutor(this));
    }

    private void analyzeFrame(ImageProxy proxy) {
        try {
            if (landmarker == null) return;
            Bitmap bitmap = proxy.toBitmap();
            MPImage image = new BitmapImageBuilder(bitmap).build();
            ImageProcessingOptions rotation = ImageProcessingOptions.builder()
                    .setRotationDegrees(proxy.getImageInfo().getRotationDegrees()).build();
            long ts = SystemClock.uptimeMillis();
            if (ts <= lastTimestamp) ts = lastTimestamp + 1;
            lastTimestamp = ts;
            landmarker.detectAsync(image, rotation, ts);
        } catch (Exception e) { Log.w(TAG, "frame", e); }
        finally { proxy.close(); }
    }

    private void onHandResult(HandLandmarkerResult result, MPImage input) {
        if (result.landmarks().isEmpty()) return;
        List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark> p = result.landmarks().get(0);
        if (p.size() < 21) return;
        int extended = 0;
        int[][] fingers = {{8,6},{12,10},{16,14},{20,18}};
        for (int[] f : fingers) if (p.get(f[0]).y() < p.get(f[1]).y()) extended++;
        boolean openPalm = extended >= 4 && Math.abs(p.get(4).x() - p.get(2).x()) > 0.06f;
        boolean fist = extended <= 1;
        long now = SystemClock.elapsedRealtime();
        if (now - lastGestureAt < 2600) return;
        if (openPalm && !receiverMode) {
            lastGestureAt = now; receiverMode = true; senderStarted = false;
            broadcastStatus("تم التعرف على كف مفتوح — تفعيل الاستقبال");
            transfer.startReceiver();
        } else if (fist && !senderStarted) {
            lastGestureAt = now; senderStarted = true; receiverMode = false;
            broadcastStatus("تم التعرف على قبضة — بدء إرسال الملف المختار");
            transfer.startSender();
            new Handler(Looper.getMainLooper()).postDelayed(() -> senderStarted = false, 7000);
        }
    }

    private void broadcastStatus(String message) {
        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra("message", message); sendBroadcast(i);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "خدمة قبضة اليد", NotificationManager.IMPORTANCE_LOW);
            getSystemService(NotificationManager.class).createNotificationChannel(c);
        }
    }

    @Override public void onDestroy() {
        try {
            if (transfer != null) transfer.close();
            if (landmarker != null) landmarker.close();
            ProcessCameraProvider.getInstance(this).get().unbindAll();
        } catch (Exception ignored) {}
        if (analysisExecutor != null) analysisExecutor.shutdownNow();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { super.onBind(intent); return null; }
}
