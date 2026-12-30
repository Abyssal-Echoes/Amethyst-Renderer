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

The mod includes the Windows libraries for DLSS, FSR and XeSS. [Native and binary files](NATIVE-FILES.md) says where each
one comes from. To rebuild the bridge, run `tools/fetch-sdks.ps1 <sdk folder>` once, then
`tools/build-upscale.bat <sdk folder>`. Publish the JARs of the Build workflow on GitHub, not ones built on a PC.

`packNatives` compresses the DLLs with XZ and reuses the result across game versions. Amethyst unpacks them on first
use and checks their SHA-256 hashes before reusing them. For a faster local build, `./gradlew jar -PquickJar` leaves
the DLLs uncompressed. Run `./gradlew build` again before distributing the mod. The sources jar omits native binaries.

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

With the dev tools jar, `-Damethyst.debug.slowFrames=24,10` logs what the slowest 1% of frames spent their time on, from
24 seconds after joining a world and for 10 seconds. It needs `-Damethyst.debug.exitAfter=<seconds>` next to it. Give
`benchmark.ps1` the jar with `-ExtraMods`.

A few Java options turn parts off, to find out where a problem comes from:

| Option | |
| --- | --- |
| `-Damethyst.vanillaGeneration=true` | the game's own chunk generation |
| `-Damethyst.serialLight=true` | the game's own light updates |
| `-Damethyst.disableDirectionalTerrain=true` | also draws faces that point away |
| `-Damethyst.vanillaVideoSettings=true` | the game's own video settings screen |
| `-Damethyst.gpuTimings=true` | measures GPU times with F3 closed |

## Shader preparation and module caches

On Minecraft 26.3 with Vulkan, Amethyst keeps a bounded cache of its translated shaders' pristine SPIR-V
modules, in memory and on disk under the selected game directory's `amethyst/spirv-cache-v1`. Disk caching
is enabled by default for eligible pack shaders. It does not initialize for vanilla shaders or OpenGL.

- `-Damethyst.spirvDiskCache=false`: disable persistence, leave the memory cache enabled.
- `-Damethyst.spirvDiskCacheMiB=256`: set the disk record budget (default 256 MiB; 16–1024 supported).
- `-Damethyst.spirvCacheMiB=0`: disable both caches. The default memory entry budget is 48 MiB.

Only immutable compiler bytes are cached, never reflection contexts, GPU handles or finished driver pipelines.
Cache records are validated by key, checksum and structure. Changes to source, settings, driver, native compiler or
loaded Fabric mod archives invalidate matches. Unknown origins, redirected paths, corrupt or unavailable cache
files fall back to compilation. Disk writes are bounded and asynchronous; a quick exit may leave misses next run.
Use the same game directory to reuse cache records across starts. Supported 26.2/26.4/26.4.1 builds retain their
original shader compiler paths. The cache reduces CPU preparation/compiler work; actual driver time and whole
shader switching depend on the pack, hardware and settings.

On Minecraft 26.3 Vulkan, translated shader stages are also persisted under
`amethyst/translation-cache-v1` with the same conservative runtime identity and input keys.
The default translation-cache budget is 256 MiB.

- `-Damethyst.translationDiskCache=false`: disable persisted translated shader stages.
- `-Damethyst.translationDiskCacheMiB=256`: set the translated stage disk budget (0-512 MiB).
- `-Damethyst.sourcePreparation=false`: use the slower source preparation path for comparison.
- `-Damethyst.idlePackWork=false`: disable idle-frame shader creation scheduling for diagnosis.
- `-Damethyst.loadProfile=true`: log timings for individual pack loads.

Changing the mod JAR changes the loaded-mod fingerprint, so the first launch of a new release may recompile existing
packs; subsequent launches reuse matching records. No finished Vulkan pipeline cache is persisted.
