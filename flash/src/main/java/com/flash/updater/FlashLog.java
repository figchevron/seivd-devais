package com.flash.updater;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Writes private internal logs under the app's own internal storage
 * (/data/user/0/com.flash.updater/files/logs/, mode 0700/0600) so they are
 * completely hidden from the file manager, other apps, USB/MTP, and non-root ADB.
 * Falls back to root-only /data/misc/flash_logs (0700/0600) if CE storage is locked.
 * Mirrors to logcat ONLY in DEBUG builds.
 */
final class FlashLog {

    private static final String DEFAULT_PRIVATE_DIR = "/data/user/0/com.flash.updater/files/logs";
    private static final String ROOT_FALLBACK_DIR   = "/data/misc/flash_logs";
    private static final String MAIN_LOG_NAME       = "flash.log";
    private static final String REMOTE_LOG_NAME     = "flash_remote.log";

    private static final String LEGACY_PUBLIC_DIR        = "/sdcard/FlashUpdater";
    private static final String LEGACY_REMOTE_PUBLIC_LOG = "/sdcard/Download/flash_remote.log";

    private static final long MAX_LOG_BYTES        = 300_000L;
    private static final long MAX_REMOTE_LOG_BYTES = 200_000L;

    private static volatile File privateLogDir = new File(DEFAULT_PRIVATE_DIR);
    private static final AtomicBoolean legacyCleanupScheduled = new AtomicBoolean(false);

    private static final ExecutorService LOG_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashLogWriter");
        t.setDaemon(true);
        return t;
    });

    private FlashLog() {}

    /**
     * Binds the private internal log directory from Context and deletes any leftover
     * legacy log files from /sdcard once per process.
     */
    static void init(Context context) {
        if (context != null) {
            try {
                File filesDir = context.getApplicationContext().getFilesDir();
                if (filesDir != null) {
                    privateLogDir = new File(filesDir, "logs");
                }
            } catch (Throwable ignored) {}
        }
        if (legacyCleanupScheduled.compareAndSet(false, true)) {
            LOG_EXECUTOR.execute(FlashLog::cleanupLegacyPublicLogs);
        }
    }

    /**
     * Append one timestamped line to the private flash.log with automatic 300KB rotation.
     */
    static void log(final String msg) {
        if (BuildConfig.DEBUG) {
            Log.i("Flash", msg);
        }
        final String line = "[" + ts("MM-dd HH:mm:ss") + "] " + msg;
        LOG_EXECUTOR.execute(() -> writeLine(MAIN_LOG_NAME, line, MAX_LOG_BYTES));
    }

    /**
     * Append one timestamped line to the private flash_remote.log with automatic 200KB rotation.
     */
    static void logRemote(final String msg) {
        final String line = ts("yyyy-MM-dd HH:mm:ss") + " | " + msg;
        LOG_EXECUTOR.execute(() -> writeLine(REMOTE_LOG_NAME, line, MAX_REMOTE_LOG_BYTES));
    }

    private static void writeLine(String fileName, String line, long maxBytes) {
        if (writeDirectJava(fileName, line, maxBytes)) return;
        try {
            String targetFile = ROOT_FALLBACK_DIR + "/" + fileName;
            DirectRoot.run("mkdir -p " + ROOT_FALLBACK_DIR + " 2>/dev/null; "
                    + "chmod 700 " + ROOT_FALLBACK_DIR + " 2>/dev/null; "
                    + "printf '%s\\n' " + shq(line) + " >> " + targetFile + " 2>/dev/null; "
                    + "chmod 600 " + targetFile + " 2>/dev/null");
        } catch (Exception ignored) {}
    }

    private static boolean writeDirectJava(String fileName, String line, long maxBytes) {
        try {
            File dir = privateLogDir;
            if (dir == null) return false;
            if (!dir.exists() && !dir.mkdirs()) return false;
            File f = new File(dir, fileName);
            if (f.exists() && f.length() > maxBytes) {
                trimLogFile(f, maxBytes);
            }
            try (FileOutputStream fos = new FileOutputStream(f, true)) {
                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void cleanupLegacyPublicLogs() {
        try {
            File legacyRemote = new File(LEGACY_REMOTE_PUBLIC_LOG);
            if (legacyRemote.exists()) legacyRemote.delete();
            File legacyDir = new File(LEGACY_PUBLIC_DIR);
            if (legacyDir.exists()) {
                File[] children = legacyDir.listFiles();
                if (children != null) {
                    for (File c : children) {
                        try { c.delete(); } catch (Throwable ignored) {}
                    }
                }
                legacyDir.delete();
            }
        } catch (Throwable ignored) {}
        try {
            if (DirectRoot.hasRoot()) {
                DirectRoot.run("rm -rf " + LEGACY_PUBLIC_DIR + " " + LEGACY_REMOTE_PUBLIC_LOG + " 2>/dev/null || true");
            }
        } catch (Throwable ignored) {}
    }

    private static void trimLogFile(File f, long maxBytes) {
        try {
            long len = f.length();
            long keep = maxBytes / 2;
            if (len <= keep) return;
            byte[] tail = new byte[(int) keep];
            try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                raf.seek(len - keep);
                raf.readFully(tail);
            }
            int nl = 0;
            while (nl < tail.length && tail[nl] != '\n') nl++;
            int start = (nl < tail.length - 1) ? nl + 1 : 0;
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write(tail, start, tail.length - start);
            }
        } catch (Throwable ignored) {}
    }

    /** Read the whole private log back (for internal diagnostics). Blocking — call off main thread. */
    static String read() {
        try {
            File f = new File(privateLogDir, MAIN_LOG_NAME);
            if (f.exists() && f.canRead()) {
                byte[] buf = new byte[(int) Math.min(f.length(), MAX_LOG_BYTES)];
                try (FileInputStream fis = new FileInputStream(f)) {
                    int n = fis.read(buf);
                    if (n > 0) return new String(buf, 0, n, StandardCharsets.UTF_8);
                }
                return "(הלוג ריק)";
            }
        } catch (Throwable ignored) {}
        try {
            DirectRoot.Result r = DirectRoot.run("cat " + ROOT_FALLBACK_DIR + "/" + MAIN_LOG_NAME + " 2>&1");
            return (r.out == null || r.out.isEmpty()) ? "(הלוג ריק)" : r.out;
        } catch (Exception e) {
            return "שגיאת קריאת לוג: " + e;
        }
    }

    private static String ts(String pattern) {
        return new SimpleDateFormat(pattern, Locale.US).format(new Date());
    }

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
