package dev.voidclient.amethyst.mixin;

import java.util.Map;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The layers of one group of particles and their textures, so a shader pack can draw them again. */
@Mixin(targets = "net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer$PreparedGroup")
public interface QuadParticleGroupAccessor {
    @Accessor("layers")
    Map<SingleQuadParticle.Layer, StagedVertexBuffer.Draw> amethyst$layers();

    @Accessor("textures")
    Map<SingleQuadParticle.Layer, AbstractTexture> amethyst$textures();

    @Accessor("translucent")
    boolean amethyst$translucent();
}
