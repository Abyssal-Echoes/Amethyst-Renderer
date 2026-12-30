package dev.voidclient.amethyst;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.security.MessageDigest;
import java.util.function.Supplier;

/**
 * Cache of pure graphics-program translation (not compiled modules, descriptors or driver handles).
 * Input has already been preprocessed; options, pack edits, includes, world, features, GPU macros and
 * shader variant are represented in that source and defines. Capture the full custom-uniform and storage
 * layout; custom uniforms preserve their ordering, lookup-only storage maps are sorted. The installed-code/runtime fingerprint is shared with the SPIR-V cache.
 */
final class PackTranslationCache {
    private static final int CAP = 4 << 20;
    private static final int MAX_FIELDS = 4096;
    private static final boolean PROFILE = Boolean.getBoolean("amethyst.loadProfile");

    private static final class Configured {
        static final PackSpirvDiskCache DISK = create();
        private static PackSpirvDiskCache create() {
            var disk = PackSpirvDiskCache.configuredTranslation();
            if (disk != null) {
                try {
                    // Drain bounded asynchronous writes during ordinary process shutdown, never on a render frame.
                    Runtime.getRuntime().addShutdownHook(Thread.ofPlatform()
                        .name("Amethyst translation cache close").unstarted(disk::close));
                } catch (IllegalStateException | SecurityException unavailable) {
                    disk.close();
                    return null;
                }
            }
            return disk;
        }
    }

    static PackTranslator.Program translate(String vertex, String geometry, String fragment, String defines,
            PackTranslator.Mode mode, List<PackTranslator.Custom> customs, int version) {
        Supplier<PackTranslator.Program> original =
            () -> PackTranslator.translateUncached(vertex, geometry, fragment, defines, mode, customs, version);
        var disk = Configured.DISK;
        if (disk == null) return original.get();
        int maxVaryings;
        try {
            // link() packs varyings differently depending on this physical-device limit, not just GLSL defines.
            maxVaryings = PackStorage.maxVaryings();
        } catch (RuntimeException | LinkageError unavailable) {
            return original.get();
        }
        if (maxVaryings <= 0) return original.get();
        return load(disk, vertex, geometry, fragment, defines, mode, customs, version,
            PackTranslator.STORAGE.get(), maxVaryings, original);
    }

    static PackTranslator.Program load(PackSpirvDiskCache disk, String vertex, String geometry, String fragment,
            String defines, PackTranslator.Mode mode, List<PackTranslator.Custom> customs, int version,
            PackTranslator.Storage storage, int maxVaryings, Supplier<PackTranslator.Program> original) {
        if (disk == null) return original.get();
        byte[] key = null;
        try {
            // No large input allocation for unbounded/malformed packs. Cache misses use the exact same translator.
            long chars = length(vertex) + length(geometry) + length(fragment) + length(defines);
            if (chars <= CAP && customs.size() <= MAX_FIELDS && storage.images().size() <= MAX_FIELDS
                    && storage.samplers().size() <= MAX_FIELDS) {
                for (var custom : customs) chars += length(custom.name()) + length(custom.type()) + length(custom.expression());
                if (chars <= CAP) {
                    key = key(disk, vertex, geometry, fragment, defines, mode, customs, version, storage, maxVaryings);
                    var program = disk.readTranslation(key, CAP);
                    if (program != null) {
                        profile(true);
                        return program;
                    }
                }
            }
        } catch (RuntimeException | LinkageError unavailable) {
            key = null; // Cache problems are not shader failures.
        }
        var translated = original.get();
        if (key != null && translated != null && translated.storageProblem() == null) {
            try {
                byte[] blob = encode(translated);
                if (blob != null) disk.scheduleWrite(key, blob);
            } catch (RuntimeException | LinkageError unavailable) {
                // Return the valid translation even if the cache cannot store it.
            }
            profile(false);
        }
        return translated;
    }

    private static void profile(boolean hit) {
        if (PROFILE) org.slf4j.LoggerFactory.getLogger("Amethyst Renderer")
            .info("TranslationCache {}", hit ? "hit" : "miss");
    }

    private static long length(String value) { return value == null ? 0 : value.length(); }

    static byte[] key(PackSpirvDiskCache disk, String vertex, String geometry, String fragment, String defines,
            PackTranslator.Mode mode, List<PackTranslator.Custom> customs, int version, PackTranslator.Storage storage,
            int maxVaryings) {
        var hash = disk.keyStart();
        // Keep null distinct from the empty stage, and use length-prefixed UTF-16 for exact input code units.
        PackSpirvDiskCache.text(hash, vertex);
        PackSpirvDiskCache.text(hash, geometry);
        PackSpirvDiskCache.text(hash, fragment);
        PackSpirvDiskCache.text(hash, defines);
        PackSpirvDiskCache.text(hash, mode.name());
        PackSpirvDiskCache.integer(hash, version);
        PackSpirvDiskCache.integer(hash, maxVaryings);
        PackSpirvDiskCache.integer(hash, customs.size());
        for (var custom : customs) {
            PackSpirvDiskCache.text(hash, custom.type());
            PackSpirvDiskCache.text(hash, custom.name());
            PackSpirvDiskCache.text(hash, custom.expression());
        }
        storageKey(hash, storage.images());
        storageKey(hash, storage.samplers());
        return hash.digest();
    }

    private static void storageKey(MessageDigest hash, Map<String, Integer> values) {
        PackSpirvDiskCache.integer(hash, values.size());
        // These maps are only queried by key in the translator, not traversed for emitted shader order.
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            PackSpirvDiskCache.text(hash, entry.getKey());
            PackSpirvDiskCache.integer(hash, entry.getValue());
        });
    }

    // Explicit, size-bounded data format (never Java object deserialization). It is deliberately allowed to
    // decline unusual programs, preserving their ordinary uncached translation. No mutable CPU or GPU object
    // is shared between pipelines. Only storage-successful graphics programs have a payload.
    static byte[] encode(PackTranslator.Program program) {
        if (program.storageProblem() != null || program.vertex() == null || program.fragment() == null
                || program.samplers().size() > MAX_FIELDS || program.targets().length > MAX_FIELDS
                || program.samplerTypes().size() != program.samplers().size()
                || !new ArrayList<>(program.samplerTypes().keySet()).equals(program.samplers())
                || length(program.vertex()) + length(program.fragment()) + length(program.geometry()) > CAP) return null;
        try {
            var bytes = new ByteArrayOutputStream(8192);
            try (var out = new DataOutputStream(bytes)) {
                string(out, bytes, program.vertex());
                string(out, bytes, program.geometry());
                string(out, bytes, program.fragment());
                out.writeInt(program.targets().length);
                for (int target : program.targets()) {
                    if (target < 0 || target > 255) return null;
                    out.writeInt(target);
                }
                out.writeInt(program.samplers().size());
                for (var sampler : program.samplers()) {
                    string(out, bytes, sampler);
                    string(out, bytes, program.samplerTypes().get(sampler));
                }
            }
            return bytes.size() <= CAP ? bytes.toByteArray() : null;
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    private static void string(DataOutputStream out, ByteArrayOutputStream buffer, String value) throws IOException {
        if (value == null) { out.writeInt(-1); return; }
        if (value.length() > CAP - buffer.size() - 4) throw new IOException("Oversized string");
        // Preserve exact generated text. Decline an artifact if UTF-8 would silently substitute a character.
        var data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length > CAP - buffer.size() - 4 || !new String(data, StandardCharsets.UTF_8).equals(value))
            throw new IOException("Invalid or oversized string");
        out.writeInt(data.length);
        out.write(data);
    }

    private static String string(DataInputStream input, boolean nullable) throws IOException {
        int n = input.readInt();
        if (n == -1 && nullable) return null;
        if (n < 0 || n > CAP || n > input.available()) throw new IOException("Invalid text length");
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(input.readNBytes(n))).toString();
    }

    static PackTranslator.Program decode(byte[] payload) {
        if (payload == null || payload.length > CAP || payload.length < 20) return null;
        try (var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            var vertex = string(input, false);
            var geometry = string(input, true);
            var fragment = string(input, false);
            int n = input.readInt();
            if (n < 0 || n > MAX_FIELDS || n > input.available() / Integer.BYTES) return null;
            int[] targets = new int[n];
            for (int i = 0; i < n; i++) {
                targets[i] = input.readInt();
                if (targets[i] < 0 || targets[i] > 255) return null;
            }
            n = input.readInt();
            if (n < 0 || n > MAX_FIELDS || n > input.available() / (2 * Integer.BYTES)) return null;
            var samplers = new ArrayList<String>(n);
            var types = new LinkedHashMap<String, String>();
            for (int i = 0; i < n; i++) {
                var name = string(input, false);
                var type = string(input, false);
                if (name.isEmpty() || type.isEmpty() || types.putIfAbsent(name, type) != null) return null;
                samplers.add(name);
            }
            if (input.read() != -1) return null;
            return new PackTranslator.Program(vertex, fragment, samplers, targets, types, null, geometry);
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    static boolean sane(byte[] payload) { return decode(payload) != null; }
}
