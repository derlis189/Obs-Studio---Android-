# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][string]$Serial,
    [ValidateSet('Debug','Release')][string]$BuildType = 'Debug',
    [switch]$AllowProprietaryRelease,
    [string]$SdkRoot,
    [string]$FlutterPath,
    [switch]$SkipBuild,
    [string]$ResultsDirectory
)
. (Join-Path $PSScriptRoot 'common.ps1')
$SdkRoot = Resolve-AndroidSdk $SdkRoot
$taskAdb = Join-Path $SdkRoot 'platform-tools/adb.exe'
$taskResults = if ($ResultsDirectory) { $ResultsDirectory } else { Join-Path $ProjectRoot 'out/egm-remediation-2026-11-30' }
New-Item -ItemType Directory -Force -Path $taskResults | Out-Null

if ($BuildType -eq 'Release') {
    $releaseApk = Join-Path $ProjectRoot 'android/app/build/outputs/apk/release/app-release.apk'
    if (-not $SkipBuild) {
        $buildArgs = @{ BuildType = 'Release'; SdkRoot = $SdkRoot }
        if ($FlutterPath) { $buildArgs['FlutterPath'] = $FlutterPath }
        if ($AllowProprietaryRelease) { $buildArgs['AllowProprietaryRelease'] = $true }
        & (Join-Path $PSScriptRoot 'build-apk.ps1') @buildArgs
        if ($LASTEXITCODE) { throw 'Release APK build failed.' }
    }
    if (-not (Test-Path -LiteralPath $releaseApk)) { throw "Release APK not found: $releaseApk" }
    # In-place install (-r) preserves user scenes, profiles, and stream keys on the test device.
    & $taskAdb -s $Serial install -r $releaseApk
    if ($LASTEXITCODE) { throw 'Could not install Release R8 APK.' }
    & $taskAdb -s $Serial shell am force-stop org.obsandroid.port
    & $taskAdb -s $Serial logcat -c
    & $taskAdb -s $Serial shell input keyevent KEYCODE_WAKEUP
    & $taskAdb -s $Serial shell am start -W -n org.obsandroid.port/.LauncherActivity | Out-Null
    Start-Sleep -Seconds 9
    $livePid = (& $taskAdb -s $Serial shell pidof org.obsandroid.port).Trim()
    if (-not $livePid) { throw 'Release R8 app failed to stay running after boot.' }
    $log = & $taskAdb -s $Serial logcat -d -v time
    $bootOk = [bool]($log | Select-String -Pattern 'Direct libobs boot \(zero Qt6\) ok=true')
    $vlcLoaded = [bool]($log | Select-String -Pattern 'Loaded plugin: libvlc-video\.so')
    $vlcDisabled = [bool]($log | Select-String -Pattern 'VLC video source disabled')
    $vlcOk = $vlcLoaded -and (-not $vlcDisabled)
    $ffOk = [bool]($log | Select-String -Pattern 'Load .*/libavcodec\.so.*: ok')
    $crashes = @($log | Select-String -Pattern 'FATAL EXCEPTION|SIGSEGV|SIGABRT|UnsatisfiedLinkError|NoSuchMethodError|ForegroundServiceStartNotAllowedException' | Where-Object { $_ -match "obsandroid|\(\s*$livePid\)" })
    $memLines = & $taskAdb -s $Serial shell dumpsys meminfo $livePid | Select-String -Pattern 'TOTAL PSS|Graphics|Native Heap'
    $report = [ordered]@{
        build_type = 'Release'
        package = 'org.obsandroid.port'
        pid = $livePid
        apk_bytes = (Get-Item -LiteralPath $releaseApk).Length
        boot_ok = $bootOk
        vlc_loaded = $vlcOk
        ffmpeg_loaded = $ffOk
        crash_count = $crashes.Count
        meminfo = @($memLines | ForEach-Object { $_.Line.Trim() })
        pass = ($bootOk -and $vlcOk -and $ffOk -and $crashes.Count -eq 0)
    }
    $reportJson = $report | ConvertTo-Json -Depth 4
    $reportJson | Set-Content -LiteralPath (Join-Path $taskResults 'device-release-smoke.json') -Encoding utf8
    if (-not $report.pass) { throw "Release R8 EGM smoke failed: $reportJson" }
    Write-Host "EGM_RELEASE_R8_PASS: $reportJson"
    return
}

$taskApk = Join-Path $taskResults 'egm-regression.apk'
if (-not $SkipBuild) {
    & (Join-Path $PSScriptRoot 'build-apk.ps1') -SdkRoot $SdkRoot -FlutterPath $FlutterPath -RegressionApp
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'android/app/build/outputs/apk/debug/app-debug.apk') -Destination $taskApk
}
if (-not (Test-Path -LiteralPath $taskApk)) { throw 'Build the regression APK first.' }
$taskBadging = & (Join-Path $SdkRoot 'build-tools/36.0.0/aapt2.exe') dump badging $taskApk
if ($LASTEXITCODE -or -not ($taskBadging -match "package: name='org.obsandroid.port.egmtest'")) {
    throw 'Refusing to install a non-regression APK for this test.'
}
& $taskAdb -s $Serial install -r $taskApk
if ($LASTEXITCODE) { throw 'Could not install isolated regression app.' }
$taskClear = & $taskAdb -s $Serial shell pm clear org.obsandroid.port.egmtest
if ($LASTEXITCODE -or $taskClear -notmatch 'Success') { throw 'Could not reset isolated EGM test data.' }
# pm clear resets runtime grants; grant only the isolated package afterward.
& $taskAdb -s $Serial shell pm grant org.obsandroid.port.egmtest android.permission.CAMERA
if ($LASTEXITCODE) { throw 'Could not grant camera permission to the isolated regression app.' }
& $taskAdb -s $Serial shell pm grant org.obsandroid.port.egmtest android.permission.WRITE_SECURE_SETTINGS
if ($LASTEXITCODE) { throw 'Could not grant temporary settings permission to the isolated regression app.' }
$taskRunId = [guid]::NewGuid().ToString('N')
& $taskAdb -s $Serial shell am start -S -W -f 0x10008000 -n org.obsandroid.port.egmtest/org.obsandroid.port.EgmRegressionActivity --es run_id $taskRunId
if ($LASTEXITCODE) { throw 'Could not launch regression activity.' }
$taskDeadline = [DateTime]::UtcNow.AddSeconds(75)
do {
    Start-Sleep -Milliseconds 300
    $taskRaw = @(& $taskAdb -s $Serial shell "run-as org.obsandroid.port.egmtest sh -c '[ -f files/egm-regression.json ] && cat files/egm-regression.json || true'") -join "`n"
    $taskReport = $null
    try { $taskReport = $taskRaw | ConvertFrom-Json } catch {}
    if ($taskReport -and $taskReport.PSObject.Properties['run_id'] -and $taskReport.run_id -eq $taskRunId) {
        $taskRaw | Set-Content -LiteralPath (Join-Path $taskResults 'device-regression.json') -Encoding utf8
        if (-not $taskReport.pass) { throw "EGM regression failed: $taskRaw" }
        & python (Join-Path $PSScriptRoot 'verify-egm-recordings.py') --adb $taskAdb --serial $Serial --report (Join-Path $taskResults 'device-regression.json')
        if ($LASTEXITCODE) { throw 'MP4 stop/restart validation failed.' }
        & $taskAdb -s $Serial shell pm revoke org.obsandroid.port.egmtest android.permission.CAMERA
        & $taskAdb -s $Serial shell pm revoke org.obsandroid.port.egmtest android.permission.WRITE_SECURE_SETTINGS
        Write-Host "EGM_DEVICE_PASS: $taskRaw"
        return
    }
} while ([DateTime]::UtcNow -lt $taskDeadline)
throw "EGM regression timed out; inspect only org.obsandroid.port.egmtest (:egmtest). Run id: $taskRunId"
