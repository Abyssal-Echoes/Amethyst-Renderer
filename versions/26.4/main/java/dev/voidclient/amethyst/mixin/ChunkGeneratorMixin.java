package dev.voidclient.amethyst.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;
import net.minecraft.world.level.levelgen.structure.structures.NetherFortressStructure;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdStructure;
import org.spongepowered.asm.mixin.Mixin;

/**
 * The game lays out structures on several threads, but strongholds and fortresses are put together in static fields.
 * The chunks made for the distance add many more of them at once, so each kind takes turns.
 */
@Mixin({StrongholdStructure.class, NetherFortressStructure.class})
abstract class ChunkGeneratorMixin {
    @WrapMethod(method = "generatePieces")
    private static void amethyst$layOutOneAtATime(StructurePiecesBuilder builder, Structure.GenerationContext context,
            Operation<Void> original) {
        synchronized (Structure.class) {
            original.call(builder, context);
        }
    }
}
