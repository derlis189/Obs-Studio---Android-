# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param([string]$SdkRoot)
. (Join-Path $PSScriptRoot 'common.ps1')
$taskSdk = Resolve-AndroidSdk $SdkRoot
$taskJava = Resolve-JavaHome
$taskResults = Join-Path $ProjectRoot 'out/source-performance-checks'
$taskClasses = Join-Path $taskResults 'classes'
New-Item -ItemType Directory -Force -Path $taskClasses | Out-Null
& "$taskJava/bin/javac.exe" -d $taskClasses (Join-Path $ProjectRoot 'android/app/src/main/java/org/obsandroid/port/SourceWorkBudget.java') (Join-Path $ProjectRoot 'android/native-tests/SourceWorkBudgetTest.java')
if ($LASTEXITCODE) { throw 'Source budget test compilation failed' }
& "$taskJava/bin/java.exe" -cp $taskClasses org.obsandroid.port.SourceWorkBudgetTest
if ($LASTEXITCODE) { throw 'Source budget test failed' }
$taskLlvm = Join-Path $taskSdk 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin'
$taskObject = Join-Path $taskResults 'audio-buffer-policy.obj'
$taskExe = Join-Path $taskResults 'audio-buffer-policy.exe'
& "$taskLlvm/clang++.exe" --target=x86_64-pc-windows-msvc -O2 -c (Join-Path $ProjectRoot 'android/native-tests/audio-buffer-policy-test.cpp') -o $taskObject
if ($LASTEXITCODE) { throw 'Audio buffer test compilation failed' }
& "$taskLlvm/ld.lld.exe" -flavor link /entry:main /subsystem:console /nodefaultlib "/out:$taskExe" $taskObject
if ($LASTEXITCODE) { throw 'Audio buffer test linking failed' }
& $taskExe
if ($LASTEXITCODE) { throw "Audio buffer policy failed at line $LASTEXITCODE" }
Write-Host 'AUDIO_BUFFER_POLICY_PASS: driver bursts, underruns, capacity, unsupported counters and stable recovery'
$taskObject = Join-Path $taskResults 'source-warmup-policy.obj'
$taskExe = Join-Path $taskResults 'source-warmup-policy.exe'
& "$taskLlvm/clang++.exe" --target=x86_64-pc-windows-msvc -O2 -c (Join-Path $ProjectRoot 'android/native-tests/source-warmup-policy-test.cpp') -o $taskObject
if ($LASTEXITCODE) { throw 'Warmup policy test compilation failed' }
& "$taskLlvm/ld.lld.exe" -flavor link /entry:main /subsystem:console /nodefaultlib "/out:$taskExe" $taskObject
if ($LASTEXITCODE) { throw 'Warmup policy test linking failed' }
& $taskExe
if ($LASTEXITCODE) { throw "Warmup policy failed at line $LASTEXITCODE" }
Write-Host 'SOURCE_WARMUP_POLICY_PASS: dimensions, filter count, estimated memory and overflow rejection'
