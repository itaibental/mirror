package com.phonemirror;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

public class MainActivity extends Activity {
    private static final int REQUEST_CAPTURE = 1;
    private TextView state;
    private String hostId, secret;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            hostId = saved.getString("host");
            secret = saved.getString("secret");
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setFitsSystemWindows(true);
        layout.setPadding(48, 48, 48, 48);

        state = new TextView(this);
        state.setTextSize(16);
        state.setGravity(Gravity.CENTER);
        layout.addView(state);
        button(layout, "סריקת QR", v -> scan());
        button(layout, "הפעלת שליטה מהמחשב (נגישות)",
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        button(layout, "פרטי האפליקציה (להגדרות מוגבלות)",
                v -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))));
        button(layout, "הפסקת שיקוף", v -> stopService(new Intent(this, MirrorService.class)));
        setContentView(layout);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
    }

    private void button(LinearLayout layout, String text, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(onClick);
        layout.addView(b);
    }

    @Override
    protected void onResume() {
        super.onResume();
        state.setText(ControlService.instance != null
                ? "שליטה מהמחשב: פעילה"
                : "שליטה מהמחשב: כבויה (אפשר לצפות בלבד)");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("host", hostId);
        out.putString("secret", secret);
    }

    private void scan() {
        new IntentIntegrator(this)
                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("כוונו אל הקוד שעל מסך המחשב")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
                .initiateScan();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == REQUEST_CAPTURE) {
            if (result == RESULT_OK && data != null && hostId != null) {
                startForegroundService(new Intent(this, MirrorService.class)
                        .putExtra("result", data)
                        .putExtra("host", hostId)
                        .putExtra("secret", secret));
                moveTaskToBack(true);
            }
            return;
        }
        IntentResult scanned = IntentIntegrator.parseActivityResult(request, result, data);
        if (scanned == null || scanned.getContents() == null) return;
        String[] parts = scanned.getContents().split(":");
        if (parts.length != 4 || !parts[0].equals("pmirror") || !parts[1].equals("1")
                || !parts[2].matches("[A-Za-z0-9-]{5,64}") || !parts[3].matches("[A-Za-z0-9_-]{43}")) {
            Toast.makeText(this, "זה לא קוד של שיקוף טלפון", Toast.LENGTH_LONG).show();
            return;
        }
        hostId = parts[2];
        secret = parts[3];
        new AlertDialog.Builder(this)
                .setTitle("לחבר את המחשב?")
                .setMessage("מי שמציג את הקוד יראה את כל המסך, ואם השליטה פעילה גם יוכל להפעיל את הטלפון. "
                        + "המשיכו רק אם הקוד מופיע על המחשב שלכם.")
                .setNegativeButton("ביטול", null)
                .setPositiveButton("חיבור", (d, w) -> {
                    stopService(new Intent(this, MirrorService.class));
                    MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
                    // On Android 14+ ask for the whole screen, not a single app.
                    startActivityForResult(Build.VERSION.SDK_INT >= 34
                            ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                            : manager.createScreenCaptureIntent(), REQUEST_CAPTURE);
                })
                .show();
    }
}
