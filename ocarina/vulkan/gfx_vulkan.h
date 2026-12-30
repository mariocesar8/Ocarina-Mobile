// Ocarina Mobile — backend Vulkan (BETA) do Fast3D.
//
// Fase 3: shaders SPIR-V (templates prism do OpenGL convertidos para
// GLSL 450 + glslang embutido, com cache em disco), pipelines com cache por
// estado, texturas/descriptors e DrawTriangles com ring buffer. O jogo é
// desenhado direto na swapchain (framebuffer do jogo/MSAA/resolve/readback
// são a fase 4). Fases 1-2: opção beta no launcher, seleção/fallback,
// swapchain + clear + present, ciclo de vida Android, ImGui Vulkan.
// Ver PLANO-VULKAN.md. Sem compilação/teste no aparelho, nada aqui é
// declarado funcionando.
//
// Só compila com ENABLE_VULKAN definido (option OCARINA_ENABLE_VULKAN no
// CMake da raiz, desligada por padrão); OpenGL ES continua o padrão estável.
// Vive no repo principal (não no submódulo libultraship) para não virar um
// patch gigante; a fiação no submódulo é patches/libultraship-vulkan-beta.patch.
#ifdef ENABLE_VULKAN
#pragma once

#include "fast/backends/gfx_rendering_api.h"

#include <atomic>
#include <cstdint>
#include <map>
#include <memory>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#include <vulkan/vulkan.h>

struct SDL_Window;
struct ImDrawData;

namespace Fast {

// Espelha o padrão do Metal (ShaderProgramMetal + cast para ShaderProgram*).
struct ShaderProgramVulkan {
    uint64_t shaderId0 = 0;
    uint32_t shaderId1 = 0;
    uint8_t numInputs = 0;
    bool usedTextures[6] = {}; // tex0, tex1, mask0, mask1, blend0, blend1
    uint8_t numFloats = 4;     // stride do vértice em floats
    // Atributos na ordem do buffer: location fixa por semântica (conversor),
    // tamanho em floats (1..4); offset é cumulativo.
    struct Attrib {
        uint32_t location;
        uint8_t size;
    };
    std::vector<Attrib> attribs;
    std::vector<uint32_t> vertexSpirv;
    std::vector<uint32_t> fragmentSpirv;
    VkShaderModule vertexModule = VK_NULL_HANDLE;
    VkShaderModule fragmentModule = VK_NULL_HANDLE;
    bool failed = false; // geração/compilação falhou: draws são pulados, sem abort
};

struct FramebufferVulkan {
    uint32_t width = 1;
    uint32_t height = 1;
    uint32_t msaaLevel = 1;
    bool invertY = false;
    bool hasDepthBuffer = false;
    // Fase 4: VkImage/VkImageView de cor (+MSAA), depth, VkFramebuffer.
    // Na fase 3 todo framebuffer desenha direto na swapchain (escalado).
};

struct TextureVulkan {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    uint32_t width = 0;
    uint32_t height = 0;
    uint16_t filtering = FILTER_LINEAR; // flag lido pelo shader (nome invertido, como no GL)
    // Sampler corrente (estado por textura, como no GL/Metal).
    bool linearFilter = false;
    uint32_t cms = 0;
    uint32_t cmt = 0;
    VkSampler sampler = VK_NULL_HANDLE;
    // Descriptor do ImGui (GetTextureById), criado sob demanda.
    VkDescriptorSet imguiDescriptor = VK_NULL_HANDLE;
    // Upload recebido antes do device existir: aplicado no EnsureResources.
    std::vector<uint8_t> pendingPixels;
    uint32_t pendingWidth = 0;
    uint32_t pendingHeight = 0;
};

class GfxRenderingAPIVulkan final : public GfxRenderingAPI {
  public:
    GfxRenderingAPIVulkan() = default;
    ~GfxRenderingAPIVulkan() override;

    // Chamado pela fiação do Gui (mesmo padrão do MetalInit), depois que a
    // janela SDL com SDL_WINDOW_VULKAN já existe. Cria instance/surface/device,
    // swapchain, render pass e o ImGui Vulkan. Retorna false (com log) se o
    // aparelho não suportar Vulkan.
    bool VulkanInit(SDL_Window* window);
    bool IsInitialized() const {
        return mDevice != VK_NULL_HANDLE;
    }

    // Ciclo de vida Android (chamados pela fiação em gfx_sdl2.cpp a partir
    // dos eventos SDL_APP_*): ao ir para background a surface pode morrer
    // (ANativeWindow destruída), então swapchain e surface são destruídas
    // com vkDeviceWaitIdle e nada é apresentado; ao voltar, surface e
    // swapchain são recriadas. Instance/device/ImGui sobrevivem.
    void OnSurfaceLost();
    void OnSurfaceAvailable();

    // ImGui (padrão Metal: Gui chama métodos do backend). O backend é dono
    // do render pass; o descriptor pool é interno do imgui_impl_vulkan
    // (DescriptorPoolSize), destruído no Shutdown dele.
    void ImGuiNewFrame();
    void ImGuiRenderDrawData(ImDrawData* drawData);
    void ImGuiShutdown();

    const char* GetName() override;
    int GetMaxTextureSize() override;
    GfxClipParameters GetClipParameters() override;
    void UnloadShader(ShaderProgram* oldPrg) override;
    void LoadShader(ShaderProgram* newPrg) override;
    ShaderProgram* CreateAndLoadNewShader(uint64_t shaderId0, uint32_t shaderId1) override;
    ShaderProgram* LookupShader(uint64_t shaderId0, uint32_t shaderId1) override;
    void ShaderGetInfo(ShaderProgram* prg, uint8_t* numInputs, bool usedTextures[2]) override;
    uint32_t NewTexture() override;
    void SelectTexture(int tile, uint32_t textureId) override;
    void UploadTexture(const uint8_t* rgba32Buf, uint32_t width, uint32_t height) override;
    void SetSamplerParameters(int sampler, bool linear_filter, uint32_t cms, uint32_t cmt) override;
    void SetDepthTestAndMask(bool depth_test, bool z_upd) override;
    void SetZmodeDecal(bool decal) override;
    void SetViewport(int x, int y, int width, int height) override;
    void SetScissor(int x, int y, int width, int height) override;
    void SetUseAlpha(bool useAlpha) override;
    void DrawTriangles(float buf_vbo[], size_t buf_vbo_len, size_t buf_vbo_num_tris) override;
    void Init() override;
    void OnResize() override;
    void StartFrame() override;
    void EndFrame() override;
    void FinishRender() override;
    int CreateFramebuffer() override;
    void UpdateFramebufferParameters(int fb_id, uint32_t width, uint32_t height, uint32_t msaa_level,
                                     bool opengl_invertY, bool render_target, bool has_depth_buffer,
                                     bool can_extract_depth) override;
    void StartDrawToFramebuffer(int fbId, float noiseScale) override;
    void CopyFramebuffer(int fbDstId, int fbSrcId, int srcX0, int srcY0, int srcX1, int srcY1, int dstX0,
                         int dstY0, int dstX1, int dstY1) override;
    void ClearFramebuffer(bool color, bool depth) override;
    void ReadFramebufferToCPU(int fbId, uint32_t width, uint32_t height, uint16_t* rgba16Buf) override;
    void ResolveMSAAColorBuffer(int fbIdTarger, int fbIdSrc) override;
    std::unordered_map<std::pair<float, float>, uint16_t, hash_pair_ff>
    GetPixelDepth(int fb_id, const std::set<std::pair<float, float>>& coordinates) override;
    void* GetFramebufferTextureId(int fbId) override;
    void SelectTextureFb(int fbId) override;
    void DeleteTexture(uint32_t texId) override;
    void SetTextureFilter(FilteringMode mode) override;
    FilteringMode GetTextureFilter() override;
    void SetSrgbMode() override;
    ImTextureID GetTextureById(int id) override;

  private:
    // Frames em voo: 2 slots (command buffer + semáforo de acquire + fence +
    // descriptor pool + ring buffer de vértices). O semáforo de "render
    // terminou" é por imagem da swapchain, não por slot, para não reutilizar
    // semáforo ainda esperado pelo present.
    static constexpr uint32_t kFramesInFlight = 2;
    static constexpr VkDeviceSize kVertexRingSize = 16 * 1024 * 1024;
    struct FrameSync {
        VkCommandBuffer commandBuffer = VK_NULL_HANDLE;
        VkSemaphore imageAvailable = VK_NULL_HANDLE;
        VkFence inFlight = VK_NULL_HANDLE;
        VkDescriptorPool descriptorPool = VK_NULL_HANDLE;
        VkBuffer vertexBuffer = VK_NULL_HANDLE;
        VkDeviceMemory vertexMemory = VK_NULL_HANDLE;
        void* vertexMapped = nullptr;
        VkDeviceSize vertexOffset = 0;
    };

    // Objetos GPU aposentados (textura substituída/apagada, descriptor do
    // ImGui): destruídos quando os frames que podem referenciá-los já
    // terminaram (serial + kFramesInFlight <= serial corrente).
    struct Retired {
        uint64_t serial = 0;
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkImageView view = VK_NULL_HANDLE;
        VkDescriptorSet imguiDescriptor = VK_NULL_HANDLE;
    };

    struct PipelineKey {
        const ShaderProgramVulkan* shader;
        bool depthTest;
        bool depthMask;
        bool decal;
        bool useAlpha;
        bool operator<(const PipelineKey& other) const {
            if (shader != other.shader) return shader < other.shader;
            if (depthTest != other.depthTest) return depthTest < other.depthTest;
            if (depthMask != other.depthMask) return depthMask < other.depthMask;
            if (decal != other.decal) return decal < other.decal;
            return useAlpha < other.useAlpha;
        }
    };

    void LogStubOnce(const char* what);
    bool QueryVsyncEnabled() const;
    VkSurfaceFormatKHR ChooseSurfaceFormat(const std::vector<VkSurfaceFormatKHR>& formats) const;
    VkPresentModeKHR ChoosePresentMode(const std::vector<VkPresentModeKHR>& modes, bool vsync) const;
    bool CreateSurface();
    bool CreateRenderPass();
    bool CreateSwapchain();
    void DestroySwapchain();
    bool RecreateSwapchain();
    bool CreateCommandPoolAndBuffers();
    bool CreateSyncObjects();
    bool InitImGui();
    void ShutdownVulkan();

    // Fase 3: recursos de desenho (criados quando o device existe).
    bool EnsureDrawResources();
    uint32_t FindMemoryType(uint32_t typeBits, VkMemoryPropertyFlags properties) const;
    bool CreateBuffer(VkDeviceSize size, VkBufferUsageFlags usage, VkMemoryPropertyFlags properties,
                      VkBuffer& buffer, VkDeviceMemory& memory, void** mapped);
    VkSampler GetOrCreateSampler(bool linearFilter, uint32_t cms, uint32_t cmt);
    bool UploadTextureImage(TextureVulkan& texture, const uint8_t* rgba, uint32_t width, uint32_t height);
    void RetireTextureImage(TextureVulkan& texture);
    void ProcessRetired(bool forceAll);
    std::string CacheDirectory();
    bool LoadShaderCache(uint64_t id0, uint32_t id1, std::vector<uint32_t>& vs, std::vector<uint32_t>& fs);
    void SaveShaderCache(uint64_t id0, uint32_t id1, const std::vector<uint32_t>& vs,
                         const std::vector<uint32_t>& fs);
    void LoadPipelineCache();
    void SavePipelineCache();
    VkPipeline GetOrCreatePipeline(const PipelineKey& key);
    // Converte retângulo em coordenadas do alvo lógico (origem inferior,
    // estilo GL, como o interpreter entrega) para a swapchain (origem
    // superior), escalando o framebuffer lógico para caber com letterbox.
    void TransformRect(int x, int y, int width, int height, float& outX, float& outY, float& outW,
                       float& outH) const;

    SDL_Window* mWindow = nullptr;
    VkInstance mInstance = VK_NULL_HANDLE;
    VkSurfaceKHR mSurface = VK_NULL_HANDLE;
    VkPhysicalDevice mPhysicalDevice = VK_NULL_HANDLE;
    VkDevice mDevice = VK_NULL_HANDLE;
    VkQueue mGraphicsQueue = VK_NULL_HANDLE;
    uint32_t mGraphicsQueueFamily = UINT32_MAX;
    VkPhysicalDeviceProperties mDeviceProps{};
    VkPhysicalDeviceMemoryProperties mMemoryProps{};
    bool mMirrorClampSupported = false;

    VkSwapchainKHR mSwapchain = VK_NULL_HANDLE;
    VkFormat mSwapchainFormat = VK_FORMAT_UNDEFINED;
    VkFormat mDepthFormat = VK_FORMAT_UNDEFINED;
    VkExtent2D mSwapchainExtent = { 0, 0 };
    std::vector<VkImage> mSwapchainImages;
    std::vector<VkImageView> mSwapchainViews;
    std::vector<VkImage> mDepthImages; // um por imagem da swapchain
    std::vector<VkDeviceMemory> mDepthMemories;
    std::vector<VkImageView> mDepthViews;
    std::vector<VkFramebuffer> mSwapchainFramebuffers;
    std::vector<VkSemaphore> mRenderFinished; // um por imagem
    std::vector<VkFence> mImagesInFlight;     // fence do slot usando a imagem (ou null)
    VkRenderPass mRenderPass = VK_NULL_HANDLE;
    VkCommandPool mCommandPool = VK_NULL_HANDLE;
    FrameSync mFrames[kFramesInFlight];
    uint32_t mCurrentFrame = 0;
    uint32_t mCurrentImage = 0;
    bool mFrameActive = false;   // command buffer gravando com render pass aberto
    bool mSwapchainDirty = true; // recriar no próximo StartFrame
    bool mSurfaceValid = false;
    bool mInBackground = false;
    bool mVsyncEnabled = true; // último present mode aplicado
    uint32_t mMinImageCount = 2;
    uint64_t mFrameSerial = 0; // frames apresentados (para aposentadoria)
    uint32_t mFrameCount = 0;  // uniform frame_count do shader

    bool mImGuiInitialized = false;
    // Lifecycle via SDL_AddEventWatch: o watch roda na thread JNI ao
    // enfileirar o evento (com BLOCK_ON_PAUSE o pump só processa na volta),
    // então ele só grava nesta flag atômica; quem destrói/recria objetos
    // Vulkan é sempre a thread de render (StartFrame/HandleEvents).
    // 0 = foreground, 1 = background, 2 = voltou (recriar surface/swapchain).
    std::atomic<int> mLifecycleState{ 0 };
    bool mEventWatchRegistered = false;

    // Fase 3: desenho.
    bool mDrawResourcesReady = false;
    VkDescriptorSetLayout mDescriptorLayout = VK_NULL_HANDLE; // 6 combined samplers
    VkPipelineLayout mPipelineLayout = VK_NULL_HANDLE;        // layout + push constants
    VkPipelineCache mPipelineCache = VK_NULL_HANDLE;
    bool mPipelineCacheDirty = false;
    std::map<std::pair<uint64_t, uint32_t>, std::unique_ptr<ShaderProgramVulkan>> mShaderPool;
    ShaderProgramVulkan* mCurrentShader = nullptr;
    std::map<PipelineKey, VkPipeline> mPipelines;
    std::unordered_map<uint32_t, TextureVulkan> mTextures;
    uint32_t mNextTextureId = 1; // 0 é sentinela no nível superior
    uint32_t mCurrentTextureIds[6] = {}; // slots 0..5; 0 = dummy
    int mCurrentTile = 0;
    TextureVulkan mDummyTexture;
    std::map<uint32_t, VkSampler> mSamplerCache; // chave: linear|cms|cmt|filterMode
    std::vector<Retired> mRetired;
    bool mUseAlpha = false;
    float mCurrentNoiseScale = 0.0f;
    // Viewport/scissor pendentes (coordenadas lógicas do interpreter).
    int mViewport[4] = { 0, 0, 0, 0 };
    int mScissor[4] = { 0, 0, 0, 0 };
    bool mDrewGameThisFrame = false; // desenho direto: não limpar cor depois
    std::string mCacheDir;           // resolvido sob demanda; vazio = sem cache

    std::vector<FramebufferVulkan> mFrameBuffers;
    int mCurrentFrameBuffer = 0;
    FilteringMode mCurrentFilterMode = FILTER_THREE_POINT;
    bool mStubLogged = false;
};

} // namespace Fast
#endif // ENABLE_VULKAN
