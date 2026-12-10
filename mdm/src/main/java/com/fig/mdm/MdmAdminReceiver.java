package com.fig.mdm;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

public class MdmAdminReceiver extends DeviceAdminReceiver {

    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        PolicyManager.lock(context);
    }

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        return "אפליקציה זו מוגנת ואינה ניתנת להשבתה.";
    }
}
