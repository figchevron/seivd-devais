#!/system/bin/sh

ACTION="$1"
ARG1="$2"
ARG2="$3"

ensure_rw() {
  mount -o rw,remount / 2>&1
  mount -o rw,remount /system 2>&1
  if ! (touch /system/.rw_test 2>/dev/null && rm -f /system/.rw_test 2>/dev/null); then
    mount -o remount,rw / 2>&1
    mount -o remount,rw /system 2>&1
  fi
  if ! (touch /system/.rw_test 2>/dev/null && rm -f /system/.rw_test 2>/dev/null); then
    echo "ABORT: פתיחת /system לכתיבה נכשלה"
    exit 8
  fi
}

close_ro() {
  sync
  mount -o ro,remount /system 2>/dev/null || true
  mount -o ro,remount / 2>/dev/null || true
}

find_magisk() {
  for P in /debug_ramdisk/magisk /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do
    if [ -x "$P" ]; then
      echo "$P"
      return 0
    fi
  done
  if command -v magisk >/dev/null 2>&1; then
    echo "magisk"
    return 0
  fi
  echo ""
}

case "$ACTION" in
  verify_and_backup_policy)
    if [ "$(id -u)" != "0" ]; then
      echo "ABORT: אין גישת root"
      exit 7
    fi
    mkdir -p /sdcard/fig_policy_backup
    cp -f /data/system/users/0.xml /sdcard/fig_policy_backup/0.xml.bak 2>/dev/null || true
    cp -f /data/system/device_owner_2.xml /sdcard/fig_policy_backup/device_owner_2.xml.bak 2>/dev/null || true
    cp -f /data/system/device_policies.xml /sdcard/fig_policy_backup/device_policies.xml.bak 2>/dev/null || true
    id
    ;;

  step1_remove_filemanager)
    ensure_rw
    T="com.fig.filemanager"
    echo "--- מקום פנוי ב-/system לפני הסרת סייר הקבצים ---"
    df -k /system 2>&1 | tail -n 1

    PATHS=$( {
      pm path "$T" 2>/dev/null | sed 's/^package://'
      dumpsys package "$T" 2>/dev/null | grep -E 'codePath=|resourcePath=' | sed 's/.*Path=//'
      grep -E 'name="com\.fig\.filemanager"' /data/system/packages.xml 2>/dev/null | grep -o 'codePath="[^"]*"' | cut -d'"' -f2
    } | tr -d '\r' | sort -u )

    am force-stop "$T" 2>/dev/null || true
    REMOVED_ANY=0
    for P in $PATHS; do
      [ -z "$P" ] && continue
      case "$P" in
        /system/preload/*.apk)
          if [ -f "$P" ]; then
            rm -f "$P" 2>&1 && echo "REMOVED_PRELOAD:$P" && REMOVED_ANY=1
          fi
          ;;
      esac
      if [ -f "$P" ]; then
        D=$(dirname "$P")
      else
        D="$P"
      fi
      case "$D" in
        /system/priv-app/*|/system/app/*|/system/system_ext/priv-app/*|/system/system_ext/app/*|/product/priv-app/*|/product/app/*|/vendor/priv-app/*|/vendor/app/*)
          BN=$(basename "$D")
          if [ -n "$BN" ] && [ "$BN" != "priv-app" ] && [ "$BN" != "app" ] && [ -e "$D" ]; then
            rm -rf "$D" 2>&1 && echo "REMOVED_SYS:$D" && REMOVED_ANY=1
          fi
          ;;
      esac
    done

    pm uninstall "$T" 2>/dev/null || cmd package uninstall "$T" 2>/dev/null || pm uninstall --user 0 "$T" 2>/dev/null || true
    pm disable-user --user 0 "$T" 2>/dev/null || true
    rm -rf /data/app/*/"$T"* /data/app/*"$T"* /data/data/"$T" /data/user/0/"$T" 2>/dev/null || true
    sync

    if [ "$REMOVED_ANY" = "1" ]; then
      echo "סייר הקבצים המובנה ($T) הוסר מ-/system בהצלחה"
    else
      echo "סייר הקבצים המובנה ($T) כבר לא נמצא ב-/system (נוקו שאריות אם היו)"
    fi
    echo "--- מקום פנוי ב-/system אחרי הסרת סייר הקבצים ---"
    df -k /system 2>&1 | tail -n 1
    ;;

  step2_backup_flash)
    DL_DIR="/sdcard/Download"
    mkdir -p "$DL_DIR"

    ACTIVE_APK=$(pm path com.flash.updater 2>/dev/null | head -n 1 | sed 's/^package://' | tr -d '\r\n ')
    SYS_APK=""
    for S in /system/priv-app/FlashUpdater/*.apk /system/app/FlashUpdater/*.apk; do
      if [ -s "$S" ]; then
        SYS_APK="$S"
        break
      fi
    done

    if [ -z "$ACTIVE_APK" ] || [ ! -s "$ACTIVE_APK" ]; then
      for D in /data/app/*/com.flash.updater*/base.apk /data/app/*com.flash.updater*/base.apk; do
        if [ -s "$D" ]; then
          ACTIVE_APK="$D"
          break
        fi
      done
    fi
    if [ -z "$ACTIVE_APK" ] || [ ! -s "$ACTIVE_APK" ]; then
      ACTIVE_APK="$SYS_APK"
    fi

    if [ -z "$ACTIVE_APK" ] || [ ! -s "$ACTIVE_APK" ]; then
      close_ro
      echo "ABORT: לא נמצא קובץ APK של ה-Flash הקיים במכשיר לגיבוי"
      exit 21
    fi

    DST_BAK="$DL_DIR/FlashUpdater_existing_backup.apk"
    TMP_BAK="$DST_BAK.tmp"
    rm -f "$TMP_BAK" 2>/dev/null || true
    if ! cp -f "$ACTIVE_APK" "$TMP_BAK" 2>&1; then
      rm -f "$TMP_BAK" 2>/dev/null || true
      close_ro
      echo "ABORT: העתקת ה-Flash הקיים לתיקיית ההורדות נכשלה"
      exit 22
    fi

    SRC_SZ=$(wc -c < "$ACTIVE_APK" | tr -d ' \r\n')
    BAK_SZ=$(wc -c < "$TMP_BAK" | tr -d ' \r\n')
    if [ -z "$BAK_SZ" ] || [ "$BAK_SZ" = "0" ] || [ "$SRC_SZ" != "$BAK_SZ" ]; then
      rm -f "$TMP_BAK" 2>/dev/null || true
      close_ro
      echo "ABORT: אימות גודל קובץ הגיבוי נכשל ($BAK_SZ != $SRC_SZ)"
      exit 23
    fi

    mv -f "$TMP_BAK" "$DST_BAK"
    chmod 0664 "$DST_BAK" 2>/dev/null || true
    echo "BACKUP_OK:$DST_BAK ($BAK_SZ bytes, מקור: $ACTIVE_APK)"

    if [ -n "$SYS_APK" ] && [ -s "$SYS_APK" ] && [ "$SYS_APK" != "$ACTIVE_APK" ]; then
      SYS_BAK="$DL_DIR/FlashUpdater_system_orig_backup.apk"
      cp -f "$SYS_APK" "$SYS_BAK" 2>/dev/null && chmod 0664 "$SYS_BAK" 2>/dev/null || true
      echo "BACKUP_SYS_ORIG:$SYS_BAK (מקור סיסטם: $SYS_APK)"
    fi
    sync
    am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$DST_BAK" >/dev/null 2>&1 || true
    ;;

  step3a_remove_old_flash)
    CLEAR_OWNER="$ARG1"
    ensure_rw
    rm -rf /system/priv-app/FlashUpdater 2>&1
    rm -rf /system/app/FlashUpdater 2>&1
    if [ -e /system/priv-app/FlashUpdater ]; then
      close_ro
      echo "ABORT: מחיקת ה-Flash הישן מ-/system/priv-app נכשלה"
      exit 9
    fi
    pm uninstall com.flash.updater 2>&1 || true
    rm -rf /data/app/*/com.flash.updater* /data/app/*com.flash.updater* /data/data/com.flash.updater /data/user/0/com.flash.updater 2>&1 || true

    setprop persist.fig.adb.disabled 0 2>/dev/null || true
    F="/data/system/users/0.xml"
    if [ -f "$F" ]; then
      sed -E 's/ no_[a-zA-Z0-9_]+="true"//g' "$F" > "$F.tmp" && cat "$F.tmp" > "$F" && rm -f "$F.tmp"
    fi
    if [ "$CLEAR_OWNER" = "clear_owner" ]; then
      rm -f /data/system/device_owner_2.xml /data/system/device_policies.xml 2>/dev/null || true
      close_ro
    fi
    echo "ה-Flash הישן הוסר והחסימות שוחררו"
    ;;

  step3b_install_new_flash)
    APK_PATH="$ARG1"
    EXP_BYTES="$ARG2"
    if [ ! -s "$APK_PATH" ]; then
      close_ro
      echo "ABORT: קובץ ה-Flash החדש לא נמצא ($APK_PATH)"
      exit 10
    fi
    ensure_rw
    NEW_DIR="/system/app/FlashUpdater"
    DST="$NEW_DIR/FlashUpdater.apk"
    TMP="$DST.tmp"
    mkdir -p "$NEW_DIR"
    rm -f "$TMP" 2>/dev/null || true
    if ! cp -f "$APK_PATH" "$TMP" 2>&1; then
      rm -f "$TMP" 2>/dev/null || true
      echo "--- מקום פנוי ב-/system ---"
      df -k /system 2>&1 | tail -n 1
      close_ro
      echo "ABORT: העתקת ה-Flash החדש ל-/system/app נכשלה (בדוק מקום פנוי)"
      exit 11
    fi
    SZ=$(wc -c < "$TMP" | tr -d ' \r\n')
    if [ "$SZ" != "$EXP_BYTES" ]; then
      rm -f "$TMP" 2>/dev/null || true
      close_ro
      echo "ABORT: גודל הקובץ שנצרב שגוי ($SZ != $EXP_BYTES)"
      exit 12
    fi
    mv -f "$TMP" "$DST"
    chmod 0755 /system/app "$NEW_DIR"
    chmod 0644 "$DST"
    chown -R root:root "$NEW_DIR" 2>/dev/null || true
    restorecon -R "$NEW_DIR" 2>/dev/null || true
    close_ro
    ls -l "$DST"

    COMP="com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver"
    OF="/data/system/device_owner_2.xml"
    {
      echo "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
      echo "<root>"
      echo "<device-owner package=\"com.flash.updater\" name=\"\" component=\"$COMP\" userRestrictionsMigrated=\"true\" isPoOrganizationOwnedDevice=\"true\" />"
      echo "<device-owner-context userId=\"0\" />"
      echo "</root>"
    } > "$OF"
    chmod 600 "$OF"
    chown system:system "$OF" 2>/dev/null || true

    PF="/data/system/device_policies.xml"
    {
      echo "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
      echo "<policies setup-complete=\"true\">"
      echo "<admin name=\"$COMP\">"
      echo "<policies flags=\"991\" />"
      echo "<strong-auth-unlock-timeout value=\"0\" />"
      echo "<user-restrictions />"
      echo "<default-enabled-user-restrictions />"
      echo "</admin>"
      echo "</policies>"
    } > "$PF"
    chmod 600 "$PF"
    chown system:system "$PF" 2>/dev/null || true

    if [ ! -s "$OF" ] || [ ! -s "$PF" ]; then
      echo "ABORT: כתיבת קבצי Device Owner נכשלה"
      exit 13
    fi

    M=$(find_magisk)
    U=$(dumpsys package com.flash.updater 2>/dev/null | grep -m 1 userId= | sed 's/.*userId=//' | tr -d ' \r\n')
    if [ -n "$M" ] && [ -n "$U" ]; then
      "$M" --sqlite "REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($U,2,0,1,1)" 2>&1 || true
      echo "הרשאת Magisk נרשמה עבור Flash UID=$U"
    else
      echo "Flash UID יוקצה לאחר אתחול המכשיר"
    fi

    if [ ! -s /sdcard/Download/FlashUpdater_existing_backup.apk ]; then
      echo "WARNING: קובץ הגיבוי בהורדות לא נמצא באימות סופי"
    else
      FINAL_BAK_SZ=$(wc -c < /sdcard/Download/FlashUpdater_existing_backup.apk | tr -d ' \r\n')
      echo "VERIFIED_BACKUP:/sdcard/Download/FlashUpdater_existing_backup.apk ($FINAL_BAK_SZ bytes)"
    fi
    sync
    ;;

  reboot_now)
    sync
    setprop sys.powerctl reboot 2>&1 || true
    svc power reboot 2>&1 || true
    /system/bin/reboot 2>&1 || true
    reboot 2>&1 || true
    ;;

  *)
    echo "ABORT: פעולה לא מוכרת: $ACTION"
    exit 2
    ;;
esac
