#requires -Version 7.0
<#
.SYNOPSIS
Translates the Overworld programs in a folder of zip packs with distant terrain on,
then checks each generated stage as Vulkan GLSL. No game installation is modified.
Use -Stages to recheck a completed PackDumpTest output directory.
#>
[CmdletBinding(DefaultParameterSetName='Packs')]
param(
    [Parameter(Mandatory, ParameterSetName='Packs')] [string] $Packs,
    [Parameter(Mandatory, ParameterSetName='Stages')] [string] $Stages,
    [ValidateRange(1,32)] [int] $Workers = 5
)
$ErrorActionPreference = 'Stop'
$validator = (Get-Command glslangValidator -CommandType Application | Select-Object -First 1).Source
if ($Packs) {
    $source = (Resolve-Path -LiteralPath $Packs).Path
    $archives = @(Get-ChildItem -LiteralPath $source -File -Filter '*.zip')
    if (!$archives.Count) { throw 'No shader pack archives found' }
    $Stages = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot "../build/shader-check/$([guid]::NewGuid().ToString('N'))"))
    $oldPacks = $env:AMETHYST_PACKS
    $oldDump = $env:AMETHYST_PACK_DUMP
    Push-Location (Join-Path $PSScriptRoot '..')
    try {
        $env:AMETHYST_PACKS = $source
        $env:AMETHYST_PACK_DUMP = $Stages
        $wrapper = if ($IsWindows) { './gradlew.bat' } else { './gradlew' }
        & $wrapper test --tests '*PackDumpTest' --rerun
        if ($LASTEXITCODE) { throw 'Shader translation failed' }
    } finally {
        Pop-Location
        $env:AMETHYST_PACKS = $oldPacks
        $env:AMETHYST_PACK_DUMP = $oldDump
    }
    foreach ($pack in $archives) {
        if (!(Test-Path -LiteralPath (Join-Path $Stages "$($pack.BaseName)/report.txt"))) {
            throw "Missing translation for $($pack.Name)"
        }
    }
}
$Stages = (Resolve-Path -LiteralPath $Stages).Path
$files = @(Get-ChildItem -LiteralPath $Stages -File -Recurse |
    Where-Object Extension -in '.vert','.frag','.geom','.comp')
if (!$files.Count) { throw 'No shader stages found' }
foreach ($directory in (Get-ChildItem -LiteralPath $Stages -Directory)) {
    if ($directory.Name -notin $files.Directory.Name) {
        throw "No stages translated for $($directory.Name)"
    }
}
$output = if ($IsWindows) { 'NUL' } else { '/dev/null' }
$results = $files | ForEach-Object -Parallel {
    $file = $_
    $log = & $using:validator -V --auto-map-bindings --auto-map-locations -o $using:output $file.FullName 2>&1
    $code = $LASTEXITCODE
    [pscustomobject]@{
        pack = $file.Directory.Name
        name = $file.Name
        code = $code
        error = if ($code) { $log -join [Environment]::NewLine }
    }
} -ThrottleLimit $Workers
if ($results.Count -ne $files.Count) { throw 'Incomplete compiler run' }
$report = Join-Path $Stages 'compilation.csv'
$results | Sort-Object pack,name | Export-Csv -LiteralPath $report
$failed = @($results | Where-Object code -ne 0)
Write-Host "$($results.Count) stages checked. $($failed.Count) failed. See $report"
if ($failed.Count) {
    $failed | Format-List
    throw 'Vulkan compilation failed'
}
