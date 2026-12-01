package com.example.infinixcamera;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.graphics.Color;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

public class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 81;
    private static final int PICK_FILE = 82;
    private TextView status;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (GestureService.ACTION_STATUS.equals(intent.getAction()) && status != null)
                status.setText(intent.getStringExtra("message"));
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        registerStatusReceiver();
        requestNeededPermissions();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 32, 24, 28);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(Color.rgb(8, 16, 29));

        TextView logo = new TextView(this);
        logo.setText("Q A B D A");
        logo.setTextColor(Color.rgb(75, 205, 255));
        logo.setTextSize(34);
        logo.setGravity(Gravity.CENTER);
        logo.setPadding(0, 24, 0, 4);
        root.addView(logo, new LinearLayout.LayoutParams(-1, -2));

        TextView subtitle = new TextView(this);
        subtitle.setText("مشاركة الملفات بإيماءات اليد");
        subtitle.setTextColor(Color.WHITE);
        subtitle.setTextSize(19);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 4, 0, 24);
        root.addView(subtitle);

        status = new TextView(this);
        status.setText("اختر ملفاً للإرسال، ثم شغّل مراقبة الإيماءات.");
        status.setTextColor(Color.rgb(180, 220, 240));
        status.setTextSize(15);
        status.setGravity(Gravity.CENTER);
        status.setPadding(12, 18, 12, 18);
        status.setBackgroundColor(Color.rgb(19, 35, 54));
        root.addView(status, new LinearLayout.LayoutParams(-1, -2));

        Button choose = makeButton("اختيار ملف للإرسال");
        choose.setOnClickListener(v -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.setType("*/*");
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(pick, PICK_FILE);
        });
        root.addView(choose, buttonParams());

        Button start = makeButton("تشغيل مراقبة القبضة والكف");
        start.setOnClickListener(v -> {
            if (!allPermissionsGranted()) {
                requestNeededPermissions();
                Toast.makeText(this, "امنح الأذونات المطلوبة أولاً", Toast.LENGTH_LONG).show();
                return;
            }
            Intent service = new Intent(this, GestureService.class).setAction(GestureService.ACTION_START);
            ContextCompat.startForegroundService(this, service);
            status.setText("جارٍ تشغيل خدمة الكاميرا والتعرف على اليد...");
        });
        root.addView(start, buttonParams());

        Button stop = makeButton("إيقاف الخدمة");
        stop.setOnClickListener(v -> {
            Intent service = new Intent(this, GestureService.class).setAction(GestureService.ACTION_STOP);
            startService(service);
            status.setText("تم طلب إيقاف مراقبة الإيماءات");
        });
        root.addView(stop, buttonParams());

        TextView help = new TextView(this);
        help.setText("الإرسال: اختر الملف ثم أظهر قبضة اليد أمام الكاميرا.\nالاستقبال: شغّل الخدمة على الهاتف الآخر ثم افتح راحة اليد.\nتُحفظ الملفات المستقبلة في مجلد التنزيلات / QABDA.\nتعمل المراقبة بإشعار ظاهر لأن أندرويد لا يسمح بتشغيل الكاميرا خفية.");
        help.setTextColor(Color.LTGRAY);
        help.setTextSize(13);
        help.setGravity(Gravity.CENTER);
        help.setPadding(4, 26, 4, 4);
        root.addView(help, new LinearLayout.LayoutParams(-1, -2));

        setContentView(root);
    }

    private Button makeButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(0, 135, 190)));
        return b;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(0, 12, 0, 0);
        return p;
    }

    private void registerStatusReceiver() {
        IntentFilter f = new IntentFilter(GestureService.ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(statusReceiver, f);
        receiverRegistered = true;
    }

    private boolean allPermissionsGranted() {
        boolean camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        boolean wifi;
        if (Build.VERSION.SDK_INT >= 33)
            wifi = ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        else
            wifi = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        return camera && wifi;
    }

    private void requestNeededPermissions() {
        java.util.ArrayList<String> permissions = new java.util.ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!permissions.isEmpty()) ActivityCompat.requestPermissions(this, permissions.toArray(new String[0]), REQUEST_PERMISSIONS);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                getSharedPreferences("qabda", MODE_PRIVATE).edit().putString("selected_uri", uri.toString()).apply();
                status.setText("تم اختيار الملف. أظهر قبضة اليد لبدء الإرسال.");
            } catch (Exception e) {
                Toast.makeText(this, "تعذر حفظ صلاحية الملف: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override protected void onDestroy() {
        if (receiverRegistered) unregisterReceiver(statusReceiver);
        super.onDestroy();
    }
}
