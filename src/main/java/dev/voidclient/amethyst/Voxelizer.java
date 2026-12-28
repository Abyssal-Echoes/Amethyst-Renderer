package dev.voidclient.amethyst;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Turns the block sections of one chunk column into voxels. Every block that can be seen is kept, from stone
 * to flowers. Water plants become water, so oceans keep their surface. Sky light and block light are worked
 * out from the blocks alone, so the result does not wait for the game's own light. Air the sky cannot reach
 * and ground that cannot be seen become {@link VoxelData#FILL}.
 */
final class Voxelizer {
    /**
     * Per state: stored state + 1 in the low 17 bits, then opacity, light dampening, emission, sky-down, leaves; 0 while
     * unknown. Plain ints: threads that race to fill an entry write the same value.
     */
    private static volatile int[] info = new int[0];
    static final int LEAVES = 1 << 28;

    private Voxelizer() {}

    static {
        VoxelData.opacity = Voxelizer::opacity;
    }

    /** Makes sure the downsampling rule uses block opacity. */
    static void install() {
        VoxelData.opacity = Voxelizer::opacity;
    }

    /** Replaces the per-state lookup in tests, which run without the game's block registry. */
    static IntUnaryOperator testInfo;

    /** Packs per-state facts the way {@link #compute} does, for tests. */
    static int pack(int stored, int opacity, int dampening, int emission, boolean skyDown) {
        return stored + 1 | opacity << 17 | dampening << 19 | emission << 23 | (skyDown ? 1 : 0) << 27;
    }

    private static int info(int id) {
        int[] table = info;
        if (id < table.length) {
            int known = table[id];
            if (known != 0) {
                return known;
            }
        }
        return slowInfo(id);
    }

    private static int slowInfo(int id) {
        var test = testInfo;
        if (test != null) {
            return test.applyAsInt(id);
        }
        int[] table = info;
        if (id >= table.length) {
            synchronized (Voxelizer.class) {
                table = info;
                if (id >= table.length) {
                    table = Arrays.copyOf(table, Math.max(id + 1, Block.BLOCK_STATE_REGISTRY.size()));
                    info = table;
                }
            }
        }
        int result = compute(Block.stateById(id), id);
        table[id] = result;
        return result;
    }

    private static int compute(BlockState state, int id) {
        int stored = classifyState(state, id);
        var storedState = stored == 0 ? null : Block.stateById(stored);
        int opacity = storedState == null ? 0 : opacityOf(storedState);
        int dampening = storedState == null ? 0 : Math.clamp(storedState.getLightDampening(), 0, 15);
        if (opacity == 3) {
            dampening = 15;
        }
        int emission = Math.clamp(state.getLightEmission(), 0, 15);
        boolean skyDown = storedState == null || storedState.propagatesSkylightDown();
        return pack(stored, opacity, dampening, emission, skyDown)
            | (storedState != null && storedState.is(BlockTags.LEAVES) ? LEAVES : 0);
    }

    static boolean leaves(int state) {
        return (info(state) & LEAVES) != 0;
    }

    private static int classifyState(BlockState state, int id) {
        if (state.isAir()) {
            return 0;
        }
        var fluid = state.getFluidState();
        if (!fluid.isEmpty()) {
            var block = state.getBlock();
            boolean plant = block instanceof LiquidBlock || block == Blocks.KELP || block == Blocks.KELP_PLANT
                || block == Blocks.SEAGRASS || block == Blocks.TALL_SEAGRASS || block == Blocks.BUBBLE_COLUMN;
            if (plant) {
                if (fluid.is(FluidTags.WATER)) {
                    return Block.getId(Blocks.WATER.defaultBlockState());
                }
                if (fluid.is(FluidTags.LAVA)) {
                    return Block.getId(Blocks.LAVA.defaultBlockState());
                }
            }
        }
        if (state.getRenderShape() == RenderShape.INVISIBLE) {
            return 0;
        }
        return id == VoxelData.FILL_STATE ? 0 : id;
    }

    private static int opacityOf(BlockState state) {
        if (state.canOcclude() && state.isSolidRender()) {
            return 3;
        }
        if (state.canOcclude() || state.isSolid() || state.is(BlockTags.LEAVES) || !state.getFluidState().isEmpty()
                || state.getLightDampening() > 0) {
            return 2;
        }
        return 1;
    }

    /** Returns the state id to store for a block, or 0 when nothing of it can be seen. */
    static int classify(BlockState state) {
        return (info(Block.getId(state)) & 0x1FFFF) - 1;
    }

    /** How much a stored state hides what is behind it, for {@link VoxelData#downsample}. */
    static int opacity(int state) {
        if (state == 0) {
            return 0;
        }
        if (state == VoxelData.FILL_STATE) {
            return 3;
        }
        return info(state) >> 17 & 3;
    }

    interface BiomeNumbers {
        int number(Holder<Biome> biome);
    }

    /** Memory of one thread that is used again for every chunk. */
    private static final class Scratch {
        byte[] emission = new byte[0];
        byte[] sky;
        byte[] block;
        int[] queue;
        boolean[] hidden;
        byte[] kinds;

        static Scratch of(int volume) {
            var scratch = SCRATCH.get();
            if (scratch.emission.length != volume) {
                scratch.emission = new byte[volume];
                scratch.sky = new byte[volume];
                scratch.block = new byte[volume];
                scratch.queue = new int[volume];
                scratch.hidden = new boolean[volume];
                scratch.kinds = new byte[volume];
            }
            return scratch;
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Columns that were stored, to be filled again: at hundreds of chunks a second, new ones made longer pauses. */
    private static final ConcurrentLinkedQueue<int[]> SPARE = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SPARES = new AtomicInteger();

    /** Takes back an array {@link #voxelize} made, which nothing may use from now on. */
    static void recycle(int[] voxels) {
        if (SPARES.incrementAndGet() <= 64) SPARE.add(voxels);
        else SPARES.decrementAndGet();
    }

    private static int[] blank(int length) {
        var spare = SPARE.poll();
        if (spare != null) {
            SPARES.decrementAndGet();
            if (spare.length == length) {
                Arrays.fill(spare, 0);
                return spare;
            }
        }
        return new int[length];
    }

    /**
     * Converts sections, lowest first, of a world {@code height} blocks tall with its sea {@code sea} blocks above
     * its floor. Missing sections are air.
     * Returns 16 by 16 by height voxels indexed {@code (y * 16 + z) * 16 + x}.
     */
    static int[] voxelize(LevelChunkSection[] sections, int height, int sea, BiomeNumbers biomes) {
        int layer = 256;
        var voxels = blank(layer * height);
        var emission = Scratch.of(voxels.length).emission;
        Arrays.fill(emission, (byte) 0);
        var known = new IdentityHashMap<Holder<Biome>, Integer>();
        var cellBiomes = new int[64];
        for (int s = 0; s < sections.length && s * 16 < height; s++) {
            var section = sections[s];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            for (int i = 0; i < 64; i++) {
                var biome = SectionBiomes.biome(section, i & 3, i >> 4, i >> 2 & 3);
                cellBiomes[i] = known.computeIfAbsent(biome, biomes::number);
            }
            BlockState last = null;
            int data = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        var blockState = section.getBlockState(x, y, z);
                        if (blockState.isAir()) {
                            continue;
                        }
                        if (blockState != last) {
                            last = blockState;
                            data = info(Block.getId(blockState));
                        }
                        int state = (data & 0x1FFFF) - 1;
                        int index = ((s * 16 + y) * 16 + z) * 16 + x;
                        emission[index] = (byte) (data >> 23 & 15);
                        if (state != 0) {
                            int biome = cellBiomes[(y >> 2) << 4 | (z >> 2) << 2 | x >> 2];
                            voxels[index] = VoxelData.value(state, biome, 0, 0);
                        }
                    }
                }
            }
        }
        light(voxels, emission, height, sea);
        hide(voxels, height);
        return voxels;
    }

    /** The light lost entering a voxel, at least 1; 16 when light cannot enter. */
    private static int cost(int voxel) {
        int state = VoxelData.state(voxel);
        if (state == 0) {
            return 1;
        }
        if (state == VoxelData.FILL_STATE) {
            return 16;
        }
        int data = info(state);
        int dampening = data >> 19 & 15;
        return dampening >= 15 ? 16 : Math.max(1, dampening);
    }

    /** In {@link #kinds}: light cannot pass, and light from the sky falls through without loss. Below them the cost. */
    private static final int OPAQUE = 32, DOWN = 64, COST = 31;

    /**
     * What light and hiding need to know of each voxel. Both ask many times about every one, and looking its state up
     * each time was half of the work of converting a chunk; neighboring voxels are mostly alike.
     */
    private static byte[] kinds(int[] voxels) {
        var kinds = Scratch.of(voxels.length).kinds;
        int last = 0;
        byte kind = 1 | DOWN;
        for (int i = 0; i < voxels.length; i++) {
            int state = voxels[i] >>> 16;
            if (state != last) {
                last = state;
                boolean down = state == 0 || state != VoxelData.FILL_STATE && (info(state) >> 27 & 1) != 0;
                kind = (byte) (cost(voxels[i]) | (state != 0 && opacity(state) == 3 ? OPAQUE : 0) | (down ? DOWN : 0));
            }
            kinds[i] = kind;
        }
        return kinds;
    }

    /** Sky light falls straight down without loss through clear blocks, then spreads; block light spreads. */
    static void light(int[] voxels, byte[] emission, int height, int sea) {
        var scratch = Scratch.of(voxels.length);
        var sky = scratch.sky;
        var queue = scratch.queue;
        var kinds = kinds(voxels);
        Arrays.fill(sky, (byte) 0);
        int tail = 0;
        for (int column = 0; column < 256; column++) {
            int level = 15;
            for (int y = height - 1; y >= 0; y--) {
                int i = y * 256 + column;
                int kind = kinds[i];
                if ((kind & OPAQUE) != 0) {
                    break;
                }
                if ((kind & DOWN) == 0) {
                    level -= kind & COST;
                }
                if (level <= 0) {
                    break;
                }
                sky[i] = (byte) level;
                queue[tail++] = i;
            }
        }
        flood(kinds, sky, queue, tail, height);
        openBelow(voxels, sky, height, sea);
        var block = scratch.block;
        Arrays.fill(block, (byte) 0);
        tail = 0;
        if (emission != null) {
            for (int i = 0; i < voxels.length; i++) {
                if (emission[i] > 0) {
                    block[i] = emission[i];
                    queue[tail++] = i;
                }
            }
        }
        flood(kinds, block, queue, tail, height);
        for (int i = 0; i < voxels.length; i++) {
            int voxel = voxels[i];
            if ((kinds[i] & OPAQUE) != 0) {
                continue;
            }
            // Air the sky cannot reach is a cave or a room: never seen from far away, even when lava lights it.
            if (!VoxelData.solid(voxel) && sky[i] == 0) {
                voxels[i] = VoxelData.FILL;
            } else {
                voxels[i] = voxel & ~255 | block[i] << 4 | sky[i];
            }
        }
    }

    /**
     * Gives the open air under a floating island the least light. An island covering a whole chunk leaves everything
     * below it without sky light, as in a cave, and filled like one it hung on a pillar standing in the sea. Such air
     * has many layers above the sea without a single block; caves that tall and wide lie deeper.
     */
    private static void openBelow(int[] voxels, byte[] sky, int height, int sea) {
        int run = 0;
        for (int y = height - 1; y >= Math.max(0, sea); y--) {
            boolean empty = true;
            for (int i = y * 256; i < (y + 1) * 256 && empty; i++) empty = !VoxelData.solid(voxels[i]);
            run = empty ? run + 1 : 0;
            if (run != 16) continue;
            // Along every column up to the island and down to what lies below it.
            for (int column = 0; column < 256; column++) {
                for (int i = y * 256 + column; i < voxels.length && !VoxelData.solid(voxels[i]) && sky[i] == 0; i += 256) {
                    sky[i] = 1;
                }
                for (int i = (y - 1) * 256 + column; i >= 0 && !VoxelData.solid(voxels[i]) && sky[i] == 0; i -= 256) {
                    sky[i] = 1;
                }
            }
        }
    }

    /** Spreads light outward from the queued voxels, losing each voxel's cost per step. */
    private static void flood(byte[] kinds, byte[] light, int[] queue, int tail, int height) {
        int head = 0;
        while (head < tail) {
            int i = queue[head++];
            int level = light[i];
            if (level <= 1) {
                continue;
            }
            int x = i & 15;
            int z = i >> 4 & 15;
            int y = i >> 8;
            if (x > 0) tail = spread(kinds, light, queue, tail, i - 1, level);
            if (x < 15) tail = spread(kinds, light, queue, tail, i + 1, level);
            if (z > 0) tail = spread(kinds, light, queue, tail, i - 16, level);
            if (z < 15) tail = spread(kinds, light, queue, tail, i + 16, level);
            if (y > 0) tail = spread(kinds, light, queue, tail, i - 256, level);
            if (y < height - 1) tail = spread(kinds, light, queue, tail, i + 256, level);
        }
    }

    private static int spread(byte[] kinds, byte[] light, int[] queue, int tail, int i, int level) {
        int next = level - (kinds[i] & COST);
        if (next > light[i]) {
            light[i] = (byte) next;
            if (tail < queue.length) {
                queue[tail++] = i;
            }
        }
        return tail;
    }

    /**
     * Replaces opaque blocks that have opaque blocks on all six sides with fill. Beside the chunk border, only
     * blocks clearly underground are replaced, because the neighbor is not known.
     */
    static void hide(int[] voxels, int height) {
        int lowestTop = height;
        for (int column = 0; column < 256; column++) {
            int top = -1;
            for (int y = height - 1; y >= 0; y--) {
                if (VoxelData.solid(voxels[y * 256 + column])) {
                    top = y;
                    break;
                }
            }
            lowestTop = Math.min(lowestTop, top);
        }
        int safeBorder = lowestTop - 2;
        var kinds = kinds(voxels);
        var hidden = Scratch.of(voxels.length).hidden;
        Arrays.fill(hidden, false);
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int i = (y * 16 + z) * 16 + x;
                    if ((kinds[i] & OPAQUE) == 0 || voxels[i] == VoxelData.FILL) {
                        continue;
                    }
                    boolean border = x == 0 || x == 15 || z == 0 || z == 15;
                    if (border && y >= safeBorder) {
                        continue;
                    }
                    if (y == height - 1 || !opaqueAt(kinds, i + 256) || y > 0 && !opaqueAt(kinds, i - 256)) {
                        continue;
                    }
                    if ((x == 0 || opaqueAt(kinds, i - 1)) && (x == 15 || opaqueAt(kinds, i + 1))
                            && (z == 0 || opaqueAt(kinds, i - 16)) && (z == 15 || opaqueAt(kinds, i + 16))) {
                        hidden[i] = true;
                    }
                }
            }
        }
        for (int i = 0; i < voxels.length; i++) {
            if (hidden[i]) {
                voxels[i] = VoxelData.FILL;
            }
        }
    }

    private static boolean opaqueAt(byte[] kinds, int i) {
        return (kinds[i] & OPAQUE) != 0;
    }
}
