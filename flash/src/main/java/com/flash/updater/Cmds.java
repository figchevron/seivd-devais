package com.flash.updater;

/**
 * All root command strings for the new Flash, in one place so the boot receiver
 * and the UI run EXACTLY the same thing. Run via DirectRoot (this app's own su).
 */
final class Cmds {

    static final String FIG_PKG = "com.fig.service";
    static final String INSTALLER_PKG = "com.fig.yanes";
    static final String SIMLOCK_PKG = "com.fig.simlock";
    static final String FIG_SHARE_PKG = "com.fig.share";
    static final String BRAND_OVERLAY_PKG = "com.flash.updater.overlay.brand";
    static final String BRAND_OVERLAY_DST = "/system/system_ext/overlay/FlashSettingsBrandOverlay.apk";
    static final String HIDE_RESET_OVERLAY_PKG = "com.flash.updater.overlay.hidereset";
    static final String HIDE_RESET_OVERLAY_DST = "/system/system_ext/overlay/FlashHideResetOverlay.apk";
    static final String DEV_GUARD_RC = "/system/etc/init/flash_dev_guard.rc";
    static final String DEV_GUARD_SH = "/system/bin/flash_dev_guard.sh";
    static final String DEV_GUARD_MAGISK_SH = "/data/adb/service.d/flash_dev_guard.sh";
    static final String FLAG_ALLOW_ADB = "/data/system/flash_allow_adb";
    static final String FLAG_ALLOW_RESET = "/data/system/flash_allow_reset";
    static final String SELF_COMPONENT =
            "com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver";

    private Cmds() {}

    /** Write the Device Owner records pointing to THIS app. Takes effect on reboot. */
    static String becomeOwner() {
        return
            "OF=/data/system/device_owner_2.xml; " +
            "{ echo \"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\"; " +
            "echo '<root>'; " +
            "echo '<device-owner package=\"com.flash.updater\" name=\"\" component=\"" + SELF_COMPONENT + "\" userRestrictionsMigrated=\"true\" isPoOrganizationOwnedDevice=\"true\" />'; " +
            "echo '<device-owner-context userId=\"0\" />'; " +
            "echo '</root>'; } > \"$OF\"; chmod 600 \"$OF\"; chown system:system \"$OF\" 2>/dev/null; " +
            "PF=/data/system/device_policies.xml; " +
            "{ echo \"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\"; " +
            "echo '<policies setup-complete=\"true\">'; " +
            "echo '<admin name=\"" + SELF_COMPONENT + "\">'; " +
            "echo '<policies flags=\"991\" />'; " +
            "echo '<strong-auth-unlock-timeout value=\"0\" />'; " +
            "echo '<user-restrictions />'; " +
            "echo '<default-enabled-user-restrictions />'; " +
            "echo '</admin>'; echo '</policies>'; } > \"$PF\"; chmod 600 \"$PF\"; chown system:system \"$PF\" 2>/dev/null; " +
            "echo '=== device_owner_2.xml ==='; cat \"$OF\"; echo; echo '=== device_policies.xml ==='; cat \"$PF\"; " +
            "echo; echo 'OK — reboot to apply.'";
    }

    /**
     * Remove the installer app. pm uninstall fails via the Magisk-context root
     * ("Failed transaction"), so delete its APK directory directly — PackageManager
     * drops the package on the next boot.
     */
    static String deleteInstaller() {
        return "echo '=== delete installer ==='; " +
               "am force-stop " + INSTALLER_PKG + " 2>/dev/null || true; " +
               "pm uninstall " + INSTALLER_PKG + " 2>&1 || true; " +
               "cmd package uninstall " + INSTALLER_PKG + " 2>&1 || true; " +
               "rm -rf /data/app/*" + INSTALLER_PKG + "* /data/app/*/*" + INSTALLER_PKG + "* 2>&1; " +
               "rm -rf /data/data/" + INSTALLER_PKG + " /data/user/0/" + INSTALLER_PKG + " 2>&1; " +
               "echo \"installer dir: $(ls -d /data/app/*" + INSTALLER_PKG + "* /data/app/*/*" + INSTALLER_PKG + "* 2>&1)\"";
    }

    /**
     * Close FIG's root path: set com.fig.service to DENY in Magisk. Accessibility untouched.
     * Looks up FIG's uid via dumpsys (stat on /data/data/<pkg> returns empty in this context).
     */
    static String blockFig() {
        return "U=$(dumpsys package " + FIG_PKG + " | grep -m1 userId= | sed 's/.*userId=//' | tr -d ' '); " +
               "echo \"fig uid=$U\"; " +
               "if [ -z \"$U\" ]; then echo 'FIG not found'; else " +
               "magisk --sqlite \"REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($U,0,0,1,1)\" 2>&1; " +
               "echo 'policies now:'; magisk --sqlite \"SELECT uid,policy FROM policies\" 2>&1; fi";
    }

    /**
     * Post-reboot finalize: delete the installer (com.fig.yanes), remove FIG Service (com.fig.service),
     * remove FIG SIM Lock (com.fig.simlock), and clean unwanted factory preload apps.
     * SAFETY: refuses to touch FIG unless we truly have root right now (id -u == 0).
     */
    static String finalizeAll() {
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root — FIG bridge left intact'; exit 7; fi; " +
               "echo '=== root confirmed ==='; id; " +
               "{ " + deleteInstaller() + "; echo; " + removeFig() + "; echo; " + removeSimLock() + "; echo; " + cleanRemovedPreloads() + "; echo; " + removeAlwaysDeletedSystemBloat() + "; } 2>&1";
    }

    /**
     * Permanently removes FIG SIM Lock (com.fig.simlock) from both /data and /system
     * (/system/priv-app/FIGSimLock + /system/etc/permissions/FIGSimLock.xml) so SIM cards
     * are unrestricted immediately and remain unlocked across reboots and factory resets.
     */
    static String removeSimLock() {
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "echo '=== הסרת FIG SIM Lock ('" + SIMLOCK_PKG + "') ==='; " +
               removeSystemTarget(SIMLOCK_PKG) + "; " +
               "mount -o rw,remount / 2>/dev/null || true; " +
               "mount -o rw,remount /system 2>/dev/null || true; " +
               "rm -rf /system/priv-app/FIGSimLock /system/app/FIGSimLock /system/etc/permissions/FIGSimLock.xml 2>&1 || true; " +
               "sync; echo 'SIMLOCK_REMOVED_OK'";
    }

    /**
     * Removes unwanted factory /system/preload APKs and their installed /data copies
     * so they stay deleted even after factory reset.
     */
    static final String[] REMOVED_PRELOAD_PKGS = {
            "tisinadev.activegps",
            "com.google.android.apps.translate",
            "com.oceanwing.soundcore",
            "tfilon.tfilon",
            "com.thewisejewish",
            "com.mosko.ravkav",
            "oyw.tnc",
            "com.binghuo.audioeditor.mp3editor.musiceditor",
            "com.fig.calculator"
    };

    static String cleanRemovedPreloads() {
        String[] pkgs = REMOVED_PRELOAD_PKGS;
        String[] preloadFiles = {
                "ActiveGPS.apk",
                "Translate.apk",
                "soundcore.apk",
                "Tfilon.apk",
                "היהודי החכם.apk",
                "Ravkav.apk",
                "OnYourWay Yesod_32.0_APKPure.apk",
                "Music Editor.apk",
                "מחשבון.apk"
        };
        StringBuilder sb = new StringBuilder("echo '=== clean unwanted preloads ==='; ");
        sb.append("mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; ");
        for (String f : preloadFiles) {
            sb.append("rm -f '/system/preload/").append(f).append("' 2>/dev/null || true; ");
        }
        for (String p : pkgs) {
            sb.append("am force-stop '").append(p).append("' 2>/dev/null || true; ")
              .append("pm uninstall '").append(p).append("' 2>/dev/null || true; ")
              .append("rm -rf /data/app/*").append(p).append("* /data/app/*/*").append(p).append("* /data/data/").append(p).append(" /data/user/0/").append(p).append(" 2>/dev/null || true; ");
        }
        sb.append("sync; echo 'PRELOAD_CLEAN_OK'");
        return sb.toString();
    }

    /**
     * Completely remove FIG Service (com.fig.service) from the device (/data + /system).
     * SAFETY: refuses to run unless THIS app already holds its own root (id -u == 0).
     */
    static String removeFig() {
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: אין root עצמאי ל-Flash — לא מסיר את FIG'; exit 7; fi; " +
               "echo '=== הסרת FIG Service ('" + FIG_PKG + "') ==='; " +
               blockFig() + "; " +
               "P=$(pm path " + FIG_PKG + " 2>/dev/null | head -n1 | cut -d: -f2); " +
               "echo \"נתיב APK נוכחי: $P\"; " +
               "am force-stop " + FIG_PKG + " 2>/dev/null; " +
               "pm disable-user --user 0 " + FIG_PKG + " 2>&1; " +
               "pm uninstall --user 0 " + FIG_PKG + " 2>&1; " +
               "rm -rf /data/app/*" + FIG_PKG + "* /data/app/*/*" + FIG_PKG + "* /data/data/" + FIG_PKG + " /data/user/0/" + FIG_PKG + " 2>&1; " +
               "if [ -n \"$P\" ]; then " +
               "  D=$(dirname \"$P\"); " +
               "  case \"$D\" in /system/priv-app/*|/system/app/*|/product/*|/vendor/*) " +
               "    mount -o rw,remount / 2>&1; mount -o rw,remount /system 2>&1; " +
               "    rm -rf \"$D\" 2>&1; echo \"נמחק ממחיצת מערכת: $D\";; " +
               "  esac; " +
               "fi; " +
               "echo 'בדיקה אחרי הסרה:'; pm path " + FIG_PKG + " 2>&1 || true; echo 'OK — מומלץ לאתחל להשלמת הניקוי.'";
    }

    static String reboot() {
        return "echo 'rebooting in 3s'; sync; (sleep 3; reboot) &";
    }

    /**
     * Permanently removes an approved system-replace target package (e.g. com.fig.filemanager)
     * from both /data and /system (/system/priv-app/*, /system/app/*, /system/preload/*)
     * without touching /data/system/packages.xml or package_cache (preserving all UIDs).
     */
    static String removeSystemTarget(String targetPkg) {
        if (targetPkg == null || !targetPkg.matches("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")) {
            return "echo 'ERR:invalid_target'; exit 2";
        }
        return "T='" + targetPkg + "'; " +
               "PATHS=$( { pm path \"$T\" 2>/dev/null | sed 's/^package://'; " +
               "dumpsys package \"$T\" 2>/dev/null | grep -E 'codePath=|resourcePath=' | sed 's/.*Path=//'; } | tr -d '\\r' | sort -u ); " +
               "am force-stop \"$T\" 2>/dev/null || true; " +
               "su 2000 -c \"cmd package uninstall --user 0 $T\" 2>/dev/null || true; " +
               "pm disable-user --user 0 \"$T\" 2>/dev/null || true; " +
               "pm uninstall --user 0 \"$T\" 2>/dev/null || true; " +
               "cmd package uninstall \"$T\" 2>/dev/null || true; " +
               "rm -rf /data/app/*\"$T\"* /data/app/*/*\"$T\"* /data/data/\"$T\" /data/user/0/\"$T\" 2>/dev/null || true; " +
               "for P in $PATHS; do " +
               "  [ -z \"$P\" ] && continue; " +
               "  case \"$P\" in " +
               "    /system/preload/*.apk) " +
               "      if [ -f \"$P\" ]; then " +
               "        mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; " +
               "        rm -f \"$P\" 2>&1 && echo \"REMOVED_PRELOAD:$P\"; " +
               "      fi ;; " +
               "  esac; " +
               "  if [ -f \"$P\" ]; then D=$(dirname \"$P\"); else D=\"$P\"; fi; " +
               "  case \"$D\" in " +
               "    /system/priv-app/*|/system/app/*|/product/priv-app/*|/product/app/*|/vendor/priv-app/*|/vendor/app/*) " +
               "      BN=$(basename \"$D\"); " +
               "      if [ -n \"$BN\" ] && [ \"$BN\" != \"priv-app\" ] && [ \"$BN\" != \"app\" ] && [ -e \"$D\" ]; then " +
               "        mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; " +
               "        rm -rf \"$D\" 2>&1 && echo \"REMOVED_SYS:$D\"; " +
               "      fi ;; " +
               "  esac; " +
               "done; " +
               "sync; echo \"TARGET_REMOVED_DONE:$T\"";
    }

    /**
     * Installs or updates a verified APK into /system/app/<sysDirName>/<sysDirName>.apk
     * (regular system app — NO privapp-permissions clash, survives factory reset, supports Store updates).
     * Safely backs up any prior /system APK to /data/local/tmp before freeing blocks, and verifies size + SHA-256.
     */
    static String installToSystemApp(String srcApkPath, String sysDirName, long expectedBytes, String expectedSha256) {
        if (srcApkPath == null || srcApkPath.contains("'")
                || sysDirName == null || !sysDirName.matches("^[A-Za-z0-9_]{2,64}$")
                || expectedBytes <= 0
                || expectedSha256 == null || !expectedSha256.matches("^[0-9a-f]{64}$")) {
            return "echo 'ERR:invalid_args'; exit 2";
        }
        return "SRC='" + srcApkPath + "'; " +
               "DIR='/system/app/" + sysDirName + "'; " +
               "DST=\"$DIR/" + sysDirName + ".apk\"; " +
               "TMP=\"$DIR/" + sysDirName + ".apk.tmp\"; " +
               "BAK='/data/local/tmp/" + sysDirName + ".sysbak.apk'; " +
               "EXP_SIZE='" + expectedBytes + "'; " +
               "EXP_SHA='" + expectedSha256 + "'; " +
               "if [ ! -f \"$SRC\" ]; then echo 'ERR:missing_src'; exit 2; fi; " +
               "mount -o rw,remount / 2>/dev/null || true; " +
               "mount -o rw,remount /system 2>/dev/null || true; " +
               "mkdir -p \"$DIR\" || { echo 'ERR:mkdir_failed'; exit 3; }; " +
               "rm -f \"$BAK\" \"$TMP\" 2>/dev/null || true; " +
               "if [ -f \"$DST\" ]; then " +
               "  cp -f \"$DST\" \"$BAK\" 2>/dev/null || true; " +
               "  rm -f \"$DST\" 2>/dev/null || true; " +
               "  sync; " +
               "fi; " +
               "if ! cp -f \"$SRC\" \"$TMP\" 2>&1; then " +
               "  rm -f \"$TMP\" 2>/dev/null || true; " +
               "  if [ -f \"$BAK\" ]; then cp -f \"$BAK\" \"$DST\" 2>/dev/null || true; chmod 0644 \"$DST\" 2>/dev/null || true; fi; " +
               "  rm -f \"$BAK\" 2>/dev/null || true; " +
               "  echo 'ERR:copy_failed'; df -k /system 2>&1 || true; exit 4; " +
               "fi; " +
               "ACT_SIZE=$(wc -c < \"$TMP\" | tr -d ' \\r\\n'); " +
               "ACT_SHA=$(sha256sum \"$TMP\" | awk '{print tolower($1)}'); " +
               "if [ \"$ACT_SIZE\" != \"$EXP_SIZE\" ] || [ \"$ACT_SHA\" != \"$EXP_SHA\" ]; then " +
               "  rm -f \"$TMP\" 2>/dev/null || true; " +
               "  if [ -f \"$BAK\" ]; then cp -f \"$BAK\" \"$DST\" 2>/dev/null || true; chmod 0644 \"$DST\" 2>/dev/null || true; fi; " +
               "  rm -f \"$BAK\" 2>/dev/null || true; " +
               "  echo \"ERR:verify_failed size=$ACT_SIZE sha=$ACT_SHA\"; exit 5; " +
               "fi; " +
               "mv -f \"$TMP\" \"$DST\"; " +
               "rm -f \"$BAK\" 2>/dev/null || true; " +
               "chmod 0755 /system/app \"$DIR\"; " +
               "chmod 0644 \"$DST\"; " +
               "chown root:root \"$DIR\" \"$DST\" 2>/dev/null || true; " +
               "restorecon -R \"$DIR\" 2>/dev/null || true; " +
               "sync; echo \"SYS_APP_OK:$DST\"";
    }

    /**
     * Atomically writes the 4-digit burned device identity JSON into /system/etc/flash_device_id.json
     * and backup /system/app/FlashUpdater/flash_device_id.json (world-readable 0644, root-owned).
     */
    static String burnDeviceIdJson(String safeJson) {
        if (safeJson == null || safeJson.isEmpty() || safeJson.contains("'")) {
            return "echo 'ERR:invalid_json'; exit 2";
        }
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "mount -o rw,remount / 2>/dev/null || true; " +
               "mount -o rw,remount /system 2>/dev/null || true; " +
               "F1='/system/etc/flash_device_id.json'; " +
               "mkdir -p /system/app/FlashUpdater 2>/dev/null || true; " +
               "F2='/system/app/FlashUpdater/flash_device_id.json'; " +
               "printf '%s\\n' '" + safeJson + "' > \"$F1.tmp\" && mv -f \"$F1.tmp\" \"$F1\"; " +
               "cp -f \"$F1\" \"$F2\" 2>/dev/null || true; " +
               "chmod 0644 \"$F1\" \"$F2\" 2>/dev/null || true; " +
               "chown root:root \"$F1\" \"$F2\" 2>/dev/null || true; " +
               "restorecon \"$F1\" \"$F2\" 2>/dev/null || true; " +
               "sync; echo 'BURN_ID_OK'";
    }

    /** Deletes only /system/preload/*.apk matching targetPkg so PackageInstaller.uninstall can cleanly drop /data/app. */
    static String purgePreloadOnly(String targetPkg) {
        if (targetPkg == null || !targetPkg.matches("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")) {
            return "exit 2";
        }
        return "T='" + targetPkg + "'; " +
               "PATHS=$( { pm path \"$T\" 2>/dev/null | sed 's/^package://'; " +
               "dumpsys package \"$T\" 2>/dev/null | grep -E 'codePath=|resourcePath=' | sed 's/.*Path=//'; } | tr -d '\\r' | sort -u ); " +
               "for P in $PATHS; do " +
               "  case \"$P\" in /system/preload/*.apk) " +
               "    if [ -f \"$P\" ]; then mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; rm -f \"$P\" 2>&1; fi ;; " +
               "  esac; " +
               "done; sync";
    }

    /** Captures filesystem permissions, size, and mtime of the burned 4-digit files in /system as forensic proof. */
    static String statBurnedDeviceIdFiles() {
        return "ls -la /system/etc/flash_device_id.json /system/app/FlashUpdater/flash_device_id.json 2>&1 || true";
    }

    /** Clears burned 4-digit identity files from /system ONLY when explicitly ordered by the server. */
    static String clearBurnedDeviceId() {
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "mount -o rw,remount / 2>/dev/null || true; " +
               "mount -o rw,remount /system 2>/dev/null || true; " +
               "rm -f /system/etc/flash_device_id.json /system/app/FlashUpdater/flash_device_id.json 2>/dev/null || true; " +
               "sync; echo 'CLEAR_ID_OK'";
    }

    /**
     * Runs on ALL phones (both new and existing):
     *  - Permanently deletes Bluetooth file-sharing app com.fig.share (/system/app/FIGShare) while keeping Bluetooth audio intact.
     *  - Deletes manufacturer background updaters (com.figautoupdater, com.abfota.systemUpdate, com.figms).
     *  - Wipes all .apk files in /system/preload/ so factory resets never re-seed bloatware.
     */
    static String removeAlwaysDeletedSystemBloat() {
        String[] bloatPkgs = {
                FIG_SHARE_PKG,
                "com.figautoupdater",
                "com.abfota.systemUpdate",
                "com.figms"
        };
        StringBuilder sb = new StringBuilder("if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; ");
        sb.append("mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; ");
        for (String p : bloatPkgs) {
            sb.append(removeSystemTarget(p)).append("; ");
        }
        sb.append("rm -rf /system/app/FIGShare /system/priv-app/FIGShare /system/app/FigAutoUpdate /system/app/Rsota /system/app/FMS 2>/dev/null || true; ");
        sb.append("rm -f /system/preload/*.apk 2>/dev/null || true; ");
        sb.append("sync; echo 'ALWAYS_BLOAT_CLEAN_OK'");
        return sb.toString();
    }

    /**
     * Runs ONLY on a brand-new, unregistered phone (no registration & no burned 4-digit ID):
     * Removes all non-core preinstalled apps from /system and /data so ONLY our Store (com.flash.updater),
     * Settings (com.android.settings), and core telephony/input basics remain installed.
     */
    static final String[] FRESH_PHONE_EXTRA_PKGS = {
            "org.fossify.gallery",
            "com.android.gallery3d",
            "com.fig.calculator",
            "com.candl.athena",
            "com.android.calculator2",
            "com.android.deskclock",
            "net.osmand",
            "net.sf.times",
            "com.github.axet.audiorecorder",
            "com.fig.ringtone",
            "com.alphainventor.filemanager",
            "ari.moovidos.com",
            "in.krosbits.musicolet",
            "com.socialnmobile.dictapps.notepad.color.note",
            "com.lionscribe.hebdate",
            "com.ichi2.ankiFree",
            "helium314.keyboard"
    };

    static String cleanFreshPhoneExtras() {
        String[] extraPkgs = FRESH_PHONE_EXTRA_PKGS;
        StringBuilder sb = new StringBuilder("if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; ");
        sb.append("mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; ");
        for (String p : extraPkgs) {
            sb.append(removeSystemTarget(p)).append("; ");
        }
        // If IronFiles is already present, remove legacy com.fig.filemanager too; otherwise PrivilegedPolicy replaces it on enrollment
        sb.append("if pm path com.ironsignal.files >/dev/null 2>&1; then ").append(removeSystemTarget("com.fig.filemanager")).append("; fi; ");
        // Guarantee core input methods (Gboard + TT9) stay enabled so the student can type Wi-Fi password & 4 digits
        sb.append("pm enable com.google.android.inputmethod.latin 2>/dev/null || true; ");
        sb.append("pm enable io.github.sspanak.tt9 2>/dev/null || true; ");
        sb.append("ime enable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME 2>/dev/null || true; ");
        sb.append("ime enable io.github.sspanak.tt9/.ime.TraditionalT9 2>/dev/null || true; ");
        sb.append("sync; echo 'FRESH_PHONE_STRIP_OK'");
        return sb.toString();
    }

    private static String commonClearRestrictionsRoot() {
        return "F=/data/system/users/0.xml; " +
               "if [ -f \"$F\" ]; then " +
               "  sed -e 's/ no_control_apps=\"true\"//g' " +
               "      -e 's/ no_factory_reset=\"true\"//g' " +
               "      -e 's/ no_debugging_features=\"true\"//g' " +
               "      -e 's/ no_install_apps=\"true\"//g' " +
               "      -e 's/ no_install_unknown_sources=\"true\"//g' " +
               "      -e 's/ no_install_unknown_sources_globally=\"true\"//g' " +
               "      -e 's/ no_uninstall_apps=\"true\"//g' " +
               "      -e 's/ no_safe_boot=\"true\"//g' " +
               "      -e 's/ no_config_date_time=\"true\"//g' " +
               "      -e 's/ no_add_user=\"true\"//g' " +
               "      -e 's/ no_usb_file_transfer=\"true\"//g' " +
               "      -e 's/ no_mount_physical_media=\"true\"//g' \"$F\" > \"$F.tmp\" && cat \"$F.tmp\" > \"$F\" && rm -f \"$F.tmp\"; " +
               "  chown system:system \"$F\" 2>/dev/null; chmod 600 \"$F\" 2>/dev/null; " +
               "fi; " +
               "settings put global adb_enabled 1 2>/dev/null || true; " +
               "cmd overlay disable " + HIDE_RESET_OVERLAY_PKG + " 2>/dev/null || true; " +
               "cmd overlay disable " + BRAND_OVERLAY_PKG + " 2>/dev/null || true; " +
               "pm enable com.android.settings/.factoryreset.FactoryRestActivity 2>/dev/null || true; " +
               "pm enable com.android.settings/.factoryreset.SetPasswordActivity 2>/dev/null || true; " +
               "pm enable 'com.android.settings/.Settings$DevelopmentSettingsDashboardActivity' 2>/dev/null || true; " +
               "pm enable 'com.android.settings/.Settings$ManageExternalSourcesActivity' 2>/dev/null || true; " +
               "pm enable 'com.android.settings/.Settings$ManageAppExternalSourcesActivity' 2>/dev/null || true; " +
               "pm enable com.android.packageinstaller/.InstallStart 2>/dev/null || true; " +
               "cmd appops set --user 0 com.android.bluetooth REQUEST_INSTALL_PACKAGES default 2>/dev/null || true; " +
               "pm clear com.android.settings.intelligence 2>/dev/null || true; " +
               "mount -o rw,remount / 2>/dev/null || true; mount -o rw,remount /system 2>/dev/null || true; " +
               "rm -f " + HIDE_RESET_OVERLAY_DST + " " + BRAND_OVERLAY_DST + " " + DEV_GUARD_RC + " " + DEV_GUARD_SH + " " + DEV_GUARD_MAGISK_SH + " " + FLAG_ALLOW_ADB + " " + FLAG_ALLOW_RESET + " /system/etc/init/flash_block_users.rc /system/etc/init/flash_do_restore.rc /system/bin/flash_do_restore.sh /data/adb/service.d/flash_do_restore.sh 2>/dev/null || true; " +
               "INITSH=/system/etc/init/fig_launcher_init.sh; " +
               "if [ -f \"$INITSH\" ] && grep -q 'com.flash.updater' \"$INITSH\"; then " +
               "  grep -v 'com.flash.updater' \"$INITSH\" | grep -v 'FLASH_FAST_DO' > \"$INITSH.tmp\" && mv -f \"$INITSH.tmp\" \"$INITSH\"; " +
               "  chmod 0755 \"$INITSH\" 2>/dev/null || true; chown root:shell \"$INITSH\" 2>/dev/null || true; " +
               "fi; " +
               "rm -f /data/system/device_owner_2.xml /data/system/device_policies.xml 2>/dev/null || true; ";
    }

    /** Red Option 1 (self_disable): Clears all restrictions, removes Device Owner, and disables Flash itself. */
    static String unlockAndSelfDisableRoot() {
        return "if [ \"$(id -u)\" != \"0\" ]; then exit 7; fi; " +
               commonClearRestrictionsRoot() +
               "sync; " +
               "(sleep 1; pm disable-user --user 0 com.flash.updater 2>/dev/null; pm disable com.flash.updater 2>/dev/null; am force-stop com.flash.updater 2>/dev/null) >/dev/null 2>&1 & " +
               "echo 'SELF_DISABLE_SCHEDULED'";
    }

    /** Red Option 2 (self_remove): Clears all restrictions, deletes /system FlashUpdater + burned ID, uninstalls self, and reboots. */
    static String unlockAndSelfRemoveRoot() {
        return "if [ \"$(id -u)\" != \"0\" ]; then exit 7; fi; " +
               commonClearRestrictionsRoot() +
               "rm -rf /system/app/FlashUpdater /system/priv-app/FlashUpdater /system/etc/flash_device_id.json 2>/dev/null || true; " +
               "rm -rf /data/app/*com.flash.updater* /data/app/*/*com.flash.updater* 2>/dev/null || true; " +
               "sync; " +
               "(sleep 2; cmd package uninstall com.flash.updater 2>/dev/null; pm uninstall com.flash.updater 2>/dev/null; rm -rf /data/data/com.flash.updater /data/user/0/com.flash.updater 2>/dev/null; sync; reboot) >/dev/null 2>&1 & " +
               "echo 'SELF_REMOVE_SCHEDULED'";
    }

    /**
     * Enables VoLTE on MediaTek (FIG-H52) without a permanent Magisk module by sending
     * AT+ECFGSET="operator_code",... directly to the modem NVRAM and resetting the radio.
     */
    static String enableVoLte() {
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "OP=$(getprop gsm.sim.operator.numeric | tr -d ' \\r\\n' | cut -d, -f1); " +
               "CODE='232'; " +
               "case \"$OP\" in *42507*) CODE='172' ;; esac; " +
               "DEV=''; for D in /dev/radio/pttycmd1 /dev/ttyC0 /dev/pts/0; do [ -e \"$D\" ] && DEV=\"$D\" && break; done; " +
               "if [ -z \"$DEV\" ]; then echo 'ERR:no_modem_dev'; exit 3; fi; " +
               "printf 'AT+ECFGSET=\"operator_code\",\"%s\"\\r\\n' \"$CODE\" > \"$DEV\" 2>&1; " +
               "sleep 1; " +
               "printf 'AT+CFUN=1,1\\r\\n' > \"$DEV\" 2>&1; " +
               "echo \"VOLTE_OK:$OP:$CODE:$DEV\"";
    }

    /**
     * Installs an RRO overlay APK into /system/system_ext/overlay/ (on /, which has ~1 GB free;
     * /product has 0 bytes free on FIG-H52). Verified by size + SHA-256; survives factory reset.
     */
    static String installSystemExtOverlay(String srcApkPath, String dstPath, long expectedBytes, String expectedSha256) {
        if (srcApkPath == null || srcApkPath.contains("'")
                || dstPath == null || !dstPath.startsWith("/system/system_ext/overlay/") || dstPath.contains("'")
                || expectedBytes <= 0
                || expectedSha256 == null || !expectedSha256.matches("^[0-9a-f]{64}$")) {
            return "echo 'ERR:invalid_args'; exit 2";
        }
        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "SRC='" + srcApkPath + "'; " +
               "DIR='/system/system_ext/overlay'; " +
               "DST='" + dstPath + "'; " +
               "TMP=\"$DST.tmp\"; " +
               "EXP_SIZE='" + expectedBytes + "'; " +
               "EXP_SHA='" + expectedSha256 + "'; " +
               "if [ ! -f \"$SRC\" ]; then echo 'ERR:missing_src'; exit 2; fi; " +
               "mount -o rw,remount / 2>/dev/null || true; " +
               "mount -o rw,remount /system 2>/dev/null || true; " +
               "mkdir -p \"$DIR\" || { echo 'ERR:mkdir_failed'; exit 3; }; " +
               "rm -f \"$TMP\" /system/product/overlay/FlashHideResetOverlay.apk 2>/dev/null || true; " +
               "cp -f \"$SRC\" \"$TMP\" 2>&1 || { rm -f \"$TMP\" 2>/dev/null || true; echo 'ERR:copy_failed'; exit 4; }; " +
               "ACT_SIZE=$(wc -c < \"$TMP\" | tr -d ' \\r\\n'); " +
               "ACT_SHA=$(sha256sum \"$TMP\" | awk '{print tolower($1)}'); " +
               "if [ \"$ACT_SIZE\" != \"$EXP_SIZE\" ] || [ \"$ACT_SHA\" != \"$EXP_SHA\" ]; then " +
               "  rm -f \"$TMP\" 2>/dev/null || true; " +
               "  echo \"ERR:verify_failed size=$ACT_SIZE sha=$ACT_SHA\"; exit 5; " +
               "fi; " +
               "mv -f \"$TMP\" \"$DST\"; " +
               "chmod 0755 \"$DIR\"; " +
               "chmod 0644 \"$DST\"; " +
               "chown root:root \"$DIR\" \"$DST\" 2>/dev/null || true; " +
               "restorecon -R \"$DIR\" 2>/dev/null || true; " +
               "sync; echo \"OVERLAY_OK:$DST\"";
    }

    /** Enables or disables a registered RRO overlay package dynamically. */
    static String setOverlayEnabled(String overlayPkg, boolean enable) {
        if (overlayPkg == null || !overlayPkg.matches("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")) {
            return "true";
        }
        String action = enable ? "enable" : "disable";
        return "cmd overlay " + action + " " + overlayPkg + " 2>/dev/null || true";
    }

    /**
     * Applies root-level factory-reset visibility & activity policy:
     * - When blocked (allowReset=false): removes root allow flag, enables hide-factory-reset overlay
     *   (keeping Network/App reset visible), disables FIG factory-reset activities, and optionally clears
     *   SettingsIntelligence search cache so factory reset disappears from Settings Search too.
     * - When allowed (allowReset=true): writes root allow flag, disables overlay, re-enables activities.
     */
    static String setFactoryResetPolicyRoot(boolean allowReset, boolean clearSearchCache) {
        StringBuilder sb = new StringBuilder();
        if (allowReset) {
            sb.append("touch ").append(FLAG_ALLOW_RESET).append(" 2>/dev/null || true; ");
            sb.append("chmod 0600 ").append(FLAG_ALLOW_RESET).append(" 2>/dev/null || true; ");
            sb.append(setOverlayEnabled(HIDE_RESET_OVERLAY_PKG, false)).append("; ");
            sb.append("pm enable com.android.settings/.factoryreset.FactoryRestActivity 2>/dev/null || true; ");
            sb.append("pm enable com.android.settings/.factoryreset.SetPasswordActivity 2>/dev/null || true; ");
        } else {
            sb.append("rm -f ").append(FLAG_ALLOW_RESET).append(" 2>/dev/null || true; ");
            sb.append(setOverlayEnabled(HIDE_RESET_OVERLAY_PKG, true)).append("; ");
            sb.append("pm disable com.android.settings/.factoryreset.FactoryRestActivity 2>/dev/null || true; ");
            sb.append("pm disable com.android.settings/.factoryreset.SetPasswordActivity 2>/dev/null || true; ");
        }
        if (clearSearchCache) {
            sb.append("pm clear com.android.settings.intelligence 2>/dev/null || true; ");
        }
        return sb.toString();
    }

    /**
     * Applies root-level Developer Options & ADB policy:
     * - When blocked (blockAdb=true): removes /data/system/flash_allow_adb, turns off adb + dev settings,
     *   and disables DevelopmentSettingsDashboardActivity so Developer Options cannot be opened even if
     *   com.flash.updater is disabled.
     * - When allowed by server (blockAdb=false): writes /data/system/flash_allow_adb, re-enables
     *   DevelopmentSettingsDashboardActivity, and enables ADB.
     */
    static String setDevOptionsPolicyRoot(boolean blockAdb) {
        if (blockAdb) {
            return "rm -f " + FLAG_ALLOW_ADB + " 2>/dev/null || true; " +
                   "settings put global adb_enabled 0 2>/dev/null || true; " +
                   "settings put global development_settings_enabled 0 2>/dev/null || true; " +
                   "pm disable 'com.android.settings/.Settings$DevelopmentSettingsDashboardActivity' 2>/dev/null || true";
        } else {
            return "touch " + FLAG_ALLOW_ADB + " 2>/dev/null || true; " +
                   "chmod 0600 " + FLAG_ALLOW_ADB + " 2>/dev/null || true; " +
                   "pm enable 'com.android.settings/.Settings$DevelopmentSettingsDashboardActivity' 2>/dev/null || true; " +
                   "settings put global adb_enabled 1 2>/dev/null || true";
        }
    }

    /**
     * Permanently blocks unknown-sources Settings screens and revokes REQUEST_INSTALL_PACKAGES
     * at the root/PackageManager level (persisted in package-restrictions.xml from millisecond 0 of boot).
     * NEVER disables com.android.packageinstaller/.InstallStart because Android's PackageManagerService
     * crashes at boot (getRequiredInstallerLPr: "There must be exactly one installer; found []") if disabled!
     */
    static String enforceBlockUnknownSourcesRoot() {
        return "settings put global install_non_market_apps 0 2>/dev/null || true; " +
               "settings put secure install_non_market_apps 0 2>/dev/null || true; " +
               "pm enable com.android.packageinstaller/.InstallStart 2>/dev/null || true; " +
               "pm disable 'com.android.settings/.Settings$ManageExternalSourcesActivity' 2>/dev/null || true; " +
               "pm disable 'com.android.settings/.Settings$ManageAppExternalSourcesActivity' 2>/dev/null || true; " +
               "cmd appops set --user 0 com.android.bluetooth REQUEST_INSTALL_PACKAGES deny 2>/dev/null || true; " +
               "for P in $(cmd appops query-op --user 0 REQUEST_INSTALL_PACKAGES allow 2>/dev/null); do " +
               "  [ \"$P\" = \"com.flash.updater\" ] && continue; " +
               "  cmd appops set --user 0 \"$P\" REQUEST_INSTALL_PACKAGES deny 2>/dev/null || true; " +
               "done";
    }

    /**
     * Installs the one-shot root policy guard into /system (/system/bin/flash_dev_guard.sh +
     * /system/etc/init/flash_dev_guard.rc) and /data/adb/service.d/flash_dev_guard.sh.
     * Runs ONCE per boot AFTER sys.boot_completed=1 (never before system_server is ready),
     * survives factory reset, and enforces unknown-sources Settings block, factory reset,
     * and ADB/Dev Options policies with 0% background CPU.
     */
    static String installRootPolicyGuard() {
        String scriptBody =
                "#!/system/bin/sh\n" +
                "# FLASH_ROOT_POLICY_V3 — safe post-boot one-shot policy guard (0% background CPU)\n" +
                "i=0\n" +
                "while [ \"$(getprop sys.boot_completed)\" != \"1\" ] && [ $i -lt 90 ]; do\n" +
                "  sleep 1\n" +
                "  i=$((i + 1))\n" +
                "done\n" +
                "settings put global install_non_market_apps 0 >/dev/null 2>&1 || true\n" +
                "settings put secure install_non_market_apps 0 >/dev/null 2>&1 || true\n" +
                "pm enable com.android.packageinstaller/.InstallStart >/dev/null 2>&1 || true\n" +
                "pm disable 'com.android.settings/.Settings$ManageExternalSourcesActivity' >/dev/null 2>&1 || true\n" +
                "pm disable 'com.android.settings/.Settings$ManageAppExternalSourcesActivity' >/dev/null 2>&1 || true\n" +
                "cmd appops set --user 0 com.android.bluetooth REQUEST_INSTALL_PACKAGES deny >/dev/null 2>&1 || true\n" +
                "for P in $(cmd appops query-op --user 0 REQUEST_INSTALL_PACKAGES allow 2>/dev/null); do\n" +
                "  [ \"$P\" = \"com.flash.updater\" ] && continue\n" +
                "  cmd appops set --user 0 \"$P\" REQUEST_INSTALL_PACKAGES deny >/dev/null 2>&1 || true\n" +
                "done\n" +
                "cmd overlay enable " + BRAND_OVERLAY_PKG + " >/dev/null 2>&1 || true\n" +
                "if [ ! -f " + FLAG_ALLOW_RESET + " ]; then\n" +
                "  cmd overlay enable " + HIDE_RESET_OVERLAY_PKG + " >/dev/null 2>&1 || true\n" +
                "  pm disable com.android.settings/.factoryreset.FactoryRestActivity >/dev/null 2>&1 || true\n" +
                "  pm disable com.android.settings/.factoryreset.SetPasswordActivity >/dev/null 2>&1 || true\n" +
                "fi\n" +
                "if [ ! -f " + FLAG_ALLOW_ADB + " ]; then\n" +
                "  settings put global adb_enabled 0 >/dev/null 2>&1 || true\n" +
                "  settings put global development_settings_enabled 0 >/dev/null 2>&1 || true\n" +
                "  pm disable 'com.android.settings/.Settings$DevelopmentSettingsDashboardActivity' >/dev/null 2>&1 || true\n" +
                "fi\n";

        String rcBody =
                "service flash_dev_guard /system/bin/flash_dev_guard.sh\n" +
                "    class late_start\n" +
                "    user root\n" +
                "    group root system\n" +
                "    oneshot\n" +
                "    disabled\n" +
                "\n" +
                "on property:sys.boot_completed=1\n" +
                "    start flash_dev_guard\n";

        return "if [ \"$(id -u)\" != \"0\" ]; then echo 'ABORT: no root'; exit 7; fi; " +
               "SYS_SH='" + DEV_GUARD_SH + "'; " +
               "SYS_RC='" + DEV_GUARD_RC + "'; " +
               "MAG_SH='" + DEV_GUARD_MAGISK_SH + "'; " +
               "if [ ! -f \"$SYS_SH\" ] || [ ! -f \"$SYS_RC\" ] || ! grep -q 'FLASH_ROOT_POLICY_V3' \"$SYS_SH\" 2>/dev/null; then " +
               "  mount -o rw,remount / 2>/dev/null || true; " +
               "  mount -o rw,remount /system 2>/dev/null || true; " +
               "  cat <<'EOF' > \"$SYS_SH\"\n" + scriptBody + "EOF\n" +
               "  chmod 0755 \"$SYS_SH\" 2>/dev/null || true; " +
               "  chown root:shell \"$SYS_SH\" 2>/dev/null || true; " +
               "  restorecon \"$SYS_SH\" 2>/dev/null || true; " +
               "  cat <<'EOF' > \"$SYS_RC\"\n" + rcBody + "EOF\n" +
               "  chmod 0644 \"$SYS_RC\" 2>/dev/null || true; " +
               "  chown root:root \"$SYS_RC\" 2>/dev/null || true; " +
               "  restorecon \"$SYS_RC\" 2>/dev/null || true; " +
               "  sync; " +
               "fi; " +
               "mkdir -p /data/adb/service.d 2>/dev/null || true; " +
               "if [ ! -f \"$MAG_SH\" ] || ! grep -q 'FLASH_ROOT_POLICY_V3' \"$MAG_SH\" 2>/dev/null; then " +
               "  cp -f \"$SYS_SH\" \"$MAG_SH\" 2>/dev/null || true; " +
               "  chmod 0755 \"$MAG_SH\" 2>/dev/null || true; " +
               "fi; " +
               "echo 'DEV_GUARD_OK'";
    }
}
