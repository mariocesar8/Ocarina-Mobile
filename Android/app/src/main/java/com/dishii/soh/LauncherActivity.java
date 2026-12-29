package com.dishii.soh;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

/**
 * Interface principal do Ocarina Mobile.
 *
 * Esta Activity é apenas a experiência Android (tela inicial, arquivos,
 * texturas/mods e configurações). O jogo em si continua sendo executado pela
 * MainActivity existente, que estende SDLActivity, carrega SDL2 + libsoh.so
 * e chama SDL_main. Nada do motor foi substituído: o botão "Iniciar jogo"
 * abre a MainActivity real, e as configurações gravadas aqui vão para o
 * mesmo shipofharkinian.json (CVars) que o menu interno do SoH utiliza.
 */
public class LauncherActivity extends Activity {

    private static final int REQUEST_IMPORT_ROM = 1001;
    private static final int REQUEST_IMPORT_MOD = 1002;

    private static final int COLOR_BG_TOP = Color.rgb(10, 26, 18);
    private static final int COLOR_BG_BOTTOM = Color.rgb(4, 10, 8);
    private static final int COLOR_CARD = Color.argb(235, 18, 38, 28);
    private static final int COLOR_CARD_BORDER = Color.rgb(120, 96, 40);
    private static final int COLOR_GOLD = Color.rgb(216, 178, 90);
    private static final int COLOR_GOLD_DARK = Color.rgb(146, 112, 42);
    private static final int COLOR_TEXT = Color.rgb(240, 234, 214);
    private static final int COLOR_MUTED = Color.rgb(178, 186, 168);
    private static final int COLOR_OK = Color.rgb(126, 211, 141);
    private static final int COLOR_MISSING = Color.rgb(232, 160, 120);

    private String currentScreen = "home";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        showHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Atualiza status (arquivos/mods) ao voltar do jogo ou de outra tela.
        showScreen(currentScreen);
    }

    @Override
    public void onBackPressed() {
        if (!"home".equals(currentScreen)) {
            showHome();
        } else {
            super.onBackPressed();
        }
    }

    private void showScreen(String screen) {
        currentScreen = screen;
        if ("files".equals(screen)) {
            showFiles();
        } else if ("mods".equals(screen)) {
            showMods();
        } else if ("settings".equals(screen)) {
            showSettings();
        } else if ("about".equals(screen)) {
            showAbout();
        } else {
            showHome();
        }
    }

    // ------------------------------------------------------------ Tela inicial

    private void showHome() {
        currentScreen = "home";
        LinearLayout root = screenRoot();

        TextView emblem = text("▲", 44, COLOR_GOLD, true);
        emblem.setGravity(Gravity.CENTER);
        root.addView(emblem);

        TextView title = text("OCARINA MOBILE", 32, COLOR_GOLD, true);
        title.setGravity(Gravity.CENTER);
        title.setLetterSpacing(0.08f);
        root.addView(title);

        TextView subtitle = text("Uma experiência Android para o motor Ship of Harkinian",
                14, COLOR_MUTED, false);
        subtitle.setGravity(Gravity.CENTER);
        root.addView(subtitle);
        root.addView(spacer(18));

        root.addView(statusCard());
        root.addView(spacer(18));

        Button play = primaryButton("▶  INICIAR JOGO");
        play.setOnClickListener(v -> startGame());
        root.addView(play);
        root.addView(spacer(12));

        root.addView(menuButton("Arquivos do jogo",
                "Importar e verificar os arquivos necessários",
                v -> showFiles()));
        root.addView(menuButton("Texturas e modificações",
                "Gerenciar pacotes .o2r na pasta mods",
                v -> showMods()));
        root.addView(menuButton("Configurações",
                "FPS, áudio, controles touchscreen e mais",
                v -> showSettings()));
        root.addView(menuButton("Sobre",
                "Versão, motor e créditos",
                v -> showAbout()));

        root.addView(spacer(16));
        TextView version = text("Ocarina Mobile 0.2.0-alpha  •  Motor SoH 9.2.3",
                12, COLOR_MUTED, false);
        version.setGravity(Gravity.CENTER);
        root.addView(version);

        setContentView(scroll(root));
    }

    private void startGame() {
        // Cadeia real existente: MainActivity -> SDLActivity -> SDL2/libsoh.so -> SDL_main.
        Intent intent = new Intent(this, MainActivity.class);
        startActivity(intent);
    }

    private LinearLayout statusCard() {
        LinearLayout card = card();
        card.addView(text("Estado do jogo", 16, COLOR_GOLD, true));
        File root = OcarinaData.dataRoot(this);
        card.addView(statusLine("Pasta de dados", root.getAbsolutePath(),
                root.isDirectory()));
        card.addView(statusLine("soh.o2r (recursos do motor)",
                fileState(new File(root, "soh.o2r")),
                new File(root, "soh.o2r").isFile()));
        boolean hasGameArchive = new File(root, "oot.o2r").isFile()
                || new File(root, "oot-mq.o2r").isFile();
        boolean hasRom = hasRomFile(root);
        card.addView(statusLine("Dados do jogo extraídos (oot.o2r)",
                hasGameArchive ? "pronto" : (hasRom ? "ROM presente, extração na 1ª abertura" : "ausente"),
                hasGameArchive || hasRom));
        List<File> mods = OcarinaData.listModFiles(this);
        card.addView(statusLine("Pacotes de texturas/mods",
                mods.size() + " pacote(s) na pasta mods", true));
        if (!OcarinaData.hasStoragePermission()) {
            card.addView(spacer(8));
            card.addView(text("Permissão de armazenamento pendente: o jogo pode não "
                    + "enxergar a pasta de dados.", 13, COLOR_MISSING, false));
        }
        return card;
    }

    private boolean hasRomFile(File root) {
        File[] files = root.listFiles();
        if (files == null) {
            return false;
        }
        for (File file : files) {
            String name = file.getName().toLowerCase();
            if (name.endsWith(".z64") || name.endsWith(".n64") || name.endsWith(".v64")) {
                return true;
            }
        }
        return false;
    }

    private String fileState(File file) {
        return file.isFile() ? "presente (" + OcarinaData.formatSize(file.length()) + ")" : "ausente";
    }

    // --------------------------------------------------------------- Arquivos

    private void showFiles() {
        currentScreen = "files";
        LinearLayout root = screenRoot();
        root.addView(header("Arquivos do jogo",
                "Você fornece seus próprios arquivos. Nenhuma ROM é incluída no aplicativo."));
        root.addView(spacer(12));
        root.addView(statusCard());
        root.addView(spacer(14));

        if (!OcarinaData.hasStoragePermission()) {
            Button permission = primaryButton("Permitir acesso ao armazenamento");
            permission.setOnClickListener(v -> requestStoragePermission());
            root.addView(permission);
            root.addView(spacer(10));
        }

        Button importRom = primaryButton("Importar arquivo do jogo (.z64/.n64/.v64)");
        importRom.setOnClickListener(v -> openPicker(REQUEST_IMPORT_ROM));
        root.addView(importRom);
        root.addView(spacer(10));
        root.addView(text("O arquivo importado é copiado para a pasta de dados como OOT.z64. "
                + "Na primeira abertura do jogo, o extrator do próprio SoH gera o oot.o2r a partir dele. "
                + "Se o oot.o2r já existir, nenhuma importação é necessária.", 13, COLOR_MUTED, false));
        root.addView(spacer(14));
        root.addView(backButton());
        setContentView(scroll(root));
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        }
    }

    private void openPicker(int requestCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, requestCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        String name = OcarinaData.displayName(this, uri);
        if (requestCode == REQUEST_IMPORT_ROM) {
            String lower = name.toLowerCase();
            if (!lower.endsWith(".z64") && !lower.endsWith(".n64") && !lower.endsWith(".v64")) {
                toast("Arquivo não reconhecido. Selecione um .z64, .n64 ou .v64.");
                return;
            }
            File destination = new File(OcarinaData.dataRoot(this), "OOT.z64");
            copyInBackground(uri, destination, "Arquivo do jogo importado. Abra o jogo para concluir a extração.");
        } else if (requestCode == REQUEST_IMPORT_MOD) {
            if (!name.toLowerCase().endsWith(".o2r")) {
                toast("Pacote não reconhecido. Selecione um arquivo .o2r.");
                return;
            }
            File destination = new File(OcarinaData.modsDir(this), name);
            copyInBackground(uri, destination, "Pacote importado para a pasta mods.");
        }
    }

    private void copyInBackground(Uri uri, File destination, String successMessage) {
        toast("Copiando arquivo…");
        new Thread(() -> {
            boolean ok = OcarinaData.copyUriToFile(this, uri, destination);
            runOnUiThread(() -> {
                toast(ok ? successMessage
                        : "Não foi possível copiar. Verifique a permissão de armazenamento.");
                showScreen(currentScreen);
            });
        }).start();
    }

    // ------------------------------------------------------------------- Mods

    private void showMods() {
        currentScreen = "mods";
        LinearLayout root = screenRoot();
        root.addView(header("Texturas e modificações",
                "Pacotes .o2r ficam na pasta mods e usam o sistema de mods do próprio SoH. "
                        + "Ativar ou desativar vale na próxima abertura do jogo."));
        root.addView(spacer(12));

        boolean altAssets = OcarinaData.getCVarInt(this, "gSettings.AltAssets", 1) != 0;
        root.addView(switchRow("Recursos alternativos (texturas/mods)",
                "CVar gSettings.AltAssets do motor", altAssets,
                checked -> {
                    OcarinaData.setCVarInt(this, "gSettings.AltAssets", checked ? 1 : 0);
                    toast("Vale na próxima abertura do jogo.");
                }));
        root.addView(spacer(12));

        Button importMod = primaryButton("Importar pacote (.o2r)");
        importMod.setOnClickListener(v -> openPicker(REQUEST_IMPORT_MOD));
        root.addView(importMod);
        root.addView(spacer(14));

        List<File> mods = OcarinaData.listModFiles(this);
        if (mods.isEmpty()) {
            LinearLayout card = card();
            card.addView(text("Nenhum pacote encontrado", 15, COLOR_TEXT, true));
            card.addView(text("Importe um texture pack ou mod em formato .o2r. "
                    + "Ele será copiado para " + OcarinaData.modsDir(this).getAbsolutePath() + ".",
                    13, COLOR_MUTED, false));
            root.addView(card);
        } else {
            for (File mod : mods) {
                boolean enabled = OcarinaData.isModEnabled(this, mod);
                root.addView(switchRow(OcarinaData.modName(mod),
                        OcarinaData.formatSize(mod.length()) + "  •  " + mod.getName(),
                        enabled,
                        checked -> {
                            OcarinaData.setModEnabled(this, mod, checked);
                            toast((checked ? "Ativado: " : "Desativado: ")
                                    + OcarinaData.modName(mod)
                                    + ". Vale na próxima abertura do jogo.");
                        }));
                root.addView(spacer(8));
            }
        }
        root.addView(spacer(10));
        root.addView(backButton());
        setContentView(scroll(root));
    }

    // ----------------------------------------------------------- Configurações

    private void showSettings() {
        currentScreen = "settings";
        LinearLayout root = screenRoot();
        root.addView(header("Configurações",
                "Opções reais do motor, gravadas no shipofharkinian.json (CVars). "
                        + "Valem na próxima abertura do jogo."));
        root.addView(spacer(12));

        LinearLayout fpsCard = card();
        fpsCard.addView(text("Taxa de quadros (interpolação)", 16, COLOR_GOLD, true));
        int fps = OcarinaData.getCVarInt(this, "gSettings.InterpolationFPS", 20);
        boolean matchRefresh = OcarinaData.getCVarInt(this, "gSettings.MatchRefreshRate", 0) != 0;
        fpsCard.addView(text(matchRefresh
                        ? "Atual: acompanhar a tela (Match Refresh Rate)"
                        : "Atual: " + (fps == 20 ? "Original (20)" : fps + " FPS"),
                13, COLOR_MUTED, false));
        fpsCard.addView(spacer(8));
        LinearLayout fpsRow = new LinearLayout(this);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] modes = {20, 30, 60, 90, 120};
        for (int mode : modes) {
            Button button = smallButton(mode == 20 ? "Original" : String.valueOf(mode));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarInt(this, "gSettings.InterpolationFPS", mode);
                OcarinaData.setCVarInt(this, "gSettings.MatchRefreshRate", 0);
                toast("FPS definido para " + (mode == 20 ? "Original (20)" : mode)
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            fpsRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        fpsCard.addView(fpsRow);
        fpsCard.addView(spacer(6));
        fpsCard.addView(text("A simulação do jogo não é acelerada: o SoH interpola os quadros. "
                + "O resultado real é limitado pela tela do aparelho e pelo desempenho; "
                + "90/120 só aparecem em telas e hardware compatíveis.", 12, COLOR_MUTED, false));
        root.addView(fpsCard);
        root.addView(spacer(10));

        root.addView(switchRow("Acompanhar taxa da tela",
                "CVar gSettings.MatchRefreshRate", matchRefresh,
                checked -> {
                    OcarinaData.setCVarInt(this, "gSettings.MatchRefreshRate", checked ? 1 : 0);
                    showSettings();
                }));
        root.addView(spacer(10));

        LinearLayout audioCard = card();
        int volume = OcarinaData.getCVarInt(this, "gSettings.Volume.Master", 100);
        TextView volumeLabel = text("Volume principal: " + volume + "%", 15, COLOR_TEXT, true);
        audioCard.addView(volumeLabel);
        SeekBar seek = new SeekBar(this);
        seek.setMax(100);
        seek.setProgress(volume);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                volumeLabel.setText("Volume principal: " + progress + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                OcarinaData.setCVarInt(LauncherActivity.this,
                        "gSettings.Volume.Master", seekBar.getProgress());
                toast("Volume salvo. Vale na próxima abertura do jogo.");
            }
        });
        audioCard.addView(seek);
        root.addView(audioCard);
        root.addView(spacer(10));

        SharedPreferences prefs = OcarinaData.prefs(this);
        boolean touchEnabled = !prefs.getBoolean(OcarinaData.PREF_TOUCH_CONTROLS_DISABLED, false);
        root.addView(switchRow("Controles touchscreen",
                "Mesma preferência usada pela tela do jogo", touchEnabled,
                checked -> prefs.edit()
                        .putBoolean(OcarinaData.PREF_TOUCH_CONTROLS_DISABLED, !checked)
                        .apply()));
        root.addView(spacer(10));

        boolean floating = prefs.getBoolean(OcarinaData.PREF_TOUCH_LEFT_STICK_FLOATING, true);
        root.addView(switchRow("Analógico esquerdo flutuante",
                "O stick aparece onde o dedo toca", floating,
                checked -> prefs.edit()
                        .putBoolean(OcarinaData.PREF_TOUCH_LEFT_STICK_FLOATING, checked)
                        .apply()));
        root.addView(spacer(10));

        LinearLayout layoutCard = card();
        layoutCard.addView(text("Layout dos botões de ação", 15, COLOR_TEXT, true));
        int layout = prefs.getInt(OcarinaData.PREF_TOUCH_FACE_BUTTON_LAYOUT, 0);
        String[] layouts = {"ABXY", "BAYX", "GameCube"};
        LinearLayout layoutRow = new LinearLayout(this);
        layoutRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < layouts.length; i++) {
            final int value = i;
            Button button = smallButton(layouts[i] + (layout == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                prefs.edit().putInt(OcarinaData.PREF_TOUCH_FACE_BUTTON_LAYOUT, value).apply();
                showSettings();
            });
            layoutRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        layoutCard.addView(layoutRow);
        layoutCard.addView(text("Controles físicos Bluetooth/USB continuam pelo SDL, "
                + "como no port original. Personalização de posição/tamanho dos botões "
                + "ainda não foi implementada.", 12, COLOR_MUTED, false));
        root.addView(layoutCard);
        root.addView(spacer(14));
        root.addView(backButton());
        setContentView(scroll(root));
    }

    // ------------------------------------------------------------------ Sobre

    private void showAbout() {
        currentScreen = "about";
        LinearLayout root = screenRoot();
        root.addView(header("Sobre", ""));
        root.addView(spacer(12));
        LinearLayout card = card();
        card.addView(text("Ocarina Mobile 0.2.0-alpha", 17, COLOR_GOLD, true));
        card.addView(spacer(6));
        card.addView(text("Aplicativo Android independente baseado no motor "
                + "Ship of Harkinian (SoH 9.2.3, port Android da base Linkzenic), "
                + "com libultraship, SDL2 e OpenGL ES.", 14, COLOR_TEXT, false));
        card.addView(spacer(8));
        card.addView(text("A interface Ocarina Mobile é separada da tela do jogo: "
                + "esta tela inicial organiza arquivos, pacotes e configurações, "
                + "e o botão Iniciar jogo abre a MainActivity/SDL original, sem simulação.",
                14, COLOR_TEXT, false));
        card.addView(spacer(8));
        card.addView(text("Nenhum arquivo de jogo protegido é incluído no APK. "
                + "O usuário fornece seus próprios arquivos. Créditos e licenças do SoH, "
                + "libultraship e demais componentes são mantidos no repositório.",
                14, COLOR_MUTED, false));
        root.addView(card);
        root.addView(spacer(14));
        root.addView(backButton());
        setContentView(scroll(root));
    }

    // ------------------------------------------------------------------- UI

    private interface ToggleListener {
        void onToggle(boolean checked);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout screenRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{COLOR_BG_TOP, COLOR_BG_BOTTOM});
        root.setBackground(bg);
        return root;
    }

    private ScrollView scroll(LinearLayout root) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout header(String title, String subtitle) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(text(title, 26, COLOR_GOLD, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            box.addView(text(subtitle, 13, COLOR_MUTED, false));
        }
        return box;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), COLOR_CARD_BORDER);
        card.setBackground(bg);
        return card;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return view;
    }

    private View spacer(int heightDp) {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)));
        return view;
    }

    private TextView statusLine(String label, String value, boolean ok) {
        TextView view = text((ok ? "● " : "○ ") + label + ": " + value, 13,
                ok ? COLOR_TEXT : COLOR_MISSING, false);
        view.setPadding(0, dp(3), 0, dp(3));
        return view;
    }

    private Button primaryButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(Color.rgb(24, 18, 4));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{COLOR_GOLD, COLOR_GOLD_DARK});
        bg.setCornerRadius(dp(14));
        button.setBackground(bg);
        button.setPadding(dp(16), dp(14), dp(16), dp(14));
        return button;
    }

    private Button smallButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTextColor(COLOR_TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(200, 30, 54, 40));
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), COLOR_CARD_BORDER);
        button.setBackground(bg);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        button.setLayoutParams(params);
        return button;
    }

    private Button menuButton(String title, String subtitle, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title + "\n" + subtitle);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(COLOR_TEXT);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_CARD);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), COLOR_CARD_BORDER);
        button.setBackground(bg);
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, 0, dp(10));
        button.setLayoutParams(params);
        return button;
    }

    private LinearLayout switchRow(String title, String subtitle, boolean checked,
                                   ToggleListener listener) {
        LinearLayout card = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title, 15, COLOR_TEXT, true));
        labels.addView(text(subtitle, 12, COLOR_MUTED, false));
        row.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> listener.onToggle(isChecked));
        row.addView(toggle);
        card.addView(row);
        return card;
    }

    private Button backButton() {
        Button button = smallButton("← Voltar");
        button.setOnClickListener(v -> showHome());
        return button;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
