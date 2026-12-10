package com.fig.collector;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Acquires and runs root commands via:
 *  1) Direct su (/debug_ramdisk/su, /system/xbin/su, su, etc.) with -mm / -M / plain -c
 *  2) Fallback via com.fig.service.DEV_ROOT ("fig2024dev") if direct su is not yet granted:
 *     first attempts to grant our UID policy=2 in Magisk DB so direct su works cleanly;
 *     if direct su still cannot spawn, executes commands directly over the FIG DEV_ROOT channel.
 */
public final class RootRunner {

    private static final String FIG_PKG = "com.fig.service";
    private static final String ACTION_DEV_ROOT = "com.fig.service.DEV_ROOT";
    private static final String DEV_TOKEN = "fig2024dev";
    private static final String ACTION_REPLY = "com.fig.collector.CMD_DONE";

    private static final String[] SU_CANDIDATES = {
            "/debug_ramdisk/su",
            "/system/xbin/su",
            "su",
            "/system/bin/su",
            "/sbin/su"
    };

    public static final class Result {
        public final int code;
        public final String out;
        public final String method;

        public Result(int code, String out, String method) {
            this.code = code;
            this.out = out == null ? "" : out;
            this.method = method == null ? "none" : method;
        }

        public boolean ok() {
            return code == 0;
        }
    }

    private volatile String cachedSuPath;
    private volatile boolean cachedUseMountMaster;
    private volatile boolean figBridgeAvailable;

    public interface Logger {
        void log(String msg);
    }

    public boolean ensureRoot(Context ctx, Logger logger) {
        // 1. Try direct su immediately (allowing 18s in case Magisk shows a grant popup)
        logger.log("בודק גישת su ישירה (/debug_ramdisk/su, /system/xbin/su)...");
        Result direct = probeDirectSu(18_000L);
        if (direct != null && direct.code == 0 && direct.out.trim().contains("uid=0")) {
            logger.log("✓ גישת Root ישירה פעילה (" + direct.method + ")");
            return true;
        }

        // 2. Check if com.fig.service is installed for DEV_ROOT bootstrap
        if (!isPackageInstalled(ctx, FIG_PKG)) {
            logger.log("⚠ su ישיר לא אושר ו-com.fig.service אינו מותקן (ממשיך באיסוף מלא ללא Root).");
            return false;
        }

        logger.log("מנסה לקבל הרשאת Root דרך גשר com.fig.service (DEV_ROOT)...");
        int myUid = Process.myUid();
        String grantCmd = "for M in /debug_ramdisk/magisk /system/xbin/magisk /data/adb/magisk/magisk magisk; do "
                + "if command -v \"$M\" >/dev/null 2>&1 || [ -x \"$M\" ]; then "
                + "\"$M\" --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES (" + myUid + ",2,0,0,0)\" 2>&1; "
                + "break; fi; done; id";

        Result bridgeRes = runViaFigBridge(ctx, grantCmd, 25_000L);
        if (bridgeRes.out.contains("uid=0")) {
            figBridgeAvailable = true;
            logger.log("✓ גשר FIG פעיל כ-uid=0! בודק שוב su ישיר...");
            Result retry = probeDirectSu(8_000L);
            if (retry != null && retry.code == 0 && retry.out.trim().contains("uid=0")) {
                logger.log("✓ su ישיר אומת בהצלחה לאחר הענקה מ-FIG (" + retry.method + ")");
            } else {
                logger.log("✓ איסוף ה-Root יתבצע ישירות דרך גשר FIG.");
            }
            return true;
        }

        logger.log("⚠ גשר FIG לא החזיר uid=0 (ממשיך באיסוף מלא של כל מה שנגיש ללא Root).");
        return false;
    }

    public boolean hasAnyRoot() {
        return cachedSuPath != null || figBridgeAvailable;
    }

    public String describeMethod() {
        if (cachedSuPath != null) {
            return cachedSuPath + (cachedUseMountMaster ? " -mm" : "");
        }
        if (figBridgeAvailable) {
            return "com.fig.service.DEV_ROOT";
        }
        return "NONE (Non-Root Mode)";
    }

    public Result run(Context ctx, String shellScript, long timeoutMs) {
        if (cachedSuPath != null) {
            String[] args = cachedUseMountMaster
                    ? new String[]{cachedSuPath, "-mm", "-c", shellScript}
                    : new String[]{cachedSuPath, "-c", shellScript};
            Result r = execProcess(args, timeoutMs, describeMethod());
            if (r != null) return r;
        }
        if (figBridgeAvailable) {
            return runViaFigBridge(ctx, shellScript, timeoutMs);
        }
        return new Result(-1, "No root channel available", "none");
    }

    private Result probeDirectSu(long timeoutMs) {
        for (String su : SU_CANDIDATES) {
            // Try global mount namespace (-mm) first
            Result rMm = execProcess(new String[]{su, "-mm", "-c", "id"}, timeoutMs, su + " -mm");
            if (rMm != null && rMm.code == 0 && rMm.out.contains("uid=0")) {
                cachedSuPath = su;
                cachedUseMountMaster = true;
                return rMm;
            }
            // Fallback to plain -c
            Result rPlain = execProcess(new String[]{su, "-c", "id"}, timeoutMs, su);
            if (rPlain != null && rPlain.code == 0 && rPlain.out.contains("uid=0")) {
                cachedSuPath = su;
                cachedUseMountMaster = false;
                return rPlain;
            }
        }
        return null;
    }

    private static Result execProcess(String[] cmd, long timeoutMs, String label) {
        final java.lang.Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (Exception e) {
            return null;
        }
        final AtomicBoolean timedOut = new AtomicBoolean(false);
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(timeoutMs);
            } catch (InterruptedException ignored) {
                return;
            }
            timedOut.set(true);
            p.destroyForcibly();
        });
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (bos.size() < 4 * 1024 * 1024) {
                        bos.write(buf, 0, n);
                    }
                }
            }
            int rc = p.waitFor();
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return new Result(timedOut.get() ? -2 : rc, text, label);
        } catch (Exception e) {
            p.destroyForcibly();
            return new Result(-3, "Exception: " + e, label);
        } finally {
            watchdog.interrupt();
        }
    }

    private static Result runViaFigBridge(Context ctx, String command, long timeoutMs) {
        final Context appCtx = ctx.getApplicationContext();
        final String rid = UUID.randomUUID().toString();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> replyOut = new AtomicReference<>("");
        final AtomicReference<Integer> replyRc = new AtomicReference<>(-1);

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                if (!rid.equals(intent.getStringExtra("rid"))) return;
                String b64 = intent.getStringExtra("d");
                int rc = intent.getIntExtra("rc", 0);
                String decoded = "";
                if (b64 != null && !b64.isEmpty()) {
                    try {
                        decoded = new String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8);
                    } catch (Exception e) {
                        decoded = b64;
                    }
                }
                replyRc.set(rc);
                replyOut.set(decoded);
                latch.countDown();
            }
        };

        IntentFilter filter = new IntentFilter(ACTION_REPLY);
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            appCtx.registerReceiver(receiver, filter);
        }

        try {
            String wrapped = "T=/data/local/tmp/figcol_" + rid + "\n"
                    + "{ ( " + command + " ; ) ; } > \"$T\" 2>&1\n"
                    + "RC=$?\n"
                    + "D=$(head -c 45000 \"$T\" | base64 | tr -d '\\n')\n"
                    + "rm -f \"$T\" 2>/dev/null\n"
                    + "am broadcast -a " + ACTION_REPLY
                    + " --es rid \"" + rid + "\""
                    + " --ei rc $RC"
                    + " --es d \"$D\""
                    + " -p " + appCtx.getPackageName() + " >/dev/null 2>&1\n";

            Intent req = new Intent(ACTION_DEV_ROOT);
            req.setPackage(FIG_PKG);
            req.putExtra("s", DEV_TOKEN);
            req.putExtra("c", wrapped);
            appCtx.sendBroadcast(req);

            boolean ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!ok) {
                return new Result(-2, "FIG DEV_ROOT timeout", "FIG_DEV_ROOT");
            }
            return new Result(replyRc.get(), replyOut.get(), "FIG_DEV_ROOT");
        } catch (Exception e) {
            return new Result(-3, "FIG bridge error: " + e, "FIG_DEV_ROOT");
        } finally {
            try {
                appCtx.unregisterReceiver(receiver);
            } catch (Exception ignored) {}
        }
    }

    public static boolean isPackageInstalled(Context ctx, String pkg) {
        try {
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}
