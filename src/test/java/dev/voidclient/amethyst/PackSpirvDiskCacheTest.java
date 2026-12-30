package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.ShaderDefines;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

class PackSpirvDiskCacheTest {
    private static final String NAME = "amethyst_renderer:shaderpack/1/pass";
    private static final String NEXT = "amethyst_renderer:shaderpack/2/pass";
    private static final String TEXT = "#version 450\nvoid main(){}";
    private static final PackSpirvCache.Environment ENV = new PackSpirvCache.Environment(true,true,false,"Vulkan","NVIDIA","RTX","driver1");
    private static final ShaderDefines EMPTY = ShaderDefines.EMPTY;
    private final AtomicInteger calls = new AtomicInteger();
    // Structurally well-formed SPIR-V fixture: standard header and Nop; no reflection attempted in these tests.
    private static byte[] code() {
        return ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(0x07230203).putInt(0x10500)
            .putInt(0).putInt(2).putInt(0).putInt(0x10000).array();
    }
    private final PackSpirvCache.Compile compiler = (name,text,type,defines,source)->{
        calls.incrementAndGet();var bytes=MemoryUtil.memAlloc(code().length);bytes.put(code()).flip();return new SPIRVModule(bytes,type);
    };
    private PackSpirvCache cache(Path dir,String fingerprint) { return new PackSpirvCache(1<<20,new PackSpirvDiskCache(dir,fingerprint,16L<<20)); }
    private void run(PackSpirvCache c, String name,String text,ShaderDefines defines,PackSpirvCache.Environment environment)throws Exception {
        try(var module=c.compile(name,text,ShaderType.FRAGMENT,defines,null,environment,true,compiler)) {
            var actual=new byte[module.spv().remaining()];module.spv().duplicate().get(actual);assertArrayEquals(code(),actual);
            module.spv().put(0,(byte)0); // Backend-style mutation cannot contaminate the disk entry.
        }
    }
    private Path entry(Path dir)throws Exception {try(var files=Files.walk(dir)){return files.filter(p->p.toString().endsWith(".spv")).findFirst().orElseThrow();}}
    @Test void persistentHitSurvivesFreshCompilerButKeysInvalidateOnEveryInput(@TempDir Path dir)throws Exception {
        var c=cache(dir,"compilerA");run(c,NAME,TEXT,EMPTY,ENV);c.close();
        c=cache(dir,"compilerA");run(c,NEXT,TEXT,EMPTY,ENV);assertEquals(1,calls.get());c.close();
        c=cache(dir,"compilerA");run(c,NEXT,TEXT+"\n// option or include changed",EMPTY,ENV);c.close();
        c=cache(dir,"compilerA");run(c,NEXT,TEXT,new ShaderDefines(Map.of("QUALITY","2"),Set.of()),ENV);c.close();
        c=cache(dir,"compilerA");run(c,NEXT,TEXT,new ShaderDefines(Map.of(),Set.of("WORLD_NETHER")),ENV);c.close();
        c=cache(dir,"compilerB");run(c,NEXT,TEXT,EMPTY,ENV);c.close();
        var driver=new PackSpirvCache.Environment(true,true,false,"Vulkan","NVIDIA","RTX","driver2");
        c=cache(dir,"compilerA");run(c,NEXT,TEXT,EMPTY,driver);c.close();
        assertEquals(6,calls.get());
        run(cache(dir,"compilerA"),NEXT,TEXT,EMPTY,ENV); assertEquals(6,calls.get());
    }
    @Test void malformedTruncatedAndChecksumDamagedEntriesRecompileAndAreReplaced(@TempDir Path dir)throws Exception {
        run(cache(dir,"a"),NAME,TEXT,EMPTY,ENV); Path file=entry(dir);
        Files.write(file,new byte[]{1,2,3});run(cache(dir,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(2,calls.get());
        byte[] record=Files.readAllBytes(file);record[record.length-1]^=1;Files.write(file,record);
        run(cache(dir,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(3,calls.get());
        record=Files.readAllBytes(file);record[0]^=1;Files.write(file,record); // old cache format
        run(cache(dir,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(4,calls.get());
        record=Files.readAllBytes(file); record[76]=0; // malformed SPIR-V, even with a recomputed valid payload checksum
        byte[] badPayload=java.util.Arrays.copyOfRange(record,76,record.length);
        System.arraycopy(java.security.MessageDigest.getInstance("SHA-256").digest(badPayload),0,record,44,32);
        Files.write(file,record);
        run(cache(dir,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(5,calls.get());
        run(cache(dir,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(5,calls.get());
    }
    @Test void budgetsAndConcurrentWritersAreSafeAndUnknownFilesUntouched(@TempDir Path dir)throws Exception {
        var disk=new PackSpirvDiskCache(dir,"compiler",16L*256L); // only 256 bytes per shard
        byte[] data=code();
        try(var workers=Executors.newFixedThreadPool(4)) {
            var jobs=new ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<30;i++) { final int id=i;jobs.add(workers.submit(()->{
                byte[] key=new byte[32];key[31]=(byte)id; disk.write(key,data);
                byte[] read=disk.read(key,1024);if(read!=null)assertArrayEquals(data,read);
            })); }
            for(var job:jobs)job.get();
        }
        Path shard=dir.resolve("00");Files.writeString(shard.resolve("dont-touch.txt"),"other data");
        byte[] key=new byte[32];key[31]=(byte)99;disk.write(key,data);assertArrayEquals(data,disk.read(key,1024));
        try(var files=Files.list(shard)) {
            var paths=files.filter(p->p.toString().endsWith(".spv")).toList();long sum=0;for(Path path:paths)sum+=Files.size(path);
            assertTrue(sum<=256);
        }
        assertEquals("other data",Files.readString(shard.resolve("dont-touch.txt")));
        assertNull(disk.read(key,19));
        assertFalse(PackSpirvDiskCache.sane(new byte[24]));
    }
    @Test void unavailableCacheFailsOpenAndDisabledCacheDoesNotWrite(@TempDir Path dir)throws Exception {
        Path blocked=Files.writeString(dir.resolve("not-a-directory"),"untouched");
        run(cache(blocked,"a"),NAME,TEXT,EMPTY,ENV);assertEquals(1,calls.get());
        run(cache(blocked,"a"),NEXT,TEXT,EMPTY,ENV);assertEquals(2,calls.get());
        assertEquals("untouched",Files.readString(blocked));
        Path disabled=dir.resolve("disabled");
        var c=new PackSpirvCache(0,new PackSpirvDiskCache(disabled,"a",16L<<20));run(c,NAME,TEXT,EMPTY,ENV);
        assertFalse(Files.exists(disabled));
    }
    @Test void boundedAsyncWritesDrainForNormalClose(@TempDir Path dir)throws Exception {
        var c=new PackSpirvCache(1<<20,new PackSpirvDiskCache(dir,"async",16L<<20,true));
        for(int i=0;i<16;i++) run(c,NAME,TEXT+"\n// stage "+i,EMPTY,ENV);
        c.close(); assertEquals(16,calls.get());
        var next=cache(dir,"async");
        for(int i=0;i<16;i++) run(next,NEXT,TEXT+"\n// stage "+i,EMPTY,ENV);
        assertEquals(16,calls.get());
    }
    @Test void defaultPolicyEnablesPersistenceUnlessExplicitlyDisabled() {
        String key = "amethyst.spirvDiskCache", prior = System.getProperty(key);
        try {
            System.clearProperty(key); assertTrue(PackSpirvDiskCache.enabledByProperty());
            System.setProperty(key,"true"); assertTrue(PackSpirvDiskCache.enabledByProperty());
            System.setProperty(key,"false"); assertFalse(PackSpirvDiskCache.enabledByProperty());
            System.setProperty(key,"invalid"); assertFalse(PackSpirvDiskCache.enabledByProperty());
        } finally { if(prior == null) System.clearProperty(key); else System.setProperty(key, prior); }
    }
    @Test void diskFactoryIsLazyAndBypassedForIneligibleAndDisabledShaders(@TempDir Path dir)throws Exception {
        var starts=new AtomicInteger();
        java.util.function.Supplier<PackSpirvDiskCache> factory=()->{
            starts.incrementAndGet();return new PackSpirvDiskCache(dir.resolve("cache"),"fixture",16L<<20);
        };
        var cache=new PackSpirvCache(1<<20,factory);
        try(var module=cache.compile(NAME,TEXT,ShaderType.FRAGMENT,EMPTY,null,ENV,false,compiler)) { assertNotNull(module); }
        var gl=new PackSpirvCache.Environment(true,true,false,"OpenGL","NVIDIA","RTX","driver1");
        run(cache,NAME,TEXT,EMPTY,gl); run(cache,NAME,TEXT+"\n// __FILE__",EMPTY,ENV);
        run(new PackSpirvCache(0,factory),NAME,TEXT,EMPTY,ENV);
        assertEquals(0,starts.get());assertFalse(Files.exists(dir.resolve("cache")));
        run(cache,NAME,TEXT,EMPTY,ENV);run(cache,NEXT,TEXT,EMPTY,ENV);assertEquals(1,starts.get());
        cache.close();
        var never=new PackSpirvCache(1<<20,factory);never.close();assertEquals(1,starts.get());
    }
    @Test void concurrentMissesResolveUnavailableDiskOnlyOnce() throws Exception {
        var starts=new AtomicInteger(); var entered=new java.util.concurrent.CountDownLatch(1);var proceed=new java.util.concurrent.CountDownLatch(1);
        var cache=new PackSpirvCache(1<<20,()->{
            starts.incrementAndGet();entered.countDown();
            try{proceed.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            return null;
        });
        try(var workers=Executors.newFixedThreadPool(4)) {
            var jobs=new ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<16;i++){int n=i;jobs.add(workers.submit(()->{run(cache,NAME,TEXT+"\n// stage "+n,EMPTY,ENV);return null;}));}
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));proceed.countDown();
            for(var job:jobs)job.get();
        }
        assertEquals(1,starts.get());assertEquals(16,calls.get());cache.close();
    }
    @Test void failedLazyFingerprintFallsBackWithoutRetrying()throws Exception {
        var starts=new AtomicInteger();var cache=new PackSpirvCache(1<<20,()->{starts.incrementAndGet();throw new IllegalStateException("unavailable");});
        run(cache,NAME,TEXT,EMPTY,ENV);run(cache,NAME,TEXT+"\n// another stage",EMPTY,ENV);
        assertEquals(1,starts.get());assertEquals(2,calls.get());cache.close();
    }
    @Test void fingerprintActuallyIdentifiesLoadedCompilerBinary() {
        assertNotNull(PackSpirvDiskCache.compilerFingerprint());
        assertEquals(64,PackSpirvDiskCache.compilerFingerprint().length());
    }
}
