package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.StringDecomposer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Adds Bedrock Edition's {@code §u} formatting code, amethyst purple. Java Edition does not have it and would skip it,
 * leaving the text white. Bedrock's {@code #9A5CC6} is hard to read on the F3 background, so this uses Amethyst's
 * lighter purple, {@code #B487FF}.
 */
@Mixin(StringDecomposer.class)
abstract class StringDecomposerMixin {
    @Unique
    private static final TextColor AMETHYST = TextColor.fromRgb(0xB487FF);

    @WrapOperation(method = "iterateFormatted(Ljava/lang/String;ILnet/minecraft/network/chat/Style;"
        + "Lnet/minecraft/network/chat/Style;Lnet/minecraft/util/FormattedCharSink;)Z",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/ChatFormatting;getByCode(C)Lnet/minecraft/ChatFormatting;"),
        require = 1)
    private static ChatFormatting amethyst$amethystColor(char code, Operation<ChatFormatting> original,
            @Local(index = 6) LocalRef<Style> style) {
        if (code == 'u' || code == 'U') {
            // Like the other color codes, a color clears bold, italic and the rest.
            style.set(Style.EMPTY.withColor(AMETHYST));
            return null;
        }
        return original.call(code);
    }
}
