package com.fig.mdm;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.UserManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Enforces Device Owner restrictions and verifies the unlock password.
 */
public final class PolicyManager {

    private static final String PREFS_NAME = "fig_mdm_prefs";
    private static final String KEY_UNLOCKED_UNTIL = "unlocked_until_ms";

    /** Auto-relock after 10 minutes of unlocked state. */
    public static final long UNLOCK_DURATION_MS = 10 * 60_000L;

    private static final byte[] SALT = new byte[]{
            0x46, 0x49, 0x47, 0x5F, 0x4D, 0x44, 0x4D, 0x5F,
            0x53, 0x41, 0x4C, 0x54, 0x5F, 0x32, 0x30, 0x32
    };

    private static final String EXPECTED_HASH_HEX =
            "50ad5f9336becbb20362e9245a4d5cfcf1956a405007e5cf79f576cc5d83d6cc";

    private PolicyManager() {}

    public static ComponentName adminComponent(Context ctx) {
        return new ComponentName(ctx.getApplicationContext(), MdmAdminReceiver.class);
    }

    public static DevicePolicyManager dpm(Context ctx) {
        return (DevicePolicyManager) ctx.getApplicationContext().getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    public static boolean isDeviceOwner(Context ctx) {
        DevicePolicyManager dpm = dpm(ctx);
        return dpm != null && dpm.isDeviceOwnerApp(ctx.getPackageName());
    }

    public static boolean isUnlocked(Context ctx) {
        long until = prefs(ctx).getLong(KEY_UNLOCKED_UNTIL, 0L);
        return until > System.currentTimeMillis();
    }

    public static long getRemainingUnlockSeconds(Context ctx) {
        long diff = prefs(ctx).getLong(KEY_UNLOCKED_UNTIL, 0L) - System.currentTimeMillis();
        return Math.max(0L, diff / 1000L);
    }

    /** Applies all permanent protection policies (factory reset, safe boot, user creation, apps control). */
    public static void applyAlwaysOnPolicies(Context ctx) {
        DevicePolicyManager dpm = dpm(ctx);
        if (dpm == null || !dpm.isDeviceOwnerApp(ctx.getPackageName())) return;

        ComponentName admin = adminComponent(ctx);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL);
        dpm.setUninstallBlocked(admin, ctx.getPackageName(), true);
    }

    /** Locks app installations and ADB debugging immediately (no password needed). */
    public static void lock(Context ctx) {
        prefs(ctx).edit().putLong(KEY_UNLOCKED_UNTIL, 0L).apply();
        cancelRelockAlarm(ctx);

        DevicePolicyManager dpm = dpm(ctx);
        if (dpm == null || !dpm.isDeviceOwnerApp(ctx.getPackageName())) return;

        applyAlwaysOnPolicies(ctx);
        ComponentName admin = adminComponent(ctx);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY);
        }
        dpm.addUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
    }

    /** Verifies password and unlocks app installations + ADB for UNLOCK_DURATION_MS. */
    public static boolean unlockWithPassword(Context ctx, String password) {
        if (!verifyPassword(password)) {
            return false;
        }
        long until = System.currentTimeMillis() + UNLOCK_DURATION_MS;
        prefs(ctx).edit().putLong(KEY_UNLOCKED_UNTIL, until).apply();

        DevicePolicyManager dpm = dpm(ctx);
        if (dpm != null && dpm.isDeviceOwnerApp(ctx.getPackageName())) {
            applyAlwaysOnPolicies(ctx);
            ComponentName admin = adminComponent(ctx);
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS);
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY);
            }
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
        }

        scheduleRelockAlarm(ctx, until);
        return true;
    }

    /** Removes all restrictions and clears Device Owner so the app can be uninstalled. */
    public static void clearDeviceOwner(Context ctx) {
        prefs(ctx).edit().putLong(KEY_UNLOCKED_UNTIL, 0L).apply();
        cancelRelockAlarm(ctx);

        DevicePolicyManager dpm = dpm(ctx);
        if (dpm == null || !dpm.isDeviceOwnerApp(ctx.getPackageName())) return;

        ComponentName admin = adminComponent(ctx);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_APPS_CONTROL);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS);
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY);
        }
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_DEBUGGING_FEATURES);
        dpm.setUninstallBlocked(admin, ctx.getPackageName(), false);
        dpm.clearDeviceOwnerApp(ctx.getPackageName());
    }

    /** Called on boot / app launch to ensure lock state matches policy. */
    public static void syncState(Context ctx) {
        if (!isUnlocked(ctx)) {
            lock(ctx);
        } else {
            applyAlwaysOnPolicies(ctx);
        }
    }

    public static boolean verifyPassword(String input) {
        if (input == null) return false;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(SALT);
            byte[] hash = md.digest(input.trim().getBytes(StandardCharsets.UTF_8));
            for (int i = 0; i < 10000; i++) {
                md.reset();
                md.update(SALT);
                hash = md.digest(hash);
            }
            return constantTimeEquals(toHex(hash), EXPECTED_HASH_HEX);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void scheduleRelockAlarm(Context ctx, long triggerAtMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = relockPendingIntent(ctx);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
    }

    private static void cancelRelockAlarm(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(relockPendingIntent(ctx));
    }

    private static PendingIntent relockPendingIntent(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), RelockReceiver.class);
        return PendingIntent.getBroadcast(
                ctx.getApplicationContext(),
                1001,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private static SharedPreferences prefs(Context ctx) {
        Context dp = ctx.createDeviceProtectedStorageContext();
        return dp.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
