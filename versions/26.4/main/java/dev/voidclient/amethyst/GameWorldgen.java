package dev.voidclient.amethyst;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouterData;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;

/** The game's world generator and biomes, whose steps differ between game versions. */
public final class GameWorldgen {
    /** Whether the columns of a density volume go along Z first, then X; otherwise along X first. */
    public static final boolean VOLUME_Z_FIRST = true;

    private GameWorldgen() {}

    /** One step that gives chunks their biomes, for all chunks no farther than {@code reach} from the wanted ones. */
    public record BiomeStep(int reach, ChunkStatus reached, Work work) {
        public interface Work {
            CompletableFuture<ChunkAccess> start(ServerLevel level, StructureManager structures, ProtoChunk chunk,
                Function<ChunkPos, ProtoChunk> chunks);
        }
    }

    /** The steps in order: biomes in cells of 4 blocks, then one for each block from the cells around it. */
    public static final List<BiomeStep> BIOME_STEPS = List.of(
        new BiomeStep(3, ChunkStatus.NOISE_BIOMES, (level, structures, chunk, chunks) ->
            level.getChunkSource().getGenerator().createNoiseBiomes(level.getChunkSource().randomState(),
                Blender.empty(), chunk, level.palettedContainerFactory())),
        new BiomeStep(2, ChunkStatus.BIOMES, (level, structures, chunk, chunks) ->
            level.getChunkSource().getGenerator().createBiomes((x, y, z) -> chunks.apply(new ChunkPos(x >> 2, z >> 2))
                .getNoiseBiomeChunk().getNoiseBiome(x, y, z), level.getChunkSource().randomState(), chunk)));

    /** Lays out the structures that start in a chunk. */
    public static CompletableFuture<?> layOutStructures(ServerLevel level, StructureManager structures, ProtoChunk chunk) {
        var source = level.getChunkSource();
        return source.getGenerator().createStructures(level.registryAccess(), source.getGeneratorState(), structures, chunk,
            level.getStructureTemplateManager(), level.dimension());
    }

    /** The status of a chunk whose land is finished, without plants. */
    public static final ChunkStatus GROUND = ChunkStatus.TERRAIN;

    public static CompletableFuture<ChunkAccess> buildTerrain(ChunkGenerator generator, ProtoChunk chunk,
            RandomState random, StructureManager structures, WorldGenRegion region, Set<Holder<Biome>> biomes) {
        return generator.buildTerrain(chunk, Blender.empty(), random, structures, region, biomes).thenApply(built -> {
            // The game does this in the step around the generator.
            Heightmap.primeHeightmaps(chunk, ChunkStatus.FINAL_HEIGHTMAPS);
            Heightmap.copyHeightmap(chunk, Heightmap.Types.WORLD_SURFACE, Heightmap.Types.WORLD_SURFACE_WG);
            Heightmap.copyHeightmap(chunk, Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.OCEAN_FLOOR_WG);
            return built;
        });
    }

    /** The biome of a cell of 4 blocks in a section, taken from its middle: this version has one for every block. */
    static Holder<Biome> biome(LevelChunkSection section, int x, int y, int z) {
        return section.getBiome(x * 4 + 2, y * 4 + 2, z * 4 + 2);
    }

    /**
     * A number that tells worlds on one server apart. This version's servers do not send one; a world of one's own has
     * the number other versions give it, so its stored terrain stays in use.
     */
    static long fingerprint(ClientLevel level) {
        var server = Minecraft.getInstance().getSingleplayerServer();
        return server == null ? 0L : BiomeManager.obfuscateSeed(server.overworld().getSeed());
    }

    /** Looks up the biome of a block as the game does. */
    interface Biomes {
        Holder<Biome> at(int x, int y, int z);
    }

    /** A lookup for one thread: the game's own may keep what it worked out last. */
    static Biomes biomes(BiomeSource source, RandomState state, long zoomSeed) {
        return new BiomeManager(source.createCachingResolver(state), zoomSeed)::getBiome;
    }

    /** A density function with the world's seed. */
    static DensitySampler sampler(ServerLevel level, DensityFunction function) {
        return level.getChunkSource().randomState().getSampler(function);
    }

    /** The function that shapes the land before caves, as the game registers it for each kind of overworld. */
    static ResourceKey<DensityFunction> slopedCheese(boolean amplified, boolean large) {
        return (amplified ? NoiseRouterData.AMPLIFIED_OVERWORLD_FUNCTIONS : large ? NoiseRouterData.LARGE_OVERWORLD_FUNCTIONS
            : NoiseRouterData.OVERWORLD_FUNCTIONS).slopedCheese();
    }

    /** Roughly the height of the land, from which surface rules take what is under ground. */
    static DensitySampler surfaceLevel(RandomState state, NoiseGeneratorSettings settings) {
        return state.getSampler(settings.noiseRouter().chunkSurfaceLevel());
    }

    /** What {@link Surface} reads noise with, for one thread. */
    static DensitySamplerSet samplers(RandomState state) {
        return state.samplersWithContext(SamplerContext.builder().enableCaches().build());
    }

    /** The first free height of a flat world. */
    static int height(FlatLevelSource flat, LevelHeightAccessor level, RandomState random) {
        return flat.getBaseColumn(0, 0, level, random).topBlockY() + 1;
    }

    /** Asks a world's surface rules what they put on top of the ground at a place. */
    static final class Surface {
        private final NoiseBasedChunkGenerator noise;
        private final RandomState state;

        Surface(NoiseBasedChunkGenerator noise, RandomState state, LevelHeightAccessor level, RegistryAccess registries) {
            this.noise = noise;
            this.state = state;
        }

        /** The block, or null where the rules leave the stone. */
        BlockState top(Holder<Biome> biome, DensitySamplerSet samplers, BlockPos block) {
            int x = block.getX(), y = block.getY(), z = block.getZ();
            var context = new MaterialRuleContext(state.materialSystem(), state, new DensityVolume(1, 1, 1, x, y, z),
                samplers, (bx, by, bz) -> biome, null);
            var rule = noise.generatorSettings().value().materialRule().value().compile(context);
            // Level ground, one block deep, with no water on it.
            context.updateXZ(x, z, 0, 0);
            context.updateY(1, 1, Integer.MIN_VALUE, y);
            return rule.tryApply(x, y, z);
        }
    }
}
