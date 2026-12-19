# Bootstraps the latest MediaGrab release onto the Galaxy S25 over Wireless debugging.
#
# Safety: it ONLY connects to an mDNS service whose name starts with the S25 identifier passed
# in -MdnsPrefix (or MEDIAGRAB_S25_MDNS_PREFIX). Because the S25's serial is kept out of the
# public repo, the caller supplies it. After connecting it also verifies
# ro.product.model == SM-S931B and disconnects any transport it opened.
#
# Output: one line starting with RESULT=...
#   RESULT=NOT_FOUND            phone not advertising Wireless debugging right now
#   RESULT=NOT_CONFIGURED       no S25 mDNS prefix was supplied
#   RESULT=AMBIGUOUS:<n>        more than one matching S25 transport/device
#   RESULT=WRONG_DEVICE:<model> connected device was not the S25 (disconnected)
#   RESULT=CONNECT_FAILED       could not connect to the advertised endpoint
#   RESULT=GRANT_FAILED:<step>  a one-time permission/whitelist step failed
#   RESULT=HASH_MISMATCH        downloaded APK did not match update.json
#   RESULT=INSTALL_FAILED:...   adb install failed
#   RESULT=ALREADY <code>       installed versionCode is already >= latest (grants applied)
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
# Prefix match anchored at the start of the service line (case-sensitive ordinal), so only
# the S25 instance named by the caller is ever targeted.
$serviceLines = @($services | Where-Object {
    $_.TrimStart().StartsWith($MdnsPrefix, [StringComparison]::Ordinal)
})
if ($serviceLines.Count -eq 0) {
    Write-Output 'RESULT=NOT_FOUND'
    exit 0
}
$endpoints = @($serviceLines | ForEach-Object {
    $m = [regex]::Match($_, '(\d{1,3}(?:\.\d{1,3}){3}:\d+)')
    if ($m.Success) { $m.Groups[1].Value }
} | Select-Object -Unique)

$serial = $null
$connectedByUs = $false

function Disconnect-IfOurs {
    if ($connectedByUs -and $serial) {
        & $adb disconnect $serial 2>$null | Out-Null
    }
}

# Parses `adb devices -l` lines and returns those that are in the `device` state.
function Get-ReadyDevices {
    $lines = @(& $adb devices -l 2>$null)
    $result = @()
    foreach ($line in $lines) {
        $fields = ($line.Trim() -split '\s+')
        if ($fields.Count -lt 2) { continue }
        if ($fields[1] -ne 'device') { continue }
        $result += [pscustomobject]@{
            Serial = $fields[0]
            Raw    = $line
        }
    }
    return $result
}

try {
    # Reuse an already-authorized transport only if its serial starts with the exact S25
    # Wireless-debugging mDNS prefix and it is actually in the `device` state.
    $ready = @(Get-ReadyDevices)
    $existing = @($ready | Where-Object { $_.Serial.StartsWith($MdnsPrefix) })
    if ($existing.Count -gt 1) {
        Write-Output "RESULT=AMBIGUOUS:$($existing.Count)"
        exit 0
    }
    if ($existing.Count -eq 1) {
        $serial = $existing[0].Serial
    } else {
        if ($endpoints.Count -eq 0) {
            Write-Output 'RESULT=NO_ENDPOINT'
            exit 0
        }
        if ($endpoints.Count -gt 1) {
            Write-Output "RESULT=AMBIGUOUS_ENDPOINTS:$($endpoints.Count)"
            exit 0
        }
        $addr = $endpoints[0]
        $connectOut = ((& $adb connect $addr 2>&1) | Out-String)
        if ($connectOut -notmatch 'already connected') {
            $connectedByUs = $true
        }
        $serial = $addr
        Start-Sleep -Seconds 2
        $connected = @(Get-ReadyDevices | Where-Object { $_.Serial -eq $addr })
        if ($connected.Count -ne 1) {
            Write-Output 'RESULT=CONNECT_FAILED'
            exit 0
        }
    }

    # Wait briefly for the device to be ready (wireless debugging can take a moment after connect).
    $model = ''
    for ($i = 0; $i -lt 6; $i++) {
        $model = ((& $adb -s $serial shell getprop ro.product.model 2>$null) | Out-String).Trim()
        if ($model) { break }
        Start-Sleep -Seconds 1
    }
    if ($model -notmatch '^SM-S931B$') {
        Write-Output "RESULT=WRONG_DEVICE:$model"
        exit 0
    }

    $headers = @{ 'User-Agent' = 'MediaGrab-Installer' }
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers $headers
    $manifestAsset = $release.assets | Where-Object { $_.name -eq 'update.json' } | Select-Object -First 1
    if (-not $manifestAsset) {
        Write-Output 'RESULT=RELEASE_INCOMPLETE'
        exit 0
    }
    # Parse the manifest body explicitly: GitHub serves the asset as
    # application/octet-stream, so the body can arrive as raw bytes rather than JSON.
    $manifestResp = Invoke-WebRequest -Uri $manifestAsset.browser_download_url -Headers $headers
    $manifestText = if ($manifestResp.Content -is [byte[]]) {
        [Text.Encoding]::UTF8.GetString($manifestResp.Content)
    } else {
        [string]$manifestResp.Content
    }
    $manifest = $manifestText | ConvertFrom-Json
    if (-not $manifest.apk -or -not $manifest.sha256) {
        Write-Output 'RESULT=MANIFEST_INVALID'
        exit 1
    }
    $apkAsset = $release.assets | Where-Object { $_.name -eq $manifest.apk } | Select-Object -First 1
    if (-not $apkAsset) {
        Write-Output 'RESULT=RELEASE_INCOMPLETE'
        exit 0
    }
    $targetCode = [int64]$manifest.versionCode

    $dump = ((& $adb -s $serial shell dumpsys package com.mikhaeel.mediagrab 2>$null) | Out-String)
    $installedCode = 0L
    if ($dump -match 'versionCode=(\d+)') { $installedCode = [int64]$Matches[1] }

    $mode = 'ALREADY'
    if ($installedCode -lt $targetCode) {
        $tmp = Join-Path $env:TEMP ("mg-install-" + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Force -Path $tmp | Out-Null
        try {
            $apk = Join-Path $tmp $manifest.apk
            # curl.exe is much faster than Invoke-WebRequest for a ~100 MB release asset and
            # retries flaky GitHub/CDN connections.
            $curl = (Get-Command curl.exe -ErrorAction SilentlyContinue | Select-Object -First 1).Source
            if ($curl) {
                # -4 avoids the slow/hanging IPv6 route to the GitHub CDN; speed-time makes a
                # stalled transfer fail over to curl's retry instead of hanging forever.
                & $curl -4 --fail --location --silent --show-error --retry 5 --retry-delay 2 `
                    --retry-all-errors --connect-timeout 20 --speed-limit 2048 --speed-time 45 `
                    -A 'MediaGrab-Installer' -o $apk $apkAsset.browser_download_url 2>&1 | Out-Null
                if ($LASTEXITCODE -ne 0 -or -not (Test-Path $apk)) {
                    Write-Output 'RESULT=DOWNLOAD_FAILED'
                    exit 1
                }
            } else {
                Invoke-WebRequest -Uri $apkAsset.browser_download_url -Headers $headers -OutFile $apk
            }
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
            $mode = 'INSTALLED'
        } finally {
            Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
        }
    }

    # Prepare the one-time permissions so automatic installs and update notifications work:
    # allow "Install unknown apps" and notifications, and whitelist battery optimisation so
    # One UI lets WorkManager check in the background. Idempotent; also applied when the
    # target version is already installed so a failed grant is retried on the next attempt.
    $steps = @(
        @{ Name = 'appops'; Args = @('shell', 'appops', 'set', 'com.mikhaeel.mediagrab', 'REQUEST_INSTALL_PACKAGES', 'allow') },
        @{ Name = 'notifications'; Args = @('shell', 'pm', 'grant', 'com.mikhaeel.mediagrab', 'android.permission.POST_NOTIFICATIONS') },
        @{ Name = 'battery'; Args = @('shell', 'dumpsys', 'deviceidle', 'whitelist', '+com.mikhaeel.mediagrab') }
    )
    foreach ($step in $steps) {
        $argList = @('-s', $serial) + $step.Args
        $stepOut = ((& $adb @argList 2>&1) | Out-String).Trim()
        $stepExit = $LASTEXITCODE
        # Some adb shell commands print an error message and still exit 0, so check both.
        $stepBad = $stepOut -match '(?i)\b(error|exception|unknown|denied|not found|usage)\b'
        if ($stepExit -ne 0 -or $stepBad) {
            Write-Output ("RESULT=GRANT_FAILED:" + $step.Name + ":" + ($stepOut -replace '\s+', ' '))
            exit 1
        }
    }

    # Open the app once so it schedules its periodic update worker, then return to home so no
    # dialog is left open on the phone.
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
    if ($mode -eq 'ALREADY') {
        Write-Output "RESULT=ALREADY $nowCode"
    } else {
        Write-Output "RESULT=INSTALLED $($manifest.versionName) $nowCode"
    }
} catch {
    Write-Output ("RESULT=ERROR:" + ($_.Exception.Message -replace '\s+', ' '))
    exit 1
} finally {
    Disconnect-IfOurs
}
