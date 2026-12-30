package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.util.List;
import java.util.Optional;

/**
 * RenderPearl's general builder requires uniform blending. Its Vulkan pipeline takes a separate
 * ColorTargetState per attachment, which we can supply when independentBlend was enabled at device creation.
 */
final class WaterBlendPipeline extends RenderPipeline {
    WaterBlendPipeline(RenderPipeline base, List<Optional<BlendFunction>> blends, GpuFormat[] formats, int[] masks) {
        super(base.getLocation(), base.getShaders(), base.getShaderDefines(), base.getBindGroupLayouts(),
            targets(blends, formats, masks), base.getDepthStencilState(), base.getPolygonMode(), base.isCull(),
            base.getVertexFormatBindings().toArray(VertexFormat[]::new), base.getPrimitiveTopology(),
            base.pushConstantSize(), base.getSortKey());
    }

    // Keep every visible layer in the blended attachment. With a replace-first layout (Photon's
    // colortex3 + colortex13), the old replay wrote near water's depth before accumulating color.
    // The later color replay could then blend only the nearest layer instead of the full stack.
    static Optional<BlendFunction> layeredBlend(PackTranslator.Mode mode, List<Optional<BlendFunction>> blends) {
        if (mode != PackTranslator.Mode.WATER || blends.size() < 2) return Optional.empty();
        Optional<BlendFunction> alpha = Optional.empty();
        boolean replacement = false;
        for (var blend : blends) {
            if (blend.isEmpty()) replacement = true;
            else if (alpha.isEmpty()) alpha = blend;
            else if (!alpha.equals(blend)) return Optional.empty();
        }
        return replacement ? alpha : Optional.empty();
    }

    static boolean eligible(boolean enabled, PackTranslator.Mode mode, List<Optional<BlendFunction>> blends) {
        return enabled && layeredBlend(mode, blends).isPresent();
    }
    // Replaying a shader with storage side effects can update images or buffers twice. Keep
    // that behavior for any stage declaring the translator's storage descriptor set.
    static boolean usesStorage(PackTranslator.Program program) {
        String prefix = "layout(set = " + PackStorage.SET + ",";
        return program.vertex().contains(prefix) || program.fragment().contains(prefix)
            || program.geometry() != null && program.geometry().contains(prefix);
    }

    static ColorTargetState[] targets(List<Optional<BlendFunction>> blends, GpuFormat[] formats, int[] masks) {
        var states = new ColorTargetState[blends.size()];
        for (int i = 0; i < states.length; i++) {
            states[i] = GamePipelines.target(blends.get(i), formats[i], masks[i]);
        }
        return states;
    }
}
