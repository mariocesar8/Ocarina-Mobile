// Ocarina Mobile — backend Vulkan (BETA) do Fast3D.
//
// Fase 5: endurecimento — probe antes de escolher o backend (aparelho/driver
// sem Vulkan cai para OpenGL ES com log, nunca tela preta), trial com janela
// SDL + surface + swapchain reais antes de comprometer (falha = fallback
// OpenGL ES na mesma abertura), shutdown ordenado antes de destruir a janela
// SDL, ciclo de vida Android revisado (pausar/voltar/girar/fechar/reabrir).
// Fase 4: framebuffer interno próprio (imagem de cor RGBA8 + depth, MSAA
// 2x/4x com resolve attachment), apresentação do jogo via ImGui::Image
// (letterbox/esticar da Gui, como no OpenGL), resolução interna real
// (framebuffer no tamanho pedido pelo interpreter), CopyFramebuffer,
// ReadFramebufferToCPU, GetPixelDepth, SelectTextureFb, pós-filtro
// FXAA/upscale nítido, present mode conforme VSync/refresh/limitador.
// Fases 1-3: opção beta no launcher, seleção/fallback, swapchain + present,
// ciclo de vida Android, ImGui Vulkan, shaders SPIR-V (prism + conversor
// GLSL 450 + glslang embutido, cache em disco), pipelines, texturas.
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

// Fase 5: probe de suporte Vulkan SEM SDL e SEM janela (pode rodar no
// construtor do Fast3dWindow, antes de registrar o backend como disponível).
// Cria instance com as extensões de surface da plataforma, enumera devices,
// exige fila gráfica + VK_KHR_swapchain + formato de depth e cria um logical
// device de verdade no candidato escolhido; depois destrói tudo. Se retornar
// false, o backend nem é oferecido e a seleção cai para OpenGL ES com log do
// motivo (nunca tela preta em aparelho sem Vulkan). Resultado em cache por
// processo; só é chamado quando o launcher escolheu Vulkan (custo zero no
// caminho OpenGL ES padrão).
bool VulkanProbe();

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

// Framebuffer interno (fase 4). O id 0 é a tela (swapchain) e não tem
// imagens próprias; ids > 0 têm imagem de cor amostrável (RGBA8 UNORM,
// como o GL_RGB8 do OpenGL/Metal BGRA8Unorm), imagem MSAA + resolve nela
// quando samples > 1, e depth no mesmo sample count. Conteúdo de cor e
// depth é preservado entre passes/frames (loadOp LOAD), como no GL/Metal:
// quem limpa é ClearFramebuffer explícito do interpreter.
struct FramebufferVulkan {
    uint32_t width = 1;  // pedido pelo interpreter
    uint32_t height = 1;
    uint32_t allocWidth = 0; // tamanho real das imagens (limitado pelo device)
    uint32_t allocHeight = 0;
    uint32_t msaaLevel = 1; // pedido pelo interpreter
    uint32_t samples = 1;   // efetivo (limitado pelo device)
    bool invertY = false;   // semântica GL; aqui a imagem é sempre topo-primeiro (Metal)
    bool hasDepthBuffer = false;
    bool renderTarget = false;
    bool canExtractDepth = false;

    VkImage colorImage = VK_NULL_HANDLE; // amostrável/resolvida
    VkDeviceMemory colorMemory = VK_NULL_HANDLE;
    VkImageView colorView = VK_NULL_HANDLE;
    VkImageLayout colorLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    VkImage msaaImage = VK_NULL_HANDLE; // só samples > 1
    VkDeviceMemory msaaMemory = VK_NULL_HANDLE;
    VkImageView msaaView = VK_NULL_HANDLE;
    VkImageLayout msaaLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    VkImage depthImage = VK_NULL_HANDLE;
    VkDeviceMemory depthMemory = VK_NULL_HANDLE;
    VkImageView depthView = VK_NULL_HANDLE;
    VkImageLayout depthLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    VkFramebuffer framebuffer = VK_NULL_HANDLE;     // passe do jogo (cor+depth[+resolve])
    VkFramebuffer postFramebuffer = VK_NULL_HANDLE; // passe do pós-filtro (só cor)
    bool imagesValid = false;
    bool createFailed = false; // não tentar recriar a cada frame com os mesmos parâmetros

    // Descriptor do ImGui (GetFramebufferTextureId), criado sob demanda;
    // a view guardada detecta recriação da imagem (descriptor velho aposenta).
    VkDescriptorSet imguiDescriptor = VK_NULL_HANDLE;
    VkImageView imguiDescriptorView = VK_NULL_HANDLE;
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

    // Fase 5 (trial): chamado pelo Fast3dWindow ANTES de comprometer com o
    // backend Vulkan. Cria a janela SDL com SDL_WINDOW_VULKAN, o núcleo
    // Vulkan inteiro (instance/surface/device/swapchain/render pass/sync/
    // recursos de desenho) e valida o ImGui Vulkan num contexto
    // descartável (o init real, no Gui::Init, já não tem fallback). Se
    // qualquer passo falhar, limpa tudo, destrói a
    // janela e retorna false — quem chama cai para OpenGL ES na mesma
    // abertura. Se passar, a janela fica guardada (GetWindow) para o
    // gfx_sdl2 reusar em vez de criar outra.
    bool VulkanTrialInit(const char* gameName, uint32_t width, uint32_t height, int32_t posX, int32_t posY,
                         bool startFullScreen = true);
    SDL_Window* GetWindow() const {
        return mWindow;
    }

    // Chamado pela fiação do Gui (mesmo padrão do MetalInit), depois que a
    // janela SDL com SDL_WINDOW_VULKAN já existe. Com o trial da fase 5 o
    // núcleo já está pronto e aqui só entra o ImGui Vulkan (+ event watch);
    // sem trial, cria o núcleo também. Retorna false (com log) se falhar —
    // nesse ponto não há fallback na mesma abertura, então a fiação volta a
    // opção para OpenGL ES na próxima abertura.
    bool VulkanInit(SDL_Window* window);
    bool IsInitialized() const {
        return mDevice != VK_NULL_HANDLE;
    }

    // Fase 5: shutdown completo chamado pelo gfx_sdl2::Destroy ANTES de
    // SDL_DestroyWindow/SDL_Quit (surface/swapchain/device morrem com a
    // janela ainda viva, na ordem da spec; o destrutor depois é no-op).
    void ShutdownForWindowDestroy();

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
    void ApplyPostFilter(int fbIdTarget, int fbIdSource, int mode) override;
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

    // Objetos GPU aposentados (textura/framebuffer substituído, descriptor
    // do ImGui): destruídos quando os frames que podem referenciá-los já
    // terminaram (serial + kFramesInFlight <= serial corrente).
    struct Retired {
        uint64_t serial = 0;
        std::vector<std::pair<VkImage, VkDeviceMemory>> images;
        std::vector<VkImageView> views;
        std::vector<VkFramebuffer> framebuffers;
        VkDescriptorSet imguiDescriptor = VK_NULL_HANDLE;
    };

    struct PipelineKey {
        const ShaderProgramVulkan* shader;
        bool depthTest;
        bool depthMask;
        bool decal;
        bool useAlpha;
        uint32_t samples;     // MSAA do alvo (fase 4)
        VkFormat colorFormat; // swapchain ou RGBA8 do framebuffer interno
        bool operator<(const PipelineKey& other) const {
            if (shader != other.shader) return shader < other.shader;
            if (depthTest != other.depthTest) return depthTest < other.depthTest;
            if (depthMask != other.depthMask) return depthMask < other.depthMask;
            if (decal != other.decal) return decal < other.decal;
            if (useAlpha != other.useAlpha) return useAlpha < other.useAlpha;
            if (samples != other.samples) return samples < other.samples;
            return colorFormat < other.colorFormat;
        }
    };

    void LogStubOnce(const char* what);
    bool QueryVsyncEnabled() const;
    int QueryTargetFps() const;
    uint32_t QueryRefreshRate() const;
    VkSurfaceFormatKHR ChooseSurfaceFormat(const std::vector<VkSurfaceFormatKHR>& formats) const;
    VkPresentModeKHR ChoosePresentMode(const std::vector<VkPresentModeKHR>& modes, bool vsync) const;
    bool CreateSurface();
    // Núcleo sem ImGui: instance/surface/device/swapchain/render pass/sync/
    // recursos de desenho. É o que o trial da fase 5 valida antes de
    // comprometer; falha limpa tudo (ShutdownVulkan) e retorna false.
    bool VulkanInitCore(SDL_Window* window);
    bool CreateRenderPass(); // passes da swapchain (clear + load)
    VkRenderPass GetOrCreateFbRenderPass(uint32_t samples);
    VkRenderPass GetOrCreatePostRenderPass();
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
    bool CreateImage2D(uint32_t width, uint32_t height, VkFormat format, uint32_t samples,
                       VkImageUsageFlags usage, VkImage& image, VkDeviceMemory& memory, VkImageView& view);
    VkSampler GetOrCreateSampler(bool linearFilter, uint32_t cms, uint32_t cmt);
    bool UploadTextureImage(TextureVulkan& texture, const uint8_t* rgba, uint32_t width, uint32_t height);
    void RetireTextureImage(TextureVulkan& texture);
    void ProcessRetired(bool forceAll);
    std::string CacheDirectory();
    bool LoadShaderCache(uint64_t id0, uint32_t id1, std::vector<uint32_t>& vs, std::vector<uint32_t>& fs);
    void SaveShaderCache(uint64_t id0, uint32_t id1, const std::vector<uint32_t>& vs,
                         const std::vector<uint32_t>& fs);
    void RemoveShaderCache(uint64_t id0, uint32_t id1);
    // Frame adquirido mas nao submetido/apresentado (erro de begin/end/submit
    // ou surface perdida no meio do frame): consome o semaforo de acquire com
    // um submit vazio e, se pedido, apresenta a imagem. Sem isto o semaforo
    // fica sinalizado e o proximo acquire com ele e invalido.
    void AbortCurrentFrame(bool presentImage);
    void LoadPipelineCache();
    void SavePipelineCache();
    VkPipeline GetOrCreatePipeline(const PipelineKey& key);
    // Converte retângulo em coordenadas do alvo lógico (origem inferior,
    // estilo GL, como o interpreter entrega) para o alvo Vulkan (origem
    // superior). Framebuffer interno: 1:1 no tamanho dele (resolução
    // interna real; letterbox/esticar é da Gui ao apresentar). Tela (fb 0):
    // escala das dimensões da janela para a swapchain.
    void TransformRect(int x, int y, int width, int height, float& outX, float& outY, float& outW,
                       float& outH) const;
    void TargetExtent(int fbId, uint32_t& width, uint32_t& height) const;

    // Fase 4: framebuffers, passes preguiçosos por alvo, blits e readbacks.
    // Um único command buffer por frame; o render pass do alvo corrente só
    // abre quando algo desenha/limpa nele, e fecha antes de qualquer
    // barreira/blit/readback (barreira fora de render pass, como manda a
    // spec). Layouts são rastreados por imagem e só mudam quando a
    // barreira é gravada num command buffer que será submetido.
    bool EnsureFramebufferImages(int fbId);
    void RetireFramebufferImages(FramebufferVulkan& fb);
    void DestroyFramebufferImagesNow(FramebufferVulkan& fb);
    bool EnsurePassOpen(int fbId);
    void EndOpenPass();
    void TransitionImage(VkCommandBuffer cmd, VkImage image, VkImageLayout& layout, VkImageLayout newLayout,
                         VkImageAspectFlags aspect);
    // Blit de cor entre alvos (fb>0 amostrável/resolvido ou fb 0 swapchain),
    // retângulos em pixels de origem superior. Fecha o passe aberto.
    bool BlitColor(int dstFb, int srcFb, int srcX0, int srcY0, int srcX1, int srcY1, int dstX0, int dstY0,
                   int dstX1, int dstY1);
    // Submete o segmento gravado até aqui e espera (readback síncrono no
    // meio do frame, como o glReadPixels do GL), depois volta a gravar no
    // mesmo command buffer. Sem frame ativo, não faz nada.
    bool SubmitCurrentSegmentAndWait();
    // Copia uma região de imagem para staging legível pela CPU e devolve o
    // ponteiro mapeado (válido até o próximo readback). Layout final da
    // imagem = layout inicial (transição de ida e volta no mesmo submit).
    const uint8_t* ReadbackImage(VkImage image, VkImageLayout layout, VkImageAspectFlags aspect, int x, int y,
                                 uint32_t width, uint32_t height, uint32_t bytesPerPixel);
    bool EnsureReadbackBuffer(VkDeviceSize size);
    bool EnsurePostFilterPipeline();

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
    bool mDepthTransferSrc = false; // formato de depth aceita TRANSFER_SRC (readback)
    bool mSwapchainDegraded = false; // retry simples: FIFO + minImageCount + so COLOR_ATTACHMENT
    uint32_t mMsaaCeiling = 8; // teto aprendido: MSAA que falhou nao e tentado de novo
    uint32_t mMaxSamples = 1; // color+depth framebuffer sample counts do device

    VkSwapchainKHR mSwapchain = VK_NULL_HANDLE;
    VkFormat mSwapchainFormat = VK_FORMAT_UNDEFINED;
    VkImageUsageFlags mSwapchainUsage = 0; // transfer so se a surface suportar
    VkFormat mDepthFormat = VK_FORMAT_UNDEFINED;
    VkExtent2D mSwapchainExtent = { 0, 0 };
    std::vector<VkImage> mSwapchainImages;
    std::vector<VkImageView> mSwapchainViews;
    std::vector<VkImageLayout> mSwapchainLayouts; // por imagem
    std::vector<VkImage> mDepthImages;            // um por imagem da swapchain
    std::vector<VkDeviceMemory> mDepthMemories;
    std::vector<VkImageView> mDepthViews;
    std::vector<VkImageLayout> mDepthLayouts;
    std::vector<VkFramebuffer> mSwapchainFramebuffers;
    std::vector<VkSemaphore> mRenderFinished; // um por imagem
    std::vector<VkFence> mImagesInFlight;     // fence do slot usando a imagem (ou null)
    VkRenderPass mRenderPass = VK_NULL_HANDLE;           // swapchain, clear (ImGui nasce aqui)
    VkRenderPass mRenderPassSwapchainLoad = VK_NULL_HANDLE; // swapchain, load (reentrada)
    std::map<uint32_t, VkRenderPass> mFbRenderPasses;    // por sample count
    VkRenderPass mRenderPassPost = VK_NULL_HANDLE;       // pós-filtro (só cor)
    VkCommandPool mCommandPool = VK_NULL_HANDLE;
    FrameSync mFrames[kFramesInFlight];
    uint32_t mCurrentFrame = 0;
    uint32_t mCurrentImage = 0;
    uint32_t mLastPresentedImage = 0;
    bool mFrameActive = false;   // imagem adquirida, ainda não apresentada/abortada
    bool mRecording = false;     // command buffer do frame em gravação
    int mOpenPassFb = -1;        // passe aberto no command buffer (-1 nenhum, 0 tela)
    bool mPassJustCleared = false; // passe da tela aberto com loadOp CLEAR
    bool mSwapchainTouched = false; // algo escreveu na swapchain neste frame
    bool mSwapchainContentValid = false; // reentrada deve ser load, não clear
    bool mAcquireConsumed = false; // semáforo de acquire já esperado por um submit
    bool mSwapchainDirty = true; // recriar no próximo StartFrame
    bool mSwapchainExtentZero = false; // última falha foi extent 0 transitório (não é erro do device)
    uint32_t mNextSwapchainRetryFrame = 0; // backoff após falha dura (evita log/retentativa todo frame)
    bool mSurfaceValid = false;
    bool mInBackground = false;
    bool mVsyncEnabled = true; // último present mode aplicado
    VkPresentModeKHR mPresentMode = VK_PRESENT_MODE_FIFO_KHR;
    uint32_t mRefreshRate = 60; // cache; relido na recriação da swapchain
    int mLastTargetFps = -1;    // para detectar mudança de alvo sem consultar a surface todo frame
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
    int mFbTextureId = -1; // SelectTextureFb: framebuffer amostrado no slot 0
    VkSampler mFbTextureSampler = VK_NULL_HANDLE;
    TextureVulkan mDummyTexture;
    std::map<uint32_t, VkSampler> mSamplerCache; // chave: linear|cms|cmt|filterMode
    VkSampler mLinearClampSampler = VK_NULL_HANDLE; // apresentação/pós-filtro (sempre linear)
    std::vector<Retired> mRetired;
    bool mUseAlpha = false;
    float mCurrentNoiseScale = 0.0f;
    // Viewport/scissor pendentes (coordenadas lógicas do interpreter).
    int mViewport[4] = { 0, 0, 0, 0 };
    int mScissor[4] = { 0, 0, 0, 0 };
    std::string mCacheDir; // resolvido sob demanda; vazio = sem cache

    // Fase 4: pós-filtro e staging de readback.
    VkPipelineLayout mPostPipelineLayout = VK_NULL_HANDLE;
    VkPipeline mPostPipeline = VK_NULL_HANDLE;
    VkShaderModule mPostVertexModule = VK_NULL_HANDLE;
    VkShaderModule mPostFragmentModule = VK_NULL_HANDLE;
    bool mPostFilterFailed = false;
    VkBuffer mReadbackBuffer = VK_NULL_HANDLE;
    VkDeviceMemory mReadbackMemory = VK_NULL_HANDLE;
    VkDeviceSize mReadbackSize = 0;
    void* mReadbackMapped = nullptr;

    std::vector<FramebufferVulkan> mFrameBuffers;
    int mCurrentFrameBuffer = 0;
    FilteringMode mCurrentFilterMode = FILTER_THREE_POINT;
    bool mStubLogged = false;
};

} // namespace Fast
#endif // ENABLE_VULKAN
