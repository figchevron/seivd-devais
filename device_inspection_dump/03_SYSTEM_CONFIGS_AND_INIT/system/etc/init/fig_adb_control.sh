#!/system/bin/sh
# Disable ADB on userdebug builds when configured
ADB_DISABLED=$(getprop persist.fig.adb.disabled)
if [ "$ADB_DISABLED" = "1" ]; then
    log -t FIGAdb "ADB disabled by build config, shutting down adbd"
    setprop persist.sys.usb.config mtp
    setprop sys.usb.config mtp
    stop adbd
    log -t FIGAdb "adbd stopped, USB set to MTP only"
else
    log -t FIGAdb "ADB enabled by build config"
fi
