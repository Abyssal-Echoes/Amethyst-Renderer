package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;

/**
 * Remembers the game's draws of this frame that a shader pack draws again with its own programs: entities, block
 * entities, dropped and held items, particles, the sun and moon, beacon beams, the enchantment glint and glowing
 * eyes. Every entity, block entity and item goes through {@link PreparedRenderType}; the sky and particles are
 * recorded where the game draws them. Each draw carries the numbers packs read as {@code entityId},
 * {@code blockEntityId} and {@code renderStage}. Render thread only.
 */
public final class EntityDraws {
    enum Kind {
        OPAQUE, TRANSLUCENT, COPLANAR_MARKING, WEATHER, PARTICLE, PARTICLE_TRANSLUCENT, CELESTIAL, BEACON, BEACON_TRANSLUCENT, GLINT,
        GLINT_SHARED, EYES, BLOCK, CLOUDS, DAMAGED, LINES
    }

    enum OitDraw { NONE, PREPARATION, COLOR }

    /** OIT draws one surface three times into vanilla's private buffers. Only a
     * known translucent type the pack can actually replay belongs to the pack. */
    static boolean replacesOit(Kind kind, Set<Kind> replacements) {
        return (kind == Kind.TRANSLUCENT || kind == Kind.BEACON_TRANSLUCENT) && replacements.contains(kind);
    }

    /** Iris's render stage numbers, which packs compare {@code renderStage} with. */
    static final int STAGE_SUN = 4;
    static final int STAGE_MOON = 5;
    static final int STAGE_CUSTOM_SKY = 3;
    static final int STAGE_ENTITIES = 11;
    static final int STAGE_BLOCK_ENTITIES = 12;
    static final int STAGE_DESTROY = 13;
    static final int STAGE_OUTLINE = 14;
    static final int STAGE_HAND_SOLID = 16;
    static final int STAGE_PARTICLES = 19;
    static final int STAGE_CLOUDS = 20;
    static final int STAGE_RAIN_SNOW = 21;
    static final int STAGE_HAND_TRANSLUCENT = 23;

    /**
     * One draw. {@code entityId}, {@code blockEntityId} and {@code itemId} are the pack's numbers, or -1;
     * {@code stage} is the render stage. With {@code shared} the game draws the enchantment glint in the same draw, so
     * the texture matrix moves the glint and not the draw's own texture.
     */
    record Draw(Kind kind, GpuBufferSlice transforms, GpuBufferSlice projection, GpuTextureView texture,
            GpuSampler sampler, GpuBuffer vertices, GpuBuffer indices, IndexType indexType, int indexCount,
            int firstIndex, int baseVertex, int entityId, int blockEntityId, int itemId, int stage, boolean shared) {
        Draw(Kind kind, GpuBufferSlice transforms, GpuBufferSlice projection, GpuTextureView texture,
                GpuSampler sampler, GpuBuffer vertices, GpuBuffer indices, IndexType indexType, int indexCount,
                int firstIndex, int baseVertex, int entityId, int blockEntityId, int itemId, int stage) {
            this(kind, transforms, projection, texture, sampler, vertices, indices, indexType, indexCount, firstIndex,
                baseVertex, entityId, blockEntityId, itemId, stage, false);
        }
    }

    static final List<Draw> LEVEL = new ArrayList<>();
    static final List<Draw> HAND = new ArrayList<>();
    /** The player drawn for the shadow map alone: none of these draws reach the screen. */
    static final List<Draw> BODY = new ArrayList<>();
    private static List<Draw> target;
    /** Which kinds the active pack draws itself, so the game skips its own see-through ones. */
    private static Set<Kind> replaced = Set.of();
    /** The pack's entity.properties and block.properties numbers by name, such as zombie or chest. */
    private static Map<String, Integer> entityIds = Map.of();
    private static Map<String, Integer> blockIds = Map.of();
    /** Which blocks draw see-through, found from their models; cleared when packs or resources load. */
    private static final Map<Block, Boolean> TRANSLUCENT_BLOCKS = new IdentityHashMap<>();
    private static final Map<GpuTextureView, int[]> IDENTIFIED = new IdentityHashMap<>();
    private static final Set<GpuTextureView> MARKINGS = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private static int celestialStage = STAGE_SUN;

    private EntityDraws() {}

    /**
     * A draw of the game's that a pack has no program for, such as name tags, leads, lightning, breaking cracks and
     * block outlines: the pack's finished image would cover it, so it is held back and drawn over that image.
     */
    record Overlay(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info, RenderPipeline pipeline,
            GpuBufferSlice projection) {}

    static final List<Overlay> OVERLAYS = new ArrayList<>();
    /** The same for the hand, drawn in the hand's own depth. */
    static final List<Overlay> HAND_OVERLAYS = new ArrayList<>();
    private static boolean holdOverlays;

    /** Starts holding back this frame's overlay draws, or with false draws them as the game does. */
    static void holdOverlays(boolean hold) {
        OVERLAYS.clear();
        HAND_OVERLAYS.clear();
        holdOverlays = hold;
    }

    /** Draws held-back draws into the open pass, with the projection each was made with, and forgets them. */
    static void drawOverlays(RenderPass pass, List<Overlay> overlays) {
        for (var overlay : overlays) {
            var info = overlay.info();
            var pipeline = GamePipelines.compiled(overlay.pipeline(), pass);
            if (pipeline == null) {
                continue;
            }
            pass.setPipeline(pipeline);
            GamePipelines.scissor(pass, overlay.type());
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("Projection", overlay.projection());
            pass.setUniform("DynamicTransforms", overlay.type().dynamicTransforms());
            pass.setVertexBuffer(0, info.vertexBuffer().slice());
            for (var texture : overlay.type().textures()) {
                GamePipelines.texture(pass, texture.name(), texture.textureView(), texture.sampler());
            }
            pass.setIndexBuffer(info.indexBuffer(), info.indexType());
            pass.drawIndexed(info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
        }
        pass.disableScissor();
        overlays.clear();
    }

    /**
     * Whether solid particles are drawn after the water, and so are not in the depth. Packs that ask for this order
     * (particles.ordering) trace reflections through the depth: under water, every speck floating there left a thin
     * line on the surface above it.
     */
    static boolean lateParticles;

    public static boolean solidParticlesLate() {
        return lateParticles;
    }

    static void begin(List<Draw> list) {
        list.clear();
        target = list;
    }

    static void stop() {
        target = null;
    }

    /** Sets what the active pack draws itself and its numbers for entities and blocks. */
    static void configure(Set<Kind> kinds, Map<String, Integer> entities, Map<String, Integer> blocks) {
        replaced = kinds;
        entityIds = entities;
        blockIds = blocks;
        TRANSLUCENT_BLOCKS.clear();
        IDENTIFIED.clear();
        MARKINGS.clear();
    }

    /** Called before the game draws the sun or the moon. */
    public static void celestialStage(int stage) {
        celestialStage = stage;
    }

    /**
     * Called before the game draws rain or snow; returns whether the game should skip it, as the pack draws it.
     */
    public static boolean recordWeather(GpuTextureView texture, GpuSampler sampler, GpuBuffer vertices, int first,
            int count) {
        var list = target;
        if (list != LEVEL || !replaced.contains(Kind.WEATHER) || vertices == null || count <= 0) {
            return false;
        }
        var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        var transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy());
        list.add(new Draw(Kind.WEATHER, transforms, RenderSystem.getProjectionMatrixBuffer(), texture, sampler, vertices,
            indices.getBuffer((first + count) * 6), indices.type(), count * 6, first * 6, 0, -1, -1, -1, STAGE_RAIN_SNOW));
        return true;
    }

    /** The game's cloud settings and faces for this frame's cloud draw, which the pack's cloud program reads. */
    static GpuBuffer cloudInfo;
    static GpuBuffer cloudFaces;

    /**
     * Called before the game draws its clouds; returns whether the game should skip them, as the pack's
     * gbuffers_clouds draws them. Clouds have no vertices: each face is read from the face buffer by vertex number.
     */
    public static boolean recordClouds(GpuBuffer info, GpuBuffer faces, int quads) {
        var list = target;
        if (list != LEVEL || !replaced.contains(Kind.CLOUDS) || info == null || faces == null) {
            return false;
        }
        if (quads > 0) {
            var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            var transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy());
            cloudInfo = info;
            cloudFaces = faces;
            list.add(new Draw(Kind.CLOUDS, transforms, RenderSystem.getProjectionMatrixBuffer(), null, null, null,
                indices.getBuffer(quads * 6), indices.type(), quads * 6, 0, 0, -1, -1, -1, STAGE_CLOUDS));
        }
        return true;
    }

    /** Called before the game draws the sun, the moon or the End flash. */
    public static boolean recordCelestial(GpuBufferSlice transforms, GpuBuffer vertices, GpuBuffer indices,
            IndexType indexType, int baseVertex, GpuTextureView texture, GpuSampler sampler) {
        var list = target;
        if (list != LEVEL || !replaced.contains(Kind.CELESTIAL) || vertices == null) {
            return false;
        }
        list.add(new Draw(Kind.CELESTIAL, transforms, RenderSystem.getProjectionMatrixBuffer(), texture, sampler,
            vertices, indices, indexType, 6, 0, baseVertex, -1, -1, -1, celestialStage));
        // The pack's gbuffers_skytextured draws it instead, as in Iris.
        return true;
    }

    /**
     * Called before the game draws one layer of particles; returns whether the game should skip it, which it does
     * for see-through particles the pack draws itself.
     */
    public static boolean recordParticles(boolean translucent, GpuBufferSlice transforms,
            StagedVertexBuffer.ExecuteInfo info, GpuTextureView texture, GpuSampler sampler) {
        var list = target;
        var kind = translucent ? Kind.PARTICLE_TRANSLUCENT : Kind.PARTICLE;
        if (list != LEVEL || !replaced.contains(kind) || info == null || transforms == null || texture == null) {
            return false;
        }
        for (var draw : list) {
            // The game may draw the same layer once per transparency stage.
            if (draw.kind() == kind && draw.vertices() == info.vertexBuffer() && draw.firstIndex() == info.firstIndex()
                    && draw.baseVertex() == info.baseVertex()) {
                return translucent || lateParticles;
            }
        }
        list.add(new Draw(kind, transforms, RenderSystem.getProjectionMatrixBuffer(), texture, sampler,
            info.vertexBuffer(), info.indexBuffer(), info.indexType(), info.indexCount(), info.firstIndex(),
            info.baseVertex(), -1, -1, -1, STAGE_PARTICLES));
        return translucent || lateParticles;
    }

    /**
     * Called before the game draws one prepared render type; returns whether the game should skip it, which it does
     * for see-through draws the pack draws itself, so they are not blended twice.
     */
    public static boolean record(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info, RenderPipeline pipeline) {
        return recordDraw(type, info, pipeline) || target == BODY;
    }

    private static boolean recordDraw(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info,
            RenderPipeline pipeline) {
        var list = target;
        OitDraw oit = list == LEVEL ? GamePipelines.oitDraw(type, pipeline) : OitDraw.NONE;
        var source = oit == OitDraw.NONE ? pipeline : GamePipelines.base(type);
        var kind = list == null ? null : kind(GamePipelines.name(source));
        if (oit != OitDraw.NONE && !replacesOit(kind, replaced)) return false;
        // Lines are stored as quads, two copies of each end, whatever the pipeline says.
        if (kind == null || (info.topology() != pipeline.getPrimitiveTopology() && kind != Kind.LINES)
                || !pipeline.getVertexFormatBinding(0).equals(GamePipelines.of(kind).getVertexFormatBinding(0))) {
            return holdOverlay(type, info, pipeline);
        }
        if (kind == Kind.LINES || kind == Kind.DAMAGED) {
            // Block outlines and breaking cracks go through gbuffers_line and gbuffers_damagedblock, as in Iris;
            // a pack with neither gets the game's own over its image.
            if (list != LEVEL || !replaced.contains(kind) || info.indexBuffer() == null) {
                return holdOverlay(type, info, pipeline);
            }
            GpuTextureView texture = null;
            GpuSampler sampler = null;
            for (var bound : type.textures()) {
                if (bound.name().equals("Sampler0")) {
                    texture = bound.textureView();
                    sampler = bound.sampler();
                }
            }
            list.add(new Draw(kind, type.dynamicTransforms(), RenderSystem.getProjectionMatrixBuffer(), texture, sampler,
                info.vertexBuffer(), info.indexBuffer(), info.indexType(), info.indexCount(), info.firstIndex(),
                info.baseVertex(), -1, -1, -1, kind == Kind.LINES ? STAGE_OUTLINE : STAGE_DESTROY));
            return true;
        }
        GpuTextureView texture = null;
        GpuSampler sampler = null;
        // Since 26.3 the game draws enchanted items and armor together with their glint.
        GpuTextureView glint = null;
        GpuSampler glintSampler = null;
        for (var bound : type.textures()) {
            if (bound.name().equals("Sampler0")) {
                texture = bound.textureView();
                sampler = bound.sampler();
            } else if (bound.name().equals("GlintSampler")) {
                glint = bound.textureView();
                glintSampler = bound.sampler();
            }
        }
        if (texture == null) {
            return false;
        }
        // Apply the same topology, layout and texture checks to every stage. Only then
        // suppress vanilla, and record once, at ACCUMULATE, not three identical replays.
        if (oit == OitDraw.PREPARATION) return true;
        int[] ids = kind == Kind.BEACON || kind == Kind.BEACON_TRANSLUCENT ? new int[] {-1, blockId("beacon"), 0}
            : identify(texture);
        boolean blockEntity = ids[2] == 1;
        boolean hand = list == HAND;
        // The game's HorseMarkingLayer submits the parent's exact model again;
        // it is a coplanar decal, not a separately depth-writing translucent surface.
        if (!hand && kind == Kind.TRANSLUCENT && MARKINGS.contains(texture)
                && replaced.contains(Kind.COPLANAR_MARKING)) {
            kind = Kind.COPLANAR_MARKING;
        }
        if (kind == Kind.OPAQUE && blockEntity && !hand) {
            kind = Kind.BLOCK;
        }
        if (hand && kind == Kind.TRANSLUCENT && !holdsTranslucentBlock()) {
            // The game draws the bare arm see-through; as in Iris, the hand is only see-through when it holds a
            // block that is, so packs draw it with gbuffers_hand.
            kind = Kind.OPAQUE;
        }
        int stage = hand ? (kind == Kind.TRANSLUCENT ? STAGE_HAND_TRANSLUCENT : STAGE_HAND_SOLID)
            : blockEntity || kind == Kind.BEACON || kind == Kind.BEACON_TRANSLUCENT ? STAGE_BLOCK_ENTITIES
            : STAGE_ENTITIES;
        list.add(new Draw(kind, type.dynamicTransforms(), RenderSystem.getProjectionMatrixBuffer(), texture, sampler,
            info.vertexBuffer(), info.indexBuffer(), info.indexType(), info.indexCount(), info.firstIndex(),
            info.baseVertex(), blockEntity ? -1 : ids[0], blockEntity ? ids[1] : -1, -1, stage, glint != null));
        if (glint != null) {
            list.add(new Draw(Kind.GLINT_SHARED, type.dynamicTransforms(), RenderSystem.getProjectionMatrixBuffer(),
                glint, glintSampler, info.vertexBuffer(), info.indexBuffer(), info.indexType(), info.indexCount(),
                info.firstIndex(), info.baseVertex(), -1, -1, -1, stage));
        }
        // The game writes hand depth before the pack copies its opaque depth and draws water.
        // Leave glass out of that depth: the pack draws it (and writes its depth) after water.
        return deferVanillaDraw(kind, hand, hand ? ShaderPacks.drawsTranslucentHand() : replaced.contains(kind));
    }

    /** Whether the active pack will draw this surface in place of its original draw. */
    static boolean deferVanillaDraw(Kind kind, boolean hand, boolean hasReplacement) {
        return hasReplacement && (kind == Kind.TRANSLUCENT
            || !hand && (kind == Kind.BEACON_TRANSLUCENT || kind == Kind.COPLANAR_MARKING));
    }

    /** Holds back a level draw the pack does not make itself, to draw it over the pack's image; returns whether it did. */
    private static boolean holdOverlay(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info,
            RenderPipeline pipeline) {
        // Only draws into the game's own image: see-through draws for its blending passes go elsewhere. Packs replace
        // the game's round entity shadows, as in Iris.
        if (!holdOverlays || target == BODY || !GamePipelines.drawsMain(type, pipeline) || info.indexBuffer() == null
                || GamePipelines.name(pipeline).equals("pipeline/entity_shadow")) {
            return false;
        }
        (target == HAND ? HAND_OVERLAYS : OVERLAYS).add(new Overlay(type, info, pipeline,
            RenderSystem.getProjectionMatrixBuffer()));
        return true;
    }

    /** Whether either hand holds a block drawn with the see-through terrain, such as stained glass or ice. */
    static boolean holdsTranslucentBlock() {
        var player = Minecraft.getInstance().player;
        return player != null && (translucentBlock(player.getMainHandItem()) || translucentBlock(player.getOffhandItem()));
    }

    private static boolean translucentBlock(ItemStack stack) {
        if (!(stack.getItem() instanceof BlockItem item)) {
            return false;
        }
        return TRANSLUCENT_BLOCKS.computeIfAbsent(item.getBlock(), block -> {
            var model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(block.defaultBlockState());
            var parts = new ArrayList<BlockStateModelPart>();
            model.collectParts(RandomSource.create(42L), parts);
            for (var part : parts) {
                for (var direction : Direction.values()) {
                    for (var quad : part.getQuads(direction)) {
                        if (quad.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT) {
                            return true;
                        }
                    }
                }
                for (var quad : part.getQuads(null)) {
                    if (quad.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT) {
                        return true;
                    }
                }
            }
            return false;
        });
    }

    /** Which pack program draws a pipeline, or null for draws that keep the game's look. */
    static Kind kind(String path) {
        if (!path.startsWith("pipeline/")) {
            return null;
        }
        String name = path.substring("pipeline/".length());
        if (name.equals("glint")) {
            return Kind.GLINT;
        }
        if (name.equals("eyes")) {
            return Kind.EYES;
        }
        if (name.equals("crumbling")) {
            return Kind.DAMAGED;
        }
        if (name.equals("lines") || name.equals("lines_translucent") || name.equals("secondary_block_outline")) {
            return Kind.LINES;
        }
        if (name.equals("beacon_beam_opaque")) {
            return Kind.BEACON;
        }
        if (name.equals("beacon_beam_translucent")) {
            return Kind.BEACON_TRANSLUCENT;
        }
        // 26.4 gives enchanted items a name of their own and puts "entity_" in front of armor.
        if (name.equals("armor_cutout_no_cull_glint") || name.equals("entity_armor_cutout_no_cull_glint")
                || name.equals("entity_solid_glint") || name.equals("item_cutout_glint")) {
            return Kind.OPAQUE;
        }
        if (name.contains("glint") || name.equals("entity_shadow") || name.contains("dissolve")) {
            return null;
        }
        if (name.equals("entity_translucent") || name.equals("entity_translucent_cull")
                || name.equals("entity_translucent_emissive") || name.equals("item_translucent")
                || name.equals("armor_translucent")) {
            return Kind.TRANSLUCENT;
        }
        if (name.startsWith("entity_") || name.startsWith("armor_") || name.startsWith("item_")
                || name.equals("banner_pattern")) {
            return Kind.OPAQUE;
        }
        return null;
    }

    private static int blockId(String name) {
        Integer id = blockIds.get(name);
        return id == null ? -1 : id;
    }

    /**
     * The pack's numbers for what a texture shows: {entityId, blockEntityId, 1 if a block entity}. Textures are told
     * apart by name: {@code textures/entity/zombie/husk.png} is a husk, else a zombie; block entities draw from
     * their own atlases or folders, such as the chest atlas or {@code textures/entity/bell}.
     */
    static int[] identify(GpuTextureView texture) {
        int[] known = IDENTIFIED.get(texture);
        if (known != null) {
            return known;
        }
        String path = GameTextures.path(texture);
        if (horseMarking(path)) MARKINGS.add(texture);
        int[] ids = identify(path, entityIds, blockIds);
        IDENTIFIED.put(texture, ids);
        return ids;
    }

    static boolean horseMarking(String path) {
        return path != null && path.startsWith("textures/entity/horse/horse_markings_") && path.endsWith(".png");
    }

    private static final Map<String, List<String>> BLOCK_ATLASES = Map.of(
        "chest", List.of("chest", "trapped_chest", "ender_chest"),
        "signs", List.of("oak_sign", "sign", "oak_wall_sign"),
        "shulker_boxes", List.of("shulker_box", "purple_shulker_box"),
        "beds", List.of("red_bed", "bed", "white_bed"),
        "banner_patterns", List.of("white_banner", "banner"),
        "decorated_pot", List.of("decorated_pot"));
    private static final Set<String> BLOCK_FOLDERS = Set.of("chest", "bell", "conduit", "enchanting_table_book",
        "signs", "bed", "banner", "decorated_pot", "lectern_book", "end_portal", "beacon_beam", "copper_golem_statue");

    /** {@link #identify(GpuTextureView)} for a texture path, such as {@code textures/entity/zombie/husk.png}. */
    static int[] identify(String path, Map<String, Integer> entities, Map<String, Integer> blocks) {
        if (path == null) {
            return new int[] {-1, -1, 0};
        }
        String name = path.startsWith("textures/") ? path.substring("textures/".length()) : path;
        if (name.endsWith(".png")) {
            name = name.substring(0, name.length() - 4);
        }
        if (name.startsWith("atlas/")) {
            var candidates = BLOCK_ATLASES.get(name.substring("atlas/".length()));
            if (candidates != null) {
                return new int[] {-1, first(candidates, blocks), 1};
            }
            // Items, falling blocks and item frames draw from the block and item atlases.
            return new int[] {first(List.of("item"), entities), -1, 0};
        }
        if (name.startsWith("skins/")) {
            return new int[] {first(List.of("player"), entities), -1, 0};
        }
        if (!name.startsWith("entity/")) {
            return new int[] {-1, -1, 0};
        }
        String[] parts = name.substring("entity/".length()).split("/");
        if (BLOCK_FOLDERS.contains(parts[0])) {
            var candidates = new ArrayList<String>();
            for (int i = parts.length - 1; i >= 0; i--) {
                candidates.add(parts[i]);
                candidates.add(parts[i].replaceAll("_(body|book|base|side|top)$", ""));
            }
            if (parts[0].equals("signs")) {
                candidates.add(parts[parts.length - 1] + "_sign");
                candidates.add("oak_sign");
            }
            return new int[] {-1, first(candidates, blocks), 1};
        }
        var candidates = new ArrayList<String>();
        for (int i = parts.length - 1; i >= 0; i--) {
            String part = parts[i];
            candidates.add(part);
            // Overlays and variants: zombie_villager_eyes, cat_collar, temperate_pig, wide/steve.
            String trimmed = part.replaceAll("_(eyes|overlay|collar|saddle|armor|outer_layer|inner_layer|e|baby|"
                + "angry|tame|charged|sheared|fur|wool|cold|warm|temperate|invulnerable|layer_\\d)$", "");
            candidates.add(trimmed);
            candidates.add(part.replaceAll("^(cold|warm|temperate|baby|red|brown|white|black)_", ""));
        }
        if (parts[0].equals("player")) {
            candidates.addFirst("player");
        }
        return new int[] {first(candidates, entities), -1, 0};
    }

    private static int first(List<String> names, Map<String, Integer> ids) {
        for (String name : names) {
            Integer id = ids.get(name);
            if (id != null) {
                return id;
            }
        }
        return -1;
    }
}
