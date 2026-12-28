package dev.voidclient.amethyst;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.LoggerFactory;

/**
 * Stores the voxel tiles of one dimension at every level, on disk, and builds the coarser levels from the
 * finer ones. Columns arrive from any thread and are written by one worker thread, nearest-first batches at a
 * time. Tiles can be read from any thread.
 */
final class VoxelStore implements AutoCloseable {
    private static final int CACHED_TILES = 24;
    private static final AtomicInteger INGESTED = new AtomicInteger();

    final int minY;
    final int worldHeight;
    /** The level's sea level (the top of the sea), or Integer.MIN_VALUE if not known. */
    volatile int seaLevel = Integer.MIN_VALUE;
    final Biomes biomes;
    final Path folder;
    private final TileFile[] files = new TileFile[VoxelData.LEVELS];
    private final ExecutorService worker;
    private final ConcurrentLinkedQueue<Column> incoming = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final LongOpenHashSet chunks = new LongOpenHashSet();
    /** Decoded tiles the worker changed recently. Worker thread only. */
    private final List<Long2ObjectLinkedOpenHashMap<int[]>> cache = new ArrayList<>();
    /** By level, a tile that fell out of the cache, whose memory the next one takes. Worker thread only. */
    private final int[][] dropped = new int[VoxelData.LEVELS][];
    /** By level, where a coarser tile is put together. Worker thread only. */
    private final int[][] building = new int[VoxelData.LEVELS][];
    private volatile boolean closed;
    private volatile int pending;
    /** Coarser tiles waiting to be rebuilt, by level, so a burst of chunks rewrites each once. Worker only. */
    private final LongOpenHashSet[] dirty = new LongOpenHashSet[VoxelData.LEVELS];
    private final ConcurrentLinkedQueue<Received> receiving = new ConcurrentLinkedQueue<>();
    /** Tiles a server sent, by level, with the server's hash of each. */
    private final Long2IntOpenHashMap[] received = new Long2IntOpenHashMap[VoxelData.LEVELS];
    /** Tiles the server said hold nothing, by level. Not kept: it may know more next time. */
    private final LongOpenHashSet[] empty = new LongOpenHashSet[VoxelData.LEVELS];
    private volatile boolean anyReceived;
    private volatile boolean opened;
    private long nextPropagation;

    /** One chunk column at full detail, 16 by 16 by the world height, indexed {@code (y * 16 + z) * 16 + x}. */
    record Column(int chunkX, int chunkZ, int[] voxels) {}

    /** A tile of any level from a server, and the server's hash of it. */
    record Received(int level, int tileX, int tileZ, int[] voxels, int hash) {}

    VoxelStore(Path folder, int minY, int worldHeight) {
        this.folder = folder;
        this.minY = minY;
        this.worldHeight = worldHeight;
        this.biomes = new Biomes(folder.resolve("biomes.txt"));
        for (int level = 0; level < VoxelData.LEVELS; level++) {
            cache.add(new Long2ObjectLinkedOpenHashMap<>());
            dirty[level] = new LongOpenHashSet();
            received[level] = new Long2IntOpenHashMap();
            empty[level] = new LongOpenHashSet();
        }
        worker = Executors.newSingleThreadExecutor(runnable -> Thread.ofPlatform().name("Amethyst voxel store")
            .daemon(true).priority(Thread.MIN_PRIORITY + 1).unstarted(runnable));
        worker.execute(this::open);
    }

    static int ingested() {
        return INGESTED.get();
    }

    /** Columns waiting to be written. */
    int pending() {
        return pending + incoming.size() + receiving.size();
    }

    /** Whether submitted columns are still written. */
    boolean accepting() {
        return !closed;
    }

    boolean hasChunk(int chunkX, int chunkZ) {
        synchronized (chunks) {
            return chunks.contains(ChunkPos.pack(chunkX, chunkZ));
        }
    }

    void submit(Column column) {
        if (closed) {
            return;
        }
        incoming.add(column);
        if (scheduled.compareAndSet(false, true)) {
            worker.execute(this::drain);
        }
    }

    void receive(Received tile) {
        if (closed) {
            return;
        }
        receiving.add(tile);
        if (scheduled.compareAndSet(false, true)) {
            worker.execute(this::drain);
        }
    }

    /** Runs on the storing thread, after the columns submitted so far are stored. */
    void afterStoring(Runnable action) {
        try {
            if (!closed) worker.execute(action);
        } catch (RejectedExecutionException ignored) {
            // Closed on another thread just now.
        }
    }

    /** Whether the files have been opened, so an empty answer means there is nothing. */
    boolean opened() {
        return opened;
    }

    /** The server's hash of a tile it sent, or 0. */
    int receivedHash(int level, int tileX, int tileZ) {
        var map = received[level];
        synchronized (map) {
            return map.get(ChunkPos.pack(tileX, tileZ));
        }
    }

    /** Remembers that the server has nothing for a tile, so nothing waits for it. */
    void empty(int level, int tileX, int tileZ) {
        synchronized (empty[level]) {
            empty[level].add(ChunkPos.pack(tileX, tileZ));
        }
    }

    /** Whether a chunk's terrain is stored: seen by this client, or sent by a server at any level. */
    boolean knows(int chunkX, int chunkZ) {
        if (hasChunk(chunkX, chunkZ)) return true;
        for (int level = 0; anyReceived && level < VoxelData.LEVELS; level++) {
            if (receivedHash(level, chunkX >> level + 1, chunkZ >> level + 1) != 0) return true;
        }
        return false;
    }

    /** Whether all chunks under a tile were seen by this client. */
    boolean hasChunks(int level, int tileX, int tileZ) {
        int side = 2 << level;
        synchronized (chunks) {
            for (int z = 0; z < side; z++) {
                for (int x = 0; x < side; x++) {
                    if (!chunks.contains(ChunkPos.pack(tileX * side + x, tileZ * side + z))) return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether a unit lacks tiles for which a server sent a coarser one: they exist and are on their way, so until
     * then the coarser terrain should show there.
     */
    boolean awaits(int level, int unitX, int unitZ) {
        var file = files[level];
        if (!anyReceived || file == null) return false;
        int side = VoxelData.UNIT_TILES;
        int missing = file.missing(unitX, unitZ);
        for (; missing != 0; missing &= missing - 1) {
            int bit = Integer.numberOfTrailingZeros(missing);
            int x = unitX * side + bit % side;
            int z = unitZ * side + bit / side;
            synchronized (empty[level]) {
                if (empty[level].contains(ChunkPos.pack(x, z))) continue;
            }
            for (int up = 1; level + up < VoxelData.LEVELS; up++) {
                if (receivedHash(level + up, x >> up, z >> up) != 0) return true;
            }
        }
        return false;
    }

    /** A tile as it is stored, or null. */
    byte[] stored(int level, int tileX, int tileZ) {
        var file = files[level];
        return file == null ? null : file.read(ChunkPos.pack(tileX, tileZ));
    }

    /** Changes whenever the tile changes. Zero means it holds nothing. */
    int version(int level, int tileX, int tileZ) {
        var file = files[level];
        return file == null ? 0 : file.version(ChunkPos.pack(tileX, tileZ));
    }

    int unitVersion(int level, int x, int z) {
        var file = files[level];
        return file == null ? 0 : file.unitVersion(x, z);
    }

    /** Returns a decoded tile, using {@code target} when it fits, or null when the tile holds nothing. */
    int[] read(int level, int tileX, int tileZ, int[] target) {
        var file = files[level];
        if (file == null) {
            return null;
        }
        byte[] data = file.read(ChunkPos.pack(tileX, tileZ));
        return data == null ? null : VoxelData.decode(data, target);
    }

    private void open() {
        try {
            Files.createDirectories(folder);
            // The known chunks first: once a tile file is set its tiles can be read, and their chunks must be known.
            var known = folder.resolve("chunks.bin");
            if (Files.isRegularFile(known)) {
                var bytes = Files.readAllBytes(known);
                var buffer = ByteBuffer.wrap(bytes);
                synchronized (chunks) {
                    while (buffer.remaining() >= Long.BYTES) {
                        chunks.add(buffer.getLong());
                    }
                }
            }
            openReceived();
            for (int level = 0; level < VoxelData.LEVELS; level++) {
                files[level] = new TileFile(folder.resolve("level" + level + ".bin"));
            }
            opened = true;
        } catch (IOException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not open distant terrain voxels in {}", folder,
                exception);
            closed = true;
        }
    }

    /** Which tiles came from a server, as records of level, tile and hash. The last one of a tile counts. */
    private void openReceived() throws IOException {
        var file = folder.resolve("received.bin");
        if (!Files.isRegularFile(file)) return;
        var buffer = ByteBuffer.wrap(Files.readAllBytes(file));
        while (buffer.remaining() >= 13) {
            int level = buffer.get();
            long tile = buffer.getLong();
            int hash = buffer.getInt();
            if (level < 0 || level >= VoxelData.LEVELS) break;
            synchronized (received[level]) {
                received[level].put(tile, hash);
            }
            anyReceived = true;
        }
        int kept = 0;
        for (var map : received) kept += map.size();
        // Tiles sent again leave their old records behind.
        if (buffer.capacity() / 13 > 2 * kept + 1024) {
            var records = ByteBuffer.allocate(13 * kept);
            for (int level = 0; level < VoxelData.LEVELS; level++) {
                for (var entry : received[level].long2IntEntrySet()) {
                    records.put((byte) level).putLong(entry.getLongKey()).putInt(entry.getIntValue());
                }
            }
            var temporary = folder.resolve("received.bin.tmp");
            Files.write(temporary, records.array());
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Stores what a server sent. Columns it knows nothing of keep what was there. */
    private void store(List<Received> tiles) throws IOException {
        var records = ByteBuffer.allocate(13 * tiles.size());
        for (var tile : tiles) {
            long key = ChunkPos.pack(tile.tileX, tile.tileZ);
            int level = tile.level;
            var stored = cached(level, tile.tileX, tile.tileZ, VoxelData.tileVolume(worldHeight, level));
            if (overlay(tile.voxels, stored) || files[level].version(key) == 0) {
                files[level].write(key, VoxelData.encode(stored));
                if (level + 1 < VoxelData.LEVELS) dirty[level + 1].add(parent(tile.tileX, tile.tileZ));
            }
            synchronized (received[level]) {
                received[level].put(key, tile.hash);
            }
            anyReceived = true;
            records.put((byte) level).putLong(key).putInt(tile.hash);
            files[level].compactIfWasteful();
        }
        Files.write(folder.resolve("received.bin"), records.array(), StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
    }

    /**
     * Copies the columns of a tile that hold anything; returns whether that changed the target. A column
     * known to be empty still has sky light, so one of only zeros is unknown.
     */
    static boolean overlay(int[] from, int[] to) {
        int area = VoxelData.TILE * VoxelData.TILE;
        boolean changed = false;
        for (int column = 0; column < area; column++) {
            boolean known = false;
            for (int i = from.length - area + column; i >= 0 && !known; i -= area) known = from[i] != 0;
            if (!known) continue;
            for (int i = column; i < from.length; i += area) {
                changed |= to[i] != from[i];
                to[i] = from[i];
            }
        }
        return changed;
    }

    private static long parent(int tileX, int tileZ) {
        return ChunkPos.pack(Math.floorDiv(tileX, 2), Math.floorDiv(tileZ, 2));
    }

    private void drain() {
        try {
            while (!closed) {
                var batch = new HashMap<Long, List<Column>>();
                Column column;
                int count = 0;
                while (count < 256 && (column = incoming.poll()) != null) {
                    long key = ChunkPos.pack(Math.floorDiv(column.chunkX, 2), Math.floorDiv(column.chunkZ, 2));
                    batch.computeIfAbsent(key, ignored -> new ArrayList<>()).add(column);
                    count++;
                }
                var tiles = new ArrayList<Received>();
                for (Received tile; tiles.size() < 32 && (tile = receiving.poll()) != null; ) tiles.add(tile);
                if (count == 0 && tiles.isEmpty()) {
                    break;
                }
                pending = count + tiles.size();
                try {
                    // Sent terrain first: a chunk this client has seen itself is newer.
                    if (!tiles.isEmpty()) store(tiles);
                    write(batch);
                } finally {
                    pending = 0;
                }
                if (System.nanoTime() - nextPropagation >= 0) {
                    propagate();
                }
            }
            propagate();
        } catch (RuntimeException | IOException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Could not store distant terrain voxels", exception);
        } finally {
            scheduled.set(false);
            if (!(incoming.isEmpty() && receiving.isEmpty()) && !closed && scheduled.compareAndSet(false, true)) {
                worker.execute(this::drain);
            }
        }
    }

    private void write(Map<Long, List<Column>> batch) throws IOException {
        int height = VoxelData.height(worldHeight, 0);
        var added = ByteBuffer.allocate(Long.BYTES * 1024);
        for (var entry : batch.entrySet()) {
            long key = entry.getKey();
            int tileX = ChunkPos.getX(key);
            int tileZ = ChunkPos.getZ(key);
            var tile = cached(0, tileX, tileZ, VoxelData.tileVolume(worldHeight, 0));
            boolean changed = false;
            for (var column : entry.getValue()) {
                int offsetX = Math.floorMod(column.chunkX, 2) * 16;
                int offsetZ = Math.floorMod(column.chunkZ, 2) * 16;
                for (int y = 0; y < height; y++) {
                    for (int z = 0; z < 16; z++) {
                        int from = (y * 16 + z) * 16;
                        int to = VoxelData.index(offsetX, y, offsetZ + z);
                        if (!Arrays.equals(column.voxels, from, from + 16, tile, to, to + 16)) {
                            System.arraycopy(column.voxels, from, tile, to, 16);
                            changed = true;
                        }
                    }
                }
                Voxelizer.recycle(column.voxels);
                long chunk = ChunkPos.pack(column.chunkX, column.chunkZ);
                boolean added0;
                synchronized (chunks) {
                    added0 = chunks.add(chunk);
                }
                if (added0) {
                    if (!added.hasRemaining()) {
                        appendChunks(added);
                    }
                    added.putLong(chunk);
                }
                INGESTED.incrementAndGet();
            }
            // Chunks come in both when they load and when they unload, mostly unchanged. Writing those again would
            // rebuild every distant mesh over them for nothing.
            if (!changed && files[0].version(key) != 0) continue;
            files[0].write(key, VoxelData.encode(tile));
            dirty[1].add(parent(tileX, tileZ));
        }
        appendChunks(added);
        files[0].compactIfWasteful();
    }

    /**
     * Rebuilds each changed coarser tile from the four tiles below it. Where those hold nothing the coarser tile
     * keeps what it had: a server sends only the levels a distance needs.
     */
    private void propagate() throws IOException {
        nextPropagation = System.nanoTime() + 3_000_000_000L;
        for (int level = 1; level < VoxelData.LEVELS; level++) {
            var dirty = new LongOpenHashSet(this.dirty[level]);
            this.dirty[level].clear();
            if (dirty.isEmpty()) continue;
            int childHeight = VoxelData.height(worldHeight, level - 1);
            int parentHeight = VoxelData.height(worldHeight, level);
            for (long key : dirty) {
                int tileX = ChunkPos.getX(key);
                int tileZ = ChunkPos.getZ(key);
                if (building[level] == null) building[level] = new int[VoxelData.tileVolume(worldHeight, level)];
                var built = building[level];
                Arrays.fill(built, 0);
                for (int quarter = 0; quarter < 4; quarter++) {
                    int childX = tileX * 2 + (quarter & 1);
                    int childZ = tileZ * 2 + (quarter >> 1);
                    var child = cachedOrNull(level - 1, childX, childZ);
                    if (child != null) {
                        VoxelData.downsample(child, childHeight, built, parentHeight, quarter & 1, quarter >> 1);
                    }
                }
                var parent = cached(level, tileX, tileZ, built.length);
                if (!overlay(built, parent) && files[level].version(key) != 0) continue;
                files[level].write(key, VoxelData.encode(parent));
                if (level + 1 < VoxelData.LEVELS) this.dirty[level + 1].add(parent(tileX, tileZ));
            }
            files[level].compactIfWasteful();
        }
    }

    private void appendChunks(ByteBuffer added) throws IOException {
        if (added.position() == 0) {
            return;
        }
        Files.write(folder.resolve("chunks.bin"), Arrays.copyOf(added.array(), added.position()),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        added.clear();
    }

    private int[] cached(int level, int tileX, int tileZ, int volume) {
        var tile = cachedOrNull(level, tileX, tileZ);
        if (tile == null) {
            tile = dropped[level];
            dropped[level] = null;
            if (tile == null || tile.length != volume) {
                tile = new int[volume];
            } else {
                Arrays.fill(tile, 0);
            }
            remember(level, ChunkPos.pack(tileX, tileZ), tile);
        }
        return tile;
    }

    private int[] cachedOrNull(int level, int tileX, int tileZ) {
        long key = ChunkPos.pack(tileX, tileZ);
        var map = cache.get(level);
        var tile = map.getAndMoveToLast(key);
        if (tile == null) {
            tile = read(level, tileX, tileZ, dropped[level]);
            if (tile != null) {
                if (tile == dropped[level]) dropped[level] = null;
                remember(level, key, tile);
            }
        }
        return tile;
    }

    private void remember(int level, long key, int[] tile) {
        var map = cache.get(level);
        map.putAndMoveToLast(key, tile);
        while (map.size() > CACHED_TILES) {
            dropped[level] = map.removeFirst();
        }
    }

    @Override
    public void close() {
        closed = true;
        incoming.clear();
        receiving.clear();
        worker.execute(() -> {
            for (var file : files) {
                if (file != null) {
                    file.close();
                }
            }
        });
        worker.shutdown();
    }

    /** Waits up to a time for {@link #close} to finish writing and closing the files; whether it did. */
    boolean awaitClosed(long millis) throws InterruptedException {
        return worker.awaitTermination(millis, TimeUnit.MILLISECONDS);
    }

    /**
     * An append-only file of tiles. The newest record of a tile wins; the file is compacted when opened. One thread
     * writes, compacts and closes it; any thread reads. Readers share a lock, so mesh builders do not wait for each
     * other, and writers hold it alone only to switch over, not while they copy. Versions have a lock of their own:
     * the render thread asks for them, and must never wait for the disk.
     */
    static final class TileFile {
        private final ReentrantReadWriteLock lock =
            new ReentrantReadWriteLock();
        private final Path path;
        private final Long2LongOpenHashMap index = new Long2LongOpenHashMap();
        private final Long2IntOpenHashMap versions = new Long2IntOpenHashMap();
        private FileChannel channel;
        private long end;
        private long live;

        TileFile(Path path) throws IOException {
            this.path = path;
            if (Files.isRegularFile(path)) {
                scan();
                if (end > 2 * live + (8L << 20)) {
                    compact();
                }
            }
            channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE);
            end = channel.size();
            for (long key : index.keySet()) {
                versions.put(key, 1);
            }
        }

        private void scan() throws IOException {
            long position = 0;
            try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 1 << 16))) {
                while (true) {
                    long key;
                    int length;
                    try {
                        key = input.readLong();
                        length = input.readInt();
                    } catch (EOFException done) {
                        break;
                    }
                    if (length < 0 || length >= (1 << 24)) {
                        break;
                    }
                    try {
                        input.skipNBytes(length);
                    } catch (EOFException cut) {
                        break;
                    }
                    long old = index.put(key, (position + 12) << 24 | length);
                    if (old != 0) {
                        live -= old & 0xffffff;
                    }
                    live += length;
                    position += 12 + length;
                }
            }
            end = position;
            // Drop a record cut short by a crash.
            if (Files.size(path) != position) {
                try (var truncate = FileChannel.open(path, StandardOpenOption.WRITE)) {
                    truncate.truncate(position);
                }
            }
        }

        private void compact() throws IOException {
            var moved = new Long2LongOpenHashMap();
            var temporary = copyLive(moved);
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            index.clear();
            index.putAll(moved);
        }

        /** Copies the newest record of every tile to a new file, and their places in it to {@code moved}. */
        private Path copyLive(Long2LongOpenHashMap moved) throws IOException {
            var temporary = path.resolveSibling(path.getFileName() + ".tmp");
            try (var source = FileChannel.open(path, StandardOpenOption.READ);
                    var target = FileChannel.open(temporary, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                long position = 0;
                for (var entry : index.long2LongEntrySet()) {
                    long location = entry.getLongValue();
                    int length = (int) (location & 0xffffff);
                    var record = ByteBuffer.allocate(12 + length);
                    record.putLong(entry.getLongKey()).putInt(length);
                    source.read(record, location >>> 24);
                    record.flip();
                    while (record.hasRemaining()) {
                        target.write(record);
                    }
                    moved.put(entry.getLongKey(), (position + 12) << 24 | length);
                    position += 12 + length;
                }
            }
            return temporary;
        }

        /** Rewrites the file without replaced records once they make up most of it. */
        void compactIfWasteful() throws IOException {
            if (channel == null || end < 3 * live + (32L << 20)) {
                return;
            }
            var moved = new Long2LongOpenHashMap();
            var temporary = copyLive(moved);
            lock.writeLock().lock();
            try {
                channel.close();
                try {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                    index.clear();
                    index.putAll(moved);
                } finally {
                    // Also when the move failed: the old file and its index are still good.
                    channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
                        StandardOpenOption.WRITE);
                    end = channel.size();
                }
            } finally {
                lock.writeLock().unlock();
            }
        }

        int version(long key) {
            synchronized (versions) {
                return versions.get(key);
            }
        }

        int unitVersion(int x, int z) {
            int sum = 0;
            int side = VoxelData.UNIT_TILES;
            synchronized (versions) {
                for (int dz = 0; dz < side; dz++) {
                    for (int dx = 0; dx < side; dx++) {
                        sum += versions.get(ChunkPos.pack(x * side + dx, z * side + dz));
                    }
                }
            }
            return sum;
        }

        /** The tiles of a unit that hold nothing, one bit each in row order. */
        int missing(int x, int z) {
            int mask = 0;
            int side = VoxelData.UNIT_TILES;
            synchronized (versions) {
                for (int i = 0; i < side * side; i++) {
                    if (versions.get(ChunkPos.pack(x * side + i % side, z * side + i / side)) == 0) mask |= 1 << i;
                }
            }
            return mask;
        }

        byte[] read(long key) {
            lock.readLock().lock();
            try {
                long location = index.get(key);
                if (location == 0 || channel == null) {
                    return null;
                }
                var data = ByteBuffer.allocate((int) (location & 0xffffff));
                long position = location >>> 24;
                while (data.hasRemaining()) {
                    if (channel.read(data, position + data.position()) < 0) {
                        return null;
                    }
                }
                return data.array();
            } catch (IOException exception) {
                return null;
            } finally {
                lock.readLock().unlock();
            }
        }

        void write(long key, byte[] data) throws IOException {
            if (channel == null) {
                return;
            }
            var record = ByteBuffer.allocate(12 + data.length);
            record.putLong(key).putInt(data.length).put(data).flip();
            // Past the end, where nothing reads until the index points there.
            long position = end;
            while (record.hasRemaining()) {
                position += channel.write(record, position);
            }
            lock.writeLock().lock();
            try {
                long old = index.put(key, (end + 12) << 24 | data.length);
                if (old != 0) {
                    live -= old & 0xffffff;
                }
                live += data.length;
                end = position;
            } finally {
                lock.writeLock().unlock();
            }
            synchronized (versions) {
                versions.addTo(key, 1);
            }
        }

        void close() {
            lock.writeLock().lock();
            try {
                if (channel != null) {
                    channel.close();
                }
            } catch (IOException ignored) {
                // Nothing is lost: every record was written when it was made.
            } finally {
                channel = null;
                lock.writeLock().unlock();
            }
        }
    }

    /** Numbers the biomes of a dimension, so a voxel can name its biome in 8 bits. Thread-safe. */
    static final class Biomes {
        private final Path file;
        private final List<String> names = new ArrayList<>();
        private final Map<String, Integer> numbers = new HashMap<>();

        Biomes(Path file) {
            this.file = file;
            try {
                if (Files.isRegularFile(file)) {
                    for (var line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                        if (!line.isBlank() && names.size() < 256) {
                            numbers.put(line.trim(), names.size());
                            names.add(line.trim());
                        }
                    }
                }
            } catch (IOException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Could not read {}", file, exception);
            }
        }

        synchronized int number(String name) {
            var known = numbers.get(name);
            if (known != null) {
                return known;
            }
            if (names.size() >= 256) {
                return 0;
            }
            int number = names.size();
            names.add(name);
            numbers.put(name, number);
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, name + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
            } catch (IOException exception) {
                LoggerFactory.getLogger("Amethyst Renderer").warn("Could not write {}", file, exception);
            }
            return number;
        }

        /** The names from a number on. */
        synchronized List<String> from(int first) {
            return List.copyOf(names.subList(Math.min(first, names.size()), names.size()));
        }

        synchronized String name(int number) {
            return number < names.size() ? names.get(number) : null;
        }
    }
}
