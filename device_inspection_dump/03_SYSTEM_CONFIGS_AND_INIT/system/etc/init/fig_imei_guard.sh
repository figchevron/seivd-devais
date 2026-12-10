#!/system/bin/sh
# FIG IMEI Guard - Restore IMEI from ro.serialno (written at flash time)
log -t FIGImei "IMEI Guard starting..."

TTY_PORT="/dev/ttyC0"

read_imei() {
    service call iphonesubinfo 1 i32 0 2>/dev/null | sed -n "s/.*'\(.*\)'.*/\1/p" | tr -cd '0-9'
}

read_saved_imei() {
    local serial=$(getprop ro.serialno)
    if [ ${#serial} -eq 15 ] && echo "$serial" | grep -q '^[0-9]*$'; then
        echo "$serial"
    else
        echo ""
    fi
}

# Wait for modem
for i in 1 2 3 4 5 6 7 8 9 10; do
    MD_STATUS=$(getprop vendor.ril.md_status_from_ccci)
    if [ "$MD_STATUS" = "ready" ]; then break; fi
    sleep 3
done
log -t FIGImei "Modem status: $(getprop vendor.ril.md_status_from_ccci)"
sleep 5

CURRENT_IMEI=$(read_imei)
if [ -z "$CURRENT_IMEI" ] || [ ${#CURRENT_IMEI} -ne 15 ]; then
    log -t FIGImei "ERROR: Could not read current IMEI (got: $CURRENT_IMEI)"
    exit 1
fi
log -t FIGImei "Current IMEI: $CURRENT_IMEI"

SAVED_IMEI=$(read_saved_imei)
log -t FIGImei "Saved IMEI: ${SAVED_IMEI:-none}"

# No IMEI saved - nothing to guard
if [ -z "$SAVED_IMEI" ] || [ ${#SAVED_IMEI} -ne 15 ]; then
    log -t FIGImei "No IMEI in serial, skipping"
    exit 0
fi

# IMEI matches - all good
if [ "$CURRENT_IMEI" = "$SAVED_IMEI" ]; then
    log -t FIGImei "IMEI matches, no action needed"
    exit 0
fi

# Check if change was authorized (user changed IMEI manually)
IMEI_FLAG=$(settings get global fig_imei_updated 2>/dev/null)
if [ "$IMEI_FLAG" = "1" ]; then
    log -t FIGImei "Authorized IMEI change detected, accepting new IMEI"
    settings delete global fig_imei_updated 2>/dev/null
    exit 0
fi

# === MISMATCH - RESTORE ===
log -t FIGImei "IMEI MISMATCH! Current=$CURRENT_IMEI Saved=$SAVED_IMEI. Restoring..."

# Method 1: AT+EGMR
log -t FIGImei "Method 1: AT+EGMR via $TTY_PORT"
stty -F "$TTY_PORT" 115200 raw -echo 2>/dev/null
echo -e "AT\r" > "$TTY_PORT" 2>/dev/null
sleep 1
echo -e "AT+EGMR=1,7,\"$SAVED_IMEI\"\r" > "$TTY_PORT" 2>/dev/null
sleep 3
echo -e "AT+CFUN=1,1\r" > "$TTY_PORT" 2>/dev/null
sleep 10
VERIFY_IMEI=$(read_imei)
if [ "$VERIFY_IMEI" = "$SAVED_IMEI" ]; then
    log -t FIGImei "Method 1 SUCCESS"
    exit 0
fi
log -t FIGImei "Method 1 failed (current=$VERIFY_IMEI)"

# Method 2: ImeiService
log -t FIGImei "Method 2: ImeiService"
am startservice --user 0 -n com.along.factorytest/.server.ImeiService -a com.along.factorytest.ACTION_AUTOMATICALLY_WRITE_IMEI --es imei "$SAVED_IMEI" --es imei1 "$SAVED_IMEI" --ei slot 0 2>/dev/null
sleep 8
VERIFY_IMEI=$(read_imei)
if [ "$VERIFY_IMEI" = "$SAVED_IMEI" ]; then
    log -t FIGImei "Method 2 SUCCESS"
    exit 0
fi
log -t FIGImei "Method 2 failed (current=$VERIFY_IMEI)"

# Method 3: Send SECRET_CODE broadcast as root to open ImeiSettingActivity
log -t FIGImei "Method 3: Sending SECRET_CODE broadcast as root"
settings put global fig_imei_restore_target "$SAVED_IMEI" 2>/dev/null
am broadcast --user 0 -a android.provider.Telephony.SECRET_CODE -d android_secret_code://1122 2>/dev/null
log -t FIGImei "Method 3: SECRET_CODE broadcast sent, accessibility will fill IMEI"
