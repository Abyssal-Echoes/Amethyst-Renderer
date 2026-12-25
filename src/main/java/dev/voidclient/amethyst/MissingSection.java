package dev.voidclient.amethyst;

/** A copy of a section, made to build its neighbor, that knows whether its chunk was loaded. */
public interface MissingSection {
    /** Whether the section's chunk was not loaded, so the copy holds nothing rather than air. */
    boolean amethyst$missing();
}
