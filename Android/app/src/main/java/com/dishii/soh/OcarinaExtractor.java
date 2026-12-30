package com.dishii.soh;

/**
 * Ponte JNI para a extração da ROM fora do jogo (tela inicial/serviço).
 *
 * Carrega as bibliotecas nativas sob demanda — só quando uma extração é
 * pedida — para quem já tem tudo pronto não pagar esse custo ao abrir o
 * launcher. O núcleo nativo (Extractor + ZAPD) não usa janela nem SDL
 * neste caminho; a validação em aparelho ainda é necessária, porque
 * carregar libsoh.so fora da SDLActivity nunca foi testado antes desta
 * rodada.
 */
public final class OcarinaExtractor {

    public static final int RESULT_OK = 0;
    public static final int RESULT_INVALID_SIZE = 1;
    public static final int RESULT_UNKNOWN_CRC = 2;
    public static final int RESULT_COMPRESSED = 3;
    public static final int RESULT_IO_ERROR = 4;
    public static final int RESULT_BUSY = 5;

    private static boolean librariesLoaded;
    private static String loadError;

    private OcarinaExtractor() {
    }

    /** Carrega SDL2 + soh uma única vez. Retorna null ou o erro. */
    public static synchronized String ensureLibrariesLoaded() {
        if (librariesLoaded) {
            return null;
        }
        if (loadError != null) {
            return loadError;
        }
        try {
            System.loadLibrary("SDL2");
            System.loadLibrary("soh");
            librariesLoaded = true;
            return null;
        } catch (Throwable t) {
            loadError = "Não consegui carregar o motor de extração: " + t.getMessage();
            return loadError;
        }
    }

    /**
     * Extrai a ROM gerando oot.o2r/oot-mq.o2r na pasta raiz (publicação
     * atômica via .part). Bloqueante: chamar só em thread de trabalho.
     * tempBase é onde a pasta temporária de extração é criada.
     */
    public static native int nativeExtractRom(String romPath, String dataRootPath,
                                              String tempBasePath);

    /** Progresso atual: [etapa, arquivos feitos, total de arquivos]. */
    public static native int[] nativeExtractProgress();

    public static String errorMessage(int result) {
        switch (result) {
            case RESULT_OK:
                return null;
            case RESULT_INVALID_SIZE:
                return "ROM com tamanho inválido (esperado 32, 54 ou 64 MB). "
                        + "Selecione outra ROM.";
            case RESULT_UNKNOWN_CRC:
                return "Esta ROM não é uma versão reconhecida do jogo. "
                        + "Selecione outra ROM.";
            case RESULT_COMPRESSED:
                return "O arquivo está comprimido (ZIP/RAR/7z). "
                        + "Extraia a ROM antes de selecionar.";
            case RESULT_BUSY:
                return "Já existe uma extração em andamento.";
            default:
                return "Falha ao extrair a ROM. Tente de novo; se repetir, "
                        + "exporte o log nas Configurações.";
        }
    }
}
