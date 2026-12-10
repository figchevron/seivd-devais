package com.fig.gateopener;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Process;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Tiny (~20-30 KB) auto-running gate-opener for non-reset FIG-H52 devices.
 * Immediately on launch:
 *  1. Acquires root (direct su or com.fig.service.DEV_ROOT).
 *  2. Stops & disables com.fig.filemanager and deletes installer APKs from Download/bluetooth.
 *  3. Remounts /system rw and removes com.fig.filemanager, old com.flash.updater ("חברון התקנות"),
 *     and soundcore.apk, plus clears device_owner_2.xml, users/0.xml restrictions, and package-restrictions.
 *  4. Enables ADB (persist.fig.adb.disabled=0, adb_enabled=1, mtp,adb) and grants uid=2000 su in Magisk.
 *  5. Reboots into ADB+Root-ready state for the parallel PC provisioning script.
 */
public final class GateOpenerActivity extends Activity {

    private static final String FIG_PKG = "com.fig.service";
    private static final String ACTION_DEV_ROOT = "com.fig.service.DEV_ROOT";
    private static final String ACTION_EXEC_ROOT = "com.fig.service.EXEC_ROOT_CMD";
    private static final String DEV_TOKEN = "fig2024dev";
    private static final String[] SU_CANDIDATES = {
            "/debug_ramdisk/su", "/system/xbin/su", "su", "/system/bin/su"
    };

    private TextView statusView;
    private TextView logView;
    private volatile boolean started;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        if (!started) {
            started = true;
            new Thread(this::runGateOpener, "GateOpenerThread").start();
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F172A"));
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);

        statusView = new TextView(this);
        statusView.setText("כלי עזר — מריץ אוטומטית...");
        statusView.setTextColor(Color.parseColor("#38BDF8"));
        statusView.setTextSize(18f);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, 0, 0, dp(12));
        root.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#E2E8F0"));
        logView.setTextSize(12f);
        logView.setText("מתחיל תהליך הכנת תחזוקה אוטומטי...\n");
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void setStatus(final String text, final int color) {
        runOnUiThread(() -> {
            statusView.setText(text);
            statusView.setTextColor(color);
        });
    }

    private void log(final String line) {
        runOnUiThread(() -> logView.append(line + "\n"));
    }

    private void runGateOpener() {
        try {
            String suPath = findWorkingSu(false);
            boolean useMm = false;

            if (suPath != null) {
                if (testSu(suPath, true)) {
                    useMm = true;
                }
                log("✓ Root ישיר פעיל: " + suPath + (useMm ? " -mm" : ""));
            } else if (isPackageInstalled(FIG_PKG)) {
                log("מבקש גישת Root דרך גשר com.fig.service...");
                grantSelfViaFigBridge();
                for (int i = 0; i < 12; i++) {
                    Thread.sleep(500);
                    suPath = findWorkingSu(false);
                    if (suPath != null) {
                        useMm = testSu(suPath, true);
                        log("✓ Root אושר ע\"י גשר FIG (" + suPath + (useMm ? " -mm" : "") + ")");
                        break;
                    }
                }
            }

            File targetFlash = null;
            long targetSize = 0L;
            Intent launchIntent = getIntent();
            String extSrc = launchIntent != null ? launchIntent.getStringExtra("flash_src") : null;
            if (extSrc != null && !extSrc.isEmpty()) {
                File extFile = new File(extSrc);
                if (extFile.exists() && extFile.length() > 0) {
                    long reqSize = launchIntent.getLongExtra("flash_size", 0L);
                    if (reqSize <= 0 || extFile.length() == reqSize) {
                        targetFlash = extFile;
                        targetSize = extFile.length();
                        log("✓ משתמש בקובץ Flash חיצוני מהמחשב: " + extSrc + " (" + targetSize + " bytes)");
                    }
                }
            }
            if (targetFlash == null) {
                targetFlash = extractFlashAsset();
                targetSize = targetFlash != null ? targetFlash.length() : 0L;
            }
            if (targetFlash == null || targetSize <= 0) {
                setStatus("שגיאה: flash-new.apk חסר", Color.parseColor("#F87171"));
                return;
            }
            String gateScript = buildGateScript(targetFlash.getAbsolutePath(), targetSize);

            if (suPath != null) {
                setStatus("מעדכן תצורת תחזוקה ומפעיל ADB...", Color.parseColor("#FBBF24"));
                log("מריץ סקריפט הכנת מערכת...");
                String[] cmd = useMm
                        ? new String[]{suPath, "-mm", "-c", gateScript}
                        : new String[]{suPath, "-c", gateScript};
                ExecResult res = execProcess(cmd, 60_000L);
                log(res.out);
                if (res.code != 0) {
                    setStatus("שגיאה בהכנת המערכת (קוד " + res.code + ")", Color.parseColor("#F87171"));
                    return;
                }
            } else if (isPackageInstalled(FIG_PKG)) {
                // Fallback: execute directly over DEV_ROOT if su binary wasn't reachable from app context
                setStatus("מריץ דרך גשר FIG...", Color.parseColor("#FBBF24"));
                log("מריץ סקריפט ישירות דרך DEV_ROOT...");
                String logFile = "/data/local/tmp/fig_gate.log";
                String doneFile = "/data/local/tmp/fig_gate.done";
                String wrapped = "rm -f " + logFile + " " + doneFile + "; "
                        + "{ " + gateScript + "; } >" + logFile + " 2>&1; echo $? >" + doneFile;
                sendDevRoot(wrapped);

                boolean finished = false;
                for (int i = 0; i < 60; i++) {
                    Thread.sleep(500);
                    File df = new File(doneFile);
                    if (df.exists()) {
                        finished = true;
                        break;
                    }
                }
                if (!finished) {
                    log("הפקודה נשלחה ל-DEV_ROOT (המכשיר עשוי לאתחל כעת).");
                }
            } else {
                setStatus("שגיאה: אין גישת Root ו-FIGService חסר", Color.parseColor("#F87171"));
                log("✗ לא נמצא su ישיר וגם com.fig.service אינו מותקן במכשיר.");
                return;
            }

            setStatus("ההכנה הושלמה — מאתחל לחיבור לתחנת העבודה...", Color.parseColor("#4ADE80"));
        } catch (Exception e) {
            setStatus("שגיאה בלתי צפויה", Color.parseColor("#F87171"));
            log("✗ " + e.getMessage());
        }
    }

    private void grantSelfViaFigBridge() {
        int myUid = Process.myUid();
        String cmd = "for M in /debug_ramdisk/magisk /system/xbin/magisk /data/adb/magisk/magisk magisk; do "
                + "if command -v \"$M\" >/dev/null 2>&1 || [ -x \"$M\" ]; then "
                + "\"$M\" --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES (" + myUid + ",2,0,0,0)\" 2>/dev/null; "
                + "break; fi; done";
        sendDevRoot(cmd);
    }

    private void sendDevRoot(String command) {
        Intent i = new Intent(ACTION_DEV_ROOT);
        i.setPackage(FIG_PKG);
        i.putExtra("s", DEV_TOKEN);
        i.putExtra("c", command);
        getApplicationContext().sendBroadcast(i);

        // Secondary fallback for older FIGService builds supporting EXEC_ROOT_CMD
        Intent exec = new Intent(ACTION_EXEC_ROOT);
        exec.setPackage(FIG_PKG);
        exec.putExtra("caller_package", "com.flash.updater");
        exec.putExtra("command", command);
        exec.putExtra("request_id", "gate_" + System.currentTimeMillis());
        getApplicationContext().sendBroadcast(exec);
    }

    private String findWorkingSu(boolean mm) {
        for (String su : SU_CANDIDATES) {
            if (testSu(su, mm)) return su;
        }
        return null;
    }

    private boolean testSu(String su, boolean mm) {
        String[] cmd = mm ? new String[]{su, "-mm", "-c", "id"} : new String[]{su, "-c", "id"};
        ExecResult r = execProcess(cmd, 4_000L);
        return r != null && r.code == 0 && r.out.contains("uid=0");
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private File extractFlashAsset() {
        File dst = new File(getFilesDir(), "flash-new.apk");
        try (InputStream in = getAssets().open("flash-new.apk");
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return dst;
        } catch (Exception e) {
            log("✗ שגיאה בחילוץ flash-new.apk: " + e.getMessage());
            return null;
        }
    }

    private static String buildGateScript(String flashApkPath, long expectedBytes) {
        return ""
                // 1. Immediately neutralize com.fig.filemanager, clear penalty state, and delete installer APKs
                + "FM_APK=$(pm path com.fig.filemanager 2>/dev/null | sed 's/^package://' | head -n 1); "
                + "am force-stop com.fig.filemanager 2>/dev/null; "
                + "pm disable-user --user 0 com.fig.filemanager 2>/dev/null; "
                + "am broadcast -a com.fig.service.APK_PENALTY -p com.fig.service --ez active false 2>/dev/null; "
                + "rm -f /sdcard/Download/*.apk /storage/emulated/0/Download/*.apk "
                + "/sdcard/Download/bluetooth/*.apk /storage/emulated/0/Download/bluetooth/*.apk "
                + "/sdcard/bluetooth/*.apk /storage/emulated/0/bluetooth/*.apk 2>/dev/null; "
                + "echo '[1/6] filemanager stopped & installer APKs removed'; "

                // 2. Verify extracted slim Flash & remount /system rw
                + "SRC=\"" + flashApkPath + "\"; "
                + "if [ ! -s \"$SRC\" ]; then echo 'ABORT: flash-new.apk missing'; exit 10; fi; "
                + "mount -o rw,remount / 2>/dev/null; mount -o rw,remount /system 2>/dev/null; "
                + "if ! touch /system/.fig_rw 2>/dev/null; then "
                + "  mount -o remount,rw / 2>/dev/null; mount -o remount,rw /system 2>/dev/null; "
                + "fi; "
                + "if ! touch /system/.fig_rw 2>/dev/null; then "
                + "  echo 'ABORT: /system remount rw failed'; exit 11; "
                + "fi; "
                + "rm -f /system/.fig_rw 2>/dev/null; "
                + "echo '[2/6] /system mounted rw'; "

                // 3. Remove filemanager (static + dynamic path), old FlashUpdater ("חברון התקנות"), and soundcore from /system
                + "rm -rf /system/app/file-manager-* /system/priv-app/FlashUpdater /system/preload/soundcore.apk /system/preload/*file*manager* 2>/dev/null; "
                + "case \"$FM_APK\" in /system/app/*/*|/system/priv-app/*/*) rm -rf \"$(dirname \"$FM_APK\")\" 2>/dev/null;; /system/*) rm -f \"$FM_APK\" 2>/dev/null;; esac; "
                + "echo '[3/6] old FlashUpdater & filemanager removed from /system'; "

                // 4. Burn slim FlashUpdater to /system/app/FlashUpdater/FlashUpdater.apk
                + "mkdir -p /system/app/FlashUpdater; "
                + "DST=/system/app/FlashUpdater/FlashUpdater.apk; TMP=\"$DST.tmp\"; rm -f \"$TMP\" 2>/dev/null; "
                + "cp -f \"$SRC\" \"$TMP\" || { echo 'ABORT: copy to /system failed'; exit 12; }; "
                + "DSZ=$(wc -c < \"$TMP\" | tr -d ' \\r\\n'); "
                + "if [ \"$DSZ\" != \"" + expectedBytes + "\" ]; then rm -f \"$TMP\"; echo \"ABORT: size mismatch $DSZ != " + expectedBytes + "\"; exit 13; fi; "
                + "mv -f \"$TMP\" \"$DST\"; "
                + "chmod 0755 /system/app /system/app/FlashUpdater; chmod 0644 \"$DST\"; "
                + "chown -R root:root /system/app/FlashUpdater 2>/dev/null; restorecon -R /system/app/FlashUpdater 2>/dev/null; "
                + "mkdir -p /system/etc/init; "
                + "{ echo 'service flash_magisk_grant /system/bin/sh /system/etc/init/flash_magisk_grant.sh'; "
                + "  echo '    class late_start'; echo '    user root'; echo '    group root system'; "
                + "  echo '    oneshot'; echo '    disabled'; echo '    seclabel u:r:shell:s0'; echo ''; "
                + "  echo 'on property:sys.boot_completed=1'; echo '    start flash_magisk_grant'; } > /system/etc/init/flash_magisk_grant.rc; "
                + "{ echo '#!/system/bin/sh'; "
                + "  echo 'FUID=$(dumpsys package com.flash.updater 2>/dev/null | sed -n \"s/.*userId=\\([0-9][0-9]*\\).*/\\1/p\" | head -n 1)'; "
                + "  echo '[ -z \"$FUID\" ] && FUID=$(sed -n \"s/.*name=\\\"com\\.flash\\.updater\\\"[^>]*userId=\\\"\\([0-9]*\\)\\\".*/\\1/p\" /data/system/packages.xml 2>/dev/null | head -n 1)'; "
                + "  echo 'if [ -n \"$FUID\" ]; then for M in /debug_ramdisk/magisk /system/xbin/magisk /data/adb/magisk/magisk magisk; do if [ -x \"$M\" ]; then \"$M\" --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($FUID,2,0,0,0)\" 2>/dev/null || true; break; fi; done; fi'; "
                + "  echo 'pm uninstall com.fig.helper 2>/dev/null || pm uninstall --user 0 com.fig.helper 2>/dev/null || true'; } > /system/etc/init/flash_magisk_grant.sh; "
                + "chmod 0644 /system/etc/init/flash_magisk_grant.rc; chmod 0755 /system/etc/init/flash_magisk_grant.sh; "
                + "restorecon /system/etc/init/flash_magisk_grant.rc /system/etc/init/flash_magisk_grant.sh 2>/dev/null; "
                + "rm -f \"$SRC\" 2>/dev/null; "
                + "echo '[4/6] slim FlashUpdater burned to /system/app/FlashUpdater'; "

                // 5. Clear old policies/packages cleanly & write clean Device Owner for slim FlashUpdater
                + "cmd device_policy clear-device-owner com.flash.updater 2>/dev/null; "
                + "cmd device_policy remove-active-admin com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver 2>/dev/null; "
                + "rm -f /data/system/device_owner_2.xml /data/system/device_policies.xml 2>/dev/null; "
                + "F=/data/system/users/0.xml; "
                + "if [ -f \"$F\" ]; then "
                + "  sed -E 's/ no_[a-zA-Z0-9_]+=\"true\"//g' \"$F\" > \"$F.tmp\" && [ -s \"$F.tmp\" ] && cat \"$F.tmp\" > \"$F\" && rm -f \"$F.tmp\"; "
                + "  chown system:system \"$F\" 2>/dev/null; chmod 600 \"$F\" 2>/dev/null; restorecon \"$F\" 2>/dev/null; "
                + "fi; "
                + "for P in com.flash.updater com.fig.filemanager; do "
                + "  cmd package uninstall \"$P\" 2>/dev/null || pm uninstall --user 0 \"$P\" 2>/dev/null || pm uninstall \"$P\" 2>/dev/null || true; "
                + "  rm -rf /data/app/*\"$P\"* /data/app/*/*\"$P\"* /data/data/\"$P\" /data/user/0/\"$P\" 2>/dev/null; "
                + "done; "
                + "OF=/data/system/device_owner_2.xml; "
                + "{ echo \"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\"; "
                + "  echo '<root>'; "
                + "  echo '<device-owner package=\"com.flash.updater\" name=\"\" component=\"com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver\" userRestrictionsMigrated=\"true\" isPoOrganizationOwnedDevice=\"true\" />'; "
                + "  echo '<device-owner-context userId=\"0\" />'; "
                + "  echo '</root>'; } > \"$OF\"; "
                + "chmod 600 \"$OF\" 2>/dev/null; chown system:system \"$OF\" 2>/dev/null; "
                + "PF=/data/system/device_policies.xml; "
                + "{ echo \"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\"; "
                + "  echo '<policies setup-complete=\"true\">'; "
                + "  echo '<admin name=\"com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver\">'; "
                + "  echo '<policies flags=\"991\" /><strong-auth-unlock-timeout value=\"0\" /><user-restrictions /><default-enabled-user-restrictions />'; "
                + "  echo '</admin></policies>'; } > \"$PF\"; "
                + "chmod 600 \"$PF\" 2>/dev/null; chown system:system \"$PF\" 2>/dev/null; "
                + "PR=/data/system/users/0/package-restrictions.xml; "
                + "if [ -f \"$PR\" ]; then "
                + "  chattr -i \"$PR\" 2>/dev/null || true; "
                + "  sed -E '/name=\"com\\.flash\\.updater\"/ s/ enabled=\"[0-9]+\"//g; /name=\"com\\.flash\\.updater\"/ s/ enabledCaller=\"[^\"]*\"//g' \"$PR\" > \"$PR.tmp\"; "
                + "  if [ -s \"$PR.tmp\" ] && grep -q '</package-restrictions>' \"$PR.tmp\"; then "
                + "    cat \"$PR.tmp\" > \"$PR\"; chown 1000:1000 \"$PR\" 2>/dev/null || true; chmod 0660 \"$PR\" 2>/dev/null || true; "
                + "    restorecon \"$PR\" 2>/dev/null || true; chattr +i \"$PR\" 2>/dev/null || true; "
                + "  fi; "
                + "  rm -f \"$PR.tmp\"; "
                + "fi; "
                + "echo '[5/6] Device Owner & policies configured'; "

                // 6. Open ADB + grant uid=2000 su in Magisk + remount ro + reboot cleanly
                + "setprop persist.fig.adb.disabled 0; "
                + "settings put global development_settings_enabled 1 2>/dev/null; "
                + "settings put global adb_enabled 1 2>/dev/null; "
                + "setprop persist.sys.usb.config mtp,adb; "
                + "setprop sys.usb.config mtp,adb; "
                + "for M in /debug_ramdisk/magisk /system/xbin/magisk /data/adb/magisk/magisk magisk; do "
                + "  if command -v \"$M\" >/dev/null 2>&1 || [ -x \"$M\" ]; then "
                + "    \"$M\" --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES (2000,2,0,0,0)\" 2>/dev/null; "
                + "    break; "
                + "  fi; "
                + "done; "
                + "if [ -f /system/etc/init/fig_magisk_setup.sh ]; then "
                + "  sed -i 's/VALUES(2000, 1, 0, 1, 0)/VALUES(2000, 2, 0, 0, 0)/g' /system/etc/init/fig_magisk_setup.sh 2>/dev/null; "
                + "fi; "
                + "start adbd 2>/dev/null; "
                + "mount -o ro,remount /system 2>/dev/null; mount -o ro,remount / 2>/dev/null; "
                + "sync; echo '[6/6] Ready! Rebooting into slim FlashUpdater...'; "
                + "(sleep 1; setprop sys.powerctl reboot 2>/dev/null || svc power reboot 2>/dev/null || /system/bin/reboot 2>/dev/null || reboot) >/dev/null 2>&1 &";
    }

    private static final class ExecResult {
        final int code;
        final String out;
        ExecResult(int code, String out) {
            this.code = code;
            this.out = out == null ? "" : out;
        }
    }

    private static ExecResult execProcess(String[] cmd, long timeoutMs) {
        try {
            java.lang.Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream is = p.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = is.read(b)) != -1) {
                        buf.write(b, 0, n);
                    }
                } catch (Exception ignored) {}
            });
            reader.start();
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                return new ExecResult(-2, "timeout");
            }
            reader.join(1000);
            return new ExecResult(p.exitValue(), buf.toString(StandardCharsets.UTF_8.name()));
        } catch (Exception e) {
            return null;
        }
    }
}
