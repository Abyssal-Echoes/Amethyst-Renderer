package dev.voidclient.amethyst;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class MenuLayoutTest {
    @Test
    void followsTheGuiScale() {
        // 1280 by 720 GUI units at scale 2 is a 2560 by 1440 window.
        for (int guiScale = 1; guiScale <= 6; guiScale++) {
            var menu = MenuLayout.fit(2560 / guiScale, 1440 / guiScale, guiScale);
            assertEquals(guiScale, menu.scale());
            assertEquals(1.0F, menu.zoom());
        }
    }

    @Test
    void drawsSmallerOnlyWhenTheWindowIsTooSmall() {
        // 854 by 480 at GUI scale 4 leaves 213 by 120 units, too little for the controls.
        var menu = MenuLayout.fit(213, 120, 4);
        assertEquals(2, menu.scale());
        assertEquals(0.5F, menu.zoom());
    }

    @Test
    void allNinePagesFitAtEveryGuiScaleIncludingSmallWindowsAndUltrawide() {
        for (int[] size : new int[][] {{320, 240}, {854, 480}, {1280, 720}, {1600, 900}, {2560, 1440}, {3440, 1440}}) {
            for (int guiScale = 1; guiScale <= 8; guiScale++) {
                var menu = MenuLayout.fit(size[0] / guiScale, size[1] / guiScale, guiScale);
                int w = size[0] / guiScale * guiScale, h = size[1] / guiScale * guiScale;
                assertTrue(menu.rowHeight() >= 18);
                assertTrue(menu.top() + 39 + 9 * menu.rowHeight() <= menu.bottom());
                assertTrue(menu.right() - menu.left() - menu.sidebar() > 215);
                assertTrue(menu.right() * menu.scale() < w);
                assertTrue(menu.bottom() * menu.scale() < h);
                assertTrue(menu.pageStep() > 0);
            }
        }
    }
}
