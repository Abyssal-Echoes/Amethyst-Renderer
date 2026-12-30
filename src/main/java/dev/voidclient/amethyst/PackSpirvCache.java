package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.function.Supplier;
import net.minecraft.client.renderer.ShaderDefines;
import org.lwjgl.system.MemoryUtil;

/** A bounded cache of pristine CPU SPIR-V, scoped to one Minecraft shader compiler. No GPU objects or reflection. */
public final class PackSpirvCache {
    private static final long DEFAULT_BUDGET = 48L << 20;
    private static final long MAX_ENTRY = 4L << 20;
    private static final int MAX_ENTRIES = 512;
    private static final Pattern PACK_NAME = Pattern.compile("^(amethyst_renderer:shaderpack/)[0-9]+/(.+)$");
    // All pack includes have already been expanded. Do not cache other source providers, unresolved includes, or
    // name-sensitive preprocessing. Conservatively check comments and inactive preprocessor branches too.
    private static final Pattern NAME_SENSITIVE = Pattern.compile("(?m)^\\h*#\\h*(?:include|line)\\b|\\b__FILE__\\b");

    /** Compiler options that affect shaderc output. The cache instance belongs to the compiler, not a device handle. */
    public record Environment(boolean zeroToOne, boolean drawParameters, boolean explicitDepth,
            String backend, String vendor, String renderer, String driver) {}

    private record Key(String label, String text, ShaderType type, List<Map.Entry<String, String>> values,
            List<String> flags, Environment environment) {
        static Key of(String label, String text, ShaderType type, ShaderDefines defines, Environment environment) {
            var values = new ArrayList<Map.Entry<String, String>>();
            // Preserve declaration order as well as exact names and values. No equality based on a truncated hash.
            defines.values().forEach((name, value) -> values.add(Map.entry(name, value)));
            return new Key(label, text, type, List.copyOf(values), List.copyOf(defines.flags()), environment);
        }
        byte[] diskKey(PackSpirvDiskCache disk) {
            var hash = disk.keyStart();
            PackSpirvDiskCache.text(hash, label); PackSpirvDiskCache.text(hash, text);
            PackSpirvDiskCache.text(hash, type.name());
            PackSpirvDiskCache.integer(hash, values.size());
            for (var entry : values) { PackSpirvDiskCache.text(hash, entry.getKey()); PackSpirvDiskCache.text(hash, entry.getValue()); }
            PackSpirvDiskCache.integer(hash, flags.size());
            for (var flag : flags) PackSpirvDiskCache.text(hash, flag);
            PackSpirvDiskCache.integer(hash, environment.zeroToOne() ? 1 : 0);
            PackSpirvDiskCache.integer(hash, environment.drawParameters() ? 1 : 0);
            PackSpirvDiskCache.integer(hash, environment.explicitDepth() ? 1 : 0);
            PackSpirvDiskCache.text(hash, environment.backend()); PackSpirvDiskCache.text(hash, environment.vendor());
            PackSpirvDiskCache.text(hash, environment.renderer()); PackSpirvDiskCache.text(hash, environment.driver());
            return hash.digest();
        }
        long inputBytes() {
            long chars = (long) label.length() + text.length();
            for (var entry : values) chars += (long) entry.getKey().length() + entry.getValue().length();
            for (var flag : flags) chars += flag.length();
            return chars * 2 + 1024L + (values.size() + flags.size()) * 64L;
        }
    }

    @FunctionalInterface
    public interface Compile {
        SpvModule run(String label, String text, ShaderType type, ShaderDefines defines, ShaderSource source)
            throws ShaderCompileException;
    }

    private record Entry(byte[] bytes, long size) {}
    private final long budget;
    private PackSpirvDiskCache disk;
    private Supplier<PackSpirvDiskCache> diskFactory;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long size;
    private volatile boolean closed;

    public PackSpirvCache() { this(defaultBudget(), PackSpirvDiskCache::configured); }
    private static long defaultBudget() { return Math.clamp(Long.getLong("amethyst.spirvCacheMiB", DEFAULT_BUDGET >> 20), 0, 128) << 20; }
    PackSpirvCache(long bytes) { this(bytes, (Supplier<PackSpirvDiskCache>) null); }
    PackSpirvCache(long bytes, PackSpirvDiskCache disk) { this(bytes, () -> disk); }
    PackSpirvCache(long bytes, Supplier<PackSpirvDiskCache> diskFactory) {
        budget = Math.max(0, bytes);
        this.diskFactory = budget == 0 ? null : diskFactory;
    }

    /** Hash installed compiler/mod binaries only on the first eligible pack shader miss, not vanilla/GL startup. */
    private synchronized PackSpirvDiskCache disk() {
        if (closed) return null;
        if (diskFactory != null) {
            var pending = diskFactory;
            diskFactory = null; // Failure is a permanent memory-only fallback for this compiler.
            var resolved = pending.get();
            if (closed) { if (resolved != null) resolved.close(); return null; }
            disk = resolved;
        }
        return disk;
    }

    public SpvModule compile(String name, String text, ShaderType type, ShaderDefines defines, ShaderSource source,
            Environment environment, boolean packSource, Compile original) throws ShaderCompileException {
        if (closed || budget == 0 || !packSource || environment == null || !"Vulkan".equalsIgnoreCase(environment.backend())
                || text == null || (long) text.length() * 2 > Math.min(budget, MAX_ENTRY)) {
            return original.run(name, text, type, defines, source);
        }
        var match = PACK_NAME.matcher(name);
        if (!match.matches() || nameSensitive(text) || defines.values().entrySet().stream()
                .anyMatch(entry -> nameSensitive(entry.getKey()) || nameSensitive(entry.getValue()))
                || defines.flags().stream().anyMatch(PackSpirvCache::nameSensitive)) {
            return original.run(name, text, type, defines, source);
        }
        // Debug info emitted by shaderc includes the file name. Use the logical pack program name, not the renderer's
        // ephemeral build serial, so identical source also gives identical debug info on a reload. The pipeline ID
        // itself remains the renderer's unique ID. Label-dependent sources above always use the original compiler.
        String label = match.group(1) + "cached/" + match.group(2);
        var key = Key.of(label, text, type, defines, environment);
        if (key.inputBytes() > Math.min(budget, MAX_ENTRY)) return original.run(name, text, type, defines, source);
        var cached = lookup(key);
        byte[] diskKey = null;
        PackSpirvDiskCache files = null;
        if (cached == null) {
            try {
                files = disk();
                if (files != null) {
                    diskKey = key.diskKey(files);
                    cached = files.read(diskKey, (int) (Math.min(budget, MAX_ENTRY) - key.inputBytes()));
                    if (cached != null) remember(key, cached);
                }
            } catch (RuntimeException | LinkageError unavailable) { diskKey = null; cached = null; }
        }
        if (cached != null) {
            var nativeBytes = MemoryUtil.memAlloc(cached.length);
            // PipelineBuilder may mutate descriptor bindings and always closes its modules. Give it its own native
            // memory and a fresh module so neither its SPIR-V nor its reflection can escape into another pipeline.
            try {
                nativeBytes.put(cached).flip();
                return new SPIRVModule(nativeBytes, type);
            } catch (RuntimeException | Error failure) {
                MemoryUtil.memFree(nativeBytes);
                throw failure;
            }
        }
        // Let independent misses compile without locking the shared cache. Only successful, fully owned bytecode is
        // stored. A cancelled pack can leave valid immutable code, never a partial module or a pipeline handle.
        var module = original.run(label, text, type, defines, source);
        if (module != null) {
            var code = module.spv();
            long bytes = key.inputBytes() + code.remaining();
            if (bytes <= Math.min(budget, MAX_ENTRY) && code.remaining() != 0 && !closed) {
                var copy = new byte[code.remaining()];
                code.duplicate().get(copy);
                remember(key, copy);
                if (diskKey != null && !closed) {
                    try { files.scheduleWrite(diskKey, copy); }
                    catch (RuntimeException | LinkageError unavailable) {} // The successful native module is still returned.
                }
            }
        }
        return module;
    }

    private static boolean nameSensitive(String text) {
        if (text.contains("##") || text.contains("\\\n") || text.contains("\\\r")) return true;
        if (!ShaderPack.FAST_SOURCE || text.contains("__FILE__")) return NAME_SENSITIVE.matcher(text).find();
        // Reject only impossible matches. The existing matcher still decides line anchors, boundaries,
        // and any unusual whitespace; keep exactly the same handling for source-name-dependent shaders.
        for (int i = text.indexOf('#'); i >= 0; i = text.indexOf('#', i + 1)) {
            int k = i + 1;
            while (k < text.length() && (text.charAt(k) == ' ' || text.charAt(k) == '\t')) k++;
            if (k < text.length() && (text.charAt(k) >= 128 || text.startsWith("include", k) || text.startsWith("line", k)))
                return NAME_SENSITIVE.matcher(text).find();
        }
        return false;
    }

    private synchronized byte[] lookup(Key key) {
        var entry = entries.get(key);
        return entry == null ? null : entry.bytes();
    }

    private void remember(Key key, byte[] copy) {
        long bytes = key.inputBytes() + copy.length;
        if (bytes > Math.min(budget, MAX_ENTRY) || copy.length == 0) return;
        synchronized (this) {
            if (closed) return;
            var previous = entries.put(key, new Entry(copy, bytes));
            if (previous != null) size -= previous.size();
            size += bytes;
            while (size > budget || entries.size() > MAX_ENTRIES) {
                size -= entries.pollFirstEntry().getValue().size();
            }
        }
    }

    /** The owning compiler is closing. In-flight successful compilations may not repopulate the cache. */
    public void close() {
        PackSpirvDiskCache files;
        synchronized (this) {
            closed = true;
            entries.clear();
            size = 0;
            diskFactory = null;
            files = disk;
            disk = null;
        }
        if (files != null) files.close();
    }

    synchronized long bytes() { return size; }
    synchronized int entries() { return entries.size(); }
}
