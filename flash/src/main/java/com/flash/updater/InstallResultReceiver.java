package com.flash.updater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/**
 * Receives asynchronous commit results from Android's PackageInstaller (both silent
 * Device-Owner installs/uninstalls and interactive fallback when not Device Owner).
 */
public class InstallResultReceiver extends BroadcastReceiver {

    public static final String ACTION_PACKAGE_OP_RESULT = "com.flash.updater.ACTION_PACKAGE_OP_RESULT";
    public static final String EXTRA_OP_ID = "op_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_PACKAGE_OP_RESULT.equals(intent.getAction())) {
            return;
        }

        int opId = intent.getIntExtra(EXTRA_OP_ID, -1);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmIntent != null) {
                try {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(confirmIntent);
                    FlashLog.log("PackageInstaller ממתין לאישור משתמש עבור " + (pkg != null ? pkg : "חבילה"));
                    return;
                } catch (Exception e) {
                    FlashLog.log("פתיחת חלונית אישור התקנה נכשלה: " + e.getMessage());
                    return;
                }
            }
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            FlashLog.log("התקנה הושלמה בהצלחה עבור " + (pkg != null ? pkg : "חבילה"));
        } else {
            String reason = translateInstallError(status, message);
            FlashLog.log("התקנה נכשלה: " + reason);
        }
    }

    private static String translateInstallError(int status, String rawMessage) {
        String detail = rawMessage != null && !rawMessage.isEmpty() ? " (" + rawMessage + ")" : "";
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return "הפעולה בוטלה" + detail;
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return "הפעולה נחסמה על ידי מדיניות המכשיר" + detail;
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return "התנגשות חתימה או חבילה קיימת (וודא חתימה באותו מפתח)" + detail;
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return "האפליקציה אינה תואמת למכשיר זה" + detail;
            case PackageInstaller.STATUS_FAILURE_INVALID:
                if (rawMessage != null && rawMessage.contains("DOWNGRADE")) {
                    return "שדרוג לאחור נחסם — יש להעלות את versionCode ב-build.gradle" + detail;
                }
                return "קובץ ה-APK פגום או לא תקין" + detail;
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return "אין מספיק מקום פנוי באחסון המכשיר" + detail;
            default:
                return "הפעולה נכשלה [קוד " + status + "]" + detail;
        }
    }
}
