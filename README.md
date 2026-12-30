![Amethyst Renderer](branding/images/banner.png)

# Amethyst Renderer

A Vulkan renderer for Minecraft Java Edition 26.x, as a Fabric mod. It draws the terrain, the landscape out to the edge
of the world, Iris and OptiFine shader packs, and upscales with DLSS, FSR or XeSS, all in one mod.

It is made for every 26.x version that has Vulkan (26.2 and later). Each release lists the versions it works with.

This is the first release, 0.1.0. It has only been tested on NVIDIA graphics cards so far. AMD and Intel cards
have not been tried yet. Shader packs differ too, so back up your worlds first and [report](CONTRIBUTING.md) what looks wrong.

- **Terrain:** its own draw submission on top of the game's chunk meshes, which skips faces that point away from the camera.
- **Distant terrain:** up to 2,048 chunks made of blocks, and past that the shape of the land out to the world border.
  Around the player it shows the chunks the world generator will make there, with their trees, caves and villages.
  Nothing is written to the save.
- **Shader packs:** packs in the Iris and OptiFine format, translated to Vulkan when they load. They draw the distant
  terrain too, without needing support for it. Minecraft 26.3 keeps the translated shaders on disk for the next start.
- **Upscaling:** DLSS, FSR 3.1 and XeSS, with frame generation and Reflex, on Windows x64.
- **Chunk generation:** new chunks are lit and decorated on several cores.

## Install

1. Install Fabric Loader 0.20.1 or later with Java 25. Fabric API is not needed.
2. Put the `amethyst-renderer` jar for your Minecraft version in the `mods` folder.
3. In Video Settings, set the graphics API to Vulkan and restart. With OpenGL the game's own renderer is used.

It replaces Sodium, Iris, Distant Horizons, Voxy, C2ME and MCUpscaler and does not run beside them.

## Use

**Options → Video Settings** opens Amethyst's settings, which include all of the game's. Terrain and upscaling can be
set for all worlds, for one world or server, or for one dimension. The settings are a plain list; **Modern menu** in the
corner shows them as cards instead, and **Minecraft's menu** opens the game's own screen.

Distant terrain is off until a radius is chosen on the **Terrain** page. It works in the Overworld and in other
dimensions without a ceiling. In singleplayer it comes from the save and the world generator; on a server it shows the
chunks the server has sent, and more if the server has the optional server part. What it has seen is
kept in `config/amethyst-terrain`, which can be deleted at any time.

Shader packs go in `shaderpacks`. **F8** opens a menu to switch between them and to give each its own key.

Settings are saved in `config/amethyst-renderer.json`. The `amethyst` folder in the game directory holds the unpacked
upscaling libraries and, in 26.3, up to 512 MB of translated shaders. It can be deleted while the game is closed.

## More

- [Building, source layout and tests](docs/DEVELOPMENT.md)
- [Where the native and binary files come from](docs/NATIVE-FILES.md)
- [Distant terrain from servers](docs/SERVER-SUPPORT.md)
- [Contributing](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)

## License

LGPL-3.0-only, with a permission to combine it with the bundled libraries; see [LICENSE](LICENSE). The upscaling is
based on [MCUpscaler](https://github.com/ConnRaus/MCUpscaler) (MIT). DLSS, FidelityFX and XeSS come under their own
licenses, in `src/main/resources/amethyst/licenses`.

Made by Abyssal Echoes: Armazi and Neverite.
