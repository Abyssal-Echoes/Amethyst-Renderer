package dev.voidclient.amethyst;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline.CreateInfo;
import com.mojang.renderpearl.backend.api.SpvModule;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/** Which pack programs use {@link PackStorage}'s descriptor set, which the game's pipeline builder must not see. */
public final class StorageModules {
    private static final Set<SpvModule> STORAGE_MODULES = Collections.synchronizedSet(
        Collections.newSetFromMap(new WeakHashMap<>()));

    private StorageModules() {}

    /** Wraps a module's reflection so the game's pipeline builder sees only set 0, and notes whether set 1 is used. */
    public static SpvModule.Reflection hideStorageSet(SpvModule module, SpvModule.Reflection reflection) {
        boolean storage = false;
        for (var descriptor : reflection.descriptors()) {
            if (descriptor.descriptorSetIndex() != 0) {
                storage = true;
                break;
            }
        }
        if (!storage) {
            return reflection;
        }
        STORAGE_MODULES.add(module);
        return new SpvModule.Reflection() {
            @Override
            public List<SpvModule.Reflection.InterfaceVariable> inputs() {
                return reflection.inputs();
            }

            @Override
            public List<SpvModule.Reflection.InterfaceVariable> outputs() {
                return reflection.outputs();
            }

            @Override
            public List<SpvModule.Reflection.Descriptor> descriptors(int set) {
                return set == 0 ? reflection.descriptors(0) : List.of();
            }

            @Override
            public List<SpvModule.Reflection.Descriptor> descriptors() {
                return reflection.descriptors().stream().filter(d -> d.descriptorSetIndex() == 0).toList();
            }

            @Override
            public List<SpvModule.Reflection.PushConstant> pushConstants() {
                return reflection.pushConstants();
            }
        };
    }

    /** Whether one of a pipeline's programs uses set 1. */
    public static boolean usesStorage(CreateInfo info) {
        for (var shader : info.shaders()) {
            if (STORAGE_MODULES.contains(shader.module())) {
                return true;
            }
        }
        return false;
    }

    static void clear() {
        STORAGE_MODULES.clear();
    }
}
