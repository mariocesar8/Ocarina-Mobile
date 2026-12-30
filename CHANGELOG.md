# Changelog

## 0.1.0-beta — primeira beta (2026-12-30)

Saímos da alpha. Esta é a primeira beta do Ocarina Mobile (a 1.0 fica para a
primeira versão oficial). Build de teste: ainda não é lançamento.

### Novidades

- **Interface**: launcher adaptativo que cabe na tela toda sem rolar, grade
  reorganizada, Arquivos do jogo e Texturas/Mods juntos numa aba só, chave
  única de mods, Configurações sem voltar ao topo ao mudar uma opção.
- **Preparação/extração na tela inicial**: botão "Preparar arquivos do jogo",
  barrinha de progresso na tela inicial e em segundo plano com notificação;
  INICIAR JOGO só libera com tudo pronto. A tela antiga de extração não
  aparece mais no fluxo normal.
- **Controles touch**: câmera por arrastar corrigida (retângulo grande até o
  canto direito, sensibilidade de verdade), botão da Navi no lugar da
  ocarina, opacidade até 10%, engrenagem some com controle físico.
- **Controle físico**: mapeamento próprio (analógico direito só câmera, itens
  no D-pad, L3/R3 travam a mira, X = espada, Y = ação), Start+Select abre o
  menuzinho de configurações, tela de configurações do controle no launcher
  e no jogo.
- **Jogabilidade**: pular cutscenes/diálogos, texto rápido, segurar a espada
  acelera diálogos, vida dos inimigos, equipamento rápido, correr mais
  rápido, minimapa e hacks desligados por padrão.
- **Autosave** silencioso a cada 1 minuto, no próprio arquivo em jogo e ao
  sair. Entrar no jogo continua normal: intro e seleção de arquivo.
- **Gráficos**: resolução interna de 50% a 200% mostrando a resolução real,
  anti-aliasing Off/FXAA/MSAA 2x/MSAA 4x, upscale nítido (experimental),
  proporção 4:3 / 16:9 / Esticar, FPS Original/30/60/90/120.
- **Distância de renderização**: Kokiri aparecem de longe já em 2x e menos
  slowdown na zona estendida.
- **Painel de desempenho**: FPS, tempo de quadro e velocidade do jogo em %
  (100% = normal), para enxergar slowdown.
- **Vulkan MUITO EXPERIMENTAL**: backend completo (fases 1–5) com fallback
  automático para OpenGL ES em caso de falha. OpenGL ES continua o padrão
  estável. A Vulkan ainda não foi validada em aparelho.

### Avisos honestos

- Sem ROM incluída: cada pessoa fornece seus próprios arquivos de jogo.
- Compilado não é testado: esta beta precisa do teste em aparelho real.
