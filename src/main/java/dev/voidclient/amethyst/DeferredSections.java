package dev.voidclient.amethyst;

/**
 * The game's section building and uploading for one frame, held until the shader pack has drawn everything of that
 * frame that reads the section meshes. See {@code LevelRendererMixin.amethyst$deferCompile}.
 */
public final class DeferredSections {
    private static Runnable work;

    private DeferredSections() {}

    public static boolean pending() {
        return work != null;
    }

    public static void defer(Runnable next) {
        run();
        work = next;
    }

    /** Builds and uploads the held sections, if any. Called once the pack finished the frame. */
    public static void run() {
        var held = work;
        if (held != null) {
            work = null;
            held.run();
        }
    }
}
