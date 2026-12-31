# Ocarina Mobile — backend Vulkan (MUITO EXPERIMENTAL)

OpenGL ES é o padrão estável. A Vulkan é uma opção no launcher
(Configurações > Gráficos), vale na próxima abertura do jogo e tem fallback
automático para OpenGL ES. Estado detalhado das fases 1–5:
`PLANO-VULKAN.md` (fora do repo, na pasta de trabalho do projeto).

## Como compilar com Vulkan (só quando autorizado)

No build atual ela vem **ligada junto** com o OpenGL ES no mesmo APK
(`ocarinaVulkan=ON` por padrão no Gradle); a escolha é no launcher e o
OpenGL ES continua o padrão estável.

GitHub Actions (caminho normal):

1. Aba **Actions** > workflow **Android Debug APK (sem segredos)**.
2. **Run workflow** > marcar a opção **vulkan** > **Run workflow**.
3. O artefato sai como **ocarina-debug-apk-vulkan**
   (`ocarina-mobile-debug-<n>-vulkan.apk`).

Isso passa `-PocarinaVulkan=ON` ao Gradle, que vira
`-DOCARINA_ENABLE_VULKAN=ON` nos arguments do CMake (debug e release).
Localmente, o equivalente é:

```sh
cd Android && ./gradlew assembleDebug -PocarinaVulkan=ON
# ou direto no CMake: -DOCARINA_ENABLE_VULKAN=ON
```

O log do configure do CMake mostra `Vulkan beta LIGADA` ou `desligada`.
Sem a flag, nenhuma chamada Vulkan entra no build (backend vazio, sem
glslang, sem linkar libvulkan) e escolher Vulkan no launcher cai para
OpenGL ES com log.

## Fallback (fase 5)

Nunca tela preta silenciosa por aparelho/driver sem Vulkan:

1. **Probe** (antes de escolher o backend, só se Vulkan foi escolhida no
   launcher): instance com extensões de surface, device com fila gráfica +
   `VK_KHR_swapchain` + formato de depth e logical device real. Reprovou =
   backend nem é oferecido, OpenGL ES assume, motivo no log.
2. **Trial** (antes de comprometer): janela SDL `SDL_WINDOW_VULKAN` em
   fullscreen (como o GL, estilo final antes da surface), com retry
   bombeando eventos para surface transitória, surface/device/swapchain
   (com segunda tentativa simples FIFO/sem transfer se o driver recusar),
   framebuffer interno MSAA, primeiro frame adquirido/apresentado e o
   ImGui Vulkan (init + fonte num contexto descartável). Falha dura =
   OpenGL ES na mesma abertura, sem apagar a escolha do launcher. Cada
   etapa vai para `vulkan_status.txt`, incluído no exportar log.
3. **Falha tardia** (depois do trial, último recurso): sem fallback na
   mesma abertura; a opção volta para OpenGL ES na próxima, sem loop de
   tela preta, com erro claro no log.
4. **Runtime**: surface perdida/out-of-date recria swapchain (e surface)
   ao voltar do background/rotação; nada é apresentado em background.

O manifesto declara `android.hardware.vulkan.version` 1.0 (0x400000) com
`required=false`: aparelho sem Vulkan instala e roda em OpenGL ES.

## Primeiro teste no aparelho (checklist)

- [ ] Build OFF: jogo abre em OpenGL ES como antes; escolher Vulkan no
      launcher cai para OpenGL ES com log (sem tela preta).
- [ ] Build ON + OpenGL ES no launcher: idêntico ao estável.
- [ ] Build ON + Vulkan: log `Probe ok` e `Device pronto`; jogo renderiza;
      menus/controles touch por cima.
- [ ] Pausar (home) e voltar; girar a tela; minimizar e reabrir; fechar e
      abrir de novo; trocar a API no launcher e reabrir.
- [ ] Resolução interna 50%/200%, MSAA 2x/4x, FXAA (upscale removido na beta 0.2), VSync on/off,
      FPS 30/60/90/120.
- [ ] Aparelho sem Vulkan (se houver): fallback OpenGL ES com log.
