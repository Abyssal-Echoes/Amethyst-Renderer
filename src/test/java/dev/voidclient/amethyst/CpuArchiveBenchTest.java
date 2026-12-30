package dev.voidclient.amethyst;
import java.nio.file.*;
import java.util.*;
import jdk.jfr.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
/** QA only. New file system and source/pack graph per load; no driver or game process. */
class CpuArchiveBenchTest {
  @Test void profiled() throws Exception {
    String home=System.getenv("AMETHYST_CPU_BENCH");
    if(home==null) return;
    var ev=Path.of(home);
    var root=ev.getParent().getParent().resolve("packs");
    var defs=new LinkedHashMap<>(PackTranslator.STANDARD_DEFINES);
    defs.putAll(PackTranslator.graphicsCard("NVIDIA","NVIDIA"));
    defs.put("DISTANT_HORIZONS","");
    try(var r=new Recording(Configuration.getConfiguration("profile"))) {
      r.start();
      for(int round=0;round<6;round++) for(String name:List.of("ComplementaryUnbound_r5.9.3.zip","photon_v1.2a.zip")) {
        long t=System.nanoTime();
        try(var zip=FileSystems.newFileSystem(root.resolve(name))){
          Path s;try(var stream=Files.walk(zip.getPath("/"),3)){s=stream.filter(p->p.getFileName()!=null && p.getFileName().toString().equals("shaders")&&Files.isDirectory(p)).findFirst().orElseThrow();}
          var pack=ShaderPack.read(name,ShaderPack.source(s),"minecraft:overworld",defs);
          System.out.printf("CPU_BENCH %s %d %.3f %d %d%n",name,round,(System.nanoTime()-t)*1e-6,pack.stages.size(),pack.computePrograms.size());
        }
      }
      r.stop();r.dump(ev.resolve(System.getenv("AMETHYST_CPU_LABEL")+".jfr"));
    }
  }
}