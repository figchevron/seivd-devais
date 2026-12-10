package com.fig.collector;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Ultra-thin, zero-dependency Hebrew RTL Activity for collecting 100% of device forensic artifacts
 * (APKs, init scripts, Root/Magisk DB, Device Owner policies, private prefs/DBs, services.jar, logs)
 * and sharing the resulting ZIP directly back to the PC over Bluetooth or USB MTP.
 */
public final class CollectorActivity extends Activity {

    private static final int REQ_STORAGE = 101;

    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView statusTitle;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;
    private Button collectBtn;
    private Button shareFastBtBtn;
    private Button shareFullBtBtn;
    private Button figRootHelperBtn;

    private File lastFastZip;
    private File lastFullZip;
    private volatile boolean running;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        setContentView(buildUi());
        requestStoragePermissionsIfNeeded();

        appendLog("דגם מזוהה: " + Build.MODEL + " (" + Build.DISPLAY + ")");
        appendLog("מצב פעולה: 100% קריאה וגיבוי בלבד — לא משנה ולא מוחק דבר במכשיר.");
        appendLog("לחץ על הכפתור הכחול למעלה להתחלת איסוף מלא.");

        if (getIntent() != null && getIntent().getBooleanExtra("auto_collect", false)) {
            startCollection();
        }
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);

        // Header card
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(roundedRect("#1E293B", dp(12), "#334155"));
        header.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView appTitle = new TextView(this);
        appTitle.setText("כלי איסוף פורנזי מלא — FIG");
        appTitle.setTextColor(Color.parseColor("#F8FAFC"));
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(appTitle);

        statusTitle = new TextView(this);
        statusTitle.setText("מוכן לאיסוף (קריאה בלבד · שומר ב-Download)");
        statusTitle.setTextColor(Color.parseColor("#38BDF8"));
        statusTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusTitle.setPadding(0, dp(4), 0, 0);
        header.addView(statusTitle);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10));
        pbLp.topMargin = dp(8);
        header.addView(progressBar, pbLp);

        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Primary Collect Button
        collectBtn = makeButton("📦 אסוף ושמור הכל עכשיו (APKs + סיסטם + Root)", "#2563EB", "#FFFFFF");
        collectBtn.setOnClickListener(v -> startCollection());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(10);
        root.addView(collectBtn, btnLp);

        // Share buttons row (enabled once ZIPs are ready)
        LinearLayout shareRow = new LinearLayout(this);
        shareRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(8);

        shareFastBtBtn = makeButton("📤 שלח בבלוטוס (מהיר)", "#16A34A", "#FFFFFF");
        shareFastBtBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shareFastBtBtn.setEnabled(false);
        shareFastBtBtn.setAlpha(0.45f);
        shareFastBtBtn.setOnClickListener(v -> shareZipFile(lastFastZip));
        LinearLayout.LayoutParams half1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        half1.leftMargin = dp(4);
        shareRow.addView(shareFastBtBtn, half1);

        shareFullBtBtn = makeButton("📤 שלח הכל (מלא)", "#0D9488", "#FFFFFF");
        shareFullBtBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        shareFullBtBtn.setEnabled(false);
        shareFullBtBtn.setAlpha(0.45f);
        shareFullBtBtn.setOnClickListener(v -> shareZipFile(lastFullZip));
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        half2.rightMargin = dp(4);
        shareRow.addView(shareFullBtBtn, half2);

        root.addView(shareRow, rowLp);

        // Optional FIG root setup helper button (only shown if com.fig.service is installed)
        figRootHelperBtn = makeButton("🔧 עזר: בקש מ-FIG להקים הרשאת Magisk Root", "#334155", "#E2E8F0");
        figRootHelperBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        figRootHelperBtn.setVisibility(RootRunner.isPackageInstalled(this, "com.fig.service") ? View.VISIBLE : View.GONE);
        figRootHelperBtn.setOnClickListener(v -> triggerFigMagiskSetup());
        LinearLayout.LayoutParams helperLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        helperLp.topMargin = dp(6);
        root.addView(figRootHelperBtn, helperLp);

        // Live Console Log ScrollView
        logScroll = new ScrollView(this);
        logScroll.setBackground(roundedRect("#020617", dp(10), "#1E293B"));
        logScroll.setFillViewport(true);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(10);

        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#CBD5E1"));
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);

        root.addView(logScroll, scrollLp);
        return root;
    }

    private Button makeButton(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(11), dp(12), dp(11));
        b.setBackground(roundedRect(bgHex, dp(10), null));
        return b;
    }

    private static GradientDrawable roundedRect(String fillHex, int radiusPx, String strokeHex) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(radiusPx);
        if (strokeHex != null) {
            gd.setStroke(2, Color.parseColor(strokeHex));
        }
        return gd;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void requestStoragePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        Manifest.permission.READ_PHONE_STATE
                }, REQ_STORAGE);
            }
        }
    }

    private void triggerFigMagiskSetup() {
        try {
            Intent clearPenalty = new Intent("com.fig.service.APK_PENALTY");
            clearPenalty.setPackage("com.fig.service");
            clearPenalty.putExtra("active", false);
            sendBroadcast(clearPenalty);

            Intent setup = new Intent("com.fig.service.TEST_MAGISK_SETUP");
            setup.setPackage("com.fig.service");
            sendBroadcast(setup);

            appendLog("נשלחה בקשת TEST_MAGISK_SETUP לשירות FIG — המתן כ-15 שניות לסיום האישור האוטומטי ואז לחץ על 'אסוף ושמור הכל'.");
            Toast.makeText(this, "נשלח ל-FIG — המתן ~15 שניות", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            appendLog("שגיאה בשליחה ל-FIG: " + t.getMessage());
        }
    }

    private void startCollection() {
        if (running) return;
        running = true;
        collectBtn.setEnabled(false);
        collectBtn.setAlpha(0.5f);
        progressBar.setVisibility(View.VISIBLE);
        logView.setText("");
        appendLog("=== מתחיל איסוף נתונים מלא ===");

        new Thread(() -> {
            final ForensicEngine.DumpResult res = ForensicEngine.collectAll(
                    CollectorActivity.this,
                    (step, line) -> main.post(() -> {
                        statusTitle.setText(step);
                        appendLog(line);
                    })
            );
            main.post(() -> onCollectionFinished(res));
        }, "fig-forensic-collector").start();
    }

    private void onCollectionFinished(ForensicEngine.DumpResult res) {
        running = false;
        progressBar.setVisibility(View.GONE);
        collectBtn.setEnabled(true);
        collectBtn.setAlpha(1.0f);

        if (!res.ok) {
            statusTitle.setText("שגיאה באיסוף — ראה פירוט למטה");
            statusTitle.setTextColor(Color.parseColor("#F87171"));
            appendLog("\n❌ " + res.error);
            new AlertDialog.Builder(this)
                    .setTitle("שגיאה באיסוף")
                    .setMessage(res.error)
                    .setPositiveButton("אישור", null)
                    .show();
            return;
        }

        lastFastZip = res.btFastZip;
        lastFullZip = res.fullZip;

        statusTitle.setText("✓ האיסוף נשמר ב-Download! מוכן לשליחה בבלוטוס או העתקה ב-USB");
        statusTitle.setTextColor(Color.parseColor("#4ADE80"));

        if (lastFastZip != null && lastFastZip.isFile()) {
            shareFastBtBtn.setEnabled(true);
            shareFastBtBtn.setAlpha(1.0f);
            shareFastBtBtn.setText("📤 בלוטוס מהיר (" + ForensicEngine.formatSize(lastFastZip.length()) + ")");
        }
        if (lastFullZip != null && lastFullZip.isFile()) {
            shareFullBtBtn.setEnabled(true);
            shareFullBtBtn.setAlpha(1.0f);
            shareFullBtBtn.setText("📤 שלח הכל (" + ForensicEngine.formatSize(lastFullZip.length()) + ")");
        }

        appendLog("\n----------------------------------------");
        appendLog(res.summaryText);
        Toast.makeText(this, "האיסוף הושלם ונשמר ב-Download!", Toast.LENGTH_LONG).show();
    }

    private void shareZipFile(File file) {
        if (file == null || !file.isFile()) {
            Toast.makeText(this, "הקובץ לא נמצא", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Uri uri = DumpFileProvider.uriForFile(file);
            // Prefer Bluetooth directly if user wants Bluetooth, while still offering full chooser
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/zip");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            // Explicitly grant URI read permission to Bluetooth OPP package so it never fails on Android 11
            try {
                grantUriPermission("com.android.bluetooth", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {}

            Intent chooser = Intent.createChooser(send, "בחר בלוטוס לשליחת " + file.getName());
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Throwable t) {
            Toast.makeText(this, "שגיאה בשיתוף: " + t.getMessage(), Toast.LENGTH_LONG).show();
            appendLog("שגיאה בשיתוף: " + t);
        }
    }

    private void appendLog(String msg) {
        logView.append(msg + "\n");
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }
}
