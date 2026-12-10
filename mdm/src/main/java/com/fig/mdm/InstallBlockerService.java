package com.fig.mdm;

import android.accessibilityservice.AccessibilityService;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Lightweight fallback blocker for non-Device-Owner devices:
 * blocks package installers, app stores, and Settings pages for this app
 * whenever PolicyManager is locked.
 */
public class InstallBlockerService extends AccessibilityService {

    private static final Set<String> BLOCKED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.android.vending",
            "com.sec.android.app.samsungapps"
    ));

    private long lastToastMs = 0L;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (PolicyManager.isUnlocked(this)) return;

        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();

        if (BLOCKED_PACKAGES.contains(pkg)) {
            if (isPackageInstaller(pkg) && isUninstallDialog(getRootInActiveWindow())) {
                return;
            }
            blockNow("התקנת אפליקציות חסומה — פתח בבקרת התקנות");
            return;
        }

        // Prevent disabling this service or uninstalling the app from Settings while locked.
        if ("com.android.settings".equals(pkg)) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && containsSelfReference(root, 0)) {
                blockNow("בקרת התקנות מוגנת בסיסמה");
            }
        }
    }

    private static boolean isPackageInstaller(String pkg) {
        return "com.google.android.packageinstaller".equals(pkg)
                || "com.android.packageinstaller".equals(pkg)
                || "com.samsung.android.packageinstaller".equals(pkg);
    }

    private boolean isUninstallDialog(AccessibilityNodeInfo root) {
        return containsAny(root, 0,
                "להסיר את", "הסר התקנה", "הסרת התקנה", "Uninstall", "uninstall");
    }

    private boolean containsSelfReference(AccessibilityNodeInfo node, int depth) {
        return containsAny(node, depth, "בקרת התקנות", "com.fig.mdm");
    }

    private boolean containsAny(AccessibilityNodeInfo node, int depth, String... needles) {
        if (node == null || depth > 8) return false;
        CharSequence text = node.getText();
        if (text != null) {
            String s = text.toString();
            for (String n : needles) {
                if (s.contains(n)) return true;
            }
        }
        CharSequence desc = node.getContentDescription();
        if (desc != null) {
            String s = desc.toString();
            for (String n : needles) {
                if (s.contains(n)) return true;
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && containsAny(child, depth + 1, needles)) {
                return true;
            }
        }
        return false;
    }

    private void blockNow(String message) {
        performGlobalAction(GLOBAL_ACTION_HOME);
        long now = SystemClock.uptimeMillis();
        if (now - lastToastMs > 2500L) {
            lastToastMs = now;
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onInterrupt() {
    }
}
