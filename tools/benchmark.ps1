param(
    [Parameter(Mandatory)][ValidateSet('Amethyst', 'Sodium')][string]$Renderer,
    [Parameter(Mandatory)][string]$World,
    [Parameter(Mandatory)][string]$Java,
    [int]$WarmupSeconds = 30,
    [int]$Seconds = 30,
    [ValidateRange(0, 360)][int]$PanDegreesPerSecond = 0,
    # Flies the copied world's player (as a spectator) along its saved yaw and altitude after the warmup.
    [ValidateRange(0.0, 100.0)][double]$FlyBlocksPerSecond = 0,
    [ValidateSet('vulkan', 'opengl')][string]$GraphicsApi = 'vulkan',
    [ValidateRange(0, 2048)][int]$Horizon = 0,
    [ValidateRange(0, 2)][int]$SurfaceDetail = 1,
    [switch]$HorizonFlight,
    [switch]$Stationary,
    [ValidateRange(320, 7680)][int]$Width = 2560,
    [ValidateRange(240, 4320)][int]$Height = 1440,
    [string]$AmethystJar,
    [string]$SodiumJar,
    [ValidateSet('Native', 'DLSS', 'FSR', 'XeSS')][string]$Upscaler = 'Native',
    [ValidateSet('Off', 'DLSS', 'FSR')][string]$FrameGeneration = 'Off',
    [ValidateSet('Off', 'On', 'Boost')][string]$Reflex = 'Off',
    [string]$ShaderPack,
    [switch]$Profile,
    [ValidateSet('vanilla', 'exact', 'trilinear', 'fast')][string]$TerrainSampling,
    [ValidateSet('NEAREST', 'LINEAR')][string]$SodiumTexelFilter = 'NEAREST',
    [switch]$DisableDirectionalTerrain,
    [switch]$Dlss,
    # Writes the GPU time of each part of a frame (Amethyst only) to the capture's header; costs a little.
    [switch]$GpuTimings,
    # More Java options, such as -Damethyst.debug.passTimings=true.
    [string[]]$JvmArgs = @(),
    # Mods to run with, such as the dev tools.
    [string[]]$ExtraMods = @(),
    [switch]$Screenshot,
    [switch]$Windowed
)

$ErrorActionPreference = 'Stop'
if ($WarmupSeconds -lt 0 -or $Seconds -lt 1) { throw 'Capture duration must be positive and warmup must be nonnegative.' }
if ([double]::IsNaN($FlyBlocksPerSecond)) { throw 'The flight speed must be a number.' }
if ($FlyBlocksPerSecond -gt 0 -and $WarmupSeconds -lt 5) { throw 'A flight needs at least 5 seconds of warmup to enter spectator mode.' }
# Java needs a decimal point whatever the Windows locale is.
$flySpeed = $FlyBlocksPerSecond.ToString('R', [cultureinfo]::InvariantCulture)
$project = Split-Path -Parent $PSScriptRoot
$minecraft = Join-Path $env:APPDATA '.minecraft'
$worldPath = (Resolve-Path -LiteralPath $World).Path
if (-not (Test-Path -LiteralPath (Join-Path $worldPath 'level.dat'))) { throw 'World must be a Minecraft save directory.' }

$game = Get-Content -Raw -LiteralPath (Join-Path $minecraft 'versions/26.3/26.3.json') | ConvertFrom-Json
$fabric = Get-Content -Raw -LiteralPath (Join-Path $minecraft 'versions/fabric-loader-0.20.1-26.3/fabric-loader-0.20.1-26.3.json') | ConvertFrom-Json
$run = Join-Path $project ("build/benchmarks/{0}-{1}" -f $Renderer.ToLowerInvariant(), [guid]::NewGuid().ToString('N'))
$mods = Join-Path $run 'mods'
$worldCopy = Join-Path $run 'saves/Benchmark'
New-Item -ItemType Directory -Path $mods,$worldCopy -Force | Out-Null
Get-ChildItem -LiteralPath $worldPath -Force | Where-Object Name -NE 'session.lock' | Copy-Item -Destination $worldCopy -Recurse
if ($FlyBlocksPerSecond -gt 0) {
    # The harness refuses to move the player in any world without this marker.
    New-Item -ItemType File -Path (Join-Path $worldCopy 'amethyst-benchmark-copy') -Force | Out-Null
}

$artifacts = Join-Path $project 'build/libs'
$capture = Get-ChildItem $artifacts -Filter '*-frame-capture.jar' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $capture) { throw 'Run gradlew build to generate the frame capture mod.' }
Copy-Item -LiteralPath $capture.FullName -Destination $mods
foreach ($extra in $ExtraMods) { Copy-Item -LiteralPath $extra -Destination $mods }
if ($Renderer -eq 'Amethyst') {
    $mod = if ($AmethystJar) {
        Get-Item -LiteralPath $AmethystJar
    } else {
        Get-ChildItem $artifacts -Filter 'amethyst-renderer-*+26.3.jar' |
            Where-Object Name -NotMatch '-(sources|frame-capture|dev-tools)\.jar$' |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1
    }
    if (-not $mod) { throw 'Run gradlew build to generate the Amethyst mod.' }
    Copy-Item -LiteralPath $mod.FullName -Destination $mods
    if ($Dlss) { $Upscaler = 'DLSS' }
    $mode = [array]::IndexOf(@('native', 'dlss', 'fsr', 'xess'), $Upscaler.ToLowerInvariant())
    $generator = [array]::IndexOf(@('off', 'dlss', 'fsr'), $FrameGeneration.ToLowerInvariant())
    $latency = [array]::IndexOf(@('off', 'on', 'boost'), $Reflex.ToLowerInvariant())
    if ($ShaderPack) {
        $pack = Get-Item -LiteralPath $ShaderPack
        New-Item -ItemType Directory -Path "$run/shaderpacks" | Out-Null
        Copy-Item -LiteralPath $pack.FullName -Destination "$run/shaderpacks" -Recurse
    }
    if ($Horizon -gt 0 -or $mode -or $generator -or $latency) {
        $config = Join-Path $run 'config'
        New-Item -ItemType Directory -Path $config | Out-Null
        @{
            horizonDistances = @{ 'save:Benchmark' = $Horizon }
            surfaceDetail = $SurfaceDetail
            generateDistantTerrain = @('save:Benchmark')
            dlssModes = @{ 'save:Benchmark' = $mode }
            frameGeneration = @{ 'save:Benchmark' = $generator }
            reflex = @{ 'save:Benchmark' = $latency }
        } | ConvertTo-Json -Depth 3 | Set-Content -LiteralPath (Join-Path $config 'amethyst-renderer.json') -Encoding utf8NoBOM
    }
} elseif ($SodiumJar) {
    Copy-Item -LiteralPath $SodiumJar -Destination $mods
} else {
    $version = Invoke-RestMethod 'https://api.modrinth.com/v2/version/tFcTKXDx'
    $file = $version.files | Where-Object primary | Select-Object -First 1
    if ($version.version_number -ne 'mc26.3-0.9.3-fabric' -or -not $file.hashes.sha512) {
        throw 'Unexpected Sodium benchmark version.'
    }
    $jar = Join-Path $mods $file.filename
    Invoke-WebRequest -Uri $file.url -OutFile $jar
    if ((Get-FileHash -LiteralPath $jar -Algorithm SHA512).Hash -ne $file.hashes.sha512) {
        throw 'The Sodium download hash does not match its published hash.'
    }
}

# Sodium replaces Minecraft's linear block sampler with a nearest one unless this option says otherwise.
if ($Renderer -eq 'Sodium' -and $SodiumTexelFilter -eq 'LINEAR') {
    $config = Join-Path $run 'config'
    New-Item -ItemType Directory -Path $config -Force | Out-Null
    @{ quality = @{ pixel_filtering_mode = 'LINEAR' } } | ConvertTo-Json |
        Set-Content -LiteralPath (Join-Path $config 'sodium-options.json') -Encoding utf8NoBOM
}

@(
    'version:5023'
    ('preferredGraphicsBackend:"' + $GraphicsApi + '"')
    'renderDistance:16'
    'simulationDistance:12'
    'enableVsync:false'
    'maxFps:260'
    'inactivityFpsLimit:"minimized"'
    'onboardAccessibility:false'
    'tutorialStep:none'
    ('fullscreen:' + (-not $Windowed).ToString().ToLowerInvariant())
    'exclusiveFullscreen:false'
    'pauseOnLostFocus:false'
    'soundCategory_master:0.0'
) | Set-Content -LiteralPath (Join-Path $run 'options.txt') -Encoding ascii

# Fabric libraries take precedence over Minecraft's when the two profiles share a component.
$libraries = [System.Collections.Generic.List[string]]::new()
foreach ($lib in $fabric.libraries) {
    $group, $artifact, $version = $lib.name.Split(':')
    $relative = '{0}/{1}/{2}/{1}-{2}.jar' -f $group.Replace('.', '/'),$artifact,$version
    $libraries.Add((Join-Path (Join-Path $minecraft 'libraries') $relative))
}
foreach ($lib in $game.libraries) {
    $allowed = -not $lib.rules
    foreach ($rule in $lib.rules) {
        if ($rule.os.name -and $rule.os.name -ne 'windows') { continue }
        if ($rule.os.arch -and $rule.os.arch -ne 'x86_64') { continue }
        $allowed = $rule.action -eq 'allow'
    }
    if ($allowed -and $lib.downloads.artifact.path) {
        $libraries.Add((Join-Path (Join-Path $minecraft 'libraries') $lib.downloads.artifact.path))
    }
}
$libraries.Add((Join-Path $minecraft 'versions/26.3/26.3.jar'))
foreach ($lib in $libraries) {
    if (-not (Test-Path -LiteralPath $lib)) { throw "Missing game library: $lib" }
}

$csv = Join-Path $run 'frames.csv'
$recording = if ($Profile) { '-XX:StartFlightRecording=settings=profile,filename=profile.jfr,dumponexit=true' }
$arguments = @(
    if ($recording) { $recording }
    $JvmArgs
    '-Xmx4G',
    '--enable-native-access=ALL-UNNAMED',
    '--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED',
    "-Dorg.lwjgl.system.SharedLibraryExtractPath=$run/natives",
    "-Damethyst.capture.path=$csv",
    "-Damethyst.capture.warmupSeconds=$WarmupSeconds",
    "-Damethyst.capture.seconds=$Seconds",
    "-Damethyst.capture.panDegreesPerSecond=$PanDegreesPerSecond"
    if ($Renderer -eq 'Amethyst' -and $GpuTimings) { '-Damethyst.gpuTimings=true' }
    if ($Renderer -eq 'Amethyst' -and $ShaderPack) { "-Damethyst.shaderPack=$($pack.Name)" }
    if ($HorizonFlight) {
        '-Damethyst.debug.commands=gamemode spectator @p;tp @p ~ 184 ~'
        '-Damethyst.debug.view=0,9'
        if (-not $Stationary) { '-Damethyst.debug.walk=14' }
        '-Damethyst.debug.shots=24,56'
    }
    if ($FlyBlocksPerSecond -gt 0) { "-Damethyst.capture.flyBlocksPerSecond=$flySpeed" }
    ('-Damethyst.disableDirectionalTerrain=' + $DisableDirectionalTerrain.IsPresent.ToString().ToLowerInvariant())
    if ($TerrainSampling) { "-Damethyst.terrainSampling=$TerrainSampling" }
    '-Damethyst.capture.world=Benchmark',
    '-Damethyst.capture.exit=true',
    ('-Damethyst.capture.screenshot=' + $Screenshot.IsPresent.ToString().ToLowerInvariant()),
    '-cp', ($libraries -join ';'),
    $fabric.mainClass,
    '--username', 'AmethystBench',
    '--version', '26.3',
    '--gameDir', $run,
    '--assetsDir', (Join-Path $minecraft 'assets'),
    '--assetIndex', $game.assetIndex.id,
    '--accessToken', '0',
    '--graphicsBackend', $GraphicsApi,
    '--width', "$Width", '--height', "$Height"
)
# A JVM argument file keeps the expanded library path within Windows' command-line limit.
$argFile = Join-Path $run 'java.args'
$arguments | ForEach-Object { '"' + $_.Replace('\', '/').Replace('"', '\"') + '"' } |
    Set-Content -LiteralPath $argFile -Encoding utf8NoBOM
Write-Host "Benchmark directory: $run"
Push-Location -LiteralPath $run
try {
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        & $Java ('@' + $argFile)
        $launchExit = $LASTEXITCODE
        $log = Join-Path $run 'logs/latest.log'
        $enteredWorld = (Test-Path -LiteralPath $log) -and
            (Select-String -LiteralPath $log -SimpleMatch 'AmethystBench joined the game' -Quiet)
        if ($launchExit -notin @(-1073741819, -1073740791) -or $attempt -eq 3 -or $enteredWorld) {
            break
        }
        Write-Host "The client exited during native startup ($launchExit). Retrying startup ($attempt of 2 retries)."
    }
} finally {
    Pop-Location
}
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $csv)) { throw "No capture was produced (Java exit $LASTEXITCODE). Review $run/logs/latest.log." }
$captureLines = @(Get-Content -LiteralPath $csv)
if ($captureLines[0] -ne "# backend=$GraphicsApi") { throw "The capture used a different graphics API. Review $csv." }
if ($FlyBlocksPerSecond -gt 0 -and $captureLines -cnotcontains '# route_valid=true') {
    $routeError = @($captureLines -like '# route_error=*')[0]
    if (-not $routeError) { $routeError = 'the frame capture mod does not support flight; rebuild it' }
    throw "The flight was invalid: $($routeError -replace '^# route_error=', ''). Review $csv."
}
if ($Renderer -eq 'Amethyst' -and $ShaderPack) {
    if ($captureLines -notcontains "# shader_pack=$($pack.Name)" -or -not ($captureLines -like '# shader_status=Running,*')) {
        throw "The requested shader pack did not run. Review $run/logs/latest.log."
    }
    if ($Horizon -gt 0 -and (Select-String -LiteralPath $log -Pattern 'cannot draw distant (terrain|water)' -Quiet)) {
        throw "The shader pack could not draw distant terrain or water. Review $log."
    }
}
if ($Renderer -eq 'Amethyst' -and $latency -gt 0) {
    $expected = if ($latency -eq 2) { 'On + Boost' } else { 'On' }
    if ($captureLines -notcontains "# latency=Reflex: $expected") { throw "Reflex was not active as requested. Review $csv." }
}
if ($Renderer -eq 'Amethyst' -and $mode -gt 0 -and $captureLines -notcontains "# upscaler=$Upscaler") {
    throw "The requested upscaler did not run. Review $run/logs/latest.log."
}
if ($Renderer -eq 'Amethyst' -and $generator -gt 0 -and $captureLines -notcontains "# frame_generator=$FrameGeneration") {
    throw "The requested frame generator did not run. Review $run/logs/latest.log."
}
$frames = @($captureLines | Where-Object { -not $_.StartsWith('#') } | ConvertFrom-Csv)
if ($frames.Count -eq 0) { throw 'Capture contains no frames.' }
$times = @($frames | ForEach-Object { [long]$_.nanoseconds } | Sort-Object)
$slowCount = [Math]::Max(1, [Math]::Ceiling($times.Count / 100.0))
$slowAverage = ($times | Select-Object -Last $slowCount | Measure-Object -Average).Average
$slowFrames = @($frames | Sort-Object { [long]$_.nanoseconds } | Select-Object -Last $slowCount)
$events = foreach ($event in 'gc', 'tick', 'rebuilds') {
    if ($event -eq 'rebuilds' -and $captureLines -notcontains '# rebuilds_recorded=true') { continue }
    if (-not $frames[0].PSObject.Properties[$event]) { continue }
    $inSlow = 100.0 * @($slowFrames | Where-Object { [int]$_.$event -gt 0 }).Count / $slowFrames.Count
    $inAll = 100.0 * @($frames | Where-Object { [int]$_.$event -gt 0 }).Count / $frames.Count
    '{0}: {1:N1}% of slow frames, {2:N1}% of all' -f $event, $inSlow, $inAll
}
[pscustomobject]@{
    Renderer = $Renderer
    Frames = $times.Count
    AverageFPS = [Math]::Round(1e9 / ($times | Measure-Object -Average).Average, 2)
    '1% low FPS' = [Math]::Round(1e9 / $slowAverage, 2)
    'Slow frame events' = $events -join '; '
    Capture = $csv
}
