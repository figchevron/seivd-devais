package com.flash.updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class UpdateActivity extends Activity {

    private static final String PREFS = "flash_prefs";
    private static final String KEY_TOKEN = "device_token";

    private TextView tvVersion;
    private TextView tvStatus;
    private ProgressBar progressBar;
    private Button btnAction;
    private Button btnRetryReset;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_update);

        tvVersion = findViewById(R.id.tvVersion);
        tvStatus = findViewById(R.id.tvStatus);
        progressBar = findViewById(R.id.progressBar);
        btnAction = findViewById(R.id.btnAction);
        btnRetryReset = findViewById(R.id.btnRetryReset);

        tvVersion.setText("גרסה נוכחית: " + BuildConfig.VERSION_NAME);
        btnAction.setOnClickListener(v -> checkAndInstallUpdate());
        btnRetryReset.setOnClickListener(v -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_TOKEN).apply();
            checkAndInstallUpdate();
        });
    }

    private void setBusy(boolean busy, String status) {
        runOnUiThread(() -> {
            tvStatus.setText(status);
            progressBar.setVisibility(busy ? View.VISIBLE : View.GONE);
            btnAction.setEnabled(!busy);
            if (btnRetryReset != null) btnRetryReset.setEnabled(!busy);
        });
    }

    private void checkAndInstallUpdate() {
        setBusy(true, "בודק עדכונים מול השרת...");
        executor.execute(() -> {
            try {
                String token = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TOKEN, "");
                if (token.isEmpty()) {
                    setBusy(true, "מצמד מכשיר מול השרת...");
                    String serial = new RegistrationManager(this).getSerial();
                    FlashServerClient.EnrollResult er = FlashServerClient.enroll(
                            FlashServerClient.DEFAULT_SERVER_URL, "", serial, android.os.Build.MODEL);
                    if (er.ok && er.token != null && !er.token.isEmpty()) {
                        token = er.token;
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TOKEN, token).apply();
                    }
                }
                FlashServerClient.TicketResult ticket = null;
                if (token.isEmpty()) {
                    // Unregistered fallback: server allows download-ticket when pairing/enrollment is open
                    setBusy(true, "בודק עדכון ללא צימוד...");
                    ticket = FlashServerClient.requestFirmwareTicket(
                            FlashServerClient.DEFAULT_SERVER_URL, "");
                    if (!ticket.ok) {
                        String errMsg = ticket.error != null && !ticket.error.isEmpty()
                                ? ticket.error : "השרת לא אישר הורדה ללא צימוד";
                        setBusy(false, errMsg);
                        runOnUiThread(() -> new AlertDialog.Builder(this)
                                .setTitle("לא ניתן לעדכן")
                                .setMessage(errMsg)
                                .setPositiveButton("סגור", null)
                                .show());
                        return;
                    }
                } else {
                    FlashServerClient.CheckinResult res = FlashServerClient.checkin(
                            FlashServerClient.DEFAULT_SERVER_URL,
                            token,
                            BuildConfig.VERSION_NAME
                    );
                    if (!res.ok && res.httpStatus == 401) {
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_TOKEN).apply();
                        token = "";
                        setBusy(true, "מצמד מכשיר מחדש מול השרת...");
                        String serial = new RegistrationManager(this).getSerial();
                        FlashServerClient.EnrollResult er = FlashServerClient.enroll(
                                FlashServerClient.DEFAULT_SERVER_URL, "", serial, android.os.Build.MODEL);
                        if (er.ok && er.token != null && !er.token.isEmpty()) {
                            token = er.token;
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TOKEN, token).apply();
                            res = FlashServerClient.checkin(
                                    FlashServerClient.DEFAULT_SERVER_URL,
                                    token,
                                    BuildConfig.VERSION_NAME
                            );
                        }
                    }
                    if (!res.ok) {
                        if (token.isEmpty()) {
                            setBusy(true, "בודק עדכון ללא צימוד...");
                            ticket = FlashServerClient.requestFirmwareTicket(
                                    FlashServerClient.DEFAULT_SERVER_URL, "");
                            if (!ticket.ok) {
                                String errMsg = ticket.error != null && !ticket.error.isEmpty()
                                        ? ticket.error : "השרת לא אישר הורדה ללא צימוד";
                                setBusy(false, errMsg);
                                runOnUiThread(() -> new AlertDialog.Builder(this)
                                        .setTitle("לא ניתן לעדכן")
                                        .setMessage(errMsg)
                                        .setPositiveButton("סגור", null)
                                        .show());
                                return;
                            }
                        } else {
                            android.util.Log.e("FlashUpdater", "checkin failed http=" + res.httpStatus + " err=" + res.error);
                            String errMsg = "שגיאת שרת (" + res.httpStatus + "): " + res.error;
                            setBusy(false, errMsg);
                            runOnUiThread(() -> new AlertDialog.Builder(this)
                                    .setTitle("לא ניתן לעדכן")
                                    .setMessage(errMsg)
                                    .setPositiveButton("סגור", null)
                                    .show());
                            return;
                        }
                    } else {
                        if (res.upToDate) {
                            setBusy(false, "האפליקציה מעודכנת (" + BuildConfig.VERSION_NAME + ")");
                            return;
                        }
                        setBusy(true, "נמצאה גרסה " + res.targetVersion + " — מוריד...");
                        ticket = FlashServerClient.requestFirmwareTicket(
                                FlashServerClient.DEFAULT_SERVER_URL, token);
                        if (!ticket.ok) {
                            setBusy(false, "שגיאה בקבלת כרטיס הורדה: " + ticket.error);
                            return;
                        }
                    }
                }
                if (ticket == null || !ticket.ok) {
                    setBusy(false, "שגיאה בקבלת כרטיס הורדה");
                    return;
                }

                File apkFile = new File(getCacheDir(), "flash-update.apk");
                FlashServerClient.downloadAppApk(
                        FlashServerClient.DEFAULT_SERVER_URL, token,
                        ticket.urlPath, ticket.size, ticket.sha256, apkFile, null);

                setBusy(true, "מתקין עדכון...");
                installApkSilently(apkFile);
                setBusy(false, "ההתקנה נשלחה למערכת");
            } catch (Exception e) {
                setBusy(false, "שגיאה: " + e.getMessage());
            }
        });
    }

    private void installApkSilently(File apkFile) throws Exception {
        PackageInstaller pi = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int sessionId = pi.createSession(params);
        try (PackageInstaller.Session session = pi.openSession(sessionId);
             InputStream in = new FileInputStream(apkFile);
             OutputStream out = session.openWrite("flash_update", 0, apkFile.length())) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            session.fsync(out);
            out.close();
            Intent intent = new Intent(this, InstallResultReceiver.class);
            PendingIntent piIntent = PendingIntent.getBroadcast(
                    this, sessionId, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            session.commit(piIntent.getIntentSender());
        }
    }
}
