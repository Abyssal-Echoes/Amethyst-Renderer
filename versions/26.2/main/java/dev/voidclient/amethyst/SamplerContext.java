package dev.voidclient.amethyst;

/** Later game versions keep what their samplers worked out last here; this one has nothing to keep. */
final class SamplerContext {
    private static final SamplerContext NONE = new SamplerContext();

    private SamplerContext() {}

    static SamplerContext builder() {
        return NONE;
    }

    SamplerContext enableCaches() {
        return this;
    }

    SamplerContext build() {
        return this;
    }
}
