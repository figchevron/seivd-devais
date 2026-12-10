package com.fig.collector;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.UserManager;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 100% Read-Only Forensic Collector Engine.
 * Produces TWO comprehensive archives in /sdcard/Download/:
 *   1. FIG_FULL_DUMP_<SERIAL>_<TIMESTAMP>.zip — Everything including heavy system binaries (services.jar, etc/fig/Magisk.apk, etc.)
 *   2. FIG_BT_FAST_<SERIAL>_<TIMESTAMP>.zip   — Compact Bluetooth-ready archive (~1-8 MB) with all reports, configs, DBs, init scripts,
 *                                               Magisk DB, private app prefs/DBs, FlashUpdater APKs, FIGService, and old Blocker APKs.
 */
public final class ForensicEngine {

    public interface ProgressListener {
        void onProgress(String stepTitle, String logLine);
    }

    public static final class DumpResult {
        public final boolean ok;
        public final boolean hadRoot;
        public final String rootMethod;
        public final File fullZip;
        public final File btFastZip;
        public final String summaryText;
        public final String error;

        DumpResult(boolean ok, boolean hadRoot, String rootMethod, File fullZip, File btFastZip, String summaryText, String error) {
            this.ok = ok;
            this.hadRoot = hadRoot;
            this.rootMethod = rootMethod;
            this.fullZip = fullZip;
            this.btFastZip = btFastZip;
            this.summaryText = summaryText;
            this.error = error;
        }
    }

    private static final class DualZip implements AutoCloseable {
        final ZipOutputStream fullOut;
        final ZipOutputStream btOut;
        final Set<String> fullNames = new HashSet<>();
        final Set<String> btNames = new HashSet<>();

        DualZip(File fullFile, File btFile) throws Exception {
            this.fullOut = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(fullFile), 65536));
            this.fullOut.setLevel(Deflater.DEFAULT_COMPRESSION);
            this.btOut = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(btFile), 65536));
            this.btOut.setLevel(Deflater.BEST_COMPRESSION);
        }

        void putTextBoth(String entryPath, String content) {
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            putBytes(fullOut, fullNames, entryPath, bytes);
            putBytes(btOut, btNames, entryPath, bytes);
        }

        void putFile(String entryPath, File src, boolean includeInBtFast) {
            if (src == null || !src.isFile() || !src.canRead()) return;
            streamFileToZip(fullOut, fullNames, entryPath, src);
            if (includeInBtFast) {
                streamFileToZip(btOut, btNames, entryPath, src);
            }
        }

        private static void putBytes(ZipOutputStream zos, Set<String> seen, String path, byte[] data) {
            String clean = sanitizeEntry(path);
            if (!seen.add(clean)) return;
            try {
                ZipEntry e = new ZipEntry(clean);
                zos.putNextEntry(e);
                zos.write(data);
                zos.closeEntry();
            } catch (Exception ignored) {}
        }

        private static void streamFileToZip(ZipOutputStream zos, Set<String> seen, String path, File src) {
            String clean = sanitizeEntry(path);
            if (!seen.add(clean)) return;
            try (InputStream in = new BufferedInputStream(new FileInputStream(src), 65536)) {
                ZipEntry e = new ZipEntry(clean);
                e.setTime(src.lastModified());
                zos.putNextEntry(e);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    zos.write(buf, 0, n);
                }
                zos.closeEntry();
            } catch (Exception ignored) {}
        }

        private static String sanitizeEntry(String p) {
            String s = p.replace('\\', '/');
            while (s.startsWith("/")) s = s.substring(1);
            return s.replace("../", "_");
        }

        @Override
        public void close() {
            try { fullOut.finish(); fullOut.close(); } catch (Exception ignored) {}
            try { btOut.finish(); btOut.close(); } catch (Exception ignored) {}
        }
    }

    public static File getInAppSavedDir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "saved_dumps");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static DumpResult collectAll(Context ctx, ProgressListener listener) {
        final long startMs = System.currentTimeMillis();
        final StringBuilder execSummary = new StringBuilder();
        final RootRunner root = new RootRunner();

        File stageDir = new File(ctx.getFilesDir(), "root_stage");
        deleteRecursive(stageDir);
        stageDir.mkdirs();

        try {
            listener.onProgress("שלב 1/8: בדיקת ערוצי גישה ו-Root", "מתחיל סריקה פורנזית מלאה (100% קריאה בלבד — נשמר קבוע בתוך האפליקציה וגם ב-Download)...");
            boolean hasRoot = root.ensureRoot(ctx, msg -> listener.onProgress("שלב 1/8: בדיקת Root", msg));

            String rawSerial = getProp("ro.serialno");
            if (rawSerial.isEmpty() || "unknown".equalsIgnoreCase(rawSerial)) {
                rawSerial = Build.MODEL != null ? Build.MODEL : "DEVICE";
            }
            String safeSerial = rawSerial.replaceAll("[^A-Za-z0-9_-]", "_");
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());

            // PRIMARY STORAGE: Inside the app's own internal filesDir (100% persistent across reboots & immune to Download cleanups!)
            File inAppDir = getInAppSavedDir(ctx);
            File fullZip = new File(inAppDir, "FIG_FULL_DUMP_" + safeSerial + "_" + ts + ".zip");
            File btZip = new File(inAppDir, "FIG_BT_FAST_" + safeSerial + "_" + ts + ".zip");

            // Discover high-interest packages dynamically (Device Owner, Admins, Accessibility, FIG, Flash, Hebron, non-system apps)
            listener.onProgress("שלב 2/8: מיפוי חבילות, חסימות ומנהלי מכשיר", "מזהה אפליקציות חסימה, Device Owner, שירותי נגישות וקודי חייגן...");
            PackageManager pm = ctx.getPackageManager();
            Set<String> priorityPkgs = discoverPriorityPackages(ctx, pm);
            listener.onProgress("שלב 2/8: זוהו " + priorityPkgs.size() + " חבילות ליבה/חסימה/משתמש",
                    "חבילות מיקוד: " + priorityPkgs);

            // Stage root-only artifacts if root is available
            String rootScriptLog = "";
            if (hasRoot) {
                listener.onProgress("שלב 3/8: איסוף קובצי Root, Magisk, Policies ונתוני אפליקציות",
                        "מעתיק לקריאה בלבד מ-/data/adb, /data/system, /debug_ramdisk ו-/data/data...");
                String script = buildRootStagingScript(stageDir.getAbsolutePath(), Process.myUid(), priorityPkgs);
                RootRunner.Result rr = root.run(ctx, script, 180_000L);
                rootScriptLog = "Root method: " + root.describeMethod() + " (rc=" + rr.code + ")\n" + rr.out;
                listener.onProgress("שלב 3/8: איסוף Root הסתיים", "סיום איסוף קובצי Root (קוד " + rr.code + ").");
            } else {
                listener.onProgress("שלב 3/8: דילוג על שכבת Root (אין הרשאת su)",
                        "ממשיך באיסוף מלא של כל מחיצת /system, כל קובצי ה-APK המותקנים וההגדרות!");
                rootScriptLog = "Root not available (" + root.describeMethod() + "). Non-root collection completed.";
            }

            try (DualZip zips = new DualZip(fullZip, btZip)) {
                zips.putTextBoth("00_OVERVIEW/root_staging_log.txt", rootScriptLog);

                // Step 4: Properties, Settings tables, DPM, Accessibility, Secret Codes & Deep Shortcut Probes
                listener.onProgress("שלב 4/8: שמירת הגדרות, בדיקות AVB/Magisk וסריקת קיצורי דרך", "אוסף getprop, Settings, AVB/vbmeta, מצב Magisk וקודי חייגן...");
                collectJavaOverviewAndSettings(ctx, pm, zips, execSummary, hasRoot, root.describeMethod(), rawSerial);
                collectShortcutAndSafetyProbes(ctx, pm, priorityPkgs, zips, execSummary);

                // Step 5: Complete Package Inventory, Component Manifests & Binary APKs
                listener.onProgress("שלב 5/8: גיבוי כל קובצי ה-APK הבינאריים (Flash, חסימה, FIG, מערכת)",
                        "אורז את קובצי ה-APK המלאים מ-/system ומ-/data/app + טבלת תעודות חתימה SHA-256...");
                collectPackagesAndApks(pm, priorityPkgs, zips, execSummary);

                // Step 6: /system, /vendor, /product init scripts, permissions, build.prop & SHA-256 manifest
                listener.onProgress("שלב 6/8: גיבוי סקריפטי אתחול וקובצי מערכת (/system/etc/init, services.jar)",
                        "קורא את כל קובצי ה-.rc/.sh, הרשאות priv-app, build.prop ומחשב SHA-256 לכל הסיסטם...");
                collectSystemPartitionArtifacts(zips, execSummary);

                // Step 7: Pack all Root-staged files (Magisk DB, ramdisk, /data/system XMLs, /data/data private prefs/DBs, dumpsys, logs)
                listener.onProgress("שלב 7/8: אריזת קובצי Root, Magisk DB, קובצי Device Owner ונתוני אפליקציות",
                        "מכניס ל-ZIP את כל הקבצים שנאספו משכבת ה-Root...");
                packStagedRootDirectory(stageDir, zips);

                // Non-root fallbacks for mount/df/logcat/getprop
                collectNonRootShellFallbacks(zips);

                // Step 8: Write final 00_SUMMARY_REPORT.txt at top of both archives
                long elapsedSec = (System.currentTimeMillis() - startMs) / 1000L;
                execSummary.append("\n============================================================\n")
                        .append("זמן איסוף כולל: ").append(elapsedSec).append(" שניות\n")
                        .append("קובץ מלא (USB/MTP): ").append(fullZip.getAbsolutePath()).append("\n")
                        .append("קובץ מהיר לבלוטוס : ").append(btZip.getAbsolutePath()).append("\n")
                        .append("============================================================\n");
                zips.putTextBoth("00_OVERVIEW/00_SUMMARY_REPORT.txt", execSummary.toString());
                zips.putTextBoth("00_SUMMARY_REPORT.txt", execSummary.toString());
            }

            // SECONDARY MIRROR: Also copy to /sdcard/Download for convenient USB MTP cable access (while keeping primary copy inside the app!)
            File dlFull = new File("/sdcard/Download", fullZip.getName());
            File dlBt = new File("/sdcard/Download", btZip.getName());
            boolean mirroredToDownload = false;
            try {
                File pubDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                if (pubDir != null && (pubDir.exists() || pubDir.mkdirs()) && pubDir.canWrite()) {
                    dlFull = new File(pubDir, fullZip.getName());
                    dlBt = new File(pubDir, btZip.getName());
                    copyFileRaw(fullZip, dlFull);
                    copyFileRaw(btZip, dlBt);
                    mirroredToDownload = dlBt.isFile() && dlBt.length() > 0;
                }
            } catch (Throwable ignored) {}

            if (!mirroredToDownload && hasRoot) {
                root.run(ctx, "mkdir -p /sdcard/Download && "
                        + "cp -f \"" + fullZip.getAbsolutePath() + "\" \"" + dlFull.getAbsolutePath() + "\" && "
                        + "cp -f \"" + btZip.getAbsolutePath() + "\" \"" + dlBt.getAbsolutePath() + "\" && "
                        + "chmod 0666 \"" + dlFull.getAbsolutePath() + "\" \"" + dlBt.getAbsolutePath() + "\"", 40_000L);
                mirroredToDownload = dlBt.isFile() && dlBt.length() > 0;
            }

            if (mirroredToDownload) {
                try {
                    MediaScannerConnection.scanFile(
                            ctx.getApplicationContext(),
                            new String[]{dlFull.getAbsolutePath(), dlBt.getAbsolutePath()},
                            new String[]{"application/zip", "application/zip"},
                            null
                    );
                } catch (Throwable ignored) {}
            }

            String finalSummary = "✓ האיסוף הושלם ונשמר קבוע בתוך האפליקציה (זמין גם אחרי הפעלה מחדש)!\n"
                    + "• מצב Root: " + (hasRoot ? "פעיל (" + root.describeMethod() + ")" : "ללא Root (נאספו קובצי /system וגם כל עדכוני ה-APK מ-/data/app!)") + "\n"
                    + "• שמור באפליקציה (מהיר לבלוטוס - " + formatSize(btZip.length()) + "):\n  " + btZip.getName() + "\n"
                    + "• שמור באפליקציה (מלא כולל services.jar - " + formatSize(fullZip.length()) + "):\n  " + fullZip.getName() + "\n"
                    + "• עותק נוסף ב-Download ל-USB: " + (mirroredToDownload ? "כן (/sdcard/Download/)" : "שמור באפליקציה בלבד");

            String fullPersistReport = finalSummary + "\n\n" + execSummary;

            // Persist report & file pointers synchronously (.commit()) so they survive immediate reboot!
            try {
                File reportFile = new File(inAppDir, "LAST_REPORT_LOG.txt");
                try (FileOutputStream fos = new FileOutputStream(reportFile)) {
                    fos.write(fullPersistReport.getBytes(StandardCharsets.UTF_8));
                    fos.getFD().sync();
                }
                ctx.getSharedPreferences("collector_state", Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_bt_zip", btZip.getAbsolutePath())
                        .putString("last_full_zip", fullZip.getAbsolutePath())
                        .putString("last_ts", ts)
                        .putBoolean("last_had_root", hasRoot)
                        .commit();
            } catch (Throwable ignored) {}

            listener.onProgress("שלב 8/8: הושלם ונשמר באפליקציה (זמין גם לאחר אתחול)!", finalSummary);
            return new DumpResult(true, hasRoot, root.describeMethod(), fullZip, btZip, fullPersistReport, null);

        } catch (Throwable t) {
            String err = "שגיאה באיסוף: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            return new DumpResult(false, root.hasAnyRoot(), root.describeMethod(), null, null, execSummary.toString(), err);
        } finally {
            deleteRecursive(stageDir);
        }
    }

    private static File resolveOutputDirectory(Context ctx) {
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dl != null && (dl.exists() || dl.mkdirs()) && dl.canWrite()) {
                File probe = new File(dl, ".col_probe");
                if (probe.createNewFile()) {
                    probe.delete();
                    return dl;
                }
            }
        } catch (Throwable ignored) {}
        File sdDl = new File("/sdcard/Download");
        try {
            if ((sdDl.exists() || sdDl.mkdirs()) && sdDl.canWrite()) {
                File probe = new File(sdDl, ".col_probe");
                if (probe.createNewFile()) {
                    probe.delete();
                    return sdDl;
                }
            }
        } catch (Throwable ignored) {}
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null && (ext.exists() || ext.mkdirs())) return ext;
        return ctx.getFilesDir();
    }

    private static Set<String> discoverPriorityPackages(Context ctx, PackageManager pm) {
        Set<String> set = new LinkedHashSet<>();
        set.add("com.flash.updater");
        set.add("com.flash.simblocker");
        set.add("com.fig.service");
        set.add("com.fig.simlock");
        set.add("com.fig.contactguard");
        set.add("com.fig.filemanager");
        set.add("com.fig.share");
        set.add("com.fig.calculator");
        set.add("com.figms");
        set.add("com.figautoupdater");
        set.add("com.hebron.preloadviewer");
        set.add("com.topjohnwu.magisk");
        set.add("io.github.topjohnwu.magisk");
        set.add("com.along.factorytest");

        // Any active Device Admins / Device Owner
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null) {
                List<ComponentName> admins = dpm.getActiveAdmins();
                if (admins != null) {
                    for (ComponentName cn : admins) {
                        if (cn != null && cn.getPackageName() != null) {
                            set.add(cn.getPackageName());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Any package declaring a DEVICE_ADMIN_ENABLED receiver
        try {
            List<ResolveInfo> adminReceivers = pm.queryBroadcastReceivers(
                    new Intent("android.app.action.DEVICE_ADMIN_ENABLED"),
                    PackageManager.MATCH_DISABLED_COMPONENTS);
            if (adminReceivers != null) {
                for (ResolveInfo ri : adminReceivers) {
                    if (ri.activityInfo != null && ri.activityInfo.packageName != null) {
                        String p = ri.activityInfo.packageName;
                        if (!p.startsWith("com.android.") && !p.startsWith("com.google.android.gms")) {
                            set.add(p);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Any installed AccessibilityService (blocking apps almost always use Accessibility!)
        try {
            AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                List<AccessibilityServiceInfo> list = am.getInstalledAccessibilityServiceList();
                if (list != null) {
                    for (AccessibilityServiceInfo info : list) {
                        if (info.getResolveInfo() != null && info.getResolveInfo().serviceInfo != null) {
                            String p = info.getResolveInfo().serviceInfo.packageName;
                            if (p != null && !p.startsWith("com.android.")) {
                                set.add(p);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Scan all installed packages for custom / user-installed / matching prefixes
        try {
            int flags = PackageManager.MATCH_UNINSTALLED_PACKAGES | PackageManager.MATCH_DISABLED_COMPONENTS;
            List<PackageInfo> all = pm.getInstalledPackages(flags);
            for (PackageInfo pi : all) {
                if (pi == null || pi.packageName == null) continue;
                String p = pi.packageName;
                String lower = p.toLowerCase(Locale.ROOT);
                if (p.equals(ctx.getPackageName())) continue;
                if (lower.contains("flash") || lower.contains("fig") || lower.contains("hebron")
                        || lower.contains("block") || lower.contains("lock") || lower.contains("mdm")
                        || lower.contains("kiosk") || lower.contains("guard") || lower.contains("filter")
                        || lower.contains("kosher") || lower.contains("magisk") || lower.contains("qemay")
                        || lower.contains("yeshiva")) {
                    set.add(p);
                    continue;
                }
                if (pi.applicationInfo != null) {
                    boolean isSys = (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    boolean isUpdSys = (pi.applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                    String src = pi.applicationInfo.sourceDir == null ? "" : pi.applicationInfo.sourceDir;
                    if (!isSys || isUpdSys || src.startsWith("/data/app/")) {
                        set.add(p);
                    }
                }
            }
        } catch (Throwable ignored) {}

        set.remove(ctx.getPackageName());
        return set;
    }

    private static void collectJavaOverviewAndSettings(
            Context ctx,
            PackageManager pm,
            DualZip zips,
            StringBuilder summary,
            boolean hasRoot,
            String rootMethod,
            String serial) {

        summary.append("============================================================\n")
                .append("   דוח איסוף פורנזי מלא — מכשיר FIG (100% קריאה בלבד)\n")
                .append("============================================================\n")
                .append("תאריך איסוף      : ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date())).append("\n")
                .append("דגם (MODEL)      : ").append(Build.MODEL).append(" (").append(Build.MANUFACTURER).append(" / ").append(Build.BRAND).append(")\n")
                .append("מזהה תצוגה       : ").append(Build.DISPLAY).append("\n")
                .append("Fingerprint      : ").append(Build.FINGERPRINT).append("\n")
                .append("Android SDK      : ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(", Patch ").append(Build.VERSION.SECURITY_PATCH).append(")\n")
                .append("Serial (prop)    : ").append(serial).append("\n")
                .append("Hardware SN      : ").append(getProp("ril.gsm.serial")).append(" / ").append(getProp("ro.boot.serialno")).append("\n")
                .append("Flash UUID       : ").append(getProp("persist.flash.uuid")).append("\n")
                .append("ADB Disabled Prop: persist.fig.adb.disabled=").append(getProp("persist.fig.adb.disabled"))
                .append(" | sys.usb.config=").append(getProp("sys.usb.config")).append("\n")
                .append("מצב Root באיסוף  : ").append(hasRoot ? "YES (" + rootMethod + ")" : "NO (" + rootMethod + ")").append("\n\n");

        // DevicePolicyManager & UserRestrictions
        StringBuilder dpmReport = new StringBuilder();
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null) {
                List<ComponentName> admins = dpm.getActiveAdmins();
                dpmReport.append("=== Active Device Admins ===\n");
                summary.append("--- מנהלי מכשיר פעילים (Device Admins / Owner) ---\n");
                if (admins == null || admins.isEmpty()) {
                    dpmReport.append("(none)\n");
                    summary.append("  (אין מנהלי מכשיר פעילים)\n");
                } else {
                    for (ComponentName cn : admins) {
                        boolean isDo = false;
                        boolean isPo = false;
                        try { isDo = dpm.isDeviceOwnerApp(cn.getPackageName()); } catch (Throwable ignored) {}
                        try { isPo = dpm.isProfileOwnerApp(cn.getPackageName()); } catch (Throwable ignored) {}
                        String line = "  • " + cn.flattenToString()
                                + (isDo ? " [★ DEVICE OWNER]" : "")
                                + (isPo ? " [PROFILE OWNER]" : "");
                        dpmReport.append(line).append("\n");
                        summary.append(line).append("\n");
                    }
                }
            }
            UserManager um = (UserManager) ctx.getSystemService(Context.USER_SERVICE);
            if (um != null) {
                Bundle restrictions = um.getUserRestrictions();
                dpmReport.append("\n=== Active UserManager Restrictions ===\n");
                summary.append("\n--- הגבלות משתמש פעילות (User Restrictions) ---\n");
                if (restrictions == null || restrictions.isEmpty()) {
                    dpmReport.append("(none)\n");
                    summary.append("  (ללא הגבלות פעילות)\n");
                } else {
                    List<String> keys = new ArrayList<>(restrictions.keySet());
                    Collections.sort(keys);
                    int activeCount = 0;
                    for (String k : keys) {
                        Object val = restrictions.get(k);
                        dpmReport.append(k).append("=").append(val).append("\n");
                        if (Boolean.TRUE.equals(val)) {
                            summary.append("  • ").append(k).append("=true\n");
                            activeCount++;
                        }
                    }
                    if (activeCount == 0) summary.append("  (כל הדגלים false)\n");
                }
            }
        } catch (Throwable t) {
            dpmReport.append("Error reading DPM/UserManager: ").append(t).append("\n");
        }
        zips.putTextBoth("00_OVERVIEW/device_policy_and_restrictions_java.txt", dpmReport.toString());

        // Accessibility services
        StringBuilder accReport = new StringBuilder();
        try {
            String enabledAcc = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String accOn = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED);
            accReport.append("accessibility_enabled=").append(accOn).append("\n");
            accReport.append("enabled_accessibility_services=").append(enabledAcc).append("\n\n");
            summary.append("\n--- שירותי נגישות פעילים (Accessibility) ---\n")
                    .append("  enabled=").append(accOn).append(" | ").append(enabledAcc).append("\n");

            AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                accReport.append("=== Installed Accessibility Services ===\n");
                for (AccessibilityServiceInfo asi : am.getInstalledAccessibilityServiceList()) {
                    accReport.append("id=").append(asi.getId())
                            .append(" | eventTypes=").append(asi.eventTypes)
                            .append(" | flags=").append(asi.flags)
                            .append(" | settings=").append(asi.getSettingsActivityName())
                            .append("\n");
                }
            }
        } catch (Throwable t) {
            accReport.append("Accessibility error: ").append(t).append("\n");
        }
        zips.putTextBoth("00_OVERVIEW/accessibility_services_java.txt", accReport.toString());

        // Settings tables (Global, Secure, System) via ContentResolver
        ContentResolver cr = ctx.getContentResolver();
        zips.putTextBoth("00_OVERVIEW/settings_global_java.txt", dumpSettingsUri(cr, Settings.Global.CONTENT_URI));
        zips.putTextBoth("00_OVERVIEW/settings_secure_java.txt", dumpSettingsUri(cr, Settings.Secure.CONTENT_URI));
        zips.putTextBoth("00_OVERVIEW/settings_system_java.txt", dumpSettingsUri(cr, Settings.System.CONTENT_URI));

        // Dialer Secret Codes (*#*#...#*#*) discovery across all installed packages
        zips.putTextBoth("02_PACKAGE_METADATA/secret_codes_receivers.txt", discoverSecretCodes(pm));
    }

    private static String dumpSettingsUri(ContentResolver cr, Uri uri) {
        StringBuilder sb = new StringBuilder();
        List<String> rows = new ArrayList<>();
        try (Cursor c = cr.query(uri, new String[]{"name", "value"}, null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String k = c.getString(0);
                    String v = c.getString(1);
                    rows.add(k + "=" + v);
                }
            }
        } catch (Throwable t) {
            sb.append("Query error: ").append(t).append("\n");
        }
        Collections.sort(rows);
        for (String r : rows) sb.append(r).append("\n");
        return sb.toString();
    }

    private static String discoverSecretCodes(PackageManager pm) {
        StringBuilder sb = new StringBuilder("=== Registered Dialer Secret Code Receivers (android_secret_code) ===\n");
        String[] probeCodes = {
                "344", "1122", "3527", "3863", "5643", "6151", "7267",
                "0000", "00000", "1234", "4636", "83781", "83789", "3646633", "06", "9999"
        };
        for (String code : probeCodes) {
            for (String action : new String[]{"android.provider.Telephony.SECRET_CODE", "android.telephony.action.SECRET_CODE"}) {
                try {
                    Intent i = new Intent(action, Uri.parse("android_secret_code://" + code));
                    List<ResolveInfo> list = pm.queryBroadcastReceivers(i, PackageManager.MATCH_DISABLED_COMPONENTS);
                    if (list != null && !list.isEmpty()) {
                        for (ResolveInfo ri : list) {
                            if (ri.activityInfo != null) {
                                sb.append("*#*#").append(code).append("#*#* [").append(action).append("] -> ")
                                        .append(ri.activityInfo.packageName).append("/").append(ri.activityInfo.name)
                                        .append(" (enabled=").append(ri.activityInfo.enabled)
                                        .append(", exported=").append(ri.activityInfo.exported).append(")\n");
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }
        return sb.toString();
    }

    /**
     * Deep non-destructive probes specifically designed to spot simpler provisioning paths
     * on non-reset field devices AND audit Verified Boot (AVB/vbmeta) + Magisk daemon mismatch.
     */
    private static void collectShortcutAndSafetyProbes(
            Context ctx,
            PackageManager pm,
            Set<String> priorityPkgs,
            DualZip zips,
            StringBuilder execSummary) {

        StringBuilder probe = new StringBuilder();
        probe.append("============================================================\n")
                .append("  DEEP PROVISIONING, AVB/BOOT SAFETY & IPC AUDIT (READ-ONLY)\n")
                .append("============================================================\n\n");

        // 1. Verified Boot / AVB / Bootloader / ADB properties
        probe.append("=== [1] Verified Boot (AVB / vbmeta / verity) & Debug Props ===\n");
        String[] bootProps = {
                "ro.boot.verifiedbootstate",
                "ro.boot.flash.locked",
                "ro.boot.veritymode",
                "ro.boot.vbmeta.device_state",
                "ro.boot.vbmeta.avb_version",
                "ro.boot.vbmeta.hash_alg",
                "ro.boot.vbmeta.size",
                "ro.boot.vbmeta.digest",
                "ro.boot.slot_suffix",
                "ro.build.ab_update",
                "ro.build.type",
                "ro.build.tags",
                "ro.debuggable",
                "ro.secure",
                "ro.adb.secure",
                "service.adb.root",
                "init.svc.adbd",
                "persist.fig.adb.disabled",
                "sys.flash.adb_open",
                "persist.sys.usb.config",
                "sys.usb.config",
                "sys.usb.state",
                "flash.restrictions.cleaned",
                "flash.user_restrictions.applied"
        };
        for (String bp : bootProps) {
            probe.append("  ").append(bp).append(" = ").append(getProp(bp)).append("\n");
        }

        // 2. Magisk Daemon vs Installed APK vs /system/etc/fig/Magisk.apk mismatch audit
        probe.append("\n=== [2] Magisk Daemon vs Manager APK Version Audit ===\n");
        probe.append(runLocalShell(
                "for B in /system/xbin/magisk /system/xbin/su /debug_ramdisk/magisk /debug_ramdisk/su /sbin/magisk; do "
                + "echo \"--- path: $B ---\"; ls -la \"$B\" 2>&1; \"$B\" -v 2>&1; \"$B\" -V 2>&1; done"));
        try {
            PackageInfo magPi = pm.getPackageInfo("com.topjohnwu.magisk",
                    PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_UNINSTALLED_PACKAGES
                    | (Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES));
            long mvc = Build.VERSION.SDK_INT >= 28 ? magPi.getLongVersionCode() : magPi.versionCode;
            probe.append("  Installed com.topjohnwu.magisk: verName=").append(magPi.versionName)
                    .append(" verCode=").append(mvc)
                    .append(" enabled=").append(magPi.applicationInfo != null && magPi.applicationInfo.enabled)
                    .append(" enabledSetting=").append(pm.getApplicationEnabledSetting("com.topjohnwu.magisk"))
                    .append(" src=").append(magPi.applicationInfo != null ? magPi.applicationInfo.sourceDir : "")
                    .append(" certSha256=").append(extractCertSha256(magPi)).append("\n");
        } catch (Throwable t) {
            probe.append("  Installed com.topjohnwu.magisk: NOT INSTALLED (").append(t.getMessage()).append(")\n");
        }
        File romMagisk = new File("/system/etc/fig/Magisk.apk");
        if (romMagisk.isFile()) {
            try {
                PackageInfo archivePi = pm.getPackageArchiveInfo(romMagisk.getAbsolutePath(),
                        Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
                if (archivePi != null) {
                    long avc = Build.VERSION.SDK_INT >= 28 ? archivePi.getLongVersionCode() : archivePi.versionCode;
                    probe.append("  ROM /system/etc/fig/Magisk.apk: verName=").append(archivePi.versionName)
                            .append(" verCode=").append(avc)
                            .append(" bytes=").append(romMagisk.length()).append("\n");
                }
            } catch (Throwable ignored) {}
        }
        File figMagSetup = new File("/system/etc/init/fig_magisk_setup.sh");
        probe.append("  /system/etc/init/fig_magisk_setup.sh exists=").append(figMagSetup.exists())
                .append(" len=").append(figMagSetup.length()).append("\n");

        // 3. Installation & Developer Settings Gate State
        probe.append("\n=== [3] Package Installation & Developer Gates State ===\n");
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                probe.append("  pm.canRequestPackageInstalls() = ").append(pm.canRequestPackageInstalls()).append("\n");
            } catch (Throwable ignored) {}
        }
        ContentResolver cr = ctx.getContentResolver();
        String[] globalKeys = {"adb_enabled", "development_settings_enabled", "package_verifier_enable",
                "verifier_verify_adb_installs", "upload_apk_enable", "fig_imei_auth_until", "fig_imei_updated", "fig_imei_restore_target"};
        for (String gk : globalKeys) {
            probe.append("  Global.").append(gk).append(" = ").append(Settings.Global.getString(cr, gk)).append("\n");
        }
        String[] secureKeys = {"install_non_market_apps", "DCAEnable", "DCA", "DCAP", "DCAInstall", "DCAUninstall"};
        for (String sk : secureKeys) {
            probe.append("  Secure.").append(sk).append(" = ").append(Settings.Secure.getString(cr, sk)).append("\n");
        }

        // 4. Custom Permissions, Meta-Data (Server URLs!) & Unguarded Exported Components
        probe.append("\n=== [4] Custom Permissions, Meta-Data & Open Exported Components ===\n");
        for (String pkg : priorityPkgs) {
            try {
                int fl = PackageManager.GET_PERMISSIONS
                        | PackageManager.GET_META_DATA
                        | PackageManager.GET_RECEIVERS
                        | PackageManager.GET_SERVICES
                        | PackageManager.GET_ACTIVITIES
                        | PackageManager.GET_PROVIDERS
                        | PackageManager.MATCH_DISABLED_COMPONENTS
                        | PackageManager.MATCH_UNINSTALLED_PACKAGES;
                PackageInfo pi = pm.getPackageInfo(pkg, fl);
                probe.append("--- Package: ").append(pkg).append(" (v").append(pi.versionName).append(") ---\n");
                if (pi.applicationInfo != null && pi.applicationInfo.metaData != null) {
                    Bundle md = pi.applicationInfo.metaData;
                    for (String mk : md.keySet()) {
                        probe.append("  [meta-data] ").append(mk).append(" = ").append(md.get(mk)).append("\n");
                    }
                }
                if (pi.permissions != null) {
                    for (android.content.pm.PermissionInfo perm : pi.permissions) {
                        probe.append("  [declares-perm] ").append(perm.name)
                                .append(" protectionLevel=0x").append(Integer.toHexString(perm.protectionLevel)).append("\n");
                    }
                }
                if (pi.receivers != null) {
                    for (ActivityInfo r : pi.receivers) {
                        if (r.exported) {
                            probe.append("  [EXPORTED RECEIVER] ").append(r.name)
                                    .append(" (guardPerm=").append(r.permission == null ? "NONE_OPEN!" : r.permission)
                                    .append(", enabled=").append(r.enabled).append(")\n");
                        }
                    }
                }
                if (pi.services != null) {
                    for (ServiceInfo s : pi.services) {
                        if (s.exported) {
                            probe.append("  [EXPORTED SERVICE ] ").append(s.name)
                                    .append(" (guardPerm=").append(s.permission == null ? "NONE_OPEN!" : s.permission)
                                    .append(", enabled=").append(s.enabled).append(")\n");
                        }
                    }
                }
                if (pi.providers != null) {
                    for (ProviderInfo p : pi.providers) {
                        if (p.exported) {
                            probe.append("  [EXPORTED PROVIDER] ").append(p.name)
                                    .append(" auth=").append(p.authority)
                                    .append(" (readPerm=").append(p.readPermission)
                                    .append(", writePerm=").append(p.writePermission).append(")\n");
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        zips.putTextBoth("00_OVERVIEW/01_SHORTCUT_AND_SAFETY_AUDIT.txt", probe.toString());
        execSummary.append("\n--- תקציר בטיחות AVB ו-Magisk ---\n")
                .append("  verifiedbootstate=").append(getProp("ro.boot.verifiedbootstate"))
                .append(" | veritymode=").append(getProp("ro.boot.veritymode"))
                .append(" | flash.locked=").append(getProp("ro.boot.flash.locked")).append("\n")
                .append("  fig_magisk_setup.sh קיים=").append(figMagSetup.exists())
                .append(" | Global.adb_enabled=").append(Settings.Global.getString(cr, "adb_enabled")).append("\n");

        // 5. On-Device DEX String Scanner (works even WITHOUT root!) on core/blocker packages
        StringBuilder dexDigest = new StringBuilder("=== On-Device DEX Strings Digest (Actions, URLs, Paths, Secrets, Commands) ===\n\n");
        for (String pkg : priorityPkgs) {
            String low = pkg.toLowerCase(Locale.ROOT);
            if (!(low.contains("flash") || low.contains("fig") || low.contains("hebron")
                    || low.contains("block") || low.contains("lock") || low.contains("mdm")
                    || low.contains("guard") || low.contains("qemay") || low.contains("droom"))) {
                continue;
            }
            try {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_UNINSTALLED_PACKAGES);
                if (pi.applicationInfo != null && pi.applicationInfo.sourceDir != null) {
                    File apk = new File(pi.applicationInfo.sourceDir);
                    if (apk.isFile() && apk.canRead() && apk.length() <= 25L * 1024 * 1024) {
                        scanApkDexStrings(pkg, apk, dexDigest);
                    }
                }
            } catch (Throwable ignored) {}
        }
        zips.putTextBoth("00_OVERVIEW/02_DEX_INTERESTING_STRINGS.txt", dexDigest.toString());
    }

    private static void scanApkDexStrings(String pkg, File apkFile, StringBuilder out) {
        out.append("============================================================\n")
                .append("DEX SCAN: ").append(pkg).append(" (").append(apkFile.getAbsolutePath()).append(")\n")
                .append("============================================================\n");
        Set<String> matches = new java.util.TreeSet<>();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new BufferedInputStream(new FileInputStream(apkFile), 65536))) {
            ZipEntry ze;
            byte[] buf = new byte[32768];
            while ((ze = zis.getNextEntry()) != null) {
                String name = ze.getName();
                if (!name.endsWith(".dex")) continue;
                StringBuilder token = new StringBuilder(128);
                int n;
                while ((n = zis.read(buf)) > 0) {
                    for (int i = 0; i < n; i++) {
                        int b = buf[i] & 0xFF;
                        if (b >= 32 && b <= 126) {
                            if (token.length() < 160) token.append((char) b);
                        } else {
                            if (token.length() >= 6) {
                                String s = token.toString();
                                if (isInterestingDexString(s) && matches.size() < 600) {
                                    matches.add(s);
                                }
                            }
                            token.setLength(0);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            out.append("  Scan error: ").append(t).append("\n");
        }
        for (String m : matches) {
            out.append("  ").append(m).append("\n");
        }
        out.append("\n");
    }

    private static boolean isInterestingDexString(String s) {
        if (s.startsWith("Landroid/") || s.startsWith("Ljava/") || s.startsWith("Lkotlin/")
                || s.startsWith("Landroidx/") || s.startsWith("Lcom/google/android/material/")) {
            return false;
        }
        String l = s.toLowerCase(Locale.ROOT);
        return l.contains("http://") || l.contains("https://")
                || l.contains("com.fig.") || l.contains("com.flash.") || l.contains("com.hebron.")
                || l.contains("/debug_ramdisk") || l.contains("/data/adb") || l.contains("/data/system")
                || l.contains("/system/priv-app") || l.contains("/system/app") || l.contains("/system/etc")
                || l.contains("magisk") || l.contains("dev_root") || l.contains("exec_root")
                || l.contains("android_secret_code") || l.contains("device_owner")
                || l.contains("no_debugging") || l.contains("no_install") || l.contains("totp")
                || l.contains("sqlite") || l.contains("setprop ") || l.contains("dpm ");
    }

    private static void collectPackagesAndApks(
            PackageManager pm,
            Set<String> priorityPkgs,
            DualZip zips,
            StringBuilder summary) {

        StringBuilder tsv = new StringBuilder();
        tsv.append("packageName\tversionCode\tversionName\tuid\tenabledSetting\tappEnabled\tisSystem\tisUpdatedSystem\tinstallerPkg\tsourceDir\tapkBytes\tsigningCertSha256\tapkSha256\n");

        StringBuilder compDump = new StringBuilder();
        summary.append("\n--- חבילות ליבה, פלאש וחסימה שזוהו וגובו ---\n");

        int flags = PackageManager.GET_PERMISSIONS
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_SERVICES
                | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_PROVIDERS
                | PackageManager.MATCH_DISABLED_COMPONENTS
                | PackageManager.MATCH_UNINSTALLED_PACKAGES;
        if (Build.VERSION.SDK_INT >= 28) {
            flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        } else {
            flags |= PackageManager.GET_SIGNATURES;
        }

        List<PackageInfo> pkgs;
        try {
            pkgs = pm.getInstalledPackages(flags);
        } catch (Throwable t) {
            // Fallback with lighter flags if TransactionTooLargeException occurs
            int lightFlags = PackageManager.MATCH_DISABLED_COMPONENTS | PackageManager.MATCH_UNINSTALLED_PACKAGES
                    | (Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
            pkgs = pm.getInstalledPackages(lightFlags);
        }

        Collections.sort(pkgs, Comparator.comparing(a -> a.packageName == null ? "" : a.packageName));

        for (PackageInfo pi : pkgs) {
            if (pi == null || pi.packageName == null) continue;
            String pkg = pi.packageName;
            long verCode = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            String verName = pi.versionName == null ? "" : pi.versionName;
            ApplicationInfo ai = pi.applicationInfo;
            int uid = ai != null ? ai.uid : -1;
            boolean appEnabled = ai != null && ai.enabled;
            int enabledSetting = -1;
            try { enabledSetting = pm.getApplicationEnabledSetting(pkg); } catch (Throwable ignored) {}
            boolean isSys = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean isUpdSys = ai != null && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
            String installer = "";
            try { installer = String.valueOf(pm.getInstallerPackageName(pkg)); } catch (Throwable ignored) {}
            String srcDir = (ai != null && ai.sourceDir != null) ? ai.sourceDir : "";
            File apkFile = srcDir.isEmpty() ? null : new File(srcDir);
            long apkBytes = (apkFile != null && apkFile.isFile()) ? apkFile.length() : -1L;

            String certSha = extractCertSha256(pi);
            boolean isPriority = priorityPkgs.contains(pkg);
            String apkSha = (isPriority && apkFile != null && apkFile.isFile() && apkBytes < 90L * 1024 * 1024)
                    ? sha256File(apkFile) : "";

            tsv.append(pkg).append('\t')
                    .append(verCode).append('\t')
                    .append(verName).append('\t')
                    .append(uid).append('\t')
                    .append(enabledSetting).append('\t')
                    .append(appEnabled).append('\t')
                    .append(isSys).append('\t')
                    .append(isUpdSys).append('\t')
                    .append(installer).append('\t')
                    .append(srcDir).append('\t')
                    .append(apkBytes).append('\t')
                    .append(certSha).append('\t')
                    .append(apkSha).append('\n');

            if (isPriority) {
                summary.append(String.format(Locale.US,
                        "  • %s (v%s / %d) | uid=%d | enabled=%s(%d) | %s | cert=%s\n",
                        pkg, verName, verCode, uid, appEnabled, enabledSetting, srcDir,
                        certSha.length() >= 16 ? certSha.substring(0, 16) + "..." : certSha));

                // Detailed components & permissions dump for priority packages
                appendDetailedPackageComponents(pm, pkg, compDump);

                // Backup actual binary APK!
                if (apkFile != null && apkFile.isFile() && apkFile.canRead()) {
                    boolean coreTarget = pkg.contains("flash") || pkg.contains("fig") || pkg.contains("hebron")
                            || pkg.contains("block") || pkg.contains("lock") || pkg.contains("mdm")
                            || pkg.contains("guard") || pkg.contains("qemay");
                    boolean includeBt = coreTarget ? (apkBytes <= 25L * 1024 * 1024) : (apkBytes <= 10L * 1024 * 1024);
                    if (apkBytes <= 80L * 1024 * 1024) {
                        String safeVer = verName.replaceAll("[^A-Za-z0-9._-]", "_");
                        String entryName = "01_TARGET_APKS/installed/" + pkg + "__v" + safeVer + "__" + verCode + ".apk";
                        zips.putFile(entryName, apkFile, includeBt);
                    }
                    // Also include split APKs if any
                    if (ai.splitSourceDirs != null) {
                        for (int s = 0; s < ai.splitSourceDirs.length; s++) {
                            File splitF = new File(ai.splitSourceDirs[s]);
                            if (splitF.isFile() && splitF.length() <= 30L * 1024 * 1024) {
                                zips.putFile("01_TARGET_APKS/installed/" + pkg + "__split" + s + "_" + splitF.getName(),
                                        splitF, coreTarget && splitF.length() <= 10L * 1024 * 1024);
                            }
                        }
                    }
                }
            }
        }

        // Explicitly also archive raw /system copies of FlashUpdater, FIGService, FIGSimLock, FigAutoUpdate, PackageInstaller, services.jar, etc/fig/Magisk.apk
        String[][] explicitSystemBinaries = {
                {"/system/priv-app/FlashUpdater/FlashUpdater.apk", "01_TARGET_APKS/system_raw/priv-app_FlashUpdater.apk", "true"},
                {"/system/app/FlashUpdater/FlashUpdater.apk", "01_TARGET_APKS/system_raw/app_FlashUpdater.apk", "true"},
                {"/system/priv-app/SimBlocker/SimBlocker.apk", "01_TARGET_APKS/system_raw/priv-app_SimBlocker.apk", "true"},
                {"/system/priv-app/FIGService/FIGService.apk", "01_TARGET_APKS/system_raw/priv-app_FIGService.apk", "true"},
                {"/system/priv-app/FIGSimLock/FIGSimLock.apk", "01_TARGET_APKS/system_raw/priv-app_FIGSimLock.apk", "true"},
                {"/system/app/FigAutoUpdate/FigAutoUpdate.apk", "01_TARGET_APKS/system_raw/app_FigAutoUpdate.apk", "true"},
                {"/system/app/ContactGuard/ContactGuard.apk", "01_TARGET_APKS/system_raw/app_ContactGuard.apk", "true"},
                {"/system/app/FMS/FMS.apk", "01_TARGET_APKS/system_raw/app_FMS.apk", "true"},
                {"/system/app/FIGShare/FIGShare.apk", "01_TARGET_APKS/system_raw/app_FIGShare.apk", "true"},
                {"/system/priv-app/PackageInstaller/PackageInstaller.apk", "01_TARGET_APKS/system_raw/priv-app_PackageInstaller.apk", "true"},
                {"/system/xbin/magisk", "01_TARGET_APKS/system_raw/system_xbin_magisk.bin", "true"},
                {"/system/framework/services.jar", "01_TARGET_APKS/system_raw/system_framework_services.jar", "false"},
                {"/system/etc/fig/Magisk.apk", "01_TARGET_APKS/system_raw/system_etc_fig_Magisk.apk", "false"}
        };

        summary.append("\n--- קובצי ליבה במחיצת /system (גודל + SHA-256) ---\n");
        for (String[] item : explicitSystemBinaries) {
            File f = new File(item[0]);
            if (f.isFile() && f.canRead()) {
                String sha = sha256File(f);
                summary.append(String.format(Locale.US, "  • %s (%d bytes) sha256=%s\n", item[0], f.length(), sha));
                zips.putFile(item[1], f, "true".equals(item[2]));
            } else {
                summary.append("  • ").append(item[0]).append(" — לא קיים\n");
            }
        }

        zips.putTextBoth("02_PACKAGE_METADATA/packages_inventory.tsv", tsv.toString());
        zips.putTextBoth("02_PACKAGE_METADATA/priority_packages_components.txt", compDump.toString());
    }

    private static void appendDetailedPackageComponents(PackageManager pm, String pkg, StringBuilder out) {
        try {
            int flags = PackageManager.GET_PERMISSIONS
                    | PackageManager.GET_RECEIVERS
                    | PackageManager.GET_SERVICES
                    | PackageManager.GET_ACTIVITIES
                    | PackageManager.GET_PROVIDERS
                    | PackageManager.MATCH_DISABLED_COMPONENTS
                    | PackageManager.MATCH_UNINSTALLED_PACKAGES;
            PackageInfo pi = pm.getPackageInfo(pkg, flags);
            out.append("============================================================\n")
                    .append("PACKAGE: ").append(pkg)
                    .append(" | ver=").append(pi.versionName)
                    .append(" | sharedUserId=").append(pi.sharedUserId).append("\n");
            if (pi.applicationInfo != null) {
                out.append("  sourceDir=").append(pi.applicationInfo.sourceDir)
                        .append(" | dataDir=").append(pi.applicationInfo.dataDir)
                        .append(" | targetSdk=").append(pi.applicationInfo.targetSdkVersion)
                        .append(" | minSdk=").append(Build.VERSION.SDK_INT >= 24 ? pi.applicationInfo.minSdkVersion : -1)
                        .append("\n");
            }
            if (pi.requestedPermissions != null) {
                out.append("  Permissions:\n");
                for (int i = 0; i < pi.requestedPermissions.length; i++) {
                    boolean granted = pi.requestedPermissionsFlags != null
                            && (pi.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
                    out.append("    ").append(granted ? "[GRANTED] " : "[DENIED ] ")
                            .append(pi.requestedPermissions[i]).append("\n");
                }
            }
            if (pi.activities != null) {
                out.append("  Activities:\n");
                for (ActivityInfo a : pi.activities) {
                    out.append("    ").append(a.name).append(" (exported=").append(a.exported)
                            .append(", enabled=").append(a.enabled).append(", perm=").append(a.permission).append(")\n");
                }
            }
            if (pi.receivers != null) {
                out.append("  Receivers:\n");
                for (ActivityInfo r : pi.receivers) {
                    out.append("    ").append(r.name).append(" (exported=").append(r.exported)
                            .append(", enabled=").append(r.enabled).append(", perm=").append(r.permission).append(")\n");
                }
            }
            if (pi.services != null) {
                out.append("  Services:\n");
                for (ServiceInfo s : pi.services) {
                    out.append("    ").append(s.name).append(" (exported=").append(s.exported)
                            .append(", enabled=").append(s.enabled).append(", perm=").append(s.permission).append(")\n");
                }
            }
            if (pi.providers != null) {
                out.append("  Providers:\n");
                for (ProviderInfo p : pi.providers) {
                    out.append("    ").append(p.name).append(" auth=").append(p.authority)
                            .append(" (exported=").append(p.exported).append(")\n");
                }
            }
            out.append("\n");
        } catch (Throwable t) {
            out.append("PACKAGE ").append(pkg).append(" component read error: ").append(t).append("\n\n");
        }
    }

    private static void collectSystemPartitionArtifacts(DualZip zips, StringBuilder summary) {
        // Copy all text/config files under /system/etc/init, /vendor/etc/init, /product/etc/init, permissions, default-permissions, sysconfig, bluetooth
        String[] configDirs = {
                "/system/etc/init",
                "/vendor/etc/init",
                "/product/etc/init",
                "/system/etc/permissions",
                "/system/etc/default-permissions",
                "/system/etc/sysconfig",
                "/product/etc/sysconfig",
                "/system/etc/bluetooth"
        };
        for (String dirPath : configDirs) {
            copyDirectoryFilesToZip(new File(dirPath), "03_SYSTEM_CONFIGS_AND_INIT" + dirPath, zips, 2 * 1024 * 1024, true, 3);
        }

        // Prop & single files
        String[] singleFiles = {
                "/system/etc/init/fig_magisk_setup.sh",
                "/system/etc/init/fig_magisk_setup.rc",
                "/system/build.prop",
                "/vendor/build.prop",
                "/product/build.prop",
                "/system/system_ext/build.prop",
                "/system/etc/prop.default",
                "/system/etc/hosts",
                "/system/preload/.hebron_list",
                "/init.environ.rc"
        };
        for (String fp : singleFiles) {
            File f = new File(fp);
            if (f.isFile() && f.canRead()) {
                zips.putFile("03_SYSTEM_CONFIGS_AND_INIT" + fp, f, true);
            }
        }

        // SHA-256 + byte size inventory of /system/priv-app, /system/app, /system/preload, /product/overlay, /system/xbin
        StringBuilder sysManifest = new StringBuilder("=== System Partition Binaries SHA-256 Manifest ===\n");
        String[] scanRoots = {"/system/priv-app", "/system/app", "/system/preload", "/product/overlay", "/system/xbin", "/system/etc/fig"};
        for (String sr : scanRoots) {
            appendDirHashManifest(new File(sr), sysManifest, 3);
        }
        File svcJar = new File("/system/framework/services.jar");
        if (svcJar.isFile() && svcJar.canRead()) {
            sysManifest.append(String.format(Locale.US, "%s\t%d\t%s\n",
                    svcJar.getAbsolutePath(), svcJar.length(), sha256File(svcJar)));
        }
        zips.putTextBoth("03_SYSTEM_CONFIGS_AND_INIT/system_files_sha256_manifest.txt", sysManifest.toString());
    }

    private static void copyDirectoryFilesToZip(File dir, String zipPrefix, DualZip zips, long maxFileBytes, boolean includeBt, int maxDepth) {
        if (maxDepth < 0 || dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File c : children) {
            if (c.isDirectory()) {
                copyDirectoryFilesToZip(c, zipPrefix + "/" + c.getName(), zips, maxFileBytes, includeBt, maxDepth - 1);
            } else if (c.isFile() && c.canRead() && c.length() <= maxFileBytes) {
                zips.putFile(zipPrefix + "/" + c.getName(), c, includeBt);
            }
        }
    }

    private static void appendDirHashManifest(File dir, StringBuilder out, int maxDepth) {
        if (maxDepth < 0 || dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File c : children) {
            if (c.isDirectory()) {
                appendDirHashManifest(c, out, maxDepth - 1);
            } else if (c.isFile()) {
                long len = c.length();
                // Compute SHA-256 for files up to 60MB; for huge >60MB preload APKs record exact byte size + mtime so dump stays fast
                String hash = (c.canRead() && len <= 60L * 1024 * 1024) ? sha256File(c) : ("SKIPPED_LARGE_" + len + "B");
                out.append(c.getAbsolutePath()).append('\t').append(len).append('\t').append(hash).append('\n');
            }
        }
    }

    /**
     * Builds ONE self-contained read-only root shell script that copies all protected
     * root files (/data/adb, /debug_ramdisk, /data/system, /data/data/<priorityPkgs>, proinfo, boot header,
     * dumpsys, iptables, logcat, dmesg) into stagePath and chowns them to appUid for SELinux-clean Java reading.
     */
    private static String buildRootStagingScript(String stagePath, int appUid, Set<String> priorityPkgs) {
        StringBuilder sb = new StringBuilder();
        sb.append("STAGE=\"").append(stagePath).append("\"\n");
        sb.append("rm -rf \"$STAGE\" 2>/dev/null; mkdir -p \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK\" \"$STAGE/05_DATA_SYSTEM_POLICIES\" \"$STAGE/06_APP_PRIVATE_DATA\" \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS\"\n");

        // 04: Ramdisk, Magisk DB, service.d, post-fs-data.d, modules, proinfo, boot partition listing
        sb.append("echo '--- Root Context ---' > \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\"\n");
        sb.append("id >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\" 2>&1\n");
        sb.append("id -Z >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\" 2>&1\n");
        sb.append("getenforce >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\" 2>&1\n");
        sb.append("uname -a >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\" 2>&1\n");
        sb.append("ls -la / /debug_ramdisk /debug_ramdisk/.magisk /data/adb /data/adb/service.d /data/adb/post-fs-data.d /data/adb/modules /dev/block/by-name >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/root_env.txt\" 2>&1\n");

        sb.append("mkdir -p \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/debug_ramdisk\"\n");
        sb.append("for F in /debug_ramdisk/magisk /debug_ramdisk/magiskinit /debug_ramdisk/.magisk/config /init.rc /init.environ.rc; do [ -f \"$F\" ] && cp -f \"$F\" \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/debug_ramdisk/$(basename \"$F\")\" 2>/dev/null; done\n");

        sb.append("[ -f /data/adb/magisk.db ] && cp -f /data/adb/magisk.db \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/magisk.db\" 2>/dev/null\n");
        sb.append("[ -f /data/cache/magisk.log ] && cp -f /data/cache/magisk.log \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/magisk.log\" 2>/dev/null\n");
        sb.append("[ -f /data/cache/magisk.log.bak ] && cp -f /data/cache/magisk.log.bak \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/magisk.log.bak\" 2>/dev/null\n");

        // Dump Magisk SQLite tables as plain text
        sb.append("for M in /debug_ramdisk/magisk /system/xbin/magisk /data/adb/magisk/magisk magisk; do\n");
        sb.append("  if [ -x \"$M\" ] || command -v \"$M\" >/dev/null 2>&1; then\n");
        sb.append("    { echo \"magisk_bin=$M\"; \"$M\" -v; \"$M\" -V; echo '=== policies ==='; \"$M\" --sqlite 'SELECT * FROM policies'; echo '=== settings ==='; \"$M\" --sqlite 'SELECT * FROM settings'; echo '=== strings ==='; \"$M\" --sqlite 'SELECT * FROM strings'; echo '=== denylist ==='; \"$M\" --sqlite 'SELECT * FROM denylist'; } > \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/magisk_sqlite_dump.txt\" 2>&1\n");
        sb.append("    break\n");
        sb.append("  fi\n");
        sb.append("done\n");

        // Copy service.d, post-fs-data.d, modules, and /data/adb/magisk scripts
        sb.append("for D in service.d post-fs-data.d modules magisk; do\n");
        sb.append("  if [ -d \"/data/adb/$D\" ]; then\n");
        sb.append("    mkdir -p \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/data_adb_$D\"\n");
        sb.append("    cp -rf \"/data/adb/$D/.\" \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/data_adb_$D/\" 2>/dev/null\n");
        sb.append("  fi\n");
        sb.append("done\n");

        // proinfo first 16KB (burned serial / FLASHUID / burned plastic digits)
        sb.append("if [ -e /dev/block/by-name/proinfo ]; then\n");
        sb.append("  dd if=/dev/block/by-name/proinfo of=\"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/proinfo_16k.bin\" bs=1024 count=16 2>/dev/null\n");
        sb.append("fi\n");
        sb.append("if [ -e /dev/block/by-name/boot ]; then\n");
        sb.append("  dd if=/dev/block/by-name/boot of=\"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/boot_header_8k.bin\" bs=1024 count=8 2>/dev/null\n");
        sb.append("fi\n");
        sb.append("for VB in /dev/block/by-name/vbmeta /dev/block/by-name/vbmeta_system /dev/block/by-name/vbmeta_vendor; do\n");
        sb.append("  [ -e \"$VB\" ] && dd if=\"$VB\" of=\"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/$(basename \"$VB\")_16k.bin\" bs=1024 count=16 2>/dev/null\n");
        sb.append("done\n");
        sb.append("{ echo '=== blockdev & filesystem audit ==='; for P in /dev/block/by-name/system /dev/block/by-name/boot /dev/block/by-name/vbmeta /dev/block/dm-0 /dev/block/dm-1 /dev/block/dm-2; do [ -e \"$P\" ] && echo \"$P ro=$(blockdev --getro \"$P\" 2>&1) sz=$(blockdev --getsize64 \"$P\" 2>&1)\"; done; tune2fs -l /dev/block/by-name/system 2>/dev/null | head -n 45; } > \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/avb_and_fs_audit.txt\" 2>&1\n");
        // Check if magiskboot exists to inspect boot ramdisk cpio entries (read-only in temp dir!)
        sb.append("for MB in /data/adb/magisk/magiskboot /debug_ramdisk/magiskboot; do\n");
        sb.append("  if [ -x \"$MB\" ] && [ -e /dev/block/by-name/boot ]; then\n");
        sb.append("    BTMP=\"/data/local/tmp/fig_boot_ro_$$\"; mkdir -p \"$BTMP\"; cd \"$BTMP\" && dd if=/dev/block/by-name/boot of=boot.img bs=1048576 count=32 2>/dev/null && \"$MB\" unpack boot.img > \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/boot_unpack.txt\" 2>&1\n");
        sb.append("    if [ -f ramdisk.cpio ]; then \"$MB\" cpio ramdisk.cpio test >> \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/boot_unpack.txt\" 2>&1; cp -f ramdisk.cpio \"$STAGE/04_ROOT_RAMDISK_AND_MAGISK/boot_ramdisk.cpio\" 2>/dev/null; fi\n");
        sb.append("    cd /; rm -rf \"$BTMP\" 2>/dev/null; break\n");
        sb.append("  fi\n");
        sb.append("done\n");

        // 05: /data/system policies, owners, packages.xml, restrictions, adb_keys
        String[] dataSysFiles = {
                "/data/system/device_owner_2.xml",
                "/data/system/device_policies.xml",
                "/data/system/packages.xml",
                "/data/system/packages.list",
                "/data/system/packages-warnings.xml",
                "/data/system/appops.xml",
                "/data/system/users/0.xml",
                "/data/system/users/0/package-restrictions.xml",
                "/data/system/users/0/runtime-permissions.xml",
                "/data/system/users/0/settings_global.xml",
                "/data/system/users/0/settings_secure.xml",
                "/data/system/users/0/settings_system.xml",
                "/data/system/flash_allow_adb",
                "/data/system/flash_adb_install_lease",
                "/data/misc/adb/adb_keys"
        };
        for (String dsf : dataSysFiles) {
            String flat = dsf.substring(1).replace('/', '_');
            sb.append("[ -f \"").append(dsf).append("\" ] && cp -f \"").append(dsf)
                    .append("\" \"$STAGE/05_DATA_SYSTEM_POLICIES/").append(flat).append("\" 2>/dev/null\n");
        }
        sb.append("ls -la /data/system /data/system/users/0 /data/misc/adb > \"$STAGE/05_DATA_SYSTEM_POLICIES/data_system_ls.txt\" 2>&1\n");

        // 06: Private app configs (shared_prefs, databases, files <= 5MB) for all priority packages!
        for (String pkg : priorityPkgs) {
            String safePkg = pkg.replaceAll("[^A-Za-z0-9._-]", "_");
            sb.append("for BASE in \"/data/data/").append(safePkg).append("\" \"/data/user_de/0/").append(safePkg).append("\"; do\n");
            sb.append("  if [ -d \"$BASE\" ]; then\n");
            sb.append("    TAG=$(echo \"$BASE\" | grep -q user_de && echo de || echo ce)\n");
            sb.append("    DEST=\"$STAGE/06_APP_PRIVATE_DATA/").append(safePkg).append("_${TAG}\"\n");
            sb.append("    mkdir -p \"$DEST\"\n");
            sb.append("    ls -laR \"$BASE\" > \"$DEST/_dir_listing.txt\" 2>&1\n");
            sb.append("    for SUB in shared_prefs databases files app_webview; do\n");
            sb.append("      if [ -d \"$BASE/$SUB\" ]; then\n");
            sb.append("        mkdir -p \"$DEST/$SUB\"\n");
            sb.append("        find \"$BASE/$SUB\" -maxdepth 3 -type f -size -5120k -exec cp -f {} \"$DEST/$SUB/\" \\; 2>/dev/null\n");
            sb.append("      fi\n");
            sb.append("    done\n");
            sb.append("  fi\n");
            sb.append("done\n");
        }
        // Also copy any SDCard logs from FlashUpdater or installers if present
        sb.append("for SFL in /sdcard/FlashUpdater/flash.log /sdcard/fig_test_out.txt /system/etc/flash_persistent.log; do\n");
        sb.append("  [ -f \"$SFL\" ] && cp -f \"$SFL\" \"$STAGE/06_APP_PRIVATE_DATA/$(basename \"$SFL\")\" 2>/dev/null\n");
        sb.append("done\n");
        sb.append("if [ -d /sdcard/fig_policy_backup ]; then mkdir -p \"$STAGE/06_APP_PRIVATE_DATA/sdcard_fig_policy_backup\" && cp -rf /sdcard/fig_policy_backup/. \"$STAGE/06_APP_PRIVATE_DATA/sdcard_fig_policy_backup/\" 2>/dev/null; fi\n");

        // 07: Runtime dumpsys, network/iptables, processes, mounts, logcat, dmesg
        sb.append("getprop > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/getprop_root.txt\" 2>&1\n");
        sb.append("{ echo '=== mount ==='; mount; echo '=== df -k ==='; df -k; echo '=== /proc/partitions ==='; cat /proc/partitions; echo '=== /proc/cmdline ==='; cat /proc/cmdline; } > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/mounts_df_partitions.txt\" 2>&1\n");
        sb.append("ps -A -o USER,UID,PID,PPID,VSZ,RSS,S,NAME,ARGS > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/ps_all.txt\" 2>&1 || ps -A > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/ps_all.txt\" 2>&1\n");
        sb.append("dumpsys device_policy > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_device_policy.txt\" 2>&1\n");
        sb.append("dumpsys accessibility > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_accessibility.txt\" 2>&1\n");
        sb.append("dumpsys package > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_package.txt\" 2>&1\n");
        sb.append("dumpsys activity services > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_services.txt\" 2>&1\n");
        sb.append("dumpsys activity broadcasts > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_broadcasts.txt\" 2>&1\n");
        sb.append("{ echo '=== telephony.registry ==='; dumpsys telephony.registry; echo '=== connectivity ==='; dumpsys connectivity; } > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dumpsys_telephony_connectivity.txt\" 2>&1\n");
        sb.append("{ echo '=== iptables -S ==='; iptables -S; echo '=== iptables nat ==='; iptables -t nat -S; echo '=== iptables mangle ==='; iptables -t mangle -S; echo '=== ip6tables -S ==='; ip6tables -S; echo '=== ip addr ==='; ip addr; echo '=== ip route ==='; ip route; echo '=== ip rule ==='; ip rule; } > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/network_iptables.txt\" 2>&1\n");
        sb.append("dmesg > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/dmesg.txt\" 2>&1\n");
        sb.append("logcat -b all -d | tail -c 4000000 > \"$STAGE/07_RUNTIME_DUMPSYS_NET_LOGS/logcat_recent_4mb.txt\" 2>&1\n");

        // Make stage directory 100% readable & owned by our app UID under SELinux enforcing!
        sb.append("chown -R ").append(appUid).append(":").append(appUid).append(" \"$STAGE\" 2>/dev/null\n");
        sb.append("chmod -R u+rwX,go+rX \"$STAGE\" 2>/dev/null\n");
        sb.append("restorecon -R \"$STAGE\" 2>/dev/null\n");
        sb.append("echo 'ROOT_STAGE_COMPLETE'\n");
        return sb.toString();
    }

    private static void packStagedRootDirectory(File stageRoot, DualZip zips) {
        if (stageRoot == null || !stageRoot.isDirectory()) return;
        packStagedRecursive(stageRoot, "", zips);
    }

    private static void packStagedRecursive(File cur, String relPath, DualZip zips) {
        File[] children = cur.listFiles();
        if (children == null) return;
        Arrays.sort(children, Comparator.comparing(File::getName));
        for (File f : children) {
            String entry = relPath.isEmpty() ? f.getName() : (relPath + "/" + f.getName());
            if (f.isDirectory()) {
                packStagedRecursive(f, entry, zips);
            } else if (f.isFile() && f.canRead()) {
                // boot_ramdisk.cpio (~15-30MB) goes into FULL_DUMP; everything else <= 8MB goes into BT_FAST too!
                boolean includeBt = !f.getName().equals("boot_ramdisk.cpio") && f.length() <= 8L * 1024 * 1024;
                zips.putFile(entry, f, includeBt);
            }
        }
    }

    private static void collectNonRootShellFallbacks(DualZip zips) {
        zips.putTextBoth("00_OVERVIEW/getprop_nonroot.txt", runLocalShell("getprop"));
        zips.putTextBoth("00_OVERVIEW/mounts_df_nonroot.txt", runLocalShell("mount; echo '---'; df -k; echo '---'; uname -a; getenforce"));
    }

    private static String runLocalShell(String cmd) {
        try {
            java.lang.Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bos.size() < 2 * 1024 * 1024) {
                    bos.write(buf, 0, n);
                }
            }
            p.waitFor();
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "Shell error: " + t;
        }
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return val == null ? "" : val.toString().trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String extractCertSha256(PackageInfo pi) {
        try {
            Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
                sigs = pi.signingInfo.hasMultipleSigners()
                        ? pi.signingInfo.getApkContentsSigners()
                        : pi.signingInfo.getSigningCertificateHistory();
            }
            if ((sigs == null || sigs.length == 0) && pi.signatures != null) {
                sigs = pi.signatures;
            }
            if (sigs != null && sigs.length > 0 && sigs[0] != null) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                return bytesToHex(md.digest(sigs[0].toByteArray()));
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static String sha256File(File f) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 65536)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return bytesToHex(md.digest());
        } catch (Throwable t) {
            return "ERR";
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hexChars = new char[bytes.length * 2];
        final char[] hexArray = "0123456789abcdef".toCharArray();
        for (int j = 0; j < bytes.length; j++) {
            int v = bytes[j] & 0xFF;
            hexChars[j * 2] = hexArray[v >>> 4];
            hexChars[j * 2 + 1] = hexArray[v & 0x0F];
        }
        return new String(hexChars);
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        try { f.delete(); } catch (Throwable ignored) {}
    }
}
