// Ocarina Mobile — backend Vulkan (BETA), fase 3: shaders SPIR-V
// (prism + conversor GLSL 450 + glslang embutido, cache em disco), pipelines
// com cache por estado, texturas/descriptors, DrawTriangles com ring buffer
// desenhando direto na swapchain. Fases 1-2: seleção/fallback, swapchain +
// clear + present, ciclo de vida Android, ImGui Vulkan. Framebuffer do
// jogo/MSAA/resolve/readback = fase 4. Ver gfx_vulkan.h e PLANO-VULKAN.md.
// Sem ENABLE_VULKAN, este arquivo é vazio e o jogo usa OpenGL ES como sempre.
#ifdef ENABLE_VULKAN

#include "gfx_vulkan.h"
#include "gfx_vulkan_shader_convert.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <filesystem>
#include <fstream>

#include <SDL2/SDL.h>
#include <SDL2/SDL_vulkan.h>

#include <imgui.h>
#include <imgui_impl_vulkan.h>

#include <prism/processor.h>

#include <glslang/Public/ShaderLang.h>
#include <glslang/SPIRV/GlslangToSpv.h>
#if __has_include(<glslang/Public/ResourceLimits.h>)
#include <glslang/Public/ResourceLimits.h>
#else
#include <glslang/StandAlone/ResourceLimits.h>
#endif

#include "fast/interpreter.h"
#include "ship/Context.h"
#include "ship/config/ConsoleVariable.h"
#include "ship/resource/factory/ShaderFactory.h"
#include "spdlog/spdlog.h"

#ifndef CVAR_VSYNC_ENABLED
#define CVAR_VSYNC_ENABLED "gSettings.VsyncEnabled"
#endif

namespace Fast {
namespace {

// Event watch do SDL: roda na thread que enfileira o evento (JNI no
// Android), não na thread de render. Por isso só grava a flag atômica;
// destruir/recriar objetos Vulkan acontece na thread de render.
int LifecycleEventWatch(void* userdata, SDL_Event* event) {
    auto* state = static_cast<std::atomic<int>*>(userdata);
    if (event->type == SDL_APP_WILLENTERBACKGROUND) {
        state->store(1);
    } else if (event->type == SDL_APP_DIDENTERFOREGROUND) {
        state->store(2);
    }
    return 1;
}

void CheckVkResult(VkResult result) {
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] ImGui Vulkan: VkResult {}.", (int)result);
    }
}

// Push constants do fragment shader (32 bytes, std430). Espelha o bloco
// gerado pelo conversor (gfx_vulkan_shader_convert.h).
struct Fast3DPushConstants {
    int32_t frameCount;
    float noiseScale;
    int32_t textureWidth[2];
    int32_t textureHeight[2];
    int32_t textureFiltering[2];
};
static_assert(sizeof(Fast3DPushConstants) == 32, "push constants devem ter 32 bytes");

// Compila GLSL 450 -> SPIR-V com glslang embutido. Retorna false com log
// (nunca abort, diferente do backend OpenGL).
bool CompileGlslToSpirv(const std::string& source, EShLanguage stage, std::vector<uint32_t>& spirv) {
    static bool initialized = [] {
        glslang::InitializeProcess();
        return true;
    }();
    (void)initialized;

    glslang::TShader shader(stage);
    const char* sources[] = { source.c_str() };
    shader.setStrings(sources, 1);
    shader.setEnvInput(glslang::EShSourceGlsl, stage, glslang::EShClientVulkan, 100);
    shader.setEnvClient(glslang::EShClientVulkan, glslang::EShTargetVulkan_1_0);
    shader.setEnvTarget(glslang::EShTargetSpv, glslang::EShTargetSpv_1_0);

    if (!shader.parse(GetDefaultResources(), 450, false, EShMsgDefault)) {
        SPDLOG_ERROR("[Vulkan beta] glslang parse falhou ({}): {}", stage == EShLangVertex ? "VS" : "FS",
                     shader.getInfoLog());
        return false;
    }
    glslang::TProgram program;
    program.addShader(&shader);
    if (!program.link(EShMsgDefault)) {
        SPDLOG_ERROR("[Vulkan beta] glslang link falhou: {}", program.getInfoLog());
        return false;
    }
    glslang::SpvOptions options;
    options.disableOptimizer = true; // sem SPIRV-Tools embutido
    glslang::GlslangToSpv(*program.getIntermediate(stage), spirv, &options);
    return !spirv.empty();
}

} // namespace

// Definida em gfx_opengl.cpp (mesmo target libultraship): gera a fórmula do
// color combiner para os templates prism. Reusar evita duplicar a lógica;
// se um dia o OpenGL sair do build Android, esta função precisa migrar.
prism::ContextTypes* append_formula(prism::ContextTypes* _, prism::ContextTypes* a_arg,
                                    prism::ContextTypes* a_single, prism::ContextTypes* a_mult,
                                    prism::ContextTypes* a_mix, prism::ContextTypes* a_with_alpha,
                                    prism::ContextTypes* a_only_alpha, prism::ContextTypes* a_alpha,
                                    prism::ContextTypes* a_first_cycle);

GfxRenderingAPIVulkan::~GfxRenderingAPIVulkan() {
    ShutdownVulkan();
}

void GfxRenderingAPIVulkan::ShutdownVulkan() {
    if (mEventWatchRegistered) {
        SDL_DelEventWatch(LifecycleEventWatch, &mLifecycleState);
        mEventWatchRegistered = false;
    }
    if (mDevice != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(mDevice);
    }
    ImGuiShutdown();
    DestroySwapchain();
    if (mDevice != VK_NULL_HANDLE) {
        // Fase 3: pipelines/shaders/texturas/samplers/ring buffers.
        SavePipelineCache();
        ProcessRetired(true);
        for (auto& [key, pipeline] : mPipelines) {
            vkDestroyPipeline(mDevice, pipeline, nullptr);
        }
        mPipelines.clear();
        for (auto& [key, shader] : mShaderPool) {
            if (shader->vertexModule != VK_NULL_HANDLE) {
                vkDestroyShaderModule(mDevice, shader->vertexModule, nullptr);
            }
            if (shader->fragmentModule != VK_NULL_HANDLE) {
                vkDestroyShaderModule(mDevice, shader->fragmentModule, nullptr);
            }
        }
        mShaderPool.clear();
        mCurrentShader = nullptr;
        auto destroyTexture = [this](TextureVulkan& texture) {
            if (texture.view != VK_NULL_HANDLE) {
                vkDestroyImageView(mDevice, texture.view, nullptr);
                texture.view = VK_NULL_HANDLE;
            }
            if (texture.image != VK_NULL_HANDLE) {
                vkDestroyImage(mDevice, texture.image, nullptr);
                texture.image = VK_NULL_HANDLE;
            }
            if (texture.memory != VK_NULL_HANDLE) {
                vkFreeMemory(mDevice, texture.memory, nullptr);
                texture.memory = VK_NULL_HANDLE;
            }
        };
        for (auto& [id, texture] : mTextures) {
            destroyTexture(texture);
        }
        mTextures.clear();
        destroyTexture(mDummyTexture);
        for (auto& [key, sampler] : mSamplerCache) {
            vkDestroySampler(mDevice, sampler, nullptr);
        }
        mSamplerCache.clear();
        if (mPipelineCache != VK_NULL_HANDLE) {
            vkDestroyPipelineCache(mDevice, mPipelineCache, nullptr);
            mPipelineCache = VK_NULL_HANDLE;
        }
        if (mPipelineLayout != VK_NULL_HANDLE) {
            vkDestroyPipelineLayout(mDevice, mPipelineLayout, nullptr);
            mPipelineLayout = VK_NULL_HANDLE;
        }
        if (mDescriptorLayout != VK_NULL_HANDLE) {
            vkDestroyDescriptorSetLayout(mDevice, mDescriptorLayout, nullptr);
            mDescriptorLayout = VK_NULL_HANDLE;
        }
        mDrawResourcesReady = false;
        for (auto& frame : mFrames) {
            if (frame.descriptorPool != VK_NULL_HANDLE) {
                vkDestroyDescriptorPool(mDevice, frame.descriptorPool, nullptr);
                frame.descriptorPool = VK_NULL_HANDLE;
            }
            if (frame.vertexBuffer != VK_NULL_HANDLE) {
                vkDestroyBuffer(mDevice, frame.vertexBuffer, nullptr);
                frame.vertexBuffer = VK_NULL_HANDLE;
                frame.vertexMapped = nullptr;
            }
            if (frame.vertexMemory != VK_NULL_HANDLE) {
                vkFreeMemory(mDevice, frame.vertexMemory, nullptr);
                frame.vertexMemory = VK_NULL_HANDLE;
            }
            if (frame.imageAvailable != VK_NULL_HANDLE) {
                vkDestroySemaphore(mDevice, frame.imageAvailable, nullptr);
                frame.imageAvailable = VK_NULL_HANDLE;
            }
            if (frame.inFlight != VK_NULL_HANDLE) {
                vkDestroyFence(mDevice, frame.inFlight, nullptr);
                frame.inFlight = VK_NULL_HANDLE;
            }
            frame.commandBuffer = VK_NULL_HANDLE; // liberado com o pool
        }
        if (mRenderPass != VK_NULL_HANDLE) {
            vkDestroyRenderPass(mDevice, mRenderPass, nullptr);
            mRenderPass = VK_NULL_HANDLE;
        }
        if (mCommandPool != VK_NULL_HANDLE) {
            vkDestroyCommandPool(mDevice, mCommandPool, nullptr);
            mCommandPool = VK_NULL_HANDLE;
        }
        vkDestroyDevice(mDevice, nullptr);
        mDevice = VK_NULL_HANDLE;
        mGraphicsQueue = VK_NULL_HANDLE;
    }
    if (mSurface != VK_NULL_HANDLE) {
        vkDestroySurfaceKHR(mInstance, mSurface, nullptr);
        mSurface = VK_NULL_HANDLE;
    }
    mSurfaceValid = false;
    if (mInstance != VK_NULL_HANDLE) {
        vkDestroyInstance(mInstance, nullptr);
        mInstance = VK_NULL_HANDLE;
    }
    mPhysicalDevice = VK_NULL_HANDLE;
    mFrameActive = false;
}

bool GfxRenderingAPIVulkan::CreateSurface() {
    if (mSurface != VK_NULL_HANDLE) {
        return true;
    }
    if (mWindow == nullptr || mInstance == VK_NULL_HANDLE) {
        return false;
    }
    if (!SDL_Vulkan_CreateSurface(mWindow, mInstance, &mSurface)) {
        // Comum transitoriamente no resume (ANativeWindow ainda não pronta):
        // quem chama tenta de novo no próximo frame, sem ser fatal.
        SPDLOG_WARN("[Vulkan beta] SDL_Vulkan_CreateSurface falhou: {} (tentando de novo depois).",
                    SDL_GetError());
        mSurface = VK_NULL_HANDLE;
        mSurfaceValid = false;
        return false;
    }
    mSurfaceValid = true;
    return true;
}

bool GfxRenderingAPIVulkan::VulkanInit(SDL_Window* window) {
    if (IsInitialized()) {
        return true;
    }
    mWindow = window;
    if (window == nullptr) {
        SPDLOG_ERROR("[Vulkan beta] VulkanInit sem janela SDL; backend indisponivel.");
        return false;
    }

    // Extensões de instância exigidas pelo SDL para a surface desta plataforma
    // (no Android: VK_KHR_surface + VK_KHR_android_surface).
    unsigned int extCount = 0;
    if (!SDL_Vulkan_GetInstanceExtensions(window, &extCount, nullptr)) {
        SPDLOG_ERROR("[Vulkan beta] SDL_Vulkan_GetInstanceExtensions falhou: {}", SDL_GetError());
        return false;
    }
    std::vector<const char*> extensions(extCount);
    if (!SDL_Vulkan_GetInstanceExtensions(window, &extCount, extensions.data())) {
        SPDLOG_ERROR("[Vulkan beta] SDL_Vulkan_GetInstanceExtensions falhou: {}", SDL_GetError());
        return false;
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "Ocarina Mobile";
    appInfo.applicationVersion = VK_MAKE_VERSION(0, 3, 0);
    appInfo.pEngineName = "libultraship/Fast3D";
    appInfo.apiVersion = VK_API_VERSION_1_0; // garantido a partir da API 24 (minSdk)

    VkInstanceCreateInfo instanceInfo{};
    instanceInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instanceInfo.pApplicationInfo = &appInfo;
    instanceInfo.enabledExtensionCount = extCount;
    instanceInfo.ppEnabledExtensionNames = extensions.data();

    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &mInstance);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateInstance falhou (VkResult {}).", (int)result);
        ShutdownVulkan();
        return false;
    }

    if (!CreateSurface()) {
        ShutdownVulkan();
        return false;
    }

    uint32_t deviceCount = 0;
    vkEnumeratePhysicalDevices(mInstance, &deviceCount, nullptr);
    if (deviceCount == 0) {
        SPDLOG_ERROR("[Vulkan beta] Nenhum VkPhysicalDevice encontrado.");
        ShutdownVulkan();
        return false;
    }
    std::vector<VkPhysicalDevice> devices(deviceCount);
    vkEnumeratePhysicalDevices(mInstance, &deviceCount, devices.data());

    // Escolhe o primeiro device com fila gráfica que apresente na surface e
    // suporte VK_KHR_swapchain.
    for (VkPhysicalDevice candidate : devices) {
        uint32_t extDeviceCount = 0;
        vkEnumerateDeviceExtensionProperties(candidate, nullptr, &extDeviceCount, nullptr);
        std::vector<VkExtensionProperties> deviceExts(extDeviceCount);
        vkEnumerateDeviceExtensionProperties(candidate, nullptr, &extDeviceCount, deviceExts.data());
        bool hasSwapchain = false;
        bool hasMirrorClamp = false;
        for (const auto& ext : deviceExts) {
            if (std::strcmp(ext.extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) {
                hasSwapchain = true;
            }
            // VK_KHR_sampler_mirror_clamp_to_edge: core só em 1.2; em 1.0 é
            // extensão. Sem ela, mirror+clamp cai para clamp-to-edge.
            if (std::strcmp(ext.extensionName, "VK_KHR_sampler_mirror_clamp_to_edge") == 0) {
                hasMirrorClamp = true;
            }
        }
        if (!hasSwapchain) {
            continue;
        }
        uint32_t queueCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, nullptr);
        std::vector<VkQueueFamilyProperties> queues(queueCount);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, &queueCount, queues.data());
        for (uint32_t i = 0; i < queueCount; i++) {
            VkBool32 canPresent = VK_FALSE;
            vkGetPhysicalDeviceSurfaceSupportKHR(candidate, i, mSurface, &canPresent);
            if ((queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && canPresent) {
                mPhysicalDevice = candidate;
                mGraphicsQueueFamily = i;
                mMirrorClampSupported = hasMirrorClamp;
                break;
            }
        }
        if (mPhysicalDevice != VK_NULL_HANDLE) {
            break;
        }
    }
    if (mPhysicalDevice == VK_NULL_HANDLE) {
        SPDLOG_ERROR("[Vulkan beta] Nenhum device com fila grafica + present na surface.");
        ShutdownVulkan();
        return false;
    }
    vkGetPhysicalDeviceProperties(mPhysicalDevice, &mDeviceProps);
    vkGetPhysicalDeviceMemoryProperties(mPhysicalDevice, &mMemoryProps);

    // Depth do render pass da swapchain (fase 3): D32 como o Metal, com
    // fallbacks. Stencil não é usado pelo jogo.
    for (VkFormat candidate : { VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D16_UNORM }) {
        VkFormatProperties props{};
        vkGetPhysicalDeviceFormatProperties(mPhysicalDevice, candidate, &props);
        if (props.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) {
            mDepthFormat = candidate;
            break;
        }
    }
    if (mDepthFormat == VK_FORMAT_UNDEFINED) {
        SPDLOG_ERROR("[Vulkan beta] Nenhum formato de depth suportado.");
        ShutdownVulkan();
        return false;
    }

    const float queuePriority = 1.0f;
    VkDeviceQueueCreateInfo queueInfo{};
    queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    queueInfo.queueFamilyIndex = mGraphicsQueueFamily;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &queuePriority;

    std::vector<const char*> deviceExtensions = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
    if (mMirrorClampSupported) {
        deviceExtensions.push_back("VK_KHR_sampler_mirror_clamp_to_edge");
    }
    VkDeviceCreateInfo deviceInfo{};
    deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = (uint32_t)deviceExtensions.size();
    deviceInfo.ppEnabledExtensionNames = deviceExtensions.data();

    result = vkCreateDevice(mPhysicalDevice, &deviceInfo, nullptr, &mDevice);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateDevice falhou (VkResult {}).", (int)result);
        ShutdownVulkan();
        return false;
    }
    vkGetDeviceQueue(mDevice, mGraphicsQueueFamily, 0, &mGraphicsQueue);

    // Formato precisa existir antes do render pass (a pipeline do ImGui é
    // amarrada a ele); a swapchain em si pode ser adiada se o extent for 0.
    uint32_t formatCount = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(mPhysicalDevice, mSurface, &formatCount, nullptr);
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    vkGetPhysicalDeviceSurfaceFormatsKHR(mPhysicalDevice, mSurface, &formatCount, formats.data());
    if (formats.empty()) {
        SPDLOG_ERROR("[Vulkan beta] Surface sem formatos suportados.");
        ShutdownVulkan();
        return false;
    }
    mSwapchainFormat = ChooseSurfaceFormat(formats).format;

    if (!CreateRenderPass() || !CreateCommandPoolAndBuffers() || !CreateSyncObjects()) {
        ShutdownVulkan();
        return false;
    }

    mVsyncEnabled = QueryVsyncEnabled();
    mSwapchainDirty = true;
    if (!CreateSwapchain()) {
        // Extent 0 transitório não é fatal: StartFrame recria quando houver
        // tamanho válido. Outros erros já foram logados.
        SPDLOG_WARN("[Vulkan beta] Swapchain adiada (sem tamanho valido ainda).");
    }

    if (!InitImGui()) {
        ShutdownVulkan();
        return false;
    }
    if (!EnsureDrawResources()) {
        SPDLOG_WARN("[Vulkan beta] Recursos de desenho nao criados; jogo nao renderiza nesta sessao.");
    }

    SDL_AddEventWatch(LifecycleEventWatch, &mLifecycleState);
    mEventWatchRegistered = true;

    SPDLOG_INFO("[Vulkan beta] Device pronto: {} (Vulkan {}.{}.{}), swapchain {}x{}, {} imagens, "
                "present {}. Fase 3: jogo direto na swapchain (beta, sem teste no aparelho).",
                mDeviceProps.deviceName, VK_VERSION_MAJOR(mDeviceProps.apiVersion),
                VK_VERSION_MINOR(mDeviceProps.apiVersion), VK_VERSION_PATCH(mDeviceProps.apiVersion),
                mSwapchainExtent.width, mSwapchainExtent.height, mSwapchainImages.size(),
                mVsyncEnabled ? "FIFO/vsync" : "sem vsync");
    return true;
}

bool GfxRenderingAPIVulkan::QueryVsyncEnabled() const {
    auto context = Ship::Context::GetInstance();
    if (context == nullptr || context->GetConsoleVariables() == nullptr) {
        return true;
    }
    return context->GetConsoleVariables()->GetInteger(CVAR_VSYNC_ENABLED, 1) != 0;
}

VkSurfaceFormatKHR GfxRenderingAPIVulkan::ChooseSurfaceFormat(const std::vector<VkSurfaceFormatKHR>& formats) const {
    // Manter o formato já em uso (se ainda suportado) evita trocar o render
    // pass — e com ele a pipeline do ImGui — numa recriação de swapchain.
    for (const auto& format : formats) {
        if (mSwapchainFormat != VK_FORMAT_UNDEFINED && format.format == mSwapchainFormat) {
            return format;
        }
    }
    // UNORM primeiro (fase 3): o caminho OpenGL escreve sem conversão sRGB;
    // formato *_SRGB aplicaria linear->sRGB na escrita e lavaria a imagem.
    for (const auto& format : formats) {
        if ((format.format == VK_FORMAT_B8G8R8A8_UNORM || format.format == VK_FORMAT_R8G8B8A8_UNORM) &&
            format.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
            return format;
        }
    }
    for (const auto& format : formats) {
        if ((format.format == VK_FORMAT_B8G8R8A8_SRGB || format.format == VK_FORMAT_R8G8B8A8_SRGB) &&
            format.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
            return format;
        }
    }
    if (formats.size() == 1 && formats[0].format == VK_FORMAT_UNDEFINED) {
        return { VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR };
    }
    return formats[0];
}

VkPresentModeKHR GfxRenderingAPIVulkan::ChoosePresentMode(const std::vector<VkPresentModeKHR>& modes,
                                                          bool vsync) const {
    if (!vsync) {
        // MAILBOX (triple buffer, sem tear) é o ideal sem vsync; IMMEDIATE
        // pode rasgar, mas respeita o pedido de desligar o vsync.
        for (auto mode : modes) {
            if (mode == VK_PRESENT_MODE_MAILBOX_KHR) {
                return mode;
            }
        }
        for (auto mode : modes) {
            if (mode == VK_PRESENT_MODE_IMMEDIATE_KHR) {
                return mode;
            }
        }
    }
    return VK_PRESENT_MODE_FIFO_KHR; // sempre disponível; é o vsync
}

bool GfxRenderingAPIVulkan::CreateRenderPass() {
    // Cor + depth (fase 3). Clear de cor verde bem escuro (loadOp) e depth
    // 1.0 a cada frame; ClearFramebuffer usa vkCmdClearAttachments.
    VkAttachmentDescription attachments[2]{};
    attachments[0].format = mSwapchainFormat;
    attachments[0].samples = VK_SAMPLE_COUNT_1_BIT;
    attachments[0].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    attachments[0].storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    attachments[0].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachments[0].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachments[0].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    attachments[0].finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

    attachments[1].format = mDepthFormat;
    attachments[1].samples = VK_SAMPLE_COUNT_1_BIT;
    attachments[1].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    attachments[1].storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachments[1].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachments[1].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachments[1].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    attachments[1].finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;

    VkAttachmentReference colorRef{};
    colorRef.attachment = 0;
    colorRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    VkAttachmentReference depthRef{};
    depthRef.attachment = 1;
    depthRef.layout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;

    VkSubpassDescription subpass{};
    subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount = 1;
    subpass.pColorAttachments = &colorRef;
    subpass.pDepthStencilAttachment = &depthRef;

    VkSubpassDependency dependency{};
    dependency.srcSubpass = VK_SUBPASS_EXTERNAL;
    dependency.dstSubpass = 0;
    dependency.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                              VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
    dependency.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                              VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
    dependency.srcAccessMask = 0;
    dependency.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                               VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

    VkRenderPassCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
    info.attachmentCount = 2;
    info.pAttachments = attachments;
    info.subpassCount = 1;
    info.pSubpasses = &subpass;
    info.dependencyCount = 1;
    info.pDependencies = &dependency;

    VkResult result = vkCreateRenderPass(mDevice, &info, nullptr, &mRenderPass);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateRenderPass falhou (VkResult {}).", (int)result);
        return false;
    }
    return true;
}

bool GfxRenderingAPIVulkan::CreateSwapchain() {
    if (mDevice == VK_NULL_HANDLE || !mSurfaceValid || mSurface == VK_NULL_HANDLE) {
        return false;
    }

    VkSurfaceCapabilitiesKHR caps{};
    VkResult result = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(mPhysicalDevice, mSurface, &caps);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] SurfaceCapabilities falhou (VkResult {}).", (int)result);
        return false;
    }

    uint32_t formatCount = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(mPhysicalDevice, mSurface, &formatCount, nullptr);
    std::vector<VkSurfaceFormatKHR> formats(formatCount);
    vkGetPhysicalDeviceSurfaceFormatsKHR(mPhysicalDevice, mSurface, &formatCount, formats.data());
    uint32_t modeCount = 0;
    vkGetPhysicalDeviceSurfacePresentModesKHR(mPhysicalDevice, mSurface, &modeCount, nullptr);
    std::vector<VkPresentModeKHR> modes(modeCount);
    vkGetPhysicalDeviceSurfacePresentModesKHR(mPhysicalDevice, mSurface, &modeCount, modes.data());
    if (formats.empty() || modes.empty()) {
        SPDLOG_ERROR("[Vulkan beta] Surface sem formatos/present modes.");
        return false;
    }
    VkSurfaceFormatKHR surfaceFormat = ChooseSurfaceFormat(formats);
    if (surfaceFormat.format != mSwapchainFormat) {
        // Não deveria acontecer (ChooseSurfaceFormat prefere o atual); se
        // acontecer, o render pass/ImGui ficariam incompatíveis.
        SPDLOG_ERROR("[Vulkan beta] Formato da surface mudou ({} -> {}); reinicie o app.",
                     (int)mSwapchainFormat, (int)surfaceFormat.format);
        return false;
    }

    VkExtent2D extent = caps.currentExtent;
    if (extent.width == UINT32_MAX) {
        int width = 0, height = 0;
        SDL_Vulkan_GetDrawableSize(mWindow, &width, &height);
        extent.width = std::clamp((uint32_t)std::max(width, 0), caps.minImageExtent.width,
                                  caps.maxImageExtent.width);
        extent.height = std::clamp((uint32_t)std::max(height, 0), caps.minImageExtent.height,
                                   caps.maxImageExtent.height);
    }
    if (extent.width == 0 || extent.height == 0) {
        return false; // transitório (resume/rotação): tentar no próximo frame
    }

    mMinImageCount = std::max(caps.minImageCount, 2u); // ImGui exige >= 2
    uint32_t imageCount = mMinImageCount + 1;
    if (caps.maxImageCount > 0) {
        imageCount = std::min(imageCount, caps.maxImageCount);
    }
    imageCount = std::max(imageCount, mMinImageCount);

    VkSwapchainCreateInfoKHR info{};
    info.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    info.surface = mSurface;
    info.minImageCount = imageCount;
    info.imageFormat = surfaceFormat.format;
    info.imageColorSpace = surfaceFormat.colorSpace;
    info.imageExtent = extent;
    info.imageArrayLayers = 1;
    info.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    info.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE; // fila gráfica = present
    info.preTransform = caps.currentTransform;
    info.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    info.presentMode = ChoosePresentMode(modes, mVsyncEnabled);
    info.clipped = VK_TRUE;
    info.oldSwapchain = VK_NULL_HANDLE; // a antiga já foi destruída

    result = vkCreateSwapchainKHR(mDevice, &info, nullptr, &mSwapchain);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateSwapchainKHR falhou (VkResult {}).", (int)result);
        mSwapchain = VK_NULL_HANDLE;
        return false;
    }
    mSwapchainExtent = extent;

    uint32_t actualCount = 0;
    vkGetSwapchainImagesKHR(mDevice, mSwapchain, &actualCount, nullptr);
    mSwapchainImages.resize(actualCount);
    vkGetSwapchainImagesKHR(mDevice, mSwapchain, &actualCount, mSwapchainImages.data());

    mSwapchainViews.resize(actualCount);
    mDepthImages.assign(actualCount, VK_NULL_HANDLE);
    mDepthMemories.assign(actualCount, VK_NULL_HANDLE);
    mDepthViews.assign(actualCount, VK_NULL_HANDLE);
    mSwapchainFramebuffers.resize(actualCount);
    mRenderFinished.resize(actualCount, VK_NULL_HANDLE);
    mImagesInFlight.assign(actualCount, VK_NULL_HANDLE);
    for (uint32_t i = 0; i < actualCount; i++) {
        VkImageViewCreateInfo viewInfo{};
        viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        viewInfo.image = mSwapchainImages[i];
        viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
        viewInfo.format = mSwapchainFormat;
        viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        viewInfo.subresourceRange.levelCount = 1;
        viewInfo.subresourceRange.layerCount = 1;
        result = vkCreateImageView(mDevice, &viewInfo, nullptr, &mSwapchainViews[i]);
        if (result != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateImageView falhou (VkResult {}).", (int)result);
            DestroySwapchain();
            return false;
        }

        // Depth próprio por imagem da swapchain (frames em voo não podem
        // compartilhar o mesmo depth sem sincronização extra).
        VkImageCreateInfo depthInfo{};
        depthInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        depthInfo.imageType = VK_IMAGE_TYPE_2D;
        depthInfo.format = mDepthFormat;
        depthInfo.extent = { extent.width, extent.height, 1 };
        depthInfo.mipLevels = 1;
        depthInfo.arrayLayers = 1;
        depthInfo.samples = VK_SAMPLE_COUNT_1_BIT;
        depthInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
        depthInfo.usage = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
        depthInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        depthInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        result = vkCreateImage(mDevice, &depthInfo, nullptr, &mDepthImages[i]);
        if (result != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateImage(depth) falhou (VkResult {}).", (int)result);
            DestroySwapchain();
            return false;
        }
        VkMemoryRequirements depthReq{};
        vkGetImageMemoryRequirements(mDevice, mDepthImages[i], &depthReq);
        VkMemoryAllocateInfo depthAlloc{};
        depthAlloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        depthAlloc.allocationSize = depthReq.size;
        depthAlloc.memoryTypeIndex =
            FindMemoryType(depthReq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (depthAlloc.memoryTypeIndex == UINT32_MAX) {
            depthAlloc.memoryTypeIndex = FindMemoryType(depthReq.memoryTypeBits, 0);
        }
        if (depthAlloc.memoryTypeIndex == UINT32_MAX ||
            vkAllocateMemory(mDevice, &depthAlloc, nullptr, &mDepthMemories[i]) != VK_SUCCESS ||
            vkBindImageMemory(mDevice, mDepthImages[i], mDepthMemories[i], 0) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] Falha ao alocar memoria de depth.");
            DestroySwapchain();
            return false;
        }
        VkImageViewCreateInfo depthViewInfo{};
        depthViewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
        depthViewInfo.image = mDepthImages[i];
        depthViewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
        depthViewInfo.format = mDepthFormat;
        depthViewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
        if (mDepthFormat == VK_FORMAT_D24_UNORM_S8_UINT) {
            depthViewInfo.subresourceRange.aspectMask |= VK_IMAGE_ASPECT_STENCIL_BIT;
        }
        depthViewInfo.subresourceRange.levelCount = 1;
        depthViewInfo.subresourceRange.layerCount = 1;
        result = vkCreateImageView(mDevice, &depthViewInfo, nullptr, &mDepthViews[i]);
        if (result != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateImageView(depth) falhou (VkResult {}).", (int)result);
            DestroySwapchain();
            return false;
        }

        VkImageView attachments[2] = { mSwapchainViews[i], mDepthViews[i] };
        VkFramebufferCreateInfo fbInfo{};
        fbInfo.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        fbInfo.renderPass = mRenderPass;
        fbInfo.attachmentCount = 2;
        fbInfo.pAttachments = attachments;
        fbInfo.width = extent.width;
        fbInfo.height = extent.height;
        fbInfo.layers = 1;
        result = vkCreateFramebuffer(mDevice, &fbInfo, nullptr, &mSwapchainFramebuffers[i]);
        if (result != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateFramebuffer falhou (VkResult {}).", (int)result);
            DestroySwapchain();
            return false;
        }

        VkSemaphoreCreateInfo semInfo{};
        semInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        result = vkCreateSemaphore(mDevice, &semInfo, nullptr, &mRenderFinished[i]);
        if (result != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateSemaphore falhou (VkResult {}).", (int)result);
            DestroySwapchain();
            return false;
        }
    }

    if (mImGuiInitialized) {
        ImGui_ImplVulkan_SetMinImageCount(mMinImageCount);
    }
    mSwapchainDirty = false;
    return true;
}

void GfxRenderingAPIVulkan::DestroySwapchain() {
    if (mDevice == VK_NULL_HANDLE) {
        mSwapchain = VK_NULL_HANDLE;
        mSwapchainImages.clear();
        mSwapchainViews.clear();
        mDepthImages.clear();
        mDepthMemories.clear();
        mDepthViews.clear();
        mSwapchainFramebuffers.clear();
        mRenderFinished.clear();
        mImagesInFlight.clear();
        return;
    }
    for (auto fb : mSwapchainFramebuffers) {
        if (fb != VK_NULL_HANDLE) {
            vkDestroyFramebuffer(mDevice, fb, nullptr);
        }
    }
    for (auto view : mSwapchainViews) {
        if (view != VK_NULL_HANDLE) {
            vkDestroyImageView(mDevice, view, nullptr);
        }
    }
    for (auto view : mDepthViews) {
        if (view != VK_NULL_HANDLE) {
            vkDestroyImageView(mDevice, view, nullptr);
        }
    }
    for (auto image : mDepthImages) {
        if (image != VK_NULL_HANDLE) {
            vkDestroyImage(mDevice, image, nullptr);
        }
    }
    for (auto memory : mDepthMemories) {
        if (memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, memory, nullptr);
        }
    }
    mDepthViews.clear();
    mDepthImages.clear();
    mDepthMemories.clear();
    for (auto sem : mRenderFinished) {
        if (sem != VK_NULL_HANDLE) {
            vkDestroySemaphore(mDevice, sem, nullptr);
        }
    }
    mSwapchainFramebuffers.clear();
    mSwapchainViews.clear();
    mRenderFinished.clear();
    mImagesInFlight.clear();
    mSwapchainImages.clear(); // imagens são da swapchain, não destruir
    if (mSwapchain != VK_NULL_HANDLE) {
        vkDestroySwapchainKHR(mDevice, mSwapchain, nullptr);
        mSwapchain = VK_NULL_HANDLE;
    }
    mSwapchainExtent = { 0, 0 };
    mSwapchainDirty = true;
}

bool GfxRenderingAPIVulkan::RecreateSwapchain() {
    if (mDevice == VK_NULL_HANDLE || mInBackground) {
        return false;
    }
    if (!mSurfaceValid && !CreateSurface()) {
        return false;
    }
    vkDeviceWaitIdle(mDevice);
    DestroySwapchain();
    return CreateSwapchain();
}

bool GfxRenderingAPIVulkan::CreateCommandPoolAndBuffers() {
    VkCommandPoolCreateInfo poolInfo{};
    poolInfo.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    poolInfo.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    poolInfo.queueFamilyIndex = mGraphicsQueueFamily;
    VkResult result = vkCreateCommandPool(mDevice, &poolInfo, nullptr, &mCommandPool);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateCommandPool falhou (VkResult {}).", (int)result);
        return false;
    }
    VkCommandBufferAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    allocInfo.commandPool = mCommandPool;
    allocInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    allocInfo.commandBufferCount = kFramesInFlight;
    VkCommandBuffer buffers[kFramesInFlight];
    result = vkAllocateCommandBuffers(mDevice, &allocInfo, buffers);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkAllocateCommandBuffers falhou (VkResult {}).", (int)result);
        return false;
    }
    for (uint32_t i = 0; i < kFramesInFlight; i++) {
        mFrames[i].commandBuffer = buffers[i];
    }
    return true;
}

bool GfxRenderingAPIVulkan::CreateSyncObjects() {
    VkSemaphoreCreateInfo semInfo{};
    semInfo.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    fenceInfo.flags = VK_FENCE_CREATE_SIGNALED_BIT; // primeiro frame não espera
    for (auto& frame : mFrames) {
        if (vkCreateSemaphore(mDevice, &semInfo, nullptr, &frame.imageAvailable) != VK_SUCCESS ||
            vkCreateFence(mDevice, &fenceInfo, nullptr, &frame.inFlight) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] Falha ao criar semaforo/fence de frame.");
            return false;
        }
    }
    return true;
}

bool GfxRenderingAPIVulkan::InitImGui() {
    ImGui_ImplVulkan_InitInfo info = {};
    info.ApiVersion = VK_API_VERSION_1_0;
    info.Instance = mInstance;
    info.PhysicalDevice = mPhysicalDevice;
    info.Device = mDevice;
    info.QueueFamily = mGraphicsQueueFamily;
    info.Queue = mGraphicsQueue;
    info.DescriptorPool = VK_NULL_HANDLE;
    info.DescriptorPoolSize = 256; // pool interno do backend (fonte + AddTexture)
    info.RenderPass = mRenderPass;
    info.Subpass = 0;
    info.MinImageCount = mMinImageCount;
    info.ImageCount = std::max<uint32_t>((uint32_t)mSwapchainImages.size(), mMinImageCount);
    info.MSAASamples = VK_SAMPLE_COUNT_1_BIT;
    info.CheckVkResultFn = CheckVkResult;
    if (!ImGui_ImplVulkan_Init(&info)) {
        SPDLOG_ERROR("[Vulkan beta] ImGui_ImplVulkan_Init falhou.");
        return false;
    }
    mImGuiInitialized = true;
    // Upload síncrono da fonte agora (fora de frame), em vez de no primeiro
    // NewFrame; usa a queue e espera idle internamente.
    if (!ImGui_ImplVulkan_CreateFontsTexture()) {
        SPDLOG_WARN("[Vulkan beta] CreateFontsTexture do ImGui falhou; menu pode ficar sem fonte.");
    }
    return true;
}

void GfxRenderingAPIVulkan::ImGuiNewFrame() {
    if (mImGuiInitialized) {
        ImGui_ImplVulkan_NewFrame();
    }
}

void GfxRenderingAPIVulkan::ImGuiRenderDrawData(ImDrawData* drawData) {
    if (mImGuiInitialized && mFrameActive && drawData != nullptr) {
        ImGui_ImplVulkan_RenderDrawData(drawData, mFrames[mCurrentFrame].commandBuffer);
    }
}

void GfxRenderingAPIVulkan::ImGuiShutdown() {
    if (mImGuiInitialized) {
        if (mDevice != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(mDevice);
        }
        ImGui_ImplVulkan_Shutdown(); // destrói o pool interno dele
        mImGuiInitialized = false;
    }
}

void GfxRenderingAPIVulkan::OnSurfaceLost() {
    // Thread de render (HandleEvents ou StartFrame via flag do watch).
    mInBackground = true;
    mFrameActive = false;
    if (mDevice != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(mDevice);
    }
    DestroySwapchain(); // swapchain morre antes da surface (spec)
    if (mSurface != VK_NULL_HANDLE) {
        vkDestroySurfaceKHR(mInstance, mSurface, nullptr);
        mSurface = VK_NULL_HANDLE;
    }
    mSurfaceValid = false;
    mSwapchainDirty = true;
}

void GfxRenderingAPIVulkan::OnSurfaceAvailable() {
    mInBackground = false;
    // A surface antiga não sobrevive ao background; garante estado limpo e
    // deixa a recriação para o StartFrame (que tenta de novo se a
    // ANativeWindow ainda não estiver pronta).
    if (mSurface != VK_NULL_HANDLE && !mSurfaceValid) {
        if (mDevice != VK_NULL_HANDLE) {
            vkDeviceWaitIdle(mDevice);
        }
        DestroySwapchain();
        vkDestroySurfaceKHR(mInstance, mSurface, nullptr);
        mSurface = VK_NULL_HANDLE;
    }
    mSwapchainDirty = true;
}

void GfxRenderingAPIVulkan::LogStubOnce(const char* what) {
    if (!mStubLogged) {
        mStubLogged = true;
        SPDLOG_WARN("[Vulkan beta] Backend em construcao: {} ainda nao implementado. "
                    "Use OpenGL ES para jogar.", what);
    }
}

const char* GfxRenderingAPIVulkan::GetName() {
    return "Vulkan";
}

int GfxRenderingAPIVulkan::GetMaxTextureSize() {
    return mDeviceProps.limits.maxImageDimension2D != 0 ? (int)mDeviceProps.limits.maxImageDimension2D : 4096;
}

GfxClipParameters GfxRenderingAPIVulkan::GetClipParameters() {
    // Z 0..1 (interpreter remapeia). Y: invertY=false como Metal/D3D; a
    // inversão para o NDC y-para-baixo do Vulkan é feita no vertex shader
    // (conversor) e o viewport/scissor são convertidos em TransformRect.
    return { true, false };
}

// ---------------------------------------------------------------------------
// Fase 3: recursos de desenho, cache em disco, shaders, pipelines, texturas
// ---------------------------------------------------------------------------

uint32_t GfxRenderingAPIVulkan::FindMemoryType(uint32_t typeBits, VkMemoryPropertyFlags properties) const {
    for (uint32_t i = 0; i < mMemoryProps.memoryTypeCount; i++) {
        if ((typeBits & (1u << i)) && (mMemoryProps.memoryTypes[i].propertyFlags & properties) == properties) {
            return i;
        }
    }
    return UINT32_MAX;
}

bool GfxRenderingAPIVulkan::CreateBuffer(VkDeviceSize size, VkBufferUsageFlags usage,
                                         VkMemoryPropertyFlags properties, VkBuffer& buffer,
                                         VkDeviceMemory& memory, void** mapped) {
    VkBufferCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    info.size = size;
    info.usage = usage;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(mDevice, &info, nullptr, &buffer) != VK_SUCCESS) {
        return false;
    }
    VkMemoryRequirements req{};
    vkGetBufferMemoryRequirements(mDevice, buffer, &req);
    VkMemoryAllocateInfo alloc{};
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = FindMemoryType(req.memoryTypeBits, properties);
    if (alloc.memoryTypeIndex == UINT32_MAX || vkAllocateMemory(mDevice, &alloc, nullptr, &memory) != VK_SUCCESS ||
        vkBindBufferMemory(mDevice, buffer, memory, 0) != VK_SUCCESS) {
        vkDestroyBuffer(mDevice, buffer, nullptr);
        buffer = VK_NULL_HANDLE;
        return false;
    }
    if (mapped != nullptr) {
        if (vkMapMemory(mDevice, memory, 0, size, 0, mapped) != VK_SUCCESS) {
            return false;
        }
    }
    return true;
}

std::string GfxRenderingAPIVulkan::CacheDirectory() {
    if (!mCacheDir.empty()) {
        return mCacheDir;
    }
    // Pasta de dados do app (segue a raiz configurada pelo launcher, ex.
    // /storage/emulated/0/SOH/vulkan_cache). Cache é opcional: qualquer
    // falha aqui só desliga o cache, nunca quebra o jogo.
    std::string dir = Ship::Context::GetPathRelativeToAppDirectory("vulkan_cache");
    std::error_code ec;
    std::filesystem::create_directories(dir, ec);
    if (ec) {
        SPDLOG_WARN("[Vulkan beta] Sem cache em disco ({}): {}", dir, ec.message());
        return "";
    }
    mCacheDir = dir;
    return mCacheDir;
}

namespace {
// Chave do cache de SPIR-V: ids do shader + estado embutido no código
// gerado (filtro three-point, sRGB) + versão do conversor.
std::string ShaderCacheName(uint64_t id0, uint32_t id1, int filterMode, bool srgb) {
    char buf[96];
    std::snprintf(buf, sizeof(buf), "shader_%016llx_%08x_f%d_s%d_v%d.bin", (unsigned long long)id0, id1,
                  filterMode, srgb ? 1 : 0, VulkanShaderConvert::kConverterVersion);
    return buf;
}
constexpr uint32_t kShaderCacheMagic = 0x4F564B33; // "OVK3"
} // namespace

bool GfxRenderingAPIVulkan::LoadShaderCache(uint64_t id0, uint32_t id1, std::vector<uint32_t>& vs,
                                            std::vector<uint32_t>& fs) {
    std::string dir = CacheDirectory();
    if (dir.empty()) {
        return false;
    }
    std::ifstream in(dir + "/" + ShaderCacheName(id0, id1, (int)mCurrentFilterMode, mSrgbMode),
                     std::ios::binary);
    if (!in) {
        return false;
    }
    uint32_t magic = 0, vsWords = 0, fsWords = 0;
    in.read(reinterpret_cast<char*>(&magic), 4);
    in.read(reinterpret_cast<char*>(&vsWords), 4);
    in.read(reinterpret_cast<char*>(&fsWords), 4);
    if (!in || magic != kShaderCacheMagic || vsWords == 0 || fsWords == 0 || vsWords > 1024 * 1024 ||
        fsWords > 1024 * 1024) {
        return false;
    }
    vs.resize(vsWords);
    fs.resize(fsWords);
    in.read(reinterpret_cast<char*>(vs.data()), vsWords * 4);
    in.read(reinterpret_cast<char*>(fs.data()), fsWords * 4);
    return in.good() && vs[0] == 0x07230203 && fs[0] == 0x07230203; // magic SPIR-V
}

void GfxRenderingAPIVulkan::SaveShaderCache(uint64_t id0, uint32_t id1, const std::vector<uint32_t>& vs,
                                            const std::vector<uint32_t>& fs) {
    std::string dir = CacheDirectory();
    if (dir.empty()) {
        return;
    }
    std::ofstream out(dir + "/" + ShaderCacheName(id0, id1, (int)mCurrentFilterMode, mSrgbMode),
                      std::ios::binary | std::ios::trunc);
    if (!out) {
        return;
    }
    uint32_t vsWords = (uint32_t)vs.size(), fsWords = (uint32_t)fs.size();
    out.write(reinterpret_cast<const char*>(&kShaderCacheMagic), 4);
    out.write(reinterpret_cast<const char*>(&vsWords), 4);
    out.write(reinterpret_cast<const char*>(&fsWords), 4);
    out.write(reinterpret_cast<const char*>(vs.data()), vsWords * 4);
    out.write(reinterpret_cast<const char*>(fs.data()), fsWords * 4);
}

void GfxRenderingAPIVulkan::LoadPipelineCache() {
    std::string dir = CacheDirectory();
    std::vector<uint8_t> data;
    if (!dir.empty()) {
        std::ifstream in(dir + "/pipeline_cache.bin", std::ios::binary);
        if (in) {
            data.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
        }
    }
    VkPipelineCacheCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO;
    info.initialDataSize = data.size();
    info.pInitialData = data.empty() ? nullptr : data.data();
    if (vkCreatePipelineCache(mDevice, &info, nullptr, &mPipelineCache) != VK_SUCCESS) {
        // Cache inválido (driver mudou etc.): recriar vazio.
        info.initialDataSize = 0;
        info.pInitialData = nullptr;
        vkCreatePipelineCache(mDevice, &info, nullptr, &mPipelineCache);
    }
}

void GfxRenderingAPIVulkan::SavePipelineCache() {
    if (mPipelineCache == VK_NULL_HANDLE || !mPipelineCacheDirty) {
        return;
    }
    std::string dir = CacheDirectory();
    if (dir.empty()) {
        return;
    }
    size_t size = 0;
    if (vkGetPipelineCacheData(mDevice, mPipelineCache, &size, nullptr) != VK_SUCCESS || size == 0) {
        return;
    }
    std::vector<uint8_t> data(size);
    if (vkGetPipelineCacheData(mDevice, mPipelineCache, &size, data.data()) != VK_SUCCESS) {
        return;
    }
    std::ofstream out(dir + "/pipeline_cache.bin", std::ios::binary | std::ios::trunc);
    if (out) {
        out.write(reinterpret_cast<const char*>(data.data()), size);
        mPipelineCacheDirty = false;
    }
}

bool GfxRenderingAPIVulkan::EnsureDrawResources() {
    if (mDrawResourcesReady) {
        return true;
    }
    if (!IsInitialized()) {
        return false;
    }

    // Um único layout para todos os shaders: 6 combined image samplers
    // (slots não usados recebem a textura dummy) + push constants.
    VkDescriptorSetLayoutBinding bindings[6]{};
    for (uint32_t i = 0; i < 6; i++) {
        bindings[i].binding = i;
        bindings[i].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        bindings[i].descriptorCount = 1;
        bindings[i].stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
    }
    VkDescriptorSetLayoutCreateInfo layoutInfo{};
    layoutInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    layoutInfo.bindingCount = 6;
    layoutInfo.pBindings = bindings;
    if (vkCreateDescriptorSetLayout(mDevice, &layoutInfo, nullptr, &mDescriptorLayout) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateDescriptorSetLayout falhou.");
        return false;
    }

    VkPushConstantRange pushRange{};
    pushRange.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
    pushRange.offset = 0;
    pushRange.size = sizeof(Fast3DPushConstants);
    VkPipelineLayoutCreateInfo pipelineLayoutInfo{};
    pipelineLayoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    pipelineLayoutInfo.setLayoutCount = 1;
    pipelineLayoutInfo.pSetLayouts = &mDescriptorLayout;
    pipelineLayoutInfo.pushConstantRangeCount = 1;
    pipelineLayoutInfo.pPushConstantRanges = &pushRange;
    if (vkCreatePipelineLayout(mDevice, &pipelineLayoutInfo, nullptr, &mPipelineLayout) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreatePipelineLayout falhou.");
        return false;
    }

    LoadPipelineCache();

    for (auto& frame : mFrames) {
        // Pool por slot, resetado no StartFrame após a fence: um descriptor
        // set por draw, sem cache de sets.
        VkDescriptorPoolSize poolSize{};
        poolSize.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        poolSize.descriptorCount = 8192 * 6;
        VkDescriptorPoolCreateInfo poolInfo{};
        poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        poolInfo.maxSets = 8192;
        poolInfo.poolSizeCount = 1;
        poolInfo.pPoolSizes = &poolSize;
        if (vkCreateDescriptorPool(mDevice, &poolInfo, nullptr, &frame.descriptorPool) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateDescriptorPool falhou.");
            return false;
        }
        if (!CreateBuffer(kVertexRingSize, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                          VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                          frame.vertexBuffer, frame.vertexMemory, &frame.vertexMapped)) {
            SPDLOG_ERROR("[Vulkan beta] Falha ao criar ring buffer de vertices.");
            return false;
        }
        frame.vertexOffset = 0;
    }

    // Textura dummy 1x1 branca para slots não usados.
    const uint8_t white[4] = { 255, 255, 255, 255 };
    if (!UploadTextureImage(mDummyTexture, white, 1, 1)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar textura dummy.");
        return false;
    }
    mDummyTexture.sampler = GetOrCreateSampler(false, 2, 2); // nearest + clamp

    mDrawResourcesReady = true;

    // Uploads/samplers que chegaram antes do device existir.
    for (auto& [id, texture] : mTextures) {
        if (texture.sampler == VK_NULL_HANDLE) {
            texture.sampler = GetOrCreateSampler(texture.linearFilter, texture.cms, texture.cmt);
        }
        if (!texture.pendingPixels.empty()) {
            UploadTextureImage(texture, texture.pendingPixels.data(), texture.pendingWidth,
                               texture.pendingHeight);
            texture.pendingPixels.clear();
            texture.pendingPixels.shrink_to_fit();
        }
    }
    return true;
}

VkSampler GfxRenderingAPIVulkan::GetOrCreateSampler(bool linearFilter, uint32_t cms, uint32_t cmt) {
    uint32_t key = (linearFilter ? 1u : 0u) | (cms << 1) | (cmt << 4) | ((uint32_t)mCurrentFilterMode << 7);
    auto it = mSamplerCache.find(key);
    if (it != mSamplerCache.end()) {
        return it->second;
    }
    auto wrapMode = [this](uint32_t cm) {
        switch (cm) {
            case 0: return VK_SAMPLER_ADDRESS_MODE_REPEAT;          // NOMIRROR|WRAP
            case 1: return VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT; // MIRROR|WRAP
            case 3: // MIRROR|CLAMP: core só em 1.2
                return mMirrorClampSupported ? VK_SAMPLER_ADDRESS_MODE_MIRROR_CLAMP_TO_EDGE
                                              : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            case 2:
            default: return VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE; // NOMIRROR|CLAMP
        }
    };
    // Mesma regra do GL/Metal: LINEAR só se o RDP pediu linear E o modo
    // global é FILTER_LINEAR; no modo three-point o sampler é NEAREST e a
    // filtragem é emulada no shader.
    VkFilter filter = (linearFilter && mCurrentFilterMode == FILTER_LINEAR) ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    VkSamplerCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
    info.magFilter = filter;
    info.minFilter = filter;
    info.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    info.addressModeU = wrapMode(cms);
    info.addressModeV = wrapMode(cmt);
    info.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    info.maxLod = 0.0f;
    VkSampler sampler = VK_NULL_HANDLE;
    if (vkCreateSampler(mDevice, &info, nullptr, &sampler) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateSampler falhou.");
        return VK_NULL_HANDLE;
    }
    mSamplerCache[key] = sampler;
    return sampler;
}

void GfxRenderingAPIVulkan::RetireTextureImage(TextureVulkan& texture) {
    if (texture.image == VK_NULL_HANDLE && texture.view == VK_NULL_HANDLE &&
        texture.imguiDescriptor == VK_NULL_HANDLE) {
        return;
    }
    // Draws já gravados (este frame e frames em voo) podem referenciar a
    // imagem/descriptor antigos: destruir só depois que terminarem.
    Retired retired;
    retired.serial = mFrameSerial;
    retired.image = texture.image;
    retired.memory = texture.memory;
    retired.view = texture.view;
    retired.imguiDescriptor = texture.imguiDescriptor;
    mRetired.push_back(retired);
    texture.image = VK_NULL_HANDLE;
    texture.memory = VK_NULL_HANDLE;
    texture.view = VK_NULL_HANDLE;
    texture.imguiDescriptor = VK_NULL_HANDLE;
}

void GfxRenderingAPIVulkan::ProcessRetired(bool forceAll) {
    if (mDevice == VK_NULL_HANDLE) {
        mRetired.clear();
        return;
    }
    std::vector<Retired> keep;
    for (auto& retired : mRetired) {
        if (!forceAll && retired.serial + kFramesInFlight > mFrameSerial) {
            keep.push_back(retired);
            continue;
        }
        if (retired.imguiDescriptor != VK_NULL_HANDLE && mImGuiInitialized) {
            ImGui_ImplVulkan_RemoveTexture(retired.imguiDescriptor);
        }
        if (retired.view != VK_NULL_HANDLE) {
            vkDestroyImageView(mDevice, retired.view, nullptr);
        }
        if (retired.image != VK_NULL_HANDLE) {
            vkDestroyImage(mDevice, retired.image, nullptr);
        }
        if (retired.memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, retired.memory, nullptr);
        }
    }
    mRetired = keep;
}

bool GfxRenderingAPIVulkan::UploadTextureImage(TextureVulkan& texture, const uint8_t* rgba, uint32_t width,
                                               uint32_t height) {
    if (!IsInitialized() || rgba == nullptr || width == 0 || height == 0) {
        return false;
    }
    width = std::min(width, (uint32_t)GetMaxTextureSize());
    height = std::min(height, (uint32_t)GetMaxTextureSize());

    // Imagem nova a cada upload (copy-on-write): a antiga é aposentada, pois
    // draws já gravados podem amostrá-la com o conteúdo anterior.
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;

    VkImageCreateInfo imageInfo{};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = VK_FORMAT_R8G8B8A8_UNORM; // como GL_RGBA8 / Metal RGBA8Unorm
    imageInfo.extent = { width, height, 1 };
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = VK_SAMPLE_COUNT_1_BIT;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(mDevice, &imageInfo, nullptr, &image) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateImage(textura) falhou.");
        return false;
    }
    VkMemoryRequirements req{};
    vkGetImageMemoryRequirements(mDevice, image, &req);
    VkMemoryAllocateInfo alloc{};
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = FindMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (alloc.memoryTypeIndex == UINT32_MAX) {
        alloc.memoryTypeIndex = FindMemoryType(req.memoryTypeBits, 0);
    }
    if (alloc.memoryTypeIndex == UINT32_MAX || vkAllocateMemory(mDevice, &alloc, nullptr, &memory) != VK_SUCCESS ||
        vkBindImageMemory(mDevice, image, memory, 0) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao alocar memoria de textura.");
        vkDestroyImage(mDevice, image, nullptr);
        if (memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, memory, nullptr);
        }
        return false;
    }

    VkDeviceSize stagingSize = (VkDeviceSize)width * height * 4;
    VkBuffer staging = VK_NULL_HANDLE;
    VkDeviceMemory stagingMemory = VK_NULL_HANDLE;
    void* mapped = nullptr;
    if (!CreateBuffer(stagingSize, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, staging,
                      stagingMemory, &mapped)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar staging de textura.");
        vkDestroyImage(mDevice, image, nullptr);
        vkFreeMemory(mDevice, memory, nullptr);
        return false;
    }
    // Cópia síncrona: o ponteiro do chamador morre no retorno.
    std::memcpy(mapped, rgba, (size_t)stagingSize);
    vkUnmapMemory(mDevice, stagingMemory);

    VkCommandBufferAllocateInfo cmdAlloc{};
    cmdAlloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cmdAlloc.commandPool = mCommandPool;
    cmdAlloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cmdAlloc.commandBufferCount = 1;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    if (vkAllocateCommandBuffers(mDevice, &cmdAlloc, &cmd) != VK_SUCCESS) {
        vkDestroyBuffer(mDevice, staging, nullptr);
        vkFreeMemory(mDevice, stagingMemory, nullptr);
        vkDestroyImage(mDevice, image, nullptr);
        vkFreeMemory(mDevice, memory, nullptr);
        return false;
    }
    VkCommandBufferBeginInfo begin{};
    begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &begin);

    auto barrier = [&](VkImageLayout oldLayout, VkImageLayout newLayout, VkAccessFlags srcAccess,
                       VkAccessFlags dstAccess, VkPipelineStageFlags srcStage, VkPipelineStageFlags dstStage) {
        VkImageMemoryBarrier b{};
        b.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        b.oldLayout = oldLayout;
        b.newLayout = newLayout;
        b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.image = image;
        b.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        b.subresourceRange.levelCount = 1;
        b.subresourceRange.layerCount = 1;
        b.srcAccessMask = srcAccess;
        b.dstAccessMask = dstAccess;
        vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &b);
    };
    barrier(VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
    VkBufferImageCopy region{};
    region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.imageSubresource.layerCount = 1;
    region.imageExtent = { width, height, 1 };
    vkCmdCopyBufferToImage(cmd, staging, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
    barrier(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    vkEndCommandBuffer(cmd);

    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &cmd;
    // Submit antes do frame corrente (ainda gravando): a GPU executa o
    // upload primeiro. WaitIdle simplifica a vida do staging; uploads são
    // majoritariamente em carregamento. Otimizar na fase 5 se doer.
    VkResult result = vkQueueSubmit(mGraphicsQueue, 1, &submit, VK_NULL_HANDLE);
    if (result == VK_SUCCESS) {
        vkQueueWaitIdle(mGraphicsQueue);
    }
    vkFreeCommandBuffers(mDevice, mCommandPool, 1, &cmd);
    vkDestroyBuffer(mDevice, staging, nullptr);
    vkFreeMemory(mDevice, stagingMemory, nullptr);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] Upload de textura falhou (VkResult {}).", (int)result);
        vkDestroyImage(mDevice, image, nullptr);
        vkFreeMemory(mDevice, memory, nullptr);
        return false;
    }

    VkImageViewCreateInfo viewInfo{};
    viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    viewInfo.image = image;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = VK_FORMAT_R8G8B8A8_UNORM;
    viewInfo.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    viewInfo.subresourceRange.levelCount = 1;
    viewInfo.subresourceRange.layerCount = 1;
    if (vkCreateImageView(mDevice, &viewInfo, nullptr, &view) != VK_SUCCESS) {
        vkDestroyImage(mDevice, image, nullptr);
        vkFreeMemory(mDevice, memory, nullptr);
        return false;
    }

    RetireTextureImage(texture);
    texture.image = image;
    texture.memory = memory;
    texture.view = view;
    texture.width = width;
    texture.height = height;
    return true;
}

// ---------------------------------------------------------------------------
// Shaders: prism (templates OpenGL do soh.o2r) -> conversor -> glslang
// ---------------------------------------------------------------------------

namespace {

std::optional<std::string> LoadShaderTemplate(const std::string& path) {
    auto init = std::make_shared<Ship::ResourceInitData>();
    init->Type = (uint32_t)Ship::ResourceType::Shader;
    init->ByteOrder = Ship::Endianness::Native;
    init->Format = RESOURCE_FORMAT_BINARY;
    auto context = Ship::Context::GetInstance();
    if (context == nullptr || context->GetResourceManager() == nullptr) {
        return std::nullopt;
    }
    auto res = std::static_pointer_cast<Ship::Shader>(context->GetResourceManager()->LoadResource(path, true, init));
    if (res == nullptr) {
        return std::nullopt;
    }
    return *static_cast<std::string*>(res->GetRawPointer());
}

std::optional<std::string> IncludeLoader(const std::string& path) {
    return LoadShaderTemplate(path);
}

// O template VS chama update_floats para montar o stride; aqui o stride já
// foi calculado a partir de CCFeatures, então é no-op.
prism::ContextTypes* NoopUpdateFloats(prism::ContextTypes*, prism::ContextTypes*) {
    return nullptr;
}

} // namespace

ShaderProgram* GfxRenderingAPIVulkan::CreateAndLoadNewShader(uint64_t shaderId0, uint32_t shaderId1) {
    auto program = std::make_unique<ShaderProgramVulkan>();
    program->shaderId0 = shaderId0;
    program->shaderId1 = shaderId1;

    CCFeatures cc{};
    gfx_cc_get_features(shaderId0, shaderId1, &cc);
    program->numInputs = (uint8_t)cc.numInputs;
    program->usedTextures[0] = cc.usedTextures[0];
    program->usedTextures[1] = cc.usedTextures[1];
    program->usedTextures[2] = cc.used_masks[0];
    program->usedTextures[3] = cc.used_masks[1];
    program->usedTextures[4] = cc.used_blend[0];
    program->usedTextures[5] = cc.used_blend[1];

    // Layout do vértice na ordem exata em que o interpreter escreve e o
    // template declara (locations fixas do conversor).
    auto addAttrib = [&](const char* name, uint8_t size) {
        program->attribs.push_back({ (uint32_t)VulkanShaderConvert::AttributeLocation(name), size });
        program->numFloats += size;
    };
    program->numFloats = 0;
    addAttrib("aVtxPos", 4);
    for (int i = 0; i < 2; i++) {
        if (cc.usedTextures[i]) {
            addAttrib(i == 0 ? "aTexCoord0" : "aTexCoord1", 2);
            if (cc.clamp[i][0]) {
                addAttrib(i == 0 ? "aTexClampS0" : "aTexClampS1", 1);
            }
            if (cc.clamp[i][1]) {
                addAttrib(i == 0 ? "aTexClampT0" : "aTexClampT1", 1);
            }
        }
    }
    if (cc.opt_fog) {
        addAttrib("aFog", 4);
    }
    if (cc.opt_grayscale) {
        addAttrib("aGrayscaleColor", 4);
    }
    for (int i = 0; i < cc.numInputs; i++) {
        std::string name = "aInput" + std::to_string(i + 1);
        addAttrib(name.c_str(), cc.opt_alpha ? 4 : 3);
    }

    bool ok = LoadShaderCache(shaderId0, shaderId1, program->vertexSpirv, program->fragmentSpirv);
    if (!ok) {
        // Gerar GLSL com os mesmos templates prism do OpenGL, contexto de
        // dialeto core (#version 450); o conversor injeta locations/
        // bindings/push constants e nega o Y.
        auto vsTemplate = LoadShaderTemplate("shaders/opengl/default.shader.vs");
        auto fsTemplate = LoadShaderTemplate("shaders/opengl/default.shader.fs");
        if (!vsTemplate || !fsTemplate) {
            SPDLOG_ERROR("[Vulkan beta] Templates de shader nao encontrados no soh.o2r.");
            program->failed = true;
        } else {
            prism::Processor vsProcessor;
            prism::ContextItems vsContext = {
                { "o_textures", M_ARRAY(cc.usedTextures, bool, 2) },
                { "o_clamp", M_ARRAY(cc.clamp, bool, 2, 2) },
                { "o_fog", cc.opt_fog },
                { "o_grayscale", cc.opt_grayscale },
                { "o_alpha", cc.opt_alpha },
                { "o_inputs", cc.numInputs },
                // O template chama update_floats; aqui o stride já foi
                // calculado acima, então o callback é um no-op.
                { "update_floats", (InvokeFunc)NoopUpdateFloats },
                { "GLSL_VERSION", "#version 450" },
                { "attr", "in" },
                { "out", "out" },
                { "opengles", false },
            };
            vsProcessor.populate(vsContext);
            vsProcessor.load(*vsTemplate);
            vsProcessor.bind_include_loader(IncludeLoader);
            std::string vsGlsl = VulkanShaderConvert::ConvertVertexShader(vsProcessor.process());

            prism::Processor fsProcessor;
            prism::ContextItems fsContext = {
                { "o_c", M_ARRAY(cc.c, int, 2, 2, 4) },
                { "o_alpha", cc.opt_alpha },
                { "o_fog", cc.opt_fog },
                { "o_texture_edge", cc.opt_texture_edge },
                { "o_noise", cc.opt_noise },
                { "o_2cyc", cc.opt_2cyc },
                { "o_alpha_threshold", cc.opt_alpha_threshold },
                { "o_invisible", cc.opt_invisible },
                { "o_grayscale", cc.opt_grayscale },
                { "o_textures", M_ARRAY(cc.usedTextures, bool, 2) },
                { "o_masks", M_ARRAY(cc.used_masks, bool, 2) },
                { "o_blend", M_ARRAY(cc.used_blend, bool, 2) },
                { "o_clamp", M_ARRAY(cc.clamp, bool, 2, 2) },
                { "o_inputs", cc.numInputs },
                { "o_do_mix", M_ARRAY(cc.do_mix, bool, 2, 2) },
                { "o_do_single", M_ARRAY(cc.do_single, bool, 2, 2) },
                { "o_do_multiply", M_ARRAY(cc.do_multiply, bool, 2, 2) },
                { "o_color_alpha_same", M_ARRAY(cc.color_alpha_same, bool, 2) },
                { "FILTER_THREE_POINT", FILTER_THREE_POINT },
                { "FILTER_LINEAR", FILTER_LINEAR },
                { "FILTER_NONE", FILTER_NONE },
                { "srgb_mode", mSrgbMode },
                { "SHADER_0", SHADER_0 },
                { "SHADER_INPUT_1", SHADER_INPUT_1 },
                { "SHADER_INPUT_2", SHADER_INPUT_2 },
                { "SHADER_INPUT_3", SHADER_INPUT_3 },
                { "SHADER_INPUT_4", SHADER_INPUT_4 },
                { "SHADER_INPUT_5", SHADER_INPUT_5 },
                { "SHADER_INPUT_6", SHADER_INPUT_6 },
                { "SHADER_INPUT_7", SHADER_INPUT_7 },
                { "SHADER_TEXEL0", SHADER_TEXEL0 },
                { "SHADER_TEXEL0A", SHADER_TEXEL0A },
                { "SHADER_TEXEL1", SHADER_TEXEL1 },
                { "SHADER_TEXEL1A", SHADER_TEXEL1A },
                { "SHADER_1", SHADER_1 },
                { "SHADER_COMBINED", SHADER_COMBINED },
                { "SHADER_NOISE", SHADER_NOISE },
                { "o_three_point_filtering", mCurrentFilterMode == FILTER_THREE_POINT },
                { "append_formula", (InvokeFunc)append_formula },
                { "GLSL_VERSION", "#version 450" },
                { "attr", "in" },
                { "opengles", false },
                { "core_opengl", true },
                { "texture", "texture" },
                { "vOutColor", "vOutColor" },
            };
            fsProcessor.populate(fsContext);
            fsProcessor.load(*fsTemplate);
            fsProcessor.bind_include_loader(IncludeLoader);
            std::string fsGlsl = VulkanShaderConvert::ConvertFragmentShader(fsProcessor.process());

            ok = CompileGlslToSpirv(vsGlsl, EShLangVertex, program->vertexSpirv) &&
                 CompileGlslToSpirv(fsGlsl, EShLangFragment, program->fragmentSpirv);
            if (ok) {
                SaveShaderCache(shaderId0, shaderId1, program->vertexSpirv, program->fragmentSpirv);
            } else {
                SPDLOG_ERROR("[Vulkan beta] Shader {:#x}/{:#x} falhou; draws com ele serao pulados.", shaderId0,
                             shaderId1);
                program->failed = true;
            }
        }
    }

    ShaderProgramVulkan* raw = program.get();
    mShaderPool[std::make_pair(shaderId0, shaderId1)] = std::move(program);
    // Contrato da interface: criar já deixa carregado (interpreter não
    // chama LoadShader depois de criar).
    mCurrentShader = raw;
    return reinterpret_cast<ShaderProgram*>(raw);
}

ShaderProgram* GfxRenderingAPIVulkan::LookupShader(uint64_t shaderId0, uint32_t shaderId1) {
    auto it = mShaderPool.find(std::make_pair(shaderId0, shaderId1));
    return it == mShaderPool.end() ? nullptr : reinterpret_cast<ShaderProgram*>(it->second.get());
}

void GfxRenderingAPIVulkan::LoadShader(ShaderProgram* newPrg) {
    mCurrentShader = reinterpret_cast<ShaderProgramVulkan*>(newPrg);
}

void GfxRenderingAPIVulkan::UnloadShader(ShaderProgram*) {
    // Como o Metal: bind real acontece no DrawTriangles.
}

void GfxRenderingAPIVulkan::ShaderGetInfo(ShaderProgram* prg, uint8_t* numInputs, bool usedTextures[2]) {
    auto* program = reinterpret_cast<ShaderProgramVulkan*>(prg);
    *numInputs = program != nullptr ? program->numInputs : 0;
    usedTextures[0] = program != nullptr && program->usedTextures[0];
    usedTextures[1] = program != nullptr && program->usedTextures[1];
}

// ---------------------------------------------------------------------------
// Pipelines
// ---------------------------------------------------------------------------

VkPipeline GfxRenderingAPIVulkan::GetOrCreatePipeline(const PipelineKey& key) {
    auto it = mPipelines.find(key);
    if (it != mPipelines.end()) {
        return it->second;
    }
    ShaderProgramVulkan* shader = const_cast<ShaderProgramVulkan*>(key.shader);
    if (shader == nullptr || shader->failed) {
        return VK_NULL_HANDLE;
    }
    if (shader->vertexModule == VK_NULL_HANDLE) {
        VkShaderModuleCreateInfo vsInfo{};
        vsInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        vsInfo.codeSize = shader->vertexSpirv.size() * 4;
        vsInfo.pCode = shader->vertexSpirv.data();
        VkShaderModuleCreateInfo fsInfo{};
        fsInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        fsInfo.codeSize = shader->fragmentSpirv.size() * 4;
        fsInfo.pCode = shader->fragmentSpirv.data();
        if (vkCreateShaderModule(mDevice, &vsInfo, nullptr, &shader->vertexModule) != VK_SUCCESS ||
            vkCreateShaderModule(mDevice, &fsInfo, nullptr, &shader->fragmentModule) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateShaderModule falhou.");
            shader->failed = true;
            return VK_NULL_HANDLE;
        }
    }

    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[0].module = shader->vertexModule;
    stages[0].pName = "main";
    stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    stages[1].module = shader->fragmentModule;
    stages[1].pName = "main";

    VkVertexInputBindingDescription binding{};
    binding.binding = 0;
    binding.stride = shader->numFloats * sizeof(float);
    binding.inputRate = VK_VERTEX_INPUT_RATE_VERTEX;
    std::vector<VkVertexInputAttributeDescription> attributes;
    uint32_t offset = 0;
    for (const auto& attrib : shader->attribs) {
        VkVertexInputAttributeDescription desc{};
        desc.location = attrib.location;
        desc.binding = 0;
        desc.format = attrib.size == 1   ? VK_FORMAT_R32_SFLOAT
                      : attrib.size == 2 ? VK_FORMAT_R32G32_SFLOAT
                      : attrib.size == 3 ? VK_FORMAT_R32G32B32_SFLOAT
                                         : VK_FORMAT_R32G32B32A32_SFLOAT;
        desc.offset = offset;
        offset += attrib.size * sizeof(float);
        attributes.push_back(desc);
    }
    VkPipelineVertexInputStateCreateInfo vertexInput{};
    vertexInput.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
    vertexInput.vertexBindingDescriptionCount = 1;
    vertexInput.pVertexBindingDescriptions = &binding;
    vertexInput.vertexAttributeDescriptionCount = (uint32_t)attributes.size();
    vertexInput.pVertexAttributeDescriptions = attributes.data();

    VkPipelineInputAssemblyStateCreateInfo inputAssembly{};
    inputAssembly.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
    inputAssembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

    VkPipelineViewportStateCreateInfo viewportState{};
    viewportState.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
    viewportState.viewportCount = 1;
    viewportState.scissorCount = 1;

    VkPipelineRasterizationStateCreateInfo rasterizer{};
    rasterizer.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
    rasterizer.polygonMode = VK_POLYGON_MODE_FILL;
    rasterizer.cullMode = VK_CULL_MODE_NONE; // culling é na CPU (interpreter)
    rasterizer.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
    rasterizer.lineWidth = 1.0f;
    rasterizer.depthBiasEnable = key.decal ? VK_TRUE : VK_FALSE;
    // Valores via vkCmdSetDepthBias (dynamic), como o polygon offset do GL.

    VkPipelineMultisampleStateCreateInfo multisample{};
    multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
    multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT; // MSAA = fase 4

    VkPipelineDepthStencilStateCreateInfo depthStencil{};
    depthStencil.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
    // Mesma semântica do GL: teste ligado se test ou mask; compare LESS
    // (LEQUAL no decal), ou ALWAYS se só escreve depth.
    depthStencil.depthTestEnable = (key.depthTest || key.depthMask) ? VK_TRUE : VK_FALSE;
    depthStencil.depthWriteEnable = key.depthMask ? VK_TRUE : VK_FALSE;
    depthStencil.depthCompareOp = key.depthTest ? (key.decal ? VK_COMPARE_OP_LESS_OR_EQUAL : VK_COMPARE_OP_LESS)
                                                : VK_COMPARE_OP_ALWAYS;
    depthStencil.depthBoundsTestEnable = VK_FALSE;
    depthStencil.stencilTestEnable = VK_FALSE;

    VkPipelineColorBlendAttachmentState blendAttachment{};
    blendAttachment.blendEnable = key.useAlpha ? VK_TRUE : VK_FALSE;
    blendAttachment.srcColorBlendFactor = VK_BLEND_FACTOR_SRC_ALPHA;
    blendAttachment.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    blendAttachment.colorBlendOp = VK_BLEND_OP_ADD;
    // Alpha preserva o destino (como Metal/D3D; o FB do GL nem tem alpha).
    blendAttachment.srcAlphaBlendFactor = VK_BLEND_FACTOR_ZERO;
    blendAttachment.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
    blendAttachment.alphaBlendOp = VK_BLEND_OP_ADD;
    blendAttachment.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                                     VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo colorBlend{};
    colorBlend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
    colorBlend.attachmentCount = 1;
    colorBlend.pAttachments = &blendAttachment;

    VkDynamicState dynamicStates[] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR,
                                       VK_DYNAMIC_STATE_DEPTH_BIAS };
    VkPipelineDynamicStateCreateInfo dynamicState{};
    dynamicState.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
    dynamicState.dynamicStateCount = 3;
    dynamicState.pDynamicStates = dynamicStates;

    VkGraphicsPipelineCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
    info.stageCount = 2;
    info.pStages = stages;
    info.pVertexInputState = &vertexInput;
    info.pInputAssemblyState = &inputAssembly;
    info.pViewportState = &viewportState;
    info.pRasterizationState = &rasterizer;
    info.pMultisampleState = &multisample;
    info.pDepthStencilState = &depthStencil;
    info.pColorBlendState = &colorBlend;
    info.pDynamicState = &dynamicState;
    info.layout = mPipelineLayout;
    info.renderPass = mRenderPass;
    info.subpass = 0;

    VkPipeline pipeline = VK_NULL_HANDLE;
    if (vkCreateGraphicsPipelines(mDevice, mPipelineCache, 1, &info, nullptr, &pipeline) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateGraphicsPipelines falhou.");
        return VK_NULL_HANDLE;
    }
    mPipelineCacheDirty = true;
    mPipelines[key] = pipeline;
    return pipeline;
}

// ---------------------------------------------------------------------------
// Texturas e estado
// ---------------------------------------------------------------------------

uint32_t GfxRenderingAPIVulkan::NewTexture() {
    uint32_t id = mNextTextureId++;
    mTextures[id] = TextureVulkan{};
    return id;
}

void GfxRenderingAPIVulkan::SelectTexture(int tile, uint32_t textureId) {
    if (tile < 0 || tile >= 6) {
        return;
    }
    mCurrentTextureIds[tile] = textureId;
    mCurrentTile = tile;
}

void GfxRenderingAPIVulkan::UploadTexture(const uint8_t* rgba32Buf, uint32_t width, uint32_t height) {
    uint32_t id = mCurrentTextureIds[mCurrentTile];
    if (id == 0 || rgba32Buf == nullptr || width == 0 || height == 0) {
        return;
    }
    TextureVulkan& texture = mTextures[id];
    if (!IsInitialized() || !mDrawResourcesReady) {
        // Device ainda não existe: guardar cópia e aplicar depois.
        texture.pendingPixels.assign(rgba32Buf, rgba32Buf + (size_t)width * height * 4);
        texture.pendingWidth = width;
        texture.pendingHeight = height;
        texture.width = width;
        texture.height = height;
        return;
    }
    UploadTextureImage(texture, rgba32Buf, width, height);
}

void GfxRenderingAPIVulkan::SetSamplerParameters(int sampler, bool linear_filter, uint32_t cms, uint32_t cmt) {
    if (sampler < 0 || sampler >= 6) {
        return;
    }
    uint32_t id = mCurrentTextureIds[sampler];
    if (id == 0) {
        return;
    }
    TextureVulkan& texture = mTextures[id];
    texture.linearFilter = linear_filter;
    texture.cms = cms;
    texture.cmt = cmt;
    // Flag que o shader lê (nome invertido de propósito, como no GL).
    texture.filtering = !linear_filter ? FILTER_LINEAR : FILTER_THREE_POINT;
    if (IsInitialized() && mDrawResourcesReady) {
        texture.sampler = GetOrCreateSampler(linear_filter, cms, cmt);
    }
}

void GfxRenderingAPIVulkan::DeleteTexture(uint32_t texId) {
    auto it = mTextures.find(texId);
    if (it == mTextures.end()) {
        return;
    }
    RetireTextureImage(it->second);
    mTextures.erase(it);
    for (auto& slot : mCurrentTextureIds) {
        if (slot == texId) {
            slot = 0;
        }
    }
}

void GfxRenderingAPIVulkan::SetDepthTestAndMask(bool depth_test, bool z_upd) {
    mCurrentDepthTest = depth_test;
    mCurrentDepthMask = z_upd;
}

void GfxRenderingAPIVulkan::SetZmodeDecal(bool decal) {
    mCurrentZmodeDecal = decal;
}

void GfxRenderingAPIVulkan::SetViewport(int x, int y, int width, int height) {
    mViewport[0] = x;
    mViewport[1] = y;
    mViewport[2] = width;
    mViewport[3] = height;
}

void GfxRenderingAPIVulkan::SetScissor(int x, int y, int width, int height) {
    mScissor[0] = x;
    mScissor[1] = y;
    mScissor[2] = width;
    mScissor[3] = height;
}

void GfxRenderingAPIVulkan::SetUseAlpha(bool useAlpha) {
    mUseAlpha = useAlpha;
}

void GfxRenderingAPIVulkan::TransformRect(int x, int y, int width, int height, float& outX, float& outY,
                                          float& outW, float& outH) const {
    // Alvo lógico: framebuffer corrente (jogo desenhando direto na
    // swapchain na fase 3) ou janela (fb 0). Coordenadas vêm em origem
    // inferior (estilo GL); convertemos para origem superior e escalamos
    // para caber na swapchain preservando aspecto (letterbox), como o
    // ImGui::Image faria com o framebuffer na fase 4.
    float srcW = (float)mSwapchainExtent.width;
    float srcH = (float)mSwapchainExtent.height;
    if (mCurrentFrameBuffer > 0 && mCurrentFrameBuffer < (int)mFrameBuffers.size()) {
        srcW = (float)mFrameBuffers[mCurrentFrameBuffer].width;
        srcH = (float)mFrameBuffers[mCurrentFrameBuffer].height;
    } else if (!mFrameBuffers.empty() && mFrameBuffers[0].width > 0) {
        srcW = (float)mFrameBuffers[0].width;
        srcH = (float)mFrameBuffers[0].height;
    }
    float scaleX = 1.0f, scaleY = 1.0f;
    float offsetX = 0.0f, offsetY = 0.0f;
    if (srcW > 0 && srcH > 0 && mSwapchainExtent.width > 0 && mSwapchainExtent.height > 0) {
        // "Tela cheia (esticar)" do launcher: mesma CVar que o caminho
        // OpenGL usa no Gui::DrawGame (IgnoreAspectCorrection). Estica o
        // framebuffer pra preencher a swapchain toda, distorcendo se a
        // proporção renderizada difere da tela. Sem ela, letterbox.
        bool stretch = false;
        auto context = Ship::Context::GetInstance();
        if (context != nullptr && context->GetConsoleVariables() != nullptr) {
            stretch = context->GetConsoleVariables()->GetInteger(
                          "gSettings.AdvancedResolution.IgnoreAspectCorrection", 0) != 0;
        }
        if (stretch) {
            scaleX = (float)mSwapchainExtent.width / srcW;
            scaleY = (float)mSwapchainExtent.height / srcH;
        } else {
            scaleX = scaleY =
                std::min((float)mSwapchainExtent.width / srcW, (float)mSwapchainExtent.height / srcH);
            offsetX = ((float)mSwapchainExtent.width - srcW * scaleX) / 2.0f;
            offsetY = ((float)mSwapchainExtent.height - srcH * scaleY) / 2.0f;
        }
    }
    float topY = srcH - (float)y - (float)height;
    outX = offsetX + (float)x * scaleX;
    outY = offsetY + topY * scaleY;
    outW = (float)width * scaleX;
    outH = (float)height * scaleY;
}

void GfxRenderingAPIVulkan::DrawTriangles(float buf_vbo[], size_t buf_vbo_len, size_t buf_vbo_num_tris) {
    if (!mFrameActive || !IsInitialized() || mCurrentShader == nullptr || buf_vbo_num_tris == 0) {
        return;
    }
    if (!EnsureDrawResources()) {
        return;
    }
    PipelineKey key{ mCurrentShader, mCurrentDepthTest != 0, mCurrentDepthMask != 0, mCurrentZmodeDecal != 0,
                     mUseAlpha };
    VkPipeline pipeline = GetOrCreatePipeline(key);
    if (pipeline == VK_NULL_HANDLE) {
        return;
    }

    FrameSync& frame = mFrames[mCurrentFrame];
    VkDeviceSize bytes = buf_vbo_len * sizeof(float);
    VkDeviceSize offset = (frame.vertexOffset + 15) & ~VkDeviceSize(15);
    if (offset + bytes > kVertexRingSize) {
        LogStubOnce("ring buffer de vertices cheio neste frame (draw pulado)");
        return;
    }
    std::memcpy(static_cast<uint8_t*>(frame.vertexMapped) + offset, buf_vbo, (size_t)bytes);
    frame.vertexOffset = offset + bytes;

    // Descriptor set do draw: fotografia dos 6 slots (SelectTexture não é
    // chamado por draw), dummy nos slots vazios/sem upload.
    VkDescriptorSetAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    allocInfo.descriptorPool = frame.descriptorPool;
    allocInfo.descriptorSetCount = 1;
    allocInfo.pSetLayouts = &mDescriptorLayout;
    VkDescriptorSet descriptorSet = VK_NULL_HANDLE;
    if (vkAllocateDescriptorSets(mDevice, &allocInfo, &descriptorSet) != VK_SUCCESS) {
        LogStubOnce("descriptor pool do frame esgotado (draw pulado)");
        return;
    }
    VkDescriptorImageInfo imageInfos[6]{};
    VkWriteDescriptorSet writes[6]{};
    for (uint32_t i = 0; i < 6; i++) {
        const TextureVulkan* texture = &mDummyTexture;
        auto it = mTextures.find(mCurrentTextureIds[i]);
        if (it != mTextures.end() && it->second.view != VK_NULL_HANDLE) {
            texture = &it->second;
        }
        imageInfos[i].sampler = texture->sampler != VK_NULL_HANDLE ? texture->sampler : mDummyTexture.sampler;
        imageInfos[i].imageView = texture->view;
        imageInfos[i].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = descriptorSet;
        writes[i].dstBinding = i;
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[i].pImageInfo = &imageInfos[i];
    }
    vkUpdateDescriptorSets(mDevice, 6, writes, 0, nullptr);

    VkCommandBuffer cmd = frame.commandBuffer;
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mPipelineLayout, 0, 1, &descriptorSet, 0,
                            nullptr);
    VkDeviceSize vertexOffset = offset;
    vkCmdBindVertexBuffers(cmd, 0, 1, &frame.vertexBuffer, &vertexOffset);

    float vx, vy, vw, vh;
    TransformRect(mViewport[0], mViewport[1], mViewport[2], mViewport[3], vx, vy, vw, vh);
    VkViewport viewport{};
    viewport.x = vx;
    viewport.y = vy;
    viewport.width = std::max(vw, 1.0f);
    viewport.height = std::max(vh, 1.0f);
    viewport.minDepth = 0.0f;
    viewport.maxDepth = 1.0f;
    vkCmdSetViewport(cmd, 0, 1, &viewport);

    float sx, sy, sw, sh;
    TransformRect(mScissor[0], mScissor[1], mScissor[2], mScissor[3], sx, sy, sw, sh);
    // Scissor do Vulkan não aceita offset negativo nem extrapolar o alvo.
    int32_t scissorX = std::clamp((int32_t)std::floor(sx), 0, (int32_t)mSwapchainExtent.width);
    int32_t scissorY = std::clamp((int32_t)std::floor(sy), 0, (int32_t)mSwapchainExtent.height);
    int32_t scissorW = std::clamp((int32_t)std::ceil(sw), 0, (int32_t)mSwapchainExtent.width - scissorX);
    int32_t scissorH = std::clamp((int32_t)std::ceil(sh), 0, (int32_t)mSwapchainExtent.height - scissorY);
    VkRect2D scissor{};
    scissor.offset = { scissorX, scissorY };
    scissor.extent = { (uint32_t)std::max(scissorW, 1), (uint32_t)std::max(scissorH, 1) };
    vkCmdSetScissor(cmd, 0, 1, &scissor);

    if (key.decal) {
        // Depth bias do decal: slope como Metal/D3D (constante 0), com o
        // mesmo SSDB do GL conforme o modo anti z-fighting.
        float ssdb = -2.0f;
        int mode = 0;
        auto context = Ship::Context::GetInstance();
        if (context != nullptr && context->GetConsoleVariables() != nullptr) {
#ifdef CVAR_Z_FIGHTING_MODE
            mode = context->GetConsoleVariables()->GetInteger(CVAR_Z_FIGHTING_MODE, 0);
#endif
        }
        float targetHeight = (mCurrentFrameBuffer > 0 && mCurrentFrameBuffer < (int)mFrameBuffers.size())
                                 ? (float)mFrameBuffers[mCurrentFrameBuffer].height
                                 : (float)mSwapchainExtent.height;
        if (mode == 1) {
            ssdb = -targetHeight / 120.0f;
        } else if (mode == 2) {
            ssdb = -targetHeight / 100.0f;
        }
        vkCmdSetDepthBias(cmd, 0.0f, 0.0f, ssdb);
    }

    Fast3DPushConstants push{};
    push.frameCount = (int32_t)mFrameCount;
    push.noiseScale = mCurrentNoiseScale;
    for (int i = 0; i < 2; i++) {
        auto it = mTextures.find(mCurrentTextureIds[i]);
        if (it != mTextures.end()) {
            push.textureWidth[i] = (int32_t)it->second.width;
            push.textureHeight[i] = (int32_t)it->second.height;
            push.textureFiltering[i] = it->second.filtering;
        } else {
            push.textureWidth[i] = 1;
            push.textureHeight[i] = 1;
            push.textureFiltering[i] = FILTER_LINEAR;
        }
    }
    vkCmdPushConstants(cmd, mPipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(push), &push);

    vkCmdDraw(cmd, (uint32_t)(buf_vbo_num_tris * 3), 1, 0, 0);
    mDrewGameThisFrame = true;
}

void GfxRenderingAPIVulkan::Init() {
    if (mFrameBuffers.empty()) {
        mFrameBuffers.resize(1); // id 0 = tela, como nos outros backends
    }
    if (!IsInitialized()) {
        SPDLOG_WARN("[Vulkan beta] Init sem device (VulkanInit nao rodou ou falhou).");
    } else {
        EnsureDrawResources();
    }
}
void GfxRenderingAPIVulkan::OnResize() {
    mSwapchainDirty = true;
}

void GfxRenderingAPIVulkan::StartFrame() {
    mFrameActive = false;
    mDrewGameThisFrame = false;
    mFrameCount++;
    if (!IsInitialized()) {
        return;
    }

    // Lifecycle sinalizado pelo event watch (thread JNI): agir aqui, na
    // thread de render.
    int lifecycle = mLifecycleState.load();
    if (lifecycle == 1 && !mInBackground) {
        OnSurfaceLost();
    } else if (lifecycle == 2) {
        mLifecycleState.store(0);
        OnSurfaceAvailable();
    }
    if (mInBackground) {
        return; // nunca adquirir/apresentar em background
    }

    bool vsync = QueryVsyncEnabled();
    if (vsync != mVsyncEnabled) {
        mVsyncEnabled = vsync;
        mSwapchainDirty = true; // present mode muda com a swapchain
    }
    if (mSwapchainDirty || mSwapchain == VK_NULL_HANDLE) {
        if (!RecreateSwapchain()) {
            return; // sem tamanho/surface ainda: pula o frame, tenta no próximo
        }
    }

    FrameSync& frame = mFrames[mCurrentFrame];
    vkWaitForFences(mDevice, 1, &frame.inFlight, VK_TRUE, UINT64_MAX);
    // Slot livre: descriptor sets e ring buffer do uso anterior já podem
    // ser reciclados; objetos aposentados antigos também.
    if (frame.descriptorPool != VK_NULL_HANDLE) {
        vkResetDescriptorPool(mDevice, frame.descriptorPool, 0);
    }
    frame.vertexOffset = 0;
    ProcessRetired(false);

    VkResult result = vkAcquireNextImageKHR(mDevice, mSwapchain, UINT64_MAX, frame.imageAvailable,
                                            VK_NULL_HANDLE, &mCurrentImage);
    if (result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_ERROR_SURFACE_LOST_KHR) {
        // Fence continua sinalizada (não foi resetada): recriar e tentar uma
        // vez neste frame; surface perdida exige surface nova.
        if (result == VK_ERROR_SURFACE_LOST_KHR) {
            OnSurfaceLost();
            mInBackground = false; // não é background, é surface morta
            mLifecycleState.store(0);
        }
        if (!RecreateSwapchain()) {
            return;
        }
        result = vkAcquireNextImageKHR(mDevice, mSwapchain, UINT64_MAX, frame.imageAvailable, VK_NULL_HANDLE,
                                       &mCurrentImage);
    }
    if (result != VK_SUCCESS && result != VK_SUBOPTIMAL_KHR) {
        SPDLOG_ERROR("[Vulkan beta] vkAcquireNextImageKHR falhou (VkResult {}).", (int)result);
        mSwapchainDirty = true;
        return;
    }
    if (result == VK_SUBOPTIMAL_KHR) {
        mSwapchainDirty = true; // apresenta este frame, recria no próximo
    }

    // Se outra frame em voo ainda usa esta imagem, esperar a fence dela.
    if (mImagesInFlight[mCurrentImage] != VK_NULL_HANDLE) {
        vkWaitForFences(mDevice, 1, &mImagesInFlight[mCurrentImage], VK_TRUE, UINT64_MAX);
    }
    mImagesInFlight[mCurrentImage] = frame.inFlight;

    vkResetFences(mDevice, 1, &frame.inFlight);
    vkResetCommandBuffer(frame.commandBuffer, 0);

    VkCommandBufferBeginInfo beginInfo{};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    if (vkBeginCommandBuffer(frame.commandBuffer, &beginInfo) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkBeginCommandBuffer falhou.");
        // Fence já foi resetada: sinalizar com submit vazio para o próximo
        // StartFrame não esperar para sempre.
        VkSubmitInfo empty{};
        empty.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        vkQueueSubmit(mGraphicsQueue, 1, &empty, frame.inFlight);
        mSwapchainDirty = true;
        return;
    }

    VkClearValue clears[2]{};
    clears[0].color = { { 0.02f, 0.05f, 0.03f, 1.0f } }; // verde bem escuro
    clears[1].depthStencil = { 1.0f, 0 };
    VkRenderPassBeginInfo passInfo{};
    passInfo.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
    passInfo.renderPass = mRenderPass;
    passInfo.framebuffer = mSwapchainFramebuffers[mCurrentImage];
    passInfo.renderArea.offset = { 0, 0 };
    passInfo.renderArea.extent = mSwapchainExtent;
    passInfo.clearValueCount = 2;
    passInfo.pClearValues = clears;
    vkCmdBeginRenderPass(frame.commandBuffer, &passInfo, VK_SUBPASS_CONTENTS_INLINE);

    VkViewport viewport{};
    viewport.width = (float)mSwapchainExtent.width;
    viewport.height = (float)mSwapchainExtent.height;
    viewport.maxDepth = 1.0f;
    vkCmdSetViewport(frame.commandBuffer, 0, 1, &viewport);
    VkRect2D scissor{};
    scissor.extent = mSwapchainExtent;
    vkCmdSetScissor(frame.commandBuffer, 0, 1, &scissor);

    mFrameActive = true;
}

void GfxRenderingAPIVulkan::EndFrame() {
    // Present é no FinishRender (depois do pacing do SwapBuffersBegin).
}

void GfxRenderingAPIVulkan::FinishRender() {
    if (!mFrameActive || !IsInitialized()) {
        return;
    }
    mFrameActive = false;
    FrameSync& frame = mFrames[mCurrentFrame];

    vkCmdEndRenderPass(frame.commandBuffer);
    if (vkEndCommandBuffer(frame.commandBuffer) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkEndCommandBuffer falhou.");
        VkSubmitInfo empty{};
        empty.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        vkQueueSubmit(mGraphicsQueue, 1, &empty, frame.inFlight);
        mSwapchainDirty = true;
        mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
        return;
    }

    VkSemaphore waitSemaphores[] = { frame.imageAvailable };
    VkPipelineStageFlags waitStages[] = { VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT };
    VkSemaphore signalSemaphores[] = { mRenderFinished[mCurrentImage] };
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.waitSemaphoreCount = 1;
    submit.pWaitSemaphores = waitSemaphores;
    submit.pWaitDstStageMask = waitStages;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &frame.commandBuffer;
    submit.signalSemaphoreCount = 1;
    submit.pSignalSemaphores = signalSemaphores;
    VkResult result = vkQueueSubmit(mGraphicsQueue, 1, &submit, frame.inFlight);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkQueueSubmit falhou (VkResult {}).", (int)result);
        VkSubmitInfo empty{};
        empty.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        vkQueueSubmit(mGraphicsQueue, 1, &empty, frame.inFlight);
        mSwapchainDirty = true;
        mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
        return;
    }

    VkPresentInfoKHR present{};
    present.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
    present.waitSemaphoreCount = 1;
    present.pWaitSemaphores = signalSemaphores;
    present.swapchainCount = 1;
    present.pSwapchains = &mSwapchain;
    present.pImageIndices = &mCurrentImage;
    result = vkQueuePresentKHR(mGraphicsQueue, &present);
    if (result == VK_ERROR_OUT_OF_DATE_KHR || result == VK_SUBOPTIMAL_KHR ||
        result == VK_ERROR_SURFACE_LOST_KHR) {
        if (result == VK_ERROR_SURFACE_LOST_KHR) {
            // Não recriar na hora sem native window: marcar e deixar o
            // StartFrame/lifecycle recriar quando houver surface válida.
            mSurfaceValid = false;
        }
        mSwapchainDirty = true;
    } else if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkQueuePresentKHR falhou (VkResult {}).", (int)result);
        mSwapchainDirty = true;
    }

    mFrameSerial++;
    if (mPipelineCacheDirty && mFrameSerial % 600 == 0) {
        SavePipelineCache();
    }
    mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
}

int GfxRenderingAPIVulkan::CreateFramebuffer() {
    mFrameBuffers.emplace_back();
    return (int)mFrameBuffers.size() - 1;
}

void GfxRenderingAPIVulkan::UpdateFramebufferParameters(int fb_id, uint32_t width, uint32_t height,
                                                        uint32_t msaa_level, bool opengl_invertY, bool,
                                                        bool has_depth_buffer, bool) {
    if (fb_id < 0 || fb_id >= (int)mFrameBuffers.size()) {
        return;
    }
    // Fase 3: só registra dimensões (usadas para escalar o desenho direto
    // na swapchain). Imagem própria/MSAA = fase 4. Chamado todo frame:
    // precisa ser barato.
    FramebufferVulkan& fb = mFrameBuffers[fb_id];
    fb.width = width > 0 ? width : 1;
    fb.height = height > 0 ? height : 1;
    fb.msaaLevel = msaa_level;
    fb.invertY = opengl_invertY;
    fb.hasDepthBuffer = has_depth_buffer;
}

void GfxRenderingAPIVulkan::StartDrawToFramebuffer(int fbId, float noiseScale) {
    if (fbId < 0 || fbId >= (int)mFrameBuffers.size()) {
        fbId = 0;
    }
    mCurrentFrameBuffer = fbId;
    if (noiseScale != 0.0f) {
        mCurrentNoiseScale = 1.0f / noiseScale;
    }
    // Fase 3: qualquer framebuffer desenha direto na swapchain (render pass
    // aberto no StartFrame), escalado em TransformRect. Framebuffer de
    // verdade (imagem própria + ImGui::Image) é a fase 4.
}

void GfxRenderingAPIVulkan::CopyFramebuffer(int, int, int, int, int, int, int, int, int, int) {
    LogStubOnce("CopyFramebuffer (fase 4)");
}

void GfxRenderingAPIVulkan::ClearFramebuffer(bool color, bool depth) {
    if (!mFrameActive || (!color && !depth)) {
        return;
    }
    if (color && mCurrentFrameBuffer == 0 && mDrewGameThisFrame) {
        // O interpreter limpa a tela antes de apresentar o framebuffer do
        // jogo via ImGui; como na fase 3 o jogo já foi desenhado direto na
        // swapchain, limpar apagaria o jogo. Na fase 4 (FB de verdade)
        // este clear volta a ser honrado.
        color = false;
        if (!depth) {
            return;
        }
    }
    VkClearAttachment clears[2]{};
    uint32_t count = 0;
    if (color) {
        clears[count].aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        clears[count].colorAttachment = 0;
        clears[count].clearValue.color = { { 0.0f, 0.0f, 0.0f, 1.0f } };
        count++;
    }
    if (depth) {
        clears[count].aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
        if (mDepthFormat == VK_FORMAT_D24_UNORM_S8_UINT) {
            clears[count].aspectMask |= VK_IMAGE_ASPECT_STENCIL_BIT;
        }
        clears[count].clearValue.depthStencil = { 1.0f, 0 };
        count++;
    }
    VkClearRect rect{};
    rect.rect.offset = { 0, 0 };
    rect.rect.extent = mSwapchainExtent;
    rect.baseArrayLayer = 0;
    rect.layerCount = 1;
    vkCmdClearAttachments(mFrames[mCurrentFrame].commandBuffer, count, clears, 1, &rect);
}

void GfxRenderingAPIVulkan::ReadFramebufferToCPU(int, uint32_t width, uint32_t height, uint16_t* rgba16Buf) {
    LogStubOnce("ReadFramebufferToCPU (fase 4)");
    if (rgba16Buf != nullptr) {
        for (uint32_t i = 0; i < width * height; i++) {
            rgba16Buf[i] = 0;
        }
    }
}

void GfxRenderingAPIVulkan::ResolveMSAAColorBuffer(int, int) {
    // Fase 4 (MSAA). Sem MSAA nesta fase, nada a resolver.
}

std::unordered_map<std::pair<float, float>, uint16_t, hash_pair_ff>
GfxRenderingAPIVulkan::GetPixelDepth(int, const std::set<std::pair<float, float>>& coordinates) {
    LogStubOnce("GetPixelDepth (fase 4)");
    // O chamador acessa o resultado sem checar: devolver uma entrada para
    // cada coordenada pedida (0 = longe), nunca mapa vazio.
    std::unordered_map<std::pair<float, float>, uint16_t, hash_pair_ff> result;
    for (const auto& coord : coordinates) {
        result[coord] = 0;
    }
    return result;
}

void* GfxRenderingAPIVulkan::GetFramebufferTextureId(int) {
    // Fase 3 desenha direto na swapchain: retornar nullptr faz a Gui pular
    // o ImGui::Image (o jogo já está na tela). Fase 4: VkDescriptorSet do
    // framebuffer via ImGui_ImplVulkan_AddTexture.
    return nullptr;
}

void GfxRenderingAPIVulkan::SelectTextureFb(int) {
    // Framebuffer como textura é fase 4; por ora slot 0 = dummy.
    LogStubOnce("SelectTextureFb (fase 4)");
    SelectTexture(0, 0);
}

void GfxRenderingAPIVulkan::SetTextureFilter(FilteringMode mode) {
    // Como no GL: limpa o cache de texturas do interpreter. Shaders já
    // criados mantêm o three-point embutido (paridade com o GL, que também
    // não invalida o pool); samplers novos usam o modo novo porque ele
    // entra na chave do cache de samplers.
    gfx_texture_cache_clear();
    mCurrentFilterMode = mode;
}

FilteringMode GfxRenderingAPIVulkan::GetTextureFilter() {
    return mCurrentFilterMode;
}

void GfxRenderingAPIVulkan::SetSrgbMode() {
    mSrgbMode = true;
}

ImTextureID GfxRenderingAPIVulkan::GetTextureById(int id) {
    auto it = mTextures.find((uint32_t)id);
    if (it == mTextures.end() || it->second.view == VK_NULL_HANDLE || !mImGuiInitialized) {
        return nullptr;
    }
    TextureVulkan& texture = it->second;
    if (texture.imguiDescriptor == VK_NULL_HANDLE) {
        VkSampler sampler = texture.sampler != VK_NULL_HANDLE ? texture.sampler : mDummyTexture.sampler;
        texture.imguiDescriptor =
            ImGui_ImplVulkan_AddTexture(sampler, texture.view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }
    return (ImTextureID)texture.imguiDescriptor;
}

} // namespace Fast
#endif // ENABLE_VULKAN
