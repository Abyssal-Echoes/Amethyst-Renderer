<#
.SYNOPSIS
Starts Minecraft with the newest Amethyst build, to look at it by hand.

.DESCRIPTION
Uses the libraries of the standard launcher directory, like benchmark.ps1, but without the frame capture
mod. Each run gets its own game directory under build/preview. With -World, the save is copied there first,
so the original is never opened. The game opens on the title screen and stays open until you close it.

-Config copies an amethyst-renderer.json into the run's config folder. -Join opens the copied save directly,
using Minecraft's quick play, and needs -World. -Server joins a server instead, such as 127.0.0.1:25599. -Options adds lines to options.txt, such as 'enableVsync:false'.
-NoAmethyst leaves the Amethyst jar out, to compare with the unmodified game.

-ConfigDir copies every file of a folder into the run's config folder, such as iris.properties and
DistantHorizons.toml for a reference run with other mods.

-SmokeSeconds starts the game, waits that many seconds and then stops it. It prints one line, "alive" or
"exited 0x...", for counting crashes while the game starts.

.EXAMPLE
pwsh -File tools/preview.ps1 -Java 'C:/Program Files/Microsoft/jdk-25.0.3.9-hotspot/bin/java.exe' -World "$env:APPDATA/.minecraft/saves/Void Benchmark"
#>
param(
    [Parameter(Mandatory)][string]$Java,
    [string]$GameVersion = '26.3',
    [string]$World,
    [string]$AmethystJar,
    [string]$Config,
    [string]$ConfigDir,
    [switch]$Join,
    [string]$Server,
    [string]$Username = 'AmethystDev',
    [string[]]$ExtraMods = @(),
    [ValidateSet('vulkan', 'opengl')][string]$GraphicsApi = 'vulkan',
    [int]$Width = 1600,
    [int]$Height = 900,
    [string[]]$Options = @(),
    [switch]$NoAmethyst,
    [int]$SmokeSeconds = 0,
    [string[]]$JvmArgs = @()
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$minecraft = Join-Path $env:APPDATA '.minecraft'
# From the launcher's folder, or as Gradle downloaded it to build for that version.
$loom = Join-Path $HOME '.gradle/caches/fabric-loom'
$gameJson = @("$minecraft/versions/$GameVersion/$GameVersion.json", "$loom/$GameVersion/mojang_minecraft_info.json") |
    Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
$gameJar = @("$minecraft/versions/$GameVersion/$GameVersion.jar", "$loom/$GameVersion/minecraft-client.jar") |
    Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
if (-not $gameJson -or -not $gameJar) { throw "Minecraft $GameVersion is not on this computer." }
$game = Get-Content -Raw -LiteralPath $gameJson | ConvertFrom-Json
$assets = Join-Path $minecraft 'assets'
$assetIndex = $game.assetIndex.id
if (-not (Test-Path -LiteralPath "$assets/indexes/$assetIndex.json")) {
    $assets = Join-Path $loom 'assets'
    $assetIndex = "$GameVersion-$assetIndex"
}
function Find-Library([string]$Name, [string]$Path) {
    $installed = Join-Path "$minecraft/libraries" $Path
    if (Test-Path -LiteralPath $installed) { return $installed }
    $group, $artifact, $version, $null = $Name.Split(':')
    $cached = Get-ChildItem "$HOME/.gradle/caches/modules-2/files-2.1/$group/$artifact/$version/*/$(Split-Path -Leaf $Path)" -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if (-not $cached) { throw "Missing library $Name" }
    $cached.FullName
}
$fabric = Get-Content -Raw -LiteralPath (Join-Path $minecraft 'versions/fabric-loader-0.20.1-26.3/fabric-loader-0.20.1-26.3.json') | ConvertFrom-Json
$run = Join-Path $project ("build/preview/{0}" -f [guid]::NewGuid().ToString('N'))
$mods = Join-Path $run 'mods'
New-Item -ItemType Directory -Path $mods -Force | Out-Null
if ($env:AMETHYST_TEST_PACK) {
    New-Item -ItemType Directory -Path "$run/shaderpacks" -Force | Out-Null
    # Several packs can be given, separated by ';'.
    foreach ($pack in $env:AMETHYST_TEST_PACK.Split(';')) {
        Copy-Item -LiteralPath "$minecraft/shaderpacks/$pack" -Destination "$run/shaderpacks/"
    }
}

$mod = if ($AmethystJar) {
    Get-Item -LiteralPath $AmethystJar
} else {
    Get-ChildItem (Join-Path $project 'build/libs') -Filter "amethyst-renderer-*+$GameVersion.jar" |
        Where-Object Name -NotMatch '-(sources|frame-capture|dev-tools)\.jar$' |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
}
if (-not $mod) { throw 'Run gradlew build to generate the Amethyst mod.' }
if (-not $NoAmethyst) { Copy-Item -LiteralPath $mod.FullName -Destination $mods }
foreach ($extra in $ExtraMods) { Copy-Item -LiteralPath $extra -Destination $mods }
if ($Config) {
    New-Item -ItemType Directory -Path (Join-Path $run 'config') -Force | Out-Null
    Copy-Item -LiteralPath $Config -Destination (Join-Path $run 'config/amethyst-renderer.json')
}
if ($ConfigDir) {
    New-Item -ItemType Directory -Path (Join-Path $run 'config') -Force | Out-Null
    Get-ChildItem -LiteralPath $ConfigDir -File | Copy-Item -Destination (Join-Path $run 'config')
}
if ($Join -and -not $World) { throw '-Join needs -World.' }

if ($World) {
    $worldPath = (Resolve-Path -LiteralPath $World).Path
    if (-not (Test-Path -LiteralPath (Join-Path $worldPath 'level.dat'))) { throw 'World must be a Minecraft save directory.' }
    $copy = Join-Path $run ('saves/' + (Split-Path -Leaf $worldPath))
    New-Item -ItemType Directory -Path $copy -Force | Out-Null
    Get-ChildItem -LiteralPath $worldPath -Force | Where-Object Name -NE 'session.lock' | Copy-Item -Destination $copy -Recurse
}

# A key given in -Options replaces the default below rather than following it: the game keeps the first.
$given = @($Options | ForEach-Object { ($_ -split ':', 2)[0] })
@(
    'version:5023'
    ('preferredGraphicsBackend:"' + $GraphicsApi + '"')
    'renderDistance:16'
    # Without a preset of its own, the first start resets the render distance and the rest to the "fancy" one.
    'graphicsPreset:"custom"'
    'onboardAccessibility:false'
    'tutorialStep:none'
    'fullscreen:false'
    'pauseOnLostFocus:false'
    'soundCategory_master:0.0'
    $Options
) | Where-Object { $_ -in $Options -or ($_ -split ':', 2)[0] -notin $given } | Set-Content -LiteralPath (Join-Path $run 'options.txt') -Encoding ascii

$libraries = [System.Collections.Generic.List[string]]::new()
foreach ($lib in $fabric.libraries) {
    $group, $artifact, $version = $lib.name.Split(':')
    $libraries.Add((Find-Library $lib.name ('{0}/{1}/{2}/{1}-{2}.jar' -f $group.Replace('.', '/'), $artifact, $version)))
}
foreach ($lib in $game.libraries) {
    $allowed = -not $lib.rules
    foreach ($rule in $lib.rules) {
        if ($rule.os.name -and $rule.os.name -ne 'windows') { continue }
        if ($rule.os.arch -and $rule.os.arch -ne 'x86_64') { continue }
        $allowed = $rule.action -eq 'allow'
    }
    if ($allowed -and $lib.downloads.artifact.path) {
        $libraries.Add((Find-Library $lib.name $lib.downloads.artifact.path))
    }
}
$libraries.Add($gameJar)

$arguments = @(
    '-Xmx4G',
    '--enable-native-access=ALL-UNNAMED',
    '--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED',
    "-Dorg.lwjgl.system.SharedLibraryExtractPath=$run/natives"
    foreach ($jvmArg in $JvmArgs) { $jvmArg }
    '-cp', ($libraries -join ';'),
    $fabric.mainClass,
    '--username', $Username,
    '--version', $GameVersion,
    '--gameDir', $run,
    '--assetsDir', $assets,
    '--assetIndex', $assetIndex,
    '--accessToken', '0',
    '--graphicsBackend', $GraphicsApi,
    '--width', "$Width", '--height', "$Height"
    if ($Join) { '--quickPlaySingleplayer'; (Split-Path -Leaf $worldPath) }
    elseif ($Server) { '--quickPlayMultiplayer'; $Server }
)
$argFile = Join-Path $run 'java.args'
$arguments | ForEach-Object { '"' + $_.Replace('\', '/').Replace('"', '\"') + '"' } |
    Set-Content -LiteralPath $argFile -Encoding utf8NoBOM
Write-Host "Preview directory: $run"
if ($SmokeSeconds -gt 0) {
    $process = Start-Process -FilePath $Java -ArgumentList ('"@' + $argFile + '"') -WorkingDirectory $run `
        -PassThru
    if ($process.WaitForExit($SmokeSeconds * 1000)) {
        '{0} exited 0x{1:X8}' -f $run, $process.ExitCode
    } else {
        Stop-Process -Id $process.Id
        $process.WaitForExit()
        '{0} alive' -f $run
    }
    return
}
Push-Location -LiteralPath $run
try {
    & $Java ('@' + $argFile)
} finally {
    Pop-Location
}
