package com.fig.mdm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Automatically re-locks installations and ADB when the unlock timer expires.
 */
public class RelockReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        PolicyManager.lock(context);
    }
}
