# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param([string]$SdkRoot, [string]$GradlePath, [string]$FlutterPath, [switch]$WithOmt, [switch]$WithSceneSwitcher, [switch]$WithNdi, [switch]$ExcludeProprietary, [switch]$AllowProprietaryRelease, [switch]$RegressionApp,
      [switch]$WithMobilePlugins, [switch]$Bundle, [switch]$DynamicFeatures,
      [ValidateSet('Debug', 'Release')][string]$BuildType = 'Debug',
      [ValidateSet('OFF', 'GENERATE', 'USE')][string]$PgoMode = 'OFF', [string]$PgoProfile)
. (Join-Path $PSScriptRoot 'common.ps1')
if ($BuildType -eq 'Release' -and -not $AllowProprietaryRelease) {
    $ExcludeProprietary = $true
}
if ($WithMobilePlugins) {
    $WithOmt = $true
    $WithSceneSwitcher = $true
    & "$PSScriptRoot/build-mobile-voice.ps1" -SdkRoot $SdkRoot
}
$flutterExecutable = Resolve-FlutterSdk $FlutterPath
$SdkRoot = Resolve-AndroidSdk $SdkRoot
$pgoStamp = Join-Path $ProjectRoot 'out/libobs-arm64/pgo-build.json'
if (Test-Path -LiteralPath $pgoStamp) {
    $pgoBuild = Get-Content -LiteralPath $pgoStamp -Raw | ConvertFrom-Json
    if ($pgoBuild.mode -ne $PgoMode) { throw 'Core/JNI PGO modes differ. Rebuild libobs with the same -PgoMode.' }
} elseif ($PgoMode -ne 'OFF') { throw 'Build libobs with the requested PGO mode first.' }
if ($PgoMode -eq 'USE') {
    if (-not $PgoProfile -or -not (Test-Path -LiteralPath $PgoProfile -PathType Leaf)) { throw 'PGO USE requires a merged .profdata file.' }
    $PgoProfile = (Resolve-Path -LiteralPath $PgoProfile).Path
    if ((Get-FileHash -LiteralPath $PgoProfile -Algorithm SHA256).Hash -ne $pgoBuild.profileSha256) { throw 'Core and JNI must use the same PGO profile.' }
}
$env:JAVA_HOME = Resolve-JavaHome
if (-not $GradlePath) {
    $GradlePath = Join-Path $ProjectRoot 'android/gradlew.bat'
}
if (-not (Test-Path -LiteralPath $GradlePath)) { throw "Gradle launcher not found: $GradlePath" }
$cmakeDir = (Join-Path $ProjectRoot 'tools/cmake-3.30.8-windows-x86_64').Replace('\', '/')
$sdk = $SdkRoot.Replace('\', '/')
$assetRoot = Join-Path $ProjectRoot 'out/android/staged-assets'
if (Test-Path -LiteralPath $assetRoot) { Remove-Item -LiteralPath $assetRoot -Recurse -Force }
New-Item -ItemType Directory -Force -Path $assetRoot | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') | Out-Null
foreach ($ffLib in @('libavutil.so', 'libswresample.so', 'libswscale.so', 'libavcodec.so', 'libavformat.so')) {
    $ffSrc = Join-Path $ProjectRoot "out/deps/arm64-v8a/lib/$ffLib"
    if (Test-Path -LiteralPath $ffSrc) {
        Copy-Item -LiteralPath $ffSrc -Destination (Join-Path $ProjectRoot "out/android/jniLibs/arm64-v8a/$ffLib") -Force
    }
}
Copy-Item -LiteralPath (Join-Path $ProjectRoot 'out/libobs-arm64/libobs/libobs.so') -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a/libobs.so') -Force
$nativeFiles = @('libobs-opengl/libobs-opengl.so', 'plugins/image-source/libimage-source.so', 'plugins/obs-transitions/libobs-transitions.so')
foreach ($relative in $nativeFiles) {
    Copy-Item -LiteralPath (Join-Path $ProjectRoot "out/libobs-arm64/$relative") -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
}
foreach ($module in @('obs-filters', 'obs-ffmpeg', 'vlc-video')) {
    $binary = Join-Path $ProjectRoot "out/libobs-arm64/plugins/$module/lib$module.so"
    if (Test-Path -LiteralPath $binary) {
        Copy-Item -LiteralPath $binary -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
        New-Item -ItemType Directory -Force -Path "$assetRoot/obs-modules/core/$module" | Out-Null
        Copy-Item -Path (Join-Path $ProjectRoot "out/src/obs-studio/plugins/$module/data/*") -Destination "$assetRoot/obs-modules/core/$module" -Recurse -Force
    }
}
$advancedMasksSource = Join-Path $ProjectRoot 'out/advanced-masks-src'
$advancedMasksBinary = Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-advanced-masks/libobs-advanced-masks.so'
if (Test-Path -LiteralPath $advancedMasksBinary) {
    Copy-Item -LiteralPath $advancedMasksBinary -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
    $advancedMasksData = "$assetRoot/obs-modules/core/obs-advanced-masks"
    New-Item -ItemType Directory -Force -Path $advancedMasksData | Out-Null
    Copy-Item -Path (Join-Path $advancedMasksSource 'data/*') -Destination $advancedMasksData -Recurse -Force
    $advancedMasksLicense = "$assetRoot/licenses/advanced-masks"
    New-Item -ItemType Directory -Force -Path $advancedMasksLicense | Out-Null
    Copy-Item -LiteralPath (Join-Path $advancedMasksSource 'LICENSE') -Destination (Join-Path $advancedMasksLicense 'LICENSE') -Force
}
$strokeGlowShadowSource = Join-Path $ProjectRoot 'out/stroke-glow-shadow-src'
$strokeGlowShadowBinary = Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-stroke-glow-shadow/libobs-stroke-glow-shadow.so'
if (Test-Path -LiteralPath $strokeGlowShadowBinary) {
    Copy-Item -LiteralPath $strokeGlowShadowBinary -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
    $strokeGlowShadowData = "$assetRoot/obs-modules/core/obs-stroke-glow-shadow"
    New-Item -ItemType Directory -Force -Path $strokeGlowShadowData | Out-Null
    Copy-Item -Path (Join-Path $strokeGlowShadowSource 'data/*') -Destination $strokeGlowShadowData -Recurse -Force
    $strokeGlowShadowLicense = "$assetRoot/licenses/stroke-glow-shadow"
    New-Item -ItemType Directory -Force -Path $strokeGlowShadowLicense | Out-Null
    Copy-Item -LiteralPath (Join-Path $strokeGlowShadowSource 'LICENSE') -Destination (Join-Path $strokeGlowShadowLicense 'LICENSE') -Force
}
foreach ($extraPlugin in @(
    @{ Name = 'waveform'; Src = 'out/waveform-src'; Lic = 'waveform' },
    @{ Name = 'html-source'; Src = 'out/html-source-src'; Lic = 'html-source' },
    @{ Name = 'obs-composite-blur'; Src = 'out/composite-blur-src'; Lic = 'composite-blur' },
    @{ Name = 'source-clone'; Src = 'out/source-clone-src'; Lic = 'source-clone' },
    @{ Name = 'downstream-keyer'; Src = 'out/downstream-keyer-src'; Lic = 'downstream-keyer' }
)) {
    $pSrc = Join-Path $ProjectRoot $extraPlugin.Src
    $pBin = Join-Path $ProjectRoot "out/libobs-arm64/plugins/$($extraPlugin.Name)/lib$($extraPlugin.Name).so"
    if (Test-Path -LiteralPath $pBin) {
        Copy-Item -LiteralPath $pBin -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
        $pData = "$assetRoot/obs-modules/core/$($extraPlugin.Name)"
        New-Item -ItemType Directory -Force -Path $pData | Out-Null
        if (Test-Path -LiteralPath (Join-Path $pSrc 'data')) {
            Copy-Item -Path (Join-Path $pSrc 'data/*') -Destination $pData -Recurse -Force
        }
        $pLicDir = "$assetRoot/licenses/$($extraPlugin.Lic)"
        New-Item -ItemType Directory -Force -Path $pLicDir | Out-Null
        $pLicFile = Join-Path $pSrc 'LICENSE'
        if (Test-Path -LiteralPath $pLicFile) {
            Copy-Item -LiteralPath $pLicFile -Destination (Join-Path $pLicDir 'LICENSE') -Force
        }
    }
}
$fftwLicense = Join-Path $ProjectRoot 'out/waveform-src/deps/fftw-3.3.11/COPYING'
if (Test-Path -LiteralPath $fftwLicense) {
    $waveformLicenses = "$assetRoot/licenses/waveform"
    New-Item -ItemType Directory -Force -Path $waveformLicenses | Out-Null
    Copy-Item -LiteralPath $fftwLicense -Destination (Join-Path $waveformLicenses 'FFTW-COPYING') -Force
}
$libvlcBin = Join-Path $ProjectRoot 'out/deps/libvlc/extracted/jni/arm64-v8a/libvlc.so'
if (Test-Path -LiteralPath $libvlcBin) {
    Copy-Item -LiteralPath $libvlcBin -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a/libvlc.so') -Force
}
$libndiStaged = Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a/libndi.so'
$libndiBin = Join-Path $ProjectRoot 'out/deps/ndi/arm64-v8a/libndi.so'
$bundleNdi = $false
if (-not $ExcludeProprietary) {
    if ($WithNdi -and -not (Test-Path -LiteralPath $libndiBin)) {
        throw "libndi.so not found: $libndiBin"
    }
    if (Test-Path -LiteralPath $libndiBin) {
        Copy-Item -LiteralPath $libndiBin -Destination $libndiStaged -Force
        $bundleNdi = $true
        Write-Host "Bundling local gitignored libndi.so into APK ($libndiBin)"
    } elseif (Test-Path -LiteralPath $libndiStaged) {
        Remove-Item -LiteralPath $libndiStaged -Force
    }
} elseif (Test-Path -LiteralPath $libndiStaged) {
    Remove-Item -LiteralPath $libndiStaged -Force
}
if (-not $ExcludeProprietary) {
    $cubismCandidate = @(
        (Join-Path $ProjectRoot 'out/deps/vtuber/live2dcubismcore.min.js'),
        (Join-Path $ProjectRoot 'android/app/src/main/assets/vtuber/live2dcubismcore.min.js')
    ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if ($cubismCandidate) {
        $cubismDestDir = Join-Path $assetRoot 'vtuber'
        New-Item -ItemType Directory -Force -Path $cubismDestDir | Out-Null
        Copy-Item -LiteralPath $cubismCandidate -Destination (Join-Path $cubismDestDir 'live2dcubismcore.min.js') -Force
        Write-Host "Bundling local gitignored live2dcubismcore.min.js into APK ($cubismCandidate)"
    }
}
if (Test-Path -LiteralPath (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-outputs/libobs-outputs.so')) {
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-outputs/libobs-outputs.so') -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a') -Force
    New-Item -ItemType Directory -Force -Path "$assetRoot/obs-modules/core/obs-outputs" | Out-Null
    Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-outputs/data/*') -Destination "$assetRoot/obs-modules/core/obs-outputs" -Recurse -Force
}
$x264Bin = @(
    (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-x264/libobs-x264.so'),
    (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-x264/obs-x264.so')
) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if ($x264Bin) {
    Copy-Item -LiteralPath $x264Bin -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a/libobs-x264.so') -Force
    New-Item -ItemType Directory -Force -Path "$assetRoot/obs-modules/core/obs-x264" | Out-Null
    if (Test-Path -LiteralPath (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-x264/data')) {
        Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-x264/data/*') -Destination "$assetRoot/obs-modules/core/obs-x264" -Recurse -Force
    }
}
$webrtcBin = @(
    (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-webrtc/libobs-webrtc.so'),
    (Join-Path $ProjectRoot 'out/libobs-arm64/plugins/obs-webrtc/obs-webrtc.so')
) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if ($webrtcBin) {
    Copy-Item -LiteralPath $webrtcBin -Destination (Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a/libobs-webrtc.so') -Force
    New-Item -ItemType Directory -Force -Path "$assetRoot/obs-modules/core/obs-webrtc" | Out-Null
    if (Test-Path -LiteralPath (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-webrtc/data')) {
        Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-webrtc/data/*') -Destination "$assetRoot/obs-modules/core/obs-webrtc" -Recurse -Force
    }
}
New-Item -ItemType Directory -Force -Path "$assetRoot/libobs", "$assetRoot/obs-modules/core/image-source", "$assetRoot/obs-modules/core/obs-transitions" | Out-Null
Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/libobs/data/*') -Destination "$assetRoot/libobs" -Recurse -Force
Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/image-source/data/*') -Destination "$assetRoot/obs-modules/core/image-source" -Recurse -Force
Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/obs-transitions/data/*') -Destination "$assetRoot/obs-modules/core/obs-transitions" -Recurse -Force
if ($BuildType -eq 'Debug' -or $RegressionApp) {
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'android/test-assets/android-test.png') -Destination "$assetRoot/libobs/android-test.png" -Force
}

$frontendLib = Join-Path $ProjectRoot 'out/libobs-arm64/frontend/libobs-studio_arm64-v8a.so'
if (Test-Path -LiteralPath $frontendLib) {
    $jniDest = Join-Path $ProjectRoot 'out/android/jniLibs/arm64-v8a'
    Copy-Item -LiteralPath $frontendLib -Destination $jniDest -Force
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'out/libobs-arm64/frontend/api/libobs-frontend-api.so') -Destination $jniDest -Force
    $qtRoot = Join-Path $ProjectRoot 'tools/qt6/6.9.3/android_arm64_v8a'
    foreach ($qtLib in @('Core', 'Gui', 'Network', 'OpenGL', 'OpenGLWidgets', 'Svg', 'Widgets', 'Xml')) {
        Copy-Item -LiteralPath (Join-Path $qtRoot "lib/libQt6${qtLib}_arm64-v8a.so") -Destination $jniDest -Force
    }
    foreach ($qtPlugin in @(
        'platforms/libplugins_platforms_qtforandroid_arm64-v8a.so',
        'iconengines/libplugins_iconengines_qsvgicon_arm64-v8a.so',
        'imageformats/libplugins_imageformats_qsvg_arm64-v8a.so',
        'imageformats/libplugins_imageformats_qjpeg_arm64-v8a.so',
        'imageformats/libplugins_imageformats_qgif_arm64-v8a.so',
        'imageformats/libplugins_imageformats_qico_arm64-v8a.so',
        'styles/libplugins_styles_qandroidstyle_arm64-v8a.so'
    )) {
        Copy-Item -LiteralPath (Join-Path $qtRoot "plugins/$qtPlugin") -Destination $jniDest -Force
    }
    New-Item -ItemType Directory -Force -Path "$assetRoot/obs-studio/authors" | Out-Null
    Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/frontend/data/*') -Destination "$assetRoot/obs-studio" -Recurse -Force
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'out/src/obs-studio/AUTHORS') -Destination "$assetRoot/obs-studio/authors/AUTHORS" -Force
    # Lua scripting (LuaJIT VM + obs-scripting + SWIG obslua module) and Qt frontend-tools (Tools -> Scripts)
    $luajitSo = Join-Path $ProjectRoot 'out/deps/arm64-v8a/lib/libluajit-5.1.so'
    if (Test-Path -LiteralPath $luajitSo) { Copy-Item -LiteralPath $luajitSo -Destination $jniDest -Force }
    foreach ($pair in @(
        @{ Src = @('shared/obs-scripting/libobs-scripting.so', 'plugins/frontend-tools/shared/obs-scripting/libobs-scripting.so', 'shared/obs-scripting/obs-scripting.so'); Dst = 'libobs-scripting.so' },
        @{ Src = @('shared/obs-scripting/obslua/libobslua.so', 'shared/obs-scripting/obslua/obslua.so', 'plugins/frontend-tools/shared/obs-scripting/obslua/libobslua.so'); Dst = 'libobslua.so' },
        @{ Src = @('plugins/frontend-tools/libfrontend-tools.so', 'plugins/frontend-tools/frontend-tools.so'); Dst = 'libfrontend-tools.so' }
    )) {
        $found = $pair.Src | ForEach-Object { Join-Path $ProjectRoot "out/libobs-arm64/$_" } | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
        if ($found) { Copy-Item -LiteralPath $found -Destination (Join-Path $jniDest $pair.Dst) -Force }
    }
    if (Test-Path -LiteralPath (Join-Path $jniDest 'libfrontend-tools.so')) {
        New-Item -ItemType Directory -Force -Path "$assetRoot/obs-modules/core/frontend-tools" | Out-Null
        Copy-Item -Path (Join-Path $ProjectRoot 'out/src/obs-studio/plugins/frontend-tools/data/*') -Destination "$assetRoot/obs-modules/core/frontend-tools" -Recurse -Force
    }
}
@("sdk.dir=$sdk", "cmake.dir=$cmakeDir") | Set-Content -LiteralPath (Join-Path $ProjectRoot 'android/local.properties') -Encoding ascii
$flutterDir = Join-Path $ProjectRoot 'flutter_ui'
$flutterRepo = Join-Path $flutterDir 'build/host/outputs/repo'
if (Test-Path -LiteralPath (Join-Path $flutterDir 'pubspec.yaml')) {
    $aarFile = Join-Path $flutterRepo 'org/obsandroid/obs_flutter_ui/flutter_release/1.0/flutter_release-1.0.aar'
    $inputStamp = Join-Path $flutterRepo '.obs-input-sha256'
    $inputFiles = @(
        Get-ChildItem -LiteralPath (Join-Path $flutterDir 'lib'), (Join-Path $flutterDir 'assets') -Recurse -File
        Get-Item -LiteralPath (Join-Path $flutterDir 'pubspec.yaml'), (Join-Path $flutterDir 'pubspec.lock')
    ) | Sort-Object FullName
    $fingerprintParts = @((Get-FileHash -LiteralPath (Join-Path $ProjectRoot 'dependencies-lock.json') -Algorithm SHA256).Hash)
    $fingerprintParts += $inputFiles | ForEach-Object {
        $_.FullName.Substring($flutterDir.Length).Replace('\', '/') + ':' + (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash
    }
    $fingerprintSha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $fingerprint = [BitConverter]::ToString($fingerprintSha.ComputeHash(
            [Text.Encoding]::UTF8.GetBytes(($fingerprintParts -join "`n")))).Replace('-', '').ToLowerInvariant()
    } finally { $fingerprintSha.Dispose() }
    $needsFlutterBuild = -not (Test-Path -LiteralPath $aarFile) -or -not (Test-Path -LiteralPath $inputStamp)
    if (-not $needsFlutterBuild) {
        $needsFlutterBuild = (Get-Content -LiteralPath $inputStamp -Raw).Trim() -ne $fingerprint
    }
    if ($needsFlutterBuild) {
        Write-Host "Building Flutter UI AAR (arm64-v8a AOT release)..."
        Push-Location $flutterDir
        try {
            & $flutterExecutable build aar --no-debug --no-profile --target-platform android-arm64
            if ($LASTEXITCODE -ne 0) { throw "flutter build aar failed with exit code $LASTEXITCODE" }
            $fingerprint | Set-Content -LiteralPath $inputStamp -Encoding ascii
        } finally {
            Pop-Location
        }
    }
}
# Identify the actual local sources, including uncommitted Android/UI changes.
$buildIdentityFiles = @(Get-ChildItem -LiteralPath (Join-Path $ProjectRoot 'android/app/src'), (Join-Path $ProjectRoot 'flutter_ui/lib') -Recurse -File |
    Where-Object { $_.Extension -in '.cpp', '.h', '.java', '.dart', '.rs' })
$buildIdentityFiles += Get-Item -LiteralPath (Join-Path $ProjectRoot 'out/src/obs-studio/frontend/utility/android-tools.cpp'), (Join-Path $ProjectRoot 'out/src/obs-studio/frontend/utility/android-touch-crop.hpp'), (Join-Path $ProjectRoot 'out/src/obs-studio/frontend/widgets/OBSBasic_SceneCollections.cpp')
$buildIdentityFiles += Get-Item -LiteralPath (Join-Path $ProjectRoot 'dependencies-lock.json')
foreach ($visualModule in @('waveform', 'html-source')) {
    $visualBinary = Join-Path $ProjectRoot "out/libobs-arm64/plugins/$visualModule/lib$visualModule.so"
    if (Test-Path -LiteralPath $visualBinary) { $buildIdentityFiles += Get-Item -LiteralPath $visualBinary }
}
$buildIdentityText = (($buildIdentityFiles | Sort-Object FullName | ForEach-Object { (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash }) -join '')
if ($WithMobilePlugins) {
    $buildIdentityText += (Get-FileHash "$ProjectRoot/out/mobile-plugins/stage/jniLibs/arm64-v8a/libobs-voice.so").Hash
    $buildIdentityText += (Get-FileHash "$ProjectRoot/out/mobile-plugins/tiny.bin").Hash
}
if ($WithOmt) { $buildIdentityText += (Get-FileHash "$ProjectRoot/out/omt-arm64/libomtplugin.so").Hash }
if ($WithSceneSwitcher) { $buildIdentityText += (Get-FileHash "$ProjectRoot/out/android-scene-switcher/jniLibs/arm64-v8a/libadvanced-scene-switcher.so").Hash }
$buildIdentityHasher = [System.Security.Cryptography.SHA256]::Create()
try { $buildRevision = [BitConverter]::ToString($buildIdentityHasher.ComputeHash([Text.Encoding]::UTF8.GetBytes($buildIdentityText))).Replace('-', '').Substring(0, 12).ToLowerInvariant() }
finally { $buildIdentityHasher.Dispose() }
$assembleTask = if ($BuildType -eq 'Release') { ':app:assembleRelease' } else { ':app:assembleDebug' }
$bundleTask = if ($BuildType -eq 'Release') { ':app:bundleRelease' } else { ':app:bundleDebug' }
$gradleTasks = if ($DynamicFeatures -and $Bundle) { @($bundleTask) } elseif ($Bundle) { @($assembleTask, $bundleTask) } else { @($assembleTask) }
$gradleArgs = @('-p', (Join-Path $ProjectRoot 'android')) + $gradleTasks + @('--console=plain', "-PobsBuildRevision=$buildRevision")
if ($DynamicFeatures) { $gradleArgs += '-PobsDynamicFeatures=true' }
$gradleArgs += @("-PobsPgoMode=$PgoMode", "-PobsPgoProfile=$PgoProfile")
if ($RegressionApp) { $gradleArgs += '-PegmRegressionApp=true' }
if ($WithMobilePlugins) { $gradleArgs += '-PwithMobileVoice=true' }
if ($WithSceneSwitcher) {
    $switcherStage = Join-Path $ProjectRoot 'out/android-scene-switcher'
    foreach ($name in @('advanced-scene-switcher', 'advanced-scene-switcher-lib', 'advanced-scene-switcher-base')) {
        if (-not (Test-Path -LiteralPath "$switcherStage/jniLibs/arm64-v8a/lib$name.so")) {
            throw 'Run build-scene-switcher.ps1 before packaging Scene Switcher.'
        }
    }
    $switcherSource = Join-Path $ProjectRoot 'out/scene-switcher-src'
    $switcherAssets = "$switcherStage/assets/obs-modules/core/advanced-scene-switcher"
    New-Item -ItemType Directory -Force -Path $switcherAssets, "$switcherStage/assets/licenses/advanced-scene-switcher" | Out-Null
    Copy-Item -Path "$switcherSource/data/*" -Destination $switcherAssets -Recurse -Force
    Copy-Item -LiteralPath "$switcherSource/LICENSE" -Destination "$switcherStage/assets/licenses/advanced-scene-switcher/LICENSE" -Force
    Copy-Item -LiteralPath "$switcherSource/deps/json/LICENSE.MIT" -Destination "$switcherStage/assets/licenses/advanced-scene-switcher/LICENSE-json" -Force
    Copy-Item -LiteralPath "$switcherSource/deps/asio/LICENSE_1_0.txt" -Destination "$switcherStage/assets/licenses/advanced-scene-switcher/LICENSE-asio" -Force
    Copy-Item -LiteralPath "$switcherSource/deps/websocketpp/COPYING" -Destination "$switcherStage/assets/licenses/advanced-scene-switcher/LICENSE-websocketpp" -Force
    Copy-Item -LiteralPath (Join-Path $ProjectRoot 'docs/SCENE-SWITCHER-SOURCE.txt') -Destination "$switcherStage/assets/licenses/advanced-scene-switcher/SOURCE.txt" -Force
    $gradleArgs += '-PwithSceneSwitcher=true'
}
if ($WithOmt) {
    $omtStage = Join-Path $ProjectRoot 'out/omt-arm64'
    $omtDest = Join-Path $ProjectRoot 'out/android-omt/jniLibs/arm64-v8a'
    New-Item -ItemType Directory -Force -Path $omtDest | Out-Null
    foreach ($file in @('libomtplugin.so', 'libvmx.so')) {
        $binary = Join-Path $omtStage $file
        if (-not (Test-Path -LiteralPath $binary)) { throw 'Run build-omt.ps1 before packaging OMT.' }
        Copy-Item -LiteralPath $binary -Destination $omtDest -Force
    }
    $gradleArgs += '-PwithOmt=true'
}
if ($ExcludeProprietary) {
    $gradleArgs += '-PexcludeProprietary=true'
} else {
    if ($AllowProprietaryRelease) {
        $gradleArgs += '-PallowProprietaryRelease=true'
    }
    if ($bundleNdi) {
        $gradleArgs += '-PwithNdi=true'
    }
}
$logName = if ($BuildType -eq 'Release') { 'assemble-release.log' } else { 'assemble-debug.log' }
$result = Invoke-Recorded $GradlePath $gradleArgs (Join-Path $ProjectRoot "out/android/logs/$logName")
if ($result.exitCode) { throw "APK build failed: $($result.log)" }
if ($BuildType -eq 'Release') {
    $apk = @(
        (Join-Path $ProjectRoot 'android/app/build/outputs/apk/release/app-release.apk'),
        (Join-Path $ProjectRoot 'android/app/build/outputs/apk/release/app-release-unsigned.apk')
    ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
} else {
    $apk = Join-Path $ProjectRoot 'android/app/build/outputs/apk/debug/app-debug.apk'
}
if ($apk -and (Test-Path -LiteralPath $apk)) {
    Write-Host "Built APK ($BuildType): $apk"
    Get-FileHash -LiteralPath $apk -Algorithm SHA256 | Select-Object Hash,Path
}
if ($Bundle) {
    $aab = if ($BuildType -eq 'Release') {
        Join-Path $ProjectRoot 'android/app/build/outputs/bundle/release/app-release.aab'
    } else {
        Join-Path $ProjectRoot 'android/app/build/outputs/bundle/debug/app-debug.aab'
    }
    if (Test-Path -LiteralPath $aab) {
        Write-Host ("Built AAB ($BuildType): $aab ({0:N2} MB)" -f ((Get-Item -LiteralPath $aab).Length / 1MB))
        Get-FileHash -LiteralPath $aab -Algorithm SHA256 | Select-Object Hash,Path
    }
}
