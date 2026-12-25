package dev.voidclient.amethyst;

/**
 * Pixel-aligned menu sizing at Minecraft's GUI scale, like every other menu. Only when the window is too small for
 * the controls at that scale does the menu draw smaller.
 */
record MenuLayout(int width, int height, int left, int top, int right, int bottom, int sidebar,
        int scale, int maxScale, float zoom) {
    static MenuLayout fit(int guiWidth, int guiHeight, int hudScale) {
        int w = guiWidth * hudScale, h = guiHeight * hudScale;
        int max = Math.max(1, Math.min(w / 320, h / 228));
        int scale = Math.clamp(hudScale, 1, max);
        int width = w / scale, height = h / scale;
        int margin = Math.clamp(Math.min(width, height) / 38, 4, 15);
        int x = Math.max(margin, (width - 718) / 2);
        int y = Math.max(margin, (height - 460) / 2);
        int sidebar = Math.clamp((width - 2 * x) * 23 / 100, 82, 144);
        return new MenuLayout(width, height, x, y, width - x, height - y, sidebar, scale, max,
            (float) scale / hudScale);
    }

    int rowHeight() {
        return Math.min(30, (bottom - top - 42) / 9);
    }

    int pageStep() {
        return bottom - top - 80;
    }
}
