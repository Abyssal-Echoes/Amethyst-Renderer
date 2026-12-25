package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SavedTerrainImportTest {
    @TempDir
    Path folder;

    @Test
    void readsPresentChunksFromTheLocationTable() throws Exception {
        var header = new byte[8192];
        // Chunk (0, 0), (5, 0) and (31, 31): a sector offset and count are enough to mark them present.
        for (int index : new int[] {0, 5, 1023}) {
            header[index * 4 + 2] = 2;
            header[index * 4 + 3] = 1;
        }
        var file = folder.resolve("r.0.0.mca");
        Files.write(file, header);
        assertArrayEquals(new int[] {0, 5, 1023}, SavedTerrainImport.present(file));
    }

    @Test
    void ignoresTruncatedAndMissingFiles() throws Exception {
        var file = folder.resolve("r.1.1.mca");
        Files.write(file, new byte[100]);
        assertEquals(0, SavedTerrainImport.present(file).length);
        assertEquals(0, SavedTerrainImport.present(folder.resolve("missing.mca")).length);
    }

    @Test
    void distanceIsChebyshev() {
        assertEquals(7, SavedTerrainImport.distance(-3, 4, 4, 0));
        assertEquals(0, SavedTerrainImport.distance(2, 2, 2, 2));
    }
}
