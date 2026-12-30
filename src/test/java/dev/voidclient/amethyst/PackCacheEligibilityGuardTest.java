package dev.voidclient.amethyst;
import java.lang.reflect.Method;
import java.util.regex.Pattern;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
class PackCacheEligibilityGuardTest {
    @Test void exactRefAgainstDirectiveWhitespaceBoundariesAndUnicode() throws Exception {
        Method decision=PackSpirvCache.class.getDeclaredMethod("nameSensitive",String.class);
        decision.setAccessible(true);
        var original=Pattern.compile("(?m)^\\h*#\\h*(?:include|line)\\b|\\b__FILE__\\b");
        for (String prefix:List.of("", "x"," \t","//","//hello\n","\u2028","z\r\u00a0"))
          for(String space:List.of(""," ","\t"," \t","\u00a0","\u180e","\u2001","\u202f","\n","\f","é"))
            for(String token:List.of("line","line2","include","include_","line ","inc","LINE","xline","e\u0301"))
              for(String trail:List.of(" end","x__FILE__"," __FILE__","##","\\\r","\\\n")) {
                String s=prefix+"#"+space+token+trail;
                boolean old=s.contains("##")||s.contains("\\\n")||s.contains("\\\r")||original.matcher(s).find();
                assertEquals(old,decision.invoke(null,s),s);
              }
    }
}