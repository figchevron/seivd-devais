#!/system/bin/sh
# FIG Launcher system init script
log -t FIGInit "Starting FIG Launcher init..."

# Firmware OTA staging dir (root-accessible; create before long init)
mkdir -p /data/local/tmp/fig_fw
chmod 777 /data/local/tmp/fig_fw
restorecon /data/local/tmp/fig_fw 2>/dev/null
log -t FIGInit "Firmware staging dir ready (early)"

# Wait for system services to be fully ready
sleep 15
log -t FIGInit "Services ready, applying settings..."

# Disable FactoryTest receiver (prevents unauthorized IME change)
pm disable com.along.factorytest/com.along.factorytest.FactoryModeReceiver 2>/dev/null
log -t FIGInit "FactoryTest receiver disabled"

# Ensure Israeli emergency numbers in ril.ecclist
CURRENT_ECC=$(getprop ril.ecclist)
if ! echo "$CURRENT_ECC" | grep -q "100"; then
    setprop ril.ecclist "${CURRENT_ECC},100,101,102"
    log -t FIGInit "Added Israeli ECC numbers to ril.ecclist"
fi

# Enable Accessibility Service for settings redirect
settings put secure enabled_accessibility_services com.fig.service/com.fig.service.SettingsRedirectService 2>/dev/null
settings put secure accessibility_enabled 1 2>/dev/null

# Enable HeliBoard and TT9
ime enable helium314.keyboard/.latin.LatinIME 2>/dev/null
ime enable io.github.sspanak.tt9/.ime.TraditionalT9 2>/dev/null

# Wait for TT9 to be fully ready before setting as default
for tt9_wait in 1 2 3 4 5 6 7 8 9 10; do
    if pm path io.github.sspanak.tt9 2>/dev/null | grep -q 'package:'; then
        am force-stop io.github.sspanak.tt9 2>/dev/null
        sleep 2
        break
    fi
    log -t FIGInit "Waiting for TT9 readiness ($tt9_wait)..."
    sleep 3
done

# Set TT9 as default (physical keyboard)
ime set io.github.sspanak.tt9/.ime.TraditionalT9 2>/dev/null

# Register both keyboards in enabled_input_methods
settings put secure enabled_input_methods "helium314.keyboard/.latin.LatinIME:io.github.sspanak.tt9/.ime.TraditionalT9:com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME" 2>/dev/null

# Grant TT9 runtime permissions
pm grant io.github.sspanak.tt9 android.permission.READ_CONTACTS 2>/dev/null
pm grant io.github.sspanak.tt9 android.permission.POST_NOTIFICATIONS 2>/dev/null

# Grant ContactGuard permissions
pm grant com.fig.contactguard android.permission.READ_CONTACTS 2>/dev/null
pm grant com.fig.contactguard android.permission.WRITE_CONTACTS 2>/dev/null
log -t FIGInit "ContactGuard permissions granted"

# Enable keyboard switcher in notification bar
settings put secure show_ime_with_hard_keyboard 1 2>/dev/null
settings put system show_ime_with_hard_keyboard 1 2>/dev/null

# Enable Gboard (AOSP LatinIME) alongside HeliBoard and TT9
pm enable com.google.android.inputmethod.latin 2>/dev/null
ime enable com.google.android.inputmethod.latin/com.android.inputmethod.latin.LatinIME 2>/dev/null

# DTMF long tones for VoLTE IVR compatibility
settings put system dtmf_tone_type 1 2>/dev/null
settings put system dtmf_tone_type_when_dialing 1 2>/dev/null

# Fix DTMF over VoLTE (4G) - SIP INFO method for IVR/PBX
setprop persist.vendor.volte.dtmf.mode 1
setprop persist.sys.volte.dtmf 1
setprop persist.radio.dtmf.default 1

# Bluetooth: Disable A2DP offload to prevent audio mixing during OPP file transfer
setprop persist.bluetooth.a2dp_offload.disabled true
setprop persist.vendor.btstack.a2dp_offload_cap false
setprop persist.bluetooth.bluetooth_audio_hal.disabled false
log -t FIGInit "Bluetooth A2DP offload disabled"

# Set FlashUpdater as Device Owner (works on first boot before accounts are added)
dpm set-device-owner com.flash.updater/.FlashDeviceAdminReceiver 2>/dev/null
log -t FIGInit "Device Owner set for FlashUpdater"

# Force MTP mode on USB connect (no notification needed)
svc usb setFunctions mtp true 2>/dev/null
setprop persist.sys.usb.config mtp,adb
log -t FIGInit "USB MTP mode forced"

log -t FIGInit "FIG Launcher init complete"

# Hide Magisk app from launcher (daemon keeps running)
