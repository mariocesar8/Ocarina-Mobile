# Changelog

## 1.0.0 — primeira versão oficial (2026-12-30)

Saímos da beta: esta é a primeira versão oficial do Ocarina Mobile,
por César Davi, com apoio de Muse, GPT e Gemini, baseada no
Ship of Harkinian.

### O que tem nesta versão

- **Slowdown da Vila dos Kokiri corrigido**: a distância de
  renderização 2x não era 2x para todo mundo — ator de alcance curto
  ganhava até 7 vezes o alcance e a vila inteira ligava de uma vez.
  Agora o alcance é proporcional de verdade, NPC longe atualiza
  espaçado sem congelar e a decoração distante não religa todas as
  luzes por ator. Os Kokiri continuam aparecendo de longe em 2x.
  Desenhar a vila inteira de longe com muitos mods/texturas HD ainda
  tem custo real: a prova é a velocidade % no painel, no aparelho.
- **Tela cheia em tudo**: tela inicial, Configurações e jogo sem a
  barra de notificações (horário, Wi-Fi) e sem a barra de navegação.
  Arrastar da borda mostra as barras por instantes e elas somem
  sozinhas. Telas do próprio Android (permissão, seletor de arquivo)
  podem mostrar as barras enquanto estão abertas.
- **Vulkan e OpenGL juntos no mesmo aplicativo**: um aplicativo só,
  sem versão separada. A escolha é nas Configurações → Gráficos:
  OpenGL ES é o padrão estável e a Vulkan é MUITO EXPERIMENTAL — se
  ela falhar no aparelho, o jogo volta sozinho para o OpenGL ES, sem
  tela preta.
- **Música ambiente original embutida**: toca só no menu do
  launcher, em loop com fade no final e ao reiniciar, bem baixinha
  (15% do volume original, fixo). Em Configurações → Volume tem só o
  interruptor para ligar e desligar. Pausa ao iniciar o jogo e
  retoma ao voltar.
- **Assinatura própria**: o aplicativo é assinado com a chave do
  César, então as próximas atualizações instalam por cima, sem
  desinstalar. Quem vem da beta precisa desinstalar uma última vez
  (a assinatura mudou): exporte o backup em Arquivos do jogo →
  Saves antes, instale a 1.0 e importe o backup se precisar.
- **Backup dos saves**: em Arquivos do jogo, exportar e importar os
  saves em um arquivo ZIP, com confirmação e cópia de segurança
  automática antes de importar.
- **Câmera normal**: arrastar para baixo olha para baixo, no toque e
  no controle físico, com a opção de inverter desligada. Ligar o
  inverter inverte de verdade.
- **Interface adaptativa**: a tela inicial cabe inteira na tela do
  aparelho, sem rolar e sem cortar, em celular e tablet, com o
  mesmo desenho Liquid Glass.
- E tudo que já estava aprovado continua igual: controles touch e
  físicos, FPS até 120, mods/texturas, autosave a cada 1 minuto,
  pular cutscenes, segurar para acelerar diálogos e painel de
  desempenho com a velocidade do jogo em %.

### Avisos honestos

- Sem ROM incluída: cada pessoa fornece seus próprios arquivos de jogo.
- A Vulkan é muito experimental e só o teste em aparelho confirma
  como ela se comporta em cada celular; o OpenGL ES continua o
  padrão estável.

## 0.2.0-beta — segunda beta (2026-12-30)

Correções a partir do teste da beta 0.1 no aparelho (Galaxy S20 FE).
Build de teste: ainda não é lançamento.

### Correções e mudanças

- **Interface adaptativa de verdade**: a escala agora é pela altura
  disponível da janela e vale para tudo (texto, botões, cartões e
  espaçamentos), na tela inicial e nas Configurações. No S20 FE em
  paisagem a tela inicial cabe inteira sem rolar e sem cortar embaixo,
  com o mesmo desenho Liquid Glass, proporcional à tela.
- **Retângulo branco no topo dos cartões removido**: era a borda/realce
  do vidro crescendo sem limite em cartão alto (visto em Jogabilidade).
- **Upscale removido**: saiu a opção do launcher e o modo no motor.
  Anti-aliasing continua Off/FXAA/MSAA 2x/MSAA 4x; quem tinha o upscale
  ligado volta para desligado automaticamente.
- **Vídeo de fundo só ligado/desligado**: saiu a opção "em loop";
  ligado, o vídeo sempre repete.
- **Ordem das Configurações**: Gráficos (com VSync e painel de
  desempenho junto) → Controles → Jogabilidade → Volume → Exportar log
  por último.
- **Câmera e mira normais por padrão**: com "inverter" desligado,
  arrastar/analógico para baixo olha para baixo (antes era o contrário
  e só ligando o inverter normalizava), no touch e no controle físico,
  inclusive mirando em primeira pessoa/estilingue. Quem tinha o
  inverter ligado para compensar mantém a sensação, com o interruptor
  agora dizendo a verdade; ligar o inverter inverte de verdade.
- **Slowdown na Vila dos Kokiri com distância 2x/3x/5x**: corrigido um
  ciclo de nasce/morre das árvores/arbustos da zona estendida (a mãe
  renascia o filho a cada poucos quadros, com custo de CPU puro), além
  de cortes de trabalho por ator/quadro na decoração distante e no
  carregamento de texturas. Não é promessa de milagre: desenhar a vila
  inteira de longe, ainda mais com muitos mods/texturas HD, continua
  custando; o teste no aparelho (painel de velocidade % na vila em
  Original/2x/3x, com e sem mods) é quem confirma o ganho.
- **Mudar opção gráfica vale num toque só**: o motor lê a configuração
  uma vez, ao abrir; com o jogo vivo em segundo plano, tocar em
  Iniciar jogo trazia o jogo antigo (configuração velha na memória) e
  era preciso fechar e abrir de novo. Agora o jogo roda em processo
  próprio que encerra ao voltar ao launcher, e se a configuração
  gráfica mudou com o jogo aberto em segundo plano, o launcher
  reinicia o jogo sozinho no mesmo toque, já com o valor novo.
- **Exportar log encontra o log do motor**: o relatório agora inclui
  as últimas linhas do log real do motor
  (`logs/Ship of Harkinian.log`), sem caminhos pessoais, e mostra a
  distância de renderização junto das configurações.
- **Vulkan (MUITO EXPERIMENTAL), prontidão**: o caminho
  launcher → motor → build foi revisado e a tentativa de abertura
  agora valida janela, superfície, swapchain e a interface (ImGui)
  antes de valer; se qualquer parte falhar, cai para OpenGL ES na
  mesma abertura, sem tela preta, e a opção volta para OpenGL ES no
  launcher. Continua desligada no build padrão e ainda não foi
  compilada nem testada em aparelho: não é "Vulkan funcionando".

- **Backup dos saves em Arquivos do jogo**: novo cartão **Saves** com
  **Exportar saves** (ZIP com os 3 espaços e as opções gerais, no lugar
  que a pessoa escolher pelo seletor do Android) e **Importar saves**
  (confere se o ZIP é um backup válido antes de mexer em qualquer
  coisa, mostra o que será substituído, pede confirmação e guarda uma
  cópia automática dos saves atuais em `backups/` antes de importar).
  Nada é apagado sem confirmação e sem cópia.
- **Assinatura própria do APK**: o build passa a assinar com a chave
  própria do César quando os secrets dela estão cadastrados no GitHub
  (a chave nunca fica no repositório), inclusive no APK de teste —
  atualização instala por cima, sem desinstalar. Sem os secrets, o
  build de teste continua com a assinatura de depuração, como antes.
  A primeira versão com a chave nova exige desinstalar a beta 0.1 uma
  última vez (assinatura diferente); os saves ficam na pasta do jogo
  e o backup novo ajuda a levá-los.

### Avisos honestos

- Sem ROM incluída: cada pessoa fornece seus próprios arquivos de jogo.
- Compilado não é testado: esta beta precisa do teste em aparelho real.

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
