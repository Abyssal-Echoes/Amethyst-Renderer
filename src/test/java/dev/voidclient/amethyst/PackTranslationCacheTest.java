package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;

import dev.voidclient.amethyst.PackTranslator.Custom;
import dev.voidclient.amethyst.PackTranslator.Mode;
import dev.voidclient.amethyst.PackTranslator.Program;
import dev.voidclient.amethyst.PackTranslator.Storage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackTranslationCacheTest {
    private static final String VERTEX = "varying vec2 texcoord;\nvoid main() { gl_Position=ftransform(); texcoord=gl_MultiTexCoord0.xy; }";
    private static final String FRAGMENT = "uniform sampler2D colortex0;\nvarying vec2 texcoord;\nvoid main() { gl_FragData[0]=texture2D(colortex0,texcoord); }";
    private static final List<Custom> CUSTOMS = List.of(new Custom("float", "customA", "frameTime"),
        new Custom("float", "customB", "customA"));
    private static final Storage STORAGE = new Storage(ordered("imageA", 0, "imageB", 1), Map.of("customTex", 0));
    private static LinkedHashMap<String,Integer> ordered(String a, int x, String b, int y) {
        var map = new LinkedHashMap<String,Integer>(); map.put(a,x); map.put(b,y); return map;
    }

    private static PackSpirvDiskCache disk(Path path, String identity) {
        return new PackSpirvDiskCache(path, identity, 64L << 20, false, PackSpirvDiskCache.Kind.TRANSLATED);
    }

    private static Program expected() {
        var samplers = new LinkedHashMap<String,String>();
        samplers.put("samplerZ", "sampler2D");
        samplers.put("samplerA", "samplerCube");
        return new Program("vertex\n// α", "fragment", new ArrayList<>(samplers.keySet()), new int[]{5, 0}, samplers, null, "geometry");
    }
    private static void same(Program expected, Program actual) {
        assertNotNull(actual);
        assertEquals(expected.vertex(), actual.vertex());
        assertEquals(expected.geometry(), actual.geometry());
        assertEquals(expected.fragment(), actual.fragment());
        assertArrayEquals(expected.targets(), actual.targets());
        assertEquals(expected.samplers(), actual.samplers());
        assertEquals(new ArrayList<>(expected.samplerTypes().entrySet()), new ArrayList<>(actual.samplerTypes().entrySet()));
        assertEquals(expected.storageProblem(), actual.storageProblem());
    }
    private static byte[] key(PackSpirvDiskCache d, String v, String g, String f, String defines,
                              Mode mode, List<Custom> customs, int version, Storage storage) {
        return PackTranslationCache.key(d, v, g, f, defines, mode, customs, version, storage, 28);
    }

    @Test void allInputsOrderingAndRuntimeIdentityArePartOfTheKey(@TempDir Path temp) {
        var d = disk(temp, "runtimeA");
        byte[] base = key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE);
        assertArrayEquals(base, key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE));
        assertArrayEquals(base, key(d,VERTEX,null,FRAGMENT,"",Mode.FULLSCREEN,CUSTOMS,450,
            new Storage(ordered("imageB",1,"imageA",0), Map.of("customTex",0))));
        for (byte[] changed : List.of(
                PackTranslationCache.key(d,VERTEX,null,FRAGMENT,"",Mode.FULLSCREEN,CUSTOMS,450,STORAGE,31),
                key(d, null, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE),
                key(d, VERTEX, "", FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT+"\n// edited include", "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "#define QUALITY 2\n", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FINAL, CUSTOMS, 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS.reversed(), 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, List.of(new Custom("float","customA","frameTime*2")), 450, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 460, STORAGE),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, new Storage(ordered("imageA",2,"imageB",1), Map.of("customTex",0))),
                key(d, VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS, 450, new Storage(STORAGE.images(), Map.of("customTex",1))),
                key(disk(temp,"runtimeB"), VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN, CUSTOMS,450, STORAGE),
                key(new PackSpirvDiskCache(temp, "runtimeA", 64L<<20), VERTEX,null,FRAGMENT,"", Mode.FULLSCREEN,CUSTOMS,450, STORAGE))) {
            assertFalse(Arrays.equals(base, changed));
        }
    }

    @Test void persistsExactOrderedProgramAndDoesNotShareMutableOutputs(@TempDir Path root) throws Exception {
        Path dir = root.resolve("cache");
        var calls = new AtomicInteger();
        var first = PackTranslationCache.load(disk(dir, "a"), VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN,
            CUSTOMS, 450, STORAGE, 28, () -> { calls.incrementAndGet(); return expected(); });
        same(expected(),first);
        first.targets()[0] = 123;
        first.samplers().clear(); first.samplerTypes().clear();
        var second = PackTranslationCache.load(disk(dir, "a"), VERTEX, null, FRAGMENT, "", Mode.FULLSCREEN,
            CUSTOMS, 450, STORAGE, 28, () -> { calls.incrementAndGet(); return expected(); });
        same(expected(),second);
        assertEquals(1,calls.get());
        assertEquals(1, countFiles(dir));
    }

    @Test void invalidPayloadWithValidOuterChecksumFallsBackAndIsReplaced(@TempDir Path root) throws Exception {
        var dir = root.resolve("cache");
        var calls = new AtomicInteger();
        Runnable load = () -> same(expected(), PackTranslationCache.load(disk(dir, "a"), VERTEX, null, FRAGMENT,
            "", Mode.FULLSCREEN, CUSTOMS, 450, STORAGE, 28, () -> { calls.incrementAndGet(); return expected(); }));
        load.run();
        var file = entry(dir);
        var record = Files.readAllBytes(file);
        ByteBuffer.wrap(record).putInt(76, Integer.MAX_VALUE);
        System.arraycopy(MessageDigest.getInstance("SHA-256").digest(Arrays.copyOfRange(record, 76, record.length)),0,record,44,32);
        Files.write(file,record);
        load.run();
        load.run();
        assertEquals(2,calls.get());
        var wrongMagic = Files.readAllBytes(file); wrongMagic[0] ^= 1;
        Files.write(file,wrongMagic); load.run();
        Files.write(file,new byte[]{1,2,3});load.run();
        load.run();
        assertEquals(4,calls.get());
    }

    @Test void checksPayloadTypeBoundsAndText() {
        byte[] payload = PackTranslationCache.encode(expected());
        assertNotNull(payload); same(expected(),PackTranslationCache.decode(payload));
        assertNull(PackTranslationCache.decode(Arrays.copyOf(payload,payload.length-1)));
        assertNull(PackTranslationCache.decode(Arrays.copyOf(payload,payload.length+1)));
        assertNull(PackTranslationCache.decode(new byte[5<<20]));
        byte[] brokenString = payload.clone(); brokenString[4]=(byte)0xff;
        assertNull(PackTranslationCache.decode(brokenString));
        assertNull(PackTranslationCache.encode(new Program("v", "f", List.of(), new int[0], Map.of(), "storage problem")));
        assertNull(PackTranslationCache.encode(new Program("\uD800", "f", List.of(),new int[0],Map.of())));
        assertFalse(PackSpirvDiskCache.sane(payload));
    }

    @Test void exactSizeBoundaryAndOversizedArtifactFallback() {
        int limit = 4 << 20;
        var program = new Program("v".repeat(limit - 21), "f", List.of(), new int[0], Map.of());
        byte[] encoded = PackTranslationCache.encode(program);
        assertNotNull(encoded);
        assertEquals(limit, encoded.length);
        same(program, PackTranslationCache.decode(encoded));
        assertNull(PackTranslationCache.encode(new Program(program.vertex()+"x","f",List.of(),new int[0],Map.of())));
    }

    @Test void blockedStorageIsJustARegularTranslation(@TempDir Path root) throws Exception {
        var file = Files.writeString(root.resolve("blocked"),"keep");
        var d = disk(file, "a");
        same(expected(),PackTranslationCache.load(d,VERTEX,null,FRAGMENT,"",Mode.FULLSCREEN,CUSTOMS,450,STORAGE,28,PackTranslationCacheTest::expected));
        assertEquals("keep", Files.readString(file));
    }

    @Test void realGraphicsTranslationIsExactlyReproducedOnFreshCacheInstance(@TempDir Path root) {
        var mode = Mode.FULLSCREEN;
        var storage = Storage.NONE;
        var actual = PackTranslator.translateUncached(VERTEX, null, FRAGMENT, "#define QUALITY 2\n", mode, List.of(), 450);
        var dir = root.resolve("real");
        same(actual,PackTranslationCache.load(disk(dir,"a"), VERTEX, null, FRAGMENT,"#define QUALITY 2\n",mode,List.of(),450,
            storage, 28, () -> actual));
        same(actual,PackTranslationCache.load(disk(dir,"a"), VERTEX, null, FRAGMENT,"#define QUALITY 2\n",mode,List.of(),450,
            storage, 28, () -> { throw new AssertionError("Unexpected translation on an exact cache hit"); }));
    }

    private static long countFiles(Path dir) throws Exception {
        try(var files = Files.walk(dir)) { return files.filter(p -> p.toString().endsWith(".trn")).count(); }
    }
    private static Path entry(Path dir) throws Exception {
        try(var files = Files.walk(dir)) { return files.filter(p -> p.toString().endsWith(".trn")).findFirst().orElseThrow(); }
    }
}
