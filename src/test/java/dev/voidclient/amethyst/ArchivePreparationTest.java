package dev.voidclient.amethyst;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class ArchivePreparationTest {
    @Test void zipIndexHonorsCaseOverridesAndSuffixRange(@TempDir Path temp) throws Exception {
        Path game=Files.createDirectories(temp.resolve("shaderpacks")), p=game.resolve("example.zip");
        try (var zip=FileSystems.newFileSystem(java.net.URI.create("jar:"+p.toUri()),Map.of("create","true"))) {
            var root=Files.createDirectories(zip.getPath("/outer/shaders"));Files.createDirectories(root.resolve("world0/nested"));
            Files.writeString(root.resolve("dimension.properties"),"dimension.world0=minecraft:overworld");
            for (var entry: List.of("deferred.csh","deferred_a.csh","deferred_z.csh","world0/deferred_z.csh",
                    "world0/deferred_x.csh","world0/nested/deferred_y.csh","deferred_q.CSH","Deferred_r.csh","deferred9_k.csh"))
                Files.writeString(root.resolve(entry),"#version 430\n// "+entry+"\nvoid main() {}");
            Files.writeString(root.resolve("world0/final.fsh"),"void main() {}");
        }
        var a=ShaderPack.load(temp,"example.zip","minecraft:overworld",Map.of());
        assertEquals(List.of("deferred","deferred_a","deferred_x","deferred_z"),a.computes.get("deferred").stream().map(ShaderPack.Compute::name).toList());
        assertTrue(a.computes.get("deferred").getLast().source().contains("world0/deferred_z.csh"));
        assertTrue(a.computes.containsKey("deferred9"));
    }
    @Test void noncanonicalDimensionKeepsFallbackProbe(@TempDir Path temp) throws Exception {
        Path game=Files.createDirectories(temp.resolve("shaderpacks")), p=game.resolve("example.zip");
        try (var zip=FileSystems.newFileSystem(java.net.URI.create("jar:"+p.toUri()),Map.of("create","true"))) {
            var root=Files.createDirectories(zip.getPath("/shaders/deep/world"));
            Files.writeString(zip.getPath("/shaders/dimension.properties"),"dimension.deep/./world=minecraft:overworld");
            Files.writeString(root.resolve("prepare_z.csh"),"// nested\nvoid main() {}");
        }
        var a=ShaderPack.load(temp,"example.zip","minecraft:overworld",Map.of());
        assertEquals("prepare_z",a.computes.get("prepare").getFirst().name());
    }
    @Test void immutableLexingDoesNotLeakMacroBranchOrCommentState() throws Exception {
        var lex=new PackPreprocessor.LinesCache();
        var include="#ifdef WHICH\nfloat v=1.;\n#else\nfloat v=2.;\n#endif\n/*\n#define HIDDEN\n*/\n#define A(x) x  /* secondary */\n#define A(x) x\n";
        var lookup=new PackPreprocessor.Source() {
            public String read(String p){return p.equals("/shared")?include:null;}
            public PackPreprocessor.LinesCache lexicalCache(){return lex;}
        };
        PackPreprocessor.Source raw=p->p.equals("/shared")?include:null;
        String r="#include \"shared\"\r\n#undef WHICH\r\n#include \"shared\"\n";
        for(var d:List.of(Map.of("WHICH",""),Map.<String,String>of())) {
            var expected=PackPreprocessor.process(r,"/final.fsh",raw,d);
            assertEquals(expected,PackPreprocessor.process(r,"/final.fsh",lookup,d));
        }
    }
}