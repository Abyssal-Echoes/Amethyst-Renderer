package dev.voidclient.amethyst;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.fabricmc.loader.api.FabricLoader;

/** A snapshot for the settings screen. Directory walks only run while the page is in use, off the UI thread. */
final class TerrainUsage {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().name("Amethyst cache size").priority(Thread.MIN_PRIORITY).daemon(true).factory());

    record Snapshot(long shapes, long detail) {}

    private volatile Snapshot result;
    private volatile boolean pending;
    private long next;

    Snapshot read(Path shapes, Path voxels) {
        long now = System.nanoTime();
        if (!pending && (next == 0 || now - next >= 0)) {
            next = now + 1_000_000_000L;
            pending = true;
            IO.execute(() -> {
                try {
                    result = new Snapshot(size(shapes), size(voxels));
                } catch (IOException | UncheckedIOException | SecurityException error) {
                    result = new Snapshot(-1, -1);
                } finally {
                    pending = false;
                }
            });
        }
        return result;
    }

    /** Where distant terrain is kept on disk. */
    static Path folder() {
        return FabricLoader.getInstance().getConfigDir().resolve("amethyst-terrain");
    }

    static Path shapeFolder(String key) {
        return folder().resolve("shapes-v1-" + digest(key));
    }

    /** A name for a world's folder that gives nothing away about the server. */
    static String digest(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static long size(Path root) throws IOException {
        if (root == null || Files.notExists(root)) return 0;
        var total = new long[1];
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isRegularFile()) {
                    // Windows directory entries can report zero until an open voxel channel closes.
                    if (file.getFileName().toString().startsWith("level")) {
                        try (var channel = FileChannel.open(file)) {
                            total[0] += channel.size();
                        }
                    } else {
                        total[0] += attributes.size();
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                // A worker can finish a temporary file between listing and measuring it.
                if (error instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw error;
            }
        });
        return total[0];
    }
}
