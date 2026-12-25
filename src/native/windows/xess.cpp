// Intel XeSS Super Resolution. Load only the runtime bundled beside this bridge.
#include "bridge.h"
#include <xess/xess_vk.h>

namespace {
HMODULE module;
VkInstance instance;
xess_context_handle_t context;
xess_vk_init_params_t current;
decltype(&xessVKCreateContext) create;
decltype(&xessVKInit) init;
decltype(&xessVKExecute) execute;
decltype(&xessDestroyContext) destroy;

void release() {
    if (context) {
        destroy(context);
        context = nullptr;
    }
}

xess_vk_image_view_info view(const OwnedImage& texture) {
    return {texture.view, texture.image, {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
            texture.format, texture.width, texture.height};
}

void transition(VkCommandBuffer cb, const xess_vk_execute_params_t& params, bool reading) {
    VkImageMemoryBarrier barriers[3]{};
    const VkImage inputs[] = {params.colorTexture.image, params.velocityTexture.image, params.depthTexture.image};
    for (int i = 0; i < 3; i++) {
        auto &b = barriers[i];
        b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        b.srcAccessMask = reading ? VK_ACCESS_MEMORY_WRITE_BIT : VK_ACCESS_SHADER_READ_BIT;
        b.dstAccessMask = reading ? VK_ACCESS_SHADER_READ_BIT : VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT;
        b.oldLayout = reading ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        b.newLayout = reading ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL;
        b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.image = inputs[i];
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    }
    p_vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                           0, 0, nullptr, 0, nullptr, 3, barriers);
}
}

bool xessLoad(VkInstance vk, const wchar_t* dir) {
    instance = vk;
    VkPhysicalDeviceProperties gpu{};
    p_vkGetPhysicalDeviceProperties(gPhysical, &gpu);
    if (gpu.apiVersion < VK_API_VERSION_1_3) return false;
    module = LoadLibraryExW((std::wstring(dir) + L"\\libxess.dll").c_str(), nullptr,
                            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    if (!module) return false;
    create = (decltype(create))GetProcAddress(module, "xessVKCreateContext");
    init = (decltype(init))GetProcAddress(module, "xessVKInit");
    execute = (decltype(execute))GetProcAddress(module, "xessVKExecute");
    destroy = (decltype(destroy))GetProcAddress(module, "xessDestroyContext");
    auto required = (decltype(&xessVKGetRequiredDeviceExtensions))GetProcAddress(module, "xessVKGetRequiredDeviceExtensions");
    if (!create || !init || !execute || !destroy || !required) return false;
    uint32_t count = 0;
    const char* const* names = nullptr;
    if (required(vk, gPhysical, &count, &names) < 0) return false;
    for (uint32_t i = 0; i < count; ++i) {
        if (strcmp(names[i], "VK_EXT_mutable_descriptor_type") != 0) return false;
    }
    return true;
}

void xessShutdown() {
    release();
    if (module) FreeLibrary(module);
    module = nullptr;
}

int xessUpscale(VkCommandBuffer cb, const FsrUpscale& u, unsigned quality) {
    if (!module) return -1;
    auto mode = quality == 5 ? XESS_QUALITY_SETTING_AA : quality == 2 ? XESS_QUALITY_SETTING_QUALITY
        : quality == 1 ? XESS_QUALITY_SETTING_BALANCED : XESS_QUALITY_SETTING_PERFORMANCE;
    bool reset = u.reset;
    if (!context || current.outputResolution.x != u.output->width || current.outputResolution.y != u.output->height
        || current.qualitySetting != mode) {
        if (context) {
            deviceWaitIdle();
            release();
        }
        auto rc = create(instance, gPhysical, gDevice, &context);
        if (rc < 0) {
            setError("XeSS Vulkan context creation failed (%d)", rc);
            return -1;
        }
        current = {};
        current.outputResolution = {u.output->width, u.output->height};
        current.qualitySetting = mode;
        current.initFlags = XESS_INIT_FLAG_INVERTED_DEPTH | XESS_INIT_FLAG_LDR_INPUT_COLOR;
        rc = init(context, &current);
        if (rc < 0) {
            setError("XeSS Vulkan initialization failed (%d)", rc);
            release();
            return -1;
        }
        reset = true;
    }
    xess_vk_execute_params_t e{};
    e.colorTexture = {u.colorView, u.color, {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
                      u.colorFormat, u.renderW, u.renderH};
    e.depthTexture = view(*u.depth);
    e.velocityTexture = view(*u.motion);
    e.outputTexture = view(*u.output);
    e.inputWidth = u.renderW;
    e.inputHeight = u.renderH;
    e.jitterOffsetX = u.jitterX;
    e.jitterOffsetY = -u.jitterY; // XeSS positive Y is up.
    e.exposureScale = 1.0f;
    e.resetHistory = reset;
    transition(cb, e, true);
    auto rc = execute(context, cb, &e);
    transition(cb, e, false);
    if (rc < 0) {
        setError("XeSS dispatch failed (%d)", rc);
        return -1;
    }
    return 1;
}
