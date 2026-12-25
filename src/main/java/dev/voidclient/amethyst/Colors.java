package dev.voidclient.amethyst;

/** Arithmetic on packed colors. */
final class Colors {
    private Colors() {}

    /** Scales the color channels, 255 leaving them as they are. */
    static int shade(int argb, int scale) {
        int red = (argb >> 16 & 0xff) * scale / 255;
        int green = (argb >> 8 & 0xff) * scale / 255;
        int blue = (argb & 0xff) * scale / 255;
        return argb & 0xff000000 | red << 16 | green << 8 | blue;
    }
}
