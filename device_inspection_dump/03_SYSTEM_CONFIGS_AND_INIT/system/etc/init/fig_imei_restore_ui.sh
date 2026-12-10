#!/system/bin/sh
# FIG IMEI Restore UI - opens ImeiSettingActivity as root
log -t FIGImei "IMEI restore UI service triggered"

TARGET=$(settings get global fig_imei_restore_target 2>/dev/null)
log -t FIGImei "Target IMEI: $TARGET"

if [ -z "$TARGET" ] || [ ${#TARGET} -ne 15 ]; then
    log -t FIGImei "Invalid target IMEI, aborting"
    setprop sys.fig.imei_restore_ui 0
    exit 1
fi

# Open ImeiSettingActivity as root (bypasses exported=false)
log -t FIGImei "Starting ImeiSettingActivity as root..."
am start --user 0 -n com.along.factorytest/.ImeiSettingActivity
RC=$?
log -t FIGImei "am start rc=$RC"

if [ $RC -ne 0 ]; then
    log -t FIGImei "Direct start failed, trying via receiver..."
    pm enable com.along.factorytest/com.along.factorytest.FactoryModeReceiver 2>/dev/null
    am broadcast -a android.provider.Telephony.SECRET_CODE -d android_secret_code://1122 2>/dev/null
fi

setprop sys.fig.imei_restore_ui 0
log -t FIGImei "IMEI restore UI service done"
