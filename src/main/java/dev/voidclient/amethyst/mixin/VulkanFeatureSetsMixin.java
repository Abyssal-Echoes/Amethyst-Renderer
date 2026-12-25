package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import java.util.HashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Asks the GPU for what shader packs' compute and storage code needs, when it has it: writes to storage images and
 * buffers from vertex and fragment programs, storage images of formats such as r8ui and r16ui, geometry programs, and
 * blending each color buffer of a program differently.
 * Each set is optional, so a GPU without one still starts the game.
 */
@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeatureSetsMixin {
    @ModifyReturnValue(method = "optionalFeatureSets", at = @At("RETURN"))
    private static Set<FeatureSet> amethyst$addStorageFeatures(Set<FeatureSet> features) {
        var sets = new HashSet<>(features);
        sets.add(amethyst$set("Amethyst storage writes", "vertexPipelineStoresAndAtomics", "fragmentStoresAndAtomics"));
        // OpenGL drops reads and writes past the end of a buffer; packs rely on it.
        sets.add(amethyst$set("Amethyst robust buffers", "robustBufferAccess"));
        sets.add(amethyst$set("Amethyst storage formats", "shaderStorageImageExtendedFormats"));
        sets.add(amethyst$set("Amethyst formatless storage", "shaderStorageImageWriteWithoutFormat"));
        sets.add(amethyst$set("Amethyst geometry programs", "geometryShader"));
        // Packs blend each of a program's buffers its own way (blend.<program>.colortexN).
        sets.add(amethyst$set("Amethyst independent blending", "independentBlend"));
        // How compute programs are given their textures. Some game versions use the extension themselves, others do not.
        sets.add(new FeatureSet("Amethyst compute programs", Set.of("VK_KHR_push_descriptor"), Set.of()));
        return sets;
    }

    @Unique
    private static FeatureSet amethyst$set(String name, String... features) {
        var wanted = new HashSet<VulkanFeature>();
        for (String feature : features) {
            wanted.add(new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, feature));
        }
        return new FeatureSet(name, Set.of(), wanted);
    }
}
