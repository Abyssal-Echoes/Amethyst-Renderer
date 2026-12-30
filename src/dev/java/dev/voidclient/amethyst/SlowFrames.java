package dev.voidclient.amethyst;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.util.profiling.metrics.MetricCategory;
import org.slf4j.LoggerFactory;

/**
 * Finds what the slowest frames do. With {@code -Damethyst.debug.slowFrames=from,seconds} it times the game's own
 * profiler sections on the render thread, and logs for each section how much longer it took in the slowest 1% of
 * frames than in an ordinary one. Section times leave out the sections inside them.
 */
public final class SlowFrames implements ProfilerFiller {
    private static final String[] SPEC = System.getProperty("amethyst.debug.slowFrames", "").split(",");
    private static final double FROM = SPEC.length == 2 ? Double.parseDouble(SPEC[0]) : -1.0;
    private static final double SECONDS = SPEC.length == 2 ? Double.parseDouble(SPEC[1]) : 0.0;
    private static final SlowFrames INSTANCE = new SlowFrames();
    private static final List<GarbageCollectorMXBean> COLLECTORS = ManagementFactory.getGarbageCollectorMXBeans();

    /** One frame: when it began, how long it took, whether garbage was collected, and each section's own time. */
    private record Frame(double at, long nanos, long pause, long[] own) {}

    /** A section by its name and the one around it. */
    private static final class Node {
        final String path;
        final int index;
        final Node parent;
        final Map<String, Node> inside = new HashMap<>();
        long entered;
        long children;

        Node(String path, int index, Node parent) {
            this.path = path;
            this.index = index;
            this.parent = parent;
        }
    }

    private final List<Node> nodes = new ArrayList<>();
    private final Node root = node("", null);
    private final List<Frame> frames = new ArrayList<>();
    private Node current = root;
    private long[] own = new long[512];
    private long collected;
    private boolean reported;

    private SlowFrames() {}

    private Node node(String name, Node parent) {
        var node = new Node(parent == null ? "frame" : parent.path + "/" + name, nodes.size(), parent);
        nodes.add(node);
        return node;
    }

    /** The profiler to use this frame: this one while measuring, else the game's. */
    public static ProfilerFiller choose(ProfilerFiller original) {
        double elapsed = FROM < 0.0 ? -1.0 : DevShots.elapsed();
        if (elapsed < FROM || INSTANCE.reported || FROM < 0.0) return original;
        if (elapsed > FROM + SECONDS) {
            INSTANCE.report();
            return original;
        }
        return INSTANCE;
    }

    @Override public void startTick() {
        java.util.Arrays.fill(own, 0L);
        current = root;
        root.children = 0L;
        root.entered = System.nanoTime();
    }

    @Override public void endTick() {
        long now = System.nanoTime();
        long total = now - root.entered;
        own[0] = total - root.children;
        long pauses = 0L;
        for (var collector : COLLECTORS) pauses += Math.max(0L, collector.getCollectionTime());
        frames.add(new Frame(DevShots.elapsed(), total, collected == 0L ? 0L : pauses - collected, own.clone()));
        collected = pauses;
    }

    @Override public void push(String name) {
        var node = current.inside.get(name);
        if (node == null) {
            node = node(name, current);
            current.inside.put(name, node);
            if (node.index >= own.length) own = java.util.Arrays.copyOf(own, own.length * 2);
        }
        node.children = 0L;
        node.entered = System.nanoTime();
        current = node;
    }

    @Override public void pop() {
        var node = current;
        if (node.parent == null) return;
        long took = System.nanoTime() - node.entered;
        own[node.index] += took - node.children;
        node.parent.children += took;
        current = node.parent;
    }

    @Override public void push(Supplier<String> name) { push(name.get()); }
    @Override public void popPush(String name) { pop(); push(name); }
    @Override public void popPush(Supplier<String> name) { pop(); push(name.get()); }
    @Override public void markForCharting(MetricCategory category) {}
    @Override public void incrementCounter(String name, int amount) {}
    @Override public void incrementCounter(Supplier<String> name, int amount) {}

    private static double mean(List<Frame> frames, int index) {
        return frames.stream().mapToLong(frame -> index < frame.own.length ? frame.own[index] : 0L).average().orElse(0.0) * 1e-6;
    }

    private void report() {
        reported = true;
        var log = LoggerFactory.getLogger("Amethyst Slow Frames");
        var sorted = new ArrayList<>(frames);
        sorted.sort(Comparator.comparingLong(Frame::nanos).reversed());
        int count = Math.max(1, sorted.size() / 100);
        var slow = sorted.subList(0, count);
        var usual = sorted.subList(sorted.size() / 4, sorted.size() * 3 / 4);
        double slowMs = slow.stream().mapToLong(Frame::nanos).average().orElse(0) * 1e-6;
        double usualMs = usual.stream().mapToLong(Frame::nanos).average().orElse(0) * 1e-6;
        log.info(String.format(Locale.ROOT, "%d frames, usual %.3f ms, slowest 1%% %.3f ms, worst %.2f ms, %d of %d slow frames with a collection",
            sorted.size(), usualMs, slowMs, sorted.getFirst().nanos * 1e-6, slow.stream().filter(f -> f.pause > 0).count(), count));
        record Row(String path, double slow, double usual, long frames) {}
        var rows = new ArrayList<Row>();
        for (var node : nodes) {
            double usually = mean(usual, node.index);
            long times = slow.stream().filter(f -> node.index < f.own.length && f.own[node.index] * 1e-6 > usually + 0.3).count();
            rows.add(new Row(node.path, mean(slow, node.index), usually, times));
        }
        rows.sort(Comparator.comparingDouble(row -> row.usual - row.slow));
        for (var row : rows.subList(0, Math.min(22, rows.size()))) {
            log.info(String.format(Locale.ROOT, "+%.3f ms (%.3f, usually %.3f), long in %d: %s", row.slow - row.usual, row.slow,
                row.usual, row.frames, row.path));
        }
        // The slow frames one by one, as time:length:largest section.
        var line = new StringBuilder();
        var times = new TreeSet<Frame>(Comparator.comparingDouble(Frame::at));
        times.addAll(slow);
        int written = 0;
        for (var frame : times) {
            int largest = 0;
            for (int i = 0; i < frame.own.length; i++) if (frame.own[i] > frame.own[largest]) largest = i;
            String path = nodes.get(largest).path;
            line.append(String.format(Locale.ROOT, "%.2f:%.1f:%s  ", frame.at, frame.nanos * 1e-6, path.substring(path.lastIndexOf('/') + 1)));
            if (++written >= 80) break;
        }
        log.info("{}", line);
    }
}
