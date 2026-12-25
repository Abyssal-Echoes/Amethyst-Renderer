package dev.voidclient.upscale.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.voidclient.upscale.ShaderPatches;
import java.io.Reader;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Patches terrain shader sources  as they are read. */
@Mixin(ShaderManager.class)
public abstract class ShaderManagerMixin {
    @WrapOperation(
        method = "loadShader",
        at = @At(value = "INVOKE", target = "Lorg/apache/commons/io/IOUtils;toString(Ljava/io/Reader;)Ljava/lang/String;")
    )
    private static String mcupscaler$patchSource(Reader reader, Operation<String> original, @Local(argsOnly = true) Identifier location) {
        return ShaderPatches.patch(location, original.call(reader));
    }
}
