package dev.voidclient.amethyst;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackBuildTest {
    @Test void activeFailureStillAllowsFallbackButCancellationNeverDoes() {
        var job = new PackBuild();
        var error = new IllegalArgumentException("real unsupported shader");
        assertDoesNotThrow(() -> job.propagateCancellation(error));
        assertDoesNotThrow(() -> job.propagateCancellation(new CompletionException(error)));
        var cancelled = new CancellationException("superseded");
        assertSame(cancelled, assertThrows(CancellationException.class,
            () -> job.propagateCancellation(cancelled)));
        assertSame(cancelled, assertThrows(CancellationException.class,
            () -> job.propagateCancellation(new CompletionException(new CompletionException(cancelled)))));
        job.cancel();
        assertThrows(CancellationException.class, () -> job.propagateCancellation(error));
    }
}

