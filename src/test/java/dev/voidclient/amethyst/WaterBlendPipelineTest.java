package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WaterBlendPipelineTest {
    private static final Optional<BlendFunction> ALPHA = Optional.of(BlendFunction.TRANSLUCENT);
    private static final Optional<BlendFunction> REPLACE = Optional.empty();

    @Test void limitsSingleDrawToEnabledDevicesAndReplacementOutputs() {
        var water = PackTranslator.Mode.WATER;
        var mixed = List.of(ALPHA, ALPHA, REPLACE, ALPHA);
        assertTrue(WaterBlendPipeline.eligible(true, water, mixed));
        assertFalse(WaterBlendPipeline.eligible(false, water, mixed));
        assertFalse(WaterBlendPipeline.eligible(true, PackTranslator.Mode.DH_WATER, mixed));
        assertFalse(WaterBlendPipeline.eligible(true, PackTranslator.Mode.TERRAIN, mixed));
        assertTrue(WaterBlendPipeline.eligible(true, water, List.of(REPLACE, ALPHA)));
        assertFalse(WaterBlendPipeline.eligible(true, water, List.of(ALPHA, ALPHA)));
        assertFalse(WaterBlendPipeline.eligible(true, water, List.of(ALPHA, REPLACE, Optional.of(BlendFunction.ADDITIVE))));
    }

    @Test void choosesTheColorAccumulatorRegardlessOfAttachmentOrder() {
        var water = PackTranslator.Mode.WATER;
        assertEquals(ALPHA, WaterBlendPipeline.layeredBlend(water, List.of(REPLACE, ALPHA)));
        assertEquals(ALPHA, WaterBlendPipeline.layeredBlend(water, List.of(ALPHA, REPLACE, ALPHA)));
        assertEquals(REPLACE, WaterBlendPipeline.layeredBlend(water, List.of(REPLACE, REPLACE)));
        assertEquals(REPLACE, WaterBlendPipeline.layeredBlend(water, List.of(ALPHA, REPLACE, Optional.of(BlendFunction.ADDITIVE))));
    }

    @Test void leavesStorageProgramsOnTheOriginalPath() {
        String declaration = "layout(set = 1, binding = 0) buffer State { int count; };";
        assertTrue(WaterBlendPipeline.usesStorage(new PackTranslator.Program(
            "", declaration, List.of(), new int[0], Map.of())));
        assertTrue(WaterBlendPipeline.usesStorage(new PackTranslator.Program(
            "", "", List.of(), new int[0], Map.of(), null, declaration)));
        assertFalse(WaterBlendPipeline.usesStorage(new PackTranslator.Program(
            "", "", List.of(), new int[0], Map.of())));
    }

    @Test void preservesFormatsWriteMasksAndBlendOrder() {
        var blends = List.of(ALPHA, REPLACE, ALPHA);
        var formats = new GpuFormat[] {GpuFormat.RGBA8_UNORM, GpuFormat.R32_FLOAT, GpuFormat.RGBA8_UNORM};
        int[] masks = {ColorTargetState.WRITE_ALL, ColorTargetState.WRITE_RED, ColorTargetState.WRITE_COLOR};
        var states = WaterBlendPipeline.targets(blends, formats, masks);
        for (int i = 0; i < blends.size(); i++) {
            assertEquals(blends.get(i), states[i].blendFunction());
            assertEquals(formats[i], states[i].format());
            assertEquals(masks[i], states[i].writeMask());
        }
    }
}
