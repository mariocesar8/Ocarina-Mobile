package com.dishii.soh;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Exportação de log/debug do Ocarina Mobile (Configurações → Exportar log).
 *
 * Gera OcarinaMobile/logs/ocarina-log-AAAAMMDD-HHMMSS.txt com data/hora,
 * aparelho, Android, versão do app, configurações relevantes e, se houver,
 * as últimas linhas do log do motor e o resumo de desempenho da última
 * sessão com o painel ligado. Sem dados pessoais, sem ROM, sem tokens,
 * sem caminho completo de arquivos do usuário além da pasta do app.
 */
public final class OcarinaLogExport {

    private static final int MAX_ENGINE_LOG_LINES = 200;

    private OcarinaLogExport() {
    }

    /** Gera o arquivo e devolve ele, ou null se não conseguiu gravar. */
    public static File export(Context context) {
        try {
            File logsDir = new File(OcarinaData.dataRoot(context), "logs");
            if (!logsDir.exists() && !logsDir.mkdirs()) {
                return null;
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(new Date());
            File out = new File(logsDir, "ocarina-log-" + stamp + ".txt");
            try (Writer writer = new OutputStreamWriter(
                    new FileOutputStream(out), StandardCharsets.UTF_8)) {
                writer.write(buildReport(context));
            }
            return out.isFile() ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Intent de compartilhar o log como texto (sem FileProvider: o conteúdo
     * vai no corpo, então funciona em qualquer app de mensagem/e-mail).
     */
    public static Intent shareIntent(Context context, File logFile) {
        String text = readWholeFile(logFile);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT,
                "Log de debug — Ocarina Mobile");
        intent.putExtra(Intent.EXTRA_TEXT, text);
        return Intent.createChooser(intent, "Compartilhar log");
    }

    private static String readWholeFile(File file) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private static String buildReport(Context context) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("Ocarina Mobile — log de debug\n");
        sb.append("Gerado em: ").append(new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                .append('\n');
        sb.append("Aparelho: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("App: ").append(appVersion(context)).append('\n');
        sb.append("Núcleos de CPU: ")
                .append(Runtime.getRuntime().availableProcessors())
                .append('\n');

        sb.append("\n--- Configurações ---\n");
        int fps = OcarinaData.getCVarInt(
                context, "gSettings.InterpolationFPS", 20);
        boolean match = OcarinaData.getCVarInt(
                context, "gSettings.MatchRefreshRate", 0) != 0;
        sb.append("FPS (interpolação): ")
                .append(match ? "acompanhar a tela" : String.valueOf(fps))
                .append('\n');
        int backend = OcarinaData.getGraphicsBackend(context);
        sb.append("API gráfica: ").append(
                backend == OcarinaData.BACKEND_VULKAN_BETA
                        ? "Vulkan (MUITO EXPERIMENTAL)" : "OpenGL ES")
                .append('\n');
        sb.append("Resolução interna: ").append(Math.round(
                OcarinaData.getCVarFloat(
                        context, "gSettings.InternalResolution", 1.0f) * 100))
                .append("%\n");
        sb.append("MSAA: ").append(OcarinaData.getCVarInt(
                context, "gSettings.MSAAValue", 1)).append('\n');
        sb.append("VSync: ").append(OcarinaData.getCVarInt(
                context, "gSettings.VsyncEnabled", 1) != 0
                ? "ligado" : "desligado").append('\n');
        int drawDistance = OcarinaData.getCVarInt(
                context, "gEnhancements.DisableDrawDistance", 1);
        sb.append("Distância de renderização: ").append(
                drawDistance <= 1 ? "Original" : drawDistance + "x")
                .append('\n');
        sb.append("Volume principal: ").append(OcarinaData.getCVarInt(
                context, "gSettings.Volume.Master", 100)).append("%\n");

        SharedPreferences prefs = OcarinaData.prefs(context);
        sb.append("Tema dos controles: ").append(
                prefs.getInt(OcarinaData.PREF_CONTROLS_THEME,
                        OcarinaData.CONTROLS_THEME_ZELDA)
                        == OcarinaData.CONTROLS_THEME_N64
                        ? "Nintendo 64" : "Zelda").append('\n');
        sb.append("Analógico: ").append(stickModeName(
                OcarinaData.getStickMode(context))).append('\n');
        sb.append("Visibilidade dos controles: ").append(
                visibilityName(OcarinaData.getControlsVisibilityMode(context)))
                .append('\n');
        sb.append("Painel de desempenho: ").append(
                prefs.getBoolean(OcarinaData.PREF_PERF_PANEL, false)
                        ? "ligado" : "desligado").append('\n');
        sb.append("Dados do jogo extraídos: ").append(
                OcarinaData.hasExtractedGameData(context) ? "sim" : "não")
                .append('\n');
        sb.append("Mods ativos: ").append(
                OcarinaData.enabledMods(context).size()).append('\n');

        // O painel roda no processo do jogo (":game"), que morre ao
        // voltar ao launcher: o resumo vai para arquivo na pasta de
        // dados (gravado durante a sessao), nao so SharedPreferences.
        String lastSession = readSmallFile(
                new File(OcarinaData.dataRoot(context),
                        "perf_last_session.txt"));
        if (lastSession == null || lastSession.isEmpty()) {
            lastSession = prefs.getString(
                    OcarinaData.PREF_PERF_LAST_SESSION, null);
        }
        sb.append("\n--- Desempenho (última sessão com painel ligado) ---\n");
        sb.append(lastSession != null && !lastSession.isEmpty()
                ? lastSession
                : "Sem dados. Ligue o painel de desempenho em "
                        + "Configurações → Gráficos, jogue um pouco e "
                        + "exporte de novo.")
                .append('\n');

        String vulkanStatus = readSmallFile(
                new File(OcarinaData.dataRoot(context),
                        "vulkan_status.txt"));
        if (vulkanStatus != null && !vulkanStatus.isEmpty()) {
            sb.append("\n--- Última tentativa Vulkan ---\n")
                    .append(vulkanStatus.trim()).append('\n');
        }

        sb.append("\n--- Log do motor (últimas ")
                .append(MAX_ENGINE_LOG_LINES).append(" linhas) ---\n");
        String engineLog = tailEngineLog(context);
        sb.append(engineLog != null ? engineLog
                : "Nenhum arquivo de log do motor encontrado na pasta "
                        + "do app.\n");
        return sb.toString();
    }

    private static String appVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info.versionName + " (código " + info.versionCode + ")";
        } catch (Exception e) {
            return "desconhecida";
        }
    }

    private static String stickModeName(int mode) {
        switch (mode) {
            case OcarinaData.STICK_MODE_FIXED:
                return "fixo";
            case OcarinaData.STICK_MODE_INVISIBLE:
                return "invisível";
            default:
                return "flutuante";
        }
    }

    private static String visibilityName(int mode) {
        switch (mode) {
            case OcarinaData.CONTROLS_VISIBILITY_SHOW:
                return "sempre mostrar";
            case OcarinaData.CONTROLS_VISIBILITY_HIDE:
                return "sempre ocultar";
            default:
                return "automático (oculta com gamepad)";
        }
    }

    /**
     * Últimas linhas do log do motor. O motor (spdlog rotativo, ver
     * Context::InitLogging no libultraship) grava em
     * {@code <pasta do app>/logs/Ship of Harkinian.log} (rotações
     * {@code .1.log}, {@code .2.log}...). Antes o exportador só olhava
     * a raiz da pasta, nunca achava esse arquivo e o relatório saía com
     * "Nenhum arquivo de log do motor encontrado". Agora procura na
     * subpasta logs/ (e na raiz, por segurança) o .log mais recente.
     * Caminhos absolutos são apagados das linhas: sem dado pessoal.
     */
    private static String readSmallFile(File file) {
        try {
            if (!file.isFile() || file.length() > 65536) {
                return null;
            }
            return new String(java.nio.file.Files.readAllBytes(
                    file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static String tailEngineLog(Context context) {
        File root = OcarinaData.dataRoot(context);
        File newest = newestLogFile(new File(root, "logs"));
        File rootNewest = newestLogFile(root);
        if (rootNewest != null && (newest == null
                || rootNewest.lastModified() > newest.lastModified())) {
            newest = rootNewest;
        }
        if (newest == null) {
            return null;
        }
        ArrayDeque<String> tail = new ArrayDeque<>();
        try (RandomAccessFile raf = new RandomAccessFile(newest, "r")) {
            // O log rotativo pode ter até 10 MB; ler só o fim dele.
            long length = raf.length();
            long start = Math.max(0, length - 256 * 1024);
            byte[] chunk = new byte[(int) (length - start)];
            raf.seek(start);
            raf.readFully(chunk);
            String[] lines = new String(chunk, StandardCharsets.UTF_8)
                    .split("\n");
            // A primeira linha pode estar cortada do meio; descarta.
            for (int i = start > 0 ? 1 : 0; i < lines.length; i++) {
                String line = lines[i].replace("\r", "");
                tail.addLast(sanitize(line, root));
                if (tail.size() > MAX_ENGINE_LOG_LINES) {
                    tail.removeFirst();
                }
            }
        } catch (Exception e) {
            return null;
        }
        if (tail.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append('(').append(newest.getName()).append(")\n");
        for (String line : tail) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static File newestLogFile(File dir) {
        File newest = null;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()
                        && file.getName().toLowerCase(Locale.US)
                                .endsWith(".log")
                        && (newest == null
                                || file.lastModified() > newest.lastModified())) {
                    newest = file;
                }
            }
        }
        return newest;
    }

    /** Apaga caminhos absolutos (pasta do app/armazenamento) da linha. */
    private static String sanitize(String line, File root) {
        String clean = line.replace(root.getAbsolutePath(), "<pasta do app>");
        clean = clean.replace("/storage/emulated/0", "<armazenamento>");
        clean = clean.replace("/sdcard", "<armazenamento>");
        return clean;
    }
}
