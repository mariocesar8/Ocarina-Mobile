package com.dishii.soh;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Preparação dos arquivos de suporte do jogo, em Java puro, para rodar no
 * launcher (serviço em segundo plano) antes de qualquer entrada no motor:
 * cria a pasta raiz e mods/, copia a árvore assets/extractor do APK,
 * copia o soh.o2r embutido e grava o marcador de versão por último.
 *
 * É a mesma preparação que a MainActivity fazia ao abrir o jogo; ela
 * continua lá como rede de segurança, mas no fluxo normal quem prepara é
 * a tela inicial, com barrinha de progresso real (arquivos copiados).
 * Cada arquivo é copiado para ".part" e renomeado, então um processo
 * morto no meio nunca deixa arquivo parcial parecendo pronto, e retomar
 * pula o que já está completo.
 */
public final class OcarinaPreparation {

    private static final String TAG = "OcarinaMobile";
    static final String SUPPORT_FILES_VERSION_MARKER = ".android_support_files_version";
    // Mesmo valor da MainActivity: mudar aqui exige mudar lá (e vice-versa).
    static final String SUPPORT_FILES_VERSION = "soh-android-support-1";
    private static final String PREF_LEGACY_DATA_MIGRATION_COMPLETE =
            "legacyDataMigrationComplete";

    public interface ProgressListener {
        /** percent 0–100; stage é o texto mostrado na tela/notificação. */
        void onProgress(int percent, String stage);
    }

    private OcarinaPreparation() {
    }

    /** Critério forte de "preparado": marcador atual + assets + soh.o2r do APK atual. */
    public static boolean isPrepared(Context context) {
        File root = OcarinaData.dataRoot(context);
        if (!isMarkerCurrent(root)) {
            return false;
        }
        File extractorDir = new File(root, "assets/extractor");
        String[] extractorFiles = extractorDir.list();
        if (!extractorDir.isDirectory() || extractorFiles == null
                || extractorFiles.length == 0) {
            return false;
        }
        if (hasBundledSohO2r(context)) {
            if (!new File(root, "soh.o2r").isFile()) {
                return false;
            }
            int stored = OcarinaData.prefs(context).getInt("sohO2rAppVersion", 0);
            if (stored != BuildConfig.VERSION_CODE) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasBundledSohO2r(Context context) {
        try {
            String[] assets = context.getAssets().list("");
            if (assets != null) {
                for (String asset : assets) {
                    if ("soh.o2r".equals(asset)) {
                        return true;
                    }
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Não foi possível listar os assets", e);
        }
        return false;
    }

    private static boolean isMarkerCurrent(File root) {
        File marker = new File(root, SUPPORT_FILES_VERSION_MARKER);
        if (!marker.isFile()) {
            return false;
        }
        try (InputStream in = new FileInputStream(marker)) {
            byte[] buffer = new byte[(int) Math.min(marker.length(), 256)];
            int read = in.read(buffer);
            return read > 0 && SUPPORT_FILES_VERSION.equals(
                    new String(buffer, 0, read).trim());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Roda a preparação inteira (bloqueante; chamar fora da thread de UI).
     * Retorna null em sucesso ou uma mensagem de erro em português.
     */
    public static String prepare(Context context, ProgressListener listener) {
        File root = OcarinaData.dataRoot(context);
        try {
            listener.onProgress(1, "Preparando arquivos do jogo…");
            if (!root.isDirectory() && !root.mkdirs()) {
                return "Não consegui criar a pasta do jogo. Confira a "
                        + "permissão de armazenamento.";
            }
            File mods = OcarinaData.modsDir(context);
            if (!mods.isDirectory() && !mods.mkdirs()) {
                return "Não consegui criar a pasta mods.";
            }

            if (!isMarkerCurrent(root)) {
                // Arquivos de suporte de outra versão: apaga só o suporte
                // (nunca oot.o2r/oot-mq.o2r, que são os dados da ROM).
                deleteIfExists(new File(root, "soh.otr"));
                deleteIfExists(new File(root, "oot.otr"));
                deleteIfExists(new File(root, "oot-mq.otr"));
                deleteIfExists(new File(root, "soh.o2r"));
                deleteRecursive(new File(root, "assets"));
                deleteIfExists(new File(root, SUPPORT_FILES_VERSION_MARKER));
            }

            migrateLegacyAppData(context, root);

            // Árvore assets/extractor: conta os arquivos antes para o
            // progresso ser real (arquivos copiados / total).
            List<String> assetFiles = new ArrayList<>();
            collectAssetFiles(context.getAssets(), "assets", assetFiles);
            int total = Math.max(1, assetFiles.size());
            int done = 0;
            int lastPercent = -1;
            for (String assetPath : assetFiles) {
                File destination = new File(root, assetPath);
                if (!destination.isFile()) {
                    copyAssetAtomically(context, assetPath, destination);
                }
                done++;
                int percent = 2 + (int) (done * 88L / total);
                if (percent != lastPercent) {
                    lastPercent = percent;
                    listener.onProgress(percent,
                            "Preparando arquivos do jogo… " + done + "/" + total);
                }
            }

            listener.onProgress(92, "Preparando arquivos do jogo…");
            if (hasBundledSohO2r(context)) {
                copyAssetAtomically(context, "soh.o2r", new File(root, "soh.o2r"));
                OcarinaData.prefs(context).edit()
                        .putInt("sohO2rAppVersion", BuildConfig.VERSION_CODE)
                        .apply();
            }

            // Marcador por último: ele é o selo de "preparação completa".
            File marker = new File(root, SUPPORT_FILES_VERSION_MARKER);
            try (OutputStream out = new FileOutputStream(marker)) {
                out.write(SUPPORT_FILES_VERSION.getBytes("UTF-8"));
            }
            listener.onProgress(100, "Arquivos do jogo preparados.");
            return null;
        } catch (IOException e) {
            Log.e(TAG, "Falha na preparação dos arquivos", e);
            return "Falha ao preparar os arquivos do jogo: " + e.getMessage();
        }
    }

    private static void collectAssetFiles(AssetManager assets, String path,
                                          List<String> out) throws IOException {
        String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            out.add(path);
            return;
        }
        for (String child : children) {
            collectAssetFiles(assets, path + "/" + child, out);
        }
    }

    /** Copia um asset para destino.part e renomeia (publicação atômica). */
    private static void copyAssetAtomically(Context context, String assetPath,
                                            File destination) throws IOException {
        File parent = destination.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Não consegui criar " + parent.getAbsolutePath());
        }
        File part = new File(destination.getAbsolutePath() + ".part");
        try (InputStream in = context.getAssets().open(assetPath);
             OutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        if (destination.exists() && !destination.delete()) {
            throw new IOException("Não consegui substituir " + destination.getName());
        }
        if (!part.renameTo(destination)) {
            throw new IOException("Não consegui finalizar " + destination.getName());
        }
    }

    /**
     * Migração de saves antigos (pasta interna do app), sem sobrescrever —
     * mesma lógica que a MainActivity rodava na preparação dela.
     */
    private static void migrateLegacyAppData(Context context, File root) {
        SharedPreferences prefs = OcarinaData.prefs(context);
        if (prefs.getBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, false)) {
            return;
        }
        File sourceOldRoot = context.getExternalFilesDir(null);
        File sourceSavesDir = sourceOldRoot == null
                ? null : new File(sourceOldRoot, "Save");
        if (sourceOldRoot == null || sourceSavesDir == null
                || !sourceSavesDir.isDirectory()) {
            prefs.edit().putBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, true).apply();
            return;
        }
        File[] sourceFiles = sourceOldRoot.listFiles();
        if (sourceFiles != null) {
            for (File file : sourceFiles) {
                String name = file.getName();
                if (name.equals("assets") || name.equals("soh.otr")
                        || name.equals("oot-mq.otr") || name.equals("oot.otr")
                        || name.equals("soh.o2r") || name.equals("oot-mq.o2r")
                        || name.equals("oot.o2r")) {
                    continue;
                }
                File dest = new File(root, name);
                try {
                    if (file.isDirectory()) {
                        AssetCopyUtil.copyDirectoryNoOverwrite(file, dest);
                    } else {
                        AssetCopyUtil.copyFileNoOverwrite(file, dest);
                    }
                } catch (IOException e) {
                    Log.e(TAG, "Falha ao migrar dado antigo: " + name, e);
                }
            }
        }
        prefs.edit().putBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, true).apply();
    }

    private static void deleteIfExists(File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Não consegui apagar " + file.getAbsolutePath());
        }
    }

    private static void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        deleteIfExists(file);
    }
}
