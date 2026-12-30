# Changelog

## 0.1.0

- First public release, for Minecraft 26.2, 26.3, 26.4 and 26.4.1. It includes everything from the alphas below.
- Tested on NVIDIA graphics cards only so far.
- Faster shader-pack source and option preparation, plus less render-thread work during compilation.
- On Minecraft 26.3 Vulkan, persist translated shader stages as well as validated SPIR-V modules across game restarts
  when their inputs and compiler/mod environment match. Switching back to a recently used pack can reuse its live
  renderer; finished GPU pipelines are not persisted.
- Draw translucent entity models before translucent terrain, as in the game's classic transparency path. This restores
  submerged dropped glass, ice and stained-glass items in tested Photon 1.4 and Complementary Unbound r5.9.3 scenes.
- Respect the separate blend modes of water shader attachments, including Photon 1.4's material and color outputs.
  This restores placed underwater glass and ice in the tested scene while retaining pack-defined effects.
- Players cast their whole shadow with shader packs: skins and other see-through models were left out, and in first
  person armor, elytra, held items and other mods' cosmetics were too.
- Packs that turn entity shadows off but keep the player's (`shadowEntities=false`, `shadowPlayer=true`) now get it,
  with what the player rides.
- The rocket that boosts an elytra no longer shows on the player with shader packs, as in the game itself.
- The settings open as a plain list with values on the right, the legacy menu. "Modern menu" switches to the cards of
  the alphas and "Legacy menu" back; "Minecraft's menu" opens the game's own Video Settings.
- Terrain and upscaling settings open on All worlds instead of the current world, and say when the world you are in has
  settings of its own.
- Search in the settings finds Amethyst's own settings too, the Quality page is sorted into groups, and pages scroll
  smoothly.
- Steadier frames while chunks arrive: the render thread no longer queues behind the threads that build chunks, and
  bursts of packets and light are spread over a few frames. Distant terrain is planned in parts and uses much less
  memory, so the game stops less often to clean it up.
- Shader pack and GPU compatibility continues to vary; neither arbitrary water refraction nor pack-specific reflections
  are overridden by these fixes.

## 0.1.0-alpha.43

- Faster shader loading: shared shader sources and their applied pack options are reused during each load.
- On Minecraft 26.3 Vulkan, Amethyst caches pristine compiled shader modules in memory and on disk, reusing them
  when shader inputs, compiler, driver and loaded mods are unchanged. This does not cache finished GPU pipelines.
  Persistence is on by default and can be disabled with `-Damethyst.spirvDiskCache=false`.
- Fix the legacy alpha test being applied to explicit fragment output data, which caused dark cave geometry to disappear
  in Photon 1.4. Keep alpha testing for legacy outputs and actual shader discards.
- Fix coplanar horse markings disappearing on successive frames in Photon 1.2a and 1.3b.
- Keep translucent hand draws out of early opaque depth, and replay the appropriate Improved Transparency passes
  without doubling their color. This addresses held/placed ice and glass in the tested 26.3 fixture.
- Respect macro-defined storage-buffer qualifiers in shader packs, including the configured blockDataBuffer declaration
  used by Complementary Unbound r5.9.3.

## 0.1.0-alpha.42

- Higher FPS with shader packs that light the land while they draw it: 11 to 19% on a coast with BSL, Complementary
  Reimagined and Unbound, Solas and Spooklementary. They no longer light land that is hidden behind other land. The game
  times both ways of drawing for each pack and takes the quicker one.
- Distant terrain costs less to draw: land that hills hide is left out in smaller pieces, so are the tops of land above
  your eyes and the ground under dense trees, and the processor has less to do for each frame.
- The real chunks around you are ready sooner and slow the game down less while they are made, most of all on processors
  with slow and fast cores. In Minecraft 26.3 they also leave out the deep underground, which nobody can see.
- Those real chunks reach 128 chunks out instead of 96 with Detailed distant terrain, and 80 instead of 64 with Balanced.
  They take more space on the disk: about 12 KB each.
- Forests on the horizon have height, like the trees nearer by.
- The mod is now a 54 MB download, down from 99 MB. It still includes DLSS, FSR and XeSS for offline use.

## 0.1.0-alpha.41

- Enchanted items are no longer invisible or see-through with shader packs, in the hand, on the ground and held by mobs.
  Enchanted armor gets the light of the pack, and the glint follows the Glint Strength setting.
- Mobs and items are no longer plain white with packs that have only a basic program for them, such as MCVHSV2.

## 0.1.0-alpha.40

- Colored lights of shader packs work: Photon's flickered from frame to frame, and Complementary showed an error saying
  that OptiFine does not support them.
- Mobs that are hurt turn red with shader packs, and creepers flash white.
- Shadow edges are smoother and shimmer less with most shader packs, as in Iris.
- Photon's sky, clouds and weather match Iris. Packs learn the biome, its temperature and its rainfall, and values that
  packs change slowly do change slowly.
- White specks over the land with Photon, seen from inside its clouds.
- The game's dark screen corners stay away with packs that turn them off.
- Server operators can make land in advance: `/amethyst pregen start`, `stop`, `continue` and `status`, with the server
  jar. It goes on after a restart, and players get the distant terrain of all of it.
- Distant forests keep their dark color to the horizon. Past 2,048 blocks they turned into pale meadows.
- With Detailed distant terrain, trees and ground blocks reach 3,072 blocks instead of 2,048, and biome edges past that
  are twice as fine.
- Distant cherry, azalea, pale oak and poplar leaves were tinted like oak: cherry trees turned yellow.

## 0.1.0-alpha.39

- Distant terrain no longer ends at 2,048 chunks with a shader pack: the pack draws the shape of the land past that too.
- MakeUp: dark patches in the fog of the Nether.
- Sildur's and MakeUp: seen from high up, the water had an edge where the real chunks end.
- Cursed Fog: an orange band on distant land at sunset.
- Super Duper Vanilla: under water, floating specks left thin lines on the surface.
- Minecraft 26.2: distant water had no color with some shader packs, such as IterationT.

## 0.1.0-alpha.38

- Shader packs get the game's corner shading the way they ask for it. It was always part of the color, so the ground
  right under ice was nearly black with IterationT.
- A thin dark line on the water where the real chunks end, with packs that make waves.

## 0.1.0-alpha.37

- With Complementary and packs built on it, water had another color where the real chunks end.
- Shader packs learn who made the graphics card, as in Iris, and use their workarounds for AMD and Intel drivers.
- In the Nether and the End, Sildur's water, see-through entities, particles and held items were drawn without the pack.

## 0.1.0-alpha.35

- Distant terrain is faster to draw: parts of it that are out of view or behind hills are left out, and each of its
  faces costs the graphics card less.
- Making the real chunks around the player in advance slows the game down less. They take a little longer to appear.

## 0.1.0-alpha.34

- Opening a world crashed with Lithium installed.
- The server jar of alpha.33 missed a part and sent no distant terrain.

## 0.1.0-alpha.33

- Minecraft 26.2, 26.4 and 26.4.1 are supported. There is a jar for each game version; its name ends in the version.
  The one for 26.4 is also for 26.4.1.
- In 26.4 the game fills and paints new chunks its own way. Amethyst still lights and decorates them on several cores.
- In 26.2 the ground of new chunks is also made the game's own way.
- The faster texture sampling for terrain never switched on; it does now.
- The world's icon could stay empty while upscaling was on.


## 0.1.0-alpha.32

### Distant terrain
- The radius can now be set up to the whole world. Past 2,048 chunks it shows the shape and colors of the land, without
  shader packs.
- Around the player it shows the real chunks before they are generated: villages, ravines and every tree where it will
  stand. They are made in memory and never saved.
- Land that is still estimated looks much more like the real one: grass, soil and rock on slopes, thin snow, kelp, and
  the trees a data pack plants.
- Clear weather no longer covers everything past a few hundred blocks in haze.

### Fixed
- The ground below the player disappeared from high up.
- Pale dashes on the sea floor where explored land ends.
