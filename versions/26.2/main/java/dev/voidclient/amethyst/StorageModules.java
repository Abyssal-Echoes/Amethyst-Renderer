package dev.voidclient.amethyst;

/** Which pack programs use {@link PackStorage}'s descriptor set, which the game's pipeline builder must not see. */
public final class StorageModules {
    private StorageModules() {}

    /** Whether one of a pipeline's programs uses set 1. */
    public static boolean usesStorage(PipelineInfo info) {
        return info.storage();
    }

    static void clear() {}
}
