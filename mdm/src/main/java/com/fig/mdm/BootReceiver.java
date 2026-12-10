package com.fig.mdm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Re-locks installations and ADB on every boot (even before first unlock).
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        PolicyManager.lock(context);
    }
}
