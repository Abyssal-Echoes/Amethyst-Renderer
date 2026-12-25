package dev.voidclient.amethyst;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.joml.Vector4fc;

/** Describes a render pass by its attachments; the layout this game version asks for follows from their formats. */
final class PassDescriptor {
    private PassDescriptor() {}

    static Builder builder(Supplier<String> label) {
        return new Builder(label);
    }

    static final class Builder {
        private final Supplier<String> label;
        private final List<GpuFormat> colors = new ArrayList<>();
        private GpuFormat depth;
        /** The attachments in order, added once the layout is known. */
        private final List<Consumer<RenderPassDescriptor.Builder>> attachments = new ArrayList<>();
        private Consumer<RenderPassDescriptor.Builder> depthAttachment;

        private Builder(Supplier<String> label) {
            this.label = label;
        }

        /** A buffer the pass overwrites completely. */
        Builder withColorAttachment(GpuTextureView view) {
            colors.add(view.texture().getFormat());
            attachments.add(pass -> pass.withAttachmentDontLoad(view));
            return this;
        }

        /** A buffer that is cleared first, or without a color keeps what it holds. */
        Builder withColorAttachment(GpuTextureView view, Optional<? extends Vector4fc> clear) {
            colors.add(view.texture().getFormat());
            attachments.add(pass -> {
                if (clear.isPresent()) pass.withAttachment(view, clear.get());
                else pass.withAttachment(view);
            });
            return this;
        }

        Builder withDepthAttachment(GpuTextureView view, OptionalDouble clear) {
            depth = view.texture().getFormat();
            depthAttachment = pass -> {
                if (clear.isPresent()) pass.withAttachment(view, (float) clear.getAsDouble());
                else pass.withAttachment(view);
            };
            return this;
        }

        RenderPassDescriptor build() {
            var pass = RenderPassDescriptor.builder(label,
                GamePipelines.layout(depth, colors.toArray(GpuFormat[]::new)));
            attachments.forEach(attachment -> attachment.accept(pass));
            if (depthAttachment != null) {
                depthAttachment.accept(pass);
            }
            return pass.build();
        }
    }
}
