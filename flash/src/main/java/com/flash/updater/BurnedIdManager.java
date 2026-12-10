package com.flash.updater;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Manages the 4-digit external-screen identity burned persistently into /system:
 *   Primary:   /system/etc/flash_device_id.json
 *   Secondary: /system/app/FlashUpdater/flash_device_id.json
 *
 * Readable without root (0644) so normal startup/checkin never spawns su just to read the ID.
 * Writable/removable ONLY via DirectRoot when instructed by a cryptographically verified server response.
 * Survives factory resets (data wipes) and can never be cleared locally without a server command.
 */
public final class BurnedIdManager {

    public static final String PRIMARY_PATH = "/system/etc/flash_device_id.json";
    public static final String BACKUP_PATH = "/system/app/FlashUpdater/flash_device_id.json";

    public static final class BurnProof {
        public final boolean ok;
        public final String digits;
        public final String verifiedPath;
        public final String backupPath;
        public final boolean backupExists;
        public final String rawJson;
        public final String fileSha256;
        public final String statLine;

        public BurnProof(boolean ok, String digits, String verifiedPath, String backupPath,
                         boolean backupExists, String rawJson, String fileSha256, String statLine) {
            this.ok = ok;
            this.digits = digits != null ? digits : "";
            this.verifiedPath = verifiedPath != null ? verifiedPath : PRIMARY_PATH;
            this.backupPath = backupPath != null ? backupPath : BACKUP_PATH;
            this.backupExists = backupExists;
            this.rawJson = rawJson != null ? rawJson : "";
            this.fileSha256 = fileSha256 != null ? fileSha256 : "";
            this.statLine = statLine != null ? statLine : "";
        }
    }

    private BurnedIdManager() {}

    /**
     * Normalizes 1..4 digits (with optional '#' or spaces) into a canonical 4-digit string (e.g. "412" -> "0412").
     * Returns "" if invalid.
     */
    public static String normalizeDigits4(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("^[#\\s]+", "").replaceAll("\\D", "");
        if (cleaned.isEmpty() || cleaned.length() > 4) return "";
        while (cleaned.length() < 4) {
            cleaned = "0" + cleaned;
        }
        return cleaned;
    }

    /**
     * Reads the 4-digit ID burned in /system (zero root required). Returns "" if not burned.
     */
    public static String readBurnedDigits() {
        String fromPrimary = readDigitsFromFile(new File(PRIMARY_PATH));
        if (!fromPrimary.isEmpty()) return fromPrimary;
        return readDigitsFromFile(new File(BACKUP_PATH));
    }

    private static String readRawStringFromFile(File f) {
        try {
            if (f == null || !f.isFile() || f.length() <= 0 || f.length() > 4096) return "";
            byte[] buf = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int off = 0;
                while (off < buf.length) {
                    int n = fis.read(buf, off, buf.length - off);
                    if (n < 0) break;
                    off += n;
                }
            }
            return new String(buf, StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String readDigitsFromFile(File f) {
        try {
            String raw = readRawStringFromFile(f);
            if (raw.isEmpty()) return "";
            JSONObject obj = new JSONObject(raw);
            return normalizeDigits4(obj.optString("digits", ""));
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Collects verifiable physical read-back proof directly from /system (readable without root,
     * plus SHA-256 and ls -la stat details) so the server can display proof that burning truly succeeded.
     */
    public static BurnProof collectBurnProof(String expectedDigits) {
        String exp = normalizeDigits4(expectedDigits);
        try {
            File f1 = new File(PRIMARY_PATH);
            File f2 = new File(BACKUP_PATH);
            File active = (f1.isFile() && f1.length() > 0) ? f1 : ((f2.isFile() && f2.length() > 0) ? f2 : null);
            if (active == null) {
                return new BurnProof(false, "", PRIMARY_PATH, BACKUP_PATH, false, "", "", "");
            }
            String raw = readRawStringFromFile(active);
            String parsedDigits = "";
            if (!raw.isEmpty()) {
                JSONObject obj = new JSONObject(raw);
                parsedDigits = normalizeDigits4(obj.optString("digits", ""));
            }
            String sha = "";
            try {
                sha = SignatureVerifier.fileSha256Hex(active);
            } catch (Throwable ignored) {}

            String stat = "";
            try {
                if (DirectRoot.hasRoot()) {
                    DirectRoot.Result r = DirectRoot.run(Cmds.statBurnedDeviceIdFiles());
                    if (r.out != null) stat = r.out.trim();
                }
            } catch (Throwable ignored) {}
            if (stat.isEmpty()) {
                stat = active.getAbsolutePath() + " size=" + active.length() + " mtime=" + active.lastModified();
            }

            boolean ok = !parsedDigits.isEmpty() && (exp.isEmpty() || exp.equals(parsedDigits));
            return new BurnProof(ok, parsedDigits, active.getAbsolutePath(), BACKUP_PATH, f2.isFile(), raw, sha, stat);
        } catch (Throwable t) {
            FlashLog.log("collectBurnProof warning: " + t.getMessage());
            return new BurnProof(false, "", PRIMARY_PATH, BACKUP_PATH, false, "", "", "");
        }
    }

    /**
     * Burns the 4-digit ID into /system via DirectRoot and verifies read-back.
     */
    public static synchronized boolean burnDigits(Context context, String rawDigits) {
        String digits4 = normalizeDigits4(rawDigits);
        if (digits4.isEmpty()) return false;

        try {
            if (!DirectRoot.hasRoot()) {
                FlashLog.log("BurnedIdManager: אין הרשאת root לצריבת #" + digits4);
                return false;
            }
            String hwSn = context != null ? RegistrationManager.getHardwareSerial(context) : "";
            String safeSn = hwSn != null ? hwSn.replaceAll("[^A-Za-z0-9._-]", "") : "";

            JSONObject json = new JSONObject();
            json.put("digits", digits4);
            json.put("burned_at", System.currentTimeMillis());
            if (!safeSn.isEmpty()) {
                json.put("sn", safeSn);
            }

            DirectRoot.Result res = DirectRoot.run(Cmds.burnDeviceIdJson(json.toString()));
            String verify = readBurnedDigits();
            if (digits4.equals(verify)) {
                FlashLog.log("BurnedIdManager: נצרבו בהצלחה 4 הספרות #" + digits4 + " למחיצת המערכת (/system)");
                return true;
            }
            FlashLog.log("BurnedIdManager: אימות צריבת #" + digits4 + " נכשל (rc=" + res.code + ", out=" + res.out + ")");
            return false;
        } catch (Throwable t) {
            FlashLog.log("BurnedIdManager burn error: " + t.getMessage());
            return false;
        }
    }

    /**
     * Removes the burned 4-digit ID from /system ONLY upon explicit server instruction ('CLEAR' or 'self_remove').
     */
    public static synchronized boolean clearBurnedDigits() {
        try {
            if (readBurnedDigits().isEmpty()) return true;
            if (!DirectRoot.hasRoot()) return false;
            DirectRoot.Result res = DirectRoot.run(Cmds.clearBurnedDeviceId());
            boolean cleared = readBurnedDigits().isEmpty();
            if (cleared) {
                FlashLog.log("BurnedIdManager: צריבת 4 הספרות נמחקה ממחיצת המערכת בהוראת השרת");
            } else {
                FlashLog.log("BurnedIdManager: מחיקת הצריבה נכשלה (rc=" + res.code + ")");
            }
            return cleared;
        } catch (Throwable t) {
            FlashLog.log("BurnedIdManager clear error: " + t.getMessage());
            return false;
        }
    }
}
