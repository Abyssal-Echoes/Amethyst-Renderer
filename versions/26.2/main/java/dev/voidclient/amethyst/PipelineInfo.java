package dev.voidclient.amethyst;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import java.util.List;

/** What {@link PackGeometry} and {@link PackStorage} need to know of a pipeline while it is made. */
public record PipelineInfo(String name, List<Named> shaders, List<Named> uniforms, boolean storage) {
    public record Named(String name) {}

    public static PipelineInfo of(RenderPipeline pipeline, VulkanBindGroupLayout layout) {
        return new PipelineInfo(pipeline.getLocation().toString(),
            List.of(new Named(pipeline.getVertexShader().toString()), new Named(pipeline.getFragmentShader().toString())),
            layout.entries().stream().map(entry -> new Named(entry.name())).toList(), Programs.usesStorage(pipeline));
    }
}
