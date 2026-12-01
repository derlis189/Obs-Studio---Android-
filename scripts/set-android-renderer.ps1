# SPDX-License-Identifier: GPL-2.0-or-later
<#
.SYNOPSIS
Elige el controlador gráfico para OBS Android y consulta qué cargó libobs.
.EXAMPLE
.\scripts\set-android-renderer.ps1 -Renderer Vulkan -Restart
.EXAMPLE
.\scripts\set-android-renderer.ps1 -Renderer OpenGLES -Restart
.EXAMPLE
.\scripts\set-android-renderer.ps1 -Renderer Restore -Restart
#>
[CmdletBinding()]
param(
    [ValidateSet('Status', 'Default', 'OpenGLES', 'Vulkan', 'Restore')]
    [string]$Renderer = 'Status',
    [string]$Serial,
    [string]$SdkRoot,
    [switch]$Restart
)

. (Join-Path $PSScriptRoot 'common.ps1')
$packageName = 'org.obsandroid.port'
$packagesKey = 'angle_gl_driver_selection_pkgs'
$valuesKey = 'angle_gl_driver_selection_values'
$adbOnPath = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
$adb = if ($SdkRoot -or -not $adbOnPath) {
    Join-Path (Resolve-AndroidSdk $SdkRoot) 'platform-tools/adb.exe'
} else {
    $adbOnPath.Source
}

function Invoke-RendererAdb {
    param([string[]]$AdbArgs, [int[]]$AllowExit = @(0))
    $output = @(& $adb -s $Serial @AdbArgs)
    if ($LASTEXITCODE -notin $AllowExit) { throw "Error de ADB: $($AdbArgs -join ' ')" }
    return ($output -join "`n").Trim()
}

function Get-DriverSetting {
    param([string]$Key)
    $value = Invoke-RendererAdb @('shell', 'settings', 'get', 'global', $Key)
    if ($value -ceq 'null') { return $null }
    if ($value -notmatch '^[A-Za-z0-9.,_:-]*$') {
        throw "Formato inesperado en $Key. Se necesita revisar la configuración de ANGLE del teléfono."
    }
    return $value
}

function Set-DriverSetting {
    param([string]$Key, $Value)
    if ($null -eq $Value) {
        $null = Invoke-RendererAdb @('shell', 'settings', 'delete', 'global', $Key)
    } else {
        if ($Value -notmatch '^[A-Za-z0-9.,_:-]*$') { throw "Valor inválido para $Key." }
        $null = Invoke-RendererAdb @('shell', "settings put global $Key '$Value'")
    }
    if ((Get-DriverSetting $Key) -cne $Value) { throw "Android no aplicó el cambio en $Key." }
}

if ($Renderer -eq 'Status' -and $Restart) { throw '-Restart solo se usa al cambiar o restaurar el controlador.' }
if (-not $Serial) {
    $Serial = (& $adb get-serialno)
    if ($LASTEXITCODE -ne 0 -or -not $Serial -or $Serial -eq 'unknown') {
        throw 'Conecta el teléfono por ADB. Si hay varios dispositivos, indica -Serial.'
    }
}

$rawPackages = Get-DriverSetting $packagesKey
$rawValues = Get-DriverSetting $valuesKey
$packages = [System.Collections.Generic.List[string]]::new()
$values = [System.Collections.Generic.List[string]]::new()
if ($rawPackages) { $packages.AddRange([string[]]($rawPackages -csplit ',')) }
if ($rawValues) { $values.AddRange([string[]]($rawValues -csplit ',')) }
if ($packages.Count -ne $values.Count -or $packages.Contains('')) {
    throw 'Las listas de ANGLE del dispositivo no coinciden. Revísalas en las opciones de desarrollador antes de cambiar OBS.'
}
$index = $packages.IndexOf($packageName)
if ($index -ge 0 -and $packages.LastIndexOf($packageName) -ne $index) {
    throw 'Hay más de una entrada de OBS en las opciones de ANGLE del dispositivo.'
}
$currentChoice = if ($index -ge 0) { $values[$index] }
$forceAngle = (Get-DriverSetting 'angle_gl_driver_all_angle') -ceq '1'
$deviceEgl = Invoke-RendererAdb @('shell', 'getprop', 'ro.hardware.egl')

function Get-ActiveRenderer {
    $pidText = Invoke-RendererAdb @('shell', 'pidof', $packageName) @(0, 1)
    foreach ($appPid in ($pidText -split '\s+' | Where-Object { $_ -match '^\d+$' })) {
        $logs = Invoke-RendererAdb @('logcat', '-d', '--pid', $appPid, '-e',
            'Loading up OpenGL on adapter|OpenGL loaded successfully')
        $lines = @($logs -split "`n" | Select-String 'Loading up OpenGL on adapter|OpenGL loaded successfully')
        if ($lines.Count -lt 2 -or $lines[-1].Line -notmatch 'OpenGL loaded successfully') { continue }
        $driver = $lines[-2].Line.Trim()
        if ($driver -notmatch 'Loading up OpenGL on adapter') { continue }
        return [pscustomobject]@{ Pid = $appPid; Log = $driver }
    }
}

function Show-RendererStatus {
    param($Choice)
    $policy = switch -CaseSensitive ($Choice) {
        'angle' { 'ANGLE (Vulkan)' }
        'native' { 'OpenGL ES nativo' }
        default { 'Predeterminado de Android' }
    }
    Write-Host "$packageName en ${Serial}: $policy solicitado."
    if ($forceAngle) { Write-Warning 'Android tiene ANGLE forzado para todas las apps. Ese ajuste tiene prioridad.' }
    if ($deviceEgl -ceq 'angle' -and $Choice -ceq 'native') {
        Write-Warning 'Este Android usa ANGLE como controlador de sistema. Comprueba el controlador activo abajo.'
    }
    $deadline = [DateTime]::UtcNow.AddSeconds(10)
    do {
        $active = Get-ActiveRenderer
        if ($active -or -not $Restart) { break }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    if (-not $active) {
        Write-Host 'Controlador activo de OBS no confirmado. Abre la app y vuelve a consultar el estado.'
        return
    }
    Write-Host "Controlador activo de OBS (PID $($active.Pid)): $($active.Log)"
    if ($Choice -ceq 'angle' -and ($active.Log -notmatch 'ANGLE' -or $active.Log -notmatch 'Vulkan')) {
        Write-Warning 'OBS todavía no confirma Vulkan mediante ANGLE. Comprueba que el teléfono ofrece ese controlador y reinicia OBS.'
    } elseif ($Choice -ceq 'native' -and $active.Log -match 'ANGLE') {
        Write-Warning 'OBS sigue usando ANGLE. Reinicia OBS y vuelve a consultar el estado.'
    }
}

if ($Renderer -eq 'Status') {
    Show-RendererStatus $currentChoice
    return
}

$serialKey = $Serial -replace '[^A-Za-z0-9._-]', '_'
$outDir = Join-Path $ProjectRoot 'out/android/renderer'
$snapshotPath = Join-Path $outDir "$serialKey.json"
$snapshot = if (Test-Path -LiteralPath $snapshotPath) {
    Get-Content -LiteralPath $snapshotPath -Raw | ConvertFrom-Json
}
if ($snapshot -and $snapshot.Serial -cne $Serial) { throw 'La copia de la configuración corresponde a otro dispositivo.' }

$newChoice = switch ($Renderer) {
    'Vulkan' { 'angle' }
    'OpenGLES' { 'native' }
    'Default' { if ($index -ge 0) { 'default' } }
    'Restore' {
        if (-not $snapshot) { throw 'No hay una configuración original de OBS guardada para este dispositivo.' }
        $snapshot.Choice
    }
}

if ($newChoice -cne $currentChoice) {
    if ($null -eq $newChoice) {
        # Some Android versions keep EGL feature overrides in another list using the same indices.
        $features = Get-DriverSetting 'angle_egl_features'
        if ($index -lt ($packages.Count - 1) -and $features -and ($features -csplit ',').Count -gt ($index + 1)) {
            throw 'Quitar la entrada de OBS desplazaría las opciones EGL de otra app. Usa -Renderer Default para dejar que Android elija.'
        }
        $packages.RemoveAt($index)
        $values.RemoveAt($index)
    } elseif ($index -lt 0) {
        $packages.Add($packageName)
        $values.Add($newChoice)
    } else {
        $values[$index] = $newChoice
    }

    $nextPackages = if ($packages.Count -gt 0) { $packages -join ',' } elseif ($snapshot.PackagesWereEmpty) { '' }
    $nextValues = if ($values.Count -gt 0) { $values -join ',' } elseif ($snapshot.ValuesWereEmpty) { '' }
    if ((Get-DriverSetting $packagesKey) -cne $rawPackages -or (Get-DriverSetting $valuesKey) -cne $rawValues) {
        throw 'La configuración de ANGLE cambió en el dispositivo durante la operación. Vuelve a intentarlo.'
    }
    if (-not $snapshot) {
        New-Item -ItemType Directory -Force -Path $outDir | Out-Null
        [pscustomobject]@{
            Serial = $Serial
            Choice = $currentChoice
            PackagesWereEmpty = $rawPackages -ceq ''
            ValuesWereEmpty = $rawValues -ceq ''
        } | ConvertTo-Json | Set-Content -LiteralPath $snapshotPath -Encoding UTF8
    }

    try {
        if ($nextPackages -cne $rawPackages) { Set-DriverSetting $packagesKey $nextPackages }
        if ($nextValues -cne $rawValues) { Set-DriverSetting $valuesKey $nextValues }
    } catch {
        $writeError = $_
        try {
            if ($nextPackages -cne $rawPackages -and (Get-DriverSetting $packagesKey) -ceq $nextPackages) {
                Set-DriverSetting $packagesKey $rawPackages
            }
            if ($nextValues -cne $rawValues -and (Get-DriverSetting $valuesKey) -ceq $nextValues) {
                Set-DriverSetting $valuesKey $rawValues
            }
        } catch { Write-Warning "No se pudo restaurar la configuración tras el error: $_" }
        throw $writeError
    }
}

if ($Renderer -eq 'Restore') { Remove-Item -LiteralPath $snapshotPath }
if ($Restart) {
    $null = Invoke-RendererAdb @('shell', 'am', 'force-stop', $packageName)
    $launch = Invoke-RendererAdb @('shell', 'am', 'start', '-W', '-n', "$packageName/.LauncherActivity")
    if ($launch -notmatch '(?m)^Status: ok\s*$') { throw "Android no pudo abrir OBS: $launch" }
}
Show-RendererStatus $newChoice
