package dev.voidclient.amethyst;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.voidclient.amethyst.mixin.SpriteContentsAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicIntegerArray;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.LoggerFactory;

/**
 * How each block looks from far away. Every block model is drawn in software from each of the six directions
 * into a 16 by 16 tile of color and depth, the way a camera far away would see it. A slab's top lands half a
 * block down, a flower becomes its silhouette, a fence keeps its posts, and a grass block keeps its tinted
 * overlay. Tiles with the same pixels are shared, and they live in one texture with their own mipmaps.
 *
 * <p>Models are made on demand from the mesher threads; tiles are uploaded on the render thread.
 */
final class LodModels {
    static final int ATLAS = 2048;
    static final int TILE = 16;
    static final int PER_ROW = ATLAS / TILE;
    static final int MIPS = 5;
    static final int MAX_TILES = PER_ROW * PER_ROW;

    static final int EMPTY = 1;
    static final int FULL = 2;
    static final int CUTOUT = 4;
    static final int TINT_FULL = 8;
    static final int TINT_PARTIAL = 16;
    /** Mostly covered, like leaves: from far away it hides what is behind it. */
    static final int DENSE = 32;

    static final int NONE = 0;
    static final int GRASS = 1;
    static final int FOLIAGE = 2;
    static final int WATER = 3;
    static final int CONSTANT = 4;

    /** Alpha of a covered pixel in a tile, one for tinted pixels and one for the rest. */
    private static final int TINTED_ALPHA = 255;
    private static final int PLAIN_ALPHA = 250;

    /**
     * One block's look: per face, in {@link Direction#get3DDataValue()} order, its tile, how many sixteenths
     * it lies inside the block, and its flags.
     */
    record Model(int[] tiles, int[] depths, int[] flags, int tint, int color, boolean translucent, boolean selfCull,
            int emission, int material, int canonical) {
        boolean empty(int face) {
            return (flags[face] & EMPTY) != 0;
        }

        boolean full(int face) {
            return (flags[face] & FULL) != 0;
        }

        /** Whether the face hides a face pressed against it, at the distances the distant terrain is seen. */
        boolean hides(int face) {
            return (flags[face] & (FULL | DENSE)) != 0;
        }
    }

    private record Pending(int generation, int index, int[] pixels) {}

    private record PixelKey(int[] pixels, int hash) {
        PixelKey(int[] pixels) {
            this(pixels, Arrays.hashCode(pixels));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PixelKey key && key.hash == hash && Arrays.equals(key.pixels, pixels);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    /** Models by state id; FILL_STATE is the last entry. Replaced, not cleared, when looks change. */
    private static volatile Model[] models = new Model[VoxelData.FILL_STATE + 1];
    /** States that look alike share one id, so leaves of any distance merge and cull each other. */
    private static final HashMap<List<Object>, Integer> LOOKS = new HashMap<>();
    private static final HashMap<PixelKey, Integer> TILES = new HashMap<>();
    private static final ConcurrentLinkedQueue<Pending> PENDING = new ConcurrentLinkedQueue<>();
    private static volatile int generation = 1;
    private static int nextTile;
    /** The average color of each tile. */
    private static final AtomicIntegerArray MEANS =
        new AtomicIntegerArray(MAX_TILES);
    private static boolean fullWarned;
    private static GpuTexture texture;
    private static GpuTextureView view;
    private static int textureGeneration;

    private LodModels() {}

    /** Changes whenever the looks do, so meshes are rebuilt with new tiles. */
    static int generation() {
        return generation;
    }

    static synchronized void reset() {
        models = new Model[VoxelData.FILL_STATE + 1];
        LOOKS.clear();
        TILES.clear();
        PENDING.clear();
        nextTile = 0;
        generation++;
    }

    static Model model(int stateId) {
        var table = models;
        var known = table[stateId];
        if (known != null) {
            return known;
        }
        return bakeModel(table, stateId);
    }

    private static Model bakeModel(Model[] table, int stateId) {
        int owner = generation;
        Model model;
        try {
            var state = stateId == VoxelData.FILL_STATE ? Blocks.STONE.defaultBlockState() : Block.stateById(stateId);
            model = bake(state);
        } catch (RuntimeException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").debug("No distant look for state {}", stateId, exception);
            model = bake(Blocks.STONE.defaultBlockState());
        }
        model = canonical(stateId, model);
        if (owner == generation) {
            table[stateId] = model;
        }
        return model;
    }

    private static synchronized Model canonical(int stateId, Model model) {
        var look = List.<Object>of(List.of(Arrays.stream(model.tiles).boxed().toArray()),
            List.of(Arrays.stream(model.depths).boxed().toArray()),
            List.of(Arrays.stream(model.flags).boxed().toArray()), model.tint, model.color,
            model.translucent, model.selfCull, model.material);
        int canonical = LOOKS.computeIfAbsent(look, key -> stateId);
        return new Model(model.tiles, model.depths, model.flags, model.tint, model.color, model.translucent,
            model.selfCull, model.emission, model.material, canonical);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Baking

    /**
     * The side of a grass block with the grass that grows in front of it, for land whose plants are not known. From
     * afar a slope is mostly such sides; without the plants it is far browner than the real one.
     */
    static int overgrownSide() {
        int face = Direction.NORTH.get3DDataValue();
        var pixels = new int[TILE * TILE];
        var depth = new float[TILE * TILE];
        for (var state : new BlockState[] {Blocks.GRASS_BLOCK.defaultBlockState(), Blocks.SHORT_GRASS.defaultBlockState()}) {
            var color = new int[TILE * TILE];
            var tinted = new boolean[TILE * TILE];
            Arrays.fill(depth, Float.MAX_VALUE);
            for (var quad : quads(state)) rasterize(quad, face, color, depth, tinted, false);
            for (int i = 0; i < pixels.length; i++) {
                if (depth[i] == Float.MAX_VALUE) continue;
                pixels[i] = (tinted[i] ? TINTED_ALPHA : PLAIN_ALPHA) << 24 | color[i] & 0xffffff;
            }
        }
        return tile(pixels);
    }

    private static ArrayList<BakedQuad> quads(BlockState state) {
        var parts = new ArrayList<BlockStateModelPart>();
        Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state)
            .collectParts(RandomSource.create(42L), parts);
        var quads = new ArrayList<BakedQuad>();
        for (var part : parts) {
            for (var direction : Direction.values()) {
                quads.addAll(part.getQuads(direction));
            }
            quads.addAll(part.getQuads(null));
        }
        return quads;
    }

    private static Model bake(BlockState state) {
        var models = Minecraft.getInstance().getModelManager();
        if (state.getBlock() == Blocks.WATER || state.getBlock() == Blocks.LAVA) {
            boolean water = state.getBlock() == Blocks.WATER;
            var sprite = models.getFluidStateModelSet().get(state.getFluidState()).stillMaterial().sprite();
            var tiles = new int[6];
            var depths = new int[6];
            var flags = new int[6];
            for (int face = 0; face < 6; face++) {
                var pixels = new int[TILE * TILE];
                for (int i = 0; i < pixels.length; i++) {
                    int argb = texel(sprite, (i % TILE + 0.5F) / TILE, (i / TILE + 0.5F) / TILE);
                    pixels[i] = water ? Math.max(1, argb >>> 24) << 24 | argb & 0xffffff
                        : TINTED_ALPHA << 24 | argb & 0xffffff;
                }
                tiles[face] = tile(pixels);
                depths[face] = face == 1 ? 2 : 0;
                flags[face] = water ? TINT_FULL : FULL;
            }
            return new Model(tiles, depths, flags, water ? WATER : NONE, 0xffffff, water, true, water ? 0 : 15, water ? DistantMaterial.WATER : DistantMaterial.LAVA, 0);
        }
        var quads = quads(state);
        boolean translucent = false;
        int tintIndex = -1;
        for (var quad : quads) {
            translucent |= quad.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT;
            if (tintIndex < 0 && quad.materialInfo().tintIndex() >= 0) {
                tintIndex = quad.materialInfo().tintIndex();
            }
        }
        // Leaves share a model whose faces ask for a tint, but the game has none for cherry, azalea and other leaves
        // with a color of their own. Tinted like oak, distant cherry trees were yellow.
        if (tintIndex >= 0 && Minecraft.getInstance().getBlockColors().getTintSource(state, tintIndex) == null) {
            tintIndex = -1;
        }
        var tiles = new int[6];
        var depths = new int[6];
        var flags = new int[6];
        var color = new int[TILE * TILE];
        var depth = new float[TILE * TILE];
        var tinted = new boolean[TILE * TILE];
        for (int face = 0; face < 6; face++) {
            Arrays.fill(color, 0);
            Arrays.fill(depth, Float.MAX_VALUE);
            Arrays.fill(tinted, false);
            for (var quad : quads) {
                rasterize(quad, face, color, depth, tinted, translucent);
            }
            int covered = 0;
            int tintedCount = 0;
            float nearest = Float.MAX_VALUE;
            float farthest = 0;
            boolean opaque = true;
            for (int i = 0; i < color.length; i++) {
                if (depth[i] == Float.MAX_VALUE) {
                    continue;
                }
                covered++;
                nearest = Math.min(nearest, depth[i]);
                farthest = Math.max(farthest, depth[i]);
                opaque &= color[i] >>> 24 == 255;
                if (tinted[i]) {
                    tintedCount++;
                }
            }
            if (covered == 0) {
                tiles[face] = -1;
                flags[face] = EMPTY;
                continue;
            }
            var pixels = new int[TILE * TILE];
            for (int i = 0; i < pixels.length; i++) {
                if (depth[i] == Float.MAX_VALUE) {
                    continue;
                }
                int alpha = translucent ? Math.max(1, color[i] >>> 24) : tinted[i] ? TINTED_ALPHA : PLAIN_ALPHA;
                pixels[i] = alpha << 24 | color[i] & 0xffffff;
            }
            if (!translucent && covered < TILE * TILE && covered * 2 >= TILE * TILE && state.is(BlockTags.LEAVES)) {
                backLeaves(pixels);
            }
            tiles[face] = tile(pixels);
            depths[face] = Math.clamp((int) Math.floor(nearest * 16.0F + 0.001F), 0, 15);
            int flag = 0;
            if (covered == TILE * TILE && farthest < 1.0F / 16.0F && !translucent && opaque) {
                flag |= FULL;
            }
            if (covered < TILE * TILE) {
                flag |= CUTOUT;
            }
            if ((flag & FULL) == 0 && !translucent && covered * 2 >= TILE * TILE && nearest < 1.0F / 16.0F
                    && farthest < 1.0F / 16.0F) {
                flag |= DENSE;
            }
            if (tintIndex >= 0 && tintedCount == covered) {
                flag |= TINT_FULL;
            } else if (tintIndex >= 0 && tintedCount > 0) {
                flag |= TINT_PARTIAL;
            }
            flags[face] = flag;
        }
        boolean selfCull = state.is(BlockTags.LEAVES) || state.skipRendering(state, Direction.NORTH);
        return new Model(tiles, depths, flags, tintKind(state, tintIndex), constant(state, tintIndex), translucent,
            selfCull, state.getLightEmission(), DistantMaterial.block(state), 0);
    }

    /**
     * Draws one quad as seen from outside the block looking against {@code face}, keeping the nearest pixel.
     * Tile axes: x and z for up and down, x and downward y for north and south, z and downward y for west and
     * east. The vertex shader maps faces the same way.
     */
    private static void rasterize(BakedQuad quad, int face, int[] color, float[] depth, boolean[] tinted,
            boolean translucent) {
        var sprite = quad.materialInfo().sprite();
        boolean tint = quad.materialInfo().tintIndex() >= 0;
        float[] sx = new float[4];
        float[] sy = new float[4];
        float[] sd = new float[4];
        float[] su = new float[4];
        float[] sv = new float[4];
        float du = sprite.getU1() - sprite.getU0();
        float dv = sprite.getV1() - sprite.getV0();
        if (du == 0 || dv == 0) {
            return;
        }
        for (int i = 0; i < 4; i++) {
            var p = quad.position(i);
            float x = p.x();
            float y = p.y();
            float z = p.z();
            switch (face) {
                case 0 -> { sx[i] = x; sy[i] = z; sd[i] = y; }
                case 1 -> { sx[i] = x; sy[i] = z; sd[i] = 1 - y; }
                case 2 -> { sx[i] = x; sy[i] = 1 - y; sd[i] = z; }
                case 3 -> { sx[i] = x; sy[i] = 1 - y; sd[i] = 1 - z; }
                case 4 -> { sx[i] = z; sy[i] = 1 - y; sd[i] = x; }
                default -> { sx[i] = z; sy[i] = 1 - y; sd[i] = 1 - x; }
            }
            sx[i] *= TILE;
            sy[i] *= TILE;
            long uv = quad.packedUV(i);
            su[i] = (UVPair.unpackU(uv) - sprite.getU0()) / du;
            sv[i] = (UVPair.unpackV(uv) - sprite.getV0()) / dv;
        }
        triangle(sprite, tint, translucent, sx, sy, sd, su, sv, 0, 1, 2, color, depth, tinted);
        triangle(sprite, tint, translucent, sx, sy, sd, su, sv, 0, 2, 3, color, depth, tinted);
    }

    private static void triangle(TextureAtlasSprite sprite, boolean tint, boolean translucent, float[] sx, float[] sy,
            float[] sd, float[] su, float[] sv, int a, int b, int c, int[] color, float[] depth, boolean[] tinted) {
        float area = (sx[b] - sx[a]) * (sy[c] - sy[a]) - (sx[c] - sx[a]) * (sy[b] - sy[a]);
        if (Math.abs(area) < 1.0e-4F) {
            return;
        }
        int minX = Math.max(0, (int) Math.floor(Math.min(sx[a], Math.min(sx[b], sx[c]))));
        int maxX = Math.min(TILE - 1, (int) Math.ceil(Math.max(sx[a], Math.max(sx[b], sx[c]))));
        int minY = Math.max(0, (int) Math.floor(Math.min(sy[a], Math.min(sy[b], sy[c]))));
        int maxY = Math.min(TILE - 1, (int) Math.ceil(Math.max(sy[a], Math.max(sy[b], sy[c]))));
        for (int py = minY; py <= maxY; py++) {
            for (int px = minX; px <= maxX; px++) {
                float x = px + 0.5F;
                float y = py + 0.5F;
                float wa = ((sx[b] - x) * (sy[c] - y) - (sx[c] - x) * (sy[b] - y)) / area;
                float wb = ((sx[c] - x) * (sy[a] - y) - (sx[a] - x) * (sy[c] - y)) / area;
                float wc = 1.0F - wa - wb;
                if (wa < -1.0e-4F || wb < -1.0e-4F || wc < -1.0e-4F) {
                    continue;
                }
                float d = wa * sd[a] + wb * sd[b] + wc * sd[c];
                int i = py * TILE + px;
                if (d > depth[i] + 1.0e-4F) {
                    continue;
                }
                float u = wa * su[a] + wb * su[b] + wc * su[c];
                float v = wa * sv[a] + wb * sv[b] + wc * sv[c];
                int argb = texel(sprite, u, v);
                int alpha = argb >>> 24;
                if (alpha < (translucent ? 1 : 26)) {
                    continue;
                }
                depth[i] = d;
                color[i] = argb;
                tinted[i] = tint;
            }
        }
    }

    /** The sprite's color at a point from 0 to 1 across it, from its first animation frame, as ARGB. */
    private static int texel(TextureAtlasSprite sprite, float u, float v) {
        var contents = sprite.contents();
        NativeImage image = ((SpriteContentsAccessor) contents).amethyst$originalImage();
        int width = contents.width();
        int height = contents.height();
        int x = Math.clamp((int) Math.floor(u * width), 0, width - 1);
        int y = Math.clamp((int) Math.floor(v * height), 0, height - 1);
        if (image == null || x >= image.getWidth() || y >= image.getHeight()) {
            return 0xff808080;
        }
        return image.getPixel(x, y);
    }

    // Dense crowns have no interior faces. Bake a darker, offset copy of the same leaves behind
    // their gaps so neither the native depth pass nor a pack sees bright sky through a whole forest.
    static void backLeaves(int[] pixels) {
        int[] front = pixels.clone();
        for (int i = 0; i < front.length; i++) {
            if (front[i] != 0) continue;
            int j = i;
            do {
                j = (j + 5 * TILE + 7) & (TILE * TILE - 1);
            } while (front[j] == 0 && j != i);
            pixels[i] = Colors.shade(front[j], 145);
        }
    }

    /** The average color of the top of a block, for land so far away that a block is much smaller than a pixel. */
    static int mean(Block block) {
        return MEANS.get(Math.max(0, model(Block.getId(block.defaultBlockState())).tiles()[Direction.UP.get3DDataValue()]));
    }

    private static int mean(int[] pixels) {
        long r = 0, g = 0, b = 0, count = 0;
        for (int pixel : pixels) {
            if (pixel >>> 24 == 0) continue;
            r += pixel >> 16 & 255;
            g += pixel >> 8 & 255;
            b += pixel & 255;
            count++;
        }
        return count == 0 ? 0 : (int) (r / count << 16 | g / count << 8 | b / count);
    }

    private static synchronized int tile(int[] pixels) {
        var key = new PixelKey(pixels);
        var known = TILES.get(key);
        if (known != null) {
            return known;
        }
        if (nextTile >= MAX_TILES) {
            if (!fullWarned) {
                fullWarned = true;
                LoggerFactory.getLogger("Amethyst Renderer").warn("The distant terrain texture is full");
            }
            return 0;
        }
        int index = nextTile++;
        MEANS.set(index, mean(pixels));
        TILES.put(key, index);
        PENDING.add(new Pending(generation, index, pixels));
        return index;
    }

    // ---------------------------------------------------------------------------------------------------------
    // GPU texture

    /** The texture with every tile, created on first use. Render thread only. */
    static GpuTextureView view() {
        ensureTexture();
        return view;
    }

    private static void ensureTexture() {
        if (texture == null) {
            var device = RenderSystem.getDevice();
            texture = device.createTexture(() -> "Amethyst distant blocks", GpuTexture.USAGE_TEXTURE_BINDING
                | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM, ATLAS, ATLAS, 1, MIPS);
            view = device.createTextureView(texture);
            textureGeneration = generation;
        }
    }

    /** Uploads tiles baked since the last call. Render thread only. */
    static void upload() {
        if (PENDING.isEmpty()) {
            return;
        }
        ensureTexture();
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        var images = new NativeImage[MIPS];
        try {
            for (int level = 0; level < MIPS; level++) {
                int size = TILE >> level;
                images[level] = new NativeImage(size, size, false);
            }
            Pending pending;
            int uploaded = 0;
            while (uploaded < 2048 && (pending = PENDING.poll()) != null) {
                if (pending.generation != generation) {
                    continue;
                }
                int tileX = pending.index % PER_ROW * TILE;
                int tileY = pending.index / PER_ROW * TILE;
                int[] level = pending.pixels;
                for (int mip = 0; mip < MIPS; mip++) {
                    int size = TILE >> mip;
                    for (int y = 0; y < size; y++) {
                        for (int x = 0; x < size; x++) {
                            images[mip].setPixel(x, y, level[y * size + x]);
                        }
                    }
                    GameTextures.write(encoder, texture, images[mip], mip, tileX >> mip, tileY >> mip);
                    if (mip + 1 < MIPS) {
                        level = shrink(level, size);
                    }
                }
                uploaded++;
            }
        } finally {
            for (var image : images) {
                if (image != null) {
                    image.close();
                }
            }
        }
    }

    /**
     * Halves a tile. Color is the average of covered pixels only, so holes do not darken it; alpha is the share
     * of covered pixels, and for translucent tiles the average alpha.
     */
    static int[] shrink(int[] pixels, int size) {
        int half = size / 2;
        var out = new int[half * half];
        for (int y = 0; y < half; y++) {
            for (int x = 0; x < half; x++) {
                int red = 0;
                int green = 0;
                int blue = 0;
                int alpha = 0;
                int count = 0;
                for (int i = 0; i < 4; i++) {
                    int argb = pixels[(2 * y + (i >> 1)) * size + 2 * x + (i & 1)];
                    int a = argb >>> 24;
                    alpha += a;
                    if (a > 0) {
                        red += argb >> 16 & 255;
                        green += argb >> 8 & 255;
                        blue += argb & 255;
                        count++;
                    }
                }
                if (count > 0) {
                    out[y * half + x] = (alpha / 4) << 24 | (red / count) << 16 | (green / count) << 8 | blue / count;
                }
            }
        }
        return out;
    }

    static void close() {
        if (texture != null) {
            view.close();
            texture.close();
            texture = null;
            view = null;
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Tints

    private static int tintKind(BlockState state, int tintIndex) {
        if (tintIndex < 0) {
            return NONE;
        }
        var block = state.getBlock();
        if (block == Blocks.GRASS_BLOCK || block == Blocks.SHORT_GRASS || block == Blocks.TALL_GRASS
                || block == Blocks.FERN || block == Blocks.LARGE_FERN || block == Blocks.SUGAR_CANE
                || block == Blocks.BUSH) {
            return GRASS;
        }
        if (block == Blocks.BIRCH_LEAVES || block == Blocks.SPRUCE_LEAVES) {
            return CONSTANT;
        }
        if (state.is(BlockTags.LEAVES) || block == Blocks.VINE) {
            return FOLIAGE;
        }
        return CONSTANT;
    }

    private static int constant(BlockState state, int tintIndex) {
        if (tintIndex < 0) {
            return 0xffffff;
        }
        if (state.getBlock() == Blocks.BIRCH_LEAVES) {
            return FoliageColor.FOLIAGE_BIRCH & 0xffffff;
        }
        if (state.getBlock() == Blocks.SPRUCE_LEAVES) {
            return FoliageColor.FOLIAGE_EVERGREEN & 0xffffff;
        }
        try {
            var source = Minecraft.getInstance().getBlockColors().getTintSource(state, tintIndex);
            return source == null ? 0xffffff : source.color(state) & 0xffffff;
        } catch (RuntimeException exception) {
            return 0xffffff;
        }
    }

    /** Whether the tint of this model changes with the biome. */
    static boolean biomeTinted(Model model) {
        return model.tint == GRASS || model.tint == FOLIAGE || model.tint == WATER;
    }

    /** The tint color of a model in a biome, as 0xRRGGBB. */
    static int tintColor(Model model, Biome biome, double x, double z) {
        return switch (model.tint) {
            case GRASS -> biome == null ? 0x91bd59 : biome.getGrassColor(x, z) & 0xffffff;
            case FOLIAGE -> biome == null ? FoliageColor.FOLIAGE_DEFAULT & 0xffffff : biome.getFoliageColor() & 0xffffff;
            case WATER -> biome == null ? 0x3f76e4 : biome.getWaterColor() & 0xffffff;
            case CONSTANT -> model.color;
            default -> 0xffffff;
        };
    }
}
