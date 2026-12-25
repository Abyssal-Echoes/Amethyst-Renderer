package dev.voidclient.amethyst;

import dev.voidclient.upscale.Reflex;
import dev.voidclient.upscale.UpscalerConfig;
import dev.voidclient.upscale.UpscalerConfig.FrameGeneration;
import dev.voidclient.upscale.UpscalerConfig.Quality;
import dev.voidclient.upscale.UpscalerConfig.Upscaler;
import dev.voidclient.upscale.WorldUpscaler;

/** Maps saved profile indices to the bundled Vulkan renderer. Defaults stay at native resolution. */
public final class DlssProfiles {
    static final String[] METHODS = {"Native", "DLSS", "FSR 3.1", "XeSS"};
    static final String[] QUALITIES = {"Quality", "Balanced", "Speed", "Native AA"};
    static final String[] GENERATORS = {"Off", "DLSS", "FSR 3.1"};
    static final String[] LATENCY = {"Off", "On", "Boost"};
    private static final Upscaler[] ENGINES = {null, Upscaler.DLSS, Upscaler.FSR, Upscaler.XESS};
    private static final Quality[] QUALITY = {Quality.QUALITY, Quality.BALANCED, Quality.PERFORMANCE, Quality.DLAA};
    private static final FrameGeneration[] FG = {FrameGeneration.OFF, FrameGeneration.DLSS, FrameGeneration.FSR};
    private static final UpscalerConfig.Reflex[] LOW_LATENCY = UpscalerConfig.Reflex.values();

    private DlssProfiles() {}

    static void apply(int method, int quality, int generator, int latency) {
        Upscaler engine = ENGINES[method];
        if (engine != null) {
            UpscalerConfig.upscaler = engine;
            UpscalerConfig.quality = QUALITY[quality];
        }
        UpscalerConfig.enabled = engine != null && WorldUpscaler.isUpscalerReady(engine);
        UpscalerConfig.frameGeneration = generator != 0 && WorldUpscaler.isFrameGenAvailable(FG[generator])
            ? FG[generator] : FrameGeneration.OFF;
        var reflex = Reflex.isSupported() ? LOW_LATENCY[latency] : UpscalerConfig.Reflex.OFF;
        if (UpscalerConfig.reflex != reflex) {
            UpscalerConfig.reflex = reflex;
            Reflex.settingsChanged();
        }
    }

    static String unavailable(int method, int generator, int latency) {
        if (method != 0 && !WorldUpscaler.isUpscalerReady(ENGINES[method])) {
            String reason = WorldUpscaler.unavailableReason(ENGINES[method]);
            return METHODS[method] + " unavailable. " + (reason == null || reason.isBlank()
                ? "The GPU pass failed. Using native resolution." : reason);
        }
        if (generator != 0 && !WorldUpscaler.isFrameGenAvailable(FG[generator])) {
            return GENERATORS[generator] + " frame generation unavailable. " + WorldUpscaler.frameGenUnavailableReason(FG[generator]);
        }
        if (latency != 0 && !Reflex.isSupported()) return "Reflex requires NVIDIA Vulkan low latency support.";
        return null;
    }

    static String dlssModel() {
        return WorldUpscaler.resolvedPreset() == UpscalerConfig.Preset.M ? "DLSS 4.5" : "DLSS 4";
    }

    static String running() {
        int[] size = UpscalerConfig.enabled ? WorldUpscaler.worldRenderSize() : null;
        if (size == null) return "Native";
        String engine = UpscalerConfig.upscaler == Upscaler.DLSS ? "NVIDIA " + dlssModel() : UpscalerConfig.upscaler.displayName();
        return engine + "  " + size[0] + " x " + size[1];
    }

    static String debugLine() {
        if (!UpscalerConfig.enabled && UpscalerConfig.frameGeneration == FrameGeneration.OFF
                && UpscalerConfig.reflex == UpscalerConfig.Reflex.OFF) return null;
        String preset = UpscalerConfig.enabled && UpscalerConfig.upscaler == Upscaler.DLSS
            ? " (" + WorldUpscaler.resolvedPreset().name() + ")" : "";
        return running() + preset + " | " + Reflex.statusLine()
            + (UpscalerConfig.frameGeneration == FrameGeneration.OFF ? "" : " | FG " + frames());
    }

    static String frames() {
        FrameGeneration fg = WorldUpscaler.runningFrameGen();
        if (fg == null) return UpscalerConfig.frameGeneration == FrameGeneration.OFF ? "Off" : "Waiting";
        String rates = WorldUpscaler.frameRates();
        return fg.displayName() + (rates == null ? "" : "  " + rates);
    }
}
