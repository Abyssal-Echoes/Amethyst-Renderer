package dev.voidclient.amethyst;

import java.nio.IntBuffer;
import java.util.Arrays;

/** A reusable list of packed {@code VkDrawIndexedIndirectCommand} values. */
final class CommandList {
    static final int INTS = 5;
    static final int BYTES = INTS * Integer.BYTES;

    private int[] data = new int[256 * INTS];
    private int length;

    int size() {
        return length / INTS;
    }

    void clear() {
        length = 0;
    }

    void add(int indexCount, int firstIndex, int baseVertex, int instance) {
        if (length == data.length) {
            data = Arrays.copyOf(data, data.length * 2);
        }
        data[length] = indexCount;
        data[length + 1] = 1;
        data[length + 2] = firstIndex;
        data[length + 3] = baseVertex;
        data[length + 4] = instance;
        length += INTS;
    }

    /** Compute this once per GPU allocation. The seventh group has no axis and is always visible. */
    static int faceMask(int[] ranges) {
        if (ranges == null) return 0;
        int mask = 0;
        for (int face = 0; face < 6; face++) {
            if (ranges[face] != ranges[face + 1]) mask |= 1 << face;
        }
        return mask;
    }

    /**
     * Adds a section's quads without the face groups in {@code culled}, joining neighboring groups.
     * Returns the largest index count that was added.
     */
    int addVisibleRanges(int[] ranges, int culled, int baseVertex, int instance) {
        int start = 0;
        int largest = 0;
        while (culled != 0) {
            int face = Integer.numberOfTrailingZeros(culled);
            culled &= culled - 1;
            largest = Math.max(largest, addQuads(start, ranges[face], baseVertex, instance));
            start = ranges[face + 1];
        }
        return Math.max(largest, addQuads(start, ranges[ranges.length - 1], baseVertex, instance));
    }

    private int addQuads(int start, int end, int baseVertex, int instance) {
        int count = (end - start) * 6;
        if (count > 0) {
            add(count, 0, baseVertex + start * 4, instance);
        }
        return count;
    }

    void writeTo(IntBuffer target, boolean reversed) {
        if (!reversed) {
            target.put(data, 0, length);
            return;
        }
        for (int command = length - INTS; command >= 0; command -= INTS) {
            target.put(data, command, INTS);
        }
    }
}
