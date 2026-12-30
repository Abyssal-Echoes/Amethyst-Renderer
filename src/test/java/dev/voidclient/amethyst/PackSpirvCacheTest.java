package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.ShaderDefines;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

class PackSpirvCacheTest {
    private static final String LABEL = "amethyst_renderer:shaderpack/1/pass";
    private static final String NEXT = "amethyst_renderer:shaderpack/2/pass";
    private static final String TEXT = "#version 450\nvoid main(){}";
    private static final PackSpirvCache.Environment VULKAN = new PackSpirvCache.Environment(true,true,false,"Vulkan","NVIDIA","RTX","driver1");
    private static final ShaderDefines EMPTY = ShaderDefines.EMPTY;
    private static final ShaderType FRAG = ShaderType.FRAGMENT;
    private final AtomicInteger calls = new AtomicInteger();
    private final PackSpirvCache.Compile compiler = (name, text, type, defines, source) -> {
        calls.incrementAndGet();
        var bytes = MemoryUtil.memAlloc(64);
        while (bytes.hasRemaining()) bytes.putInt(1234); bytes.flip();
        return new SPIRVModule(bytes, type);
    };
    private int compile(PackSpirvCache cache,String name,String text,ShaderType type,ShaderDefines defines,
            PackSpirvCache.Environment env,boolean pack) throws Exception {
        try (var module=cache.compile(name,text,type,defines,null,env,pack,compiler)) {
            return module.spv().getInt(0);
        }
    }

    @Test void reloadedShaderUsesAnIndependentPristineCopy() throws Exception {
        var cache = new PackSpirvCache(1<<20);
        try(var module = cache.compile(LABEL,TEXT,FRAG,EMPTY,null,VULKAN,true,compiler)) {
            module.spv().putInt(0, 0xDEADBEEF);
        }
        try(var module = cache.compile(NEXT,TEXT,FRAG,EMPTY,null,VULKAN,true,compiler)) {
            assertEquals(1234,module.spv().getInt(0)); module.spv().putInt(0,88);
        }
        assertEquals(1234,compile(cache,NEXT,TEXT,FRAG,EMPTY,VULKAN,true));
        assertEquals(1,calls.get());
    }

    @Test void changedStageSourceDefinesAndDriverHintsNeverHitTheOldEntry() throws Exception {
        var cache=new PackSpirvCache(1<<20);
        compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        compile(cache,NEXT,TEXT+"\n// option or include file changed",FRAG,EMPTY,VULKAN,true);
        compile(cache,NEXT,TEXT,ShaderType.VERTEX,EMPTY,VULKAN,true);
        compile(cache,NEXT,TEXT,FRAG,new ShaderDefines(Map.of("QUALITY","2"),Set.of()),VULKAN,true);
        compile(cache,NEXT,TEXT,FRAG,new ShaderDefines(Map.of(),Set.of("WORLD_NETHER")),VULKAN,true);
        compile(cache,NEXT,TEXT,FRAG,EMPTY,new PackSpirvCache.Environment(true,true,true,"Vulkan","NVIDIA","RTX","driver1"),true);
        compile(cache,NEXT,TEXT,FRAG,EMPTY,new PackSpirvCache.Environment(true,true,false,"Vulkan","NVIDIA","RTX","driver2"),true);
        compile(cache,NEXT,TEXT,FRAG,EMPTY,new PackSpirvCache.Environment(false,true,false,"Vulkan","NVIDIA","RTX","driver1"),true);
        assertEquals(8,calls.get());
        compile(cache,NEXT,TEXT,FRAG,EMPTY,VULKAN,true);
        assertEquals(8,calls.get());
    }

    @Test void includesAndNameSensitiveSourcesAndOtherBackendsAreNeverCached() throws Exception {
        var cache=new PackSpirvCache(1<<20);
        for (int i=0;i<2;i++) {
            compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,false);
            compile(cache,"minecraft:pipeline/vanilla",TEXT,FRAG,EMPTY,VULKAN,true);
            compile(cache,LABEL,TEXT+"\n# include \"/common.glsl\"",FRAG,EMPTY,VULKAN,true);
            compile(cache,LABEL,TEXT+"\n#line 20",FRAG,EMPTY,VULKAN,true);
            compile(cache,LABEL,TEXT+"\n// __FILE__",FRAG,EMPTY,VULKAN,true);
            compile(cache,LABEL,TEXT+"\n#define F(a,b) a ## b",FRAG,EMPTY,VULKAN,true);
            compile(cache,LABEL,TEXT,FRAG,new ShaderDefines(Map.of("FILE_MACRO","__FILE__"),Set.of()),VULKAN,true);
            compile(cache,LABEL,TEXT,FRAG,EMPTY,new PackSpirvCache.Environment(true,true,false,"OpenGL","NVIDIA","RTX","driver1"),true);
        }
        assertEquals(16,calls.get()); assertEquals(0,cache.entries());
    }

    @Test void failedOrCancelledCompileDoesNotPublishAnything() throws Exception {
        var cache=new PackSpirvCache(1<<20);
        assertThrows(ShaderCompileException.class,()->cache.compile(LABEL,TEXT,FRAG,EMPTY,null,VULKAN,true,
            (a,b,c,d,e)->{throw new ShaderCompileException("broken");}));
        assertThrows(java.util.concurrent.CancellationException.class,()->cache.compile(LABEL,TEXT,FRAG,EMPTY,null,VULKAN,true,
            (a,b,c,d,e)->{throw new java.util.concurrent.CancellationException();}));
        assertEquals(0,cache.entries()); compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true); assertEquals(1,calls.get());
    }

    @Test void boundedCacheEvictsAndSkipsOversizedShaders() throws Exception {
        var cache=new PackSpirvCache(3000);
        compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        compile(cache,LABEL,TEXT+"\n// changed",FRAG,EMPTY,VULKAN,true);
        compile(cache,LABEL,TEXT+"\n// different",FRAG,EMPTY,VULKAN,true);
        assertEquals(2,cache.entries()); assertTrue(cache.bytes()<=3000);
        compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true); assertEquals(4,calls.get());
        for(int i=0;i<2;i++) compile(cache,LABEL,"x".repeat(5000),FRAG,EMPTY,VULKAN,true);
        assertEquals(6,calls.get()); assertTrue(cache.bytes()<=3000);
        var disabled=new PackSpirvCache(0);
        compile(disabled,LABEL,TEXT,FRAG,EMPTY,VULKAN,true); compile(disabled,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        assertEquals(0,disabled.entries()); assertEquals(8,calls.get());
    }

    @Test void closingDropsBytesAndAnInFlightSuccessCannotRepublish() throws Exception {
        var cache=new PackSpirvCache(1<<20);
        compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        try(var module=cache.compile(LABEL,TEXT+"\n// other",FRAG,EMPTY,null,VULKAN,true,
                (name,text,type,defines,source)->{cache.close();return compiler.run(name,text,type,defines,source);})) {
            assertNotNull(module);
        }
        assertEquals(0,cache.entries()); assertEquals(0,cache.bytes());
        compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        assertEquals(0,cache.entries()); assertEquals(3,calls.get());
    }

    @Test void concurrentHitsGetIndependentlyMutableNativeBuffers() throws Exception {
        var cache=new PackSpirvCache(1<<20); compile(cache,LABEL,TEXT,FRAG,EMPTY,VULKAN,true);
        try (var pool=Executors.newFixedThreadPool(4)) {
            var jobs=new ArrayList<java.util.concurrent.Future<Integer>>();
            for(int i=0;i<64;i++) {
                final int n=i;
                jobs.add(pool.submit(()->{
                    try(var module=cache.compile(NEXT,TEXT,FRAG,EMPTY,null,VULKAN,true,compiler)){
                        int prior=module.spv().getInt(0); module.spv().putInt(0,n);return prior;
                    }
                }));
            }
            for(var job:jobs) assertEquals(1234,job.get());
        }
        assertEquals(1,calls.get());
    }
}
