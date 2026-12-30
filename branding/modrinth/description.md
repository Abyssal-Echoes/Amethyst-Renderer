![banner](https://cdn.modrinth.com/data/cached_images/37ef431c31610aa0dc8d9b0c03db7906c2a0f4d9.png)

Amethyst Renderer is one mod that does the job of six:

- **Sodium**: its own fast terrain renderer
- **Iris**: runs Iris and OptiFine shader packs
- **Distant Horizons or Voxy**: distant terrain, up to the whole world
- **Chunky**: no pre-generating needed to see far
- **C2ME**: new chunks generate on several CPU cores
- **An upscaling mod**: DLSS, FSR and XeSS with frame generation

Because it's all one renderer, the parts work together. Any Iris or OptiFine shader pack also draws the distant terrain, so you don't need a pack with Distant Horizons or Voxy support. Upscaling and frame generation work with shader packs too, which is where you need the extra FPS most.

This is the first release, 0.1.0. It has only been tested on NVIDIA graphics cards so far. AMD and Intel cards have not been tried yet. Back up your worlds first, and please report what looks wrong.

![features](https://cdn.modrinth.com/data/cached_images/d5f27d4f2db53d75bfd056ca5a28587723ca0ac5_0.webp)

- **About as fast as Sodium** in our tests, with its own terrain drawing
- **Detailed distant terrain** up to 2048 chunks, and the shape of the land beyond, out to the world border
- **Real chunks before you get there**: villages, ravines and trees around you show where they will be
- **Fast generation**: a 2048-chunk radius is ready in about 5 seconds in singleplayer
- **Faster new chunks**: worlds generate about twice as fast in our tests, using several CPU cores
- **Shader packs** like Complementary, BSL and Photon, with distant terrain in every pack
- **Instant shader switching**: packs load in the background, and switching back to a recent one takes no time at all
- **F8 shader menu**, with a key of your own for each pack
- **DLSS 4 and 4.5, FSR 3.1 and XeSS**, frame generation and Reflex
- Separate settings for each world, server and dimension

![terrain](https://cdn.modrinth.com/data/cached_images/ade8063f40c67ce4af41817e3e2a2b61227e1254_0.webp)

Turn it on in Video Settings → Terrain and pick a distance, from 16 chunks to the whole world. Shader packs draw all of it, but most hide very far land in their fog. There are three detail presets: Fast, Balanced (the default) and Detailed.

You don't have to pre-generate anything. Chunks you've explored come from your save, and the rest is estimated from the world generator. On our test PC a 2048-chunk radius was ready in about 5 seconds (2.6 while paused) and used under 4 MiB of disk. The Generation page shows the progress and can pre-generate the whole radius in one go.

Around you, you see the real chunks before the game generates them: up to 128 chunks out with Detailed, 80 with Balanced and 32 with Fast. Nothing is written to your save. Farther out, trees are a preview with their own switch. Dimensions with a ceiling, like the Nether, don't get distant terrain.

![shaders](https://cdn.modrinth.com/data/cached_images/13e99e576aace09b9d9542d82d28b3f8e10bcaf8_0.webp)

Put Iris or OptiFine packs in your `shaderpacks` folder and pick one in Video Settings → Shader packs, or press F8 in game.

- Packs draw the distant terrain with their own lighting, water and fog. No Distant Horizons or Voxy version of the pack is needed.
- The current pack keeps running while the next one compiles, so even Photon won't freeze the game. Switching back to a pack you used recently is instant.
- On Minecraft 26.3, translated shaders are kept on disk, so a pack you used before has less to prepare after a restart.
- In the F8 menu, click Bind next to a pack and press a key. Off can have a key too.
- Your character casts its whole shadow, with armor, elytra and what it holds, in first person too.
- Pack settings and `block.properties` work, so leaves, plants, water and light sources look the way the pack intends.
- Amethyst comes with its own pack, Amethyst Lumen, with soft shadows, ambient occlusion, light shafts and bloom.

Tested with BSL, Bliss, Complementary Unbound, Cursed Fog, Eclipse, Hysteria, IterationT, MCVHS, Photon, Spooklementary and Super Duper Vanilla.

![Complementary Unbound on Amethyst](https://raw.githubusercontent.com/Abyssal-Echoes/Amethyst-Renderer/main/branding/images/gallery/shader-complementary.png)

![upscaling](https://cdn.modrinth.com/data/cached_images/ef4841c466745a2124a7984575c69197bdf16387_0.webp)

Heavy shader packs and long view distances cost a lot of FPS. Upscaling gets it back: the world renders at a lower resolution and is sharpened back up, while menus and the HUD stay at full resolution. Pick one in Video Settings → Upscaling.

- DLSS 4 on RTX 20, 30 and 40 cards, DLSS 4.5 on RTX 50
- FSR 3.1 and XeSS
- Quality, Balanced and Speed render at about 67%, 58% and 50% of your resolution; Native AA only smooths edges
- 2× frame generation with DLSS or FSR, and Reflex On or Boost

All of it works with shader packs. Upscaling needs Windows x64 and a supported GPU and driver. The page shows which upscaler is running.

![settings](https://cdn.modrinth.com/data/cached_images/e811ad41f6557ed0403365bd4e899ea67a7bb186_0.webp)

Amethyst has its own Video Settings screen, with Minecraft's video options and Amethyst's on the same pages.

- A plain list with the pages on the left and values on the right. Prefer cards and big sliders? Click Modern menu.
- Minecraft's own Video Settings is one click away too.
- Ctrl+F searches every option, Minecraft's and Amethyst's, and you can change them right in the results.
- Terrain and upscaling can be set for all worlds, for this world or for this dimension.

Mod Menu's config button opens it too.

![install](https://cdn.modrinth.com/data/cached_images/96d0baf0f9785d589c14c056c45dece7df5aed9a_0.webp)

1. Install Fabric Loader 0.20.1 or newer, with Java 25. Fabric API isn't needed.
2. Put the JAR in your `mods` folder. Remove Sodium, Iris, Distant Horizons, Voxy, C2ME, MCUpscaler and any older Amethyst JAR.
3. In Video Settings, set the graphics API to Vulkan and restart.

On OpenGL, Amethyst asks before you join a world and falls back to Minecraft's own renderer.

Amethyst is made for every Minecraft 26.x version that has Vulkan (26.2 and later), and 27.x support is planned. Each release lists the game versions it works with.

![performance](https://cdn.modrinth.com/data/cached_images/37513055d6f096e74b70673162709a718dd05562_0.webp)

**Against Sodium.** Minecraft 26.3 at 2560 × 1440, normal render distance (16 chunks), no shader pack or distant terrain. The 1% low is the speed of the slowest 1% of frames. Flying is where new chunks arrive all the time, so that's where stutter shows.

| Renderer | Fixed view FPS | 1% low | Flight FPS | 1% low |
| --- | ---: | ---: | ---: | ---: |
| Amethyst | 1,434 | 774 | 1,666 | 438 |
| Sodium 0.9.4 | 1,431 | 790 | 1,639 | 377 |

Fixed view: median of three runs each. Flight, at 32 blocks a second: median of three runs for Amethyst, average of two for Sodium. Both were measured on test builds made shortly before the release.

**With distant terrain.** 16 normal chunks plus a 2048-chunk distant radius on Detailed, standing still at 1600 × 900, no shader pack or upscaling: **1,234 FPS** average, **284 FPS** 1% low.

All measured on an i5-14600KF and RTX 5070. Your numbers will depend on your hardware and world.

![compability](https://cdn.modrinth.com/data/cached_images/17e0271df12d10dc2559f48261cc9a91eb3d4a45_0.webp)

- Replaces Sodium, Iris, Distant Horizons, Voxy and C2ME, so it can't run alongside them.
- Tested with Fabric API, Lithium, FerriteCore, ModernFix, ImmediatelyFast and EntityCulling.
- Works on any server. Distant terrain there shows the chunks the server has sent you. If a Fabric server has the optional `amethyst-server` JAR, it also sends the rest of the land it has saved, and its operators can make land in advance with `/amethyst pregen`.
- Tested on NVIDIA only so far.
- Resource packs work.
- Vulkan only.

![faq](https://cdn.modrinth.com/data/cached_images/1f06d50107d15c23fefa5570abeba40fa22e23e2_0.webp)

**I can't see distant terrain.**
Make sure it's on for the world you're in and that you're using Vulkan.

**Does my shader pack need Distant Horizons or Voxy support?**
No. Every Iris or OptiFine pack draws Amethyst's distant terrain.

**Upscaling is greyed out.**
You need Windows x64 and a GPU and driver that support the upscaler you picked. The Upscaling page shows what's running.

**Where are my settings?**
In `config/amethyst-renderer.json`. Distant terrain is cached in `config/amethyst-terrain`, which you can delete at any time. The `amethyst` folder holds the upscaling libraries and translated shaders (up to 512 MB); delete it only while the game is closed.

**Do I need Chunky?**
No. Singleplayer worlds make the distant landscape on their own. Servers can use the `amethyst-server` JAR.

---

Made by Abyssal Echoes (Armazi and Neverite). Licensed under LGPL-3.0. DLSS, FidelityFX and XeSS are included under their own licenses; see `amethyst/licenses/` in the JAR.
