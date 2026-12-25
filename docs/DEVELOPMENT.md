# Development

## Build

```
./gradlew build
```

This needs JDK 25, builds for Minecraft 26.3 and writes to `build/libs`. For another version of the game, name it:
`./gradlew build -Pminecraft=26.4`. A hotfix such as 26.4.1 uses the same sources; `testedVersions` in `build.gradle`
lists the game versions a jar accepts.

| File | |
| --- | --- |
| `amethyst-renderer-<version>+<game version>.jar` | the mod |
| `amethyst-server-<version>+<game version>.jar` | the optional part for Fabric servers |
| `…-dev-tools.jar`, `…-frame-capture.jar` | for testing, see below |

The native library for DLSS, FSR and XeSS is included. To build it again, run
`tools/build-upscale.bat <sdk folder>`; the script names the SDK versions it needs.

## Source layout

| Folder | |
| --- | --- |
| `src/main/java/dev/voidclient/amethyst` | the renderer, settings, distant terrain and shader packs |
| `…/amethyst/worldgen` | chunk generation |
| `…/amethyst/mixin`, `…/amethyst/servermixin` | changes to the game's classes |
| `src/main/java/dev/voidclient/upscale`, `src/native` | upscaling, frame generation and Reflex |
| `src/dev`, `src/benchmark` | tools for scripted test runs and frame times |

The code in `src` is for Minecraft 26.3. `versions/<version>` holds what other versions need instead: classes with
another name, changed lines, and files to use in place of the shared ones. `gradle/versions.gradle` puts them together
and explains the format. Where the game's own code differs a lot, the renderer goes through `GamePipelines`,
`GameTextures`, `GameWorldgen`, `GameGui` and `TerrainVertices`, which each version has its own copy of.

Distant terrain starts at `HorizonRenderer`: `VoxelLod` draws what is made of blocks and `FarWorld` what is farther away.
`TerrainShapes` reads the shape of the land from the seed, `NearbyChunks` has real chunks made to look at, and
`VoxelStore` keeps what was seen. Shader packs start at `ShaderPacks`, and `PackTranslator` turns their programs into
Vulkan GLSL.

## Test

`./gradlew test` runs without starting the game. The scripts in `tools` do start it, always with a copy of the save;
`Get-Help tools/<script>.ps1 -Full` explains each.

| Script | |
| --- | --- |
| `preview.ps1` | starts the game with the newest build, to look at it |
| `benchmark.ps1` | records frame times of Amethyst or Sodium |
| `suite.ps1` | compares both over several scenes and repeats |
| `check-shaders.ps1` | translates and compiles every program of a folder of shader packs |

A few Java options turn parts off, to find out where a problem comes from:

| Option | |
| --- | --- |
| `-Damethyst.vanillaGeneration=true` | the game's own chunk generation |
| `-Damethyst.serialLight=true` | the game's own light updates |
| `-Damethyst.disableDirectionalTerrain=true` | also draws faces that point away |
| `-Damethyst.vanillaVideoSettings=true` | the game's own video settings screen |
| `-Damethyst.gpuTimings=true` | measures GPU times with F3 closed |
