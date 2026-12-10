<#
.SYNOPSIS
    Parallel FIG-H52 provisioning script (supports 20+ devices simultaneously).
    Installs com.flash.updater from this repo into /system/app/FlashUpdater/FlashUpdater.apk
    with Device Owner configured and ADB left open for testing/management.

.DESCRIPTION
    Handles all device states automatically per serial:
      1. Already provisioned -> verifies & marks READY.
      2. Non-reset device that ran fig-gate-opener.apk (ADB + su already open) -> 1-pass burn + 1 reboot.
      3. Post-reset device with ADB open & com.fig.service installed -> grants uid=2000 via DEV_ROOT (0 extra reboots) + 1-pass burn + 1 reboot.
      4. Post-reset device with ADB open & NO com.fig.service -> restores/installs com.fig.service, reboots once for Magisk boot grant, then 1-pass burn + 1 reboot.
      5. Old Flash active/disabled (enabled=3) with ADB open -> cleans restrictions, packages.xml (preserving package_cache), and package-restrictions.xml.
      6. Interrupted mid-way -> safely resumes from current state.

.EXAMPLE
    .\provision_parallel.ps1
    .\provision_parallel.ps1 -MaxParallel 20 -Watch
#>
[CmdletBinding()]
param(
    [string]$FlashApk = "",
    [string]$FigServiceApk = "",
    [int]$MaxParallel = 20,
    [switch]$Watch
)

$ErrorActionPreference = "Stop"
$RepoRoot = $PSScriptRoot

# 1. Locate adb.exe
function Resolve-AdbPath {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
        "C:\Android\platform-tools\adb.exe",
        "C:\platform-tools\adb.exe"
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return $c }
    }
    throw "adb.exe not found in PATH or standard Android SDK locations."
}

# 2. Locate target Flash APK (from com.fig.yanes repo)
function Resolve-FlashApk([string]$Explicit) {
    if ($Explicit -and (Test-Path $Explicit)) { return (Resolve-Path $Explicit).Path }
    $candidates = @(
        (Join-Path $RepoRoot "flash\build\outputs\apk\release\flash-release.apk"),
        (Join-Path $RepoRoot "app\src\main\assets\flash-new.apk")
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return (Resolve-Path $c).Path }
    }
    throw "Target Flash APK not found. Checked flash-release.apk and app/src/main/assets/flash-new.apk."
}

# 3. Locate optional com.fig.service bridge APK (for post-reset devices without FIGService)
function Resolve-FigServiceApk([string]$Explicit) {
    if ($Explicit -and (Test-Path $Explicit)) { return (Resolve-Path $Explicit).Path }
    $candidates = @(
        (Join-Path $RepoRoot "device_inspection_dump\01_TARGET_APKS\installed\com.fig.service__v1.2.29__47.apk"),
        (Join-Path (Split-Path $RepoRoot -Parent) "ggg\fig-service-upgrade.apk"),
        (Join-Path $RepoRoot "fig-service-upgrade.apk")
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) { return (Resolve-Path $c).Path }
    }
    return ""
}

$AdbExe = Resolve-AdbPath
$ResolvedFlashApk = Resolve-FlashApk $FlashApk
$FlashApkSize = (Get-Item $ResolvedFlashApk).Length
$ResolvedFigApk = Resolve-FigServiceApk $FigServiceApk
$LogDir = Join-Path $RepoRoot "logs"
New-Item -ItemType Directory -Path $LogDir -Force | Out-Null

Write-Host "=== FIG-H52 Parallel Provisioner ===" -ForegroundColor Cyan
Write-Host "ADB        : $AdbExe"
Write-Host "Flash APK  : $ResolvedFlashApk ($FlashApkSize bytes)"
Write-Host "FIG Bridge : $(if ($ResolvedFigApk) { $ResolvedFigApk } else { '(on-device /system/priv-app/FIGService fallback only)' })"
Write-Host "MaxParallel: $MaxParallel"
Write-Host "Logs Dir   : $LogDir`n"

# Worker scriptblock executed in parallel per device serial
$WorkerScript = {
    param(
        [string]$Serial,
        [string]$AdbExe,
        [string]$FlashApkPath,
        [long]$FlashApkSize,
        [string]$FigServiceApkPath,
        [string]$LogFile
    )

    $ErrorActionPreference = "Continue"

    function Write-DevLog([string]$Msg) {
        $ts = Get-Date -Format "HH:mm:ss"
        $line = "[$ts][$Serial] $Msg"
        Add-Content -Path $LogFile -Value $line -Encoding UTF8
    }

    function Invoke-Adb([string[]]$AdbArgs) {
        $allArgs = @("-s", $Serial) + $AdbArgs
        $out = & $AdbExe @allArgs 2>&1 | Out-String
        return @{ Code = $LASTEXITCODE; Out = $out.Trim() }
    }

    function Find-SuPrefix {
        $candidates = @(
            "/debug_ramdisk/su -mm",
            "/system/xbin/su -mm",
            "su -mm",
            "/debug_ramdisk/su",
            "/system/xbin/su",
            "su"
        )
        foreach ($c in $candidates) {
            $r = Invoke-Adb @("shell", "$c -c id")
            if ($r.Code -eq 0 -and $r.Out -match "uid=0") {
                return $c
            }
        }
        return $null
    }

    function Invoke-Su([string]$SuPrefix, [string]$ShellCmd) {
        # Base64-encode command to avoid quoting/escaping issues over adb shell
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($ShellCmd)
        $b64 = [Convert]::ToBase64String($bytes)
        $wrapped = "echo '$b64' | base64 -d | sh"
        return Invoke-Adb @("shell", "$SuPrefix -c `"$wrapped`"")
    }

    function Wait-DeviceBoot([int]$TimeoutSec = 150) {
        Write-DevLog "Waiting for device $Serial to reconnect..."
        $deadline = (Get-Date).AddSeconds($TimeoutSec)
        while ((Get-Date) -lt $deadline) {
            $st = (& $AdbExe -s $Serial get-state 2>&1 | Out-String).Trim()
            if ($st -eq "device") {
                $r = Invoke-Adb @("shell", "getprop sys.boot_completed")
                if ($r.Code -eq 0 -and $r.Out -eq "1") {
                    Start-Sleep -Seconds 2
                    return $true
                }
            }
            Start-Sleep -Seconds 2
        }
        return $false
    }

    function Send-DevRoot([string]$Cmd) {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($Cmd)
        $b64 = [Convert]::ToBase64String($bytes)
        return Invoke-Adb @("shell", "am broadcast -a com.fig.service.DEV_ROOT -p com.fig.service --es s fig2024dev --es c 'echo $b64 | base64 -d | sh'")
    }

    function Test-DevRoot {
        Invoke-Adb @("shell", "rm -f /data/local/tmp/fig_dr_id") | Out-Null
        Send-DevRoot "id > /data/local/tmp/fig_dr_id 2>&1" | Out-Null
        for ($i = 0; $i -lt 10; $i++) {
            Start-Sleep -Milliseconds 500
            $r = Invoke-Adb @("shell", "cat /data/local/tmp/fig_dr_id 2>/dev/null")
            if ($r.Out -match "uid=0") {
                Invoke-Adb @("shell", "rm -f /data/local/tmp/fig_dr_id") | Out-Null
                return $true
            }
        }
        return $false
    }

    function Invoke-DevRootScript([string]$ShellCmd, [int]$TimeoutSec = 90) {
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($ShellCmd)
        $b64 = [Convert]::ToBase64String($bytes)
        Invoke-Adb @("shell", "rm -f /data/local/tmp/fig_prov.log /data/local/tmp/fig_prov.done") | Out-Null
        $runner = "echo $b64 | base64 -d | sh > /data/local/tmp/fig_prov.log 2>&1; echo `$? > /data/local/tmp/fig_prov.done"
        Send-DevRoot $runner | Out-Null
        $deadline = (Get-Date).AddSeconds($TimeoutSec)
        while ((Get-Date) -lt $deadline) {
            $d = Invoke-Adb @("shell", "cat /data/local/tmp/fig_prov.done 2>/dev/null")
            if ($d.Code -eq 0 -and $d.Out -match '^\d+$') {
                $rc = [int]$d.Out.Trim()
                $logOut = (Invoke-Adb @("shell", "cat /data/local/tmp/fig_prov.log 2>/dev/null")).Out
                Invoke-Adb @("shell", "rm -f /data/local/tmp/fig_prov.log /data/local/tmp/fig_prov.done") | Out-Null
                return @{ Code = $rc; Out = $logOut }
            }
            Start-Sleep -Seconds 1
        }
        return @{ Code = -2; Out = "DEV_ROOT script timeout" }
    }

    try {
        Write-DevLog "Starting provisioning..."

        # Wait briefly if device is still booting
        $stateRes = & $AdbExe -s $Serial get-state 2>&1 | Out-String
        if ($stateRes -match "unauthorized") {
            Write-DevLog "FAILED: Device is unauthorized (accept USB debugging prompt on screen)."
            return [pscustomobject]@{ Serial = $Serial; Status = "UNAUTHORIZED"; Detail = "Accept USB debugging prompt"; Log = $LogFile }
        }

        # 1. Check if already provisioned cleanly
        $pmPath = (Invoke-Adb @("shell", "pm path com.flash.updater")).Out
        $doCheck = (Invoke-Adb @("shell", "dumpsys device_policy 2>/dev/null | grep -q 'package=com.flash.updater' && echo OK")).Out
        $oldPriv = (Invoke-Adb @("shell", "[ -e /system/priv-app/FlashUpdater ] && echo EXISTS")).Out
        $fmSys = (Invoke-Adb @("shell", "ls -d /system/app/file-manager-* 2>/dev/null")).Out
        $curSize = (Invoke-Adb @("shell", "wc -c < /system/app/FlashUpdater/FlashUpdater.apk 2>/dev/null")).Out.Trim()

        if ($pmPath -eq "package:/system/app/FlashUpdater/FlashUpdater.apk" -and
            $curSize -eq "$FlashApkSize" -and
            $doCheck -match "OK" -and
            $oldPriv -notmatch "EXISTS" -and
            [string]::IsNullOrWhiteSpace($fmSys)) {
            Write-DevLog "Already provisioned and up-to-date."
            return [pscustomobject]@{ Serial = $Serial; Status = "READY"; Detail = "Already provisioned"; Log = $LogFile }
        }

        # 2. Acquire Root on ADB (direct su or com.fig.service DEV_ROOT)
        $su = Find-SuPrefix
        $useDevRoot = $false
        if (-not $su) {
            Write-DevLog "Direct su not granted for uid=2000. Checking com.fig.service..."
            $figPath = (Invoke-Adb @("shell", "pm path com.fig.service")).Out
            if ($figPath -notmatch "package:") {
                $sysFig = (Invoke-Adb @("shell", "[ -f /system/priv-app/FIGService/FIGService.apk ] && echo YES")).Out
                if ($sysFig -match "YES") {
                    Write-DevLog "Checking /system/priv-app/FIGService/FIGService.apk..."
                    Invoke-Adb @("shell", "pm install -r /system/priv-app/FIGService/FIGService.apk") | Out-Null
                }
                if (((Invoke-Adb @("shell", "pm path com.fig.service")).Out -notmatch "package:") -and $FigServiceApkPath) {
                    Write-DevLog "Installing service APK: $FigServiceApkPath..."
                    Invoke-Adb @("install", "-r", "-d", $FigServiceApkPath) | Out-Null
                }
            }

            if (Test-DevRoot) {
                $useDevRoot = $true
                Write-DevLog "DEV_ROOT is active as uid=0!"
            } else {
                Write-DevLog "DEV_ROOT not active yet; rebooting once so fig_magisk_setup.sh grants com.fig.service root..."
                Invoke-Adb @("reboot") | Out-Null
                Start-Sleep -Seconds 5
                if (-not (Wait-DeviceBoot 150)) {
                    Write-DevLog "FAILED: Timeout waiting for device after bridge reboot."
                    return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = "Boot timeout after bridge"; Log = $LogFile }
                }
                if (Test-DevRoot) {
                    $useDevRoot = $true
                    Write-DevLog "DEV_ROOT is active as uid=0 after reboot!"
                } else {
                    $su = Find-SuPrefix
                }
            }
        }

        if (-not $su -and -not $useDevRoot) {
            Write-DevLog "FAILED: Could not acquire root (su) via direct su or com.fig.service."
            return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = "Root acquisition failed"; Log = $LogFile }
        }
        Write-DevLog "Root channel ready: $(if ($su) { $su } else { 'com.fig.service.DEV_ROOT' })"

        # 3. Push target Flash APK
        Write-DevLog "Pushing Flash APK ($FlashApkSize bytes)..."
        $pushRes = Invoke-Adb @("push", $FlashApkPath, "/data/local/tmp/flash-new.apk")
        if ($pushRes.Code -ne 0) {
            Write-DevLog "FAILED: adb push failed: $($pushRes.Out)"
            return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = "adb push failed"; Log = $LogFile }
        }

        # 4. Run atomic provisioning script as root
        $provisionScript = @"
set -e
SRC=/data/local/tmp/flash-new.apk
EXP=$FlashApkSize
if [ ! -s "`$SRC" ]; then echo "ABORT: missing `$SRC"; exit 10; fi
SZ=`$(wc -c < "`$SRC" | tr -d ' \r\n')
if [ "`$SZ" != "`$EXP" ]; then echo "ABORT: size mismatch `$SZ != `$EXP"; exit 10; fi

FM_APK=`$(pm path com.fig.filemanager 2>/dev/null | sed 's/^package://' | head -n 1 || true)
am force-stop com.flash.updater 2>/dev/null || true
am force-stop com.fig.filemanager 2>/dev/null || true
pm disable-user --user 0 com.fig.filemanager 2>/dev/null || true
am broadcast -a com.fig.service.APK_PENALTY -p com.fig.service --ez active false 2>/dev/null || true

mount -o rw,remount / 2>/dev/null || true
mount -o rw,remount /system 2>/dev/null || true
if ! touch /system/.fig_rw 2>/dev/null; then
  mount -o remount,rw / 2>/dev/null || true
  mount -o remount,rw /system 2>/dev/null || true
fi
if ! touch /system/.fig_rw 2>/dev/null; then echo "ABORT: /system remount rw failed"; exit 11; fi
rm -f /system/.fig_rw

rm -rf /system/preload/soundcore.apk /system/preload/*file*manager* /system/priv-app/FlashUpdater /system/app/file-manager-* 2>/dev/null || true
case "`$FM_APK" in /system/app/*/*|/system/priv-app/*/*) rm -rf "`$(dirname "`$FM_APK")" 2>/dev/null || true ;; /system/*) rm -f "`$FM_APK" 2>/dev/null || true ;; esac
if [ -f /system/etc/init/fig_magisk_setup.sh ]; then
  sed -i 's/VALUES(2000, 1, 0, 1, 0)/VALUES(2000, 2, 0, 0, 0)/g' /system/etc/init/fig_magisk_setup.sh 2>/dev/null || true
fi

mkdir -p /system/app/FlashUpdater
DST=/system/app/FlashUpdater/FlashUpdater.apk
TMP="`$DST.tmp"
rm -f "`$TMP" 2>/dev/null || true
cp -f "`$SRC" "`$TMP"
DSZ=`$(wc -c < "`$TMP" | tr -d ' \r\n')
if [ "`$DSZ" != "`$EXP" ]; then rm -f "`$TMP"; echo "ABORT: copy truncated `$DSZ != `$EXP"; exit 12; fi
mv -f "`$TMP" "`$DST"
chmod 0755 /system/app /system/app/FlashUpdater
chmod 0644 "`$DST"
chown -R root:root /system/app/FlashUpdater 2>/dev/null || true
restorecon -R /system/app/FlashUpdater 2>/dev/null || true

cmd device_policy clear-device-owner com.flash.updater 2>/dev/null || true
cmd device_policy remove-active-admin com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver 2>/dev/null || true
rm -f /data/system/device_owner_2.xml /data/system/device_policies.xml 2>/dev/null || true

F=/data/system/users/0.xml
if [ -f "`$F" ]; then
  sed -E 's/ no_[a-zA-Z0-9_]+="true"//g' "`$F" > "`$F.tmp" && cat "`$F.tmp" > "`$F" && rm -f "`$F.tmp"
  chown system:system "`$F" 2>/dev/null || true; chmod 600 "`$F" 2>/dev/null || true; restorecon "`$F" 2>/dev/null || true
fi

for P in com.flash.updater com.fig.filemanager com.fig.gateopener com.fig.helper; do
  cmd package uninstall "`$P" 2>/dev/null || true
  pm uninstall --user 0 "`$P" 2>/dev/null || true
  pm uninstall "`$P" 2>/dev/null || true
  rm -rf /data/app/*"`$P"* /data/app/*/*"`$P"* /data/data/"`$P" /data/user/0/"`$P" 2>/dev/null || true
done

PX=/data/system/packages.xml
if [ -f "`$PX" ] && grep -q 'name="com\.flash\.updater"' "`$PX" 2>/dev/null; then
  BEFORE=`$(grep -c '</package>' "`$PX" || echo 0)
  HAS_PKG=`$(grep -c '<package name="com\.flash\.updater"' "`$PX" || echo 0)
  sed -e '/<package name="com\.flash\.updater"/,/<\/package>/d' \
      -e '/<updated-package name="com\.flash\.updater"/,/<\/updated-package>/d' \
      "`$PX" > "`$PX.tmp"
  AFTER=`$(grep -c '</package>' "`$PX.tmp" || echo 0)
  if [ "`$AFTER" = "`$((BEFORE-HAS_PKG))" ] && [ "`$(tail -1 "`$PX.tmp")" = "</packages>" ] && grep -q '<package name="android"' "`$PX.tmp"; then
    cat "`$PX.tmp" > "`$PX"
    chown system:system "`$PX" 2>/dev/null || true; chmod 640 "`$PX" 2>/dev/null || true; restorecon "`$PX" 2>/dev/null || true
  fi
  rm -f "`$PX.tmp"
fi

PL=/data/system/packages.list
if [ -f "`$PL" ]; then
  grep -v '^com\.flash\.updater ' "`$PL" > "`$PL.tmp" && cat "`$PL.tmp" > "`$PL" && rm -f "`$PL.tmp"
  chown system:system "`$PL" 2>/dev/null || true; chmod 640 "`$PL" 2>/dev/null || true; restorecon "`$PL" 2>/dev/null || true
fi

OF=/data/system/device_owner_2.xml
{ echo "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>";
  echo '<root>';
  echo '<device-owner package="com.flash.updater" name="" component="com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver" userRestrictionsMigrated="true" isPoOrganizationOwnedDevice="true" />';
  echo '<device-owner-context userId="0" />';
  echo '</root>'; } > "`$OF"
chmod 600 "`$OF" 2>/dev/null || true; chown system:system "`$OF" 2>/dev/null || true

PF=/data/system/device_policies.xml
{ echo "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>";
  echo '<policies setup-complete="true">';
  echo '<admin name="com.flash.updater/com.flash.updater.FlashDeviceAdminReceiver">';
  echo '<policies flags="991" />';
  echo '<strong-auth-unlock-timeout value="0" />';
  echo '<user-restrictions />';
  echo '<default-enabled-user-restrictions />';
  echo '</admin>';
  echo '</policies>'; } > "`$PF"
chmod 600 "`$PF" 2>/dev/null || true; chown system:system "`$PF" 2>/dev/null || true

setprop persist.fig.adb.disabled 0
settings put global development_settings_enabled 1 2>/dev/null || true
settings put global adb_enabled 1 2>/dev/null || true
setprop persist.sys.usb.config mtp,adb
setprop sys.usb.config mtp,adb

rm -f "`$SRC" /sdcard/Download/*.apk /sdcard/Download/bluetooth/*.apk /sdcard/bluetooth/*.apk /storage/emulated/0/Download/*.apk /storage/emulated/0/Download/bluetooth/*.apk /storage/emulated/0/bluetooth/*.apk 2>/dev/null || true
mount -o ro,remount /system 2>/dev/null || true
mount -o ro,remount / 2>/dev/null || true
sync
echo "PROVISION_OK"
"@

        Write-DevLog "Running atomic system provisioning script..."
        $provRes = if ($su) { Invoke-Su $su $provisionScript } else { Invoke-DevRootScript $provisionScript 120 }
        Write-DevLog $provRes.Out
        if ($provRes.Code -ne 0 -or $provRes.Out -notmatch "PROVISION_OK") {
            Write-DevLog "FAILED: Provisioning script failed (rc=$($provRes.Code))."
            return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = "Provision script failed"; Log = $LogFile }
        }

        # 5. Final single reboot and verification
        Write-DevLog "Rebooting device to activate FlashUpdater..."
        Invoke-Adb @("reboot") | Out-Null
        Start-Sleep -Seconds 5
        if (-not (Wait-DeviceBoot 150)) {
            Write-DevLog "FAILED: Timeout waiting for device after final reboot."
            return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = "Final boot timeout"; Log = $LogFile }
        }

        $finalPath = (Invoke-Adb @("shell", "pm path com.flash.updater")).Out
        $finalDo = (Invoke-Adb @("shell", "dumpsys device_policy 2>/dev/null | grep -q 'package=com.flash.updater' && echo OK")).Out
        if ($finalPath -eq "package:/system/app/FlashUpdater/FlashUpdater.apk" -and $finalDo -match "OK") {
            Write-DevLog "SUCCESS: FlashUpdater active with Device Owner and ADB open."
            return [pscustomobject]@{ Serial = $Serial; Status = "READY"; Detail = "Provisioned cleanly (ADB open)"; Log = $LogFile }
        } else {
            Write-DevLog "WARN: Post-boot check partial: pm='$finalPath', do='$finalDo'"
            return [pscustomobject]@{ Serial = $Serial; Status = "WARN"; Detail = "Check log ($finalPath)"; Log = $LogFile }
        }
    } catch {
        Write-DevLog "EXCEPTION: $($_.Exception.Message)"
        return [pscustomobject]@{ Serial = $Serial; Status = "ERROR"; Detail = $_.Exception.Message; Log = $LogFile }
    }
}

function Get-ConnectedSerials {
    $lines = & $AdbExe devices 2>&1
    $serials = @()
    foreach ($l in $lines) {
        if ($l -match '^([^\s]+)\s+device$') {
            $serials += $Matches[1]
        }
    }
    return $serials
}

$Pool = [RunspaceFactory]::CreateRunspacePool(1, $MaxParallel)
$Pool.Open()

$SeenSerials = New-Object System.Collections.Generic.HashSet[string]
$Jobs = @()

try {
    do {
        $current = Get-ConnectedSerials
        foreach ($s in $current) {
            if ($SeenSerials.Add($s)) {
                $ts = Get-Date -Format "yyyyMMdd_HHmmss"
                $logFile = Join-Path $LogDir "${s}_${ts}.log"
                $ps = [PowerShell]::Create()
                $ps.RunspacePool = $Pool
                [void]$ps.AddScript($WorkerScript).AddArgument($s).AddArgument($AdbExe).AddArgument($ResolvedFlashApk).AddArgument($FlashApkSize).AddArgument($ResolvedFigApk).AddArgument($logFile)
                $handle = $ps.BeginInvoke()
                $Jobs += [pscustomobject]@{ Serial = $s; PS = $ps; Handle = $handle; Done = $false; Result = $null }
                Write-Host "[+] Dispatched $s (Log: $logFile)" -ForegroundColor Yellow
            }
        }

        foreach ($j in $Jobs) {
            if (-not $j.Done -and $j.Handle.IsCompleted) {
                $j.Done = $true
                $res = $j.PS.EndInvoke($j.Handle)
                $j.Result = $res | Select-Object -Last 1
                $j.PS.Dispose()
                $color = switch ($j.Result.Status) {
                    "READY" { "Green" }
                    "WARN"  { "Yellow" }
                    default { "Red" }
                }
                Write-Host "[*] $($j.Serial) -> $($j.Result.Status): $($j.Result.Detail)" -ForegroundColor $color
            }
        }

        $pending = @($Jobs | Where-Object { -not $_.Done }).Count
        if ($Watch) {
            Start-Sleep -Seconds 3
        } elseif ($pending -gt 0) {
            Start-Sleep -Seconds 1
        }
    } while ($Watch -or $pending -gt 0)

    if ($Jobs.Count -eq 0) {
        Write-Host "No ADB devices connected." -ForegroundColor Yellow
    } else {
        Write-Host "`n=== Summary ===" -ForegroundColor Cyan
        $Jobs | ForEach-Object { $_.Result } | Format-Table Serial, Status, Detail, Log -AutoSize
    }
} finally {
    $Pool.Close()
    $Pool.Dispose()
}
