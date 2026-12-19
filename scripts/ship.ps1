# One-command ship for MediaGrab:
#   unit tests + lint + compile androidTest -> commit -> push main -> wait for GitHub
#   Actions (which builds/signs/publishes the release) -> verify the new release and its
#   update.json + APK hash.
#
# Usage:
#   pwsh -File scripts\ship.ps1 -Message "Describe the change"
#
# Requires: gh CLI logged in with admin access to the public repo mikhaeelatefrizk/mediagrab.

param(
    [Parameter(Mandatory = $true)]
    [string]$Message,
    [int]$TimeoutMinutes = 40
)

$ErrorActionPreference = 'Stop'
$repo = 'mikhaeelatefrizk/mediagrab'

if ($Message.Trim().Length -lt 5) { throw 'Commit message is too short.' }
if ($Message -match '\[skip ci\]') {
    throw 'ship.ps1 requires a release; commits marked [skip ci] must be pushed manually.'
}

Set-Location (Split-Path -Parent $PSScriptRoot)

$branchRaw = git rev-parse --abbrev-ref HEAD
$branchExit = $LASTEXITCODE
if ($branchExit -ne 0) { throw 'git rev-parse failed (is this a git repo?).' }
$branch = "$branchRaw".Trim()
if ($branch -ne 'main') {
    throw "Refusing to ship from branch '$branch'; switch to main first (nothing was committed or pushed)."
}

Write-Host '==> Running unit tests, lint and androidTest compile'
& .\gradlew.bat testReleaseUnitTest lintRelease compileDebugAndroidTestKotlin
if ($LASTEXITCODE -ne 0) { throw "Gradle checks failed (exit $LASTEXITCODE); nothing was committed or pushed." }

Write-Host '==> Staging changes'
git add -A
if ($LASTEXITCODE -ne 0) { throw 'git add failed.' }

$staged = git diff --cached --name-only
$forbidden = $staged | Where-Object {
    $_ -match '(^|/)(keystore\.properties|local\.properties)$' -or
    $_ -match '\.(jks|keystore|apk|aab)$' -or
    $_ -match '(^|/)(build|\.gradle|\.kotlin)/' -or
    $_ -match '(^|/)cookies\.txt$'
}
if ($forbidden) {
    git reset | Out-Null
    throw "Refusing to commit forbidden files: $($forbidden -join ', ')"
}

$hasChanges = $false
git diff --cached --quiet
if ($LASTEXITCODE -ne 0) { $hasChanges = $true }

if ($hasChanges) {
    Write-Host '==> Committing'
    git commit -m $Message
    if ($LASTEXITCODE -ne 0) { throw 'git commit failed.' }
} else {
    git fetch origin main | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'git fetch failed.' }
    $aheadRaw = git rev-list --count origin/main..HEAD
    $aheadExit = $LASTEXITCODE
    if ($aheadExit -ne 0) { throw 'git rev-list failed.' }
    $ahead = "$aheadRaw".Trim()
    if ([int]$ahead -eq 0) {
        Write-Host '==> Nothing to ship: no changes and main is not ahead of origin/main.'
        exit 0
    }
    Write-Host "==> No file changes to commit; pushing $ahead unpushed commit(s)"
}

Write-Host '==> Pushing main'
git push origin main
if ($LASTEXITCODE -ne 0) { throw 'git push failed.' }

$shaRaw = git rev-parse HEAD
$shaExit = $LASTEXITCODE
if ($shaExit -ne 0) { throw 'git rev-parse failed.' }
$sha = "$shaRaw".Trim()
Write-Host "==> Waiting for GitHub Actions run for $sha"
$run = $null
$deadline = (Get-Date).AddMinutes(3)
while ((Get-Date) -lt $deadline -and -not $run) {
    $runs = gh run list -R $repo --branch main --limit 10 --json databaseId,headSha,status,conclusion,createdAt | ConvertFrom-Json
    $run = $runs | Where-Object { $_.headSha -eq $sha } | Sort-Object createdAt -Descending | Select-Object -First 1
    if (-not $run) { Start-Sleep -Seconds 5 }
}
if (-not $run) { throw "No GitHub Actions run found for $sha within 3 minutes." }

Write-Host "==> Watching run $($run.databaseId) (up to $TimeoutMinutes minutes)"
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$view = $null
while ($true) {
    # GitHub's API occasionally drops a connection; treat a failed poll as "not done yet"
    # instead of aborting the wait or mistaking a null response for a finished run.
    $view = $null
    try {
        $out = gh run view $run.databaseId -R $repo --json status,conclusion 2>$null
        if ($LASTEXITCODE -eq 0 -and $out) { $view = $out | ConvertFrom-Json }
    } catch {
        $view = $null
    }
    if ($view -and $view.status -eq 'completed') { break }
    if ($sw.Elapsed.TotalMinutes -gt $TimeoutMinutes) { throw "Timed out waiting for run $($run.databaseId)." }
    Start-Sleep -Seconds 15
}
if ($view.conclusion -ne 'success') {
    throw "CI run $($run.databaseId) finished with '$($view.conclusion)'. See https://github.com/$repo/actions/runs/$($run.databaseId)"
}

$runNumberText = gh api "repos/$repo/actions/runs/$($run.databaseId)" --jq .run_number
if ($LASTEXITCODE -ne 0) { throw 'Could not read the workflow run number.' }
$runNumberLine = @($runNumberText) | Select-Object -First 1
$runNumber = [int](("$runNumberLine").Trim())
$versionName = "1.0.$($runNumber + 1)"
$tag = "v$versionName"
Write-Host "==> Verifying release $tag"
$release = gh release view $tag -R $repo --json tagName,url,assets | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw "Release $tag was not found." }
$assetNames = @($release.assets | ForEach-Object { $_.name })
if ($assetNames -notcontains "mediagrab-$versionName.apk" -or $assetNames -notcontains 'update.json') {
    throw "Release $tag is missing expected assets (found: $($assetNames -join ', '))."
}

$tmp = Join-Path $env:TEMP "mg-ship-$([guid]::NewGuid().ToString('N'))"
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
try {
    gh release download $tag -R $repo -p update.json -D $tmp --clobber
    if ($LASTEXITCODE -ne 0) { throw 'Could not download update.json from the new release.' }
    $manifest = Get-Content (Join-Path $tmp 'update.json') -Raw | ConvertFrom-Json
    if ($manifest.versionName -ne $versionName) { throw "update.json versionName '$($manifest.versionName)' != '$versionName'." }
    if ([int64]$manifest.versionCode -ne [int64]($runNumber + 1)) { throw 'update.json versionCode mismatch.' }
    $apkAsset = $release.assets | Where-Object { $_.name -eq $manifest.apk } | Select-Object -First 1
    if (-not $apkAsset) { throw "Release $tag has no asset named '$($manifest.apk)'." }
    if ($apkAsset.digest) {
        if ($apkAsset.digest -ne "sha256:$($manifest.sha256)") {
            throw 'Release APK digest does not match update.json.'
        }
    } else {
        gh release download $tag -R $repo -p $manifest.apk -D $tmp --clobber
        if ($LASTEXITCODE -ne 0) { throw 'Could not download the release APK for hash verification.' }
        $apkPath = Join-Path $tmp $manifest.apk
        $actualSha = (Get-FileHash $apkPath -Algorithm SHA256).Hash.ToLower()
        $actualSize = (Get-Item $apkPath).Length
        if ($actualSha -ne ([string]$manifest.sha256).ToLower()) {
            throw "Downloaded APK sha256 $actualSha != update.json $($manifest.sha256)."
        }
        if ($manifest.size -and $actualSize -ne [int64]$manifest.size) {
            throw "Downloaded APK size $actualSize != update.json $($manifest.size)."
        }
    }
    Write-Host "Shipped $tag (versionCode $($manifest.versionCode)): $($manifest.apk) $($manifest.size) bytes sha256=$($manifest.sha256)"
    Write-Host "Release: $($release.url)"
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}
