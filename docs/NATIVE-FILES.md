# Native and binary files

These are all the native and binary code files in the mod JAR. The `.dll` files are stored as `.dll.xz` in it. The
server JAR has none.

| File | Origin | SHA-256 of the unpacked file |
| --- | --- | --- |
| `natives/windows-x64/dlss_bridge.dll` | Built from [src/native/windows](../src/native/windows) in this repository | shown on the page of each Build run, under Annotations |
| `natives/windows-x64/nvngx_dlss.dll` | [NVIDIA DLSS SDK 310.9.1](https://github.com/NVIDIA/DLSS/blob/v310.9.1/lib/Windows_x86_64/rel/nvngx_dlss.dll), unchanged, signed by NVIDIA | `3975567b8943c53acce397f2b72380092f84f162d00b0d2c7d08a1025c563983` |
| `natives/windows-x64/nvngx_dlssg.dll` | [NVIDIA DLSS SDK 310.9.1](https://github.com/NVIDIA/DLSS/blob/v310.9.1/lib/Windows_x86_64/rel/nvngx_dlssg.dll), unchanged, signed by NVIDIA | `ff6e90eb78b827927dff5b4ecc6b1c870c2e9bca29ed9f48c7d348cc9e170b82` |
| `natives/windows-x64/amd_fidelityfx_vk.dll` | [AMD FidelityFX SDK 1.1.4](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/blob/v1.1.4/PrebuiltSignedDLL/amd_fidelityfx_vk.dll), unchanged, signed by AMD | `a1624cc4238fef046f30c4d80ce3f47be63fc5f5373f49e3ee9edb9960f54c78` |
| `natives/windows-x64/libxess.dll` | [Intel XeSS SDK 3.0.2](https://github.com/intel/xess/blob/v3.0.2/bin/libxess.dll), unchanged, signed by Intel | `251659dd84a3e84de67c886a4186e01f3eca49b00641906fe38bb6b807e5d5b7` |
| `natives/libmetalfx_bridge.dylib` | [MCUpscaler v0.2.0a](https://github.com/ConnRaus/MCUpscaler/blob/v0.2.0a/prebuilt/natives/libmetalfx_bridge.dylib), unchanged. [Its source](https://github.com/ConnRaus/MCUpscaler/tree/v0.2.0a/src/native/mac) is in the same repository | `b6d7b276777901029ef03ac32cd9a0534df58e47bf5501f32fd631111af7a30b` |
| `META-INF/jars/xz-1.10.jar` | [XZ for Java 1.10](https://repo1.maven.org/maven2/org/tukaani/xz/1.10/) from Maven Central. The build only adds a `fabric.mod.json` to it | |

## How they are built and checked

[The Build workflow](../.github/workflows/build.yml) runs on GitHub for every push:

1. `tools/fetch-sdks.ps1` downloads the SDKs from the repositories above, each at a fixed commit. It stops the build if a
   bundled third-party file is not the publisher's file, byte for byte.
2. `tools/build-upscale.bat` builds `dlss_bridge.dll` from the sources here. The JARs always get the one built in the
   run, not the copy in this repository, which is for local builds. The same sources and compiler version give the same
   file, byte for byte. The run shows its SHA-256 and the compiler version.
3. Gradle builds and tests the JARs for each game version.
4. The run lists the SHA-256 checksums of the JARs and signs a build attestation for them.

To check a downloaded JAR against its attestation, use the [GitHub CLI](https://cli.github.com/):

```
gh attestation verify <file>.jar --repo Abyssal-Echoes/Amethyst-Renderer
```
