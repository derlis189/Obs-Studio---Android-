# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param([Parameter(Mandatory=$true)][string]$Serial, [string]$SdkRoot, [string]$FlutterPath, [switch]$SkipBuild, [string]$ResultsDirectory)
. (Join-Path $PSScriptRoot 'common.ps1')
$SdkRoot = Resolve-AndroidSdk $SdkRoot
$taskAdb = Join-Path $SdkRoot 'platform-tools/adb.exe'
$taskResults = if ($ResultsDirectory) { $ResultsDirectory } else { Join-Path $ProjectRoot 'out/egm-remediation-2026-11-30' }
New-Item -ItemType Directory -Force -Path $taskResults | Out-Null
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
    $taskRaw = @(& $taskAdb -s $Serial shell run-as org.obsandroid.port.egmtest cat files/egm-regression.json 2>$null) -join "`n"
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
