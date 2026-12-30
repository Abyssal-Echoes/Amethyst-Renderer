package dev.voidclient.amethyst;

import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.util.shaderc.Shaderc;

/** Optional, strictly local cache of pristine shaderc output (not a driver pipeline cache). 26.3 only. */
final class PackSpirvDiskCache {
    private static final long MAGIC = 0x414d535056303031L; // AMSPV001
    private static final String FORMAT = "amethyst-spirv-v1-mc26.3";
    private static final int HEADER = 8 + 32 + 4 + 32;
    private static final int MAX_CODE = 4 << 20;
    private static final int SHARDS = 16;
    private static final int MAX_PER_SHARD = 256;
    private static final Pattern TEMP = Pattern.compile("write-[0-9a-f-]{36}\\.part");
    private static final HexFormat HEX = HexFormat.of();
    // Each artifact kind has a distinct file magic, key domain, suffix, directory and bounded validator.
    enum Kind {
        SPIRV(MAGIC, FORMAT, ".spv", PackSpirvDiskCache::sane),
        TRANSLATED(0x414d54524e303031L, "amethyst-translation-v1-mc26.3", ".trn", PackTranslationCache::sane);
        final long magic;
        final String format, suffix;
        final Pattern entries;
        final java.util.function.Predicate<byte[]> valid;
        Kind(long magic, String format, String suffix, java.util.function.Predicate<byte[]> valid) {
            this.magic = magic;
            this.format = format;
            this.suffix = suffix;
            this.entries = Pattern.compile("[0-9a-f]{64}" + Pattern.quote(suffix));
            this.valid = valid;
        }
    }

    private final Kind kind;
    private final Path directory;
    private final Path root;
    private final String compiler;
    private final long shardBudget;
    private static final long MAX_PENDING_BYTES = 32L << 20;
    private final ThreadPoolExecutor writer;
    private final AtomicLong pending = new AtomicLong();

    PackSpirvDiskCache(Path directory, String compilerFingerprint, long bytes) {
        this(directory, directory.toAbsolutePath().normalize().getParent(), compilerFingerprint, bytes, false);
    }

    PackSpirvDiskCache(Path directory, String compilerFingerprint, long bytes, boolean async) {
        this(directory, directory.toAbsolutePath().normalize().getParent(), compilerFingerprint, bytes, async);
    }

    PackSpirvDiskCache(Path directory, String fingerprint, long bytes, boolean async, Kind kind) {
        this(directory, directory.toAbsolutePath().normalize().getParent(), fingerprint, bytes, async, kind);
    }

    private PackSpirvDiskCache(Path directory, Path root, String compilerFingerprint, long bytes, boolean async) {
        this(directory, root, compilerFingerprint, bytes, async, Kind.SPIRV);
    }

    private PackSpirvDiskCache(Path directory, Path root, String compilerFingerprint, long bytes, boolean async, Kind kind) {
        this.kind = kind;
        this.directory = directory.toAbsolutePath().normalize();
        this.root = root.toAbsolutePath().normalize();
        this.compiler = compilerFingerprint;
        this.shardBudget = bytes / SHARDS;
        writer = async ? new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256),
            Thread.ofPlatform().daemon().name("Amethyst shader cache writer").priority(Thread.NORM_PRIORITY - 1).factory()) : null;
    }

    static boolean enabledByProperty() {
        return Boolean.parseBoolean(System.getProperty("amethyst.spirvDiskCache", "true"));
    }

    static PackSpirvDiskCache configured() {
        if (!enabledByProperty()) return null;
        try {
            long mib = Math.clamp(Long.getLong("amethyst.spirvDiskCacheMiB", 256L), 0, 1024);
            if (mib < 16) return null;
            Path game = FabricLoader.getInstance().getGameDir().toRealPath();
            Path dir = game.resolve("amethyst").resolve("spirv-cache-v1");
            String fingerprint = Fingerprint.VALUE;
            return fingerprint == null ? null : new PackSpirvDiskCache(dir, game, fingerprint, mib << 20, true);
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return null; // No complete compiler identity means memory-only mode, not a weaker key.
        }
    }

    static PackSpirvDiskCache configuredTranslation() {
        if (!Boolean.parseBoolean(System.getProperty("amethyst.translationDiskCache", "true"))) return null;
        try {
            long mib = Math.clamp(Long.getLong("amethyst.translationDiskCacheMiB", 256L), 0, 512);
            if (mib < 16) return null;
            Path game = FabricLoader.getInstance().getGameDir().toRealPath();
            String fingerprint = Fingerprint.VALUE;
            if (fingerprint == null) return null;
            return new PackSpirvDiskCache(game.resolve("amethyst").resolve("translation-cache-v1"),
                game, fingerprint, mib << 20, true, Kind.TRANSLATED);
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static final class Fingerprint { static final String VALUE = runtimeFingerprint(); }

    /** Other mods can transform the compiler. Fingerprint exact installed mod JARs, including nested origins. */
    private static String runtimeFingerprint() {
        String compiler = compilerFingerprint();
        if (compiler == null) return null;
        try {
            var hash = digest(); text(hash, compiler); text(hash, System.getProperty("java.runtime.version"));
            var mods = FabricLoader.getInstance().getAllMods().stream()
                .sorted(Comparator.comparing(mod -> mod.getMetadata().getId())).toList();
            if (mods.isEmpty()) return null; // No determinate loaded-mod inventory (e.g. a development runner).
            var originHashes = new java.util.HashMap<Path, byte[]>();
            var ids = mods.stream().map(mod -> mod.getMetadata().getId()).collect(java.util.stream.Collectors.toSet());
            integer(hash, mods.size());
            for (var mod : mods) {
                String id = mod.getMetadata().getId();
                text(hash, id); text(hash, mod.getMetadata().getVersion().getFriendlyString());
                var origin = mod.getOrigin(); text(hash, origin.getKind().name());
                switch (origin.getKind()) {
                    case PATH -> {
                        var paths = origin.getPaths(); integer(hash, paths.size());
                        if (paths.isEmpty()) return null;
                        for (Path path : paths) {
                            Path physical = path.toRealPath();
                            if ("java".equals(id) && Files.isDirectory(physical)) {
                                Path release = physical.resolve("release");
                                if (!Files.isRegularFile(release)) return null;
                                try (var in = Files.newInputStream(release)) { hash.update(fileDigest(in)); }
                                continue;
                            }
                            if (!Files.isRegularFile(physical)) return null;
                            byte[] bytes = originHashes.get(physical);
                            if (bytes == null) {
                                try (var in = Files.newInputStream(physical)) { bytes = fileDigest(in); }
                                originHashes.put(physical, bytes);
                            }
                            hash.update(bytes);
                        }
                    }
                    case NESTED -> {
                        String parent = origin.getParentModId();
                        if (!ids.contains(parent)) return null;
                        text(hash, parent); text(hash, origin.getParentSubLocation());
                    }
                    case UNKNOWN -> {
                        // Fabric's synthetic Java pseudo-mod has no JAR. Unknown real mod origins are not cacheable.
                        if (!"java".equals(id)) return null;
                    }
                }
            }
            return HEX.formatHex(hash.digest());
        } catch (IOException | RuntimeException | LinkageError unavailable) { return null; }
    }

    /** Hash the actual loaded shaderc native binary and Minecraft frontend, not a potentially ambiguous version label. */
    static String compilerFingerprint() {
        try {
            String loaded = Shaderc.getLibrary().getPath();
            if (loaded == null || loaded.isBlank()) return null;
            Path nativeLibrary = Path.of(loaded);
            if (!Files.isRegularFile(nativeLibrary)) return null;
            var digest = digest();
            text(digest, FORMAT);
            text(digest, System.getProperty("os.name")); text(digest, System.getProperty("os.arch"));
            text(digest, org.lwjgl.Version.getVersion());
            try (var jarClass = GlslCompiler.class.getResourceAsStream("GlslCompiler.class")) {
                if (jarClass == null) return null;
                digest.update(fileDigest(jarClass));
            }
            try (var nativeCode = Files.newInputStream(nativeLibrary)) { digest.update(fileDigest(nativeCode)); }
            return HEX.formatHex(digest.digest());
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    MessageDigest keyStart() {
        var hash = digest(); text(hash, kind.format); text(hash, compiler); return hash;
    }

    /** Exact length-prefixed UTF-16 code units, including any unusual/unpaired characters. */
    static void text(MessageDigest hash, String value) {
        if (value == null) { integer(hash, -1); return; }
        integer(hash, value.length());
        byte[] chunk = new byte[Math.min(4096, Math.max(2, value.length() * 2))];
        int offset = 0;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i); chunk[offset++] = (byte)(ch >>> 8); chunk[offset++] = (byte)ch;
            if (offset == chunk.length) { hash.update(chunk); offset = 0; }
        }
        hash.update(chunk, 0, offset);
    }
    static void integer(MessageDigest hash, int n) {
        hash.update((byte)(n >>> 24)); hash.update((byte)(n >>> 16)); hash.update((byte)(n >>> 8)); hash.update((byte)n);
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }
    private static byte[] fileDigest(InputStream input) throws IOException {
        var hash = digest();
        try (var in = new DigestInputStream(input, hash)) { in.transferTo(java.io.OutputStream.nullOutputStream()); }
        return hash.digest();
    }

    /** Never follow a symlink or junction out of the selected physical game directory, including parent paths. */
    private boolean safeDirectory(Path path, boolean create) throws IOException {
        if (!path.startsWith(root) || !Files.isDirectory(root) || !root.toRealPath().equals(root)) return false;
        Path current = root;
        for (Path part : root.relativize(path)) {
            current = current.resolve(part);
            if (create && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createDirectory(current); } catch (java.nio.file.FileAlreadyExistsException concurrent) {}
            }
            if (ShaderPack.FAST_SOURCE) {
                // Both predicates use the same NOFOLLOW basic attribute query. Do not retain it between
                // operations or omit real-path validation of ANY ancestor (Windows junctions included).
                var attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attrs.isDirectory() || attrs.isSymbolicLink() || !current.toRealPath().equals(current)) return false;
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(current)
                    || !current.toRealPath().equals(current)) return false;
        }
        return true;
    }

    private Path shard(byte[] key) { return directory.resolve(HEX.toHexDigits((byte)(key[0] & 15))); }
    private Path entry(Path shard, byte[] key) { return shard.resolve(HEX.formatHex(key) + kind.suffix); }

    byte[] read(byte[] key, int maxBytes) {
        return readDecoded(key, maxBytes, data -> kind.valid.test(data) ? data : null);
    }

    /** Check file envelope first, then parse the typed artifact once; no way to use this for raw SPIR-V. */
    PackTranslator.Program readTranslation(byte[] key, int maxBytes) {
        if (kind != Kind.TRANSLATED) return null;
        return readDecoded(key, maxBytes, PackTranslationCache::decode);
    }

    private <T> T readDecoded(byte[] key, int maxBytes, java.util.function.Function<byte[], T> decoder) {
        try {
            if (key.length != 32 || maxBytes < 20) return null;
            Path shard = shard(key); Path path = entry(shard, key);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !safeDirectory(shard, false)) return null;
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            long size = attributes.size();
            if (size < HEADER + 20L || size > HEADER + Math.min(maxBytes, MAX_CODE)) return null;
            try (var raw = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
                    var input = new DataInputStream(ShaderPack.FAST_SOURCE ? new java.io.BufferedInputStream(raw, 8192) : raw)) {
                if (input.readLong() != kind.magic || !MessageDigest.isEqual(input.readNBytes(32), key)) return null;
                int length = input.readInt();
                if (length < 20 || length > Math.min(maxBytes, MAX_CODE) || size != HEADER + length) return null;
                byte[] checksum = input.readNBytes(32), data = input.readNBytes(length);
                if (data.length != length || input.read() != -1 || !MessageDigest.isEqual(checksum, digest().digest(data)))
                    return null;
                T result = decoder.apply(data);
                if (result == null) return null;
                // Best-effort eviction recency, not part of correctness. A read-only cache can still provide hits.
                long now = System.currentTimeMillis();
                if (now - attributes.lastModifiedTime().toMillis() >= TimeUnit.HOURS.toMillis(1)) {
                    try { Files.getFileAttributeView(path, java.nio.file.attribute.BasicFileAttributeView.class,
                        LinkOption.NOFOLLOW_LINKS).setTimes(FileTime.fromMillis(now), null, null); }
                    catch (IOException | RuntimeException ignored) {}
                }
                return result;
            }
        } catch (IOException | RuntimeException invalidOrUnavailable) { return null; }
    }

    private record File(Path path, long size, FileTime used) {}

    /** Queue only complete immutable buffers, with bounded memory. Compilation never waits for a filesystem write. */
    void scheduleWrite(byte[] key, byte[] data) {
        if (writer == null) { write(key, data); return; }
        long n = key.length + data.length;
        long before;
        do {
            before = pending.get();
            if (n > MAX_PENDING_BYTES - before || writer.isShutdown()) return;
        } while (!pending.compareAndSet(before, before + n));
        try {
            writer.execute(() -> { try { write(key, data); } finally { pending.addAndGet(-n); } });
        } catch (RejectedExecutionException busy) { pending.addAndGet(-n); }
    }

    /** Give completed entries a bounded final drain. A quick exit can simply leave some future misses. */
    void close() {
        if (writer == null) return;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(2, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException interrupted) {
            writer.shutdownNow(); Thread.currentThread().interrupt();
        }
    }

    void write(byte[] key, byte[] data) {
        if (key.length != 32 || data.length > MAX_CODE || !kind.valid.test(data) || HEADER + data.length > shardBudget) return;
        Path shard = shard(key), target = entry(shard,key), temp = null;
        try {
            if (!safeDirectory(shard, true)) return;
            // One writer/pruner in a shard, even in two simultaneous game processes. Never wait for another writer.
            try (var channel = FileChannel.open(shard.resolve("cache.lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); var lock = channel.tryLock()) {
                if (lock == null || !safeDirectory(shard, false)) return;
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && read(key, MAX_CODE) != null) return; // A competing game already finished this exact entry.
                var old = new ArrayList<File>(); long total = 0;
                try (var paths = Files.newDirectoryStream(shard)) {
                    for (Path path : paths) {
                        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                        String name = path.getFileName().toString();
                        if (TEMP.matcher(name).matches()) { Files.deleteIfExists(path); continue; }
                        if (!kind.entries.matcher(name).matches() || path.equals(target)) continue;
                        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        old.add(new File(path, attributes.size(), attributes.lastModifiedTime())); total = Math.addExact(total, attributes.size());
                    }
                }
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) Files.delete(target); // invalid existing data
                old.sort(Comparator.comparing(File::used)); int remaining = old.size();
                for (File file : old) {
                    if (total + HEADER + data.length <= shardBudget && remaining < MAX_PER_SHARD) break;
                    Files.delete(file.path()); total -= file.size(); remaining--;
                }
                if (total + HEADER + data.length > shardBudget || remaining >= MAX_PER_SHARD) return;
                temp = shard.resolve("write-" + UUID.randomUUID() + ".part");
                try (var out = new DataOutputStream(Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
                    out.writeLong(kind.magic); out.write(key); out.writeInt(data.length); out.write(digest().digest(data)); out.write(data);
                }
                // If atomic replace is unavailable, skip this disk write. A partial target is never visible to readers.
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                temp = null;
            }
        } catch (IOException | RuntimeException unavailable) {
            // Read-only drive, running competing writer, full disk or unsupported atomic moves: memory cache is unchanged.
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException | RuntimeException ignored) {}
        }
    }

    /** Cheap structural verification before any cached bytecode reaches SPIR-V reflection. Not a shader validator. */
    static boolean sane(byte[] data) {
        if (data.length < 20 || (data.length & 3) != 0) return false;
        var words = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (words.getInt(0) != 0x07230203) return false;
        int version = words.getInt(4), bound = words.getInt(12);
        if (version < 0x10000 || version > 0x10600 || (version & 255) != 0 || bound <= 0 || bound > 0x3fffff
                || words.getInt(16) != 0) return false;
        for(int p = 20; p < data.length;) {
            int count = words.getInt(p) >>> 16;
            if (count == 0 || count > (data.length - p) / 4) return false;
            p += count * 4;
        }
        return true;
    }
}
