#!/system/bin/sh
log -t FIGFlashUUID "Reading flash UUID from proinfo..."
UUID=$(dd if=/dev/block/by-name/proinfo bs=1 skip=4104 count=40 2>/dev/null | tr -d "\0" | head -c 40)
MAGIC=$(dd if=/dev/block/by-name/proinfo bs=1 skip=4096 count=8 2>/dev/null | tr -d "\0")
if [ "$MAGIC" = "FLASHUID" ] && [ -n "$UUID" ]; then
    setprop persist.flash.uuid "$UUID"
    log -t FIGFlashUUID "UUID set: $UUID"
else
    log -t FIGFlashUUID "No FLASHUID magic found in proinfo"
fi
