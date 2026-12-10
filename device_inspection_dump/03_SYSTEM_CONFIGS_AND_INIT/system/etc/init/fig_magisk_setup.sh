#!/system/bin/sh
# Magisk auto-setup: clear deny policies and grant root to FIG Service
log -t FIGMagisk "Magisk setup starting..."

DB_FILE="/data/adb/magisk.db"
FLAG_FILE="/data/adb/.fig_root_granted"

# Wait for /data to be mounted and decrypted
for i in 1 2 3 4 5 6 7 8 9 10; do
    if [ -d /data/data ]; then break; fi
    sleep 2
done

# Create magisk directories
mkdir -p /data/adb/magisk 2>/dev/null
mkdir -p /data/adb/modules 2>/dev/null
mkdir -p /data/adb/post-fs-data.d 2>/dev/null
mkdir -p /data/adb/service.d 2>/dev/null
chmod 700 /data/adb 2>/dev/null

# Prepare firmware staging area
mkdir -p /data/local/tmp/fig_fw 2>/dev/null
chmod 777 /data/local/tmp/fig_fw 2>/dev/null
chcon u:object_r:shell_data_file:s0 /data/local/tmp/fig_fw 2>/dev/null

# Detect magisk binary
MAGISK_BIN=""
for path in /debug_ramdisk/magisk /system/xbin/magisk /sbin/magisk; do
    if [ -x "$path" ]; then
        MAGISK_BIN="$path"
        break
    fi
done
log -t FIGMagisk "Magisk binary: $MAGISK_BIN"

# Get FIG Service UID
FIG_UID=""
for i in $(seq 1 30); do
    FIG_UID=$(stat -c %u /data/data/com.fig.service 2>/dev/null)
    if [ -n "$FIG_UID" ] && [ "$FIG_UID" != "0" ]; then break; fi
    FIG_UID=$(grep com.fig.service /data/system/packages.list 2>/dev/null | awk '{print $2}')
    if [ -n "$FIG_UID" ] && [ "$FIG_UID" != "0" ]; then break; fi
    sleep 2
done
log -t FIGMagisk "FIG Service UID: $FIG_UID"

# Get FlashUpdater UID
FU_UID=$(stat -c %u /data/data/com.flash.updater 2>/dev/null)
if [ -z "$FU_UID" ] || [ "$FU_UID" = "0" ]; then
    FU_UID=$(grep com.flash.updater /data/system/packages.list 2>/dev/null | awk '{print $2}')
fi
log -t FIGMagisk "FlashUpdater UID: $FU_UID"

# Try to write policies using magisk --sqlite
POLICY_OK=0
if [ -n "$MAGISK_BIN" ]; then
    # First clear any DENY policies for our apps
    if [ -n "$FIG_UID" ] && [ "$FIG_UID" != "0" ]; then
        $MAGISK_BIN --sqlite "DELETE FROM policies WHERE uid=$FIG_UID AND policy=1" 2>/dev/null
        $MAGISK_BIN --sqlite "INSERT OR REPLACE INTO policies VALUES($FIG_UID, 2, 0, 1, 0)" 2>/dev/null
        RC=$?
        if [ $RC -eq 0 ]; then POLICY_OK=1; fi
        log -t FIGMagisk "FIG policy insert rc=$RC"
    fi
    if [ -n "$FU_UID" ] && [ "$FU_UID" != "0" ]; then
        $MAGISK_BIN --sqlite "DELETE FROM policies WHERE uid=$FU_UID AND policy=1" 2>/dev/null
        $MAGISK_BIN --sqlite "INSERT OR REPLACE INTO policies VALUES($FU_UID, 2, 0, 1, 0)" 2>/dev/null
    fi
    # Deny root to ADB shell (uid 2000)
    $MAGISK_BIN --sqlite "DELETE FROM policies WHERE uid=2000" 2>/dev/null
    $MAGISK_BIN --sqlite "INSERT OR REPLACE INTO policies VALUES(2000, 1, 0, 1, 0)" 2>/dev/null
fi

# If magisk --sqlite failed, use nuclear option: delete DB entirely
if [ $POLICY_OK -eq 0 ]; then
    log -t FIGMagisk "magisk --sqlite failed, deleting magisk.db to clear deny policies"
    rm -f "$DB_FILE" 2>/dev/null
    # Restart magiskd to pick up clean state
    MPID=$(pidof magiskd 2>/dev/null)
    if [ -n "$MPID" ]; then
        kill $MPID 2>/dev/null
        sleep 3
        log -t FIGMagisk "magiskd killed, will auto-restart"
    fi
fi

# Set Magisk App preferences: auto-allow SU, disable tapjack, disable updates
PREFS_DIR="/data/user_de/0/com.topjohnwu.magisk/shared_prefs"
if [ ! -d "$PREFS_DIR" ]; then
    mkdir -p "$PREFS_DIR" 2>/dev/null
fi
PREFS_FILE="$PREFS_DIR/com.topjohnwu.magisk_preferences.xml"
log -t FIGMagisk "Writing Magisk preferences (auto-allow, no tapjack, no updates)..."
cat > "$PREFS_FILE" << 'PREFS_EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <int name="su_auto_response" value="2" />
    <int name="su_tapjack" value="0" />
    <int name="su_request_timeout" value="10" />
    <boolean name="check_update" value="false" />
    <int name="su_notification" value="0" />
    <int name="root_access" value="1" />
</map>
PREFS_EOF
# Fix ownership - match Magisk app UID
MAGISK_APP_UID=$(stat -c '%u' /data/user_de/0/com.topjohnwu.magisk 2>/dev/null)
if [ -z "$MAGISK_APP_UID" ] || [ "$MAGISK_APP_UID" = "0" ]; then
    MAGISK_APP_UID=$(grep com.topjohnwu.magisk /data/system/packages.list 2>/dev/null | awk '{print $2}')
fi
if [ -n "$MAGISK_APP_UID" ] && [ "$MAGISK_APP_UID" != "0" ]; then
    chown -R $MAGISK_APP_UID:$MAGISK_APP_UID "$PREFS_DIR" 2>/dev/null
    chmod 771 "$PREFS_DIR" 2>/dev/null
    chmod 660 "$PREFS_FILE" 2>/dev/null
    log -t FIGMagisk "Preferences written (owner=$MAGISK_APP_UID)"
else
    chmod 777 "$PREFS_DIR" 2>/dev/null
    chmod 666 "$PREFS_FILE" 2>/dev/null
    log -t FIGMagisk "Preferences written (fallback perms, app UID unknown)"
fi

log -t FIGMagisk "Magisk setup complete (POLICY_OK=$POLICY_OK)"
