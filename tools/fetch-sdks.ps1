<#
.SYNOPSIS
Downloads the SDKs that dlss_bridge.dll is built with, and checks the bundled third-party libraries against them.

.DESCRIPTION
Each SDK comes from its publisher's own GitHub repository, at a fixed commit. The libraries in src/main/resources/natives
that were not built from this repository must be the same files, byte for byte, as in those repositories. The script fails
if one is not. docs/NATIVE-FILES.md lists them.

.PARAMETER Folder
Where to put the SDKs. Pass the same folder to tools/build-upscale.bat afterwards.

.EXAMPLE
tools/fetch-sdks.ps1 build/sdk/fetched
#>
param([Parameter(Mandatory)][string]$Folder)

$ErrorActionPreference = 'Stop'
$natives = Join-Path $PSScriptRoot '../src/main/resources/natives'

$sdks = @(
    @{ Name = 'dlss'; Repository = 'NVIDIA/DLSS'; Version = 'v310.9.1'; Commit = '374959484e79a640feaba44c93ac8cfb0a03f5b5'
       Paths = '/include/', '/lib/Windows_x86_64/x64/nvsdk_ngx_s.lib', '/lib/Windows_x86_64/rel/nvngx_dlss.dll', '/lib/Windows_x86_64/rel/nvngx_dlssg.dll'
       Bundled = @{ 'windows-x64/nvngx_dlss.dll' = 'lib/Windows_x86_64/rel/nvngx_dlss.dll'
                    'windows-x64/nvngx_dlssg.dll' = 'lib/Windows_x86_64/rel/nvngx_dlssg.dll' } }
    @{ Name = 'ffx'; Repository = 'GPUOpen-LibrariesAndSDKs/FidelityFX-SDK'; Version = 'v1.1.4'; Commit = 'c6efa6bf7f2027b3ec94f28578bb5965eabb9e55'
       Paths = '/ffx-api/include/', '/PrebuiltSignedDLL/amd_fidelityfx_vk.dll'
       Bundled = @{ 'windows-x64/amd_fidelityfx_vk.dll' = 'PrebuiltSignedDLL/amd_fidelityfx_vk.dll' } }
    @{ Name = 'intel'; Repository = 'intel/xess'; Version = 'v3.0.2'; Commit = '8fe81bdbbaf00b3c1b733fd0d830c333dc84e6f0'
       Paths = '/inc/', '/bin/libxess.dll'
       Bundled = @{ 'windows-x64/libxess.dll' = 'bin/libxess.dll' } }
    @{ Name = 'vulkan'; Repository = 'KhronosGroup/Vulkan-Headers'; Version = 'vulkan-sdk-1.4.363.0'; Commit = '6802bb4733b63ed5efd3adb308a6c885ef180ea1'
       Paths = , '/include/'
       Bundled = @{} }
    @{ Name = 'mcupscaler'; Repository = 'ConnRaus/MCUpscaler'; Version = 'v0.2.0a'; Commit = 'ce9a9cc3c7240a0f72306be7ed895267616036af'
       Paths = , '/prebuilt/natives/libmetalfx_bridge.dylib'
       Bundled = @{ 'libmetalfx_bridge.dylib' = 'prebuilt/natives/libmetalfx_bridge.dylib' } }
)

function Invoke-Git {
    & git @args
    if ($LASTEXITCODE) { throw "git $args failed" }
}

$different = @()
foreach ($sdk in $sdks) {
    $target = Join-Path $Folder $sdk.Name
    Write-Host "$($sdk.Repository) $($sdk.Version) ($($sdk.Commit))"
    Invoke-Git init --quiet $target
    Invoke-Git -C $target sparse-checkout set --no-cone @($sdk.Paths)
    Invoke-Git -C $target fetch --quiet --depth 1 --filter=blob:none "https://github.com/$($sdk.Repository).git" $sdk.Commit
    # Lets git get the files of the checkout from the same address.
    Invoke-Git -C $target config remote.origin.url "https://github.com/$($sdk.Repository).git"
    Invoke-Git -C $target config remote.origin.promisor true
    Invoke-Git -C $target -c advice.detachedHead=false checkout --quiet $sdk.Commit

    foreach ($file in $sdk.Bundled.GetEnumerator()) {
        $ours = (Get-FileHash (Join-Path $natives $file.Key) -Algorithm SHA256).Hash
        $theirs = (Get-FileHash (Join-Path $target $file.Value) -Algorithm SHA256).Hash
        if ($ours -eq $theirs) { Write-Host "  $($file.Key) is the publisher's file, SHA-256 $($ours.ToLower())" }
        else { $different += $file.Key; Write-Host "  $($file.Key) DIFFERS: here $ours, publisher $theirs" }
    }
}
if ($different) { throw "Not the publisher's files: $($different -join ', ')" }
