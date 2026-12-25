package dev.voidclient.amethyst;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline.CreateInfo;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Geometry programs. The game's pipelines have vertex and fragment stages only, so Amethyst compiles a pack's
 * geometry program itself and adds it to the pipeline as it is made, with the same descriptor bindings the game gave
 * the other two stages: binding N is the pipeline's Nth declared uniform.
 */
public final class PackGeometry {
    private static final Logger LOGGER = LoggerFactory.getLogger("Amethyst Renderer");
    /** Translated geometry programs by the id of the shader they go with. */
    private static final Map<String, String> SOURCES = new ConcurrentHashMap<>();
    /** Geometry modules made, by device, so they are destroyed with their pack. */
    private static final Map<String, Long> MODULES = new ConcurrentHashMap<>();

    private PackGeometry() {}

    static void register(String shader, String geometry) {
        if (geometry != null) {
            SOURCES.put(shader, geometry);
        } else {
            SOURCES.remove(shader);
        }
    }

    /** Forgets the geometry programs of shaders whose id starts with a prefix. */
    static void forget(String prefix) {
        SOURCES.keySet().removeIf(key -> key.startsWith(prefix));
        var device = PackStorage.vulkan();
        MODULES.entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith(prefix)) {
                return false;
            }
            if (device != null) {
                // Pipelines already made keep their own copy of the stage.
                vkDestroyShaderModule(device.vkDevice(), entry.getValue(), null);
            }
            return true;
        });
    }

    /** The stages of set 0's bindings: the geometry stage reads them too where the GPU has one. */
    public static int stageFlags(VulkanDevice device, int flags) {
        // What only fragment programs may read, such as input attachments, stays theirs.
        return (flags & VK_SHADER_STAGE_VERTEX_BIT) != 0 && PackStorage.hasFeature(device, "geometryShader")
            ? flags | VK_SHADER_STAGE_GEOMETRY_BIT : flags;
    }

    /** The pipeline's stages, with its geometry program added when it has one. */
    public static VkPipelineShaderStageCreateInfo.Buffer stages(VulkanDevice device, CreateInfo info,
            VkPipelineShaderStageCreateInfo.Buffer stages) {
        if (SOURCES.isEmpty()) {
            return stages;
        }
        String key = null;
        String source = null;
        for (var shader : info.shaders()) {
            source = SOURCES.get(shader.name());
            if (source != null) {
                key = shader.name();
                break;
            }
        }
        if (source == null) {
            source = SOURCES.get(info.name());
            key = info.name();
        }
        if (source == null) {
            return stages;
        }
        long module;
        try {
            module = module(device, key, source, info);
        } catch (RuntimeException exception) {
            LOGGER.error("Geometry program of {} failed: {}", key, exception.getMessage());
            throw exception;
        }
        MemoryStack stack = MemoryStack.stackGet();
        var out = VkPipelineShaderStageCreateInfo.calloc(stages.remaining() + 1, stack);
        for (int i = 0; i < stages.remaining(); i++) {
            out.put(i, stages.get(stages.position() + i));
        }
        out.get(stages.remaining()).sType$Default().stage(VK_SHADER_STAGE_GEOMETRY_BIT).module(module)
            .pName(stack.UTF8("main"));
        return out;
    }

    private static long module(VulkanDevice device, String key, String source, CreateInfo info) {
        Long made = MODULES.get(key + "#" + info.name());
        if (made != null) {
            return made;
        }
        var bindings = new HashMap<String, Integer>();
        for (int i = 0; i < info.uniforms().size(); i++) {
            bindings.put(info.uniforms().get(i).name(), i);
        }
        ByteBuffer spirv = compile(key, source);
        try {
            bind(spirv, bindings, key);
            try (MemoryStack stack = stackPush()) {
                var create = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
                var out = stack.mallocLong(1);
                int result = vkCreateShaderModule(device.vkDevice(), create, null, out);
                if (result != VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateShaderModule: " + result);
                }
                MODULES.put(key + "#" + info.name(), out.get(0));
                return out.get(0);
            }
        } finally {
            MemoryUtil.memFree(spirv);
        }
    }

    private static ByteBuffer compile(String name, String source) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        ByteBuffer text = MemoryUtil.memUTF8(source, false);
        ByteBuffer file = MemoryUtil.memUTF8(name);
        ByteBuffer entry = MemoryUtil.memUTF8("main");
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan,
                Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
            // Unoptimized, so resources keep the names their bindings are found by.
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_zero);
            long result = Shaderc.shaderc_compile_into_spv(compiler, text, Shaderc.shaderc_glsl_geometry_shader, file,
                entry, options);
            try {
                if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                    LOGGER.error("Translated geometry program {}:\n{}", name, source);
                    throw new IllegalStateException(Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
                ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining()).order(ByteOrder.nativeOrder());
                copy.put(bytes).flip();
                return copy;
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            MemoryUtil.memFree(text);
            MemoryUtil.memFree(file);
            MemoryUtil.memFree(entry);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    /** Sets each set 0 resource's binding to the pipeline's binding of the same name, in the SPIR-V itself. */
    private static void bind(ByteBuffer spirv, Map<String, Integer> bindings, String name) {
        var wanted = new HashMap<Integer, Integer>();
        try (MemoryStack stack = stackPush()) {
            PointerBuffer out = stack.mallocPointer(1);
            check(Spvc.spvc_context_create(out));
            long context = out.get(0);
            try {
                IntBuffer words = spirv.asIntBuffer();
                check(Spvc.spvc_context_parse_spirv(context, words, words.remaining(), out));
                long ir = out.get(0);
                check(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_NONE, ir,
                    Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out));
                long compiler = out.get(0);
                check(Spvc.spvc_compiler_create_shader_resources(compiler, out));
                long resources = out.get(0);
                for (int kind : new int[] {Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER, Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE}) {
                    PointerBuffer list = stack.mallocPointer(1);
                    PointerBuffer count = stack.mallocPointer(1);
                    check(Spvc.spvc_resources_get_resource_list_for_type(resources, kind, list, count));
                    var resourceList = SpvcReflectedResource.create(list.get(0), (int) count.get(0));
                    for (int i = 0; i < count.get(0); i++) {
                        var resource = resourceList.get(i);
                        if (Spvc.spvc_compiler_get_decoration(compiler, resource.id(), Spv.SpvDecorationDescriptorSet)
                                != 0) {
                            continue;
                        }
                        String resourceName = resource.nameString();
                        Integer binding = bindings.get(resourceName);
                        if (binding == null) {
                            binding = bindings.get(Spvc.spvc_compiler_get_name(compiler, resource.base_type_id()));
                        }
                        if (binding == null) {
                            throw new IllegalStateException("its geometry program reads " + resourceName
                                + ", which its other programs do not");
                        }
                        wanted.put(resource.id(), binding);
                    }
                }
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
        // OpDecorate <id> Binding <n>: opcode 71, decoration 33.
        int count = spirv.remaining() / 4;
        int at = 5;
        while (at < count) {
            int word = spirv.getInt(at * 4);
            int length = word >>> 16;
            int opcode = word & 0xffff;
            if (length == 0) {
                break;
            }
            if (opcode == 71 && length >= 4 && spirv.getInt((at + 2) * 4) == 33) {
                Integer binding = wanted.get(spirv.getInt((at + 1) * 4));
                if (binding != null) {
                    spirv.putInt((at + 3) * 4, binding);
                }
            }
            at += length;
        }
    }

    private static void check(int result) {
        if (result != Spvc.SPVC_SUCCESS) {
            throw new IllegalStateException("SPIRV-Cross could not read a geometry program: " + result);
        }
    }
}
