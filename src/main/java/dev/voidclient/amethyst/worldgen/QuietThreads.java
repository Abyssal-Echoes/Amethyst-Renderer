package dev.voidclient.amethyst.worldgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.Locale;
import org.slf4j.LoggerFactory;

/**
 * Keeps long background work off the fast cores of processors that have two kinds, so they stay free for the thread
 * that draws. Windows only: a wish the system follows while those cores have room. Elsewhere, and on processors with
 * one kind of core, nothing changes.
 */
public final class QuietThreads {
    private static final int ENTRY_ID = 8, ENTRY_CLASS = 18;
    /** Fewer slow cores than this would hold the work up. */
    private static final int ENOUGH = 4;

    private QuietThreads() {}

    private static final class Cores {
        /** The numbers of the slow cores, or null. */
        static final int[] SLOW = find();

        private static int[] find() {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) return null;
            try (var arena = Arena.ofConfined()) {
                var ask = function("GetSystemCpuSetInformation", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
                var length = arena.allocate(ValueLayout.JAVA_INT);
                int ignored = (int) ask.invokeExact(MemorySegment.NULL, 0, length, MemorySegment.NULL, 0);
                int bytes = length.get(ValueLayout.JAVA_INT, 0);
                if (bytes <= 0) return null;
                var info = arena.allocate(bytes, 8);
                if ((int) ask.invokeExact(info, bytes, length, MemorySegment.NULL, 0) == 0) return null;
                int slowest = Integer.MAX_VALUE, fastest = -1;
                for (int at = 0; at < bytes; at += info.get(ValueLayout.JAVA_INT, at)) {
                    int kind = info.get(ValueLayout.JAVA_BYTE, at + ENTRY_CLASS);
                    slowest = Math.min(slowest, kind);
                    fastest = Math.max(fastest, kind);
                }
                if (slowest == fastest) return null;
                var ids = new ArrayList<Integer>();
                for (int at = 0; at < bytes; at += info.get(ValueLayout.JAVA_INT, at)) {
                    if (info.get(ValueLayout.JAVA_BYTE, at + ENTRY_CLASS) == slowest) {
                        ids.add(info.get(ValueLayout.JAVA_INT, at + ENTRY_ID));
                    }
                }
                return ids.size() < ENOUGH ? null : ids.stream().mapToInt(Integer::intValue).toArray();
            } catch (Throwable unavailable) {
                LoggerFactory.getLogger("Amethyst Renderer").debug("Cannot tell the processor's cores apart", unavailable);
                return null;
            }
        }
    }

    private static MethodHandle function(String name, FunctionDescriptor type) {
        var kernel = SymbolLookup.libraryLookup("kernel32", Arena.global());
        return Linker.nativeLinker().downcallHandle(kernel.find(name).orElseThrow(), type);
    }

    /** How many slow cores there are, 0 for a processor with one kind. */
    public static int slowCores() {
        return Cores.SLOW == null ? 0 : Cores.SLOW.length;
    }

    /** Asks for the calling thread to run on the slow cores from now on. */
    public static void settle() {
        if (Cores.SLOW == null) return;
        try (var arena = Arena.ofConfined()) {
            var thread = (MemorySegment) function("GetCurrentThread", FunctionDescriptor.of(ValueLayout.ADDRESS)).invokeExact();
            int done = (int) function("SetThreadSelectedCpuSets", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)).invokeExact(thread,
                    arena.allocateFrom(ValueLayout.JAVA_INT, Cores.SLOW), Cores.SLOW.length);
        } catch (Throwable unavailable) {
            LoggerFactory.getLogger("Amethyst Renderer").debug("Cannot choose the cores of a thread", unavailable);
        }
    }
}
