<#
.SYNOPSIS
Compares Amethyst with Sodium over repeated exploration, busy base and crowded multiplayer scenes.

.DESCRIPTION
Every scene uses the same warmup and duration, 2560x1440, Vulkan, uncapped FPS, and no DLSS or distant terrain.
Each run starts from a fresh copy of the scene's save. Renderer order alternates between repeats, so slow drift
such as heat does not always favour the same renderer.

The combined average FPS is total recorded frames divided by total recorded time over every scene and repeat.
Because the scenes have equal durations, this is the mean of their average FPS, so a scene with higher FPS has
more influence on the result. Amethyst passes at 1.20 times Sodium's combined average FPS or more.

The result is INCOMPLETE, never PASS, unless all three scenes have every requested valid repeat for both
renderers. Failed and interrupted runs stay in the results file. Results are saved before and after every run.
-Resume runs the remaining repeats, and refuses if the settings, JARs, scripts or worlds have changed.

A verdict is marked UNRELIABLE if any scene's FPS varies too much between repeats, or if an approximate 95%
interval for the combined ratio includes 1.20. The interval assumes independent, roughly normal repeats. With
few repeats it is only a rough guide. Even a reliable result only applies to this PC, these JARs and these scenes.

SCENES
-Config is a JSON file. Relative world paths start from its folder. Scene names must be exploration, base and
multiplayer. Duration cannot be set per scene.

  {
    "scenes": [
      { "name": "exploration", "world": "worlds/explore", "flyBlocksPerSecond": 10 },
      { "name": "base", "world": "worlds/base", "panDegreesPerSecond": 30 },
      { "name": "multiplayer", "world": "worlds/crowd", "panDegreesPerSecond": 30,
        "reproducibleSetup": "How the crowd is recreated identically in every run" }
    ]
  }

Exploration flies in a straight line along the saved yaw, at the saved altitude, in spectator mode. Save the
player facing a direction with unexplored chunks, high enough to clear the terrain along the whole route. The
saved player must be hovering still in creative or spectator mode, or they can fall before the route starts.
Spectators pass through blocks, so a lower route is not rejected but does not measure normal exploration.
Spectators also do not cause natural mob spawning.

A crowded multiplayer scene needs a reproducible crowd, which this script cannot create. benchmark.ps1 only
opens a copied singleplayer world and cannot join a server. You must supply a save that recreates the same crowd
every time, for example with a data pack that places and moves the same player-like entities, and describe it in
reproducibleSetup. Without both, the scene is missing and the suite is INCOMPLETE. The script cannot check that
the crowd is realistic or identical. Even a good copy does not measure real network traffic, joining players or
their skins, so describe the result as a local crowd scene. Never use a live server as an unrepeatable substitute.

.PARAMETER Config
The JSON scene file described above.
.PARAMETER Java
The Java executable passed to benchmark.ps1.
.PARAMETER AmethystJar
The Amethyst JAR. Defaults to the newest build in build/libs.
.PARAMETER SodiumJar
A local Sodium JAR. It is required so that every run uses the same file and nothing is downloaded.
.PARAMETER Repeats
The valid runs required for each renderer in every scene. An even number balances the order.
.PARAMETER IncludeNearest
Also runs Sodium with its default NEAREST filter. This is reported separately. The verdict always uses LINEAR,
which matches Minecraft's sampler.
.PARAMETER MaxVariationPercent
The highest reliable standard deviation, as a percentage of mean FPS, for each scene and renderer.
.PARAMETER ResultsFile
The results file to create, resume or summarise. New suites default to build/benchmarks/suite-<time>/results.json.
.PARAMETER Resume
Continues ResultsFile. Repeats with a valid result are skipped; failed and interrupted ones are tried again. A
scene that was missing before can be added.
.PARAMETER PlanOnly
Prints the run plan. It starts nothing and writes nothing.
.PARAMETER Summarize
Summarises ResultsFile. It starts nothing and writes nothing.

.EXAMPLE
./tools/suite.ps1 -Config scenes.json -PlanOnly
.EXAMPLE
./tools/suite.ps1 -Config scenes.json -Java C:\jdk\bin\java.exe -SodiumJar sodium.jar
.EXAMPLE
./tools/suite.ps1 -Config scenes.json -Java C:\jdk\bin\java.exe -SodiumJar sodium.jar -Resume -ResultsFile results.json
.EXAMPLE
./tools/suite.ps1 -Summarize -ResultsFile results.json
#>
[CmdletBinding(DefaultParameterSetName = 'Run')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Run')]
    [Parameter(Mandatory, ParameterSetName = 'Plan')][string]$Config,
    [Parameter(Mandatory, ParameterSetName = 'Run')][string]$Java,
    [Parameter(Mandatory, ParameterSetName = 'Run')][string]$SodiumJar,
    [Parameter(ParameterSetName = 'Run')][string]$AmethystJar,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(ParameterSetName = 'Plan')][ValidateRange(2, 50)][int]$Repeats = 4,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(ParameterSetName = 'Plan')][ValidateRange(5, 3600)][int]$WarmupSeconds = 30,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(ParameterSetName = 'Plan')][ValidateRange(5, 3600)][int]$Seconds = 60,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(ParameterSetName = 'Plan')][switch]$IncludeNearest,
    [Parameter(ParameterSetName = 'Run')][switch]$Resume,
    [Parameter(Mandatory, ParameterSetName = 'Plan')][switch]$PlanOnly,
    [Parameter(Mandatory, ParameterSetName = 'Summary')][switch]$Summarize,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(Mandatory, ParameterSetName = 'Summary')][string]$ResultsFile,
    [Parameter(ParameterSetName = 'Run')]
    [Parameter(ParameterSetName = 'Summary')][ValidateRange(0.1, 100.0)][double]$MaxVariationPercent = 5,
    # Tests replace benchmark.ps1 with a mock here.
    [Parameter(ParameterSetName = 'Run', DontShow)][string]$RunnerScript
)

$ErrorActionPreference = 'Stop'
$invariant = [cultureinfo]::InvariantCulture
$project = Split-Path -Parent $PSScriptRoot
$sceneNames = 'exploration', 'base', 'multiplayer'
$resolution = '2560x1440'
$renderDistance = '16'

function Format-Number([double]$Value, [string]$Format = '0.0') { $Value.ToString($Format, $invariant) }

function Get-TextHash([string]$Text) {
    $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes))
}

function Get-FileHashText([string]$Path) { (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash }

# Sizes and times are enough to notice a save that was played between runs, without rereading every region file.
function Get-WorldHash([string]$Path) {
    $files = Get-ChildItem -LiteralPath $Path -Recurse -File -Force | Where-Object Name -NE 'session.lock' | ForEach-Object {
        '{0}|{1}|{2}' -f [IO.Path]::GetRelativePath($Path, $_.FullName), $_.Length, $_.LastWriteTimeUtc.Ticks
    }
    $sorted = [string[]]@($files)
    [Array]::Sort($sorted, [StringComparer]::Ordinal)
    Get-TextHash ($sorted -join "`n")
}

function Read-Scenes([string]$Path) {
    $file = (Resolve-Path -LiteralPath $Path).Path
    $json = Get-Content -Raw -LiteralPath $file | ConvertFrom-Json
    $configured = @{}
    foreach ($entry in @($json.scenes)) {
        if ($null -eq $entry) { continue }
        $name = [string]$entry.name
        if ($name -cnotin $sceneNames) { throw "Unknown scene '$name'. Use: $($sceneNames -join ', ')." }
        if ($configured.ContainsKey($name)) { throw "Scene '$name' is listed twice." }
        foreach ($property in $entry.PSObject.Properties.Name) {
            if ($property -in 'seconds', 'warmupSeconds', 'duration') {
                throw "Scene '$name' sets '$property'. Every scene must have the same duration; use the script's parameters."
            }
            if ($property -notin 'name', 'world', 'panDegreesPerSecond', 'flyBlocksPerSecond', 'reproducibleSetup') {
                throw "Scene '$name' has an unknown setting '$property'."
            }
        }
        foreach ($property in 'panDegreesPerSecond', 'flyBlocksPerSecond') {
            $value = $entry.$property
            if ($null -ne $value -and $value -isnot [long] -and $value -isnot [int] -and $value -isnot [double]) {
                throw "Scene '$name': $property must be a JSON number with a decimal point, not '$value'."
            }
        }
        $configured[$name] = $entry
    }
    foreach ($name in $sceneNames) {
        $entry = $configured[$name]
        $pan = if ($entry.panDegreesPerSecond) { [double]$entry.panDegreesPerSecond } else { 0.0 }
        $fly = if ($entry.flyBlocksPerSecond) { [double]$entry.flyBlocksPerSecond } else { 0.0 }
        if ($pan -lt 0 -or $pan -gt 360 -or $pan -ne [Math]::Floor($pan)) {
            throw "Scene '$name': panDegreesPerSecond must be a whole number from 0 to 360."
        }
        if (-not ($fly -ge 0 -and $fly -le 100)) { throw "Scene '$name': flyBlocksPerSecond must be from 0 to 100." }
        if ($entry -and $name -eq 'exploration' -and $fly -eq 0) { throw 'The exploration scene needs flyBlocksPerSecond.' }
        $world = [string]$entry.world
        if ($world) { $world = [IO.Path]::GetFullPath($world, (Split-Path -Parent $file)) }
        $missing = if (-not $entry) {
            'it is not in the scene file'
        } elseif (-not $world) {
            'it has no world'
        } elseif (-not (Test-Path -LiteralPath (Join-Path $world 'level.dat') -PathType Leaf)) {
            "there is no save at $world"
        } elseif ($name -eq 'multiplayer' -and [string]::IsNullOrWhiteSpace($entry.reproducibleSetup)) {
            'reproducibleSetup does not describe a repeatable crowd'
        }
        [pscustomobject][ordered]@{
            name = $name
            world = $world
            worldHash = if ($missing) { $null } else { Get-WorldHash $world }
            panDegreesPerSecond = [int]$pan
            flyBlocksPerSecond = $fly
            reproducibleSetup = [string]$entry.reproducibleSetup
            missing = if ($missing) { $missing } else { $null }
        }
    }
}

function Get-Slots($Scenes, [int]$Count, [bool]$Nearest) {
    $variants = @('Amethyst', 'Sodium-LINEAR')
    if ($Nearest) { $variants += 'Sodium-NEAREST' }
    for ($repeat = 1; $repeat -le $Count; $repeat++) {
        $sceneIndex = 0
        foreach ($scene in $Scenes) {
            $order = @($variants)
            # Each scene swaps its order on every repeat, and neighbouring scenes start with different renderers.
            if (($repeat + $sceneIndex++) % 2 -eq 0) { [Array]::Reverse($order) }
            if ($scene.missing) { continue }
            foreach ($variant in $order) {
                [pscustomobject]@{ scene = $scene.name; variant = $variant; repeat = $repeat }
            }
        }
    }
}

# Reads the capture itself, so culture-formatted console output never affects the results.
function Read-Capture([string]$Path) {
    $headers = @{}
    $times = [Collections.Generic.List[long]]::new()
    $column = -1
    foreach ($line in [IO.File]::ReadLines($Path)) {
        if ($line.StartsWith('#')) {
            $key, $value = $line.Substring(1).Trim() -split '=', 2
            $headers[$key] = $value
        } elseif ($column -lt 0) {
            $column = [Array]::IndexOf($line.Split(','), 'nanoseconds')
            if ($column -lt 0) { throw 'the capture has no nanoseconds column' }
        } elseif ($line) {
            $time = [long]::Parse($line.Split(',')[$column], [Globalization.NumberStyles]::None, $invariant)
            if ($time -le 0) { throw 'the capture contains an empty frame' }
            $times.Add($time)
        }
    }
    if ($times.Count -eq 0) { throw 'the capture contains no frames' }
    $last = $times[$times.Count - 1]
    $total = [long]0
    foreach ($time in $times) { $total += $time }
    $times.Sort()
    $slowCount = [int][Math]::Ceiling($times.Count / 100.0)
    $slowTotal = [long]0
    for ($i = $times.Count - $slowCount; $i -lt $times.Count; $i++) { $slowTotal += $times[$i] }
    [pscustomobject]@{
        headers = $headers
        frames = $times.Count
        nanoseconds = $total
        lastFrame = $last
        averageFps = 1e9 * $times.Count / $total
        low1Fps = 1e9 * $slowCount / $slowTotal
        slowestFrameMs = $times[$times.Count - 1] / 1e6
    }
}

function Test-Header($Headers, [string]$Name, [string]$Expected) {
    if ($Headers[$Name] -cne $Expected) { throw "$Name was '$($Headers[$Name])' instead of '$Expected'" }
}

function Assert-Capture($Capture, $Scene, [int]$Duration) {
    $headers = $Capture.headers
    Test-Header $headers 'backend' 'vulkan'
    Test-Header $headers 'resolution' $resolution
    Test-Header $headers 'render_distance' $renderDistance
    Test-Header $headers 'pan_degrees_per_second' "$($Scene.panDegreesPerSecond)"
    if (-not $headers['camera']) { throw 'the capture does not record its camera' }
    if ($headers['upscaler_active'] -eq 'true') { throw 'an upscaler was active' }
    if ($Scene.flyBlocksPerSecond -gt 0) {
        Test-Header $headers 'route_valid' 'true'
        if (-not $headers['route_start']) { throw 'the capture does not record where the route started' }
        $speed = 0.0
        if (-not [double]::TryParse($headers['fly_blocks_per_second'], [Globalization.NumberStyles]::Float, $invariant, [ref]$speed) -or
                [Math]::Abs($speed - $Scene.flyBlocksPerSecond) -gt 1e-6) {
            throw "fly_blocks_per_second was '$($headers['fly_blocks_per_second'])'"
        }
    } elseif ($headers.ContainsKey('fly_blocks_per_second')) {
        throw 'the player flew in a scene without a route'
    }
    # The frame that crosses the end is recorded whole, so a long last frame must not reject the run.
    $requested = $Duration * 1e9
    if ($Capture.nanoseconds -lt $requested - 1e9 -or $Capture.nanoseconds - $Capture.lastFrame -gt $requested) {
        throw "the capture lasted $(Format-Number ($Capture.nanoseconds / 1e9) '0.00') seconds instead of $Duration"
    }
}

function Save-State($State, [string]$Path) {
    # Replacing a finished temporary file keeps the previous results if the suite is stopped during a save.
    $temporary = "$Path.tmp"
    ConvertTo-Json -InputObject $State -Depth 6 | Set-Content -LiteralPath $temporary -Encoding utf8NoBOM
    [IO.File]::Move($temporary, $Path, $true)
}

function Read-State([string]$Path) {
    $state = Get-Content -Raw -LiteralPath $Path | ConvertFrom-Json
    if ($state.format -ne 1 -or -not $state.settings -or @($state.scenes).Count -ne $sceneNames.Count) {
        throw "$Path is not a results file from this suite."
    }
    $state.runs = [Collections.Generic.List[object]]@($state.runs)
    $state
}

function Get-Deviation([double[]]$Values) {
    $mean = ($Values | Measure-Object -Average).Average
    $squares = 0.0
    foreach ($value in $Values) { $squares += ($value - $mean) * ($value - $mean) }
    [Math]::Sqrt($squares / ($Values.Count - 1))
}

function Test-Near([string]$First, [string]$Second, [double]$Limit) {
    $a = $First.Split(',')
    $b = $Second.Split(',')
    if ($a.Count -ne $b.Count) { return $false }
    for ($i = 0; $i -lt $a.Count; $i++) {
        $difference = [double]::Parse($a[$i], $invariant) - [double]::Parse($b[$i], $invariant)
        if (-not ([Math]::Abs($difference) -le $Limit)) { return $false }
    }
    $true
}

function Get-Total($Runs) {
    $frames = [bigint]0
    $time = [bigint]0
    foreach ($run in $Runs) {
        $frames += [bigint]$run.frames
        $time += [bigint]$run.nanoseconds
    }
    [pscustomobject]@{ frames = $frames; time = $time; fps = 1e9 * [double]$frames / [double]$time }
}

function Compare-Variant($Valid, [string]$Variant, [int]$Count) {
    $ours = Get-Total @($Valid | Where-Object variant -EQ 'Amethyst')
    $theirs = Get-Total @($Valid | Where-Object variant -EQ $Variant)
    $ratios = [double[]]@(foreach ($repeat in 1..$Count) {
        $a = Get-Total @($Valid | Where-Object { $_.variant -eq 'Amethyst' -and $_.repeat -eq $repeat })
        $b = Get-Total @($Valid | Where-Object { $_.variant -eq $Variant -and $_.repeat -eq $repeat })
        $a.fps / $b.fps
    })
    # Two-sided 95% t values. Using the last one for more repeats only makes the interval wider.
    $t = 12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228
    $margin = $t[[Math]::Min($Count - 1, $t.Count) - 1] * (Get-Deviation $ratios) / [Math]::Sqrt($Count)
    $mean = ($ratios | Measure-Object -Average).Average
    [pscustomobject]@{
        ours = $ours.fps
        theirs = $theirs.fps
        ratio = $ours.fps / $theirs.fps
        # Whole numbers keep rounding from deciding a result at exactly 1.20.
        passes = $ours.frames * $theirs.time * 100 -ge $theirs.frames * $ours.time * 120
        low = $mean - $margin
        high = $mean + $margin
    }
}

function Write-Comparison($Comparison, [string]$Variant) {
    Write-Host ("Combined (total frames / total time): Amethyst {0} FPS, {1} {2} FPS" -f
        (Format-Number $Comparison.ours '0.00'), $Variant, (Format-Number $Comparison.theirs '0.00'))
    # Rounding down keeps a result just below the target from looking like 1.2000.
    $shown = [Math]::Floor($Comparison.ratio * 10000) / 10000
    Write-Host ("Amethyst / {0}: {1}x. Approximate 95% interval across repeats: {2}x to {3}x" -f $Variant,
        (Format-Number $shown '0.0000'), (Format-Number $Comparison.low '0.000'), (Format-Number $Comparison.high '0.000'))
}

function Write-Summary($State) {
    $settings = $State.settings
    $count = [int]$settings.repeats
    $reasons = [Collections.Generic.List[string]]::new()
    $warnings = [Collections.Generic.List[string]]::new()
    $slots = @(Get-Slots $State.scenes $count ([bool]$settings.includeNearest))
    $chosen = @{}
    foreach ($run in $State.runs) {
        $key = "$($run.scene)|$($run.variant)|$($run.repeat)"
        if ($run.status -eq 'valid' -and -not $chosen.ContainsKey($key)) { $chosen[$key] = $run }
    }
    $valid = @(foreach ($slot in $slots) {
        $run = $chosen["$($slot.scene)|$($slot.variant)|$($slot.repeat)"]
        if ($run) { $run }
    })

    Write-Host ''
    Write-Host ("{0} repeats, {1}s warmup and {2}s recorded per run, {3}, Vulkan" -f
        $count, $settings.warmupSeconds, $settings.seconds, $resolution)
    if ($settings.customRunner) {
        $warnings.Add('a replacement for benchmark.ps1 produced these results, so they may not be real measurements')
    }
    $variants = @('Amethyst', 'Sodium-LINEAR')
    if ($settings.includeNearest) { $variants += 'Sodium-NEAREST' }
    foreach ($scene in $State.scenes) {
        Write-Host ''
        if ($scene.missing) {
            Write-Host "$($scene.name): MISSING ($($scene.missing))"
            $reasons.Add("$($scene.name) is missing: $($scene.missing)")
            continue
        }
        $route = if ($scene.flyBlocksPerSecond -gt 0) { ", flight $(Format-Number $scene.flyBlocksPerSecond '0.###') blocks/s" }
        Write-Host "$($scene.name): pan $($scene.panDegreesPerSecond) degrees/s$route"
        $sceneRuns = @($valid | Where-Object scene -EQ $scene.name)
        $means = @{}
        $lows = @{}
        foreach ($variant in $variants) {
            $runs = @($sceneRuns | Where-Object variant -EQ $variant)
            if ($runs.Count -lt $count) {
                $message = "$($scene.name) / $variant has $($runs.Count) of $count valid repeats"
                if ($variant -eq 'Sodium-NEAREST') { $warnings.Add($message) } else { $reasons.Add($message) }
            }
            if ($runs.Count -eq 0) {
                Write-Host "  ${variant}: no valid runs"
                continue
            }
            $fps = $runs | Measure-Object averageFps -Average -Minimum -Maximum
            $low = ($runs | Measure-Object low1Fps -Average).Average
            $slowest = ($runs | Measure-Object slowestFrameMs -Maximum).Maximum
            $means[$variant] = $fps.Average
            $lows[$variant] = $low
            $deviation = 'n/a'
            if ($runs.Count -gt 1) {
                $sd = Get-Deviation ([double[]]@($runs.averageFps))
                $percent = 100 * $sd / $fps.Average
                $deviation = "$(Format-Number $sd) ($(Format-Number $percent)%)"
                if ($percent -gt $MaxVariationPercent) {
                    $warnings.Add("$($scene.name) / $variant varied by $(Format-Number $percent)% between repeats (limit $(Format-Number $MaxVariationPercent)%)")
                }
            }
            Write-Host ("  {0}: mean {1} FPS, range {2}-{3}, SD {4}, 1% low {5} FPS, slowest frame {6} ms (n={7})" -f $variant,
                (Format-Number $fps.Average), (Format-Number $fps.Minimum), (Format-Number $fps.Maximum), $deviation,
                (Format-Number $low), (Format-Number $slowest '0.00'), $runs.Count)
        }
        foreach ($variant in $variants | Select-Object -Skip 1) {
            if (-not $means.ContainsKey('Amethyst') -or -not $means.ContainsKey($variant)) { continue }
            $average = $means['Amethyst'] / $means[$variant]
            $slow = $lows['Amethyst'] / $lows[$variant]
            $note = if ($average -lt 1 -or $slow -lt 1) { '  <- SLOWER THAN SODIUM' }
            Write-Host ("  Amethyst / {0}: {1}x average, {2}x 1% low{3}" -f $variant,
                (Format-Number $average '0.000'), (Format-Number $slow '0.000'), $note)
        }
        # A different saved view or starting point means the runs did not measure the same scene.
        foreach ($property in 'camera', 'routeStart') {
            $limit = if ($property -eq 'camera') { 0.01 } else { 0.5 }
            $values = @($sceneRuns | ForEach-Object { $_.$property } | Where-Object { $_ } | Select-Object -Unique)
            foreach ($value in $values | Select-Object -Skip 1) {
                if (-not (Test-Near $values[0] $value $limit)) {
                    $reasons.Add("$($scene.name) runs used different $property values: $($values[0]) and $value")
                }
            }
        }
    }

    $bad = @($State.runs | Where-Object status -NE 'valid')
    if ($bad.Count -gt 0) {
        Write-Host ''
        Write-Host "Failed or interrupted runs: $($bad.Count). They are excluded, so check that they do not hide a problem."
        foreach ($run in $bad) {
            $status = if ($run.status -eq 'started') { 'interrupted' } else { $run.status }
            Write-Host "  $($run.scene) / $($run.variant) / repeat $($run.repeat): $status. $($run.error)"
        }
        $warnings.Add("$($bad.Count) run(s) failed or were interrupted; leaving them out can bias the result")
    }

    Write-Host ''
    $comparison = $null
    if ($reasons.Count -eq 0) {
        $comparison = Compare-Variant $valid 'Sodium-LINEAR' $count
        Write-Comparison $comparison 'Sodium-LINEAR'
        if ($comparison.low -le 1.2 -and $comparison.high -ge 1.2) {
            $warnings.Add('the 95% interval includes 1.20, so another suite could reach the opposite verdict')
        }
    } else {
        Write-Host 'There is no combined result because the suite is incomplete.'
    }
    $nearest = $null
    if ($settings.includeNearest) {
        if ($reasons.Count -eq 0 -and @($valid | Where-Object variant -EQ 'Sodium-NEAREST').Count -eq $count * $sceneNames.Count) {
            Write-Host 'Separate result for Sodium''s default filter (does not affect the verdict):'
            $nearest = Compare-Variant $valid 'Sodium-NEAREST' $count
            Write-Comparison $nearest 'Sodium-NEAREST'
        } else {
            Write-Host 'The separate NEAREST comparison is incomplete.'
        }
    }
    $verdict = if ($reasons.Count -gt 0) { 'INCOMPLETE' } elseif ($comparison.passes) { 'PASS' } else { 'FAIL' }
    $reliable = $verdict -ne 'INCOMPLETE' -and $warnings.Count -eq 0
    Write-Host ''
    Write-Host ("VERDICT: {0} (target: at least 1.20x Sodium-LINEAR){1}" -f $verdict,
        $(if ($verdict -ne 'INCOMPLETE' -and -not $reliable) { ' - UNRELIABLE, see the warnings' }))
    foreach ($reason in $reasons) { Write-Host "  Incomplete: $reason" }
    foreach ($warning in $warnings) { Write-Host "  Warning: $warning" }
    if ($verdict -ne 'INCOMPLETE') {
        Write-Host '  This covers only this PC, these JARs and these scenes. The multiplayer scene is a local crowd, not a live server.'
    }
    [pscustomobject]@{
        Verdict = $verdict
        Reliable = $reliable
        Ratio = $comparison.ratio
        NearestRatio = $nearest.ratio
        Reasons = $reasons.ToArray()
        Warnings = $warnings.ToArray()
    }
}

if ($Summarize) {
    return Write-Summary (Read-State (Resolve-Path -LiteralPath $ResultsFile).Path)
}

$scenes = @(Read-Scenes $Config)
if ($PlanOnly) {
    $slots = @(Get-Slots $scenes $Repeats $IncludeNearest.IsPresent)
    foreach ($scene in $scenes | Where-Object missing) {
        Write-Host "MISSING: $($scene.name) ($($scene.missing)). The suite would be INCOMPLETE."
    }
    $minutes = $slots.Count * ($WarmupSeconds + $Seconds) / 60
    Write-Host "$($slots.Count) runs, at least $(Format-Number $minutes) minutes plus startup. Nothing was started."
    $number = 0
    return $slots | ForEach-Object {
        $slot = $_
        $scene = $scenes | Where-Object name -EQ $slot.scene
        $number++
        [pscustomobject]@{
            Run = $number
            Repeat = $slot.repeat
            Scene = $slot.scene
            Variant = $slot.variant
            WarmupSeconds = $WarmupSeconds
            Seconds = $Seconds
            PanDegreesPerSecond = $scene.panDegreesPerSecond
            FlyBlocksPerSecond = $scene.flyBlocksPerSecond
            World = $scene.world
        }
    }
}

$runner = if ($RunnerScript) { (Resolve-Path -LiteralPath $RunnerScript).Path } else { Join-Path $PSScriptRoot 'benchmark.ps1' }
$libs = Join-Path $project 'build/libs'
if (-not $AmethystJar) {
    $newest = Get-ChildItem $libs -Filter 'amethyst-renderer-*+26.3.jar' |
        Where-Object Name -NotMatch '-(sources|frame-capture|dev-tools)\.jar$' |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $newest) { throw 'Run gradlew build or supply -AmethystJar.' }
    $AmethystJar = $newest.FullName
}
$AmethystJar = (Resolve-Path -LiteralPath $AmethystJar).Path
$SodiumJar = (Resolve-Path -LiteralPath $SodiumJar).Path
$Java = (Get-Command -Name $Java -CommandType Application | Select-Object -First 1).Source

function Get-Settings {
    $harness = 'not used by the replacement runner'
    if (-not $RunnerScript) {
        # This must select the same harness as benchmark.ps1.
        $jar = Get-ChildItem $libs -Filter '*-frame-capture.jar' | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $jar) { throw 'Run gradlew build to generate the frame capture mod.' }
        $harness = Get-FileHashText $jar.FullName
    }
    [pscustomobject][ordered]@{
        repeats = $Repeats
        warmupSeconds = $WarmupSeconds
        seconds = $Seconds
        includeNearest = $IncludeNearest.IsPresent
        resolution = $resolution
        java = $Java
        amethystHash = Get-FileHashText $AmethystJar
        sodiumHash = Get-FileHashText $SodiumJar
        harnessHash = $harness
        runnerHash = Get-FileHashText $runner
        customRunner = [bool]$RunnerScript
    }
}

function Assert-Same($Expected, $Actual, [string]$Description) {
    foreach ($property in $Actual.PSObject.Properties.Name) {
        # Interpolation uses the invariant culture and gives every kind of null the same text.
        if ("$($Expected.$property)" -cne "$($Actual.$property)") {
            throw "$Description changed: $property was '$($Expected.$property)' and is now '$($Actual.$property)'. Start a new suite; the saved results were kept."
        }
    }
}

$settings = Get-Settings
if ($Resume) {
    if (-not $ResultsFile) { throw 'Supply the -ResultsFile to resume.' }
    $results = (Resolve-Path -LiteralPath $ResultsFile).Path
    $state = Read-State $results
    Assert-Same $state.settings $settings 'A suite setting'
    for ($i = 0; $i -lt $scenes.Count; $i++) {
        if (-not $state.scenes[$i].missing) { Assert-Same $state.scenes[$i] $scenes[$i] "The $($scenes[$i].name) scene" }
    }
    $state.scenes = $scenes
    foreach ($run in $state.runs | Where-Object status -EQ 'started') {
        $run.status = 'interrupted'
        $run.error = 'The suite stopped during this run.'
    }
} else {
    if (-not $ResultsFile) {
        $stamp = (Get-Date).ToString('yyyyMMdd-HHmmss', $invariant)
        $ResultsFile = Join-Path $project "build/benchmarks/suite-$stamp/results.json"
    }
    $results = $PSCmdlet.GetUnresolvedProviderPathFromPSPath($ResultsFile)
    if (Test-Path -LiteralPath $results) { throw "$results already exists. Use -Resume or another file." }
    New-Item -ItemType Directory -Path (Split-Path -Parent $results) -Force | Out-Null
    $state = [pscustomobject][ordered]@{
        format = 1
        settings = $settings
        scenes = $scenes
        runs = [Collections.Generic.List[object]]::new()
    }
}
Save-State $state $results
Write-Host "Results: $results"

$slots = @(Get-Slots $scenes $Repeats $IncludeNearest.IsPresent)
$number = 0
foreach ($slot in $slots) {
    $number++
    $done = $state.runs | Where-Object {
        $_.status -eq 'valid' -and $_.scene -eq $slot.scene -and $_.variant -eq $slot.variant -and $_.repeat -eq $slot.repeat
    }
    if ($done) { continue }
    $scene = $scenes | Where-Object name -EQ $slot.scene
    # Rebuilding a JAR or playing a save halfway through would mix two different comparisons.
    Assert-Same $settings (Get-Settings) 'A suite setting'
    if ((Get-WorldHash $scene.world) -ne $scene.worldHash) {
        throw "The $($scene.name) save changed during the suite. The results so far are in $results."
    }
    $run = [pscustomobject][ordered]@{
        scene = $slot.scene
        variant = $slot.variant
        repeat = $slot.repeat
        status = 'started'
        # This is not an ISO date, so ConvertFrom-Json leaves it as text.
        startedAt = (Get-Date).ToUniversalTime().ToString("yyyy-MM-dd HH:mm:ss 'UTC'", $invariant)
        error = $null
        capture = $null
        frames = $null
        nanoseconds = $null
        averageFps = $null
        low1Fps = $null
        slowestFrameMs = $null
        camera = $null
        routeStart = $null
        routeServerEndOffset = $null
        routeServerMaxOffset = $null
    }
    $state.runs.Add($run)
    Save-State $state $results
    Write-Host "[$number/$($slots.Count)] $($slot.scene), $($slot.variant), repeat $($slot.repeat)"
    $parameters = @{
        World = $scene.world
        Java = $Java
        WarmupSeconds = $WarmupSeconds
        Seconds = $Seconds
        PanDegreesPerSecond = $scene.panDegreesPerSecond
        FlyBlocksPerSecond = $scene.flyBlocksPerSecond
        GraphicsApi = 'vulkan'
        Horizon = 0
        Width = 2560
        Height = 1440
    }
    if ($slot.variant -eq 'Amethyst') {
        $parameters.Renderer = 'Amethyst'
        $parameters.AmethystJar = $AmethystJar
    } else {
        $parameters.Renderer = 'Sodium'
        $parameters.SodiumJar = $SodiumJar
        $parameters.SodiumTexelFilter = $slot.variant.Substring('Sodium-'.Length)
    }
    try {
        # The game's own output shares this pipeline with the result object.
        $output = & $runner @parameters | Where-Object { $_ -isnot [string] -and $_.PSObject.Properties['Capture'] } |
            Select-Object -Last 1
        if (-not $output) { throw 'the benchmark returned no result' }
        $run.capture = [string]$output.Capture
        $capture = Read-Capture $run.capture
        foreach ($property in 'frames', 'nanoseconds', 'averageFps', 'low1Fps', 'slowestFrameMs') {
            $run.$property = $capture.$property
        }
        $run.camera = $capture.headers['camera']
        $run.routeStart = $capture.headers['route_start']
        $run.routeServerEndOffset = $capture.headers['route_server_end_offset']
        $run.routeServerMaxOffset = $capture.headers['route_server_max_offset']
        Assert-Capture $capture $scene $Seconds
        $run.status = 'valid'
        Write-Host "  $(Format-Number $run.averageFps) FPS, 1% low $(Format-Number $run.low1Fps) FPS"
    } catch {
        $run.status = 'failed'
        $run.error = $_.Exception.Message
        Write-Host "  FAILED: $($run.error)"
    }
    Save-State $state $results
}

Write-Summary $state
