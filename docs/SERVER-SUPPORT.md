# Distant terrain from servers

On a server without this, distant terrain holds only the chunks the player has been sent. A Fabric server with
`amethyst-server-<version>.jar` in `mods` sends the rest of the land it has saved. No Fabric API is needed on either
side. Players without Amethyst can still join, and a server without the jar ignores the client's question.

A world opened to LAN from a client with Amethyst does the same for its guests, using the same settings file.

## For server owners
`config/amethyst-server.json`, written when the first player asks or the command below is used; restart after changing it:

| Setting | Default | Meaning |
| --- | --- | --- |
| `enabled` | true | Send distant terrain at all |
| `radiusChunks` | 256 | How far around each player, 16 to 2048 |
| `kilobytesPerSecond` | 1024 | The most sent to one player |
| `totalKilobytesPerSecond` | 8192 | The most sent to all players together |
| `dimensions` | [] | Which to send, such as `"minecraft:overworld"`; empty means all |

- **All saved land in reach is sent, visited by that player or not.** Ground and caves that cannot be seen from outside
  are left out, as the voxels replace them with fill, so ores stay hidden. Buildings in the open are visible.
- The voxels are kept in `<world>/amethyst-terrain`, about 10 KB for each chunk. The folder can be deleted; it is made
  again. The first time, chunks are read at about 350 a second on low-priority threads, and not while ticks take longer
  than 35 ms.
- Changed chunks follow once the game has saved them; the server looks every 3 minutes, clients ask again after 5.

### Making land in advance
Only land the server has saved can be sent. An operator (level 3, such as anyone added with `/op`) or the console can
have it made, on a dedicated server:

| Command | What it does |
| --- | --- |
| `/amethyst pregen start [radius] [x z]` | Make every chunk within `radius` chunks, 1 to 2048. Without a radius: `radiusChunks`. Without a place: around you, or the world's spawn from the console |
| `/amethyst pregen status` | How far it is, how fast, and about how long it still takes |
| `/amethyst pregen stop` | Pause it, also across restarts |
| `/amethyst pregen continue` | Go on where it stopped |

- It makes the dimension you are in; for another one, use `/execute in minecraft:the_nether run amethyst pregen start 100`.
- These are the game's own finished chunks, saved in the world as if a player had been there. Chunks that exist already
  are only loaded, not changed. Distant terrain is made from them along the way, so it is ready when players join.
- A radius of 256 is 205,887 chunks: about 20 minutes on our test PC and roughly 5 GB. Twice the radius is four times that.
- It slows down when ticks take longer than 20 ms, waits above 35 ms, and pauses with less than 2 GB free on the disk.
  The server does not pause for want of players until it is done.
- After a restart it goes on by itself. `<world>/amethyst-terrain/pregeneration.json` holds its place.

Players can turn it off with **Terrain from the server** in the settings.

## How it works
- `TerrainWire`: the messages. The client says hello (protocol, hash of all block state numbers), the server offers
  (session, radius, height), the client asks for tiles with the hash of what it has, and the server answers each with
  data, "same" or "nothing". The server never speaks first. Other blocks or versions: no terrain, and the settings say so.
- `TerrainPayload` and `servermixin/CustomPayloadCodecMixin` add one payload type, `amethyst:terrain`, to the game's own.
- `ServerTerrain`: one `VoxelStore` per dimension, filled from region files by the save time in their headers. It loads
  nothing into the world. `SavedChunk` is shared with the singleplayer importer.
- `ServerGeneration`, `ServerCommand`: the command. Chunks are requested with short tickets, a region file's worth at a
  time, which keeps far fewer loaded than going around in rings.
- `SentTerrain`: asks for the tiles `VoxelLod` would draw, the coarsest level first, then nearest first, 64 at a time.
  Everything received is checked: sizes, palette, block states, and that it was asked for.
- `VoxelStore`: coarse tiles are merged with what is built from finer ones instead of replaced. `received.bin` keeps the
  server's hashes. `VoxelLod` shows a coarser unit while finer tiles are on their way (`awaits`).
