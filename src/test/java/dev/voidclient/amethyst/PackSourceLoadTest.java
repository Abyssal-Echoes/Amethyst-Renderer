package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackSourceLoadTest {
    private static final String FRAGMENT = "#version 120\n#include \"/common.glsl\"\nvoid main() { gl_FragColor = value; }";

    @Test void sharedIncludeIsReadOnceButEachStageStillHasItsOwnMacros() throws IOException {
        var files = Map.of("/common.glsl", "#ifdef BRIGHT\nvec4 value = vec4(1.0);\n#else\nvec4 value = vec4(0.5);\n#endif",
            "/composite.fsh", FRAGMENT.replace("#include", "#define BRIGHT\n#include"), "/final.fsh", FRAGMENT);
        var counts = new HashMap<String, Integer>();
        var pack = ShaderPack.read("test", new ShaderPack.Source() {
            public List<String> files() { return List.copyOf(files.keySet()); }
            public String read(String path) { counts.merge(path, 1, Integer::sum); return files.get(path); }
        }, "minecraft:overworld", Map.of());
        assertEquals(1, counts.get("/common.glsl"));
        assertTrue(pack.stages.stream().filter(s -> s.name().equals("composite")).findFirst().orElseThrow().fragment().contains("vec4(1.0)"));
        assertTrue(pack.stages.stream().filter(s -> s.name().equals("final")).findFirst().orElseThrow().fragment().contains("vec4(0.5)"));
    }

    @Test void aReloadSeesNewFileContentsAndNewOptionValues(@TempDir Path game) throws IOException {
        var root = Files.createDirectories(game.resolve("shaderpacks/test/shaders"));
        Files.writeString(root.resolve("final.fsh"), FRAGMENT);
        String shared = "#define BOUND 1 // [1 2]\nconst float marker = 0.125;\nvec4 value = vec4(BOUND);";
        Files.writeString(root.resolve("common.glsl"), shared);
        var first = ShaderPack.load(game, "test", "minecraft:overworld", Map.of(), Map.of("BOUND", "2"));
        Files.writeString(root.resolve("common.glsl"), shared.replace("0.125", "0.25"));
        var second = ShaderPack.load(game, "test", "minecraft:overworld", Map.of(), Map.of());
        assertTrue(first.stages.getFirst().fragment().contains("#define BOUND 2"));
        assertTrue(first.stages.getFirst().fragment().contains("0.125"));
        assertTrue(second.stages.getFirst().fragment().contains("#define BOUND 1"));
        assertTrue(second.stages.getFirst().fragment().contains("0.25"));
    }
}
