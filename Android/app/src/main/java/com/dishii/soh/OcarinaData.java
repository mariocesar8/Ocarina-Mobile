package com.dishii.soh;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.text.SimpleDateFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import java.io.ByteArrayOutputStream;

/**
 * Ponte entre a interface Ocarina Mobile e os dados reais do motor.
 *
 * - A pasta de dados é a mesma usada pela MainActivity (SharedPreferences
 *   "com.dishii.soh.prefs", chave "dataRootPath", padrão
 *   /storage/emulated/0/OcarinaMobile). Instalações antigas usavam a pasta
 *   "SOH": {@link #resolveDataRoot(Context)} migra essa pasta por rename
 *   (mesmo volume), preservando saves, mods e configurações, e nunca apaga
 *   dados. O lado nativo recebe o caminho já resolvido via JNI
 *   (MainActivity.getDataRootPathFromNative).
 * - As configurações do motor vivem em shipofharkinian.json, no formato
 *   aninhado dos CVars do motor: {"CVars":{"gSettings":{...}}}. É o mesmo
 *   arquivo que o menu interno lê e grava, então as opções da interface
 *   Android têm efeito real no motor na próxima inicialização. O nome do
 *   arquivo é interno e não pode mudar (o motor o procura por esse nome).
 * - Mods/texture packs são arquivos .o2r dentro da pasta "mods", exatamente
 *   como o sistema de mods do motor espera. Ativar/desativar atualiza o
 *   CVar gSettings.EnabledMods (nomes separados por "|").
 */
public final class OcarinaData {

    private static final String TAG = "OcarinaMobile";

    // Nome interno do arquivo de preferências (não é interface; mudar
    // perderia as preferências já gravadas, incl. o caminho da pasta).
    public static final String PREFS_NAME = "com.dishii.soh.prefs";
    public static final String PREF_DATA_ROOT_PATH = "dataRootPath";
    public static final String PREF_TOUCH_CONTROLS_DISABLED = "touchControlsDisabled";
    public static final String PREF_TOUCH_FACE_BUTTON_LAYOUT = "touchFaceButtonLayout";
    public static final String PREF_TOUCH_LEFT_STICK_FLOATING = "touchLeftStickFloating";
    public static final String PREF_BACKGROUND_VIDEO_ENABLED = "backgroundVideoEnabled";
    /** Música ambiente do launcher (original, embutida em assets/musica.m4a). */
    public static final String PREF_AMBIENT_MUSIC_ENABLED = "ambientMusicEnabled";
    /**
     * Volume fixo da música ambiente: 15% do volume original do
     * arquivo, bem baixinha sempre (pedido de César). Sem controle
     * de volume para o usuário — só o interruptor ligar/desligar.
     */
    public static final float AMBIENT_MUSIC_VOLUME_FRACTION = 0.15f;
    public static final String AMBIENT_MUSIC_ASSET = "musica.m4a";
    /** Nome da ROM escolhida na pasta raiz (várias podem coexistir). */
    public static final String PREF_ACTIVE_ROM = "ocarinaActiveRom";
    /** Chave liga/desliga de Texturas/Mods (tudo da pasta mods de uma vez). */
    public static final String PREF_MODS_ENABLED = "ocarinaModsEnabled";

    // ------------------------------------------------- Controles (Essencial Hyrule)
    // Preferências dos controles touchscreen programáticos
    // (OcarinaTouchControls). As chaves antigas acima continuam existindo:
    // touchControlsDisabled segue valendo e touchLeftStickFloating é a
    // origem da migração do modo do analógico (ver getStickMode).
    /** Tema visual: 0 = Zelda (verde/dourado), 1 = Nintendo 64. */
    public static final String PREF_CONTROLS_THEME = "ocarinaControlsTheme";
    public static final int CONTROLS_THEME_ZELDA = 0;
    public static final int CONTROLS_THEME_N64 = 1;
    /** Layout personalizado: JSON {id:[xFrac,yFrac,scale]}. Ausente = padrão. */
    public static final String PREF_LAYOUT_V1 = "ocarinaLayoutV1";
    /** Tamanho geral dos botões, em % (70–130, padrão 100). */
    public static final String PREF_CONTROLS_SCALE = "ocarinaControlsScale";
    /** Opacidade dos botões, em % (10–100, padrão 90). */
    public static final String PREF_CONTROLS_OPACITY = "ocarinaControlsOpacity";
    /** Modo do analógico: 0 = flutuante, 1 = fixo, 2 = invisível. */
    public static final String PREF_STICK_MODE = "ocarinaStickMode";
    public static final int STICK_MODE_FLOATING = 0;
    public static final int STICK_MODE_FIXED = 1;
    public static final int STICK_MODE_INVISIBLE = 2;
    /** Largura da área do analógico, em % da tela (30–60, padrão 34; menor = mais centro livre para a câmera). */
    public static final String PREF_STICK_AREA = "ocarinaStickArea";
    /** Sensibilidade da câmera por arrastar, em % (50–200, padrão 100). */
    public static final String PREF_CAMERA_SENSITIVITY = "ocarinaCameraSensitivity";
    /** Inverter o eixo Y da câmera por arrastar (padrão desligado = normal). */
    public static final String PREF_CAMERA_INVERT_Y = "ocarinaCameraInvertY";
    /** Migração única do inverter de câmera/mira (beta 0.2) já aplicada. */
    public static final String PREF_CAMERA_INVERT_MIGRATED = "ocarinaCameraInvertMigratedV2";
    /**
     * Visibilidade dos controles touch: 0 = automático (oculta com gamepad
     * físico conectado), 1 = sempre mostrar, 2 = sempre ocultar.
     * Substitui o antigo botão "ocultar" na tela do jogo.
     */
    public static final String PREF_CONTROLS_VISIBILITY = "ocarinaControlsVisibility";
    public static final int CONTROLS_VISIBILITY_AUTO = 0;
    public static final int CONTROLS_VISIBILITY_SHOW = 1;
    public static final int CONTROLS_VISIBILITY_HIDE = 2;
    /** Vibração do controle físico (rumble), padrão ligada. */
    public static final String PREF_GAMEPAD_RUMBLE = "ocarinaGamepadRumble";
    /** Painel de desempenho no jogo (FPS/RAM/CPU), padrão desligado. */
    public static final String PREF_PERF_PANEL = "ocarinaPerfPanel";
    /** Resumo da última sessão com painel ligado (para o log exportado). */
    public static final String PREF_PERF_LAST_SESSION = "ocarinaPerfLastSession";

    /**
     * Migração única (beta 0.2): câmera e mira normais por padrão.
     *
     * Antes, o motor trazia FreeLook.InvertYAxis e Controls.InvertAimingYAxis
     * LIGADOS por padrão (invertido estilo voo/N64) e a compensação do
     * arrastar touch era ancorada nisso: com "inverter" desligado na tela,
     * arrastar/empurrar para baixo olhava para cima, e só ligando o
     * inverter é que normalizava. Agora o padrão dos dois é desligado e
     * desligado = normal (para baixo olha para baixo) no touch, no
     * analógico direito e na mira em 1ª pessoa/estilingue.
     *
     * Quem já tinha config salva é normalizado uma única vez:
     * - CVars do inverter de câmera/mira voltam para 0 (desligado), mesmo
     *   se estavam gravadas em 1 pelo padrão antigo ou por tentativas de
     *   compensar. Depois da migração, ligar o inverter nas
     *   configurações volta a inverter de verdade e persiste.
     * - A pref do inverter touch, se já existia, é invertida: antes
     *   ligada = comportamento normal (compensação) e desligada =
     *   invertido; inverter o valor preserva exatamente a sensação que a
     *   pessoa já tinha, agora com o interruptor dizendo a verdade.
     *   Quem nunca mexeu (pref ausente) fica no padrão novo: desligado,
     *   normal.
     *
     * Idempotente pela pref PREF_CAMERA_INVERT_MIGRATED; chamada pelo
     * launcher e pela MainActivity antes de ler as configurações.
     */
    public static void migrateCameraInvertOnce(Context context) {
        ControlsPrefs prefs = controlsPrefs(context);
        if (prefs.getBoolean(PREF_CAMERA_INVERT_MIGRATED, false)) {
            return;
        }
        // Se o JSON nao puder ser gravado agora (ex.: sem permissao de
        // armazenamento ainda), nao marca nem vira a pref: tenta de novo
        // na proxima abertura, sem aplicar a migracao pela metade.
        if (!setCVarInt(context, "gSettings.FreeLook.InvertYAxis", 0)
                || !setCVarInt(context, "gSettings.Controls.InvertAimingYAxis", 0)) {
            return;
        }
        ControlsPrefs.Editor editor = prefs.edit();
        if (prefs.contains(PREF_CAMERA_INVERT_Y)) {
            editor.putBoolean(PREF_CAMERA_INVERT_Y,
                    !prefs.getBoolean(PREF_CAMERA_INVERT_Y, false));
        }
        editor.putBoolean(PREF_CAMERA_INVERT_MIGRATED, true).apply();
    }

    /**
     * Modo de visibilidade com migração: quem tinha os controles desligados
     * (touchControlsDisabled) ou ocultos pelo botão antigo (controlsVisible)
     * continua sem controles na tela (HIDE); os demais ganham o padrão novo,
     * AUTOMÁTICO.
     */
    public static int getControlsVisibilityMode(Context context) {
        ControlsPrefs prefs = controlsPrefs(context);
        if (prefs.contains(PREF_CONTROLS_VISIBILITY)) {
            int mode = prefs.getInt(PREF_CONTROLS_VISIBILITY,
                    CONTROLS_VISIBILITY_AUTO);
            return mode >= CONTROLS_VISIBILITY_AUTO
                    && mode <= CONTROLS_VISIBILITY_HIDE
                    ? mode : CONTROLS_VISIBILITY_AUTO;
        }
        int migrated = CONTROLS_VISIBILITY_AUTO;
        if (prefs.getBoolean(PREF_TOUCH_CONTROLS_DISABLED, false)
                || prefs.getBoolean("controlsVisible", false)) {
            migrated = CONTROLS_VISIBILITY_HIDE;
        }
        prefs.edit().putInt(PREF_CONTROLS_VISIBILITY, migrated).apply();
        return migrated;
    }

    /**
     * Modo do analógico com migração: se a pref nova ainda não existe mas a
     * antiga touchLeftStickFloating existe, converte (flutuante -> 0,
     * fixo -> 1) e grava a nova. Sem nenhuma das duas, padrão flutuante.
     */
    public static int getStickMode(Context context) {
        ControlsPrefs prefs = controlsPrefs(context);
        if (prefs.contains(PREF_STICK_MODE)) {
            int mode = prefs.getInt(PREF_STICK_MODE, STICK_MODE_FLOATING);
            return mode >= STICK_MODE_FLOATING && mode <= STICK_MODE_INVISIBLE
                    ? mode : STICK_MODE_FLOATING;
        }
        int migrated = STICK_MODE_FLOATING;
        if (prefs.contains(PREF_TOUCH_LEFT_STICK_FLOATING)) {
            migrated = prefs.getBoolean(PREF_TOUCH_LEFT_STICK_FLOATING, true)
                    ? STICK_MODE_FLOATING : STICK_MODE_FIXED;
        }
        prefs.edit().putInt(PREF_STICK_MODE, migrated).apply();
        return migrated;
    }

    /** Pasta raiz atual dos dados (visível ao usuário). */
    public static final String DATA_FOLDER_NAME = "OcarinaMobile";
    /** Pasta raiz das versões antigas; migrada por rename, nunca apagada. */
    public static final String LEGACY_DATA_FOLDER_NAME = "SOH";
    /** Vídeo de fundo opcional do launcher, dentro da pasta raiz. */
    public static final String BACKGROUND_VIDEO_FILE_NAME = "fundo.mp4";

    public static final String CONFIG_FILE_NAME = "shipofharkinian.json";

    private OcarinaData() {
    }

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ------------------------------------------ Preferências dos controles
    // Launcher e jogo rodam em processos diferentes (o jogo é ":game",
    // ver AndroidManifest) e SharedPreferences guarda uma cópia em
    // memória por processo, sem reler o arquivo: o que o launcher
    // gravava (opacidade, tema, analógico, área, sensibilidade,
    // tamanho, layout...) não chegava ao processo do jogo já aberto —
    // refreshFromPrefs relia a cópia velha — e, pior, qualquer escrita
    // do jogo regravava o arquivo inteiro a partir da cópia velha,
    // apagando a mudança do launcher. Por isso as opções de controles
    // (e as vizinhas que cruzam os dois processos: vibração e painel
    // de desempenho) vivem num arquivo próprio, lido fresco do disco a
    // cada leitura e gravado de forma síncrona e atômica (temporário +
    // rename, com trava entre processos). apply() aqui também é
    // síncrono de propósito: quando a chamada volta, o outro processo
    // já enxerga o valor novo.
    //
    // Na primeira leitura o arquivo é criado a partir dos valores que
    // já existiam no SharedPreferences antigo (migração única, sem
    // apagar nada de lá); depois disso o arquivo próprio é a fonte da
    // verdade e o SharedPreferences continua só com o restante
    // (pasta de dados, vídeo/música do launcher etc.).
    private static final String CONTROLS_FILE_NAME = "ocarina_controls.json";
    private static final String[] CONTROLS_KEYS = {
            PREF_TOUCH_CONTROLS_DISABLED, PREF_TOUCH_FACE_BUTTON_LAYOUT,
            PREF_TOUCH_LEFT_STICK_FLOATING, "controlsVisible",
            PREF_CONTROLS_THEME, PREF_LAYOUT_V1, PREF_CONTROLS_SCALE,
            PREF_CONTROLS_OPACITY, PREF_STICK_MODE, PREF_STICK_AREA,
            PREF_CAMERA_SENSITIVITY, PREF_CAMERA_INVERT_Y,
            PREF_CAMERA_INVERT_MIGRATED, PREF_CONTROLS_VISIBILITY,
            PREF_GAMEPAD_RUMBLE, PREF_PERF_PANEL, PREF_PERF_LAST_SESSION,
    };
    private static final Object CONTROLS_LOCK = new Object();

    /** Preferências dos controles: mesmo jeitão do SharedPreferences. */
    public static ControlsPrefs controlsPrefs(Context context) {
        return new ControlsPrefs(context);
    }

    public static final class ControlsPrefs {
        private final Context context;

        private ControlsPrefs(Context context) {
            this.context = context.getApplicationContext();
        }

        public boolean contains(String key) {
            return readControls(context).containsKey(key);
        }

        public int getInt(String key, int defaultValue) {
            Object value = readControls(context).get(key);
            return value instanceof Number
                    ? ((Number) value).intValue() : defaultValue;
        }

        public boolean getBoolean(String key, boolean defaultValue) {
            Object value = readControls(context).get(key);
            return value instanceof Boolean
                    ? (Boolean) value : defaultValue;
        }

        public String getString(String key, String defaultValue) {
            Object value = readControls(context).get(key);
            return value instanceof String ? (String) value : defaultValue;
        }

        public Editor edit() {
            return new Editor(context);
        }

        public static final class Editor {
            private final Context context;
            private final Map<String, Object> changes = new LinkedHashMap<>();
            private final HashSet<String> removals = new HashSet<>();

            private Editor(Context context) {
                this.context = context;
            }

            public Editor putInt(String key, int value) {
                changes.put(key, value);
                removals.remove(key);
                return this;
            }

            public Editor putBoolean(String key, boolean value) {
                changes.put(key, value);
                removals.remove(key);
                return this;
            }

            public Editor putString(String key, String value) {
                if (value == null) {
                    return remove(key);
                }
                changes.put(key, value);
                removals.remove(key);
                return this;
            }

            public Editor remove(String key) {
                changes.remove(key);
                removals.add(key);
                return this;
            }

            /** Síncrono (ver comentário acima): grava antes de voltar. */
            public void apply() {
                commit();
            }

            public boolean commit() {
                return writeControls(context, changes, removals);
            }
        }
    }

    private static File controlsFile(Context context) {
        return new File(context.getFilesDir(), CONTROLS_FILE_NAME);
    }

    /**
     * Leitura fresca do disco (sem cache): é o que faz a mudança do
     * launcher valer no jogo já aberto e vice-versa. O rename atômico
     * da escrita garante que nunca se lê um arquivo pela metade.
     */
    private static Map<String, Object> readControls(Context context) {
        File file = controlsFile(context);
        if (file.isFile()) {
            return parseControlsFile(file);
        }
        // Primeira vez: migra do SharedPreferences antigo, com trava
        // para launcher e jogo não migrarem ao mesmo tempo.
        synchronized (CONTROLS_LOCK) {
            return withControlsFileLock(context, () -> {
                if (file.isFile()) {
                    return parseControlsFile(file);
                }
                Map<String, Object> migrated = migrateControlsFromLegacy(context);
                writeControlsFile(context, migrated);
                return migrated;
            });
        }
    }

    private static boolean writeControls(Context context,
                                         Map<String, Object> changes,
                                         HashSet<String> removals) {
        synchronized (CONTROLS_LOCK) {
            Boolean ok = withControlsFileLock(context, () -> {
                // Relê fresco e só então aplica as mudanças: uma escrita
                // nunca apaga o que o outro processo gravou nesse meio
                // tempo (era o defeito do SharedPreferences entre
                // processos).
                File file = controlsFile(context);
                Map<String, Object> values = file.isFile()
                        ? parseControlsFile(file)
                        : migrateControlsFromLegacy(context);
                for (String key : removals) {
                    values.remove(key);
                }
                values.putAll(changes);
                return writeControlsFile(context, values);
            });
            return ok != null && ok;
        }
    }

    private interface ControlsLockedWork<T> {
        T run();
    }

    /** Trava entre processos (launcher x ":game") via arquivo de trava. */
    private static <T> T withControlsFileLock(Context context,
                                              ControlsLockedWork<T> work) {
        File lockFile = new File(context.getFilesDir(),
                CONTROLS_FILE_NAME + ".lock");
        RandomAccessFile raf = null;
        FileLock lock = null;
        try {
            raf = new RandomAccessFile(lockFile, "rw");
            lock = raf.getChannel().lock();
        } catch (Exception e) {
            // Sem trava ainda é melhor gravar/ler do que perder a
            // configuração; a janela de corrida é mínima.
            Log.w(TAG, "Trava das preferências de controles falhou", e);
        }
        try {
            return work.run();
        } finally {
            try {
                if (lock != null) {
                    lock.release();
                }
            } catch (Exception ignored) {
            }
            try {
                if (raf != null) {
                    raf.close();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static Map<String, Object> migrateControlsFromLegacy(
            Context context) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, ?> legacy = prefs(context).getAll();
        for (String key : CONTROLS_KEYS) {
            Object value = legacy.get(key);
            if (value instanceof Integer || value instanceof Boolean
                    || value instanceof String) {
                values.put(key, value);
            }
        }
        return values;
    }

    private static Map<String, Object> parseControlsFile(File file) {
        Map<String, Object> values = new LinkedHashMap<>();
        try {
            String text;
            try (InputStream in = new FileInputStream(file)) {
                text = new String(readAllBytes(in, 1024 * 1024),
                        StandardCharsets.UTF_8);
            }
            JSONObject root = new JSONObject(text);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = root.opt(key);
                if (value instanceof Number || value instanceof Boolean
                        || value instanceof String) {
                    values.put(key, value);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Preferências de controles ilegíveis; "
                    + "usando padrões.", e);
        }
        return values;
    }

    /** Escrita atômica: temporário no mesmo diretório + fsync + rename. */
    private static boolean writeControlsFile(Context context,
                                             Map<String, Object> values) {
        File file = controlsFile(context);
        File tmp = new File(context.getFilesDir(), CONTROLS_FILE_NAME
                + ".tmp." + android.os.Process.myPid());
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, Object> entry : values.entrySet()) {
                root.put(entry.getKey(), entry.getValue());
            }
            byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                // Rename não deveria falhar no mesmo diretório; se
                // falhar, grava direto para não perder a configuração.
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(bytes);
                    out.flush();
                    out.getFD().sync();
                }
                tmp.delete();
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível gravar as preferências "
                    + "de controles.", e);
            tmp.delete();
            return false;
        }
    }


    /**
     * Resolve a pasta de dados, migrando a pasta antiga "SOH" para
     * "OcarinaMobile" quando aplicável. Lógica única, chamada pelo launcher
     * e pela MainActivity antes de usar a pasta:
     *
     * - Pref ausente ou apontando para ".../SOH" (qualquer volume):
     *   se "OcarinaMobile" já existe, usa ela sem tocar na antiga;
     *   se só "SOH" existe, renomeia SOH -> OcarinaMobile (mesmo volume,
     *   saves/mods/config vão junto); se o rename falhar (ex.: sem
     *   permissão de armazenamento), continua usando "SOH" e tenta de novo
     *   na próxima abertura — nenhum dado é apagado;
     *   se nenhuma existe, cria/usa "OcarinaMobile".
     * - Pref já apontando para ".../OcarinaMobile" mas a pasta ainda não
     *   existe e a antiga "SOH" ao lado existe (ex.: pref gravada antes da
     *   permissão de armazenamento): tenta o mesmo rename; se falhar, volta
     *   a usar "SOH" até conseguir.
     * - Pref apontando para qualquer outra pasta (escolha manual do
     *   usuário): respeitada como está.
     *
     * A pref dataRootPath é atualizada conforme o resultado.
     */
    public static synchronized File resolveDataRoot(Context context) {
        SharedPreferences prefs = prefs(context);
        String configured = prefs.getString(PREF_DATA_ROOT_PATH, null);

        File legacy;
        File current;
        if (configured == null || configured.isEmpty()) {
            File external = Environment.getExternalStorageDirectory();
            legacy = new File(external, LEGACY_DATA_FOLDER_NAME);
            current = new File(external, DATA_FOLDER_NAME);
        } else {
            File configuredFile = new File(configured);
            String name = configuredFile.getName();
            if (LEGACY_DATA_FOLDER_NAME.equals(name)) {
                legacy = configuredFile;
                current = new File(configuredFile.getParentFile(), DATA_FOLDER_NAME);
            } else if (DATA_FOLDER_NAME.equals(name)) {
                current = configuredFile;
                legacy = new File(configuredFile.getParentFile(), LEGACY_DATA_FOLDER_NAME);
                if (current.isDirectory() || !legacy.isDirectory()) {
                    return current;
                }
                // Pasta nova ainda não existe e a antiga tem os dados:
                // cai para a migração abaixo.
            } else {
                return configuredFile;
            }
        }

        File resolved = migrateLegacyFolder(legacy, current);
        if (!resolved.getAbsolutePath().equals(configured)) {
            // commit (não apply): a migração precisa sobreviver a um
            // fechamento imediato do app.
            prefs.edit().putString(PREF_DATA_ROOT_PATH, resolved.getAbsolutePath()).commit();
        }
        return resolved;
    }

    /**
     * Aplica a migração SOH -> OcarinaMobile para uma pasta nova conhecida
     * (ex.: a opção de cartão SD escolhida pelo usuário): se a pasta nova
     * não existe e a antiga "SOH" ao lado dela existe, renomeia. Devolve a
     * pasta que deve ser usada (a antiga, se o rename falhar).
     */
    public static synchronized File migrateLegacyFolderFor(File currentFolder) {
        if (currentFolder == null
                || !DATA_FOLDER_NAME.equals(currentFolder.getName())
                || currentFolder.isDirectory()) {
            return currentFolder;
        }
        File legacy = new File(currentFolder.getParentFile(), LEGACY_DATA_FOLDER_NAME);
        if (!legacy.isDirectory()) {
            return currentFolder;
        }
        return migrateLegacyFolder(legacy, currentFolder);
    }

    private static File migrateLegacyFolder(File legacy, File current) {
        if (current.isDirectory()) {
            // Ambas existem (ou só a nova): usa a nova, antiga intocada.
            return current;
        }
        if (legacy.isDirectory()) {
            if (legacy.renameTo(current)) {
                Log.i(TAG, "Pasta de dados migrada: " + legacy.getAbsolutePath()
                        + " -> " + current.getAbsolutePath());
                return current;
            }
            Log.w(TAG, "Não foi possível renomear " + legacy.getAbsolutePath()
                    + " para " + current.getAbsolutePath()
                    + "; continuando com a pasta antiga (dados preservados).");
            return legacy;
        }
        // Nenhuma existe: cria/usa a nova (mkdirs pode falhar sem
        // permissão; quem usa a pasta trata isso como antes).
        if (!current.exists()) {
            current.mkdirs();
        }
        return current;
    }

    public static File dataRoot(Context context) {
        return resolveDataRoot(context);
    }

    /** Arquivo de vídeo de fundo na pasta raiz (pode não existir). */
    public static File backgroundVideoFile(Context context) {
        return new File(dataRoot(context), BACKGROUND_VIDEO_FILE_NAME);
    }

    /**
     * ROM detectada na pasta raiz (arquivo .z64/.n64/.v64, ex.: OOT.z64),
     * ou null se nenhuma. Prefere "OOT.z64" (nome usado na importação).
     */
    /** Todas as ROMs (.z64/.n64/.v64) na pasta raiz, em ordem de nome. */
    public static List<File> listRomFiles(Context context) {
        List<File> result = new ArrayList<>();
        File[] files = dataRoot(context).listFiles();
        if (files != null) {
            for (File file : files) {
                String name = file.getName().toLowerCase();
                if (file.isFile() && (name.endsWith(".z64")
                        || name.endsWith(".n64") || name.endsWith(".v64"))) {
                    result.add(file);
                }
            }
        }
        Collections.sort(result,
                (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    /** Marca qual ROM da pasta raiz é a escolhida para abrir/extrair. */
    public static void setActiveRom(Context context, File rom) {
        prefs(context).edit()
                .putString(PREF_ACTIVE_ROM, rom == null ? null : rom.getName())
                .apply();
    }

    public static File findRomFile(Context context) {
        File root = dataRoot(context);
        // ROM escolhida explicitamente na tela Arquivos do jogo tem
        // prioridade; sem escolha (ou arquivo sumiu), vale a regra antiga.
        String active = prefs(context).getString(PREF_ACTIVE_ROM, null);
        if (active != null && !active.isEmpty()) {
            File chosen = new File(root, active);
            if (chosen.isFile()) {
                return chosen;
            }
        }
        File imported = new File(root, "OOT.z64");
        if (imported.isFile()) {
            return imported;
        }
        File[] files = root.listFiles();
        if (files == null) {
            return null;
        }
        File found = null;
        for (File file : files) {
            String name = file.getName().toLowerCase();
            if (file.isFile() && (name.endsWith(".z64") || name.endsWith(".n64")
                    || name.endsWith(".v64"))) {
                if (found == null
                        || file.getName().compareToIgnoreCase(found.getName()) < 0) {
                    found = file;
                }
            }
        }
        return found;
    }

    /** Dados do jogo já extraídos (oot.o2r ou oot-mq.o2r na pasta raiz). */
    public static boolean hasExtractedGameData(Context context) {
        File root = dataRoot(context);
        return new File(root, "oot.o2r").isFile()
                || new File(root, "oot-mq.o2r").isFile();
    }

    /**
     * Critério de "pronto para iniciar": dados já extraídos (oot.o2r /
     * oot-mq.o2r) OU uma ROM presente aguardando a extração, que roda na
     * abertura do jogo. Sem nenhum dos dois, não está pronto.
     */
    public static boolean isGameReady(Context context) {
        return hasExtractedGameData(context) || findRomFile(context) != null;
    }

    public static File modsDir(Context context) {
        return new File(dataRoot(context), "mods");
    }

    public static File configFile(Context context) {
        return new File(dataRoot(context), CONFIG_FILE_NAME);
    }

    // ---------------------------------------------------------- Saves
    // O motor guarda os saves em <pasta raiz>/Save/: file1.sav, file2.sav
    // e file3.sav (os 3 espacos do jogo) mais global.sav (opcoes gerais).
    // Apesar da extensao, o conteudo e JSON versionado ("version" +
    // "sections"), o que permite validar um backup antes de importar.

    public static final String[] SAVE_FILE_NAMES = {
            "file1.sav", "file2.sav", "file3.sav", "global.sav"};

    public static File savesDir(Context context) {
        return new File(dataRoot(context), "Save");
    }

    /** Saves existentes agora (na ordem dos espacos do jogo). */
    public static List<File> listSaveFiles(Context context) {
        List<File> result = new ArrayList<>();
        for (String name : SAVE_FILE_NAMES) {
            File file = new File(savesDir(context), name);
            if (file.isFile() && file.length() > 0) {
                result.add(file);
            }
        }
        return result;
    }

    /** Nome amigavel de um arquivo de save para a tela Arquivos. */
    public static String saveDisplayName(String fileName) {
        if ("global.sav".equals(fileName)) {
            return "Opções gerais (global.sav)";
        }
        if (fileName.startsWith("file") && fileName.endsWith(".sav")) {
            return "Save " + fileName.substring(4, fileName.length() - 4)
                    + " (" + fileName + ")";
        }
        return fileName;
    }

    private static boolean isSaveFileName(String name) {
        for (String saveName : SAVE_FILE_NAMES) {
            if (saveName.equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** Valida o conteudo de um save (JSON versionado do motor). */
    private static boolean isValidSaveContent(String name, byte[] content) {
        try {
            JSONObject json = new JSONObject(
                    new String(content, StandardCharsets.UTF_8));
            if (!json.has("version")) {
                return false;
            }
            // Save de espaco precisa das secoes; o global, so da versao.
            return "global.sav".equals(name)
                    || json.optJSONObject("sections") != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static void writeZipEntry(ZipOutputStream zip, String entryName,
                                      byte[] content) throws Exception {
        zip.putNextEntry(new ZipEntry(entryName));
        zip.write(content);
        zip.closeEntry();
    }

    private static byte[] readAllBytes(InputStream in, long maxBytes)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[65536];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) > 0) {
            total += read;
            if (total > maxBytes) {
                throw new IllegalStateException("arquivo grande demais");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readFileBytes(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            return readAllBytes(in, 64L * 1024 * 1024);
        }
    }

    /**
     * Exporta os saves atuais para o destino escolhido no seletor do
     * Android, num ZIP com Save/file1.sav etc. Retorna quantos arquivos
     * entraram, ou -1 se nao havia save / deu erro. Nao apaga nada.
     */
    public static int exportSavesToUri(Context context, Uri destination) {
        List<File> saves = listSaveFiles(context);
        if (saves.isEmpty()) {
            return -1;
        }
        try (OutputStream raw = context.getContentResolver()
                .openOutputStream(destination, "wt");
             ZipOutputStream zip = new ZipOutputStream(raw)) {
            if (raw == null) {
                return -1;
            }
            StringBuilder manifest = new StringBuilder();
            manifest.append("Backup de saves do Ocarina Mobile\n");
            manifest.append("Gerado em ").append(new SimpleDateFormat(
                    "dd/MM/yyyy HH:mm", Locale.US).format(new Date()))
                    .append("\n\nArquivos:\n");
            for (File save : saves) {
                writeZipEntry(zip, "Save/" + save.getName(),
                        readFileBytes(save));
                manifest.append("- Save/").append(save.getName()).append("\n");
            }
            manifest.append("\nPara restaurar: Arquivos do jogo > "
                    + "Importar saves, e escolha este ZIP.\n");
            writeZipEntry(zip, "LEIA-ME.txt",
                    manifest.toString().getBytes(StandardCharsets.UTF_8));
            zip.finish();
            return saves.size();
        } catch (Exception e) {
            Log.w(TAG, "Exportar saves falhou", e);
            return -1;
        }
    }

    /**
     * Le e valida um backup escolhido, sem tocar em nenhum save atual.
     * Retorna mapa nome -> conteudo somente com saves conhecidos e
     * validos, ou null se o arquivo nao for um backup de saves valido.
     */
    private static Map<String, byte[]> readSaveBackup(
            Context context, Uri source) {
        Map<String, byte[]> result = new LinkedHashMap<>();
        try (InputStream raw = context.getContentResolver()
                .openInputStream(source);
             ZipInputStream zip = new ZipInputStream(raw)) {
            if (raw == null) {
                return null;
            }
            ZipEntry entry;
            boolean sawSlotSave = false;
            while ((entry = zip.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                String base = entryName.substring(
                        entryName.lastIndexOf('/') + 1);
                if (entry.isDirectory() || "LEIA-ME.txt".equals(base)
                        || "manifest.json".equals(base)) {
                    continue;
                }
                // So aceita os saves conhecidos, na raiz ou em Save/.
                boolean allowedPath = entryName.equals(base)
                        || entryName.equals("Save/" + base);
                if (!allowedPath || !isSaveFileName(base)
                        || result.containsKey(base)) {
                    return null;
                }
                byte[] content = readAllBytes(zip, 16L * 1024 * 1024);
                if (content.length == 0
                        || !isValidSaveContent(base, content)) {
                    return null;
                }
                result.put(base, content);
                if (!"global.sav".equals(base)) {
                    sawSlotSave = true;
                }
            }
            return sawSlotSave ? result : null;
        } catch (Exception e) {
            Log.w(TAG, "Backup de saves invalido", e);
            return null;
        }
    }

    /** Nomes dos saves de um backup valido, ou null se invalido. */
    public static List<String> inspectSaveBackup(Context context, Uri source) {
        Map<String, byte[]> backup = readSaveBackup(context, source);
        return backup == null ? null : new ArrayList<>(backup.keySet());
    }

    /**
     * Importa um backup ja validado e confirmado pela pessoa. Antes de
     * sobrescrever qualquer save, guarda copia dos atuais em
     * <pasta raiz>/backups/saves-antes-de-importar-<data>.zip. A escrita
     * e por arquivo temporario + rename; se algo falhar no meio, tenta
     * restaurar a copia de seguranca. Retorna a pasta da copia feita
     * (ou "" se nao havia save atual), ou null em caso de erro.
     */
    public static String importSaveBackup(Context context, Uri source) {
        Map<String, byte[]> backup = readSaveBackup(context, source);
        if (backup == null) {
            return null;
        }
        File dir = savesDir(context);
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        // Copia de seguranca dos saves atuais, antes de mexer em nada.
        String safetyCopy = "";
        List<File> current = listSaveFiles(context);
        if (!current.isEmpty()) {
            File backupsDir = new File(dataRoot(context), "backups");
            if (!backupsDir.exists() && !backupsDir.mkdirs()) {
                return null;
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss",
                    Locale.US).format(new Date());
            File safetyFile = new File(backupsDir,
                    "saves-antes-de-importar-" + stamp + ".zip");
            try (OutputStream raw = new FileOutputStream(safetyFile);
                 ZipOutputStream zip = new ZipOutputStream(raw)) {
                for (File save : current) {
                    writeZipEntry(zip, "Save/" + save.getName(),
                            readFileBytes(save));
                }
                zip.finish();
            } catch (Exception e) {
                Log.w(TAG, "Copia de seguranca dos saves falhou", e);
                return null;
            }
            safetyCopy = safetyFile.getAbsolutePath();
        }
        try {
            for (Map.Entry<String, byte[]> item : backup.entrySet()) {
                File destination = new File(dir, item.getKey());
                File temp = new File(dir, item.getKey() + ".importando");
                try (OutputStream out = new FileOutputStream(temp)) {
                    out.write(item.getValue());
                }
                if (destination.exists() && !destination.delete()) {
                    temp.delete();
                    throw new IllegalStateException(
                            "nao consegui substituir " + item.getKey());
                }
                if (!temp.renameTo(destination)) {
                    temp.delete();
                    throw new IllegalStateException(
                            "nao consegui gravar " + item.getKey());
                }
            }
            return safetyCopy;
        } catch (Exception e) {
            Log.w(TAG, "Importar saves falhou", e);
            // Melhor esforco: voltar os saves da copia de seguranca.
            if (!safetyCopy.isEmpty()) {
                restoreSafetyCopy(context, new File(safetyCopy));
            }
            return null;
        }
    }

    private static void restoreSafetyCopy(Context context, File safetyFile) {
        try (InputStream raw = new FileInputStream(safetyFile);
             ZipInputStream zip = new ZipInputStream(raw)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                String base = entryName.substring(
                        entryName.lastIndexOf('/') + 1);
                if (!isSaveFileName(base)) {
                    continue;
                }
                byte[] content = readAllBytes(zip, 16L * 1024 * 1024);
                File destination = new File(savesDir(context), base);
                try (OutputStream out = new FileOutputStream(destination)) {
                    out.write(content);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Restaurar copia de seguranca falhou", e);
        }
    }

    public static boolean hasStoragePermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    // ------------------------------------------------------------------ CVars

    private static JSONObject readConfig(Context context) {
        File file = configFile(context);
        if (!file.isFile()) {
            return new JSONObject();
        }
        try (InputStream in = new FileInputStream(file);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            if (sb.length() == 0) {
                return new JSONObject();
            }
            return new JSONObject(sb.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static boolean writeConfig(Context context, JSONObject root) {
        File file = configFile(context);
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (OutputStream out = new FileOutputStream(file)) {
                out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Navega/cria o objeto aninhado de um caminho como "gSettings.Volume". */
    private static JSONObject nested(JSONObject root, String dottedPath, boolean create) {
        JSONObject current = root;
        for (String part : dottedPath.split("\\.")) {
            JSONObject next = current.optJSONObject(part);
            if (next == null) {
                if (!create) {
                    return null;
                }
                next = new JSONObject();
                try {
                    current.put(part, next);
                } catch (Exception e) {
                    return null;
                }
            }
            current = next;
        }
        return current;
    }

    public static int getCVarInt(Context context, String dottedName, int defaultValue) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), false);
        if (parent == null) {
            return defaultValue;
        }
        return parent.optInt(dottedName.substring(dot + 1), defaultValue);
    }

    public static float getCVarFloat(Context context, String dottedName, float defaultValue) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), false);
        if (parent == null) {
            return defaultValue;
        }
        return (float) parent.optDouble(dottedName.substring(dot + 1), defaultValue);
    }

    public static boolean setCVarFloat(Context context, String dottedName, float value) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), true);
        if (parent == null) {
            return false;
        }
        try {
            parent.put(dottedName.substring(dot + 1), (double) value);
        } catch (Exception e) {
            return false;
        }
        return writeConfig(context, root);
    }

    public static String getCVarString(Context context, String dottedName, String defaultValue) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), false);
        if (parent == null) {
            return defaultValue;
        }
        return parent.optString(dottedName.substring(dot + 1), defaultValue);
    }

    public static boolean setCVarInt(Context context, String dottedName, int value) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), true);
        if (parent == null) {
            return false;
        }
        try {
            parent.put(dottedName.substring(dot + 1), value);
        } catch (Exception e) {
            return false;
        }
        return writeConfig(context, root);
    }

    public static boolean setCVarString(Context context, String dottedName, String value) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, "CVars." + dottedName.substring(0, dot), true);
        if (parent == null) {
            return false;
        }
        try {
            parent.put(dottedName.substring(dot + 1), value);
        } catch (Exception e) {
            return false;
        }
        return writeConfig(context, root);
    }

    // ------------------------------------------------- Config do motor (JSON)
    // Além dos CVars, o motor lê chaves de topo do mesmo shipofharkinian.json,
    // ex.: Window.Backend.Id / Window.Backend.Name (seleção do backend gráfico
    // em libultraship/src/ship/config/Config.cpp). Os ids espelham o enum
    // Ship::WindowBackend: 0=DX11, 1=OpenGL, 2=Metal, somente OpenGL ES.
    public static final int BACKEND_OPENGL = 1;

    public static int getConfigInt(Context context, String dottedName, int defaultValue) {
        JSONObject root = readConfig(context);
        int dot = dottedName.lastIndexOf('.');
        JSONObject parent = nested(root, dottedName.substring(0, dot), false);
        if (parent == null) {
            return defaultValue;
        }
        return parent.optInt(dottedName.substring(dot + 1), defaultValue);
    }

    public static boolean setConfigIntAndString(Context context, String dottedIntName, int intValue,
                                                String dottedStringName, String stringValue) {
        JSONObject root = readConfig(context);
        int dot = dottedIntName.lastIndexOf('.');
        JSONObject parent = nested(root, dottedIntName.substring(0, dot), true);
        if (parent == null) {
            return false;
        }
        try {
            parent.put(dottedIntName.substring(dot + 1), intValue);
            int sdot = dottedStringName.lastIndexOf('.');
            JSONObject sparent = nested(root, dottedStringName.substring(0, sdot), true);
            if (sparent == null) {
                return false;
            }
            sparent.put(dottedStringName.substring(sdot + 1), stringValue);
        } catch (Exception e) {
            return false;
        }
        return writeConfig(context, root);
    }

    /** Backend gráfico escolhido no launcher (padrão: OpenGL ES, estável). */
    public static int getGraphicsBackend(Context context) {
        return BACKEND_OPENGL; // ignora escolha antiga salva
    }

    public static boolean setGraphicsBackend(Context context, int backendId) {
        return setConfigIntAndString(context, "Window.Backend.Id", backendId,
                "Window.Backend.Name", "OpenGL");
    }

    // ------------------------------------- Abertura do jogo (um toque só)
    // O motor lê a configuração uma única vez, na inicialização
    // (InitOTR/SDL_main). Se o jogo continuar vivo em segundo plano
    // (MainActivity singleInstance, tarefa retida) e a configuração
    // gráfica mudar no launcher, trazer a tarefa antiga para a frente
    // NÃO relê o arquivo: o jogo abre com o valor antigo e a pessoa
    // precisa fechar e abrir de novo para atualizar. Para um toque só
    // bastar, o jogo roda em processo próprio (":game", manifesto),
    // grava um marcador com pid + assinatura gráfica ao abrir e apaga
    // ao fechar; o launcher compara a assinatura atual com a do jogo
    // vivo e, se mudou, encerra o processo antigo e abre um novo já
    // com a configuração nova — sem a pessoa tocar duas vezes.
    public static final String EXTRA_GRAPHICS_SIGNATURE =
            "com.dishii.soh.GRAPHICS_SIGNATURE";

    /** Assinatura só das opções gráficas (o resto do arquivo muda
     *  durante o jogo e não pode forçar reinício). */
    public static String graphicsSignature(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("backend=").append(getGraphicsBackend(context));
        String[] ints = {
                "gSettings.InterpolationFPS", "gSettings.MatchRefreshRate",
                "gSettings.MSAAValue", "gSettings.PostFilter",
                "gSettings.VsyncEnabled",
                "gSettings.AdvancedResolution.Enabled",
                "gSettings.AdvancedResolution.IgnoreAspectCorrection",
                "gEnhancements.DisableDrawDistance",
                "gEnhancements.DisableKokiriDrawDistance",
        };
        for (String name : ints) {
            sb.append('|').append(name).append('=')
                    .append(getCVarInt(context, name, Integer.MIN_VALUE));
        }
        String[] floats = {
                "gSettings.InternalResolution",
                "gSettings.AdvancedResolution.AspectRatioX",
                "gSettings.AdvancedResolution.AspectRatioY",
        };
        for (String name : floats) {
            sb.append('|').append(name).append('=')
                    .append(getCVarFloat(context, name, Float.NaN));
        }
        return sb.toString();
    }

    private static File gameMarkerFile(Context context) {
        return new File(context.getFilesDir(), "game_running.txt");
    }

    /** Chamado pela MainActivity ao abrir: pid + assinatura gráfica. */
    public static void writeGameMarker(Context context, String signature) {
        try (OutputStream out = new FileOutputStream(gameMarkerFile(context))) {
            String text = android.os.Process.myPid() + "\n"
                    + (signature == null ? "" : signature) + "\n";
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Sem marcador, o launcher só abre o jogo normalmente.
        }
    }

    public static void clearGameMarker(Context context) {
        try {
            gameMarkerFile(context).delete();
        } catch (Exception ignored) {
        }
    }

    /** {pid, assinatura} do jogo vivo, ou null se não há jogo aberto
     *  (marcador ausente ou pid morto/reaproveitado por outro app). */
    public static String[] readGameMarker(Context context) {
        File file = gameMarkerFile(context);
        if (!file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String pidLine = reader.readLine();
            String signature = reader.readLine();
            if (pidLine == null) {
                return null;
            }
            int pid = Integer.parseInt(pidLine.trim());
            if (!isGameProcessAlive(context, pid)) {
                return null;
            }
            return new String[] { String.valueOf(pid),
                    signature == null ? "" : signature };
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isGameProcessAlive(Context context, int pid) {
        if (pid <= 0) {
            return false;
        }
        // /proc/<pid>/cmdline confirma que o pid ainda é o nosso jogo
        // (e não um pid reaproveitado depois de o sistema matar o jogo).
        try (InputStream in = new FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buffer = new byte[256];
            int read = in.read(buffer);
            if (read <= 0) {
                return false;
            }
            String cmdline = new String(buffer, 0, read, StandardCharsets.UTF_8);
            return cmdline.contains(context.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------- Mods

    public static List<File> listModFiles(Context context) {
        List<File> result = new ArrayList<>();
        collectModFiles(modsDir(context), result);
        Collections.sort(result, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        return result;
    }

    private static void collectModFiles(File dir, List<File> out) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                collectModFiles(file, out);
            } else if (file.getName().toLowerCase().endsWith(".o2r")) {
                out.add(file);
            }
        }
    }

    public static String modName(File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    public static List<String> enabledMods(Context context) {
        String value = getCVarString(context, "gSettings.EnabledMods", "");
        if (value == null || value.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(value.split("\\|")));
    }

    public static boolean isModEnabled(Context context, File file) {
        return enabledMods(context).contains(modName(file));
    }

    public static boolean setModEnabled(Context context, File file, boolean enabled) {
        List<String> mods = enabledMods(context);
        String name = modName(file);
        if (enabled) {
            if (!mods.contains(name)) {
                mods.add(0, name);
            }
        } else {
            mods.remove(name);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mods.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(mods.get(i));
        }
        return setCVarString(context, "gSettings.EnabledMods", sb.toString());
    }

    /**
     * Chave única de Texturas/Mods: ligada, TODOS os pacotes da pasta mods
     * entram no jogo (EnabledMods com todos os nomes + AltAssets ligado);
     * desligada, nenhum entra. Sem seleção item a item.
     */
    public static boolean setAllModsEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(PREF_MODS_ENABLED, enabled).apply();
        StringBuilder sb = new StringBuilder();
        if (enabled) {
            for (File mod : listModFiles(context)) {
                if (sb.length() > 0) {
                    sb.append('|');
                }
                sb.append(modName(mod));
            }
        }
        boolean ok = setCVarString(context, "gSettings.EnabledMods", sb.toString());
        ok = setCVarInt(context, "gSettings.AltAssets", enabled ? 1 : 0) && ok;
        return ok;
    }

    /** Estado da chave de Texturas/Mods (migra do AltAssets antigo). */
    public static boolean areModsEnabled(Context context) {
        SharedPreferences prefs = prefs(context);
        if (prefs.contains(PREF_MODS_ENABLED)) {
            return prefs.getBoolean(PREF_MODS_ENABLED, true);
        }
        return getCVarInt(context, "gSettings.AltAssets", 1) != 0;
    }

    // ---------------------------------------------------------------- Arquivos

    public static boolean copyUriToFile(Context context, Uri uri, File destination) {
        try {
            File parent = destination.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (InputStream in = context.getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(destination)) {
                if (in == null) {
                    return false;
                }
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return destination.isFile() && destination.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static String displayName(Context context, Uri uri) {
        String name = null;
        try (android.database.Cursor cursor = context.getContentResolver()
                .query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    name = cursor.getString(index);
                }
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            String path = uri.getLastPathSegment();
            name = path != null ? new File(path).getName() : "arquivo";
        }
        return name;
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
