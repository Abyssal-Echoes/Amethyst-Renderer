# Amethyst Renderer upscaling

The Windows Vulkan integration adapts [MCUpscaler v0.2.0a](https://github.com/ConnRaus/MCUpscaler/tree/v0.2.0a) under the MIT license. The upstream license and notices are reproduced here. References in the upstream notices to other platforms and build scripts describe MCUpscaler.

Amethyst includes its own profiles, shader pack integration, depth handling, diagnostics, Intel XeSS integration and a rebuilt bridge. The Windows build uses the Vulkan 1.4.363 headers. The macOS library (`libmetalfx_bridge.dylib`) is MCUpscaler's own, unchanged. This distribution includes the NVIDIA DLSS and AMD FidelityFX libraries described in the upstream notices and the Intel XeSS runtime (`libxess.dll`). See Intel-XeSS.txt and Intel-XeSS-third-party.txt for Intel's terms and notices. All license files are in `amethyst/licenses/` in the JAR.

The Windows libraries are stored as `.dll.xz` files in release builds. The mod includes [XZ for Java](https://tukaani.org/xz/java.html) (0BSD) to unpack them.
