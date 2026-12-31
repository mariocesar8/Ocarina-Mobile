// Ocarina Mobile — backend Vulkan (BETA), fase 5: probe antes da seleção,
// trial com janela/surface/swapchain reais antes de comprometer (fallback
// OpenGL ES na mesma abertura), shutdown ordenado, ciclo de vida revisado.
// Fase 4: framebuffer interno
// próprio (cor RGBA8 + depth, MSAA com resolve, resolução interna real),
// apresentação via ImGui::Image, copy/readback/GetPixelDepth/SelectTextureFb,
// pós-filtro FXAA/upscale, present mode por VSync/refresh/limitador.
// Fases 1-3: seleção/fallback, swapchain + present, ciclo de vida Android,
// ImGui Vulkan, shaders SPIR-V (prism + conversor + glslang, cache em
// disco), pipelines, texturas, DrawTriangles com ring buffer.
// Ver gfx_vulkan.h e PLANO-VULKAN.md.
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
#include <SPIRV/GlslangToSpv.h> // raiz do repo glslang e o include dir (SPIRV/, nao glslang/SPIRV/)
#if __has_include(<glslang/Public/ResourceLimits.h>)
#include <glslang/Public/ResourceLimits.h>
#else
#include <glslang/StandAlone/ResourceLimits.h>
#endif

#include "fast/interpreter.h"
#include "ship/Context.h"
#include "ship/config/ConsoleVariable.h"
#include "ship/resource/ResourceManager.h"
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
    if (event->type == SDL_APP_WILLENTERBACKGROUND || event->type == SDL_APP_TERMINATING) {
        state->store(1);
    } else if (event->type == SDL_APP_DIDENTERFOREGROUND) {
        state->store(2);
    }
    return 1;
}

std::atomic<bool> gImGuiVkFailed{ false };
void CheckVkResult(VkResult result) {
    if (result != VK_SUCCESS) {
        gImGuiVkFailed.store(true);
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

    if (!shader.parse(GetDefaultResources(), 450, false,
                      (EShMessages)(EShMsgDefault | EShMsgVulkanRules | EShMsgSpvRules))) {
        SPDLOG_ERROR("[Vulkan beta] glslang parse falhou ({}): {}", stage == EShLangVertex ? "VS" : "FS",
                     shader.getInfoLog());
        return false;
    }
    glslang::TProgram program;
    program.addShader(&shader);
    if (!program.link((EShMessages)(EShMsgDefault | EShMsgVulkanRules | EShMsgSpvRules))) {
        SPDLOG_ERROR("[Vulkan beta] glslang link falhou: {}", program.getInfoLog());
        return false;
    }
    if (program.getIntermediate(stage) == nullptr) {
        SPDLOG_ERROR("[Vulkan beta] glslang sem intermediario apos link.");
        return false;
    }
    glslang::SpvOptions options;
    options.disableOptimizer = true; // sem SPIRV-Tools embutido
    glslang::GlslangToSpv(*program.getIntermediate(stage), spirv, &options);
    return !spirv.empty();
}


// Ocarina Mobile: a tentativa Vulkan acontece ANTES de o log do motor
// existir (construtor da janela, antes de InitLogging), entao SPDLOG
// daqui nao chegava ao arquivo exportado e o fallback parecia "nem
// tentou". Cada etapa tambem vai para vulkan_status.txt na pasta de
// dados, que o exportar log inclui. Sobrescreve a cada abertura com
// Vulkan escolhida: o arquivo sempre mostra a ultima tentativa.
void VulkanStatusWrite(const std::string& line, bool reset) {
    try {
        auto path = Ship::Context::GetPathRelativeToAppDirectory("vulkan_status.txt");
        std::ofstream out(path, reset ? std::ios::trunc : std::ios::app);
        if (out) {
            out << line << "\n";
        }
    } catch (...) {
    }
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

bool VulkanProbe() {
    // Fase 5: ver gfx_vulkan.h. Sem SDL e sem janela: só loader + driver.
    // O link direto com libvulkan.so é seguro a partir da API 24 (minSdk):
    // a biblioteca existe mesmo em aparelho sem GPU Vulkan — é o loader que
    // responde "sem device/driver" aqui, e aí caímos para OpenGL ES.
    static std::atomic<int> cached{ -1 }; // -1 desconhecido, 0 sem suporte, 1 ok
    int known = cached.load();
    VulkanStatusWrite("Tentativa Vulkan: teste do aparelho (probe) iniciado.", true);
    if (known >= 0) {
        VulkanStatusWrite(known == 1 ? "Probe ok (cache do processo)." : "Probe reprovado (cache do processo).",
                          false);
        return known == 1;
    }
    auto fail = [](const char* reason) {
        VulkanStatusWrite(std::string("Probe reprovado: ") + reason + ". OpenGL ES assumiu nesta abertura.", false);
        SPDLOG_WARN("[Vulkan beta] Probe: {}; usando OpenGL ES nesta abertura. "
                    "A opcao no launcher volta para OpenGL ES; da para escolher Vulkan de novo depois.",
                    reason);
        cached.store(0);
        return false;
    };

    // Extensões de instance da surface desta plataforma (as mesmas que o
    // SDL pede em VulkanInitCore; aqui sem janela para perguntar ao SDL).
    std::vector<const char*> wantedExtensions = { VK_KHR_SURFACE_EXTENSION_NAME };
#ifdef __ANDROID__
    // Literal: a macro VK_KHR_ANDROID_SURFACE_EXTENSION_NAME só existe com
    // VK_USE_PLATFORM_ANDROID_KHR definido, o que o build não garante.
    wantedExtensions.push_back("VK_KHR_android_surface");
#endif
    uint32_t extCount = 0;
    if (vkEnumerateInstanceExtensionProperties(nullptr, &extCount, nullptr) != VK_SUCCESS || extCount == 0) {
        return fail("loader Vulkan sem extensoes de instance (driver ausente?)");
    }
    std::vector<VkExtensionProperties> instanceExts(extCount);
    vkEnumerateInstanceExtensionProperties(nullptr, &extCount, instanceExts.data());
    for (const char* wanted : wantedExtensions) {
        bool found = false;
        for (const auto& ext : instanceExts) {
            if (std::strcmp(ext.extensionName, wanted) == 0) {
                found = true;
                break;
            }
        }
        if (!found) {
            return fail((std::string("extensao de instance ausente: ") + wanted).c_str());
        }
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
    instanceInfo.enabledExtensionCount = (uint32_t)wantedExtensions.size();
    instanceInfo.ppEnabledExtensionNames = wantedExtensions.data();

    VkInstance instance = VK_NULL_HANDLE;
    VkResult result = vkCreateInstance(&instanceInfo, nullptr, &instance);
    if (result != VK_SUCCESS) {
        return fail((std::string("vkCreateInstance falhou (VkResult ") + std::to_string((int)result) + ")").c_str());
    }
    VulkanStatusWrite("Probe: instance criada, enumerando devices.", false);

    uint32_t deviceCount = 0;
    vkEnumeratePhysicalDevices(instance, &deviceCount, nullptr);
    std::vector<VkPhysicalDevice> devices(deviceCount);
    if (deviceCount > 0) {
        vkEnumeratePhysicalDevices(instance, &deviceCount, devices.data());
    }

    // Mesmo critério de VulkanInitCore (menos present na surface, que exige
    // janela — isso o trial valida depois): swapchain + fila gráfica +
    // formato de depth, e logical device criado de verdade.
    for (VkPhysicalDevice candidate : devices) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(candidate, &props);
        if (props.apiVersion < VK_API_VERSION_1_0) {
            continue;
        }
        uint32_t devExtCount = 0;
        vkEnumerateDeviceExtensionProperties(candidate, nullptr, &devExtCount, nullptr);
        std::vector<VkExtensionProperties> deviceExts(devExtCount);
        vkEnumerateDeviceExtensionProperties(candidate, nullptr, &devExtCount, deviceExts.data());
        bool hasSwapchain = false;
        bool hasMirrorClamp = false;
        for (const auto& ext : deviceExts) {
            if (std::strcmp(ext.extensionName, VK_KHR_SWAPCHAIN_EXTENSION_NAME) == 0) {
                hasSwapchain = true;
            }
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
        uint32_t graphicsFamily = UINT32_MAX;
        for (uint32_t i = 0; i < queueCount; i++) {
            if (queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
                graphicsFamily = i;
                break;
            }
        }
        if (graphicsFamily == UINT32_MAX) {
            continue;
        }
        bool hasDepth = false;
        for (VkFormat format : { VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D16_UNORM }) {
            VkFormatProperties formatProps{};
            vkGetPhysicalDeviceFormatProperties(candidate, format, &formatProps);
            if (formatProps.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) {
                hasDepth = true;
                break;
            }
        }
        if (!hasDepth) {
            continue;
        }

        const float queuePriority = 1.0f;
        VkDeviceQueueCreateInfo queueInfo{};
        queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        queueInfo.queueFamilyIndex = graphicsFamily;
        queueInfo.queueCount = 1;
        queueInfo.pQueuePriorities = &queuePriority;
        std::vector<const char*> deviceExtensions = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
        if (hasMirrorClamp) {
            deviceExtensions.push_back("VK_KHR_sampler_mirror_clamp_to_edge");
        }
        VkDeviceCreateInfo deviceInfo{};
        deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        deviceInfo.queueCreateInfoCount = 1;
        deviceInfo.pQueueCreateInfos = &queueInfo;
        deviceInfo.enabledExtensionCount = (uint32_t)deviceExtensions.size();
        deviceInfo.ppEnabledExtensionNames = deviceExtensions.data();

        VkDevice device = VK_NULL_HANDLE;
        if (vkCreateDevice(candidate, &deviceInfo, nullptr, &device) != VK_SUCCESS) {
            continue; // tenta o próximo device, se houver
        }
        vkDestroyDevice(device, nullptr);
        VulkanStatusWrite(std::string("Probe ok: ") + props.deviceName + ".", false);
        SPDLOG_INFO("[Vulkan beta] Probe ok: {} (Vulkan {}.{}.{}).", props.deviceName,
                    VK_VERSION_MAJOR(props.apiVersion), VK_VERSION_MINOR(props.apiVersion),
                    VK_VERSION_PATCH(props.apiVersion));
        vkDestroyInstance(instance, nullptr);
        cached.store(1);
        return true;
    }

    vkDestroyInstance(instance, nullptr);
    return fail("nenhum device Vulkan com fila grafica + swapchain + depth neste aparelho/driver");
}

GfxRenderingAPIVulkan::~GfxRenderingAPIVulkan() {
    ShutdownVulkan();
}

void GfxRenderingAPIVulkan::ShutdownVulkan() {
    if (mEventWatchRegistered) {
        // O Destroy() do window backend (SDL_Quit) roda antes deste destrutor;
        // so remover o watch se o SDL ainda estiver de pe.
        if (SDL_WasInit(SDL_INIT_EVENTS) != 0) {
            SDL_DelEventWatch(LifecycleEventWatch, &mLifecycleState);
        }
        mEventWatchRegistered = false;
    }
    if (mDevice != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(mDevice);
    }
    ImGuiShutdown();
    DestroySwapchain();
    if (mDevice != VK_NULL_HANDLE) {
        // Fase 4: framebuffers internos (descriptors do ImGui ja morreram
        // com o pool dele no ImGuiShutdown; so imagens/views/framebuffers).
        for (auto& fb : mFrameBuffers) {
            fb.imguiDescriptor = VK_NULL_HANDLE;
            fb.imguiDescriptorView = VK_NULL_HANDLE;
            DestroyFramebufferImagesNow(fb);
        }
        if (mPostPipeline != VK_NULL_HANDLE) {
            vkDestroyPipeline(mDevice, mPostPipeline, nullptr);
            mPostPipeline = VK_NULL_HANDLE;
        }
        if (mPostVertexModule != VK_NULL_HANDLE) {
            vkDestroyShaderModule(mDevice, mPostVertexModule, nullptr);
            mPostVertexModule = VK_NULL_HANDLE;
        }
        if (mPostFragmentModule != VK_NULL_HANDLE) {
            vkDestroyShaderModule(mDevice, mPostFragmentModule, nullptr);
            mPostFragmentModule = VK_NULL_HANDLE;
        }
        if (mPostPipelineLayout != VK_NULL_HANDLE) {
            vkDestroyPipelineLayout(mDevice, mPostPipelineLayout, nullptr);
            mPostPipelineLayout = VK_NULL_HANDLE;
        }
        if (mReadbackBuffer != VK_NULL_HANDLE) {
            vkDestroyBuffer(mDevice, mReadbackBuffer, nullptr);
            mReadbackBuffer = VK_NULL_HANDLE;
            mReadbackMapped = nullptr;
        }
        if (mReadbackMemory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, mReadbackMemory, nullptr);
            mReadbackMemory = VK_NULL_HANDLE;
            mReadbackSize = 0;
        }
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
        if (mLinearClampSampler != VK_NULL_HANDLE) {
            vkDestroySampler(mDevice, mLinearClampSampler, nullptr);
            mLinearClampSampler = VK_NULL_HANDLE;
        }
        mFbTextureSampler = VK_NULL_HANDLE; // pertence ao cache de samplers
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
        if (mRenderPassSwapchainLoad != VK_NULL_HANDLE) {
            vkDestroyRenderPass(mDevice, mRenderPassSwapchainLoad, nullptr);
            mRenderPassSwapchainLoad = VK_NULL_HANDLE;
        }
        for (auto& [samples, pass] : mFbRenderPasses) {
            vkDestroyRenderPass(mDevice, pass, nullptr);
        }
        mFbRenderPasses.clear();
        if (mRenderPassPost != VK_NULL_HANDLE) {
            vkDestroyRenderPass(mDevice, mRenderPassPost, nullptr);
            mRenderPassPost = VK_NULL_HANDLE;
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
    mRecording = false;
    mOpenPassFb = -1;
    mWindow = nullptr; // janela é do gfx_sdl2 (ou do trial, que a destrói)
}

void GfxRenderingAPIVulkan::ShutdownForWindowDestroy() {
    // Fase 5: chamado pelo gfx_sdl2::Destroy antes de SDL_DestroyWindow/
    // SDL_Quit. Idempotente: o destrutor chama ShutdownVulkan de novo e
    // encontra tudo nulo.
    ShutdownVulkan();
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

bool GfxRenderingAPIVulkan::VulkanTrialInit(const char* gameName, uint32_t width, uint32_t height, int32_t posX,
                                            int32_t posY, bool startFullScreen) {
    // Fase 5: trial antes de comprometer (ver gfx_vulkan.h). SDL_Init é
    // refcounted; o gfx_sdl2 chama de novo na inicialização normal.
    if (IsInitialized()) {
        return true;
    }
    SDL_Init(SDL_INIT_VIDEO);
    char title[512];
    snprintf(title, sizeof(title), "%s (Vulkan)", gameName != nullptr ? gameName : "Ocarina Mobile");
#ifdef __IOS__
    Uint32 flags = SDL_WINDOW_BORDERLESS | SDL_WINDOW_SHOWN | SDL_WINDOW_VULKAN;
#else
    Uint32 flags = SDL_WINDOW_SHOWN | SDL_WINDOW_RESIZABLE | SDL_WINDOW_ALLOW_HIGHDPI | SDL_WINDOW_VULKAN;
#endif
    SDL_Window* window = SDL_CreateWindow(title, posX, posY, (int)width, (int)height, flags);
    if (window == nullptr) {
        // SDL_CreateWindow com SDL_WINDOW_VULKAN falha se libvulkan.so ou as
        // extensões de surface não existirem no aparelho.
        VulkanStatusWrite(std::string("Trial reprovado: SDL_CreateWindow(Vulkan) falhou: ") + SDL_GetError() +
                              ". OpenGL ES assumiu nesta abertura.",
                          false);
        SPDLOG_WARN("[Vulkan beta] Trial: SDL_CreateWindow(Vulkan) falhou: {}; caindo para OpenGL ES.",
                    SDL_GetError());
        return false;
    }
    // Como no OpenGL (fullscreen antes do contexto): estilo/tamanho final
    // ANTES de surface/swapchain, senao a transicao immersive/fullscreen
    // do Android invalida o extent no meio da abertura.
    if (startFullScreen) {
        SDL_SetWindowFullscreen(window, SDL_WINDOW_FULLSCREEN_DESKTOP);
    }
    // Surface transitoria (immersive/refresh/dialog destruindo ou
    // redimensionando) nao pode reprovar de vez: bombear eventos e tentar
    // de novo algumas vezes, como o EGL/SDL faz no caminho OpenGL.
    bool coreOk = false;
    for (int attempt = 0; attempt < 4 && !coreOk; attempt++) {
        SDL_PumpEvents();
        coreOk = VulkanInitCore(window);
        if (!coreOk && attempt < 3) {
            VulkanStatusWrite("Trial: tentativa " + std::to_string(attempt + 1) +
                                  " falhou; tentando de novo apos bombear eventos.",
                              false);
            SDL_PumpEvents();
            SDL_Delay(120);
        }
    }
    if (!coreOk) {
        VulkanStatusWrite("Trial reprovado na criacao de instance/surface/device/swapchain "
                          "(detalhe no log do motor). OpenGL ES assumiu nesta abertura.",
                          false);
        SPDLOG_WARN("[Vulkan beta] Trial falhou; caindo para OpenGL ES nesta abertura.");
        SDL_DestroyWindow(window);
        mWindow = nullptr;
        return false;
    }
    VulkanStatusWrite("Trial: janela/surface/device/swapchain/recursos ok.", false);
    // O ImGui Vulkan so e iniciado de verdade dentro do Gui::Init, ja sem
    // caminho de fallback na mesma abertura (janela SDL Vulkan criada,
    // interpreter comprometido): se ele falhasse la, a sessao ficaria em
    // tela preta ate fechar e reabrir. Entao o trial valida tambem o
    // ImGui_ImplVulkan_Init + upload da fonte num contexto ImGui
    // descartavel (o contexto real ainda nao existe neste ponto; o
    // Gui::Init cria o dele depois e o VulkanInit repete o InitImGui).
    // Falha aqui = fallback OpenGL ES nesta abertura, como o resto.
    if (ImGui::GetCurrentContext() == nullptr) {
        ImGui::CreateContext();
        bool imguiOk = InitImGui();
        if (imguiOk) {
            ImGuiShutdown();
        }
        ImGui::DestroyContext();
        if (!imguiOk) {
            VulkanStatusWrite("Trial reprovado no ImGui Vulkan. OpenGL ES assumiu nesta abertura.", false);
            SPDLOG_WARN("[Vulkan beta] Trial do ImGui Vulkan falhou; caindo para OpenGL ES nesta abertura.");
            ShutdownVulkan();
            SDL_DestroyWindow(window);
            mWindow = nullptr;
            return false;
        }
    }
    if (mSwapchain == VK_NULL_HANDLE) {
        // Extent 0 adiado nao e trial aprovado: sem swapchain nao ha
        // primeiro frame; fallback nesta abertura em vez de tela preta.
        VulkanStatusWrite("Trial reprovado: swapchain nao criada (extent invalido). "
                          "OpenGL ES assumiu nesta abertura.",
                          false);
        ShutdownVulkan();
        SDL_DestroyWindow(window);
        mWindow = nullptr;
        return false;
    }
    // Primeiro frame de verdade ainda no trial: framebuffer interno com
    // MSAA no tamanho da janela + acquire/clear/present. Falha aqui ainda
    // tem fallback; depois do compromisso nao teria.
    Init();
    {
        int fb = CreateFramebuffer();
        uint32_t trialW = mSwapchainExtent.width > 0 ? mSwapchainExtent.width : width;
        uint32_t trialH = mSwapchainExtent.height > 0 ? mSwapchainExtent.height : height;
        UpdateFramebufferParameters(fb, trialW, trialH, 4, false, true, true, true);
        bool fbOk = EnsureFramebufferImages(fb);
        VulkanStatusWrite(fbOk ? "Trial: framebuffer interno MSAA ok."
                               : "Trial: framebuffer interno MSAA falhou (degrada no jogo).",
                          false);
    }
    {
        uint64_t serialBefore = mFrameSerial;
        StartFrame();
        if (mFrameActive) {
            FinishRender();
        }
        if (mFrameSerial == serialBefore) {
            VulkanStatusWrite("Trial reprovado: primeiro frame nao apresentou. "
                              "OpenGL ES assumiu nesta abertura.",
                              false);
            ShutdownVulkan();
            SDL_DestroyWindow(window);
            mWindow = nullptr;
            return false;
        }
        VulkanStatusWrite("Trial: primeiro frame apresentado.", false);
    }
    VulkanStatusWrite("Trial ok: janela, surface, device, swapchain e ImGui validados. Vulkan ativa.", false);
    return true;
}

bool GfxRenderingAPIVulkan::VulkanInit(SDL_Window* window) {
    // Fase 5: com o trial, o núcleo já existe e aqui só entra o ImGui.
    if (!IsInitialized() && !VulkanInitCore(window)) {
        return false;
    }
    if (!mImGuiInitialized && !InitImGui()) {
        ShutdownVulkan();
        return false;
    }
    if (!mEventWatchRegistered) {
        SDL_AddEventWatch(LifecycleEventWatch, &mLifecycleState);
        mEventWatchRegistered = true;
    }
    return true;
}

bool GfxRenderingAPIVulkan::VulkanInitCore(SDL_Window* window) {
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

    VulkanStatusWrite("Trial: instance criada.", false);
    if (!CreateSurface()) {
        VulkanStatusWrite("Trial: SDL_Vulkan_CreateSurface falhou: " + std::string(SDL_GetError()) + ".", false);
        ShutdownVulkan();
        return false;
    }
    VulkanStatusWrite("Trial: surface criada.", false);

    uint32_t deviceCount = 0;
    if (vkEnumeratePhysicalDevices(mInstance, &deviceCount, nullptr) != VK_SUCCESS || deviceCount == 0) {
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
    // MSAA efetivo (fase 4): maior sample count suportado para cor E depth
    // como framebuffer (o passe exige os dois iguais).
    {
        VkSampleCountFlags counts = mDeviceProps.limits.framebufferColorSampleCounts &
                                    mDeviceProps.limits.framebufferDepthSampleCounts;
        mMaxSamples = 1;
        for (uint32_t candidate : { 2u, 4u, 8u }) {
            if (counts & (VkSampleCountFlags)candidate) {
                mMaxSamples = candidate;
            }
        }
    }

    // Depth do render pass da swapchain (fase 3): D32 como o Metal, com
    // fallbacks. Stencil não é usado pelo jogo.
    for (VkFormat candidate : { VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D16_UNORM }) {
        VkFormatProperties props{};
        vkGetPhysicalDeviceFormatProperties(mPhysicalDevice, candidate, &props);
        if (props.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) {
            mDepthFormat = candidate;
            // TRANSFER_SRC (readback de depth) nao e garantido em todo
            // formato/driver: pedir sem suporte reprova vkCreateImage e,
            // com ele, o trial inteiro. So pedir se o formato anunciar.
            mDepthTransferSrc =
                (props.optimalTilingFeatures & VK_FORMAT_FEATURE_TRANSFER_SRC_BIT) != 0;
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
    if (mSwapchainFormat == VK_FORMAT_B8G8R8A8_SRGB || mSwapchainFormat == VK_FORMAT_R8G8B8A8_SRGB) {
        // sRGB (fase 4): o caminho OpenGL escreve sem conversao (FB RGB8 +
        // conversao no shader quando o modo sRGB esta ligado). Formato
        // *_SRGB na swapchain aplicaria linear->sRGB na escrita e lavaria a
        // imagem; so acontece se o aparelho nao oferecer UNORM.
        SPDLOG_WARN("[Vulkan beta] Swapchain em formato sRGB ({}); imagem pode ficar lavada. "
                    "OpenGL ES nao tem esse problema neste aparelho.",
                    (int)mSwapchainFormat);
    }

    if (!CreateRenderPass() || !CreateCommandPoolAndBuffers() || !CreateSyncObjects()) {
        ShutdownVulkan();
        return false;
    }

    mVsyncEnabled = QueryVsyncEnabled();
    mSwapchainDirty = true;
    if (!CreateSwapchain() && !mSwapchainExtentZero && !mSwapchainDegraded) {
        // Driver listou caps mas recusou a criacao (MAILBOX/usage/imagens):
        // segunda tentativa simples (FIFO, minimo de imagens, so
        // COLOR_ATTACHMENT) antes de desistir para OpenGL ES.
        VulkanStatusWrite("Swapchain recusada na forma completa; tentando forma simples "
                          "(FIFO, minimo de imagens, sem transfer).",
                          false);
        mSwapchainDegraded = true;
        DestroySwapchain();
    }
    if (mSwapchain == VK_NULL_HANDLE && !CreateSwapchain()) {
        if (!mSwapchainExtentZero) {
            // Fase 5: falha dura de swapchain no trial = fallback OpenGL ES,
            // nunca tela preta. Extent 0 transitório não é fatal: StartFrame
            // recria quando houver tamanho válido.
            SPDLOG_ERROR("[Vulkan beta] Swapchain falhou na inicializacao.");
            ShutdownVulkan();
            return false;
        }
        SPDLOG_WARN("[Vulkan beta] Swapchain adiada (sem tamanho valido ainda).");
    }

    // Recursos de desenho antes do ImGui: assim o pipeline cache ja existe
    // para o ImGui_ImplVulkan_Init reaproveitar. Fase 5: sem eles o jogo
    // não renderiza, então no trial isso é falha (fallback), não aviso.
    if (!EnsureDrawResources()) {
        SPDLOG_ERROR("[Vulkan beta] Recursos de desenho nao criados na inicializacao.");
        ShutdownVulkan();
        return false;
    }

    VulkanStatusWrite(std::string("Trial: device pronto: ") + mDeviceProps.deviceName + ", swapchain " +
                          std::to_string(mSwapchainExtent.width) + "x" +
                          std::to_string(mSwapchainExtent.height) + ", present " +
                          std::to_string((int)mPresentMode) + ".",
                      false);
    SPDLOG_INFO("[Vulkan beta] Device pronto: {} (Vulkan {}.{}.{}), swapchain {}x{}, {} imagens, "
                "present mode {}, refresh {} Hz, MSAA max {}x. Fases 4-5: framebuffer interno, "
                "probe/trial/fallback (beta, sem teste no aparelho).",
                mDeviceProps.deviceName, VK_VERSION_MAJOR(mDeviceProps.apiVersion),
                VK_VERSION_MINOR(mDeviceProps.apiVersion), VK_VERSION_PATCH(mDeviceProps.apiVersion),
                mSwapchainExtent.width, mSwapchainExtent.height, mSwapchainImages.size(), (int)mPresentMode,
                mRefreshRate, mMaxSamples);
    return true;
}

bool GfxRenderingAPIVulkan::QueryVsyncEnabled() const {
    auto context = Ship::Context::GetInstance();
    if (context == nullptr || context->GetConsoleVariables() == nullptr) {
        return true;
    }
    return context->GetConsoleVariables()->GetInteger(CVAR_VSYNC_ENABLED, 1) != 0;
}

int GfxRenderingAPIVulkan::QueryTargetFps() const {
    // FPS de interpolacao escolhido no launcher (20/30/60/90/120); o
    // limitador por software (SyncFramerateWithTime) ja paceia nesse alvo
    // antes do present, com ou sem vsync, igual ao caminho OpenGL.
    auto context = Ship::Context::GetInstance();
    if (context == nullptr || context->GetConsoleVariables() == nullptr) {
        return 60;
    }
    if (context->GetConsoleVariables()->GetInteger("gSettings.MatchRefreshRate", 0) != 0) {
        return (int)mRefreshRate;
    }
    int fps = context->GetConsoleVariables()->GetInteger("gSettings.InterpolationFPS", 20);
    return fps > 0 ? fps : 60;
}

uint32_t GfxRenderingAPIVulkan::QueryRefreshRate() const {
    if (mWindow == nullptr) {
        return 60;
    }
    int display = SDL_GetWindowDisplayIndex(mWindow);
    SDL_DisplayMode mode{};
    if (display >= 0 && SDL_GetCurrentDisplayMode(display, &mode) == 0 && mode.refresh_rate > 0) {
        return (uint32_t)mode.refresh_rate;
    }
    return 60;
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
    auto has = [&modes](VkPresentModeKHR wanted) {
        for (auto mode : modes) {
            if (mode == wanted) {
                return true;
            }
        }
        return false;
    };
    // Pacing (fase 4): o limitador por software ja segura o frame no FPS
    // alvo antes do present. Com vsync ligado e alvo ABAIXO do refresh
    // (ex.: 60 FPS numa tela de 90/120 Hz, ou 20/30 em qualquer tela),
    // FIFO somaria uma segunda espera alinhada ao vsync (pacing duplo:
    // jitter e latencia). MAILBOX nao rasga, nao bloqueia o present e a
    // tela mostra o frame mais recente no vsync: quem paceia e so o
    // limitador. Com alvo >= refresh (90/120 FPS em tela 90/120, ou
    // "acompanhar a tela"), FIFO e o vsync classico e evita renderizar
    // frames descartados (bateria/calor). Sem vsync: MAILBOX, senao
    // IMMEDIATE (rasga, mas e o pedido), senao FIFO.
    (void)QueryTargetFps();
    // VSync ligado = FIFO (recomendacao Samsung/Mali; MAILBOX descarta
    // frames e custa GPU/bateria). O limitador por software paceia o alvo.
    if (vsync) {
        return VK_PRESENT_MODE_FIFO_KHR;
    }
    if (has(VK_PRESENT_MODE_MAILBOX_KHR)) {
        return VK_PRESENT_MODE_MAILBOX_KHR;
    }
    if (!vsync && has(VK_PRESENT_MODE_IMMEDIATE_KHR)) {
        return VK_PRESENT_MODE_IMMEDIATE_KHR;
    }
    return VK_PRESENT_MODE_FIFO_KHR; // sempre disponível; é o vsync
}

namespace {

// Dependencias externas dos passes do jogo: o passe le/escreve cor (blend
// le o destino) e depth; antes dele pode ter havido amostragem (ImGui/
// SelectTextureFb), blit ou readback da mesma imagem, e depois idem.
// As barreiras explicitas de layout entre passes fazem a sincronizacao
// fina; estas dependencias cobrem o uso como attachment.
void FillGamePassDependencies(VkSubpassDependency dependencies[2]) {
    dependencies[0].srcSubpass = VK_SUBPASS_EXTERNAL;
    dependencies[0].dstSubpass = 0;
    dependencies[0].srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                                   VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
                                   VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT |
                                   VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
    dependencies[0].dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                                   VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
    dependencies[0].srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT |
                                    VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT;
    dependencies[0].dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
    dependencies[1].srcSubpass = 0;
    dependencies[1].dstSubpass = VK_SUBPASS_EXTERNAL;
    dependencies[1].srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                                   VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    dependencies[1].dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT |
                                   VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT |
                                   VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT;
    dependencies[1].srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    dependencies[1].dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT |
                                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_SHADER_READ_BIT |
                                    VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
}

VkAttachmentDescription ColorAttachment(VkFormat format, VkSampleCountFlagBits samples,
                                        VkAttachmentLoadOp loadOp, VkImageLayout initialLayout) {
    VkAttachmentDescription attachment{};
    attachment.format = format;
    attachment.samples = samples;
    attachment.loadOp = loadOp;
    attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachment.initialLayout = initialLayout;
    attachment.finalLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    return attachment;
}

VkAttachmentDescription DepthAttachment(VkFormat format, VkSampleCountFlagBits samples,
                                        VkAttachmentLoadOp loadOp) {
    VkAttachmentDescription attachment{};
    attachment.format = format;
    attachment.samples = samples;
    attachment.loadOp = loadOp;
    // STORE: depth precisa sobreviver a troca de alvo no meio do frame e
    // ao fim do frame (GetPixelDepth le o frame anterior).
    attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachment.initialLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    attachment.finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    return attachment;
}

} // namespace

bool GfxRenderingAPIVulkan::CreateRenderPass() {
    // Dois passes compativeis para a swapchain (mesmos attachments; so o
    // loadOp muda, e compatibilidade de pipeline ignora loadOp): CLEAR na
    // primeira abertura do frame, LOAD nas reentradas (depois de blit de
    // resolve/copy, ou ImGui por cima do jogo direto). O layout final nao
    // e PRESENT_SRC: a transicao para present e explicita no FinishRender,
    // para blit/readback poderem usar a imagem no meio do frame.
    for (int variant = 0; variant < 2; variant++) {
        bool clear = variant == 0;
        VkAttachmentDescription attachments[2]{};
        attachments[0] = ColorAttachment(mSwapchainFormat, VK_SAMPLE_COUNT_1_BIT,
                                         clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD,
                                         clear ? VK_IMAGE_LAYOUT_UNDEFINED
                                               : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        attachments[1] = DepthAttachment(mDepthFormat, VK_SAMPLE_COUNT_1_BIT,
                                         clear ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD);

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

        VkSubpassDependency dependencies[2]{};
        FillGamePassDependencies(dependencies);

        VkRenderPassCreateInfo info{};
        info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        info.attachmentCount = 2;
        info.pAttachments = attachments;
        info.subpassCount = 1;
        info.pSubpasses = &subpass;
        info.dependencyCount = 2;
        info.pDependencies = dependencies;

        VkRenderPass& target = clear ? mRenderPass : mRenderPassSwapchainLoad;
        if (vkCreateRenderPass(mDevice, &info, nullptr, &target) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateRenderPass(swapchain {}) falhou.", clear ? "clear" : "load");
            return false;
        }
    }
    return true;
}

VkRenderPass GfxRenderingAPIVulkan::GetOrCreateFbRenderPass(uint32_t samples) {
    auto it = mFbRenderPasses.find(samples);
    if (it != mFbRenderPasses.end()) {
        return it->second;
    }
    if (mDevice == VK_NULL_HANDLE) {
        return VK_NULL_HANDLE;
    }
    // Framebuffer interno: cor RGBA8 UNORM (paridade GL_RGB8/Metal
    // BGRA8Unorm; sem conversao sRGB na escrita), loadOp LOAD em cor e
    // depth (conteudo preservado como no GL; clear e explicito). Com
    // MSAA, cor+depth multisample e resolve para a imagem amostravel no
    // fim do passe (como o Metal; o ResolveMSAAColorBuffer vira blit).
    VkSampleCountFlagBits sampleBits = (VkSampleCountFlagBits)samples;
    VkAttachmentDescription attachments[3]{};
    attachments[0] = ColorAttachment(VK_FORMAT_R8G8B8A8_UNORM, sampleBits, VK_ATTACHMENT_LOAD_OP_LOAD,
                                     VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    attachments[1] = DepthAttachment(mDepthFormat, sampleBits, VK_ATTACHMENT_LOAD_OP_LOAD);
    uint32_t attachmentCount = 2;
    VkAttachmentReference resolveRef{};
    if (samples > 1) {
        attachments[2] = ColorAttachment(VK_FORMAT_R8G8B8A8_UNORM, VK_SAMPLE_COUNT_1_BIT,
                                         VK_ATTACHMENT_LOAD_OP_DONT_CARE,
                                         VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        attachmentCount = 3;
        resolveRef.attachment = 2;
        resolveRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    }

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
    subpass.pResolveAttachments = samples > 1 ? &resolveRef : nullptr;
    subpass.pDepthStencilAttachment = &depthRef;

    VkSubpassDependency dependencies[2]{};
    FillGamePassDependencies(dependencies);

    VkRenderPassCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
    info.attachmentCount = attachmentCount;
    info.pAttachments = attachments;
    info.subpassCount = 1;
    info.pSubpasses = &subpass;
    info.dependencyCount = 2;
    info.pDependencies = dependencies;

    VkRenderPass pass = VK_NULL_HANDLE;
    if (vkCreateRenderPass(mDevice, &info, nullptr, &pass) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateRenderPass(framebuffer {}x) falhou.", samples);
        return VK_NULL_HANDLE;
    }
    mFbRenderPasses[samples] = pass;
    return pass;
}

VkRenderPass GfxRenderingAPIVulkan::GetOrCreatePostRenderPass() {
    if (mRenderPassPost != VK_NULL_HANDLE || mDevice == VK_NULL_HANDLE) {
        return mRenderPassPost;
    }
    // Pos-filtro: so cor RGBA8, sem depth; o triangulo de tela cheia
    // escreve todos os pixels (loadOp DONT_CARE).
    VkAttachmentDescription attachment = ColorAttachment(
        VK_FORMAT_R8G8B8A8_UNORM, VK_SAMPLE_COUNT_1_BIT, VK_ATTACHMENT_LOAD_OP_DONT_CARE,
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
    VkAttachmentReference colorRef{};
    colorRef.attachment = 0;
    colorRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
    VkSubpassDescription subpass{};
    subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount = 1;
    subpass.pColorAttachments = &colorRef;
    VkSubpassDependency dependencies[2]{};
    FillGamePassDependencies(dependencies);
    VkRenderPassCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
    info.attachmentCount = 1;
    info.pAttachments = &attachment;
    info.subpassCount = 1;
    info.pSubpasses = &subpass;
    info.dependencyCount = 2;
    info.pDependencies = dependencies;
    if (vkCreateRenderPass(mDevice, &info, nullptr, &mRenderPassPost) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateRenderPass(pos-filtro) falhou.");
        mRenderPassPost = VK_NULL_HANDLE;
    }
    return mRenderPassPost;
}

bool GfxRenderingAPIVulkan::CreateSwapchain() {
    mSwapchainExtentZero = false; // fase 5: só o extent 0 abaixo é transitório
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
        mSwapchainExtentZero = true;
        return false; // transitório (resume/rotação): tentar no próximo frame
    }

    mMinImageCount = std::max(caps.minImageCount, 2u); // ImGui exige >= 2
    uint32_t imageCount = mSwapchainDegraded ? mMinImageCount : mMinImageCount + 1;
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
    if ((caps.supportedUsageFlags & VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) == 0) {
        SPDLOG_ERROR("[Vulkan beta] Surface nao suporta COLOR_ATTACHMENT na swapchain.");
        return false;
    }
    info.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    // Fase 4: blit de resolve/copy para a tela e readback da tela no meio
    // do frame precisam de transfer; pedir so se a surface suportar.
    if (!mSwapchainDegraded && (caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
        info.imageUsage |= VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    }
    if (!mSwapchainDegraded && (caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
        info.imageUsage |= VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    }
    info.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE; // fila gráfica = present
    // Sem pre-rotacao no render (viewport/ImGui em paisagem, como o GL):
    // IDENTITY deixa o compositor rotacionar. Declarar currentTransform
    // (ROTATE_90 num celular portrait em landscape) sem rotacionar a cena
    // entrega a imagem deitada. So usar currentTransform se IDENTITY nao
    // for suportado.
    info.preTransform = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
                            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
                            : caps.currentTransform;
    // compositeAlpha precisa ser um dos suportados (OPAQUE nem sempre esta).
    info.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    if ((caps.supportedCompositeAlpha & info.compositeAlpha) == 0) {
        for (VkCompositeAlphaFlagBitsKHR candidate :
             { VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR, VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
               VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR }) {
            if (caps.supportedCompositeAlpha & candidate) {
                info.compositeAlpha = candidate;
                break;
            }
        }
    }
    mRefreshRate = QueryRefreshRate(); // pode ter mudado (60 <-> 90/120 Hz)
    info.presentMode = mSwapchainDegraded ? VK_PRESENT_MODE_FIFO_KHR
                                          : ChoosePresentMode(modes, mVsyncEnabled);
    mPresentMode = info.presentMode;
    mSwapchainUsage = info.imageUsage;
    info.clipped = VK_TRUE;
    info.oldSwapchain = VK_NULL_HANDLE; // a antiga já foi destruída

    {
        int drawableW = 0, drawableH = 0;
        SDL_Vulkan_GetDrawableSize(mWindow, &drawableW, &drawableH);
        VulkanStatusWrite("Swapchain: extent " + std::to_string(extent.width) + "x" +
                              std::to_string(extent.height) + ", drawable " + std::to_string(drawableW) + "x" +
                              std::to_string(drawableH) + ", currentTransform " +
                              std::to_string((int)caps.currentTransform) + ", preTransform " +
                              std::to_string((int)info.preTransform) + ", usage " +
                              std::to_string((int)info.imageUsage) + "/" +
                              std::to_string((int)caps.supportedUsageFlags) + ", present " +
                              std::to_string((int)info.presentMode) + ", imagens " +
                              std::to_string(imageCount) + ".",
                          false);
    }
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
    mSwapchainLayouts.assign(actualCount, VK_IMAGE_LAYOUT_UNDEFINED);
    mDepthImages.assign(actualCount, VK_NULL_HANDLE);
    mDepthMemories.assign(actualCount, VK_NULL_HANDLE);
    mDepthViews.assign(actualCount, VK_NULL_HANDLE);
    mDepthLayouts.assign(actualCount, VK_IMAGE_LAYOUT_UNDEFINED);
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
        // TRANSFER_SRC: GetPixelDepth da tela (modo direto) le este depth.
        depthInfo.usage = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT |
                          (mDepthTransferSrc ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0);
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
        mSwapchainLayouts.clear();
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
    mDepthLayouts.clear();
    mSwapchainLayouts.clear();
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
    if (!mSurfaceValid && mSurface != VK_NULL_HANDLE) {
        // Surface morta (present/acquire): destruir antes de recriar, senao
        // CreateSurface devolve o handle velho e a swapchain nasce sobre
        // surface invalida para sempre.
        vkDeviceWaitIdle(mDevice);
        DestroySwapchain();
        vkDestroySurfaceKHR(mInstance, mSurface, nullptr);
        mSurface = VK_NULL_HANDLE;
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
    gImGuiVkFailed.store(false);
    ImGui_ImplVulkan_InitInfo info = {};
    info.ApiVersion = VK_API_VERSION_1_0;
    info.Instance = mInstance;
    info.PhysicalDevice = mPhysicalDevice;
    info.Device = mDevice;
    info.QueueFamily = mGraphicsQueueFamily;
    info.Queue = mGraphicsQueue;
    info.DescriptorPool = VK_NULL_HANDLE;
    info.DescriptorPoolSize = 1024; // pool interno do backend (fonte + AddTexture)
    info.RenderPass = mRenderPass;
    info.Subpass = 0;
    info.MinImageCount = mMinImageCount;
    info.ImageCount = std::max<uint32_t>((uint32_t)mSwapchainImages.size(), mMinImageCount);
    info.MSAASamples = VK_SAMPLE_COUNT_1_BIT;
    info.PipelineCache = mPipelineCache;
    info.CheckVkResultFn = CheckVkResult;
    if (!ImGui_ImplVulkan_Init(&info) || gImGuiVkFailed.load()) {
        SPDLOG_ERROR("[Vulkan beta] ImGui_ImplVulkan_Init falhou.");
        if (mImGuiInitialized) {
            ImGui_ImplVulkan_Shutdown();
            mImGuiInitialized = false;
        }
        return false;
    }
    mImGuiInitialized = true;
    if (gImGuiVkFailed.load()) {
        ImGui_ImplVulkan_Shutdown();
        mImGuiInitialized = false;
        return false;
    }
    // Upload síncrono da fonte agora (fora de frame), em vez de no primeiro
    // NewFrame; usa a queue e espera idle internamente.
    if (!ImGui_ImplVulkan_CreateFontsTexture() || gImGuiVkFailed.load()) {
        SPDLOG_ERROR("[Vulkan beta] CreateFontsTexture do ImGui falhou.");
        ImGui_ImplVulkan_Shutdown();
        mImGuiInitialized = false;
        return false;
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
        // Fase 4: o passe da tela abre sob demanda (o jogo pode ter
        // desenhado no framebuffer interno; a imagem dele entra aqui via
        // ImGui::Image, com menus/controles por cima).
        if (EnsurePassOpen(0)) {
            ImGui_ImplVulkan_RenderDrawData(drawData, mFrames[mCurrentFrame].commandBuffer);
            mPassJustCleared = false;
        }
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

void GfxRenderingAPIVulkan::AbortCurrentFrame(bool presentImage) {
    // Pre-condicao: imagem adquirida, fence do slot resetada, frame nao
    // submetido. Consome o semaforo de acquire (submit vazio esperando ele,
    // se um segmento de readback ja nao o consumiu) e sinaliza
    // renderFinished+fence; apresentar e opcional (surface morta nao
    // apresenta). Sem isto o semaforo de acquire fica sinalizado e o
    // proximo vkAcquireNextImageKHR com ele e uso invalido.
    if (presentImage && mSwapchain != VK_NULL_HANDLE && mCurrentImage < mSwapchainImages.size()) {
        // Present exige PRESENT_SRC_KHR; sem a transicao o abort viola a
        // spec e driver estrito pode perder o device.
        if (!mRecording) {
            VkCommandBufferBeginInfo beginInfo{};
            beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            if (vkBeginCommandBuffer(mFrames[mCurrentFrame].commandBuffer, &beginInfo) == VK_SUCCESS) {
                mRecording = true;
            }
        }
        if (mRecording) {
            EndOpenPass();
            TransitionImage(mFrames[mCurrentFrame].commandBuffer, mSwapchainImages[mCurrentImage],
                            mSwapchainLayouts[mCurrentImage], VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                            VK_IMAGE_ASPECT_COLOR_BIT);
        }
    }
    if (mRecording) {
        EndOpenPass();
        vkEndCommandBuffer(mFrames[mCurrentFrame].commandBuffer);
        mRecording = false;
    }
    mFrameActive = false;
    mOpenPassFb = -1;
    // O command buffer gravado nao sera submetido: barreiras/desenhos dele
    // nao aconteceram, entao os layouts rastreados nao valem mais. Marcar
    // UNDEFINED forca transicao descartando conteudo no proximo uso
    // (correto, no maximo um frame de framebuffer perdido num erro raro).
    for (auto& layout : mSwapchainLayouts) {
        layout = VK_IMAGE_LAYOUT_UNDEFINED;
    }
    for (auto& layout : mDepthLayouts) {
        layout = VK_IMAGE_LAYOUT_UNDEFINED;
    }
    for (auto& fb : mFrameBuffers) {
        fb.colorLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        fb.msaaLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        fb.depthLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    }
    FrameSync& frame = mFrames[mCurrentFrame];
    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    if (!mAcquireConsumed) {
        submit.waitSemaphoreCount = 1;
        submit.pWaitSemaphores = &frame.imageAvailable;
        submit.pWaitDstStageMask = &waitStage;
    }
    submit.signalSemaphoreCount = 1;
    submit.pSignalSemaphores = &mRenderFinished[mCurrentImage];
    if (presentImage) {
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &frame.commandBuffer;
    }
    if (vkQueueSubmit(mGraphicsQueue, 1, &submit, frame.inFlight) != VK_SUCCESS) {
        // Device provavelmente perdido: nao apresentar esperando semaforo
        // que nunca sinaliza.
        mSwapchainDirty = true;
        mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
        return;
    }
    if (presentImage) {
        VkPresentInfoKHR present{};
        present.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
        present.waitSemaphoreCount = 1;
        present.pWaitSemaphores = &mRenderFinished[mCurrentImage];
        present.swapchainCount = 1;
        present.pSwapchains = &mSwapchain;
        present.pImageIndices = &mCurrentImage;
        VkResult result = vkQueuePresentKHR(mGraphicsQueue, &present);
        if (result != VK_SUCCESS && result != VK_SUBOPTIMAL_KHR) {
            mSwapchainDirty = true;
            if (result == VK_ERROR_SURFACE_LOST_KHR) {
                mSurfaceValid = false;
            }
        } else {
            mLastPresentedImage = mCurrentImage;
        }
    }
    mFrameSerial++;
    mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
}

void GfxRenderingAPIVulkan::OnSurfaceLost() {
    // Thread de render (HandleEvents ou StartFrame via flag do watch).
    mInBackground = true;
    if (mFrameActive) {
        // Normalmente eventos sao processados entre frames; se a surface
        // morrer no meio de um frame gravando, abortar sem apresentar
        // (nunca abandonar fence resetada/semaforo de acquire sinalizado).
        // Framebuffers internos sobrevivem (device continua vivo).
        AbortCurrentFrame(false);
    }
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
        if (memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, memory, nullptr);
            memory = VK_NULL_HANDLE;
        }
        return false;
    }
    if (mapped != nullptr) {
        if (vkMapMemory(mDevice, memory, 0, size, 0, mapped) != VK_SUCCESS) {
            vkDestroyBuffer(mDevice, buffer, nullptr);
            buffer = VK_NULL_HANDLE;
            vkFreeMemory(mDevice, memory, nullptr);
            memory = VK_NULL_HANDLE;
            *mapped = nullptr;
            return false;
        }
    }
    return true;
}

bool GfxRenderingAPIVulkan::CreateImage2D(uint32_t width, uint32_t height, VkFormat format, uint32_t samples,
                                          VkImageUsageFlags usage, VkImage& image, VkDeviceMemory& memory,
                                          VkImageView& view) {
    image = VK_NULL_HANDLE;
    memory = VK_NULL_HANDLE;
    view = VK_NULL_HANDLE;
    VkImageCreateInfo imageInfo{};
    imageInfo.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    imageInfo.imageType = VK_IMAGE_TYPE_2D;
    imageInfo.format = format;
    imageInfo.extent = { width, height, 1 };
    imageInfo.mipLevels = 1;
    imageInfo.arrayLayers = 1;
    imageInfo.samples = (VkSampleCountFlagBits)samples;
    imageInfo.tiling = VK_IMAGE_TILING_OPTIMAL;
    imageInfo.usage = usage;
    imageInfo.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    imageInfo.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vkCreateImage(mDevice, &imageInfo, nullptr, &image) != VK_SUCCESS) {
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
        vkDestroyImage(mDevice, image, nullptr);
        image = VK_NULL_HANDLE;
        if (memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, memory, nullptr);
            memory = VK_NULL_HANDLE;
        }
        return false;
    }
    VkImageViewCreateInfo viewInfo{};
    viewInfo.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
    viewInfo.image = image;
    viewInfo.viewType = VK_IMAGE_VIEW_TYPE_2D;
    viewInfo.format = format;
    bool isDepth = format == mDepthFormat;
    viewInfo.subresourceRange.aspectMask = isDepth ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_COLOR_BIT;
    if (isDepth && mDepthFormat == VK_FORMAT_D24_UNORM_S8_UINT) {
        viewInfo.subresourceRange.aspectMask |= VK_IMAGE_ASPECT_STENCIL_BIT;
    }
    viewInfo.subresourceRange.levelCount = 1;
    viewInfo.subresourceRange.layerCount = 1;
    if (vkCreateImageView(mDevice, &viewInfo, nullptr, &view) != VK_SUCCESS) {
        vkDestroyImage(mDevice, image, nullptr);
        vkFreeMemory(mDevice, memory, nullptr);
        image = VK_NULL_HANDLE;
        memory = VK_NULL_HANDLE;
        return false;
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
    // Escrita atomica: .tmp + rename (crash no meio nao deixa cache truncado
    // que pareca valido).
    std::string path = dir + "/" + ShaderCacheName(id0, id1, (int)mCurrentFilterMode, mSrgbMode);
    std::ofstream out(path + ".tmp", std::ios::binary | std::ios::trunc);
    if (!out) {
        return;
    }
    uint32_t vsWords = (uint32_t)vs.size(), fsWords = (uint32_t)fs.size();
    out.write(reinterpret_cast<const char*>(&kShaderCacheMagic), 4);
    out.write(reinterpret_cast<const char*>(&vsWords), 4);
    out.write(reinterpret_cast<const char*>(&fsWords), 4);
    out.write(reinterpret_cast<const char*>(vs.data()), vsWords * 4);
    out.write(reinterpret_cast<const char*>(fs.data()), fsWords * 4);
    out.close();
    if (out) {
        std::error_code ec;
        std::filesystem::rename(path + ".tmp", path, ec);
    }
}

void GfxRenderingAPIVulkan::RemoveShaderCache(uint64_t id0, uint32_t id1) {
    std::string dir = CacheDirectory();
    if (dir.empty()) {
        return;
    }
    std::error_code ec;
    std::filesystem::remove(dir + "/" + ShaderCacheName(id0, id1, (int)mCurrentFilterMode, mSrgbMode), ec);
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
    // Validar o header do cache (spec: dados de outro device/driver/UUID nao
    // devem ser entregues ao driver; arquivo truncado/corrompido tambem nao).
    if (data.size() >= 32) {
        uint32_t headerSize = 0, headerVersion = 0, vendorId = 0, deviceId = 0;
        std::memcpy(&headerSize, data.data(), 4);
        std::memcpy(&headerVersion, data.data() + 4, 4);
        std::memcpy(&vendorId, data.data() + 8, 4);
        std::memcpy(&deviceId, data.data() + 12, 4);
        bool uuidMatches = std::memcmp(data.data() + 16, mDeviceProps.pipelineCacheUUID, VK_UUID_SIZE) == 0;
        if (headerSize < 32 || headerVersion != VK_PIPELINE_CACHE_HEADER_VERSION_ONE ||
            vendorId != mDeviceProps.vendorID || deviceId != mDeviceProps.deviceID || !uuidMatches) {
            SPDLOG_WARN("[Vulkan beta] Pipeline cache incompativel com o device; ignorando.");
            data.clear();
        }
    } else {
        data.clear();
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
    std::ofstream out(dir + "/pipeline_cache.bin.tmp", std::ios::binary | std::ios::trunc);
    if (out) {
        out.write(reinterpret_cast<const char*>(data.data()), size);
        out.close();
        if (out) {
            std::error_code ec;
            std::filesystem::rename(dir + "/pipeline_cache.bin.tmp", dir + "/pipeline_cache.bin", ec);
            if (!ec) {
                mPipelineCacheDirty = false;
            }
        }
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
    if (mDescriptorLayout == VK_NULL_HANDLE &&
        vkCreateDescriptorSetLayout(mDevice, &layoutInfo, nullptr, &mDescriptorLayout) != VK_SUCCESS) {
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
    if (mPipelineLayout == VK_NULL_HANDLE &&
        vkCreatePipelineLayout(mDevice, &pipelineLayoutInfo, nullptr, &mPipelineLayout) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreatePipelineLayout falhou.");
        return false;
    }

    if (mPipelineCache == VK_NULL_HANDLE) {
        LoadPipelineCache();
    }

    for (auto& frame : mFrames) {
        // Pool por slot, resetado no StartFrame após a fence: um descriptor
        // set por draw, sem cache de sets.
        // Pool por slot resetado a cada frame: 2048 draws/frame sobra para
        // o Fast3D; pool gigante (8192 sets) pode ser recusado por driver
        // movel e reprovaria o trial inteiro. Retry menor antes de falhar.
        for (uint32_t maxSets : { 2048u, 512u }) {
            if (frame.descriptorPool != VK_NULL_HANDLE) {
                break;
            }
            VkDescriptorPoolSize poolSize{};
            poolSize.type = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            poolSize.descriptorCount = maxSets * 6;
            VkDescriptorPoolCreateInfo poolInfo{};
            poolInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
            poolInfo.maxSets = maxSets;
            poolInfo.poolSizeCount = 1;
            poolInfo.pPoolSizes = &poolSize;
            VkResult poolResult = vkCreateDescriptorPool(mDevice, &poolInfo, nullptr, &frame.descriptorPool);
            if (poolResult != VK_SUCCESS) {
                frame.descriptorPool = VK_NULL_HANDLE;
                SPDLOG_WARN("[Vulkan beta] vkCreateDescriptorPool({} sets) falhou (VkResult {}).", maxSets,
                            (int)poolResult);
            }
        }
        if (frame.descriptorPool == VK_NULL_HANDLE) {
            SPDLOG_ERROR("[Vulkan beta] vkCreateDescriptorPool falhou.");
            return false;
        }
        if (frame.vertexBuffer == VK_NULL_HANDLE &&
            !CreateBuffer(kVertexRingSize, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                          VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                          frame.vertexBuffer, frame.vertexMemory, &frame.vertexMapped)) {
            SPDLOG_ERROR("[Vulkan beta] Falha ao criar ring buffer de vertices.");
            return false;
        }
    }

    // Textura dummy 1x1 branca para slots não usados.
    const uint8_t white[4] = { 255, 255, 255, 255 };
    if (mDummyTexture.view == VK_NULL_HANDLE && !UploadTextureImage(mDummyTexture, white, 1, 1)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar textura dummy.");
        return false;
    }
    if (mDummyTexture.sampler == VK_NULL_HANDLE) {
        mDummyTexture.sampler = GetOrCreateSampler(false, 2, 2); // nearest + clamp
    }
    if (mDummyTexture.sampler == VK_NULL_HANDLE) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar sampler dummy.");
        return false;
    }
    // Sampler de apresentacao (framebuffer via ImGui, pos-filtro): sempre
    // linear+clamp, como o GL_LINEAR do clrbuf no OpenGL, independente do
    // modo de filtro de textura do jogo.
    if (mLinearClampSampler == VK_NULL_HANDLE) {
        VkSamplerCreateInfo samplerInfo{};
        samplerInfo.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO;
        samplerInfo.magFilter = VK_FILTER_LINEAR;
        samplerInfo.minFilter = VK_FILTER_LINEAR;
        samplerInfo.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
        samplerInfo.addressModeU = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        samplerInfo.addressModeV = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        samplerInfo.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        samplerInfo.maxLod = 0.0f;
        if (vkCreateSampler(mDevice, &samplerInfo, nullptr, &mLinearClampSampler) != VK_SUCCESS) {
            SPDLOG_ERROR("[Vulkan beta] Falha ao criar sampler linear de apresentacao.");
            return false;
        }
    }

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
    // Draws ja gravados (este frame e frames em voo) podem referenciar a
    // imagem/descriptor antigos: destruir so depois que terminarem.
    Retired retired;
    retired.serial = mFrameSerial;
    if (texture.image != VK_NULL_HANDLE) {
        retired.images.push_back({ texture.image, texture.memory });
    }
    if (texture.view != VK_NULL_HANDLE) {
        retired.views.push_back(texture.view);
    }
    retired.imguiDescriptor = texture.imguiDescriptor;
    mRetired.push_back(std::move(retired));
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
            keep.push_back(std::move(retired));
            continue;
        }
        if (retired.imguiDescriptor != VK_NULL_HANDLE && mImGuiInitialized) {
            ImGui_ImplVulkan_RemoveTexture(retired.imguiDescriptor);
        }
        for (auto framebuffer : retired.framebuffers) {
            vkDestroyFramebuffer(mDevice, framebuffer, nullptr);
        }
        for (auto view : retired.views) {
            vkDestroyImageView(mDevice, view, nullptr);
        }
        for (auto& [image, memory] : retired.images) {
            vkDestroyImage(mDevice, image, nullptr);
            if (memory != VK_NULL_HANDLE) {
                vkFreeMemory(mDevice, memory, nullptr);
            }
        }
    }
    mRetired = std::move(keep);
}

bool GfxRenderingAPIVulkan::UploadTextureImage(TextureVulkan& texture, const uint8_t* rgba, uint32_t width,
                                               uint32_t height) {
    if (!IsInitialized() || rgba == nullptr || width == 0 || height == 0) {
        return false;
    }
    const uint32_t srcWidth = width;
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
    // Cópia síncrona: o ponteiro do chamador morre no retorno. Com clamp de
    // largura, copiar linha a linha respeitando o stride da origem.
    if (srcWidth == width) {
        std::memcpy(mapped, rgba, (size_t)stagingSize);
    } else {
        for (uint32_t row = 0; row < height; row++) {
            std::memcpy(static_cast<uint8_t*>(mapped) + (size_t)row * width * 4,
                        rgba + (size_t)row * srcWidth * 4, (size_t)width * 4);
        }
    }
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
    if (res == nullptr || res->GetRawPointer() == nullptr) {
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
            // SPIR-V pode ter vindo de cache corrompido: apagar para a
            // proxima abertura regenerar em vez de falhar para sempre.
            RemoveShaderCache(shader->shaderId0, shader->shaderId1);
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
    // MSAA real (fase 4): samples do alvo; sem sample shading nem
    // alpha-to-coverage, como o GL (resolve e media simples das amostras).
    multisample.rasterizationSamples = (VkSampleCountFlagBits)key.samples;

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
    // Passe compativel com o alvo: tela (formato da swapchain, 1 sample)
    // ou framebuffer interno (RGBA8, samples do MSAA). Se os formatos
    // coincidirem, os passes sao compativeis entre si de qualquer forma.
    info.renderPass = (key.samples == 1 && key.colorFormat == mSwapchainFormat)
                          ? mRenderPass
                          : GetOrCreateFbRenderPass(key.samples);
    if (info.renderPass == VK_NULL_HANDLE) {
        return VK_NULL_HANDLE;
    }
    info.subpass = 0;

    VkPipeline pipeline = VK_NULL_HANDLE;
    VkResult pipelineResult = vkCreateGraphicsPipelines(mDevice, mPipelineCache, 1, &info, nullptr, &pipeline);
    if (pipelineResult != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateGraphicsPipelines falhou (VkResult {}).", (int)pipelineResult);
        shader->failed = true; // sem repetir/logar a cada draw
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
    if (tile == 0) {
        mFbTextureId = -1; // textura normal substitui o framebuffer do slot 0
    }
}

void GfxRenderingAPIVulkan::UploadTexture(const uint8_t* rgba32Buf, uint32_t width, uint32_t height) {
    if (mCurrentTile == 0 && mFbTextureId >= 0) {
        return; // slot 0 e o framebuffer amostrado, nao uma textura de upload
    }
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
    if (sampler == 0 && mFbTextureId >= 0) {
        if (IsInitialized() && mDrawResourcesReady) {
            mFbTextureSampler = GetOrCreateSampler(linear_filter, cms, cmt);
        }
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

void GfxRenderingAPIVulkan::TargetExtent(int fbId, uint32_t& width, uint32_t& height) const {
    if (fbId > 0 && fbId < (int)mFrameBuffers.size()) {
        const FramebufferVulkan& fb = mFrameBuffers[fbId];
        width = fb.imagesValid && fb.allocWidth > 0 ? fb.allocWidth : fb.width;
        height = fb.imagesValid && fb.allocHeight > 0 ? fb.allocHeight : fb.height;
    } else {
        width = mSwapchainExtent.width;
        height = mSwapchainExtent.height;
    }
}

void GfxRenderingAPIVulkan::TransformRect(int x, int y, int width, int height, float& outX, float& outY,
                                          float& outW, float& outH) const {
    // Coordenadas do interpreter: origem inferior (estilo GL/Metal). Alvo
    // Vulkan: origem superior. Framebuffer interno (fase 4): o interpreter
    // ja escalou viewport/scissor para o tamanho do framebuffer (resolucao
    // interna real), entao e 1:1 com inversao de Y, como o Metal
    // (originY = altura - y - height). Letterbox/esticar acontece depois,
    // na Gui, ao apresentar a imagem. Tela (fb 0, modo direto a 100%): as
    // coordenadas ja incluem o offset da janela do jogo; so escala das
    // dimensoes da janela para a swapchain (rotacao transitoria).
    float srcW = (float)mSwapchainExtent.width;
    float srcH = (float)mSwapchainExtent.height;
    float scaleX = 1.0f, scaleY = 1.0f;
    if (mCurrentFrameBuffer > 0 && mCurrentFrameBuffer < (int)mFrameBuffers.size()) {
        uint32_t targetW = 0, targetH = 0;
        TargetExtent(mCurrentFrameBuffer, targetW, targetH);
        srcW = (float)targetW;
        srcH = (float)targetH;
    } else if (!mFrameBuffers.empty() && mFrameBuffers[0].width > 0 && mFrameBuffers[0].height > 0) {
        srcW = (float)mFrameBuffers[0].width;
        srcH = (float)mFrameBuffers[0].height;
        if (mSwapchainExtent.width > 0 && mSwapchainExtent.height > 0) {
            scaleX = (float)mSwapchainExtent.width / srcW;
            scaleY = (float)mSwapchainExtent.height / srcH;
        }
    }
    float topY = srcH - (float)y - (float)height;
    outX = (float)x * scaleX;
    outY = topY * scaleY;
    outW = (float)width * scaleX;
    outH = (float)height * scaleY;
}

void GfxRenderingAPIVulkan::DrawTriangles(float buf_vbo[], size_t buf_vbo_len, size_t buf_vbo_num_tris) {
    if (!mFrameActive || !IsInitialized() || mCurrentShader == nullptr || buf_vbo_num_tris == 0 ||
        buf_vbo == nullptr || buf_vbo_len == 0) {
        return;
    }
    if (!EnsureDrawResources()) {
        return;
    }
    if (mDummyTexture.view == VK_NULL_HANDLE || mDummyTexture.sampler == VK_NULL_HANDLE ||
        mFrames[mCurrentFrame].descriptorPool == VK_NULL_HANDLE ||
        mFrames[mCurrentFrame].vertexBuffer == VK_NULL_HANDLE ||
        mFrames[mCurrentFrame].vertexMapped == nullptr) {
        return;
    }
    // SelectTextureFb (fase 4): framebuffer amostrado no slot 0 precisa
    // estar em SHADER_READ_ONLY antes do passe abrir (barreira fora de
    // render pass). Amostrar o proprio alvo e feedback (indefinido no GL
    // tambem); so avisa.
    if (mFbTextureId > 0 && mFbTextureId < (int)mFrameBuffers.size() &&
        EnsureFramebufferImages(mFbTextureId)) {
        FramebufferVulkan& fbTex = mFrameBuffers[mFbTextureId];
        if (fbTex.colorLayout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            EndOpenPass();
            TransitionImage(mFrames[mCurrentFrame].commandBuffer, fbTex.colorImage, fbTex.colorLayout,
                            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_ASPECT_COLOR_BIT);
        }
        if (mFbTextureId == mCurrentFrameBuffer) {
            LogStubOnce("SelectTextureFb do proprio alvo (feedback, resultado indefinido)");
        }
    }
    if (!EnsurePassOpen(mCurrentFrameBuffer)) {
        return;
    }
    uint32_t targetSamples = 1;
    VkFormat targetFormat = mSwapchainFormat;
    if (mCurrentFrameBuffer > 0 && mCurrentFrameBuffer < (int)mFrameBuffers.size()) {
        targetSamples = mFrameBuffers[mCurrentFrameBuffer].samples;
        targetFormat = VK_FORMAT_R8G8B8A8_UNORM;
    }
    PipelineKey key{ mCurrentShader, mCurrentDepthTest != 0, mCurrentDepthMask != 0, mCurrentZmodeDecal != 0,
                     mUseAlpha, targetSamples, targetFormat };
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
        if (i == 0 && mFbTextureId > 0 && mFbTextureId < (int)mFrameBuffers.size() &&
            mFrameBuffers[mFbTextureId].colorView != VK_NULL_HANDLE) {
            imageInfos[i].sampler =
                mFbTextureSampler != VK_NULL_HANDLE ? mFbTextureSampler : mLinearClampSampler;
            imageInfos[i].imageView = mFrameBuffers[mFbTextureId].colorView;
            imageInfos[i].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        } else {
            const TextureVulkan* texture = &mDummyTexture;
            auto it = mTextures.find(mCurrentTextureIds[i]);
            if (it != mTextures.end() && it->second.view != VK_NULL_HANDLE) {
                texture = &it->second;
            }
            imageInfos[i].sampler = texture->sampler != VK_NULL_HANDLE ? texture->sampler : mDummyTexture.sampler;
            imageInfos[i].imageView = texture->view;
            imageInfos[i].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        }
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
    if (vw <= 0.0f || vh <= 0.0f) {
        return; // viewport degenerado: Vulkan exige width/height > 0
    }
    VkViewport viewport{};
    viewport.x = vx;
    viewport.y = vy;
    viewport.width = vw;
    viewport.height = vh;
    viewport.minDepth = 0.0f;
    viewport.maxDepth = 1.0f;
    vkCmdSetViewport(cmd, 0, 1, &viewport);

    float sx, sy, sw, sh;
    TransformRect(mScissor[0], mScissor[1], mScissor[2], mScissor[3], sx, sy, sw, sh);
    // Scissor do Vulkan não aceita offset negativo nem extrapolar o alvo.
    uint32_t targetW = 0, targetH = 0;
    TargetExtent(mCurrentFrameBuffer, targetW, targetH);
    int32_t scissorX = std::clamp((int32_t)std::floor(sx), 0, (int32_t)targetW);
    int32_t scissorY = std::clamp((int32_t)std::floor(sy), 0, (int32_t)targetH);
    int32_t scissorX1 = std::clamp((int32_t)std::ceil(sx + sw), 0, (int32_t)targetW);
    int32_t scissorY1 = std::clamp((int32_t)std::ceil(sy + sh), 0, (int32_t)targetH);
    int32_t scissorW = scissorX1 - scissorX;
    int32_t scissorH = scissorY1 - scissorY;
    if (scissorW <= 0 || scissorH <= 0) {
        return; // scissor vazio/fora da tela: nada a desenhar
    }
    VkRect2D scissor{};
    scissor.offset = { scissorX, scissorY };
    scissor.extent = { (uint32_t)scissorW, (uint32_t)scissorH };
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
        float targetHeight = (float)targetH;
        if (mode == 1) {
            ssdb = -targetHeight / 120.0f;
        } else if (mode == 2) {
            ssdb = -targetHeight / 100.0f;
        }
        vkCmdSetDepthBias(cmd, -2.0f, 0.0f, ssdb); // glPolygonOffset(SSDB, -2)
    } else {
        vkCmdSetDepthBias(cmd, 0.0f, 0.0f, 0.0f); // dynamic state sempre setado
    }

    Fast3DPushConstants push{};
    push.frameCount = (int32_t)mFrameCount;
    push.noiseScale = mCurrentNoiseScale;
    for (int i = 0; i < 2; i++) {
        if (i == 0 && mFbTextureId > 0 && mFbTextureId < (int)mFrameBuffers.size()) {
            uint32_t fbTexW = 0, fbTexH = 0;
            TargetExtent(mFbTextureId, fbTexW, fbTexH);
            push.textureWidth[i] = (int32_t)fbTexW;
            push.textureHeight[i] = (int32_t)fbTexH;
            push.textureFiltering[i] = FILTER_THREE_POINT; // sampler linear (nome invertido, como no GL)
            continue;
        }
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
    mPassJustCleared = false;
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
    mRecording = false;
    mOpenPassFb = -1;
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
    // Refresh pode mudar com o modo de tela (60 <-> 90/120 Hz) e o alvo de
    // FPS com as configuracoes: se o present mode ideal mudou, recriar.
    // A consulta de refresh (JNI no Android) e espaçada; a de FPS e barata.
    if (mFrameCount % 120 == 0) {
        uint32_t refresh = QueryRefreshRate();
        if (refresh != mRefreshRate) {
            mRefreshRate = refresh;
            mSwapchainDirty = true;
        }
    }
    int targetFps = QueryTargetFps();
    if (targetFps != mLastTargetFps) {
        mLastTargetFps = targetFps;
        if (!mSwapchainDirty && mSwapchain != VK_NULL_HANDLE && mSurface != VK_NULL_HANDLE) {
            uint32_t modeCount = 0;
            vkGetPhysicalDeviceSurfacePresentModesKHR(mPhysicalDevice, mSurface, &modeCount, nullptr);
            std::vector<VkPresentModeKHR> modes(modeCount);
            vkGetPhysicalDeviceSurfacePresentModesKHR(mPhysicalDevice, mSurface, &modeCount, modes.data());
            if (!modes.empty() && ChoosePresentMode(modes, mVsyncEnabled) != mPresentMode) {
                mSwapchainDirty = true;
            }
        }
    }
    if (mSwapchainDirty || mSwapchain == VK_NULL_HANDLE) {
        if (mFrameCount < mNextSwapchainRetryFrame) {
            return; // fase 5: backoff após falha dura (sem log/retentativa todo frame)
        }
        if (!RecreateSwapchain()) {
            if (mSurfaceValid && !mSwapchainExtentZero) {
                mNextSwapchainRetryFrame = mFrameCount + 30;
            }
            return; // sem tamanho/surface ainda: pula o frame, tenta de novo
        }
        mNextSwapchainRetryFrame = 0;
    }

    FrameSync& frame = mFrames[mCurrentFrame];
    if (vkWaitForFences(mDevice, 1, &frame.inFlight, VK_TRUE, UINT64_MAX) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkWaitForFences falhou (device perdido?); frame pulado.");
        return;
    }
    // Slot livre: descriptor sets e ring buffer do uso anterior já podem
    // ser reciclados; objetos aposentados antigos também.
    if (frame.descriptorPool != VK_NULL_HANDLE) {
        vkResetDescriptorPool(mDevice, frame.descriptorPool, 0);
    }
    frame.vertexOffset = 0;
    ProcessRetired(false);

    VkResult result = vkAcquireNextImageKHR(mDevice, mSwapchain, 1000000000ull, frame.imageAvailable,
                                            VK_NULL_HANDLE, &mCurrentImage);
    if (result == VK_TIMEOUT || result == VK_NOT_READY) {
        return; // compositor nao devolveu imagem; tenta no proximo frame
    }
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
        result = vkAcquireNextImageKHR(mDevice, mSwapchain, 1000000000ull, frame.imageAvailable,
                                       VK_NULL_HANDLE, &mCurrentImage);
        if (result == VK_TIMEOUT || result == VK_NOT_READY) {
            return;
        }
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
    if (mImagesInFlight[mCurrentImage] != VK_NULL_HANDLE &&
        vkWaitForFences(mDevice, 1, &mImagesInFlight[mCurrentImage], VK_TRUE, UINT64_MAX) != VK_SUCCESS) {
        // Imagem ja adquirida (semaforo vai sinalizar): abortar consumindo o
        // semaforo, senao ele fica sinalizado para o proximo acquire.
        SPDLOG_ERROR("[Vulkan beta] vkWaitForFences(imagem) falhou; frame pulado.");
        mSwapchainDirty = true;
        vkResetFences(mDevice, 1, &frame.inFlight);
        mFrameActive = true;
        mAcquireConsumed = false;
        AbortCurrentFrame(true);
        return;
    }
    mImagesInFlight[mCurrentImage] = frame.inFlight;

    vkResetFences(mDevice, 1, &frame.inFlight);
    vkResetCommandBuffer(frame.commandBuffer, 0);

    VkCommandBufferBeginInfo beginInfo{};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    if (vkBeginCommandBuffer(frame.commandBuffer, &beginInfo) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkBeginCommandBuffer falhou.");
        mSwapchainDirty = true;
        mFrameActive = true;
        mAcquireConsumed = false;
        AbortCurrentFrame(true);
        return;
    }

    // Fase 4: nenhum passe abre aqui. O jogo desenha no framebuffer
    // interno (ou direto na tela a 100% sem MSAA/pos-filtro, como no GL);
    // EnsurePassOpen abre o passe do alvo na primeira escrita, e o ImGui
    // apresenta o framebuffer + menus por cima na swapchain.
    mFrameActive = true;
    mRecording = true;
    mOpenPassFb = -1;
    mPassJustCleared = false;
    mSwapchainTouched = false;
    mSwapchainContentValid = false;
    mAcquireConsumed = false;
}

void GfxRenderingAPIVulkan::EndFrame() {
    // Present é no FinishRender (depois do pacing do SwapBuffersBegin).
}

void GfxRenderingAPIVulkan::FinishRender() {
    if (!mFrameActive || !IsInitialized()) {
        return;
    }
    FrameSync& frame = mFrames[mCurrentFrame];

    if (!mSwapchainTouched) {
        // Nada escreveu na tela neste frame (ex.: so framebuffer interno
        // sem apresentacao): abrir o passe da tela com clear para nao
        // apresentar conteudo indefinido.
        EnsurePassOpen(0);
    }
    EndOpenPass();
    // Transicao explicita para present (o passe termina em
    // COLOR_ATTACHMENT_OPTIMAL para permitir blit/readback no meio).
    if (mRecording && mCurrentImage < mSwapchainLayouts.size()) {
        TransitionImage(frame.commandBuffer, mSwapchainImages[mCurrentImage],
                        mSwapchainLayouts[mCurrentImage], VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                        VK_IMAGE_ASPECT_COLOR_BIT);
    }
    if (!mRecording || vkEndCommandBuffer(frame.commandBuffer) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkEndCommandBuffer falhou.");
        mSwapchainDirty = true;
        AbortCurrentFrame(true);
        return;
    }
    mRecording = false;
    mFrameActive = false;

    VkSemaphore waitSemaphores[] = { frame.imageAvailable };
    VkPipelineStageFlags waitStages[] = { VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT };
    VkSemaphore signalSemaphores[] = { mRenderFinished[mCurrentImage] };
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    if (!mAcquireConsumed) {
        submit.waitSemaphoreCount = 1;
        submit.pWaitSemaphores = waitSemaphores;
        submit.pWaitDstStageMask = waitStages;
    }
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &frame.commandBuffer;
    submit.signalSemaphoreCount = 1;
    submit.pSignalSemaphores = signalSemaphores;
    VkResult result = vkQueueSubmit(mGraphicsQueue, 1, &submit, frame.inFlight);
    if (result != VK_SUCCESS) {
        // Submit que falhou nao consumiu o semaforo de acquire nem sinalizou
        // renderFinished/fence: abortar consumindo/apresentando a imagem.
        SPDLOG_ERROR("[Vulkan beta] vkQueueSubmit falhou (VkResult {}).", (int)result);
        mSwapchainDirty = true;
        mFrameActive = true; // AbortCurrentFrame fecha o estado do frame
        AbortCurrentFrame(true);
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
    } else {
        mLastPresentedImage = mCurrentImage;
    }

    mFrameSerial++;
    if (mPipelineCacheDirty && mFrameSerial % 600 == 0) {
        SavePipelineCache();
    }
    mCurrentFrame = (mCurrentFrame + 1) % kFramesInFlight;
}

// ---------------------------------------------------------------------------
// Fase 4: framebuffer interno, MSAA/resolve, apresentacao
// ---------------------------------------------------------------------------

namespace {

VkImageAspectFlags DepthAspect(VkFormat depthFormat) {
    VkImageAspectFlags aspect = VK_IMAGE_ASPECT_DEPTH_BIT;
    if (depthFormat == VK_FORMAT_D24_UNORM_S8_UINT) {
        aspect |= VK_IMAGE_ASPECT_STENCIL_BIT;
    }
    return aspect;
}

void LayoutStageAccess(VkImageLayout layout, bool isSource, VkPipelineStageFlags& stage,
                       VkAccessFlags& access) {
    switch (layout) {
        case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL:
            stage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            access = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
            break;
        case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL:
            stage = VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            access = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT;
            break;
        case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL:
            stage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            access = VK_ACCESS_SHADER_READ_BIT;
            break;
        case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL:
            stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            access = VK_ACCESS_TRANSFER_READ_BIT;
            break;
        case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL:
            stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            access = VK_ACCESS_TRANSFER_WRITE_BIT;
            break;
        case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR:
            // Origem: o semaforo de acquire ja sincronizou; destino: present
            // nao e estagio de pipeline.
            stage = isSource ? VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT : VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
            access = 0;
            break;
        default: // UNDEFINED e outros: descarta conteudo
            stage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
            access = 0;
            break;
    }
}

} // namespace

void GfxRenderingAPIVulkan::TransitionImage(VkCommandBuffer cmd, VkImage image, VkImageLayout& layout,
                                            VkImageLayout newLayout, VkImageAspectFlags aspect) {
    if (image == VK_NULL_HANDLE || layout == newLayout) {
        layout = newLayout;
        return;
    }
    VkPipelineStageFlags srcStage, dstStage;
    VkAccessFlags srcAccess, dstAccess;
    LayoutStageAccess(layout, true, srcStage, srcAccess);
    LayoutStageAccess(newLayout, false, dstStage, dstAccess);
    VkImageMemoryBarrier barrier{};
    barrier.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
    barrier.oldLayout = layout;
    barrier.newLayout = newLayout;
    barrier.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    barrier.image = image;
    barrier.subresourceRange.aspectMask = aspect;
    barrier.subresourceRange.levelCount = 1;
    barrier.subresourceRange.layerCount = 1;
    barrier.srcAccessMask = srcAccess;
    barrier.dstAccessMask = dstAccess;
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, 0, nullptr, 0, nullptr, 1, &barrier);
    layout = newLayout;
}

void GfxRenderingAPIVulkan::RetireFramebufferImages(FramebufferVulkan& fb) {
    if (fb.colorImage == VK_NULL_HANDLE && fb.msaaImage == VK_NULL_HANDLE && fb.depthImage == VK_NULL_HANDLE &&
        fb.framebuffer == VK_NULL_HANDLE && fb.postFramebuffer == VK_NULL_HANDLE &&
        fb.imguiDescriptor == VK_NULL_HANDLE) {
        fb.imagesValid = false;
        return;
    }
    // Frames em voo podem estar usando as imagens/descriptor antigos
    // (resize, troca de resolucao interna/MSAA): aposentar, nao destruir.
    Retired retired;
    retired.serial = mFrameSerial;
    if (fb.colorImage != VK_NULL_HANDLE) {
        retired.images.push_back({ fb.colorImage, fb.colorMemory });
    }
    if (fb.msaaImage != VK_NULL_HANDLE) {
        retired.images.push_back({ fb.msaaImage, fb.msaaMemory });
    }
    if (fb.depthImage != VK_NULL_HANDLE) {
        retired.images.push_back({ fb.depthImage, fb.depthMemory });
    }
    for (VkImageView view : { fb.colorView, fb.msaaView, fb.depthView }) {
        if (view != VK_NULL_HANDLE) {
            retired.views.push_back(view);
        }
    }
    for (VkFramebuffer framebuffer : { fb.framebuffer, fb.postFramebuffer }) {
        if (framebuffer != VK_NULL_HANDLE) {
            retired.framebuffers.push_back(framebuffer);
        }
    }
    retired.imguiDescriptor = fb.imguiDescriptor;
    mRetired.push_back(std::move(retired));
    fb.colorImage = fb.msaaImage = fb.depthImage = VK_NULL_HANDLE;
    fb.colorMemory = fb.msaaMemory = fb.depthMemory = VK_NULL_HANDLE;
    fb.colorView = fb.msaaView = fb.depthView = VK_NULL_HANDLE;
    fb.framebuffer = fb.postFramebuffer = VK_NULL_HANDLE;
    fb.imguiDescriptor = VK_NULL_HANDLE;
    fb.imguiDescriptorView = VK_NULL_HANDLE;
    fb.colorLayout = fb.msaaLayout = fb.depthLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    fb.allocWidth = fb.allocHeight = 0;
    fb.imagesValid = false;
}

void GfxRenderingAPIVulkan::DestroyFramebufferImagesNow(FramebufferVulkan& fb) {
    if (mDevice == VK_NULL_HANDLE) {
        return;
    }
    for (VkFramebuffer framebuffer : { fb.framebuffer, fb.postFramebuffer }) {
        if (framebuffer != VK_NULL_HANDLE) {
            vkDestroyFramebuffer(mDevice, framebuffer, nullptr);
        }
    }
    for (VkImageView view : { fb.colorView, fb.msaaView, fb.depthView }) {
        if (view != VK_NULL_HANDLE) {
            vkDestroyImageView(mDevice, view, nullptr);
        }
    }
    const std::pair<VkImage, VkDeviceMemory> images[] = { { fb.colorImage, fb.colorMemory },
                                                          { fb.msaaImage, fb.msaaMemory },
                                                          { fb.depthImage, fb.depthMemory } };
    for (auto& [image, memory] : images) {
        if (image != VK_NULL_HANDLE) {
            vkDestroyImage(mDevice, image, nullptr);
        }
        if (memory != VK_NULL_HANDLE) {
            vkFreeMemory(mDevice, memory, nullptr);
        }
    }
    fb.colorImage = fb.msaaImage = fb.depthImage = VK_NULL_HANDLE;
    fb.colorMemory = fb.msaaMemory = fb.depthMemory = VK_NULL_HANDLE;
    fb.colorView = fb.msaaView = fb.depthView = VK_NULL_HANDLE;
    fb.framebuffer = fb.postFramebuffer = VK_NULL_HANDLE;
    fb.allocWidth = fb.allocHeight = 0;
    fb.imagesValid = false;
}

bool GfxRenderingAPIVulkan::EnsureFramebufferImages(int fbId) {
    if (fbId <= 0 || fbId >= (int)mFrameBuffers.size() || !IsInitialized()) {
        return false;
    }
    FramebufferVulkan& fb = mFrameBuffers[fbId];
    if (fb.imagesValid) {
        return true;
    }
    if (fb.createFailed) {
        return false;
    }
    // Resolucao interna real: imagem exatamente no tamanho que o
    // interpreter pediu (50-200% via mCurDimensions), limitada pelo device.
    uint32_t maxDim = std::min(mDeviceProps.limits.maxImageDimension2D,
                               std::min(mDeviceProps.limits.maxFramebufferWidth,
                                        mDeviceProps.limits.maxFramebufferHeight));
    uint32_t width = std::clamp(fb.width, 1u, maxDim);
    uint32_t height = std::clamp(fb.height, 1u, maxDim);
    if (width != fb.width || height != fb.height) {
        SPDLOG_WARN("[Vulkan beta] Framebuffer {} limitado de {}x{} para {}x{} (limite do device).", fbId,
                    fb.width, fb.height, width, height);
    }
    fb.allocWidth = width;
    fb.allocHeight = height;
    uint32_t samples = std::min(std::min(fb.msaaLevel, mMaxSamples), mMsaaCeiling);
    while (samples > 1 && (samples & (samples - 1)) != 0) {
        samples--; // 3 -> 2, 5-7 -> 4 (sample count precisa ser potencia de 2)
    }
    if (samples != fb.msaaLevel) {
        SPDLOG_WARN("[Vulkan beta] MSAA {}x pedido, device suporta ate {}x; usando {}x.", fb.msaaLevel,
                    mMaxSamples, samples);
    }
    fb.samples = samples;

    // Cor amostravel/resolvida: apresentacao (ImGui), SelectTextureFb,
    // pos-filtro, copy e readback leem daqui.
    if (!CreateImage2D(width, height, VK_FORMAT_R8G8B8A8_UNORM, 1,
                       VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                           VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                       fb.colorImage, fb.colorMemory, fb.colorView)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar imagem de cor do framebuffer {} ({}x{}).", fbId, width,
                     height);
        if (fb.msaaLevel > 1) {
            fb.msaaLevel /= 2; // degrada e tenta de novo, sem preto permanente
            return EnsureFramebufferImages(fbId);
        }
        fb.createFailed = true;
        return false;
    }
    fb.colorLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (samples > 1 &&
        !CreateImage2D(width, height, VK_FORMAT_R8G8B8A8_UNORM, samples, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
                       fb.msaaImage, fb.msaaMemory, fb.msaaView)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar imagem MSAA {}x do framebuffer {}.", samples, fbId);
        DestroyFramebufferImagesNow(fb);
        mMsaaCeiling = samples / 2 > 0 ? samples / 2 : 1;
        fb.msaaLevel = mMsaaCeiling;
        return EnsureFramebufferImages(fbId);
    }
    fb.msaaLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (fb.hasDepthBuffer &&
        !CreateImage2D(width, height, mDepthFormat, samples,
                       VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT |
                           (mDepthTransferSrc ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0),
                       fb.depthImage, fb.depthMemory, fb.depthView)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar depth do framebuffer {}.", fbId);
        DestroyFramebufferImagesNow(fb);
        if (fb.msaaLevel > 1) {
            fb.msaaLevel /= 2;
            return EnsureFramebufferImages(fbId);
        }
        fb.createFailed = true;
        return false;
    }
    fb.depthLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    // Framebuffer do pos-filtro (so cor). O do jogo (cor+depth[+resolve])
    // nasce no EnsurePassOpen, quando o depth existe com certeza.
    VkRenderPass postPass = GetOrCreatePostRenderPass();
    if (postPass != VK_NULL_HANDLE) {
        VkFramebufferCreateInfo postInfo{};
        postInfo.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
        postInfo.renderPass = postPass;
        postInfo.attachmentCount = 1;
        postInfo.pAttachments = &fb.colorView;
        postInfo.width = width;
        postInfo.height = height;
        postInfo.layers = 1;
        if (vkCreateFramebuffer(mDevice, &postInfo, nullptr, &fb.postFramebuffer) != VK_SUCCESS) {
            fb.postFramebuffer = VK_NULL_HANDLE; // pos-filtro cai para blit
        }
    }
    fb.imagesValid = true;
    return true;
}

void GfxRenderingAPIVulkan::EndOpenPass() {
    if (mOpenPassFb >= 0 && mRecording) {
        vkCmdEndRenderPass(mFrames[mCurrentFrame].commandBuffer);
    }
    mOpenPassFb = -1;
    mPassJustCleared = false;
}

bool GfxRenderingAPIVulkan::EnsurePassOpen(int fbId) {
    if (!mFrameActive || !mRecording || !IsInitialized()) {
        return false;
    }
    if (mOpenPassFb == fbId) {
        return true;
    }
    EndOpenPass();
    VkCommandBuffer cmd = mFrames[mCurrentFrame].commandBuffer;
    uint32_t targetW = 0, targetH = 0;
    TargetExtent(fbId, targetW, targetH);
    if (targetW == 0 || targetH == 0) {
        return false;
    }

    VkRenderPass pass = VK_NULL_HANDLE;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;
    VkClearValue clears[2]{};
    clears[0].color = { { 0.0f, 0.0f, 0.0f, 1.0f } }; // preto, como o clear do GL
    clears[1].depthStencil = { 1.0f, 0 };

    if (fbId == 0) {
        if (mSwapchainFramebuffers.empty() || mCurrentImage >= mSwapchainFramebuffers.size()) {
            return false;
        }
        bool clear = !mSwapchainContentValid;
        if (!clear) {
            TransitionImage(cmd, mSwapchainImages[mCurrentImage], mSwapchainLayouts[mCurrentImage],
                            VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_ASPECT_COLOR_BIT);
        }
        TransitionImage(cmd, mDepthImages[mCurrentImage], mDepthLayouts[mCurrentImage],
                        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, DepthAspect(mDepthFormat));
        pass = clear ? mRenderPass : mRenderPassSwapchainLoad;
        framebuffer = mSwapchainFramebuffers[mCurrentImage];
        mPassJustCleared = clear;
        mSwapchainTouched = true;
        mSwapchainContentValid = true;
        mSwapchainLayouts[mCurrentImage] = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;
        mDepthLayouts[mCurrentImage] = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    } else {
        if (!EnsureFramebufferImages(fbId)) {
            return false;
        }
        FramebufferVulkan& fb = mFrameBuffers[fbId];
        if (fb.depthImage == VK_NULL_HANDLE) {
            // Alvo sem depth declarado (ex.: resolvido) sendo desenhado:
            // criar depth agora para o passe do jogo ser compativel.
            if (!CreateImage2D(fb.allocWidth, fb.allocHeight, mDepthFormat, fb.samples,
                               VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT |
                                   (mDepthTransferSrc ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0),
                               fb.depthImage, fb.depthMemory, fb.depthView)) {
                SPDLOG_ERROR("[Vulkan beta] Falha ao criar depth sob demanda do framebuffer {}.", fbId);
                return false;
            }
            fb.depthLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            fb.hasDepthBuffer = true;
        }
        if (fb.framebuffer == VK_NULL_HANDLE) {
            VkRenderPass fbPass = GetOrCreateFbRenderPass(fb.samples);
            if (fbPass == VK_NULL_HANDLE) {
                return false;
            }
            VkImageView attachments[3] = { fb.samples > 1 ? fb.msaaView : fb.colorView, fb.depthView,
                                           fb.colorView };
            VkFramebufferCreateInfo fbInfo{};
            fbInfo.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
            fbInfo.renderPass = fbPass;
            fbInfo.attachmentCount = fb.samples > 1 ? 3 : 2;
            fbInfo.pAttachments = attachments;
            fbInfo.width = fb.allocWidth;
            fbInfo.height = fb.allocHeight;
            fbInfo.layers = 1;
            if (vkCreateFramebuffer(mDevice, &fbInfo, nullptr, &fb.framebuffer) != VK_SUCCESS) {
                SPDLOG_ERROR("[Vulkan beta] vkCreateFramebuffer(framebuffer {}) falhou.", fbId);
                return false;
            }
        }
        if (fb.samples > 1) {
            TransitionImage(cmd, fb.msaaImage, fb.msaaLayout, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                            VK_IMAGE_ASPECT_COLOR_BIT);
        }
        TransitionImage(cmd, fb.colorImage, fb.colorLayout, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        VK_IMAGE_ASPECT_COLOR_BIT);
        TransitionImage(cmd, fb.depthImage, fb.depthLayout,
                        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL, DepthAspect(mDepthFormat));
        pass = GetOrCreateFbRenderPass(fb.samples);
        framebuffer = fb.framebuffer;
        mPassJustCleared = false;
    }
    if (pass == VK_NULL_HANDLE || framebuffer == VK_NULL_HANDLE) {
        return false;
    }

    VkRenderPassBeginInfo passInfo{};
    passInfo.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
    passInfo.renderPass = pass;
    passInfo.framebuffer = framebuffer;
    passInfo.renderArea.offset = { 0, 0 };
    passInfo.renderArea.extent = { targetW, targetH };
    passInfo.clearValueCount = 2;
    passInfo.pClearValues = clears;
    vkCmdBeginRenderPass(cmd, &passInfo, VK_SUBPASS_CONTENTS_INLINE);

    VkViewport viewport{};
    viewport.width = (float)targetW;
    viewport.height = (float)targetH;
    viewport.maxDepth = 1.0f;
    vkCmdSetViewport(cmd, 0, 1, &viewport);
    VkRect2D scissor{};
    scissor.extent = { targetW, targetH };
    vkCmdSetScissor(cmd, 0, 1, &scissor);

    mOpenPassFb = fbId;
    return true;
}

bool GfxRenderingAPIVulkan::BlitColor(int dstFb, int srcFb, int srcX0, int srcY0, int srcX1, int srcY1,
                                      int dstX0, int dstY0, int dstX1, int dstY1) {
    if (!mFrameActive || !mRecording || !IsInitialized()) {
        return false;
    }
    EndOpenPass();
    VkCommandBuffer cmd = mFrames[mCurrentFrame].commandBuffer;

    VkImage srcImage = VK_NULL_HANDLE, dstImage = VK_NULL_HANDLE;
    VkImageLayout* srcLayout = nullptr;
    VkImageLayout* dstLayout = nullptr;
    uint32_t srcW = 0, srcH = 0, dstW = 0, dstH = 0;
    if (srcFb == 0) {
        if (mSwapchainImages.empty() || !(mSwapchainUsage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
            LogStubOnce("blit a partir da tela sem TRANSFER_SRC na swapchain");
            return false;
        }
        srcImage = mSwapchainImages[mCurrentImage];
        srcLayout = &mSwapchainLayouts[mCurrentImage];
        srcW = mSwapchainExtent.width;
        srcH = mSwapchainExtent.height;
    } else {
        if (!EnsureFramebufferImages(srcFb)) {
            return false;
        }
        FramebufferVulkan& src = mFrameBuffers[srcFb];
        srcImage = src.colorImage; // MSAA ja resolvido no fim do passe
        srcLayout = &src.colorLayout;
        TargetExtent(srcFb, srcW, srcH);
    }
    if (dstFb == 0) {
        if (mSwapchainImages.empty() || !(mSwapchainUsage & VK_IMAGE_USAGE_TRANSFER_DST_BIT)) {
            LogStubOnce("blit para a tela sem TRANSFER_DST na swapchain");
            return false;
        }
        dstImage = mSwapchainImages[mCurrentImage];
        dstLayout = &mSwapchainLayouts[mCurrentImage];
        dstW = mSwapchainExtent.width;
        dstH = mSwapchainExtent.height;
    } else {
        if (!EnsureFramebufferImages(dstFb)) {
            return false;
        }
        FramebufferVulkan& dst = mFrameBuffers[dstFb];
        if (dst.samples > 1) {
            // Blit nao escreve em imagem multisample; o resolve do passe
            // sobrescreveria. Alvos de copy/resolve sao sempre 1 sample.
            LogStubOnce("blit para framebuffer MSAA");
            return false;
        }
        dstImage = dst.colorImage;
        dstLayout = &dst.colorLayout;
        TargetExtent(dstFb, dstW, dstH);
    }
    if (srcImage == dstImage) {
        return false;
    }
    // Retangulos em pixels origem-superior (semantica Metal; o invertY do
    // GL e artefato de armazenamento dele). Normalizar e limitar ao alvo.
    auto normalize = [](int& a0, int& a1, uint32_t extent) {
        if (a1 < a0) {
            std::swap(a0, a1);
        }
        a0 = std::clamp(a0, 0, (int)extent);
        a1 = std::clamp(a1, 0, (int)extent);
    };
    normalize(srcX0, srcX1, srcW);
    normalize(srcY0, srcY1, srcH);
    normalize(dstX0, dstX1, dstW);
    normalize(dstY0, dstY1, dstH);
    if (srcX1 <= srcX0 || srcY1 <= srcY0 || dstX1 <= dstX0 || dstY1 <= dstY0) {
        return false;
    }

    TransitionImage(cmd, srcImage, *srcLayout, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK_IMAGE_ASPECT_COLOR_BIT);
    TransitionImage(cmd, dstImage, *dstLayout, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_ASPECT_COLOR_BIT);
    VkImageBlit region{};
    region.srcSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.srcSubresource.layerCount = 1;
    region.srcOffsets[0] = { srcX0, srcY0, 0 };
    region.srcOffsets[1] = { srcX1, srcY1, 1 };
    region.dstSubresource.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
    region.dstSubresource.layerCount = 1;
    region.dstOffsets[0] = { dstX0, dstY0, 0 };
    region.dstOffsets[1] = { dstX1, dstY1, 1 };
    vkCmdBlitImage(cmd, srcImage, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dstImage,
                   VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region, VK_FILTER_NEAREST);
    if (dstFb == 0) {
        mSwapchainTouched = true;
        mSwapchainContentValid = true;
    }
    mPassJustCleared = false;
    return true;
}

int GfxRenderingAPIVulkan::CreateFramebuffer() {
    if (mFrameBuffers.empty()) {
        mFrameBuffers.emplace_back(); // id 0 = tela
    }
    mFrameBuffers.emplace_back();
    return (int)mFrameBuffers.size() - 1;
}

void GfxRenderingAPIVulkan::UpdateFramebufferParameters(int fb_id, uint32_t width, uint32_t height,
                                                        uint32_t msaa_level, bool opengl_invertY,
                                                        bool render_target, bool has_depth_buffer,
                                                        bool can_extract_depth) {
    if (fb_id < 0 || fb_id >= (int)mFrameBuffers.size()) {
        return;
    }
    // Chamado todo frame: barato quando nada muda. Mudanca de tamanho
    // (resolucao interna/janela), MSAA ou depth aposenta as imagens
    // antigas (frames em voo podem usa-las) e recria sob demanda.
    FramebufferVulkan& fb = mFrameBuffers[fb_id];
    width = std::max(width, 1u);
    height = std::max(height, 1u);
    msaa_level = std::max(msaa_level, 1u);
    // hasDepthBuffer fora da comparacao: depth nasce sob demanda no
    // EnsurePassOpen e nunca precisa sumir; inclui-lo aqui aposentaria as
    // imagens a cada frame no framebuffer resolvido (has_depth=false).
    bool changed = fb.width != width || fb.height != height || fb.msaaLevel != msaa_level;
    if (changed && fb_id > 0 && fb.imagesValid) {
        if (mOpenPassFb == fb_id) {
            EndOpenPass();
        }
        RetireFramebufferImages(fb);
        fb.createFailed = false;
    }
    fb.width = width;
    fb.height = height;
    fb.msaaLevel = msaa_level;
    fb.invertY = opengl_invertY;
    fb.renderTarget = render_target;
    fb.canExtractDepth = can_extract_depth;
    if (fb_id > 0) {
        // Depth so cresce: se ja existe imagem de depth (criada sob
        // demanda), nao fingir que sumiu.
        fb.hasDepthBuffer = has_depth_buffer || fb.depthImage != VK_NULL_HANDLE;
    } else {
        fb.hasDepthBuffer = has_depth_buffer;
    }
}

void GfxRenderingAPIVulkan::StartDrawToFramebuffer(int fbId, float noiseScale) {
    if (fbId < 0 || fbId >= (int)mFrameBuffers.size()) {
        fbId = 0;
    }
    mCurrentFrameBuffer = fbId;
    if (noiseScale != 0.0f) {
        mCurrentNoiseScale = 1.0f / noiseScale;
    }
    // Fase 4: o passe do alvo abre sob demanda na primeira escrita
    // (DrawTriangles/ClearFramebuffer), como o bind do GL/Metal.
}

void GfxRenderingAPIVulkan::ClearFramebuffer(bool color, bool depth) {
    if (!color && !depth) {
        return;
    }
    if (!EnsurePassOpen(mCurrentFrameBuffer)) {
        return;
    }
    if (color && depth && mPassJustCleared) {
        return; // loadOp CLEAR ja limpou cor (preto) e depth neste passe
    }
    uint32_t targetW = 0, targetH = 0;
    TargetExtent(mCurrentFrameBuffer, targetW, targetH);
    VkClearAttachment clears[2]{};
    uint32_t count = 0;
    if (color) {
        clears[count].aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        clears[count].colorAttachment = 0;
        clears[count].clearValue.color = { { 0.0f, 0.0f, 0.0f, 1.0f } };
        count++;
    }
    if (depth) {
        clears[count].aspectMask = DepthAspect(mDepthFormat);
        clears[count].clearValue.depthStencil = { 1.0f, 0 };
        count++;
    }
    VkRect2D fullScissor{};
    fullScissor.extent = { targetW, targetH };
    vkCmdSetScissor(mFrames[mCurrentFrame].commandBuffer, 0, 1, &fullScissor);
    VkClearRect rect{};
    rect.rect.offset = { 0, 0 };
    rect.rect.extent = { targetW, targetH };
    rect.baseArrayLayer = 0;
    rect.layerCount = 1;
    vkCmdClearAttachments(mFrames[mCurrentFrame].commandBuffer, count, clears, 1, &rect);
    mPassJustCleared = false;
}

void GfxRenderingAPIVulkan::ResolveMSAAColorBuffer(int fbIdTarget, int fbIdSrc) {
    // O MSAA ja foi resolvido para a imagem amostravel no fim do passe do
    // jogo (resolve attachment, como o Metal); aqui e o blit dela para o
    // alvo (framebuffer resolvido ou a tela), NEAREST como o
    // glBlitFramebuffer do GL.
    if (fbIdSrc <= 0 || fbIdSrc >= (int)mFrameBuffers.size()) {
        return;
    }
    uint32_t srcW = 0, srcH = 0, dstW = 0, dstH = 0;
    TargetExtent(fbIdSrc, srcW, srcH);
    TargetExtent(fbIdTarget, dstW, dstH);
    if (!BlitColor(fbIdTarget, fbIdSrc, 0, 0, (int)srcW, (int)srcH, 0, 0, (int)dstW, (int)dstH)) {
        LogStubOnce("ResolveMSAAColorBuffer sem blit disponivel");
    }
}

void* GfxRenderingAPIVulkan::GetFramebufferTextureId(int fbId) {
    // Apresentacao do jogo (fase 4): descriptor do ImGui para a imagem do
    // framebuffer; a Gui desenha com ImGui::Image (letterbox/esticar/
    // pixel-perfect dela, igual ao OpenGL) e menus/controles por cima.
    if (fbId <= 0 || fbId >= (int)mFrameBuffers.size() || !mImGuiInitialized) {
        return nullptr; // tela direta ou sem ImGui: Gui pula a imagem
    }
    if (!EnsureFramebufferImages(fbId)) {
        return nullptr;
    }
    FramebufferVulkan& fb = mFrameBuffers[fbId];
    if (mFrameActive && mRecording && fb.colorLayout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
        EndOpenPass();
        TransitionImage(mFrames[mCurrentFrame].commandBuffer, fb.colorImage, fb.colorLayout,
                        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_ASPECT_COLOR_BIT);
    }
    if (fb.imguiDescriptor == VK_NULL_HANDLE || fb.imguiDescriptorView != fb.colorView) {
        if (fb.imguiDescriptor != VK_NULL_HANDLE) {
            Retired retired;
            retired.serial = mFrameSerial;
            retired.imguiDescriptor = fb.imguiDescriptor;
            mRetired.push_back(std::move(retired));
        }
        fb.imguiDescriptor = ImGui_ImplVulkan_AddTexture(
            mLinearClampSampler != VK_NULL_HANDLE ? mLinearClampSampler : mDummyTexture.sampler, fb.colorView,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        if (fb.imguiDescriptor == VK_NULL_HANDLE) {
            return nullptr; // Gui pula a imagem; descriptor nulo crasharia
        }
        fb.imguiDescriptorView = fb.colorView;
    }
    return (void*)fb.imguiDescriptor;
}

void GfxRenderingAPIVulkan::SelectTextureFb(int fbId) {
    if (fbId <= 0 || fbId >= (int)mFrameBuffers.size()) {
        mFbTextureId = -1;
        SelectTexture(0, 0);
        return;
    }
    // Framebuffer como textura do slot 0 (efeitos que leem a tela). A
    // transicao para SHADER_READ_ONLY acontece no DrawTriangles, fora de
    // passe; o sampler padrao e linear+clamp (GL_LINEAR do clrbuf).
    mFbTextureId = fbId;
    mCurrentTextureIds[0] = 0;
    mCurrentTile = 0;
    if (mFbTextureSampler == VK_NULL_HANDLE) {
        mFbTextureSampler = mLinearClampSampler;
    }
}

// ---------------------------------------------------------------------------
// Fase 4: copy, readbacks sincronos e pos-filtro
// ---------------------------------------------------------------------------

void GfxRenderingAPIVulkan::CopyFramebuffer(int fbDstId, int fbSrcId, int srcX0, int srcY0, int srcX1,
                                            int srcY1, int dstX0, int dstY0, int dstX1, int dstY1) {
    if (!mFrameActive) {
        return; // background/sem imagem adquirida: nada a copiar neste frame
    }
    if (fbDstId < 0 || fbDstId >= (int)mFrameBuffers.size() || fbSrcId < 0 ||
        fbSrcId >= (int)mFrameBuffers.size()) {
        return;
    }
    // Blit NEAREST com escala, como o glBlitFramebuffer do GL. Coordenadas
    // origem-superior (semantica Metal; invertY e artefato do GL).
    if (!BlitColor(fbDstId, fbSrcId, srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1)) {
        LogStubOnce("CopyFramebuffer sem blit disponivel (transfer nao suportado?)");
    }
}

bool GfxRenderingAPIVulkan::SubmitCurrentSegmentAndWait() {
    if (!mFrameActive || !mRecording) {
        return true; // readback entre frames: submit proprio entra na fila
    }
    EndOpenPass();
    FrameSync& frame = mFrames[mCurrentFrame];
    if (vkEndCommandBuffer(frame.commandBuffer) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkEndCommandBuffer(segmento readback) falhou.");
        mRecording = false;
        mSwapchainDirty = true;
        return false;
    }
    mRecording = false;
    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    if (!mAcquireConsumed) {
        submit.waitSemaphoreCount = 1;
        submit.pWaitSemaphores = &frame.imageAvailable;
        submit.pWaitDstStageMask = &waitStage;
    }
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &frame.commandBuffer;
    // Sem sinalizar renderFinished: o present continua no FinishRender.
    if (vkQueueSubmit(mGraphicsQueue, 1, &submit, frame.inFlight) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkQueueSubmit(segmento readback) falhou.");
        mSwapchainDirty = true;
        return false;
    }
    mAcquireConsumed = true;
    // Espera sincrona, como o glReadPixels: o jogo pede o resultado agora.
    vkWaitForFences(mDevice, 1, &frame.inFlight, VK_TRUE, UINT64_MAX);
    vkResetFences(mDevice, 1, &frame.inFlight);
    // Volta a gravar no mesmo command buffer (pool de descriptors e ring
    // de vertices continuam de onde pararam; o submit final apresenta).
    vkResetCommandBuffer(frame.commandBuffer, 0);
    VkCommandBufferBeginInfo beginInfo{};
    beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    if (vkBeginCommandBuffer(frame.commandBuffer, &beginInfo) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkBeginCommandBuffer(após readback) falhou.");
        mSwapchainDirty = true;
        return false;
    }
    mRecording = true;
    mOpenPassFb = -1;
    return true;
}

bool GfxRenderingAPIVulkan::EnsureReadbackBuffer(VkDeviceSize size) {
    if (mReadbackBuffer != VK_NULL_HANDLE && mReadbackSize >= size) {
        return true;
    }
    if (mReadbackBuffer != VK_NULL_HANDLE) {
        // Readbacks anteriores ja esperaram a GPU: seguro destruir.
        vkDestroyBuffer(mDevice, mReadbackBuffer, nullptr);
        vkFreeMemory(mDevice, mReadbackMemory, nullptr);
        mReadbackBuffer = VK_NULL_HANDLE;
        mReadbackMemory = VK_NULL_HANDLE;
        mReadbackMapped = nullptr;
        mReadbackSize = 0;
    }
    if (!CreateBuffer(size, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                      mReadbackBuffer, mReadbackMemory, &mReadbackMapped) &&
        !CreateBuffer(size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT,
                      mReadbackBuffer, mReadbackMemory, &mReadbackMapped)) {
        SPDLOG_ERROR("[Vulkan beta] Falha ao criar staging de readback ({} bytes).", (uint64_t)size);
        return false;
    }
    mReadbackSize = size;
    return true;
}

const uint8_t* GfxRenderingAPIVulkan::ReadbackImage(VkImage image, VkImageLayout layout,
                                                    VkImageAspectFlags aspect, int x, int y, uint32_t width,
                                                    uint32_t height, uint32_t bytesPerPixel) {
    if (!IsInitialized() || image == VK_NULL_HANDLE || width == 0 || height == 0) {
        return nullptr;
    }
    if (!SubmitCurrentSegmentAndWait()) {
        return nullptr;
    }
    VkDeviceSize size = (VkDeviceSize)width * height * bytesPerPixel;
    if (!EnsureReadbackBuffer(size)) {
        return nullptr;
    }
    VkCommandBufferAllocateInfo cmdAlloc{};
    cmdAlloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cmdAlloc.commandPool = mCommandPool;
    cmdAlloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cmdAlloc.commandBufferCount = 1;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    if (vkAllocateCommandBuffers(mDevice, &cmdAlloc, &cmd) != VK_SUCCESS) {
        return nullptr;
    }
    VkCommandBufferBeginInfo begin{};
    begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &begin);
    VkImageLayout current = layout;
    TransitionImage(cmd, image, current, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, aspect);
    VkBufferImageCopy region{};
    region.imageSubresource.aspectMask = aspect;
    region.imageSubresource.layerCount = 1;
    region.imageOffset = { x, y, 0 };
    region.imageExtent = { width, height, 1 };
    vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, mReadbackBuffer, 1, &region);
    // newLayout nao pode ser UNDEFINED (VUID): volta para attachment.
    VkImageLayout backLayout = layout == VK_IMAGE_LAYOUT_UNDEFINED
                                   ? (aspect == VK_IMAGE_ASPECT_COLOR_BIT
                                          ? VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
                                          : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                                   : layout;
    TransitionImage(cmd, image, current, backLayout, aspect); // volta ao layout rastreado
    vkEndCommandBuffer(cmd);

    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    VkFence fence = VK_NULL_HANDLE;
    vkCreateFence(mDevice, &fenceInfo, nullptr, &fence);
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &cmd;
    VkResult result = vkQueueSubmit(mGraphicsQueue, 1, &submit, fence);
    if (result == VK_SUCCESS) {
        vkWaitForFences(mDevice, 1, &fence, VK_TRUE, UINT64_MAX);
    }
    if (fence != VK_NULL_HANDLE) {
        vkDestroyFence(mDevice, fence, nullptr);
    }
    vkFreeCommandBuffers(mDevice, mCommandPool, 1, &cmd);
    if (result != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] Readback falhou (VkResult {}).", (int)result);
        return nullptr;
    }
    VkMappedMemoryRange range{};
    range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
    range.memory = mReadbackMemory;
    range.offset = 0;
    range.size = VK_WHOLE_SIZE;
    vkInvalidateMappedMemoryRanges(mDevice, 1, &range);
    return static_cast<const uint8_t*>(mReadbackMapped);
}

void GfxRenderingAPIVulkan::ReadFramebufferToCPU(int fbId, uint32_t width, uint32_t height,
                                                 uint16_t* rgba16Buf) {
    if (rgba16Buf == nullptr || width == 0 || height == 0) {
        return;
    }
    for (uint32_t i = 0; i < width * height; i++) {
        rgba16Buf[i] = 0; // honesto em qualquer falha abaixo
    }
    VkImage image = VK_NULL_HANDLE;
    VkImageLayout layout = VK_IMAGE_LAYOUT_UNDEFINED;
    uint32_t extentW = 0, extentH = 0;
    bool bgra = false;
    if (fbId == 0) {
        if (!mFrameActive || mSwapchainImages.empty() ||
            !(mSwapchainUsage & VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) {
            // Depois do present a imagem e do compositor; nao da para ler.
            // O jogo pede readback de framebuffer proprio (fb > 0).
            LogStubOnce("ReadFramebufferToCPU da tela apos o present");
            return;
        }
        image = mSwapchainImages[mCurrentImage];
        layout = mSwapchainLayouts[mCurrentImage];
        extentW = mSwapchainExtent.width;
        extentH = mSwapchainExtent.height;
        bgra = mSwapchainFormat == VK_FORMAT_B8G8R8A8_UNORM || mSwapchainFormat == VK_FORMAT_B8G8R8A8_SRGB;
    } else {
        if (fbId < 0 || fbId >= (int)mFrameBuffers.size() || !EnsureFramebufferImages(fbId)) {
            LogStubOnce("ReadFramebufferToCPU de framebuffer invalido");
            return;
        }
        FramebufferVulkan& fb = mFrameBuffers[fbId];
        image = fb.colorImage; // MSAA ja resolvido no fim do passe
        layout = fb.colorLayout;
        TargetExtent(fbId, extentW, extentH);
    }
    // Como o glReadPixels(0,0,w,h) do GL: canto superior-esquerdo, sem
    // escala, linhas de cima para baixo (ordem do framebuffer do N64).
    uint32_t copyW = std::min(width, extentW);
    uint32_t copyH = std::min(height, extentH);
    const uint8_t* data = ReadbackImage(image, layout, VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, copyW, copyH, 4);
    if (data == nullptr) {
        LogStubOnce("ReadFramebufferToCPU falhou");
        return;
    }
    auto to5 = [](uint8_t c) { return (uint16_t)(((uint32_t)c * 31 + 127) / 255); };
    for (uint32_t row = 0; row < copyH; row++) {
        for (uint32_t col = 0; col < copyW; col++) {
            const uint8_t* px = data + ((size_t)row * copyW + col) * 4;
            uint8_t r = bgra ? px[2] : px[0];
            uint8_t g = px[1];
            uint8_t b = bgra ? px[0] : px[2];
            uint8_t a = px[3];
            // RGBA 5/5/5/1, mesmo empacotamento do GL_UNSIGNED_SHORT_5_5_5_1.
            rgba16Buf[row * width + col] =
                (uint16_t)((to5(r) << 11) | (to5(g) << 6) | (to5(b) << 1) | (a >= 128 ? 1 : 0));
        }
    }
}

std::unordered_map<std::pair<float, float>, uint16_t, hash_pair_ff>
GfxRenderingAPIVulkan::GetPixelDepth(int fb_id, const std::set<std::pair<float, float>>& coordinates) {
    // Escala Metal/DX11 (depth * 65532); a do GL ((depth24>>18)<<2) e
    // incompativel com o uso no jogo (zBuf*4 comparado a ~16352) e no
    // GLES o readback nem existe (valor nao inicializado). Longe = 65532.
    std::unordered_map<std::pair<float, float>, uint16_t, hash_pair_ff> result;
    for (const auto& coord : coordinates) {
        result[coord] = 65532;
    }
    if (coordinates.empty() || !IsInitialized() || !mDepthTransferSrc) {
        return result; // sem TRANSFER_SRC no depth: longe, como no GLES
    }
    VkImage depthImage = VK_NULL_HANDLE;
    VkImageLayout layout = VK_IMAGE_LAYOUT_UNDEFINED;
    uint32_t extentW = 0, extentH = 0;
    if (fb_id == 0) {
        uint32_t index = mFrameActive ? mCurrentImage : mLastPresentedImage;
        if (index >= mDepthImages.size() || mDepthImages[index] == VK_NULL_HANDLE) {
            return result;
        }
        depthImage = mDepthImages[index];
        layout = mDepthLayouts[index];
        extentW = mSwapchainExtent.width;
        extentH = mSwapchainExtent.height;
    } else {
        if (fb_id < 0 || fb_id >= (int)mFrameBuffers.size() || !EnsureFramebufferImages(fb_id)) {
            return result;
        }
        FramebufferVulkan& fb = mFrameBuffers[fb_id];
        if (fb.samples > 1) {
            // Sem depth resolve em Vulkan 1.0 (VK_KHR_depth_stencil_resolve
            // e extensao): com MSAA, glow/lens-flare assume longe. No GLES
            // atual o valor e nao inicializado, entao nao e regressao.
            LogStubOnce("GetPixelDepth com MSAA (sem depth resolve em Vulkan 1.0)");
            return result;
        }
        if (fb.depthImage == VK_NULL_HANDLE) {
            return result;
        }
        depthImage = fb.depthImage;
        layout = fb.depthLayout;
        TargetExtent(fb_id, extentW, extentH);
    }
    if (extentW == 0 || extentH == 0 || !SubmitCurrentSegmentAndWait()) {
        return result;
    }
    VkDeviceSize stride = 8; // alinhamento folgado por coordenada
    if (!EnsureReadbackBuffer(stride * coordinates.size())) {
        return result;
    }
    VkCommandBufferAllocateInfo cmdAlloc{};
    cmdAlloc.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cmdAlloc.commandPool = mCommandPool;
    cmdAlloc.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cmdAlloc.commandBufferCount = 1;
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    if (vkAllocateCommandBuffers(mDevice, &cmdAlloc, &cmd) != VK_SUCCESS) {
        return result;
    }
    VkCommandBufferBeginInfo begin{};
    begin.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &begin);
    VkImageLayout current = layout;
    TransitionImage(cmd, depthImage, current, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, DepthAspect(mDepthFormat));
    std::vector<VkBufferImageCopy> regions;
    regions.reserve(coordinates.size());
    size_t i = 0;
    for (const auto& coord : coordinates) {
        // Coordenada do jogo: x da esquerda, y de baixo (Metal le
        // row = altura-1-y na imagem origem-superior).
        int px = std::clamp((int)coord.first, 0, (int)extentW - 1);
        int py = std::clamp((int)extentH - 1 - (int)coord.second, 0, (int)extentH - 1);
        VkBufferImageCopy region{};
        region.bufferOffset = stride * i;
        region.imageSubresource.aspectMask = VK_IMAGE_ASPECT_DEPTH_BIT;
        region.imageSubresource.layerCount = 1;
        region.imageOffset = { px, py, 0 };
        region.imageExtent = { 1, 1, 1 };
        regions.push_back(region);
        i++;
    }
    vkCmdCopyImageToBuffer(cmd, depthImage, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, mReadbackBuffer,
                           (uint32_t)regions.size(), regions.data());
    TransitionImage(cmd, depthImage, current,
                    layout == VK_IMAGE_LAYOUT_UNDEFINED
                        ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                        : layout,
                    DepthAspect(mDepthFormat));
    vkEndCommandBuffer(cmd);

    VkFenceCreateInfo fenceInfo{};
    fenceInfo.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    VkFence fence = VK_NULL_HANDLE;
    vkCreateFence(mDevice, &fenceInfo, nullptr, &fence);
    VkSubmitInfo submit{};
    submit.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &cmd;
    VkResult submitResult = vkQueueSubmit(mGraphicsQueue, 1, &submit, fence);
    if (submitResult == VK_SUCCESS) {
        vkWaitForFences(mDevice, 1, &fence, VK_TRUE, UINT64_MAX);
    }
    if (fence != VK_NULL_HANDLE) {
        vkDestroyFence(mDevice, fence, nullptr);
    }
    vkFreeCommandBuffers(mDevice, mCommandPool, 1, &cmd);
    if (submitResult != VK_SUCCESS) {
        LogStubOnce("GetPixelDepth: copia de depth falhou");
        return result;
    }
    VkMappedMemoryRange range{};
    range.sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE;
    range.memory = mReadbackMemory;
    range.offset = 0;
    range.size = VK_WHOLE_SIZE;
    vkInvalidateMappedMemoryRanges(mDevice, 1, &range);
    const uint8_t* data = static_cast<const uint8_t*>(mReadbackMapped);
    i = 0;
    for (const auto& coord : coordinates) {
        float depth = 1.0f;
        if (mDepthFormat == VK_FORMAT_D32_SFLOAT) {
            std::memcpy(&depth, data + stride * i, 4);
        } else if (mDepthFormat == VK_FORMAT_D16_UNORM) {
            uint16_t value = 0;
            std::memcpy(&value, data + stride * i, 2);
            depth = value / 65535.0f;
        } else { // D24_UNORM_S8_UINT: depth nos 24 bits baixos
            uint32_t value = 0;
            std::memcpy(&value, data + stride * i, 4);
            depth = (value & 0xFFFFFFu) / 16777215.0f;
        }
        if (!std::isfinite(depth)) {
            depth = 1.0f;
        }
        depth = std::clamp(depth, 0.0f, 1.0f);
        result[coord] = (uint16_t)(depth * 65532.0f);
        i++;
    }
    return result;
}

bool GfxRenderingAPIVulkan::EnsurePostFilterPipeline() {
    if (mPostPipeline != VK_NULL_HANDLE) {
        return true;
    }
    if (mPostFilterFailed || !IsInitialized() || !mDrawResourcesReady) {
        return false;
    }
    // Mesmo shader do pos-filtro OpenGL (FXAA simplificado / nitidez
    // adaptativa tipo CAS), em GLSL 450 para o glslang embutido.
    const char* vertexSrc =
        "#version 450\n"
        "layout(location = 0) out vec2 vUv;\n"
        "void main() {\n"
        "    vec2 pos = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2)) * 2.0 - 1.0;\n"
        "    vUv = pos * 0.5 + 0.5;\n"
        "    gl_Position = vec4(pos, 0.0, 1.0);\n"
        "}\n";
    const char* fragmentSrc =
        "#version 450\n"
        "layout(location = 0) in vec2 vUv;\n"
        "layout(location = 0) out vec4 fragColor;\n"
        "layout(set = 0, binding = 0) uniform sampler2D uTex;\n"
        "layout(push_constant, std430) uniform PushConstants {\n"
        "    vec2 uTexel;\n"
        "    int uMode;\n"
        "    int uPad;\n"
        "} pc;\n"
        "float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }\n"
        "void main() {\n"
        "    vec3 center = texture(uTex, vUv).rgb;\n"
        "    if (pc.uMode == 2) {\n"
        "        vec3 n = texture(uTex, vUv + vec2(0.0, pc.uTexel.y)).rgb;\n"
        "        vec3 s = texture(uTex, vUv - vec2(0.0, pc.uTexel.y)).rgb;\n"
        "        vec3 e = texture(uTex, vUv + vec2(pc.uTexel.x, 0.0)).rgb;\n"
        "        vec3 w = texture(uTex, vUv - vec2(pc.uTexel.x, 0.0)).rgb;\n"
        "        vec3 blur = (n + s + e + w) * 0.25;\n"
        "        float amp = clamp(1.0 - abs(luma(center) - luma(blur)) * 2.0, 0.0, 1.0);\n"
        "        fragColor = vec4(clamp(center + (center - blur) * (0.35 + 0.45 * amp), 0.0, 1.0), 1.0);\n"
        "        return;\n"
        "    }\n"
        "    float lC = luma(center);\n"
        "    vec3 n = texture(uTex, vUv + vec2(0.0, pc.uTexel.y)).rgb;\n"
        "    vec3 s = texture(uTex, vUv - vec2(0.0, pc.uTexel.y)).rgb;\n"
        "    vec3 e = texture(uTex, vUv + vec2(pc.uTexel.x, 0.0)).rgb;\n"
        "    vec3 w = texture(uTex, vUv - vec2(pc.uTexel.x, 0.0)).rgb;\n"
        "    float lN = luma(n); float lS = luma(s);\n"
        "    float lE = luma(e); float lW = luma(w);\n"
        "    float lMin = min(lC, min(min(lN, lS), min(lE, lW)));\n"
        "    float lMax = max(lC, max(max(lN, lS), max(lE, lW)));\n"
        "    if (lMax - lMin < 0.08) {\n"
        "        fragColor = vec4(center, 1.0);\n"
        "        return;\n"
        "    }\n"
        "    vec2 dir = vec2(-((lN + lS) - (lE + lW)), (lE + lW) - (lN + lS));\n"
        "    float dirMin = min(abs(dir.x), abs(dir.y));\n"
        "    float reduce = max((lN + lS + lE + lW) * 0.03125, 1.0 / 128.0);\n"
        "    float rcpMin = 1.0 / (dirMin + reduce);\n"
        "    dir = clamp(dir * rcpMin, vec2(-8.0), vec2(8.0)) * pc.uTexel;\n"
        "    vec3 rgbA = 0.5 * (texture(uTex, vUv + dir * (1.0 / 3.0 - 0.5)).rgb +\n"
        "                       texture(uTex, vUv + dir * (2.0 / 3.0 - 0.5)).rgb);\n"
        "    vec3 rgbB = rgbA * 0.5 + 0.25 * (texture(uTex, vUv + dir * -0.5).rgb +\n"
        "                                     texture(uTex, vUv + dir * 0.5).rgb);\n"
        "    float lB = luma(rgbB);\n"
        "    fragColor = vec4((lB < lMin || lB > lMax) ? rgbA : rgbB, 1.0);\n"
        "}\n";
    std::vector<uint32_t> vsSpirv, fsSpirv;
    if (!CompileGlslToSpirv(vertexSrc, EShLangVertex, vsSpirv) ||
        !CompileGlslToSpirv(fragmentSrc, EShLangFragment, fsSpirv)) {
        SPDLOG_ERROR("[Vulkan beta] Shader do pos-filtro nao compilou; FXAA/upscale sem efeito.");
        mPostFilterFailed = true;
        return false;
    }
    VkShaderModuleCreateInfo vsInfo{};
    vsInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    vsInfo.codeSize = vsSpirv.size() * 4;
    vsInfo.pCode = vsSpirv.data();
    VkShaderModuleCreateInfo fsInfo{};
    fsInfo.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    fsInfo.codeSize = fsSpirv.size() * 4;
    fsInfo.pCode = fsSpirv.data();
    if (vkCreateShaderModule(mDevice, &vsInfo, nullptr, &mPostVertexModule) != VK_SUCCESS ||
        vkCreateShaderModule(mDevice, &fsInfo, nullptr, &mPostFragmentModule) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateShaderModule(pos-filtro) falhou.");
        mPostFilterFailed = true;
        return false;
    }
    VkPushConstantRange pushRange{};
    pushRange.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
    pushRange.offset = 0;
    pushRange.size = 16;
    VkPipelineLayoutCreateInfo layoutInfo{};
    layoutInfo.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    layoutInfo.setLayoutCount = 1;
    layoutInfo.pSetLayouts = &mDescriptorLayout; // mesmo layout de 6 samplers
    layoutInfo.pushConstantRangeCount = 1;
    layoutInfo.pPushConstantRanges = &pushRange;
    if (vkCreatePipelineLayout(mDevice, &layoutInfo, nullptr, &mPostPipelineLayout) != VK_SUCCESS) {
        mPostFilterFailed = true;
        return false;
    }
    VkRenderPass postPass = GetOrCreatePostRenderPass();
    if (postPass == VK_NULL_HANDLE) {
        mPostFilterFailed = true;
        return false;
    }
    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[0].module = mPostVertexModule;
    stages[0].pName = "main";
    stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    stages[1].module = mPostFragmentModule;
    stages[1].pName = "main";
    VkPipelineVertexInputStateCreateInfo vertexInput{};
    vertexInput.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;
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
    rasterizer.cullMode = VK_CULL_MODE_NONE;
    rasterizer.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
    rasterizer.lineWidth = 1.0f;
    VkPipelineMultisampleStateCreateInfo multisample{};
    multisample.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
    multisample.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
    VkPipelineDepthStencilStateCreateInfo depthStencil{};
    depthStencil.sType = VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO;
    VkPipelineColorBlendAttachmentState blendAttachment{};
    blendAttachment.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                                     VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo colorBlend{};
    colorBlend.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
    colorBlend.attachmentCount = 1;
    colorBlend.pAttachments = &blendAttachment;
    VkDynamicState dynamicStates[] = { VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR };
    VkPipelineDynamicStateCreateInfo dynamicState{};
    dynamicState.sType = VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO;
    dynamicState.dynamicStateCount = 2;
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
    info.layout = mPostPipelineLayout;
    info.renderPass = postPass;
    info.subpass = 0;
    if (vkCreateGraphicsPipelines(mDevice, mPipelineCache, 1, &info, nullptr, &mPostPipeline) != VK_SUCCESS) {
        SPDLOG_ERROR("[Vulkan beta] vkCreateGraphicsPipelines(pos-filtro) falhou.");
        mPostFilterFailed = true;
        return false;
    }
    mPipelineCacheDirty = true;
    return true;
}

void GfxRenderingAPIVulkan::ApplyPostFilter(int fbIdTarget, int fbIdSource, int mode) {
    // FXAA (1) / upscale nitido (2) na resolucao interna, mesmo passe do
    // OpenGL. Qualquer falha cai para blit simples (imagem apresentada,
    // filtro sem efeito) com log, nunca tela preta.
    if (mode <= 0 || fbIdTarget <= 0 || fbIdSource <= 0 || fbIdTarget >= (int)mFrameBuffers.size() ||
        fbIdSource >= (int)mFrameBuffers.size() || !mFrameActive || !mRecording) {
        return;
    }
    if (!EnsureDrawResources() || !EnsureFramebufferImages(fbIdTarget) || !EnsureFramebufferImages(fbIdSource)) {
        return;
    }
    FramebufferVulkan& dst = mFrameBuffers[fbIdTarget];
    FramebufferVulkan& src = mFrameBuffers[fbIdSource];
    if (!EnsurePostFilterPipeline() || dst.postFramebuffer == VK_NULL_HANDLE || dst.samples > 1) {
        LogStubOnce("pos-filtro indisponivel; apresentando sem FXAA/upscale");
        uint32_t srcW = 0, srcH = 0, dstW = 0, dstH = 0;
        TargetExtent(fbIdSource, srcW, srcH);
        TargetExtent(fbIdTarget, dstW, dstH);
        BlitColor(fbIdTarget, fbIdSource, 0, 0, (int)srcW, (int)srcH, 0, 0, (int)dstW, (int)dstH);
        return;
    }
    EndOpenPass();
    VkCommandBuffer cmd = mFrames[mCurrentFrame].commandBuffer;
    TransitionImage(cmd, src.colorImage, src.colorLayout, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_ASPECT_COLOR_BIT);
    TransitionImage(cmd, dst.colorImage, dst.colorLayout, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    VK_IMAGE_ASPECT_COLOR_BIT);

    FrameSync& frame = mFrames[mCurrentFrame];
    VkDescriptorSetAllocateInfo allocInfo{};
    allocInfo.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    allocInfo.descriptorPool = frame.descriptorPool;
    allocInfo.descriptorSetCount = 1;
    allocInfo.pSetLayouts = &mDescriptorLayout;
    VkDescriptorSet descriptorSet = VK_NULL_HANDLE;
    if (vkAllocateDescriptorSets(mDevice, &allocInfo, &descriptorSet) != VK_SUCCESS) {
        LogStubOnce("descriptor pool do frame esgotado no pos-filtro");
        uint32_t srcW = 0, srcH = 0, dstW = 0, dstH = 0;
        TargetExtent(fbIdSource, srcW, srcH);
        TargetExtent(fbIdTarget, dstW, dstH);
        BlitColor(fbIdTarget, fbIdSource, 0, 0, (int)srcW, (int)srcH, 0, 0, (int)dstW, (int)dstH);
        return;
    }
    VkDescriptorImageInfo imageInfos[6]{};
    VkWriteDescriptorSet writes[6]{};
    for (uint32_t i = 0; i < 6; i++) {
        imageInfos[i].sampler = i == 0 ? mLinearClampSampler : mDummyTexture.sampler;
        imageInfos[i].imageView = i == 0 ? src.colorView : mDummyTexture.view;
        imageInfos[i].imageLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = descriptorSet;
        writes[i].dstBinding = i;
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
        writes[i].pImageInfo = &imageInfos[i];
    }
    vkUpdateDescriptorSets(mDevice, 6, writes, 0, nullptr);

    VkClearValue clear{};
    clear.color = { { 0.0f, 0.0f, 0.0f, 1.0f } };
    VkRenderPassBeginInfo passInfo{};
    passInfo.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
    passInfo.renderPass = mRenderPassPost;
    passInfo.framebuffer = dst.postFramebuffer;
    passInfo.renderArea.extent = { dst.allocWidth, dst.allocHeight };
    passInfo.clearValueCount = 1;
    passInfo.pClearValues = &clear;
    vkCmdBeginRenderPass(cmd, &passInfo, VK_SUBPASS_CONTENTS_INLINE);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mPostPipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mPostPipelineLayout, 0, 1, &descriptorSet, 0,
                            nullptr);
    VkViewport viewport{};
    viewport.width = (float)dst.allocWidth;
    viewport.height = (float)dst.allocHeight;
    viewport.maxDepth = 1.0f;
    vkCmdSetViewport(cmd, 0, 1, &viewport);
    VkRect2D scissor{};
    scissor.extent = { dst.allocWidth, dst.allocHeight };
    vkCmdSetScissor(cmd, 0, 1, &scissor);
    struct PostPushConstants {
        float texelX;
        float texelY;
        int32_t mode;
        int32_t pad;
    } push{ 1.0f / (float)src.allocWidth, 1.0f / (float)src.allocHeight, mode, 0 };
    vkCmdPushConstants(cmd, mPostPipelineLayout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(push), &push);
    vkCmdDraw(cmd, 3, 1, 0, 0);
    vkCmdEndRenderPass(cmd);
    mPassJustCleared = false;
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
    // sRGB (fase 4): igual ao OpenGL/Metal, a conversao mora no shader
    // (srgb_mode do template) e os alvos sao UNORM (framebuffer RGBA8,
    // swapchain preferindo UNORM). Nada de formato *_SRGB escrevendo por
    // cima, que lavaria a imagem com conversao dupla.
    if (!mSrgbMode) {
        SPDLOG_INFO("[Vulkan beta] Modo sRGB ligado (conversao no shader, alvos UNORM).");
    }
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
