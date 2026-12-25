package dev.voidclient.amethyst;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK12.VK_SUCCESS;
import static org.lwjgl.vulkan.VK12.vkCreateShaderModule;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout.VulkanBindGroupEntryType;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.apache.commons.io.IOUtils;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compiles Amethyst's own pipelines. This version's compiler numbers what a vertex program hands to its fragment
 * program one by one, so matrices and arrays among them overlap, and it takes the storage of shader packs for its own.
 * Here the programs keep the locations they name, and only what they read is matched to the pipeline, by name.
 */
public final class Programs {
    private static final Logger LOGGER = LoggerFactory.getLogger("Amethyst Renderer");
    private static final Set<RenderPipeline> STORAGE = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private Programs() {}

    /** Whether this class compiles a pipeline. The batched terrain is the game's own program, slightly changed. */
    public static boolean handles(RenderPipeline pipeline) {
        return pipeline.getLocation().getNamespace().equals("amethyst_renderer")
            && !pipeline.getVertexShader().equals(TerrainVertices.SHADER);
    }

    static boolean usesStorage(RenderPipeline pipeline) {
        return STORAGE.contains(pipeline);
    }

    /** The compiled pipeline; one that is not valid when a program has an error, which is logged. */
    public static VulkanRenderPipeline compile(VulkanDevice device, RenderPipeline pipeline, ShaderSource source) {
        ByteBuffer vertex = null, fragment = null;
        try {
            vertex = spirv(pipeline, pipeline.getVertexShader(), ShaderType.VERTEX, source);
            fragment = spirv(pipeline, pipeline.getFragmentShader(), ShaderType.FRAGMENT, source);
            var entries = new ArrayList<VulkanBindGroupLayout.Entry>();
            if (bind(vertex, pipeline, entries) | bind(fragment, pipeline, entries)) {
                STORAGE.add(pipeline);
            }
            long vertexModule = module(device, vertex), fragmentModule = module(device, fragment);
            var layout = VulkanBindGroupLayout.create(device, entries, pipeline.getLocation().toString());
            return VulkanRenderPipeline.compile(device, layout, pipeline, vertexModule, fragmentModule);
        } catch (RuntimeException exception) {
            LOGGER.error("Couldn't compile pipeline {}: {}", pipeline.getLocation(), exception.getMessage());
            return new VulkanRenderPipeline(pipeline, device, 0L, 0L, 0L, VulkanBindGroupLayout.INVALID_LAYOUT, 0L, 0L);
        } finally {
            MemoryUtil.memFree(vertex);
            MemoryUtil.memFree(fragment);
        }
    }

    private static ByteBuffer spirv(RenderPipeline pipeline, Identifier id, ShaderType type, ShaderSource source) {
        String text = source.get(id, type);
        if (text == null) {
            throw new IllegalStateException("no " + type + " program " + id);
        }
        text = GlslPreprocessor.injectDefines(expand(text), pipeline.getShaderDefines());
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        ByteBuffer code = MemoryUtil.memUTF8(text, false);
        ByteBuffer file = MemoryUtil.memUTF8(id.toString());
        ByteBuffer entry = MemoryUtil.memUTF8("main");
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan,
                Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_auto_bind_uniforms(options, true);
            Shaderc.shaderc_compile_options_set_auto_map_locations(options, true);
            // Unoptimized, so resources keep the names their bindings are found by.
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_zero);
            Shaderc.shaderc_compile_options_add_macro_definition(options, "gl_VertexID", "gl_VertexIndex");
            Shaderc.shaderc_compile_options_add_macro_definition(options, "gl_InstanceID", "gl_InstanceIndex");
            long result = Shaderc.shaderc_compile_into_spv(compiler, code, type == ShaderType.VERTEX
                ? Shaderc.shaderc_glsl_vertex_shader : Shaderc.shaderc_glsl_fragment_shader, file, entry, options);
            try {
                if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                    throw new IllegalStateException(Shaderc.shaderc_result_get_error_message(result));
                }
                ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
                return MemoryUtil.memAlloc(bytes.remaining()).order(ByteOrder.nativeOrder()).put(bytes).flip();
            } finally {
                Shaderc.shaderc_result_release(result);
            }
        } finally {
            MemoryUtil.memFree(code);
            MemoryUtil.memFree(file);
            MemoryUtil.memFree(entry);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    /** Numbers what a program reads as the pipeline's layout has it; returns whether it uses a pack's storage set. */
    private static boolean bind(ByteBuffer spirv, RenderPipeline pipeline, List<VulkanBindGroupLayout.Entry> entries) {
        var uniforms = BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts());
        var samplers = BindGroupLayout.flattenSamplers(pipeline.getBindGroupLayouts());
        boolean storage = false;
        try (var stack = stackPush()) {
            var out = stack.mallocPointer(1);
            var count = stack.mallocPointer(1);
            var offset = stack.mallocInt(1);
            check(Spvc.spvc_context_create(out));
            long context = out.get(0);
            try {
                var words = spirv.asIntBuffer();
                check(Spvc.spvc_context_parse_spirv(context, words, words.remaining(), out));
                check(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_NONE, out.get(0),
                    Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out));
                long compiler = out.get(0);
                check(Spvc.spvc_compiler_create_shader_resources(compiler, out));
                long resources = out.get(0);
                for (int kind : new int[] {Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER, Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE,
                        Spvc.SPVC_RESOURCE_TYPE_STORAGE_IMAGE, Spvc.SPVC_RESOURCE_TYPE_STORAGE_BUFFER}) {
                    check(Spvc.spvc_resources_get_resource_list_for_type(resources, kind, out, count));
                    var list = SpvcReflectedResource.create(out.get(0), (int) count.get(0));
                    for (int i = 0; i < count.get(0); i++) {
                        var resource = list.get(i);
                        if (Spvc.spvc_compiler_get_decoration(compiler, resource.id(), Spv.SpvDecorationDescriptorSet) != 0) {
                            storage = true;
                            continue;
                        }
                        String name = resource.nameString();
                        int binding = binding(entries, name, kind, uniforms, samplers);
                        if (!Spvc.spvc_compiler_get_binary_offset_for_decoration(compiler, resource.id(),
                                Spv.SpvDecorationBinding, offset)) {
                            throw new IllegalStateException("no binding for " + name);
                        }
                        words.put(offset.get(0), binding);
                    }
                }
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
        return storage;
    }

    private static int binding(List<VulkanBindGroupLayout.Entry> entries, String name, int kind,
            List<BindGroupLayout.UniformDescription> uniforms, List<String> samplers) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).name().equals(name)) {
                return i;
            }
        }
        VulkanBindGroupEntryType type;
        GpuFormat format = null;
        var uniform = uniforms.stream().filter(value -> value.name().equals(name)).findFirst().orElse(null);
        if (kind == Spvc.SPVC_RESOURCE_TYPE_UNIFORM_BUFFER && uniform != null) {
            type = VulkanBindGroupEntryType.UNIFORM_BUFFER;
        } else if (kind == Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE && uniform != null) {
            type = VulkanBindGroupEntryType.TEXEL_BUFFER;
            format = uniform.gpuFormat();
        } else if (kind == Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE && samplers.contains(name)) {
            type = VulkanBindGroupEntryType.SAMPLED_IMAGE;
        } else {
            throw new IllegalStateException("the program reads " + name + ", which the pipeline does not have");
        }
        entries.add(new VulkanBindGroupLayout.Entry(type, name, format));
        return entries.size() - 1;
    }

    private static long module(VulkanDevice device, ByteBuffer spirv) {
        try (var stack = stackPush()) {
            var out = stack.mallocLong(1);
            int result = vkCreateShaderModule(device.vkDevice(),
                VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, out);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkCreateShaderModule: " + result);
            }
            return out.get(0);
        }
    }

    private static void check(int result) {
        if (result != Spvc.SPVC_SUCCESS) {
            throw new IllegalStateException("SPIRV-Cross could not read a program: " + result);
        }
    }

    /** Puts the game's include files into a program. */
    static String expand(String source) {
        if (!source.contains("#include <")) {
            return source;
        }
        var preprocessor = new GlslPreprocessor() {
            private final Set<String> done = new java.util.HashSet<>();

            @Override
            public String applyImport(boolean relative, String path) {
                var id = Identifier.parse(path);
                if (!done.add(path)) {
                    return "";
                }
                var file = Minecraft.getInstance().getResourceManager().getResource(id.withPrefix("shaders/include/"));
                if (file.isEmpty()) {
                    throw new IllegalStateException("no include file " + path);
                }
                try (var reader = file.get().openAsReader()) {
                    return IOUtils.toString(reader);
                } catch (IOException exception) {
                    throw new IllegalStateException("cannot read include file " + path, exception);
                }
            }
        };
        return String.join("", preprocessor.process(source.replace("#include <", "#moj_import <")));
    }
}
