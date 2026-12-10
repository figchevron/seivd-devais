package com.flash.updater;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Runs shell commands as root through this app's OWN Magisk grant (su),
 * NOT through FIG Service.
 *
 * IMPORTANT: on this device `su` is NOT in the app PATH — the only su binary is
 * /debug_ramdisk/su (what FIG uses). So we try the full path first and fall back.
 * Reads output BEFORE waitFor() to avoid the pipe-deadlock the old FIG code had.
 */
public final class DirectRoot {

    /** su locations to try, in order. /debug_ramdisk/su is the Magisk su on this ROM. */
    private static final String[] SU_PATHS = {
            "/debug_ramdisk/su", "su", "/system/xbin/su", "/system/bin/su", "/sbin/su"
    };

    private static volatile String workingSu = null;

    public static final class Result {
        public int code = -1;
        public String out = "";
        public boolean ok() { return code == 0; }
    }

    private DirectRoot() {}

    /** Run {@code command} as root. Blocking — call off the main thread. */
    public static Result run(String command) {
        // Use the su path that worked last time, if any.
        if (workingSu != null) {
            Result r = tryOne(workingSu, command);
            if (r != null) return r;
            workingSu = null;
        }
        Result last = new Result();
        last.out = "no su found";
        for (String su : SU_PATHS) {
            Result r = tryOne(su, command);
            if (r != null) {
                workingSu = su;
                return r;
            }
        }
        return last;
    }

    /** Returns the Result if {@code su} exists and ran; null if that su binary wasn't found. */
    private static Result tryOne(String su, String command) {
        Result r = new Result();
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder(su, "-c", command)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            r.code = p.waitFor();
            r.out = sb.toString();
            return r;
        } catch (java.io.IOException e) {
            // This su path doesn't exist / isn't executable — signal "try next".
            return null;
        } catch (Exception e) {
            r.out = "ERROR: " + e.getMessage();
            r.code = -1;
            return r;
        }
    }

    /** True if this app currently holds root (its Magisk grant is active). */
    public static boolean hasRoot() {
        Result r = run("id -u");
        return r.out != null && r.out.trim().startsWith("0");
    }
}
