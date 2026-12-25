package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ColorsTest {
    @Test
    void shadingKeepsTheAlpha() {
        assertEquals(0xff000000, Colors.shade(0xff336699, 0));
        assertEquals(0xff336699, Colors.shade(0xff336699, 255));
        assertEquals(0xff19334c, Colors.shade(0xff336699, 128));
    }
}
