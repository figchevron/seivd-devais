#!/system/bin/sh
# FIG Factory Reset - wipes /data only, preserves nvdata/IMEI
log -t FIGReset "Factory reset service started"

# Sync filesystems
sync
sleep 1

# Stop all services to release /data
log -t FIGReset "Stopping services..."
setprop sys.fig.reset_status wiping

# Wipe /data by formatting the partition
log -t FIGReset "Formatting /data partition..."
make_ext4fs -L data /dev/block/platform/bootdevice/by-name/userdata
RC=$?

if [ $RC -ne 0 ]; then
    log -t FIGReset "make_ext4fs failed (rc=$RC), trying mke2fs..."
    mke2fs -t ext4 -L data /dev/block/platform/bootdevice/by-name/userdata
    RC=$?
fi

if [ $RC -ne 0 ]; then
    log -t FIGReset "mke2fs failed too, trying rm approach..."
    rm -rf /data/*
    RC=$?
fi

if [ $RC -eq 0 ]; then
    log -t FIGReset "Data wipe successful"
else
    log -t FIGReset "WARNING: Data wipe may have failed (rc=$RC)"
fi

# Also wipe /cache
log -t FIGReset "Wiping cache..."
rm -rf /cache/*

# Clear metadata encryption key (needed for fresh boot)
log -t FIGReset "Clearing metadata..."
make_ext4fs /dev/block/platform/bootdevice/by-name/md_udc 2>/dev/null

setprop sys.fig.reset_status done
log -t FIGReset "Wipe complete, rebooting..."
sleep 2
reboot
