package com.dishii.soh;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Ponte entre a interface Ocarina Mobile e os dados reais do motor SoH.
 *
 * - A pasta de dados é a mesma usada pela MainActivity (SharedPreferences
 *   "com.dishii.soh.prefs", chave "dataRootPath", padrão /storage/emulated/0/SOH).
 * - As configurações do motor vivem em shipofharkinian.json, no formato
 *   aninhado dos CVars do libultraship: {"CVars":{"gSettings":{...}}}.
 *   É o mesmo arquivo que o menu interno do SoH lê e grava, então as opções
 *   da interface Android têm efeito real no motor na próxima inicialização.
 * - Mods/texture packs são arquivos .o2r dentro da pasta "mods", exatamente
 *   como o sistema de mods do SoH (mod_menu.cpp) espera. Ativar/desativar
 *   atualiza o CVar gSettings.EnabledMods (nomes separados por "|").
 */
public final class OcarinaData {

    public static final String PREFS_NAME = "com.dishii.soh.prefs";
    public static final String PREF_DATA_ROOT_PATH = "dataRootPath";
    public static final String PREF_TOUCH_CONTROLS_DISABLED = "touchControlsDisabled";
    public static final String PREF_TOUCH_FACE_BUTTON_LAYOUT = "touchFaceButtonLayout";
    public static final String PREF_TOUCH_LEFT_STICK_FLOATING = "touchLeftStickFloating";

    public static final String CONFIG_FILE_NAME = "shipofharkinian.json";

    private OcarinaData() {
    }

    public static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static File dataRoot(Context context) {
        String configured = prefs(context).getString(PREF_DATA_ROOT_PATH, null);
        if (configured != null && !configured.isEmpty()) {
            return new File(configured);
        }
        return new File(Environment.getExternalStorageDirectory(), "SOH");
    }

    public static File modsDir(Context context) {
        return new File(dataRoot(context), "mods");
    }

    public static File configFile(Context context) {
        return new File(dataRoot(context), CONFIG_FILE_NAME);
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
