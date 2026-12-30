package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.frontend.shaders.GlslCompiler;
import com.mojang.renderpearl.util.ShaderCompileException;
import dev.voidclient.amethyst.PackSpirvCache;
import dev.voidclient.amethyst.ShaderPacks;
import net.minecraft.client.renderer.ShaderDefines;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Only already-translated Amethyst programs on 26.3; vanilla resources and other backends are unchanged. */
@Mixin(value = GlslCompiler.class, remap = false)
abstract class PackShaderCompilerMixin {
    @Shadow @Final private boolean isZeroToOne;
    @Shadow @Final private boolean shaderDrawParameters;
    @Unique private final PackSpirvCache amethyst$code = new PackSpirvCache();

    @Inject(method = "close", at = @At("HEAD"))
    private void amethyst$clearCode(CallbackInfo ci) { amethyst$code.close(); }

    @WrapMethod(method = "compileToSpv")
    private SpvModule amethyst$cachedCompile(String name, String text, ShaderType type, ShaderDefines defines,
            ShaderSource source, Operation<SpvModule> original) throws ShaderCompileException {
        if (!name.startsWith("amethyst_renderer:shaderpack/") || !ShaderPacks.isTranslatedPackSource(source)) {
            return original.call(name, text, type, defines, source);
        }
        var device = RenderSystem.getDevice().getDeviceInfo();
        var environment = new PackSpirvCache.Environment(isZeroToOne, shaderDrawParameters,
            device.hintsAndWorkarounds().isExplicitDepthRequired(), device.backendName(), device.vendorName(),
            device.name(), device.driverInfo());
        return amethyst$code.compile(name, text, type, defines, source, environment, true, original::call);
    }
}
