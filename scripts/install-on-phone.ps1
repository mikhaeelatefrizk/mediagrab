# Bootstraps the latest MediaGrab release onto the Galaxy S25 over Wireless debugging.
#
# Safety: it ONLY connects to an mDNS service whose name starts with the S25 identifier passed
# in -MdnsPrefix (or MEDIAGRAB_S25_MDNS_PREFIX). Because the S25's serial is kept out of the
# public repo, the caller supplies it. After connecting it also verifies
# ro.product.model == SM-S931B and disconnects if it ever reached any other device.
#
# Output: one line starting with RESULT=...
#   RESULT=NOT_FOUND            phone not advertising Wireless debugging right now
#   RESULT=NOT_CONFIGURED       no S25 mDNS prefix was supplied
#   RESULT=WRONG_DEVICE:<model> connected device was not the S25 (disconnected)
#   RESULT=INSTALL_FAILED:...   adb install failed
#   RESULT=ALREADY <code>       installed versionCode is already >= latest
#   RESULT=INSTALLED <name> <code>

param(
    [string]$MdnsPrefix = $env:MEDIAGRAB_S25_MDNS_PREFIX,
    [string]$AdbPath = 'C:\Android\Sdk\platform-tools\adb.exe',
    [string]$Repo = 'mikhaeelatefrizk/mediagrab'
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($MdnsPrefix)) {
    Write-Output 'RESULT=NOT_CONFIGURED'
    exit 2
}
if (-not (Test-Path $AdbPath)) {
    $found = Get-Command adb -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($found) {
        $AdbPath = $found.Source
    } else {
        Write-Output "RESULT=NO_ADB:$AdbPath"
        exit 2
    }
}

$adb = $AdbPath
$services = @(& $adb mdns services 2>$null)
$serviceLine = $services | Where-Object { $_ -match [regex]::Escape($MdnsPrefix) } | Select-Object -First 1
if (-not $serviceLine) {
    Write-Output 'RESULT=NOT_FOUND'
    exit 0
}

$serial = $null
$connectedByUs = $false

# If adb already lists the S25 (authorized), reuse that transport.
$deviceLine = @(& $adb devices -l) | Where-Object {
    ($_ -match 'model:SM[_-]S931B') -or ($_ -match [regex]::Escape($MdnsPrefix))
} | Select-Object -First 1
if ($deviceLine) {
    $serial = ($deviceLine -split '\s+')[0]
} else {
    $endpoint = [regex]::Match($serviceLine, '(\d{1,3}(?:\.\d{1,3}){3}:\d+)')
    if (-not $endpoint.Success) {
        Write-Output 'RESULT=NO_ENDPOINT'
        exit 0
    }
    $addr = $endpoint.Groups[1].Value
    & $adb connect $addr | Out-Null
    Start-Sleep -Seconds 2
    $deviceLine = @(& $adb devices -l) | Where-Object { $_ -match [regex]::Escape($addr) } | Select-Object -First 1
    if (-not $deviceLine) {
        Write-Output 'RESULT=CONNECT_FAILED'
        exit 0
    }
    $serial = $addr
    $connectedByUs = $true
}

function Disconnect-IfOurs {
    if ($connectedByUs -and $serial) {
        & $adb disconnect $serial | Out-Null
    }
}

# Wait briefly for the device to be ready (wireless debugging can take a moment after connect).
$model = ''
for ($i = 0; $i -lt 6; $i++) {
    $model = ((& $adb -s $serial shell getprop ro.product.model 2>$null) | Out-String).Trim()
    if ($model) { break }
    Start-Sleep -Seconds 1
}
if ($model -notmatch 'SM-S931B') {
    Disconnect-IfOurs
    Write-Output "RESULT=WRONG_DEVICE:$model"
    exit 0
}

$headers = @{ 'User-Agent' = 'MediaGrab-Installer' }
try {
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers $headers
    $manifestAsset = $release.assets | Where-Object { $_.name -eq 'update.json' } | Select-Object -First 1
    $apkAsset = $release.assets | Where-Object { $_.name -like '*.apk' } | Select-Object -First 1
    if (-not $manifestAsset -or -not $apkAsset) {
        Write-Output 'RESULT=RELEASE_INCOMPLETE'
        exit 0
    }
    $manifest = Invoke-RestMethod -Uri $manifestAsset.browser_download_url -Headers $headers
    $targetCode = [int64]$manifest.versionCode

    $dump = ((& $adb -s $serial shell dumpsys package com.mikhaeel.mediagrab 2>$null) | Out-String)
    $installedCode = 0L
    if ($dump -match 'versionCode=(\d+)') { $installedCode = [int64]$Matches[1] }

    if ($installedCode -ge $targetCode) {
        Write-Output "RESULT=ALREADY $installedCode"
        exit 0
    }

    $tmp = Join-Path $env:TEMP ("mg-install-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    try {
        $apk = Join-Path $tmp $manifest.apk
        Invoke-WebRequest -Uri $apkAsset.browser_download_url -Headers $headers -OutFile $apk
        $sha = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLower()
        $size = (Get-Item $apk).Length
        if ($sha -ne ([string]$manifest.sha256).ToLower() -or ($manifest.size -and $size -ne [int64]$manifest.size)) {
            Write-Output 'RESULT=HASH_MISMATCH'
            exit 1
        }
        $installOut = ((& $adb -s $serial install -r $apk 2>&1) | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or $installOut -notmatch 'Success') {
            Write-Output ("RESULT=INSTALL_FAILED:" + ($installOut -replace '\s+', ' '))
            exit 1
        }
    } finally {
        Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
    }

    # Prepare the one-time permissions so automatic installs and update notifications work:
    # allow "Install unknown apps" and notifications, and whitelist battery optimisation so
    # One UI lets WorkManager check in the background. Then open the app once so it schedules
    # its periodic update worker, and return to the home screen without leaving dialogs open.
    & $adb -s $serial shell appops set com.mikhaeel.mediagrab REQUEST_INSTALL_PACKAGES allow 2>$null | Out-Null
    & $adb -s $serial shell pm grant com.mikhaeel.mediagrab android.permission.POST_NOTIFICATIONS 2>$null | Out-Null
    & $adb -s $serial shell dumpsys deviceidle whitelist +com.mikhaeel.mediagrab 2>$null | Out-Null
    & $adb -s $serial shell am start -n com.mikhaeel.mediagrab/.ui.MainActivity 2>$null | Out-Null
    Start-Sleep -Seconds 3
    & $adb -s $serial shell input keyevent KEYCODE_HOME 2>$null | Out-Null

    $dump = ((& $adb -s $serial shell dumpsys package com.mikhaeel.mediagrab 2>$null) | Out-String)
    $nowCode = 0L
    if ($dump -match 'versionCode=(\d+)') { $nowCode = [int64]$Matches[1] }
    if ($nowCode -lt $targetCode) {
        Write-Output "RESULT=VERIFY_FAILED:$nowCode"
        exit 1
    }
    Write-Output "RESULT=INSTALLED $($manifest.versionName) $nowCode"
} catch {
    Disconnect-IfOurs
    Write-Output ("RESULT=ERROR:" + ($_.Exception.Message -replace '\s+', ' '))
    exit 1
}
