#!/system/bin/sh
# Clean DCA and installation restrictions on boot
log -t FlashInit "Cleaning installation restrictions..."
settings delete secure DCAEnable 2>/dev/null
settings delete secure DCA 2>/dev/null
settings delete secure DCAP 2>/dev/null
settings delete secure DCAPListbl 2>/dev/null
settings delete secure DCAPListwl 2>/dev/null
settings delete secure DCAPListschdl 2>/dev/null
settings delete secure DCAMMSEnable 2>/dev/null
settings delete secure DCAListingState 2>/dev/null
settings delete secure DCAInstall 2>/dev/null
settings delete secure DCAUninstall 2>/dev/null
settings put secure install_non_market_apps 1 2>/dev/null
settings put global package_verifier_enable 0 2>/dev/null
settings put global verifier_verify_adb_installs 0 2>/dev/null
settings put global upload_apk_enable 0 2>/dev/null
setprop flash.restrictions.cleaned 1
log -t FlashInit "Installation restrictions cleaned"
