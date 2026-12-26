package dev.voidclient.amethyst;

/** A block renderer that can leave each corner's brightness in the vertex alpha, for {@link TerrainVertices} to keep. */
public interface TerrainBrightness {
    void amethyst$keepBrightness();
}
