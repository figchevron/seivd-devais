package com.flash.updater;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;

/**
 * Manages device registration status and credentials locally.
 */
public class RegistrationManager {

    private static final String PREFS_NAME = "flash_registration_prefs";
    private static final String KEY_IS_REGISTERED = "is_registered";
    private static final String KEY_USERNAME = "username";
    private static final String KEY_SERIAL = "device_serial";
    private static final String KEY_REGISTERED_AT = "registered_at";
    private static final String KEY_SERVER_URL = "server_url";
    private static final String KEY_DEVICE_TOKEN = "device_token";
    private static final String KEY_PENDING_SELF_UPDATE = "pending_self_update_version";
    private static final String KEY_BURNED_DIGITS = "burned_digits";

    private final SharedPreferences prefs;

    public RegistrationManager(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isRegistered() {
        return prefs.getBoolean(KEY_IS_REGISTERED, false);
    }

    public void register(String username, String serial) {
        prefs.edit()
                .putBoolean(KEY_IS_REGISTERED, true)
                .putString(KEY_USERNAME, username)
                .putString(KEY_SERIAL, serial)
                .putLong(KEY_REGISTERED_AT, System.currentTimeMillis())
                .apply();
    }

    public String getUsername() {
        return prefs.getString(KEY_USERNAME, "");
    }

    public void updateUsername(String username) {
        if (username != null && !username.trim().isEmpty()) {
            prefs.edit().putString(KEY_USERNAME, username.trim()).apply();
        }
    }

    public String getSerial() {
        String burned = BurnedIdManager.readBurnedDigits();
        String saved = prefs.getString(KEY_SERIAL, "");
        if (!saved.isEmpty()) return saved;
        if (!burned.isEmpty()) return "#" + burned;
        return "";
    }

    public String getBurnedDigits() {
        String sys = BurnedIdManager.readBurnedDigits();
        if (!sys.isEmpty()) return sys;
        return prefs.getString(KEY_BURNED_DIGITS, "");
    }

    public void setBurnedDigits(String digits4) {
        prefs.edit().putString(KEY_BURNED_DIGITS, digits4 != null ? digits4 : "").apply();
    }

    public void saveServerAuth(String serverUrl, String token) {
        prefs.edit()
                .remove(KEY_SERVER_URL)
                .putString(KEY_DEVICE_TOKEN, token != null ? token.trim() : "")
                .apply();
    }

    public String getServerUrl() {
        return FlashServerClient.defaultServerUrl();
    }

    public String getDeviceToken() {
        return prefs.getString(KEY_DEVICE_TOKEN, "");
    }

    public boolean hasServerToken() {
        return !getDeviceToken().isEmpty();
    }

    public void resetForReEnroll() {
        prefs.edit()
                .putBoolean(KEY_IS_REGISTERED, false)
                .remove(KEY_DEVICE_TOKEN)
                .apply();
    }

    /** Persists synchronously (.commit) right before self-update kills our process. */
    public void setPendingSelfUpdateVersion(String version) {
        prefs.edit().putString(KEY_PENDING_SELF_UPDATE, version != null ? version : "").commit();
    }

    public String consumePendingSelfUpdateVersion() {
        String v = prefs.getString(KEY_PENDING_SELF_UPDATE, "");
        if (v != null && !v.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_SELF_UPDATE).apply();
        }
        return v != null ? v : "";
    }

    /**
     * Resolves default device serial number / ID as best as Android allows.
     */
    public static String getBestEffortSerial(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    String s = Build.getSerial();
                    if (s != null && !s.equalsIgnoreCase("unknown")) {
                        return s;
                    }
                } catch (SecurityException ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        // Fallback to Android ID
        try {
            String androidId = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
            if (androidId != null && !androidId.isEmpty()) {
                return "ID-" + androidId.toUpperCase();
            }
        } catch (Throwable ignored) {
        }

        return "FIG-" + Build.MODEL.replace(" ", "_");
    }

    /**
     * Resolves the device's hardware serial number (SN), trying Build.getSerial()
     * and falling back to ro.serialno via SystemProperties.
     */
    public static String getHardwareSerial(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    String s = Build.getSerial();
                    if (s != null && !s.isEmpty() && !s.equalsIgnoreCase("unknown")) {
                        return s;
                    }
                } catch (SecurityException ignored) {
                }
            } else {
                @SuppressWarnings("deprecation")
                String s = Build.SERIAL;
                if (s != null && !s.isEmpty() && !s.equalsIgnoreCase("unknown")) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String sn = (String) sp.getMethod("get", String.class, String.class)
                    .invoke(null, "ro.serialno", "");
            if (sn != null && !sn.isEmpty() && !sn.equalsIgnoreCase("unknown")) {
                return sn;
            }
        } catch (Throwable ignored) {
        }

        return "לא זמין";
    }
}
