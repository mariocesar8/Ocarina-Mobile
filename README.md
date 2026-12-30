<p align="center"><img src="docs/logo.svg" alt="Ocarina Mobile" width="220"></p>

# Ocarina Mobile — 0.1.0-beta

Uma experiência Android própria para jogar **The Legend of Zelda: Ocarina of Time** no celular, com interface feita para o Android, foco em desempenho, estabilidade e eficiência energética.

> **Estado do projeto: primeira beta (0.1).** Saímos da alpha; a 1.0 fica para a primeira versão oficial. A distribuição será por APK, sem Play Store. Ainda não há release pública publicada.

> Este port é totalmente baseado no Ship of Harkinian (SoH). É graças ao trabalho deles que consegui modificar o jogo, deixar ele com cara de Android — a cara que a gente estava precisando — e melhorar o desempenho também, algo de que gostei bastante.

**Ocarina Mobile** — por **César Davi**, com apoio de Muse, GPT e Gemini.

## O que é

O Ocarina Mobile não é só uma troca de nome: é um aplicativo Android com tela inicial própria, separada da tela de execução do jogo, construído sobre o motor de código aberto do [Ship of Harkinian](https://github.com/HarbourMasters/Shipwright) e otimizado para Android (veja Créditos e licenças). Todas as configurações essenciais são feitas no launcher, antes de iniciar o jogo — o usuário não precisa da interface interna do motor.

## Destaques da beta 0.1

- **Launcher próprio adaptativo** em modo horizontal, visual Liquid Glass temático, vídeo de fundo original "Uma noite em Hyrule" e grade de opções que cabe na tela toda sem rolar.
- **Preparação e extração na tela inicial**: barrinha de progresso no launcher, em segundo plano com notificação; INICIAR JOGO só libera com tudo pronto.
- **Arquivos do jogo e Texturas/Mods juntos**: abrir a pasta do jogo, selecionar/trocar/excluir ROM, várias ROMs escolhíveis e chave única que carrega tudo da pasta `mods`.
- **Desempenho**: motor compilado com otimização, modo de tela de 90/120 Hz, distância de renderização com Kokiri visíveis de longe e menos slowdown.
- **FPS configurável**: Original (20), 30, 60, 90 (experimental) e 120 (experimental) por interpolação — a simulação não é acelerada.
- **Gráficos no launcher**: resolução interna de 50% a 200% mostrando a resolução real, anti-aliasing Off/FXAA/MSAA 2x/MSAA 4x, upscale nítido (experimental), proporção 4:3 / 16:9 / Esticar e VSync.
- **API gráfica**: **OpenGL ES** é o padrão estável. **Vulkan (MUITO EXPERIMENTAL)** é opção no launcher, com retorno automático para OpenGL ES se algo falhar. A Vulkan ainda não foi validada em aparelho.
- **Controles touchscreen próprios**: botões só com símbolos, câmera arrastando num retângulo grande até o canto direito, editor de layout, transparência até 10% e botão da Navi.
- **Controle físico**: mapeamento próprio (analógico direito só câmera, itens no D-pad, L3/R3 travam a mira, X = espada, Y = ação), Start+Select abre as configurações e tela própria de ajustes do controle.
- **Jogabilidade**: pular cutscenes/diálogos, texto rápido, autosave silencioso a cada 1 minuto, vida dos inimigos, equipamento rápido, minimapa e hacks desligados por padrão.
- **Painel de desempenho**: FPS, tempo de quadro e velocidade do jogo em % para enxergar slowdown.
- **Pasta de dados própria**: tudo fica em `/storage/emulated/0/OcarinaMobile` (saves, mods, configurações e dados extraídos).

Novidades completas no [CHANGELOG](https://github.com/mariocesar8/Ocarina-Mobile/blob/feature/android-performance/CHANGELOG.md) da branch de desenvolvimento.

## Arquivos do jogo

Este projeto **não inclui ROM nem nenhum arquivo protegido por direitos autorais**. Para jogar, o usuário fornece os seus próprios arquivos de jogo, obtidos legalmente. Na primeira abertura, o aplicativo prepara e extrai os dados necessários a partir do arquivo selecionado, direto na tela inicial, e reaproveita o resultado nas aberturas seguintes.

## Estado atual

- Primeira beta (0.1.0-beta) em compilação e teste em aparelho real.
- Nenhuma release foi publicada ainda. Quando houver lançamento, será distribuído por APK neste repositório, com assinatura própria.

## Créditos e licenças

**Ocarina Mobile** — por **César Davi**, com apoio de Muse, GPT e Gemini.

Este port é totalmente baseado no Ship of Harkinian (SoH). É graças ao trabalho deles que consegui modificar o jogo, deixar ele com cara de Android — a cara que a gente estava precisando — e melhorar o desempenho também, algo de que gostei bastante.

O Ocarina Mobile é construído sobre trabalho de código aberto:

- [Ship of Harkinian](https://github.com/HarbourMasters/Shipwright), da Harbour Masters, e a biblioteca [libultraship](https://github.com/Kenix3/libultraship);
- o port Android/iOS/tvOS de [Linkzenic](https://github.com/linkzenic/Shipwright-Ports), base deste repositório;
- [SDL2](https://www.libsdl.org/) e demais bibliotecas de terceiros incluídas no código.

Os créditos e as licenças de cada componente permanecem nos arquivos do repositório e devem ser respeitados. The Legend of Zelda e Ocarina of Time são marcas da Nintendo; este é um projeto de fã, sem afiliação com a Nintendo.
