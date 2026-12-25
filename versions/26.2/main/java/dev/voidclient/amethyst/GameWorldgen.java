package dev.voidclient.amethyst;

import dev.voidclient.amethyst.mixin.BiomeManagerAccessor;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Util;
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
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.carver.CarvingContext;

/** The game's world generator and biomes, whose steps differ between game versions. */
public final class GameWorldgen {
    private GameWorldgen() {}

    /** One step that gives chunks their biomes, for all chunks no farther than {@code reach} from the wanted ones. */
    public record BiomeStep(int reach, ChunkStatus reached, Work work) {
        public interface Work {
            CompletableFuture<ChunkAccess> start(ServerLevel level, StructureManager structures, ProtoChunk chunk,
                Function<ChunkPos, ProtoChunk> chunks);
        }
    }

    /** The steps in order. The shape of the ground needs the biomes one chunk around it, itself one around the wanted. */
    public static final List<BiomeStep> BIOME_STEPS = List.of(new BiomeStep(2, ChunkStatus.BIOMES,
        (level, structures, chunk, chunks) -> level.getChunkSource().getGenerator().createBiomes(
            level.getChunkSource().randomState(), Blender.empty(), structures, chunk)));

    /** Lays out the structures that start in a chunk. */
    public static CompletableFuture<?> layOutStructures(ServerLevel level, StructureManager structures, ProtoChunk chunk) {
        var source = level.getChunkSource();
        source.getGenerator().createStructures(level.registryAccess(), source.getGeneratorState(), structures, chunk,
            level.getStructureManager(), level.dimension());
        return CompletableFuture.completedFuture(null);
    }

    /** The status of a chunk whose land is finished, without plants. */
    public static final ChunkStatus GROUND = ChunkStatus.CARVERS;

    /** Stone and water, then the surface, then caves; each step looks at the status the one before set. */
    public static CompletableFuture<ChunkAccess> buildTerrain(ChunkGenerator generator, ProtoChunk chunk,
            RandomState random, StructureManager structures, WorldGenRegion region, Set<Holder<Biome>> biomes) {
        return generator.fillFromNoise(Blender.empty(), random, structures, chunk).thenApplyAsync(filled -> {
            chunk.setPersistedStatus(ChunkStatus.NOISE);
            generator.buildSurface(region, structures, random, chunk);
            chunk.setPersistedStatus(ChunkStatus.SURFACE);
            generator.applyCarvers(region, region.getSeed(), random, region.getBiomeManager(), structures, chunk);
            chunk.setPersistedStatus(ChunkStatus.CARVERS);
            return filled;
        }, Util.backgroundExecutor());
    }

    /** The biome of a cell of 4 blocks in a section. */
    static Holder<Biome> biome(LevelChunkSection section, int x, int y, int z) {
        return section.getNoiseBiome(x, y, z);
    }

    /** A number that tells worlds on one server apart, made from their seed; the client knows no more of it. */
    static long fingerprint(ClientLevel level) {
        return ((BiomeManagerAccessor) level.getBiomeManager()).amethyst$worldFingerprint();
    }

    /** Looks up the biome of a block as the game does. */
    interface Biomes {
        Holder<Biome> at(int x, int y, int z);
    }

    /** A lookup for one thread. */
    static Biomes biomes(BiomeSource source, RandomState state, long zoomSeed) {
        var manager = new BiomeManager((x, y, z) -> source.getNoiseBiome(x, y, z, state.sampler()), zoomSeed);
        var at = new BlockPos.MutableBlockPos();
        return (x, y, z) -> manager.getBiome(at.set(x, y, z));
    }

    /**
     * A density function with the world's seed. This version only seeds the functions of a whole generator, so the
     * function takes the place of the final density in a copy of the world's.
     */
    static DensitySampler sampler(ServerLevel level, DensityFunction function) {
        var settings = ((NoiseBasedChunkGenerator) level.getChunkSource().getGenerator()).generatorSettings().value();
        var r = settings.noiseRouter();
        var router = new NoiseRouter(r.barrierNoise(), r.fluidLevelFloodednessNoise(), r.fluidLevelSpreadNoise(),
            r.lavaNoise(), r.temperature(), r.vegetation(), r.continents(), r.erosion(), r.depth(), r.ridges(),
            r.preliminarySurfaceLevel(), function, r.veinToggle(), r.veinRidged(), r.veinGap());
        var copy = new NoiseGeneratorSettings(settings.noiseSettings(), settings.defaultBlock(), settings.defaultFluid(),
            router, settings.surfaceRule(), settings.spawnTarget(), settings.seaLevel(), settings.disableMobGeneration(),
            settings.aquifersEnabled(), settings.oreVeinsEnabled(), settings.useLegacyRandomSource());
        return new DensitySampler(RandomState.create(copy, level.registryAccess().lookupOrThrow(Registries.NOISE),
            level.getSeed()).router().finalDensity());
    }

    /** The function that shapes the land before caves, as the game registers it for each kind of overworld. */
    static ResourceKey<DensityFunction> slopedCheese(boolean amplified, boolean large) {
        return ResourceKey.create(Registries.DENSITY_FUNCTION, Identifier.withDefaultNamespace(
            (amplified ? "overworld_amplified" : large ? "overworld_large_biomes" : "overworld") + "/sloped_cheese"));
    }

    /** Roughly the height of the land, from which surface rules take what is under ground. */
    static DensitySampler surfaceLevel(RandomState state, NoiseGeneratorSettings settings) {
        return new DensitySampler(state.router().preliminarySurfaceLevel());
    }

    /** What {@link Surface} reads noise with, for one thread. */
    static DensitySamplerSet samplers(RandomState state) {
        return new DensitySamplerSet();
    }

    /** The first free height of a flat world. */
    static int height(FlatLevelSource flat, LevelHeightAccessor level, RandomState random) {
        return flat.getBaseHeight(0, 0, Heightmap.Types.WORLD_SURFACE_WG, level, random);
    }

    /** Asks a world's surface rules what they put on top of the ground at a place. */
    static final class Surface {
        private final NoiseBasedChunkGenerator noise;
        private final RandomState state;
        private final LevelHeightAccessor level;
        private final RegistryAccess registries;
        private final ProtoChunk chunk;

        Surface(NoiseBasedChunkGenerator noise, RandomState state, LevelHeightAccessor level, RegistryAccess registries) {
            this.noise = noise;
            this.state = state;
            this.level = level;
            this.registries = registries;
            // An empty chunk: only its flat height map is read, for the slope. Made now, as reading it would make it.
            chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, level, PalettedContainerFactory.create(registries), null);
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        }

        /** The block, or null where the rules leave the stone. */
        BlockState top(Holder<Biome> biome, DensitySamplerSet samplers, BlockPos block) {
            var settings = noise.generatorSettings().value();
            if (samplers.chunk == null) {
                var fluid = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
                samplers.chunk = NoiseChunk.forChunk(chunk, state, Beardifier.EMPTY, settings,
                    (x, y, z) -> fluid, Blender.empty());
            }
            var context = new CarvingContext(noise, registries, level, samplers.chunk, state, settings.surfaceRule());
            return state.surfaceSystem().topMaterial(settings.surfaceRule(), context, pos -> biome, chunk, samplers.chunk,
                block, false).orElse(null);
        }
    }
}
