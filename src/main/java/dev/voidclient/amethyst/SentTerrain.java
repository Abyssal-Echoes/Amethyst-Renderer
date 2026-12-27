package dev.voidclient.amethyst;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's side of distant terrain from a server, for one dimension: asks for the tiles the camera's distance
 * calls for, nearest first, and stores what comes. See {@link TerrainWire}. Client thread only, except unpacking.
 */
final class SentTerrain {
    private static final Logger LOG = LoggerFactory.getLogger("Amethyst Renderer");
    /** Tiles on their way at once: enough to keep a connection busy, few enough to follow the player. */
    private static final int MAX_OUTSTANDING = 64;
    private static final int MAX_WAITING = 128;
    private static final long PLAN_NANOS = 2_000_000_000L;
    /** A server drops requests for places too far away, so an answer may never come. */
    private static final long TIMEOUT_NANOS = 30_000_000_000L;
    private static final long REFRESH_NANOS = 300_000_000_000L;
    /** While the server is still reading its world: for a tile it sent, and for one it has nothing of yet. */
    private static final long UNFINISHED_NANOS = 30_000_000_000L;
    private static final long MISSING_NANOS = 8_000_000_000L;
    private static final ExecutorService UNPACKER = Executors.newSingleThreadExecutor(runnable ->
        Thread.ofPlatform().name("Amethyst terrain receiver").daemon(true).priority(Thread.MIN_PRIORITY)
            .unstarted(runnable));

    private final VoxelStore store;
    private final String dimension;
    private boolean greeted;
    private TerrainWire.Offer offer;
    private String status = "This server does not send distant terrain.";
    /** This client's number for each of the server's biome numbers. Replaced, never changed. */
    private int[] biomes = new int[256];
    private final ArrayDeque<VoxelLod.Key> queue = new ArrayDeque<>();
    /** When each tile on its way was asked for. */
    private final Map<VoxelLod.Key, Long> outstanding = new HashMap<>();
    /** When each answered tile may have changed. */
    private final Map<VoxelLod.Key, Long> refresh = new HashMap<>();
    private long nextPlan;
    private int tiles;
    private long bytes;
    private boolean warned;

    SentTerrain(VoxelStore store, String dimension) {
        this.store = store;
        this.dimension = dimension;
    }

    void tick(Minecraft minecraft, int near, int far) {
        var player = minecraft.player;
        var connection = minecraft.getConnection();
        if (player == null || connection == null || !GraphicsProfiles.serverTerrain() || !store.opened()
                || minecraft.getSingleplayerServer() != null) {
            return;
        }
        if (!greeted) {
            greeted = true;
            connection.send(packet(TerrainWire.hello(TerrainWire.blocks())));
        }
        if (offer == null) {
            return;
        }
        long now = System.nanoTime();
        if (now - nextPlan >= 0) {
            nextPlan = now + PLAN_NANOS;
            outstanding.values().removeIf(asked -> now - asked > TIMEOUT_NANOS);
            plan(player.getX(), player.getZ(), near, Math.min(far, offer.radius()) * 16.0, now);
        }
        int room = Math.min(MAX_OUTSTANDING - outstanding.size(), MAX_WAITING - store.pending());
        var wants = new ArrayList<TerrainWire.Want>();
        while (wants.size() < room && !queue.isEmpty()) {
            var key = queue.poll();
            if (outstanding.putIfAbsent(key, now) != null) continue;
            // A hash without its tile, after a file was cut short, must not keep the server from sending it.
            int hash = store.version(key.level(), key.x(), key.z()) == 0 ? 0
                : store.receivedHash(key.level(), key.x(), key.z());
            wants.add(new TerrainWire.Want(key.level(), key.x(), key.z(), hash));
        }
        if (!wants.isEmpty()) {
            connection.send(packet(TerrainWire.want(offer.session(), wants)));
        }
    }

    private static ServerboundCustomPayloadPacket packet(byte[] data) {
        return new ServerboundCustomPayloadPacket(new TerrainPayload(data));
    }

    private void plan(double x, double z, int near, double reach, long now) {
        record Ranked(VoxelLod.Key key, double rank) {}
        var found = new ArrayList<Ranked>();
        wanted(x, z, reach, GraphicsProfiles.surfaceDetail(), key -> {
            if (outstanding.containsKey(key)) return;
            double distance = distance(key, x, z);
            // The coarsest level first and farther: it is small and closes every gap.
            double rank = key.level() == VoxelData.LEVELS - 1 ? distance * 0.25 : distance;
            var due = refresh.get(key);
            if (due != null) {
                if (now - due < 0) return;
                rank += 1.0e6;
            }
            if (key.level() == 0 && store.hasChunks(0, key.x(), key.z())) {
                // The player is looking at the real chunks.
                if (distance < (near - 4) * 16.0) return;
                rank += 1.0e5;
            }
            found.add(new Ranked(key, rank));
        });
        found.sort(Comparator.comparingDouble(Ranked::rank));
        queue.clear();
        for (var one : found) queue.add(one.key);
    }

    private static double distance(VoxelLod.Key tile, double x, double z) {
        double size = VoxelData.TILE << tile.level();
        double dx = Math.max(0.0, Math.max(tile.x() * size - x, x - (tile.x() + 1) * size));
        double dz = Math.max(0.0, Math.max(tile.z() * size - z, z - (tile.z() + 1) * size));
        return Math.sqrt(dx * dx + dz * dz);
    }

    /**
     * Lists the tiles that {@link VoxelLod} draws from here: each area at the level its distance calls for, and
     * everything at the coarsest level. The levels between are built from the finer ones.
     */
    static void wanted(double x, double z, double reach, int detail, Consumer<VoxelLod.Key> out) {
        int top = VoxelData.LEVELS - 1;
        int size = VoxelData.UNIT << top;
        for (int unitZ = (int) Math.floor((z - reach) / size); unitZ <= (int) Math.floor((z + reach) / size); unitZ++) {
            for (int unitX = (int) Math.floor((x - reach) / size); unitX <= (int) Math.floor((x + reach) / size); unitX++) {
                var root = new VoxelLod.Key(top, unitX, unitZ);
                addTiles(root, x, z, reach, out);
                split(root, x, z, reach, detail, out);
            }
        }
    }

    private static void split(VoxelLod.Key unit, double x, double z, double reach, int detail,
            Consumer<VoxelLod.Key> out) {
        double distance = VoxelLod.distance(unit, x, z);
        if (distance > reach) return;
        if (unit.level() > 0 && distance < VoxelLod.split(unit.level(), detail) * unit.size()) {
            for (int i = 0; i < 4; i++) {
                split(new VoxelLod.Key(unit.level() - 1, unit.x() * 2 + (i & 1), unit.z() * 2 + (i >> 1)), x, z, reach,
                    detail, out);
            }
        } else if (unit.level() < VoxelData.LEVELS - 1) {
            addTiles(unit, x, z, reach, out);
        }
    }

    private static void addTiles(VoxelLod.Key unit, double x, double z, double reach, Consumer<VoxelLod.Key> out) {
        int side = VoxelData.UNIT_TILES;
        for (int i = 0; i < side * side; i++) {
            var tile = new VoxelLod.Key(unit.level(), unit.x() * side + i % side, unit.z() * side + i / side);
            if (distance(tile, x, z) <= reach) out.accept(tile);
        }
    }

    void receive(byte[] data) {
        var in = TerrainWire.open(data);
        try {
            switch (in.readByte()) {
                case TerrainWire.OFFER -> accept(TerrainWire.readOffer(in));
                case TerrainWire.BIOMES -> {
                    if (offer == null || in.readInt() != offer.session()) return;
                    int first = in.readUnsignedShort();
                    int count = in.readUnsignedShort();
                    var next = biomes.clone();
                    for (int i = first; i < first + count && i < next.length; i++) {
                        var name = Identifier.tryParse(in.readUTF());
                        next[i] = name == null ? 0 : store.biomes.number(name.toString());
                    }
                    biomes = next;
                }
                case TerrainWire.TILE -> accept(TerrainWire.readTile(in), data.length);
                default -> { }
            }
        } catch (IOException | RuntimeException exception) {
            warn(exception);
        }
    }

    private void accept(TerrainWire.Offer made) {
        if (!made.dimension().equals(dimension)) return;
        status = switch (made.status()) {
            case TerrainWire.OFFERED -> made.protocol() != TerrainWire.PROTOCOL
                ? "The server has another version of Amethyst."
                : made.minY() != store.minY || made.height() != store.worldHeight
                    ? "The server's world has another height." : null;
            case TerrainWire.OTHER_VERSION -> "The server has another version of Amethyst.";
            case TerrainWire.OTHER_BLOCKS -> "The server has other blocks than this game.";
            default -> "The server does not send this dimension.";
        };
        offer = status == null ? made : null;
        queue.clear();
        outstanding.clear();
        refresh.clear();
        biomes = new int[256];
        nextPlan = System.nanoTime();
        LOG.info("Distant terrain from the server: {}", status == null ? made.radius() + " chunks around you" : status);
    }

    private void accept(TerrainWire.Tile tile, int size) {
        var key = new VoxelLod.Key(tile.level(), tile.x(), tile.z());
        // Only what was asked for.
        if (offer == null || tile.session() != offer.session() || outstanding.remove(key) == null) return;
        bytes += size;
        refresh.put(key, System.nanoTime() + (!tile.unfinished() ? REFRESH_NANOS
            : tile.kind() == TerrainWire.NONE ? MISSING_NANOS : UNFINISHED_NANOS));
        if (tile.kind() == TerrainWire.NONE) {
            store.empty(tile.level(), tile.x(), tile.z());
        } else if (tile.kind() == TerrainWire.DATA) {
            tiles++;
            var numbers = biomes;
            UNPACKER.execute(() -> {
                try {
                    var voxels = TerrainWire.unpack(tile.data(), VoxelData.tileVolume(store.worldHeight, tile.level()));
                    adopt(voxels, numbers, Block.BLOCK_STATE_REGISTRY.size());
                    store.receive(new VoxelStore.Received(tile.level(), tile.x(), tile.z(), voxels, tile.hash()));
                } catch (IOException | RuntimeException exception) {
                    warn(exception);
                }
            });
        }
    }

    /** Swaps the server's biome numbers for this client's and refuses states the game does not have. */
    static void adopt(int[] voxels, int[] biomes, int states) throws IOException {
        int last = 0;
        int result = 0;
        for (int i = 0; i < voxels.length; i++) {
            int voxel = voxels[i];
            if (voxel != last) {
                last = voxel;
                int state = VoxelData.state(voxel);
                if (state == 0 || state == VoxelData.FILL_STATE) {
                    result = voxel;
                } else if (state >= states) {
                    throw new IOException("No block state " + state);
                } else {
                    result = voxel & ~0xff00 | biomes[VoxelData.biome(voxel)] << 8;
                }
            }
            voxels[i] = result;
        }
    }

    private synchronized void warn(Exception exception) {
        if (!warned) {
            warned = true;
            LOG.warn("Bad distant terrain from the server", exception);
        }
    }

    /** One line for the settings screen. */
    String status() {
        if (offer == null) {
            return status;
        }
        return String.format(Locale.ROOT, "Received %.1f MB%s.", bytes / 1048576.0,
            queue.isEmpty() && outstanding.isEmpty() ? "" : ", more on the way");
    }

    /** One line for the F3 screen, or null when no server sends terrain. */
    String debugLine() {
        return offer == null ? null : String.format(Locale.ROOT, "From server: %d tiles, %.1f MB, %d asked, %d to ask",
            tiles, bytes / 1048576.0, outstanding.size(), queue.size());
    }
}
