package com.flash.updater;

import android.content.Context;

/** Minimal stub for update-only Flash build (no FlashLink AIDL service). */
public class FlashLinkService {
    public static void notifyAll(Context context) {
        // No-op in update-only build.
    }
}
