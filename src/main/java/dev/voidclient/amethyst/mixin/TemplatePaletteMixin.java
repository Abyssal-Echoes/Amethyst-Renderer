package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Mixin;

/** A template sorts its blocks by kind the first time they are asked for, in a map made for a single thread. */
@Mixin(StructureTemplate.Palette.class)
abstract class TemplatePaletteMixin {
    @WrapMethod(method = "blocks(Lnet/minecraft/world/level/block/Block;)Ljava/util/List;")
    private List<StructureTemplate.StructureBlockInfo> amethyst$sortOnce(Block block,
            Operation<List<StructureTemplate.StructureBlockInfo>> original) {
        synchronized (this) {
            return original.call(block);
        }
    }
}
