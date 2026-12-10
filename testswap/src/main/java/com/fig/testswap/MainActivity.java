package com.fig.testswap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {

    private static final String FIG_SERVICE_PKG = "com.fig.service";
    private static final String NEW_FLASH_ASSET = "flash-new.apk";
    private static final String SCRIPT_ASSET = "swap_steps.sh";
    private static final String PREFS_NAME = "testswap_flow";
    private static final String KEY_PHASE2 = "disabled_phase2_pending";
    private static final String RESULT_ACTION = "com.fig.yanes.CMD_DONE";

    private static final String[] SU_PATHS = {
            "/debug_ramdisk/su", "su", "/system/xbin/su", "/system/bin/su", "/sbin/su"
    };

    private TextView statusBar;
    private TextView outputView;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BroadcastReceiver bridgeReceiver;
    private String pendingRid;
    private BridgeCallback pendingBridgeCallback;
    private boolean bridgeResultArrived;

    private interface BridgeCallback {
        void onDone(boolean ok, String output);
    }

    private static final class SuResult {
        final int exitCode;
        final String output;

        SuResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusBar = findViewById(R.id.status_bar);
        outputView = findViewById(R.id.output_view);

        findViewById(R.id.start_btn).setOnClickListener(v -> confirmAndStart(false));
        findViewById(R.id.disabled_flash_btn).setOnClickListener(v -> confirmAndStart(true));
        findViewById(R.id.reboot_btn).setOnClickListener(v -> confirmReboot());

        if (isPhase2Pending()) {
            statusBar.setText("ממשיך לשלב 3 (התקנת הפלאש החדש לאחר אתחול)…");
            outputView.setText("המכשיר הופעל מחדש. ממשיך אוטומטית לשלב 3 (צריבת ה-Flash החדש)...\n");
            startPhase2Flow();
        } else {
            statusBar.setText("מוכן לבדיקה · בחר מסלול");
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (bridgeReceiver != null) {
            try {
                unregisterReceiver(bridgeReceiver);
            } catch (Exception ignored) {
            }
            bridgeReceiver = null;
        }
    }

    private boolean isPhase2Pending() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(KEY_PHASE2, false);
    }

    private void setPhase2Pending(boolean pending) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(KEY_PHASE2, pending).commit();
    }

    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("אתחול מכשיר")
                .setMessage("האם לאתחל את המכשיר כעת?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("אתחל", (d, w) -> triggerRebootAsync())
                .show();
    }

    private void triggerRebootAsync() {
        statusBar.setText("מאתחל את המכשיר…");
        new Thread(() -> {
            File script = extractScriptAsset();
            if (script != null) {
                execSu("sh \"" + script.getAbsolutePath() + "\" reboot_now");
            } else {
                execSu("sync; svc power reboot || reboot");
            }
        }).start();
    }

    private void confirmAndStart(boolean disabledMode) {
        if (disabledMode && isPhase2Pending()) {
            startPhase2Flow();
            return;
        }
        String title = disabledMode
                ? "פלאש מושבת (שלבים 1+2 ← אתחול ← שלב 3)"
                : "הפעלת 3 השלבים (פלאש פעיל)";
        String msg = disabledMode
                ? "האפליקציה תבצע:\n"
                  + "1. הסרת סייר הקבצים המובנה (com.fig.filemanager) מהסיסטם.\n"
                  + "2. העתקת ה-Flash הקיים לגיבוי בתיקיית ההורדות (/sdcard/Download/FlashUpdater_existing_backup.apk).\n"
                  + "3. ניקוי ה-Flash הישן, אתחול אוטומטי, ולאחר האתחול — התקנת ה-Flash החדש המתעדכן.\n\nלהמשיך?"
                : "האפליקציה תבצע לפי הסדר:\n"
                  + "1. הסרת סייר הקבצים המובנה (com.fig.filemanager) מהסיסטם.\n"
                  + "2. העתקת ה-Flash הקיים לגיבוי בתיקיית ההורדות (/sdcard/Download/FlashUpdater_existing_backup.apk).\n"
                  + "3. הסרת ה-Flash הישן והתקנת ה-Flash החדש המתעדכן.\n\nלהמשיך?";
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("התחל", (d, w) -> startFlow(disabledMode))
                .show();
    }

    private void startFlow(boolean disabledMode) {
        statusBar.setText("מכין קבצי התקנה פנימיים…");
        outputView.setText("מכין ומאמת קבצים לפני תחילת השינויים...\n");

        final File scriptFile = extractScriptAsset();
        final File apkFile = extractBinaryAsset(NEW_FLASH_ASSET);
        if (scriptFile == null || !scriptFile.isFile()) {
            statusBar.setText("שגיאה: חילוץ סקריפט ההתקנה נכשל");
            toast("שגיאה בחילוץ swap_steps.sh");
            return;
        }
        if (apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
            statusBar.setText("שגיאה: חילוץ ה-Flash החדש נכשל");
            toast("שגיאה: flash-new.apk לא נמצא או ריק");
            return;
        }

        final String scriptPath = scriptFile.getAbsolutePath();
        final String apkPath = apkFile.getAbsolutePath();
        final long expectedBytes = apkFile.length();

        ensurePrivilegedAccess("הכנה", () -> runMainSteps(disabledMode, scriptPath, apkPath, expectedBytes));
    }

    private void startPhase2Flow() {
        final File scriptFile = extractScriptAsset();
        final File apkFile = extractBinaryAsset(NEW_FLASH_ASSET);
        if (scriptFile == null || apkFile == null || apkFile.length() <= 0) {
            statusBar.setText("שגיאה בחילוץ קבצים בשלב 3");
            return;
        }
        final String scriptPath = scriptFile.getAbsolutePath();
        final String apkPath = apkFile.getAbsolutePath();
        final long expectedBytes = apkFile.length();

        ensurePrivilegedAccess("שלב 3 (לאחר אתחול)", () -> runPhase2Steps(scriptPath, apkPath, expectedBytes));
    }

    private void runMainSteps(boolean disabledMode, String scriptPath, String apkPath, long expectedBytes) {
        StringBuilder report = new StringBuilder();
        try {
            appendLog("מאמת הרשאות מערכת ומגבה הגדרות מדיניות…", "=== הכנה: אימות הרשאות וגיבוי קבצי מדיניות ===");
            SuResult r0 = runScriptStep(scriptPath, "verify_and_backup_policy", null, null);
            report.append(r0.output).append('\n');
            appendOutputOnly(r0.output);
            if (r0.exitCode != 0) {
                failStep("שגיאה באימות הרשאות", "אין גישת מערכת מתאימה. לא בוצעו שינויים.", report);
                return;
            }

            appendLog("שלב 1/3: מסיר מהסיסטם את סייר הקבצים המובנה…", "\n=== שלב 1: הסרת סייר הקבצים המובנה (com.fig.filemanager) ===");
            SuResult r1 = runScriptStep(scriptPath, "step1_remove_filemanager", null, null);
            report.append(r1.output).append('\n');
            appendOutputOnly(r1.output);
            if (r1.exitCode != 0) {
                failStep("שגיאה בשלב 1: הסרת סייר הקבצים נכשלה", "לא ניתן היה להסיר את סייר הקבצים מהסיסטם.", report);
                return;
            }

            appendLog("שלב 2/3: מעתיק את ה-Flash הקיים לתיקיית ההורדות…", "\n=== שלב 2: העתקת ה-Flash הקיים לתיקיית ההורדות ===");
            SuResult r2 = runScriptStep(scriptPath, "step2_backup_flash", null, null);
            report.append(r2.output).append('\n');
            appendOutputOnly(r2.output);
            if (r2.exitCode != 0 || !r2.output.contains("BACKUP_OK:")) {
                failStep("שגיאה בשלב 2: גיבוי ה-Flash הקיים נכשל",
                        "גיבוי ה-Flash הקיים לתיקיית ההורדות נכשל — התהליך נעצר לפני מחיקת ה-Flash הקיים!", report);
                return;
            }

            appendLog("שלב 3/3 (חלק א'): מסיר את ה-Flash הישן ומשחרר חסימות…", "\n=== שלב 3א: הסרת ה-Flash הישן ===");
            SuResult r3a = runScriptStep(scriptPath, "step3a_remove_old_flash",
                    disabledMode ? "clear_owner" : "keep", null);
            report.append(r3a.output).append('\n');
            appendOutputOnly(r3a.output);
            if (r3a.exitCode != 0) {
                failStep("שגיאה בשלב 3: הסרת ה-Flash הישן נכשלה", "מחיקת ה-Flash הישן נכשלה.", report);
                return;
            }

            if (disabledMode) {
                setPhase2Pending(true);
                appendLog("שלבים 1+2 והניקוי הושלמו — מאתחל להשלמת שלב 3…",
                        "\n=== מאתחל את המכשיר; שלב 3 יושלם אוטומטית עם הדלקת המכשיר ===");
                SystemClock.sleep(1800);
                runScriptStep(scriptPath, "reboot_now", null, null);
                return;
            }

            completeNewFlashInstall(scriptPath, apkPath, expectedBytes, report, false);
        } catch (Exception e) {
            failStep("שגיאה לא צפויה", e.getMessage(), report);
        }
    }

    private void runPhase2Steps(String scriptPath, String apkPath, long expectedBytes) {
        StringBuilder report = new StringBuilder();
        try {
            completeNewFlashInstall(scriptPath, apkPath, expectedBytes, report, true);
        } catch (Exception e) {
            failStep("שגיאה לא צפויה בשלב 3", e.getMessage(), report);
        }
    }

    private void completeNewFlashInstall(
            String scriptPath,
            String apkPath,
            long expectedBytes,
            StringBuilder report,
            boolean fromPhase2) {
        appendLog("שלב 3/3: מתקין את ה-Flash החדש המתעדכן ומגדיר מנהל מכשיר…",
                "\n=== שלב 3ב: צריבת ה-Flash החדש המתעדכן (/system/app/FlashUpdater) ===");
        SuResult r3b = runScriptStep(scriptPath, "step3b_install_new_flash", apkPath, String.valueOf(expectedBytes));
        report.append(r3b.output).append('\n');
        appendOutputOnly(r3b.output);
        if (r3b.exitCode != 0) {
            failStep("שגיאה בשלב 3: התקנת ה-Flash החדש נכשלה", "צריבת או הגדרת ה-Flash החדש נכשלה.", report);
            return;
        }

        if (fromPhase2) {
            setPhase2Pending(false);
        }

        final String summary = "כל 3 השלבים הסתיימו בהצלחה!\n"
                + "• סייר הקבצים המובנה הוסר מ-/system\n"
                + "• ה-Flash הקיים נשמר ב: /sdcard/Download/FlashUpdater_existing_backup.apk\n"
                + "• ה-Flash החדש המתעדכן נצרב ב-/system/app/FlashUpdater\n\n"
                + "יש לבצע הפעלה מחדש (אתחול) כעת לטעינת ה-Flash החדש.";

        main.post(() -> {
            statusBar.setText("הושלם בהצלחה ✓ · אתחל את המכשיר");
            outputView.append("\n" + summary + "\n");
            new AlertDialog.Builder(this)
                    .setTitle("ההתקנה הושלמה בהצלחה")
                    .setMessage(summary)
                    .setNegativeButton("סגור (אאתחל ידנית)", null)
                    .setPositiveButton("אתחל מכשיר עכשיו", (d, w) -> triggerRebootAsync())
                    .show();
        });
    }

    private SuResult runScriptStep(String scriptPath, String action, String arg1, String arg2) {
        StringBuilder cmd = new StringBuilder("sh \"").append(scriptPath).append("\" ").append(action);
        if (arg1 != null) {
            cmd.append(" \"").append(arg1).append("\"");
        }
        if (arg2 != null) {
            cmd.append(" \"").append(arg2).append("\"");
        }
        return execSu(cmd.toString());
    }

    private void ensurePrivilegedAccess(String stepLabel, Runnable onReady) {
        appendLog(stepLabel + ": בודק הרשאות מערכת…", "בודק גישת מערכת ישירה...");
        new Thread(() -> {
            SuResult check = execSu("id -u");
            if (check.exitCode == 0 && "0".equals(check.output.trim())) {
                appendOutputOnly("גישת מערכת אומתה (uid=0).");
                onReady.run();
                return;
            }
            if (!isPackageInstalled(FIG_SERVICE_PKG)) {
                main.post(() -> {
                    String msg = "לא התקבלה הרשאת Magisk ישירה (rc=" + check.exitCode + "), ושירות המערכת "
                            + FIG_SERVICE_PKG + " אינו מותקן.\nאשר את הבקשה בחלונית Magisk ונסה שוב.\n\n"
                            + check.output;
                    statusBar.setText("שגיאה: נדרש אישור Magisk");
                    outputView.append("\n" + msg + "\n");
                    showErrorDialog("נדרש אישור הרשאה", msg);
                });
                return;
            }
            main.post(() -> requestPolicyViaSystemService((ok, out) -> {
                if (!ok) {
                    statusBar.setText("שגיאה בקבלת הרשאה");
                    showErrorDialog("שגיאה בקבלת הרשאה", "לא התקבל אישור משירות המערכת.\n\n" + out);
                    return;
                }
                new Thread(onReady).start();
            }));
        }).start();
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void requestPolicyViaSystemService(BridgeCallback cb) {
        registerBridgeReceiver();
        final String selfPkg = getPackageName();
        final String rid = UUID.randomUUID().toString();
        this.pendingRid = rid;
        this.pendingBridgeCallback = cb;
        this.bridgeResultArrived = false;

        statusBar.setText("מבקש רישום הרשאה עבור " + selfPkg + "…");

        String grantCmd =
                "U=$(dumpsys package " + selfPkg + " | grep -m1 userId= | sed 's/.*userId=//' | tr -d ' \\r\\n'); " +
                "if [ -z \"$U\" ]; then echo 'ABORT: UID not found'; exit 2; fi; " +
                "M=''; for P in /debug_ramdisk/magisk /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do " +
                "  [ -x \"$P\" ] && M=\"$P\" && break; done; " +
                "[ -z \"$M\" ] && command -v magisk >/dev/null 2>&1 && M=magisk; " +
                "if [ -z \"$M\" ]; then echo 'ABORT: magisk not found'; exit 3; fi; " +
                "\"$M\" --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($U,2,0,1,1)\" 2>&1; " +
                "echo 'policy_granted'";

        String wrapped = "T=/data/local/tmp/tsw_" + rid + "\n"
                + "{ ( " + grantCmd + " ; ) ; } > \"$T\" 2>&1\n"
                + "RC=$?\n"
                + "echo \"__RC__:$RC\" >> \"$T\"\n"
                + "D=$(head -c 30000 \"$T\" | base64 | tr -d '\\n')\n"
                + "am broadcast -a " + RESULT_ACTION + " --es rid \"" + rid + "\" --es d \"$D\" -p " + selfPkg + " >/dev/null 2>&1\n"
                + "rm -f \"$T\" 2>/dev/null\n";

        Intent i = new Intent("com.fig.service.DEV_ROOT");
        i.setPackage(FIG_SERVICE_PKG);
        i.putExtra("s", "fig2024dev");
        i.putExtra("c", wrapped);
        getApplicationContext().sendBroadcast(i);

        main.postDelayed(() -> {
            if (!bridgeResultArrived && rid.equals(pendingRid)) {
                BridgeCallback pending = pendingBridgeCallback;
                pendingBridgeCallback = null;
                if (pending != null) {
                    pending.onDone(false, "תם הזמן להמתנה לתשובה משירות המערכת.");
                }
            }
        }, 25_000L);
    }

    private void registerBridgeReceiver() {
        if (bridgeReceiver != null) return;
        bridgeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String rid = intent.getStringExtra("rid");
                if (rid == null || !rid.equals(pendingRid)) return;
                bridgeResultArrived = true;
                String b64 = intent.getStringExtra("d");
                String decoded;
                try {
                    byte[] raw = Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT);
                    decoded = new String(raw, StandardCharsets.UTF_8);
                } catch (Exception e) {
                    decoded = b64 == null ? "" : b64;
                }
                final String out = decoded;
                main.post(() -> {
                    BridgeCallback cb = pendingBridgeCallback;
                    pendingBridgeCallback = null;
                    if (cb != null) {
                        boolean ok = out.contains("__RC__:0") && !out.contains("ABORT:");
                        cb.onDone(ok, out);
                    }
                });
            }
        };
        IntentFilter filter = new IntentFilter(RESULT_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(bridgeReceiver, filter, RECEIVER_EXPORTED);
        } else {
            registerReceiver(bridgeReceiver, filter);
        }
    }

    private SuResult execSu(String cmd) {
        for (String su : SU_PATHS) {
            StringBuilder sb = new StringBuilder();
            try {
                Process p = new ProcessBuilder(su, "-c", cmd)
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                }
                int rc = p.waitFor();
                return new SuResult(rc, sb.toString());
            } catch (IOException ignored) {
            } catch (Exception e) {
                return new SuResult(-1, "Exception (" + su + "): " + e.getMessage() + "\n" + sb);
            }
        }
        return new SuResult(-1, "su binary not found");
    }

    private File extractScriptAsset() {
        File dir = getFilesDir();
        File dst = new File(dir, SCRIPT_ASSET);
        try (InputStream in = getAssets().open(SCRIPT_ASSET);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            String normalized = new String(bos.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            try (FileOutputStream out = new FileOutputStream(dst)) {
                out.write(normalized.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            try { dir.setExecutable(true, false); } catch (Exception ignored) {}
            try { dst.setReadable(true, false); } catch (Exception ignored) {}
            return dst;
        } catch (Exception e) {
            return null;
        }
    }

    private File extractBinaryAsset(String assetName) {
        File dir = getFilesDir();
        File dst = new File(dir, assetName);
        try (InputStream in = getAssets().open(assetName);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            try { dir.setExecutable(true, false); } catch (Exception ignored) {}
            try { dst.setReadable(true, false); } catch (Exception ignored) {}
            return dst;
        } catch (Exception e) {
            return null;
        }
    }

    private void appendLog(String status, String logLine) {
        main.post(() -> {
            statusBar.setText(status);
            outputView.append(logLine + "\n");
        });
    }

    private void appendOutputOnly(String text) {
        if (text == null || text.isEmpty()) return;
        main.post(() -> outputView.append(text.endsWith("\n") ? text : (text + "\n")));
    }

    private void failStep(String status, String msg, StringBuilder report) {
        main.post(() -> {
            statusBar.setText(status);
            showErrorDialog(status, msg + "\n\n--- פלט ---\n" + report);
        });
    }

    private void showErrorDialog(String title, String message) {
        String dlg = message.length() > 6000 ? message.substring(0, 6000) + "…" : message;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(dlg)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
