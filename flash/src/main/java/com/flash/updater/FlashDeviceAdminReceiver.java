package com.flash.updater;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Device-admin entry point so this app can hold the Device Owner / IT-manager role.
 * Uses the same component name the system expects for com.flash.updater.
 *
 * Skeleton: fill in policy-enforcement callbacks as needed (the exact behaviour is
 * defined elsewhere).
 */
public class FlashDeviceAdminReceiver extends DeviceAdminReceiver {

    private static final String TAG = "Flash";

    @Override
    public void onEnabled(Context context, Intent intent) {
        Log.i(TAG, "Device admin enabled (initial stub — no lockdown applied)");
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        Log.i(TAG, "Device admin disabled");
    }
}
