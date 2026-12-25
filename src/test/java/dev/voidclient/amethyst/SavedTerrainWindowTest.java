package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SavedTerrainWindowTest {
    @TempDir
    Path folder;

    @Test
    void discoversNewSavedChunksAfterTeleportAndDistanceIncrease() throws Exception {
        region(0, 0, 0);
        region(-4, 3, 0, 5, 28);
        region(-3, 3, 10);

        var starting = SavedTerrainImport.Window.around(null, 0, 0, 16);
        assertEquals(List.of(new ChunkPos(0, 0)), candidates(starting));
        assertSame(starting, SavedTerrainImport.Window.around(starting, 2, -2, 16));
        assertTrue(starting.contains(18, -2)); // The full radius at the edge of the movement slack is covered.

        var teleported = SavedTerrainImport.Window.around(starting, -128, 96, 16);
        assertEquals(List.of(new ChunkPos(-128, 96), new ChunkPos(-123, 96)), candidates(teleported));

        var expanded = SavedTerrainImport.Window.around(teleported, -128, 96, 48);
        assertEquals(List.of(new ChunkPos(-128, 96), new ChunkPos(-123, 96),
            new ChunkPos(-100, 96), new ChunkPos(-86, 96)), candidates(expanded));
    }

    @Test
    void overlapDoesNotRepeatReadsButOldAttemptsOutsideTheWindowCanBeForgotten() {
        var attempts = new SavedTerrainImport.Attempts();
        var overlap = new ChunkPos(-1, -1);
        var outside = new ChunkPos(32, 0);
        assertTrue(attempts.add(overlap));
        assertTrue(attempts.add(outside));
        attempts.retain(new SavedTerrainImport.Window(-16, -16, 16));
        assertFalse(attempts.add(overlap));
        assertTrue(attempts.add(outside));
    }

    @Test
    void cancelledScanDoesNotReturnPartialResults() throws Exception {
        region(0, 0, 0);
        region(1, 0, 0);
        var processed = new AtomicInteger();
        var window = new SavedTerrainImport.Window(0, 0, 64);
        var found = SavedTerrainImport.scan(folder, window, () -> processed.get() > 0, position -> {
            processed.incrementAndGet();
            return true;
        });
        assertEquals(1, processed.get());
        assertTrue(found.isEmpty());
    }

    private List<ChunkPos> candidates(SavedTerrainImport.Window window) {
        return new ArrayList<>(SavedTerrainImport.scan(folder, window, () -> false, position -> true));
    }

    private void region(int x, int z, int... chunks) throws Exception {
        var header = new byte[8192];
        for (int index : chunks) {
            header[index * 4 + 2] = 2;
            header[index * 4 + 3] = 1;
        }
        Files.write(folder.resolve("r." + x + "." + z + ".mca"), header);
    }
}
