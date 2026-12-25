package dev.voidclient.amethyst;

import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import org.joml.Vector4fc;

/** Describes a render pass by its attachments. */
final class PassDescriptor {
    private PassDescriptor() {}

    static Builder builder(Supplier<String> label) {
        return new Builder(RenderPassDescriptor.create(label));
    }

    static final class Builder {
        private final RenderPassDescriptor pass;
        /** The part every attachment has; this version wants it said. */
        private int width = Integer.MAX_VALUE, height = Integer.MAX_VALUE;

        private Builder(RenderPassDescriptor pass) {
            this.pass = pass;
        }

        /** A buffer the pass overwrites completely. */
        Builder withColorAttachment(GpuTextureView view) {
            cover(view);
            pass.withColorAttachment(view);
            return this;
        }

        /** A buffer that is cleared first, or without a color keeps what it holds. */
        Builder withColorAttachment(GpuTextureView view, Optional<Vector4fc> clear) {
            cover(view);
            pass.withColorAttachment(view, clear);
            return this;
        }

        Builder withUnusedColorAttachment() {
            pass.withUnusedColorAttachment();
            return this;
        }

        Builder withDepthAttachment(GpuTextureView view, OptionalDouble clear) {
            cover(view);
            pass.withDepthAttachment(view, clear);
            return this;
        }

        private void cover(GpuTextureView view) {
            width = Math.min(width, view.getWidth(0));
            height = Math.min(height, view.getHeight(0));
        }

        RenderPassDescriptor build() {
            return pass.withRenderArea(new RenderPass.RenderArea(0, 0, width, height));
        }
    }
}
