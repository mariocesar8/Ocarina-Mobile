# Ocarina Mobile

Uma experiência Android própria para jogar **The Legend of Zelda: Ocarina of Time** no celular, com interface feita para o Android, foco em desempenho, estabilidade e eficiência energética.

> **Estado do projeto: alpha, em desenvolvimento ativo.** Ainda não há versão pública publicada. A distribuição será por APK, sem Play Store.

## O que é

O Ocarina Mobile não é só uma troca de nome: é um aplicativo Android com tela inicial própria, separada da tela de execução do jogo, construído sobre um motor de código aberto já existente e otimizado para Android (veja Créditos e licenças). Todas as configurações essenciais são feitas no launcher, antes de iniciar o jogo — o usuário não precisa da interface interna do motor.

## Destaques

- **Launcher próprio em modo horizontal**, com visual temático de Ocarina of Time em estilo vidro translúcido (Liquid Glass), ícone de ocarina minimalista e vídeo de fundo opcional selecionável pelo usuário, com opção de desativar nas Configurações.
- **Botão principal inteligente**: mostra **INICIAR JOGO** quando está tudo pronto e **SELECIONAR ROM** quando ainda falta o arquivo do jogo.
- **Desempenho**: motor compilado com otimização também nas builds de teste, pedido de modo de tela de 90/120 Hz ao Android e extração dos dados do jogo com reaproveitamento (não re-extrai a cada abertura).
- **FPS configurável no launcher**: 30, 60, 90 e 120 FPS por interpolação — a simulação do jogo não é acelerada, e o resultado real depende da tela e do hardware do aparelho.
- **Gráficos no launcher**: resolução interna (50–150%), MSAA e VSync ligados nas configurações reais do motor.
- **API gráfica**: **OpenGL ES** é o padrão estável. **Vulkan (MUITO EXPERIMENTAL)** está em desenvolvimento como opção no launcher, com retorno automático para OpenGL ES se algo falhar. A Vulkan ainda não foi validada em aparelho — não é recomendada para jogar por enquanto.
- **Texturas e mods**: pacotes `.o2r` na pasta `mods`, ativáveis pelo launcher, incluindo suporte a texturas alternativas.
- **Controles**: touchscreen personalizável (layouts de botões, stick flutuante, câmera por toque) e controles físicos via SDL. O botão Voltar não abre menu interno durante o jogo.
- **Pasta de dados própria**: tudo fica em `/storage/emulated/0/OcarinaMobile` (saves, mods, configurações e dados extraídos), com botão no app para abrir a pasta raiz.

## Arquivos do jogo

Este projeto **não inclui ROM nem nenhum arquivo protegido por direitos autorais**. Para jogar, o usuário fornece os seus próprios arquivos de jogo, obtidos legalmente. Na primeira abertura, o aplicativo extrai os dados necessários a partir do arquivo selecionado e reaproveita o resultado nas aberturas seguintes.

## Estado atual

- Primeiro APK de teste já validado em aparelho real: launcher abrindo, lendo a pasta de dados e iniciando o jogo.
- Rodada de performance, novo visual do launcher e backend Vulkan experimental implementados e aguardando a próxima compilação de validação.
- Nenhuma versão foi publicada ainda. Quando houver uma versão, ela será distribuída por APK neste repositório.

## Créditos e licenças

O Ocarina Mobile é construído sobre trabalho de código aberto:

- [Ship of Harkinian](https://github.com/HarbourMasters/Shipwright), da Harbour Masters, e a biblioteca [libultraship](https://github.com/Kenix3/libultraship);
- o port Android/iOS/tvOS de [Linkzenic](https://github.com/linkzenic/Shipwright-Ports), base deste repositório;
- [SDL2](https://www.libsdl.org/) e demais bibliotecas de terceiros incluídas no código.

Os créditos e as licenças de cada componente permanecem nos arquivos do repositório e devem ser respeitados. The Legend of Zelda e Ocarina of Time são marcas da Nintendo; este é um projeto de fã, sem afiliação com a Nintendo.
