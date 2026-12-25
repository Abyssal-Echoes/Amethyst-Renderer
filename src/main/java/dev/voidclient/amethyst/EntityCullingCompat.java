package dev.voidclient.amethyst;

import java.util.function.Function;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.slf4j.LoggerFactory;

/**
 * Works with the Entity Culling mod, which hides entities and block entities it finds hidden from the camera behind
 * blocks. A hidden entity is left out of the frame entirely, so with a shader pack it also lost its shadow, and
 * shadows of animals behind hills or walls popped in and out as its checks changed. While a pack draws entity
 * shadows, entities and block entities within the shadow map's reach are kept; past it, Entity Culling works as
 * before. Uses only the whitelist hooks Entity Culling offers to other mods, found by name, so Amethyst does not
 * need it.
 */
public final class EntityCullingCompat {
    private static volatile double reach;
    private static volatile double cameraX;
    private static volatile double cameraZ;
    private static boolean tried;

    private EntityCullingCompat() {}

    /** Once a frame, before entities are gathered: the shadow reach and camera Entity Culling's checks compare with. */
    static void update(double x, double z) {
        if (!tried) {
            tried = true;
            register();
        }
        cameraX = x;
        cameraZ = z;
        reach = ShaderPacks.entityShadowReach();
    }

    private static void register() {
        if (!FabricLoader.getInstance().isModLoaded("entityculling")) {
            return;
        }
        try {
            Class<?> base = Class.forName("dev.tr7zw.entityculling.EntityCullingModBase");
            Object instance = base.getField("instance").get(null);
            if (instance == null) {
                tried = false;
                return;
            }
            Function<Entity, Boolean> entities = entity -> casts(entity.getX(), entity.getZ());
            Function<BlockEntity, Boolean> blocks = block -> casts(block.getBlockPos().getX() + 0.5,
                block.getBlockPos().getZ() + 0.5);
            base.getMethod("addDynamicEntityWhitelist", Function.class).invoke(instance, entities);
            base.getMethod("addDynamicBlockEntityWhitelist", Function.class).invoke(instance, blocks);
            LoggerFactory.getLogger("Amethyst Renderer").info(
                "Entity Culling: keeping entities within shader pack shadow reach");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException exception) {
            LoggerFactory.getLogger("Amethyst Renderer").warn("Entity Culling hooks not found; entity shadows may "
                + "flicker with shader packs", exception);
        }
    }

    /** Called from Entity Culling's own thread. */
    private static boolean casts(double x, double z) {
        double limit = reach;
        if (limit <= 0.0) {
            return false;
        }
        double dx = x - cameraX;
        double dz = z - cameraZ;
        return dx * dx + dz * dz <= limit * limit;
    }
}
