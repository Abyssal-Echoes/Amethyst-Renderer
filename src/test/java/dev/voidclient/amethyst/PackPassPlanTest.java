package dev.voidclient.amethyst;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PackPassPlanTest {
    @Test void onlyStaticOverridesThatStillApplyArePlanned() {
        var lookedAt = new ArrayList<String>();
        var candidates = new ArrayList<String>();
        var result = PackPassPlan.overrides(List.of("depthtex0","colortex2","colortex5","gtexture"),
            s -> { lookedAt.add(s); return s.startsWith("colortex") || s.equals("gtexture") ? "static-"+s : null; },
            s -> { candidates.add(s); return s.equals("colortex5"); });
        assertEquals(4, lookedAt.size());
        assertEquals(List.of("colortex2","colortex5","gtexture"),candidates);
        assertEquals(Map.of("colortex2","static-colortex2","gtexture","static-gtexture"),result);
    }

    @Test void masksMatchThePreviousPerFrameFlipRulesAcrossTargetLayouts() {
        var rand = new Random(807045053224792883L);
        for (int round=0; round<300; round++) {
            int n=16; int[][] sizes=new int[n][2]; boolean[] present=new boolean[n]; int[] read=new int[n], reference=new int[n];
            var forced=new HashMap<String,Boolean>(); boolean prepare=rand.nextBoolean();
            for(int i=0;i<n;i++) {sizes[i][0]=1+rand.nextInt(2);sizes[i][1]=1+rand.nextInt(2);present[i]=rand.nextBoolean();
                read[i]=reference[i]=rand.nextInt(2);if(rand.nextInt(4)==0)forced.put("test.colortex"+i,rand.nextBoolean());}
            int[] targets=rand.ints(1+rand.nextInt(8),0,n).toArray();boolean[] swap=new boolean[n];
            for(int i=0;i<targets.length;i++){int t=targets[i];if((!prepare||i==0)&&Arrays.equals(sizes[t],sizes[targets[0]]))swap[t]=true;}
            for(int i=0;i<n;i++){Boolean override=forced.get("test.colortex"+i);if(override!=null&&present[i])swap[i]=override;
                if(swap[i])reference[i]=1-reference[i];}
            int mask=PackPassPlan.flipMask(targets,sizes,prepare,"test",forced,i->present[i]);
            PackPassPlan.flip(mask,read);assertArrayEquals(reference,read);
        }
    }
}
