# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param([ValidateSet('Training', 'Optimized', 'Baseline')][string]$Stage = 'Training',
      [string]$Profile, [string]$SdkRoot, [string]$FlutterPath,
      [switch]$WithOmt, [switch]$WithSceneSwitcher, [switch]$RegressionApp)
. (Join-Path $PSScriptRoot 'common.ps1')
$taskSdk = Resolve-AndroidSdk $SdkRoot
$taskMode = switch ($Stage) { 'Training' { 'GENERATE' } 'Optimized' { 'USE' } 'Baseline' { 'OFF' } }
if ($Stage -eq 'Optimized') {
    if (-not $Profile -or -not (Test-Path -LiteralPath $Profile -PathType Leaf)) { throw 'Provide a trained .profdata profile.' }
    $Profile = (Resolve-Path -LiteralPath $Profile).Path
    & "$taskSdk/ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-profdata.exe" show $Profile
    if ($LASTEXITCODE) { throw 'LLVM rejected the PGO profile.' }
}
& (Join-Path $PSScriptRoot 'build-libobs.ps1') -Frontend -SdkRoot $taskSdk -PgoMode $taskMode -PgoProfile $Profile
& (Join-Path $PSScriptRoot 'build-apk.ps1') -SdkRoot $taskSdk -FlutterPath $FlutterPath -PgoMode $taskMode -PgoProfile $Profile -WithOmt:$WithOmt -WithSceneSwitcher:$WithSceneSwitcher -RegressionApp:($RegressionApp -or $Stage -eq 'Training')
$taskArtifact = Join-Path $ProjectRoot "out/artifacts/OBS-Android-PGO-$Stage.apk"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $taskArtifact) | Out-Null
Copy-Item -LiteralPath (Join-Path $ProjectRoot 'android/app/build/outputs/apk/debug/app-debug.apk') -Destination $taskArtifact -Force
Get-FileHash -LiteralPath $taskArtifact -Algorithm SHA256
