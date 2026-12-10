# SPDX-License-Identifier: GPL-2.0-or-later
[CmdletBinding()]
param([string]$JsonJar)
. (Join-Path $PSScriptRoot 'common.ps1')
$jdk = Resolve-JavaHome
if (-not $JsonJar) {
    $JsonJar = Get-ChildItem -LiteralPath "$env:USERPROFILE/.gradle/caches/modules-2/files-2.1/org.json/json/20240303" -Recurse -Filter 'json-20240303.jar' |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $JsonJar -or -not (Test-Path -LiteralPath $JsonJar)) { throw 'Provide the org.json 20240303 test dependency with -JsonJar.' }
$testSources = Join-Path $ProjectRoot 'android/native-tests/websocket'
$classes = Join-Path $ProjectRoot 'out/p2-websocket/classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$sources = @(Get-ChildItem -LiteralPath $testSources -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName)
$sources += Join-Path $ProjectRoot 'android/app/src/main/java/org/obsandroid/port/ObsWebSocketV5.java'
& "$jdk/bin/javac.exe" -encoding UTF-8 -cp $JsonJar -d $classes @sources
if ($LASTEXITCODE) { throw 'WebSocket test compilation failed.' }
& "$jdk/bin/java.exe" -cp "$classes;$JsonJar" org.obsandroid.port.WebSocketRegression
if ($LASTEXITCODE) { throw 'WebSocket protocol regression failed.' }
