#!/system/bin/sh
# Pre-load HeliBoard dictionaries and glide library on first boot
log -t FIGInit "Checking HeliBoard dictionaries..."

HB_DATA="/data/data/helium314.keyboard/files/dicts"
HB_DE="/data/user_de/0/helium314.keyboard/files"
SYS_DICTS="/system/etc/heliboard_dicts"

if [ -d "$SYS_DICTS" ] && [ ! -f "$HB_DATA/he/main_he.dict" ]; then
    log -t FIGInit "Installing HeliBoard dictionaries..."
    HB_UID=$(stat -c '%u' /data/data/helium314.keyboard/ 2>/dev/null || echo 10133)

    mkdir -p "$HB_DATA/he" "$HB_DATA/en-US"
    cp "$SYS_DICTS/main_he.dict" "$HB_DATA/he/main_he.dict" 2>/dev/null
    cp "$SYS_DICTS/main_en.dict" "$HB_DATA/en-US/main_en.dict" 2>/dev/null
    chown -R $HB_UID:$HB_UID "$HB_DATA" 2>/dev/null
    chmod -R 755 "$HB_DATA" 2>/dev/null
    chmod 644 "$HB_DATA/he/main_he.dict" "$HB_DATA/en-US/main_en.dict" 2>/dev/null

    if [ -f "$SYS_DICTS/libjni_latinimegoogle.so" ]; then
        mkdir -p "$HB_DE" "/data/data/helium314.keyboard/files"
        cp "$SYS_DICTS/libjni_latinimegoogle.so" "$HB_DE/libjni_latinimegoogle.so" 2>/dev/null
        cp "$SYS_DICTS/libjni_latinimegoogle.so" "/data/data/helium314.keyboard/files/libjni_latinimegoogle.so" 2>/dev/null
        chown $HB_UID:$HB_UID "$HB_DE/libjni_latinimegoogle.so" "/data/data/helium314.keyboard/files/libjni_latinimegoogle.so" 2>/dev/null
        chmod 660 "$HB_DE/libjni_latinimegoogle.so" "/data/data/helium314.keyboard/files/libjni_latinimegoogle.so" 2>/dev/null
    fi

    log -t FIGInit "HeliBoard dictionaries installed"
else
    log -t FIGInit "HeliBoard dicts already present or source missing"
fi
