package dev.voidclient.amethyst;

import dev.voidclient.amethyst.worldgen.ParallelGeneration;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugEntryCategory;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Amethyst's block on the F3 screen: its name and version, then terrain, distant terrain, generation, the shader
 * pack and GPU times. The game splits plain lines between its two columns, so the lines are kept here and placed
 * together in the left column, where Sodium puts its own (see DebugScreenOverlayMixin). F3+F6 can switch it off.
 */
public final class AmethystDebugEntry implements DebugScreenEntry {
    public static final Identifier ID = Identifier.fromNamespaceAndPath("amethyst_renderer", "terrain");
    private static final List<String> LINES = new ArrayList<>();
    /** Lines update four times a second, like a readable counter, rather than every frame. */
    private static final long REFRESH = 250_000_000L;
    /** A line that drops out stays this long, so the lines under it do not jump while work starts and stops. */
    private static final long LINGER = 2_000_000_000L;
    private static final int SLOTS = 7;
    private static final String[] shown = new String[SLOTS];
    private static final long[] seen = new long[SLOTS];
    private static long refreshed;
    private static String title;

    @Override
    public void display(DebugScreenDisplayer displayer, Level level, LevelChunk clientChunk, LevelChunk serverChunk) {
        LINES.clear();
        if (title == null) {
            // Amethyst purple: the Bedrock §u code, which StringDecomposerMixin adds to Java Edition.
            title = "§uAmethyst Renderer " + version("amethyst_renderer") + " (Vulkan)§r";
        }
        long now = System.nanoTime();
        if (refreshed == 0 || now - refreshed >= REFRESH) {
            refreshed = now;
            var server = Minecraft.getInstance().getSingleplayerServer();
            var serverLevel = server == null || level == null ? null : server.getLevel(level.dimension());
            update(0, TerrainBatches.debugLine(), now);
            update(1, HorizonRenderer.debugLine(), now);
            update(2, HorizonRenderer.generationLine(), now);
            update(3, serverLevel == null ? null
                : ParallelGeneration.debugLine(serverLevel), now);
            update(4, ShaderPacks.debugLine(), now);
            update(5, DlssProfiles.debugLine(), now);
            update(6, GpuTimings.debugLine(), now);
        }
        LINES.add(title);
        for (String line : shown) {
            if (line != null) {
                LINES.add(line);
            }
        }
    }

    private static void update(int slot, String line, long now) {
        if (line != null) {
            shown[slot] = line;
            seen[slot] = now;
        } else if (shown[slot] != null && now - seen[slot] >= LINGER) {
            shown[slot] = null;
        }
    }

    /** Takes this frame's lines for the left column; empty when the entry is switched off. */
    public static List<String> take() {
        var lines = new ArrayList<>(LINES);
        LINES.clear();
        return lines;
    }

    private static String version(String mod) {
        return FabricLoader.getInstance().getModContainer(mod)
            .map(container -> container.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
    }

    @Override
    public boolean isAllowed(boolean reducedDebugInfo) {
        return true;
    }

    @Override
    public DebugEntryCategory category() {
        return DebugEntryCategory.RENDERER;
    }
}
