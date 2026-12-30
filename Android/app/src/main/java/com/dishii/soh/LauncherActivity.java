package com.dishii.soh;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaPlayer;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * Interface principal do Ocarina Mobile.
 *
 * Esta Activity é apenas a experiência Android (tela inicial, arquivos,
 * texturas/mods e configurações). O jogo em si continua sendo executado pela
 * MainActivity existente, que estende SDLActivity e chama SDL_main. Nada do
 * motor foi substituído: o botão "Iniciar jogo" abre a MainActivity real, e
 * as configurações gravadas aqui vão para o mesmo arquivo de configuração
 * (CVars) que o motor utiliza.
 *
 * Atrás do vidro pode rodar um vídeo em loop (fundo.mp4 na pasta raiz ou
 * asset embutido), sempre mudo e só nesta tela; sem vídeo, vale o fundo
 * temático desenhado por código.
 */
public class LauncherActivity extends Activity {

    private static final String TAG = "OcarinaMobile";
    private static final int REQUEST_IMPORT_ROM = 1001;
    private static final int REQUEST_IMPORT_MOD = 1002;
    private static final int REQUEST_SELECT_VIDEO = 1003;

    // Paleta "noite em Hyrule": verde-azulado profundo, dourado e vidro claro.
    private static final int COLOR_GOLD = Color.rgb(232, 196, 106);
    private static final int COLOR_GOLD_SOFT = Color.rgb(246, 226, 170);
    private static final int COLOR_TEXT = Color.rgb(248, 246, 238);
    private static final int COLOR_MUTED = Color.argb(215, 205, 220, 205);
    private static final int COLOR_OK = Color.rgb(150, 230, 170);
    private static final int COLOR_MISSING = Color.rgb(255, 190, 140);
    private static final String APP_VERSION = "0.5.0-alpha";

    private String currentScreen = "home";

    // Camadas persistentes: fundo desenhado (base/fallback), vídeo opcional,
    // véu escuro para legibilidade e o conteúdo rolável por cima. Criadas uma
    // vez para o vídeo não reiniciar a cada troca de tela.
    private FrameLayout contentContainer;
    private TextureView videoView;
    private View videoOverlay;
    private MediaPlayer videoPlayer;
    private Surface videoSurface;
    private String currentVideoSource;
    private boolean activityResumed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Migra a pasta antiga para OcarinaMobile antes de qualquer uso.
        OcarinaData.resolveDataRoot(this);
        setContentView(buildLayers());
        showHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        // Atualiza status (arquivos/mods) ao voltar do jogo ou de outra tela.
        showScreen(currentScreen);
        refreshBackgroundVideo();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        pauseBackgroundVideo();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseBackgroundVideo();
        super.onDestroy();
    }

    private FrameLayout buildLayers() {
        FrameLayout layers = new FrameLayout(this);
        layers.setBackgroundColor(Color.rgb(5, 18, 16));

        View drawnBackground = new View(this);
        drawnBackground.setBackground(new ThemedBackgroundDrawable());
        layers.addView(drawnBackground, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        videoView = new TextureView(this);
        videoView.setVisibility(View.GONE);
        videoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture,
                                                  int width, int height) {
                videoSurface = new Surface(surfaceTexture);
                if (videoPlayer != null) {
                    videoPlayer.setSurface(videoSurface);
                }
                applyVideoCrop();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture,
                                                    int width, int height) {
                applyVideoCrop();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                if (videoPlayer != null) {
                    videoPlayer.setSurface(null);
                }
                if (videoSurface != null) {
                    videoSurface.release();
                    videoSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {
            }
        });
        layers.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Véu escuro translúcido sobre o vídeo, para o texto continuar legível.
        videoOverlay = new View(this);
        videoOverlay.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(105, 3, 14, 12), Color.argb(140, 3, 14, 12),
                        Color.argb(185, 3, 14, 12)}));
        videoOverlay.setVisibility(View.GONE);
        layers.addView(videoOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        contentContainer = new FrameLayout(this);
        layers.addView(contentContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return layers;
    }

    private void setScreenContent(View content) {
        contentContainer.removeAllViews();
        contentContainer.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ------------------------------------------------------ Vídeo de fundo
    // Fontes, nesta ordem: fundo.mp4 na pasta raiz; senão o asset embutido
    // assets/fundo.mp4, se existir. Sem vídeo (ou com o toggle desligado),
    // fica o fundo desenhado, com custo zero. Erro de reprodução cai para o
    // fundo desenhado em silêncio (só log). O vídeo é mudo, em loop, com
    // center-crop aproximado, e só existe no launcher: pausa em onPause e
    // ao iniciar o jogo, retoma em onResume, libera em onDestroy.

    private void refreshBackgroundVideo() {
        boolean enabled = OcarinaData.prefs(this)
                .getBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, true);
        if (!enabled) {
            stopBackgroundVideo();
            return;
        }
        File videoFile = OcarinaData.backgroundVideoFile(this);
        if (videoFile.isFile() && videoFile.length() > 0) {
            startBackgroundVideo(videoFile);
            return;
        }
        if (hasBundledBackgroundVideo()) {
            // O asset pode estar comprimido no APK; extrai uma vez para o
            // cache (nome com a versão, para trocar junto com o app).
            new Thread(() -> {
                File extracted = extractBundledBackgroundVideo();
                runOnUiThread(() -> {
                    if (extracted != null && activityResumed) {
                        startBackgroundVideo(extracted);
                    }
                });
            }).start();
            return;
        }
        stopBackgroundVideo();
    }

    private boolean hasBundledBackgroundVideo() {
        try {
            String[] assets = getAssets().list("");
            if (assets != null) {
                for (String asset : assets) {
                    if (OcarinaData.BACKGROUND_VIDEO_FILE_NAME.equals(asset)) {
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível listar os assets", e);
        }
        return false;
    }

    private File extractBundledBackgroundVideo() {
        File extracted = new File(getCacheDir(),
                "fundo-asset-" + APP_VERSION + ".mp4");
        if (extracted.isFile() && extracted.length() > 0) {
            return extracted;
        }
        try (InputStream in = getAssets().open(OcarinaData.BACKGROUND_VIDEO_FILE_NAME);
             OutputStream out = new FileOutputStream(extracted)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return extracted.length() > 0 ? extracted : null;
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível extrair o vídeo de fundo embutido", e);
            return null;
        }
    }

    private void startBackgroundVideo(File sourceFile) {
        // A chave inclui tamanho/data para um fundo.mp4 substituído pelo
        // seletor ser recarregado, mesmo com o mesmo caminho.
        String sourcePath = sourceFile.getAbsolutePath();
        String sourceKey = sourcePath + "|" + sourceFile.length()
                + "|" + sourceFile.lastModified();
        if (sourceKey.equals(currentVideoSource) && videoPlayer != null) {
            // Mesmo vídeo já carregado: só retoma.
            videoView.setVisibility(View.VISIBLE);
            videoOverlay.setVisibility(View.VISIBLE);
            if (activityResumed) {
                try {
                    videoPlayer.start();
                } catch (IllegalStateException ignored) {
                    // Ainda preparando; o onPrepared inicia.
                }
            }
            return;
        }
        releaseBackgroundVideo();
        try {
            MediaPlayer player = new MediaPlayer();
            player.setDataSource(sourcePath);
            player.setLooping(true);
            player.setVolume(0f, 0f);
            if (videoSurface != null) {
                player.setSurface(videoSurface);
            }
            player.setOnPreparedListener(mp -> {
                applyVideoCrop();
                videoView.setVisibility(View.VISIBLE);
                videoOverlay.setVisibility(View.VISIBLE);
                if (activityResumed) {
                    mp.start();
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                Log.w(TAG, "Erro no vídeo de fundo (" + what + "/" + extra
                        + "); usando o fundo desenhado.");
                stopBackgroundVideo();
                return true;
            });
            videoPlayer = player;
            currentVideoSource = sourceKey;
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível abrir o vídeo de fundo; "
                    + "usando o fundo desenhado.", e);
            stopBackgroundVideo();
        }
    }

    /** Center-crop aproximado: escala o vídeo para cobrir a tela toda. */
    private void applyVideoCrop() {
        if (videoPlayer == null || videoView == null) {
            return;
        }
        int videoWidth = videoPlayer.getVideoWidth();
        int videoHeight = videoPlayer.getVideoHeight();
        int viewWidth = videoView.getWidth();
        int viewHeight = videoView.getHeight();
        if (videoWidth <= 0 || videoHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        float scale = Math.max((float) viewWidth / videoWidth,
                (float) viewHeight / videoHeight);
        float scaleX = videoWidth * scale / viewWidth;
        float scaleY = videoHeight * scale / viewHeight;
        Matrix matrix = new Matrix();
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f);
        videoView.setTransform(matrix);
    }

    private void pauseBackgroundVideo() {
        if (videoPlayer != null) {
            try {
                if (videoPlayer.isPlaying()) {
                    videoPlayer.pause();
                }
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private void stopBackgroundVideo() {
        releaseBackgroundVideo();
        if (videoView != null) {
            videoView.setVisibility(View.GONE);
        }
        if (videoOverlay != null) {
            videoOverlay.setVisibility(View.GONE);
        }
    }

    private void releaseBackgroundVideo() {
        if (videoPlayer != null) {
            try {
                videoPlayer.release();
            } catch (Exception ignored) {
            }
            videoPlayer = null;
        }
        currentVideoSource = null;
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

        TextView emblem = text("▲\n▲  ▲", 15, COLOR_GOLD, true);
        emblem.setGravity(Gravity.CENTER);
        emblem.setLineSpacing(0f, 0.82f);
        emblem.setShadowLayer(dp(10), 0, 0, Color.argb(160, 232, 196, 106));
        root.addView(emblem);
        root.addView(spacer(8));

        TextView title = text("OCARINA MOBILE", 34, COLOR_TEXT, true);
        title.setGravity(Gravity.CENTER);
        title.setLetterSpacing(0.14f);
        title.setShadowLayer(dp(14), 0, dp(2), Color.argb(140, 0, 0, 0));
        root.addView(title);
        root.addView(spacer(12));
        root.addView(goldDivider());
        root.addView(spacer(18));

        // Pronto = dados extraídos (oot.o2r/oot-mq.o2r) ou ROM presente
        // aguardando a extração da abertura do jogo (OcarinaData.isGameReady).
        boolean ready = OcarinaData.isGameReady(this);
        root.addView(simpleStatusCard(ready));
        root.addView(spacer(18));

        // Botão principal dinâmico: pronto inicia o jogo; sem ROM/dados,
        // abre o seletor de ROM e, após importar, esta tela se atualiza.
        Button play = primaryButton(ready ? "▶  INICIAR JOGO" : "▤  SELECIONAR ROM");
        play.setOnClickListener(v -> {
            if (ready) {
                startGame();
            } else {
                openPicker(REQUEST_IMPORT_ROM);
            }
        });
        root.addView(play);
        root.addView(spacer(14));

        // Grade 2x2: Configurações | Texturas e Mods /
        //            Arquivos do jogo | Sobre.
        root.addView(menuRow(
                menuTile("⚙", "Configurações",
                        "FPS, gráficos, áudio e controles",
                        v -> showSettings()),
                menuTile("✦", "Texturas e Mods",
                        "Pacotes .o2r na pasta mods",
                        v -> showMods())));
        root.addView(menuRow(
                menuTile("▤", "Arquivos do jogo",
                        "ROM utilizada e pasta raiz",
                        v -> showFiles()),
                menuTile("ⓘ", "Sobre",
                        "Versão e informações",
                        v -> showAbout())));

        root.addView(spacer(16));
        TextView version = text("Ocarina Mobile " + APP_VERSION,
                12, COLOR_MUTED, false);
        version.setGravity(Gravity.CENTER);
        root.addView(version);

        setScreenContent(scroll(root));
    }

    private void startGame() {
        // O vídeo de fundo é só do launcher: para antes de abrir o jogo
        // (onPause também pausa, mas aqui é explícito e imediato).
        pauseBackgroundVideo();
        // Garante que o menu interno do motor nao comece aberto (o estado
        // fica gravado no config; as configuracoes vivem neste launcher).
        OcarinaData.setCVarInt(this, "gOpenWindows.Menu", 0);
        // Cadeia real existente: MainActivity -> SDLActivity -> SDL_main.
        Intent intent = new Intent(this, MainActivity.class);
        startActivity(intent);
    }

    /** Estado do jogo simplificado: só pronto/não pronto, com motivo curto. */
    private LinearLayout simpleStatusCard(boolean ready) {
        LinearLayout card = card();
        String message;
        int color;
        if (ready) {
            message = "●  Pronto para iniciar";
            color = COLOR_OK;
        } else if (!OcarinaData.hasStoragePermission()) {
            message = "○  Permissão de armazenamento pendente";
            color = COLOR_MISSING;
        } else {
            message = "○  Selecione uma ROM para começar";
            color = COLOR_MISSING;
        }
        TextView status = text(message, 16, color, true);
        status.setGravity(Gravity.CENTER);
        card.addView(status);
        return card;
    }

    // --------------------------------------------------------------- Arquivos

    private void showFiles() {
        currentScreen = "files";
        LinearLayout root = screenRoot();
        root.addView(header("Arquivos do jogo",
                "Você fornece seus próprios arquivos. Nenhuma ROM é incluída no aplicativo."));
        root.addView(spacer(12));

        // Só a ROM utilizada (a importação vive no botão principal da tela
        // inicial). Sem permissão de armazenamento não dá para detectar a
        // ROM: nesse caso, e só nesse caso, mostra o aviso e o botão.
        LinearLayout card = card();
        card.addView(text("ROM utilizada", 16, COLOR_GOLD, true));
        card.addView(spacer(6));
        if (!OcarinaData.hasStoragePermission()) {
            card.addView(text("Permissão de armazenamento pendente: sem ela não é "
                    + "possível detectar a ROM na pasta raiz.", 14, COLOR_MISSING, false));
            root.addView(card);
            root.addView(spacer(14));
            Button permission = primaryButton("Permitir acesso ao armazenamento");
            permission.setOnClickListener(v -> requestStoragePermission());
            root.addView(permission);
        } else {
            File rom = OcarinaData.findRomFile(this);
            if (rom != null) {
                card.addView(text(rom.getName(), 15, COLOR_TEXT, true));
                card.addView(text(OcarinaData.formatSize(rom.length())
                        + "  •  na pasta raiz", 13, COLOR_MUTED, false));
            } else if (OcarinaData.hasExtractedGameData(this)) {
                card.addView(text("Dados do jogo já extraídos", 15, COLOR_TEXT, true));
                card.addView(text("Nenhuma ROM na pasta raiz; o jogo já tem os "
                        + "dados extraídos.", 13, COLOR_MUTED, false));
            } else {
                card.addView(text("Nenhuma ROM encontrada", 15, COLOR_TEXT, true));
                card.addView(text("Use o botão SELECIONAR ROM na tela inicial "
                        + "para importar a sua.", 13, COLOR_MUTED, false));
            }
            root.addView(card);
        }
        root.addView(spacer(14));

        Button openFolder = primaryButton("Abrir pasta raiz");
        openFolder.setOnClickListener(v -> openDataFolder());
        root.addView(openFolder);
        root.addView(spacer(10));
        root.addView(text("Pasta raiz: " + OcarinaData.dataRoot(this).getAbsolutePath(),
                13, COLOR_MUTED, false));
        root.addView(spacer(14));
        root.addView(backButton());
        setScreenContent(scroll(root));
    }

    /**
     * Abre a pasta raiz no gerenciador de arquivos do sistema, via URI de
     * documento do provedor de armazenamento externo
     * ("primary:OcarinaMobile" no armazenamento interno;
     * "<uuid>:OcarinaMobile" no cartão SD). Se nenhum app atender, mostra o
     * caminho completo em um toast.
     */
    private void openDataFolder() {
        File root = OcarinaData.dataRoot(this);
        String path = root.getAbsolutePath();
        String documentId = null;
        String internalPrefix = "/storage/emulated/0/";
        if (path.startsWith(internalPrefix)) {
            documentId = "primary:" + path.substring(internalPrefix.length());
        } else if (path.startsWith("/storage/")) {
            String rest = path.substring("/storage/".length());
            int slash = rest.indexOf('/');
            if (slash > 0) {
                documentId = rest.substring(0, slash) + ":"
                        + rest.substring(slash + 1);
            }
        }
        if (documentId != null) {
            Uri uri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", documentId);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "vnd.android.document/directory");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            try {
                startActivity(intent);
                return;
            } catch (ActivityNotFoundException ignored) {
                // Cai para o toast com o caminho, abaixo.
            }
        }
        toast("Pasta raiz: " + path);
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

    private void openVideoPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("video/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, REQUEST_SELECT_VIDEO);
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
        } else if (requestCode == REQUEST_SELECT_VIDEO) {
            // Copia (substituindo) para fundo.mp4 na pasta raiz e liga o
            // vídeo de fundo; ao voltar, o fundo já é o novo vídeo. Se o
            // arquivo não for reproduzível, o fundo desenhado volta sozinho.
            File destination = OcarinaData.backgroundVideoFile(this);
            copyInBackground(uri, destination,
                    "Vídeo de fundo atualizado.",
                    () -> {
                        OcarinaData.prefs(this).edit()
                                .putBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, true)
                                .apply();
                        refreshBackgroundVideo();
                    });
        }
    }

    private void copyInBackground(Uri uri, File destination, String successMessage) {
        copyInBackground(uri, destination, successMessage, null);
    }

    private void copyInBackground(Uri uri, File destination, String successMessage,
                                  Runnable onSuccess) {
        toast("Copiando arquivo…");
        new Thread(() -> {
            boolean ok = OcarinaData.copyUriToFile(this, uri, destination);
            runOnUiThread(() -> {
                toast(ok ? successMessage
                        : "Não foi possível copiar. Verifique a permissão de armazenamento.");
                if (ok && onSuccess != null) {
                    onSuccess.run();
                }
                // Atualiza a tela (ex.: status vira "pronto" e o botão
                // principal vira INICIAR JOGO após importar a ROM).
                showScreen(currentScreen);
            });
        }).start();
    }

    // ------------------------------------------------------------------- Mods

    private void showMods() {
        currentScreen = "mods";
        LinearLayout root = screenRoot();
        root.addView(header("Texturas e Mods",
                "Pacotes .o2r ficam na pasta mods. "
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
        setScreenContent(scroll(root));
    }

    // ----------------------------------------------------------- Configurações

    private void showSettings() {
        currentScreen = "settings";
        LinearLayout root = screenRoot();
        root.addView(header("Configurações",
                "Opções reais do motor. Valem na próxima abertura do jogo."));
        root.addView(spacer(12));

        // ------------------------------------------------------ Aparência
        boolean videoEnabled = OcarinaData.prefs(this)
                .getBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, true);
        root.addView(switchRow("Vídeo de fundo",
                "Vídeo em loop atrás do vidro do launcher", videoEnabled,
                checked -> {
                    OcarinaData.prefs(this).edit()
                            .putBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, checked)
                            .apply();
                    refreshBackgroundVideo();
                }));
        root.addView(spacer(10));
        LinearLayout videoCard = card();
        videoCard.addView(text("Selecione um vídeo e ele é copiado para "
                + "OcarinaMobile/fundo.mp4, tocando em loop e sem som atrás "
                + "da interface. Você também pode colocar um arquivo chamado "
                + "fundo.mp4 direto na pasta raiz. Sem vídeo, vale o fundo "
                + "desenhado.", 13, COLOR_MUTED, false));
        videoCard.addView(spacer(10));
        Button selectVideo = smallButton("Selecionar vídeo de fundo");
        selectVideo.setOnClickListener(v -> openVideoPicker());
        videoCard.addView(selectVideo);
        root.addView(videoCard);
        root.addView(spacer(10));

        // ------------------------------------------------------ Gráficos
        LinearLayout gfxCard = card();
        gfxCard.addView(text("Gráficos", 16, COLOR_GOLD, true));
        int backend = OcarinaData.getGraphicsBackend(this);
        gfxCard.addView(text("API gráfica: "
                + (backend == OcarinaData.BACKEND_VULKAN_BETA ? "Vulkan (MUITO EXPERIMENTAL)" : "OpenGL ES"),
                14, COLOR_TEXT, true));
        gfxCard.addView(text("OpenGL ES é o padrão estável. Vulkan é MUITO EXPERIMENTAL: "
                + "enquanto o backend não estiver pronto, o jogo volta sozinho para "
                + "OpenGL ES e registra o motivo no log — nunca tela preta silenciosa.",
                12, COLOR_MUTED, false));
        LinearLayout apiRow = new LinearLayout(this);
        apiRow.setOrientation(LinearLayout.HORIZONTAL);
        Button openglButton = smallButton("OpenGL ES"
                + (backend != OcarinaData.BACKEND_VULKAN_BETA ? " ✓" : ""));
        openglButton.setOnClickListener(v -> {
            OcarinaData.setGraphicsBackend(this, OcarinaData.BACKEND_OPENGL);
            toast("API gráfica: OpenGL ES. Vale na próxima abertura.");
            showSettings();
        });
        apiRow.addView(openglButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button vulkanButton = smallButton("Vulkan (muito experimental)"
                + (backend == OcarinaData.BACKEND_VULKAN_BETA ? " ✓" : ""));
        vulkanButton.setOnClickListener(v -> {
            OcarinaData.setGraphicsBackend(this, OcarinaData.BACKEND_VULKAN_BETA);
            toast("API gráfica: Vulkan (MUITO EXPERIMENTAL). "
                    + "Se não estiver pronta, volta para OpenGL ES. Vale na próxima abertura.");
            showSettings();
        });
        apiRow.addView(vulkanButton, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        gfxCard.addView(apiRow);
        gfxCard.addView(spacer(8));

        // FPS (interpolação): Original/30/60/90/120 via
        // gSettings.InterpolationFPS; 90/120 são experimentais (limitados
        // pela tela e pelo hardware). A simulação não é acelerada.
        int fps = OcarinaData.getCVarInt(this, "gSettings.InterpolationFPS", 20);
        boolean matchRefresh = OcarinaData.getCVarInt(this, "gSettings.MatchRefreshRate", 0) != 0;
        gfxCard.addView(text("FPS: " + (matchRefresh
                        ? "acompanhar a tela"
                        : fps == 20 ? "Original (20)" : fps + " FPS"),
                14, COLOR_TEXT, true));
        gfxCard.addView(text("A simulação do jogo não é acelerada: o motor interpola "
                + "os quadros. 90/120 são experimentais e só aparecem em telas "
                + "e hardware compatíveis.", 12, COLOR_MUTED, false));
        int[] fpsModes = {20, 30, 60, 90, 120};
        String[] fpsLabels = {"Original (20)", "30 FPS", "60 FPS",
                "90 FPS (experimental)", "120 FPS (experimental)"};
        LinearLayout fpsRow = null;
        for (int i = 0; i < fpsModes.length; i++) {
            if (i % 3 == 0) {
                fpsRow = new LinearLayout(this);
                fpsRow.setOrientation(LinearLayout.HORIZONTAL);
                gfxCard.addView(fpsRow);
            }
            final int mode = fpsModes[i];
            Button button = smallButton(fpsLabels[i]
                    + (!matchRefresh && fps == mode ? " ✓" : ""));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarInt(this, "gSettings.InterpolationFPS", mode);
                OcarinaData.setCVarInt(this, "gSettings.MatchRefreshRate", 0);
                toast("FPS definido para " + (mode == 20 ? "Original (20)" : mode + " FPS")
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            fpsRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(switchInline("Acompanhar taxa da tela",
                "Usa a taxa de atualização da tela do aparelho", matchRefresh,
                checked -> {
                    OcarinaData.setCVarInt(this, "gSettings.MatchRefreshRate", checked ? 1 : 0);
                    showSettings();
                }));
        gfxCard.addView(spacer(8));

        float internalRes = OcarinaData.getCVarFloat(this, "gSettings.InternalResolution", 1.0f);
        gfxCard.addView(text("Resolução interna: " + Math.round(internalRes * 100) + "% da tela",
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Menor = mais FPS e menos bateria. 100% é o padrão; "
                + "50–75% ajuda muito em aparelhos fracos.", 12, COLOR_MUTED, false));
        LinearLayout resRow = new LinearLayout(this);
        resRow.setOrientation(LinearLayout.HORIZONTAL);
        float[] resolutions = {0.5f, 0.75f, 1.0f, 1.5f};
        for (float res : resolutions) {
            Button button = smallButton(Math.round(res * 100) + "%"
                    + (Math.abs(internalRes - res) < 0.01f ? " ✓" : ""));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarFloat(this, "gSettings.InternalResolution", res);
                toast("Resolução interna: " + Math.round(res * 100)
                        + "%. Vale na próxima abertura.");
                showSettings();
            });
            resRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(resRow);
        gfxCard.addView(spacer(8));

        int msaa = OcarinaData.getCVarInt(this, "gSettings.MSAAValue", 1);
        gfxCard.addView(text("Anti-aliasing (MSAA): " + (msaa <= 1 ? "desligado" : msaa + "x"),
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Suaviza bordas, mas custa GPU. Desligado é o mais rápido.",
                12, COLOR_MUTED, false));
        LinearLayout msaaRow = new LinearLayout(this);
        msaaRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] msaaModes = {1, 2, 4};
        for (int mode : msaaModes) {
            Button button = smallButton((mode == 1 ? "Off" : mode + "x")
                    + (msaa == mode ? " ✓" : ""));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarInt(this, "gSettings.MSAAValue", mode);
                toast("MSAA: " + (mode == 1 ? "desligado" : mode + "x")
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            msaaRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(msaaRow);
        gfxCard.addView(spacer(8));

        // Proporção da tela: usa o mecanismo real do motor
        // (gSettings.AdvancedResolution.*). Automática = desligado, o jogo
        // preenche a tela na proporção dela, sem distorcer (padrão atual).
        // 16:9 e 4:3 renderizam nessa proporção com barras pretas
        // centralizadas. Tela cheia renderiza em 16:9 e estica pra
        // preencher a tela toda (IgnoreAspectCorrection), distorcendo se a
        // tela for mais larga que 16:9.
        String advRes = "gSettings.AdvancedResolution.";
        boolean advEnabled = OcarinaData.getCVarInt(this, advRes + "Enabled", 0) != 0;
        boolean stretch = OcarinaData.getCVarInt(this,
                advRes + "IgnoreAspectCorrection", 0) != 0;
        float aspectX = OcarinaData.getCVarFloat(this, advRes + "AspectRatioX", 16.0f);
        float aspectY = OcarinaData.getCVarFloat(this, advRes + "AspectRatioY", 9.0f);
        int aspectMode;
        if (!advEnabled) {
            aspectMode = 0; // Automática
        } else if (stretch) {
            aspectMode = 1; // Tela cheia (esticar)
        } else if (aspectY > 0 && Math.abs(aspectX / aspectY - 4.0f / 3.0f) < 0.01f) {
            aspectMode = 3; // 4:3
        } else {
            aspectMode = 2; // 16:9 (e qualquer proporção personalizada)
        }
        String[] aspectLabels = {"Automática", "Tela cheia", "16:9", "4:3"};
        gfxCard.addView(text("Proporção da tela: " + aspectLabels[aspectMode],
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Automática preenche a tela na proporção dela, sem "
                + "distorcer. Tela cheia estica a imagem pra preencher tudo. "
                + "16:9 e 4:3 mantêm a proporção com barras pretas.",
                12, COLOR_MUTED, false));
        LinearLayout aspectRow = new LinearLayout(this);
        aspectRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < aspectLabels.length; i++) {
            final int mode = i;
            Button button = smallButton(aspectLabels[i]
                    + (aspectMode == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                if (mode == 0) {
                    OcarinaData.setCVarInt(this, advRes + "Enabled", 0);
                    OcarinaData.setCVarInt(this,
                            advRes + "IgnoreAspectCorrection", 0);
                } else {
                    OcarinaData.setCVarInt(this, advRes + "Enabled", 1);
                    OcarinaData.setCVarFloat(this, advRes + "AspectRatioX",
                            mode == 3 ? 4.0f : 16.0f);
                    OcarinaData.setCVarFloat(this, advRes + "AspectRatioY",
                            mode == 3 ? 3.0f : 9.0f);
                    OcarinaData.setCVarInt(this,
                            advRes + "IgnoreAspectCorrection", mode == 1 ? 1 : 0);
                    OcarinaData.setCVarInt(this, advRes + "PixelPerfectMode", 0);
                    OcarinaData.setCVarInt(this,
                            advRes + "VerticalResolutionToggle", 0);
                }
                // O modo de baixa resolução do motor forçaria outra
                // proporção por cima desta escolha.
                OcarinaData.setCVarInt(this, "gSettings.LowResMode", 0);
                toast("Proporção da tela: " + aspectLabels[mode]
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            aspectRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(aspectRow);
        gfxCard.addView(spacer(8));

        // Distancia de renderizacao dos atores (arvores, objetos, inimigos):
        // mecanismo real do motor, gEnhancements.DisableDrawDistance
        // (multiplicador 1-5 da zona de desenho/atualizacao). Antes so
        // existia no menu interno. Maior = ve mais longe, mas cada ator a
        // mais desenha e atualiza: custa FPS, principalmente em areas
        // abertas como a tela inicial. 2x e o equilibrio recomendado.
        int drawDistance = OcarinaData.getCVarInt(this,
                "gEnhancements.DisableDrawDistance", 1);
        if (drawDistance < 1) {
            drawDistance = 1;
        } else if (drawDistance > 5) {
            drawDistance = 5;
        }
        gfxCard.addView(text("Distância de renderização: "
                        + (drawDistance == 1 ? "Original" : drawDistance + "x"),
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Quanto mais longe as árvores e objetos aparecem. "
                + "Maior distância custa FPS em áreas abertas; 2x é o "
                + "equilíbrio recomendado.", 12, COLOR_MUTED, false));
        int[] drawModes = {1, 2, 3, 5};
        String[] drawLabels = {"Original", "2x", "3x", "5x (pesado)"};
        LinearLayout drawRow = new LinearLayout(this);
        drawRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < drawModes.length; i++) {
            final int mode = drawModes[i];
            Button button = smallButton(drawLabels[i]
                    + (drawDistance == mode ? " ✓" : ""));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarInt(this,
                        "gEnhancements.DisableDrawDistance", mode);
                if (mode <= 1) {
                    // Mesmo comportamento do menu interno do motor.
                    OcarinaData.setCVarInt(this,
                            "gEnhancements.DisableKokiriDrawDistance", 0);
                }
                toast("Distância de renderização: "
                        + (mode == 1 ? "Original" : mode + "x")
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            drawRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(drawRow);
        root.addView(gfxCard);
        root.addView(spacer(10));

        boolean vsync = OcarinaData.getCVarInt(this, "gSettings.VsyncEnabled", 1) != 0;
        root.addView(switchRow("VSync",
                "Evita cortes na imagem; limita o FPS à taxa da tela", vsync,
                checked -> OcarinaData.setCVarInt(this, "gSettings.VsyncEnabled", checked ? 1 : 0)));
        root.addView(spacer(10));

        boolean perfPanel = OcarinaData.prefs(this)
                .getBoolean(OcarinaData.PREF_PERF_PANEL, false);
        root.addView(switchRow("Painel de desempenho",
                "FPS real, tempo de frame, RAM e CPU no canto da tela do "
                        + "jogo. GPU em % não existe de forma confiável no "
                        + "Android sem root, então o painel mostra a API "
                        + "gráfica e a resolução em vez de inventar número.",
                perfPanel,
                checked -> OcarinaData.prefs(this).edit()
                        .putBoolean(OcarinaData.PREF_PERF_PANEL, checked)
                        .apply()));
        root.addView(spacer(10));

        LinearLayout audioCard = card();
        int volume = OcarinaData.getCVarInt(this, "gSettings.Volume.Master", 100);
        TextView volumeLabel = text("Volume principal: " + volume + "%", 15, COLOR_TEXT, true);
        audioCard.addView(volumeLabel);
        SeekBar seek = new SeekBar(this);
        seek.setProgressTintList(ColorStateList.valueOf(COLOR_GOLD));
        seek.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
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

        // ------------------------------------------------------ Controles
        // Controles touchscreen "Essencial Hyrule": as prefs são lidas pelo
        // overlay programático na tela do jogo (OcarinaTouchControls).
        SharedPreferences prefs = OcarinaData.prefs(this);
        LinearLayout visibilityCard = card();
        visibilityCard.addView(text("Controles touchscreen", 16, COLOR_GOLD, true));
        visibilityCard.addView(text("Automático: os botões somem quando um "
                + "gamepad físico é conectado e voltam ao desconectar. "
                + "A engrenagem ⚙ continua na tela do jogo em qualquer modo.",
                12, COLOR_MUTED, false));
        visibilityCard.addView(spacer(8));
        int visibility = OcarinaData.getControlsVisibilityMode(this);
        LinearLayout visibilityRow = new LinearLayout(this);
        visibilityRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] visibilityModes = {"Automático", "Mostrar", "Ocultar"};
        for (int i = 0; i < visibilityModes.length; i++) {
            final int value = i;
            Button button = smallButton(visibilityModes[i]
                    + (visibility == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                prefs.edit()
                        .putInt(OcarinaData.PREF_CONTROLS_VISIBILITY, value)
                        .putBoolean(OcarinaData.PREF_TOUCH_CONTROLS_DISABLED,
                                value == OcarinaData.CONTROLS_VISIBILITY_HIDE)
                        .apply();
                showSettings();
            });
            visibilityRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        visibilityCard.addView(visibilityRow);
        root.addView(visibilityCard);
        root.addView(spacer(10));

        LinearLayout controlsCard = card();
        controlsCard.addView(text("Controles", 16, COLOR_GOLD, true));
        controlsCard.addView(text("Espada, ação contextual, mira, escudo e itens sob o "
                + "polegar; arrastar a tela gira a câmera. A edição do layout "
                + "fica aqui nas Configurações (ou na engrenagem ⚙ do jogo) — "
                + "na gameplay não há botão de editar nem de ocultar.",
                12, COLOR_MUTED, false));
        controlsCard.addView(spacer(8));

        int theme = prefs.getInt(OcarinaData.PREF_CONTROLS_THEME,
                OcarinaData.CONTROLS_THEME_ZELDA);
        controlsCard.addView(text("Tema dos botões", 14, COLOR_TEXT, true));
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] themes = {"Zelda", "Nintendo 64"};
        for (int i = 0; i < themes.length; i++) {
            final int value = i;
            Button button = smallButton(themes[i] + (theme == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                prefs.edit().putInt(OcarinaData.PREF_CONTROLS_THEME, value).apply();
                showSettings();
            });
            themeRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        controlsCard.addView(themeRow);
        controlsCard.addView(spacer(8));

        int stickMode = OcarinaData.getStickMode(this);
        controlsCard.addView(text("Analógico esquerdo", 14, COLOR_TEXT, true));
        LinearLayout stickRow = new LinearLayout(this);
        stickRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] stickModes = {"Flutuante", "Fixo", "Invisível"};
        for (int i = 0; i < stickModes.length; i++) {
            final int value = i;
            Button button = smallButton(stickModes[i] + (stickMode == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                prefs.edit()
                        .putInt(OcarinaData.PREF_STICK_MODE, value)
                        .putBoolean(OcarinaData.PREF_TOUCH_LEFT_STICK_FLOATING,
                                value == OcarinaData.STICK_MODE_FLOATING)
                        .apply();
                showSettings();
            });
            stickRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        controlsCard.addView(stickRow);
        controlsCard.addView(text("Flutuante: nasce onde o dedo toca. Fixo: base sempre "
                + "visível. Invisível: nada desenhado, arrastar move do mesmo jeito.",
                12, COLOR_MUTED, false));
        controlsCard.addView(spacer(8));

        addControlsSeekBar(controlsCard, "Área do analógico", "% da tela",
                OcarinaData.PREF_STICK_AREA, 44, 30, 60);
        addControlsSeekBar(controlsCard, "Sensibilidade da câmera", "%",
                OcarinaData.PREF_CAMERA_SENSITIVITY, 100, 50, 200);
        addControlsSeekBar(controlsCard, "Transparência dos botões (opacidade)", "%",
                OcarinaData.PREF_CONTROLS_OPACITY, 90, 40, 100);
        addControlsSeekBar(controlsCard, "Tamanho geral dos botões", "%",
                OcarinaData.PREF_CONTROLS_SCALE, 100, 70, 130);
        controlsCard.addView(spacer(4));

        Button editLayout = smallButton("Editar layout dos controles");
        editLayout.setOnClickListener(v -> {
            prefs.edit().putBoolean(OcarinaData.PREF_EDIT_ON_START, true).apply();
            startGame();
        });
        controlsCard.addView(editLayout);
        Button restoreLayout = smallButton("Restaurar layout padrão");
        restoreLayout.setOnClickListener(v -> {
            prefs.edit().remove(OcarinaData.PREF_LAYOUT_V1).apply();
            toast("Layout dos controles restaurado para o padrão.");
        });
        controlsCard.addView(restoreLayout);
        root.addView(controlsCard);
        root.addView(spacer(10));

        boolean invertY = prefs.getBoolean(OcarinaData.PREF_CAMERA_INVERT_Y, false);
        root.addView(switchRow("Inverter câmera vertical (Y)",
                "Arrastar para cima olha para baixo, e vice-versa", invertY,
                checked -> prefs.edit()
                        .putBoolean(OcarinaData.PREF_CAMERA_INVERT_Y, checked)
                        .apply()));
        root.addView(spacer(10));

        LinearLayout logCard = card();
        logCard.addView(text("Log de debug", 16, COLOR_GOLD, true));
        logCard.addView(text("Gera um arquivo em OcarinaMobile/logs com "
                + "aparelho, configurações, desempenho da última sessão "
                + "(com o painel ligado) e o fim do log do motor. Sem "
                + "dados pessoais, sem ROM, sem senhas.", 12, COLOR_MUTED,
                false));
        logCard.addView(spacer(8));
        Button exportLog = smallButton("Exportar log");
        exportLog.setOnClickListener(v -> {
            java.io.File logFile = OcarinaLogExport.export(this);
            if (logFile == null) {
                toast("Não consegui gravar o log. Confira a permissão "
                        + "de armazenamento.");
                return;
            }
            toast("Log salvo em OcarinaMobile/logs/"
                    + logFile.getName());
            startActivity(OcarinaLogExport.shareIntent(this, logFile));
        });
        logCard.addView(exportLog);
        root.addView(logCard);

        root.addView(spacer(14));
        root.addView(backButton());
        setScreenContent(scroll(root));
    }

    /** SeekBar de uma pref inteira dos controles, com rótulo e faixa. */
    private void addControlsSeekBar(LinearLayout card, String title, String unit,
                                    String prefKey, int defaultValue,
                                    int minValue, int maxValue) {
        SharedPreferences prefs = OcarinaData.prefs(this);
        int current = Math.max(minValue, Math.min(maxValue,
                prefs.getInt(prefKey, defaultValue)));
        TextView label = text(title + ": " + current + unit, 14, COLOR_TEXT, true);
        card.addView(label);
        SeekBar seek = new SeekBar(this);
        seek.setProgressTintList(ColorStateList.valueOf(COLOR_GOLD));
        seek.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
        seek.setMax(maxValue - minValue);
        seek.setProgress(current - minValue);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress,
                                          boolean fromUser) {
                label.setText(title + ": " + (progress + minValue) + unit);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                prefs.edit().putInt(prefKey, seekBar.getProgress() + minValue)
                        .apply();
            }
        });
        card.addView(seek);
        card.addView(spacer(6));
    }

    // ------------------------------------------------------------------ Sobre

    private void showAbout() {
        currentScreen = "about";
        LinearLayout root = screenRoot();
        root.addView(header("Sobre", ""));
        root.addView(spacer(12));
        LinearLayout card = card();
        card.addView(text("Ocarina Mobile " + APP_VERSION, 17, COLOR_GOLD, true));
        card.addView(spacer(6));
        card.addView(text("Aplicativo Android independente, com controles "
                + "touchscreen e físicos, pacotes de texturas e modificações, "
                + "e configurações próprias de desempenho e gráficos.",
                14, COLOR_TEXT, false));
        card.addView(spacer(8));
        card.addView(text("Esta tela inicial organiza arquivos, pacotes e "
                + "configurações; o botão Iniciar jogo abre a tela do jogo.",
                14, COLOR_TEXT, false));
        card.addView(spacer(8));
        card.addView(text("Nenhum arquivo de jogo protegido é incluído no APK. "
                + "Você fornece seus próprios arquivos. Créditos e licenças dos "
                + "componentes utilizados são mantidos no repositório do projeto.",
                14, COLOR_MUTED, false));
        root.addView(card);
        root.addView(spacer(14));
        root.addView(backButton());
        setScreenContent(scroll(root));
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
        root.setPadding(dp(24), dp(26), dp(24), dp(30));
        // Sem fundo próprio: atrás ficam o fundo desenhado e o vídeo opcional.
        return root;
    }

    private ScrollView scroll(LinearLayout root) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        // Transparente: o fundo desenhado/vídeo aparece atrás do vidro.
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout header(String title, String subtitle) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        TextView heading = text(title, 27, COLOR_TEXT, true);
        heading.setLetterSpacing(0.04f);
        heading.setShadowLayer(dp(12), 0, dp(2), Color.argb(130, 0, 0, 0));
        box.addView(heading);
        if (subtitle != null && !subtitle.isEmpty()) {
            box.addView(spacer(4));
            box.addView(text(subtitle, 13, COLOR_MUTED, false));
        }
        box.addView(spacer(10));
        box.addView(goldDivider());
        return box;
    }

    private View goldDivider() {
        View divider = new View(this);
        GradientDrawable line = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.TRANSPARENT, Color.argb(190, 232, 196, 106),
                        Color.TRANSPARENT});
        divider.setBackground(line);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return divider;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(new GlassDrawable(dp(24), false));
        card.setElevation(dp(6));
        return card;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setLineSpacing(0f, 1.16f);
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

    private StateListDrawable glassStates(float radiusDp, boolean gold) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                new GlassDrawable(dp((int) radiusDp), gold, true));
        states.addState(new int[]{}, new GlassDrawable(dp((int) radiusDp), gold, false));
        return states;
    }

    private Button primaryButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setLetterSpacing(0.06f);
        button.setTextColor(Color.rgb(43, 30, 5));
        button.setBackground(glassStates(999, true));
        button.setElevation(dp(8));
        button.setPadding(dp(20), dp(15), dp(20), dp(15));
        return button;
    }

    private Button smallButton(String label) {
        Button button = new Button(this);
        boolean selected = label.contains("✓");
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        button.setTextColor(selected ? COLOR_GOLD_SOFT : COLOR_TEXT);
        button.setBackground(glassStates(999, selected));
        button.setElevation(dp(3));
        button.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        button.setLayoutParams(params);
        return button;
    }

    /** Linha da grade 2x2 da tela inicial: dois blocos de vidro lado a lado. */
    private LinearLayout menuRow(Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        leftParams.setMargins(0, 0, dp(6), dp(12));
        row.addView(left, leftParams);
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rightParams.setMargins(dp(6), 0, 0, dp(12));
        row.addView(right, rightParams);
        return row;
    }

    private Button menuTile(String icon, String title, String subtitle,
                            View.OnClickListener listener) {
        Button button = new Button(this);
        String full = icon + "\n" + title + "\n" + subtitle;
        SpannableString span = new SpannableString(full);
        int titleStart = icon.length() + 1;
        int titleEnd = titleStart + title.length();
        span.setSpan(new ForegroundColorSpan(COLOR_GOLD), 0, icon.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        span.setSpan(new RelativeSizeSpan(1.25f), 0, icon.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        span.setSpan(new RelativeSizeSpan(0.78f), titleEnd, full.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        span.setSpan(new ForegroundColorSpan(COLOR_MUTED), titleEnd, full.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(span);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(COLOR_TEXT);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setLineSpacing(0f, 1.3f);
        button.setBackground(glassStates(24, false));
        button.setElevation(dp(6));
        button.setPadding(dp(18), dp(16), dp(18), dp(16));
        button.setOnClickListener(listener);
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
        toggle.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
        toggle.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{Color.argb(190, 196, 158, 66), Color.argb(90, 255, 255, 255)}));
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> listener.onToggle(isChecked));
        row.addView(toggle);
        card.addView(row);
        return card;
    }

    /** Interruptor dentro de um cartão existente (sem cartão aninhado). */
    private LinearLayout switchInline(String title, String subtitle, boolean checked,
                                      ToggleListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title, 14, COLOR_TEXT, true));
        labels.addView(text(subtitle, 12, COLOR_MUTED, false));
        row.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
        toggle.setTrackTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{Color.argb(190, 196, 158, 66), Color.argb(90, 255, 255, 255)}));
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> listener.onToggle(isChecked));
        row.addView(toggle);
        return row;
    }

    private Button backButton() {
        Button button = smallButton("←  Voltar");
        button.setOnClickListener(v -> showHome());
        return button;
    }

    // ------------------------------------------------- Vidro (Liquid Glass)
    // Blur real do fundo exigiria RenderEffect (API 31+) sobre uma cópia da
    // hierarquia; aqui o vidro é simulado com translucidez, gradiente,
    // borda luminosa e realce superior — leve e compatível com o minSdk.

    private static class GlassDrawable extends Drawable {
        private final float radius;
        private final boolean gold;
        private final boolean pressed;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        GlassDrawable(float radius, boolean gold) {
            this(radius, gold, false);
        }

        GlassDrawable(float radius, boolean gold, boolean pressed) {
            this.radius = radius;
            this.gold = gold;
            this.pressed = pressed;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            RectF rect = new RectF(bounds.left + 1, bounds.top + 1,
                    bounds.right - 1, bounds.bottom - 1);
            float r = Math.min(radius, rect.height() / 2f);

            int top = gold ? Color.argb(pressed ? 235 : 225, 250, 222, 150)
                    : Color.argb(pressed ? 92 : 62, 235, 250, 240);
            int mid = gold ? Color.argb(pressed ? 235 : 228, 232, 192, 100)
                    : Color.argb(pressed ? 66 : 40, 190, 225, 205);
            int bottom = gold ? Color.argb(pressed ? 240 : 235, 190, 142, 56)
                    : Color.argb(pressed ? 78 : 52, 120, 180, 160);
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(0, rect.top, 0, rect.bottom,
                    new int[]{top, mid, bottom}, new float[]{0f, 0.45f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(rect, r, r, paint);
            paint.setShader(null);

            // Realce de vidro na metade superior.
            canvas.save();
            Path clip = new Path();
            clip.addRoundRect(rect, r, r, Path.Direction.CW);
            canvas.clipPath(clip);
            paint.setShader(new LinearGradient(0, rect.top, 0,
                    rect.top + rect.height() * 0.55f,
                    Color.argb(gold ? 110 : 72, 255, 255, 255), Color.TRANSPARENT,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(rect.left, rect.top, rect.right,
                    rect.top + rect.height() * 0.55f, paint);
            paint.setShader(null);
            canvas.restore();

            // Borda luminosa + fio de luz no topo.
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, rect.height() * 0.012f));
            paint.setColor(gold ? Color.argb(200, 255, 240, 195)
                    : Color.argb(105, 255, 255, 255));
            canvas.drawRoundRect(rect, r, r, paint);
            paint.setColor(Color.argb(gold ? 220 : 150, 255, 255, 255));
            canvas.drawLine(rect.left + r * 0.7f, rect.top + paint.getStrokeWidth(),
                    rect.right - r * 0.7f, rect.top + paint.getStrokeWidth(), paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ------------------------------------------- Fundo temático desenhado
    // Noite verde-azulada, lua, brilho dourado, montanhas e pinheiros em
    // silhueta, vagalumes e uma triforce geométrica discreta. Sem assets.

    private static class ThemedBackgroundDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Bitmap moonBitmap;
        private int moonBitmapRadius = -1;

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0 || h <= 0) {
                return;
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{Color.rgb(8, 34, 38), Color.rgb(6, 26, 24),
                            Color.rgb(3, 13, 12)},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawRect(b, paint);

            // Brilho radial dourado atrás do título.
            paint.setShader(new RadialGradient(w * 0.5f, h * 0.10f, w * 0.55f,
                    Color.argb(72, 232, 196, 106), Color.TRANSPARENT,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(b, paint);

            // Brilho verde-azulado inferior (floresta).
            paint.setShader(new RadialGradient(w * 0.85f, h * 1.02f, w * 0.6f,
                    Color.argb(58, 46, 160, 130), Color.TRANSPARENT,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(b, paint);
            paint.setShader(null);

            // Lua realista procedural (Bitmap em cache, ver drawMoon).
            drawMoon(canvas, w, h);

            // Triforce geométrica discreta (contorno dourado translúcido).
            float tri = Math.min(w, h) * 0.055f;
            float tx = w * 0.10f;
            float ty = h * 0.10f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1.2f, tri * 0.05f));
            paint.setColor(Color.argb(80, 232, 196, 106));
            drawTriangle(canvas, tx, ty - tri, tri);
            drawTriangle(canvas, tx - tri * 0.52f, ty, tri);
            drawTriangle(canvas, tx + tri * 0.52f, ty, tri);
            paint.setStyle(Paint.Style.FILL);

            // Montanhas em duas camadas de silhueta.
            drawRidge(canvas, w, h, 0.80f, Color.argb(120, 10, 42, 38), 7);
            drawRidge(canvas, w, h, 0.88f, Color.argb(190, 5, 26, 22), 13);

            // Pinheiros na base.
            paint.setColor(Color.argb(215, 3, 18, 15));
            for (int i = 0; i < 26; i++) {
                float fx = frac(i * 0.6180339f) * w;
                float treeH = h * (0.045f + frac(i * 0.381966f) * 0.05f);
                float base = h + 2;
                Path pine = new Path();
                pine.moveTo(fx, base - treeH);
                pine.lineTo(fx - treeH * 0.20f, base - treeH * 0.45f);
                pine.lineTo(fx - treeH * 0.07f, base - treeH * 0.45f);
                pine.lineTo(fx - treeH * 0.26f, base);
                pine.lineTo(fx + treeH * 0.26f, base);
                pine.lineTo(fx + treeH * 0.07f, base - treeH * 0.45f);
                pine.lineTo(fx + treeH * 0.20f, base - treeH * 0.45f);
                pine.close();
                canvas.drawPath(pine, paint);
            }

            // Vagalumes/estrelas discretos (posições determinísticas).
            for (int i = 0; i < 70; i++) {
                float fx = frac(i * 0.7548777f) * w;
                float fy = frac(i * 0.5698403f) * h * 0.92f;
                float r = 1.1f + frac(i * 0.3183099f) * 2.0f;
                int alpha = 36 + (int) (frac(i * 0.1414214f) * 110);
                paint.setColor(i % 3 == 0
                        ? Color.argb(alpha, 255, 226, 150)
                        : Color.argb(alpha, 200, 240, 215));
                canvas.drawCircle(fx, fy, r, paint);
            }
        }


        // ------------------------------------------ Lua realista procedural
        // Disco com iluminação esférica (luz do alto-esquerda), mares
        // lunares de borda difusa e irregular, crateras com sombra/realce,
        // textura por ruído determinístico, limbo escurecendo e halo
        // atmosférico em camadas. Pré-renderizada uma vez em Bitmap (cache
        // por raio); por frame é só um drawBitmap. Sem assets externos.

        // Mares: {x, y, raioX, raioY, rotação, força} em coords do disco.
        private static final float[][] MOON_MARIA = {
                {-0.62f, -0.18f, 0.42f, 0.55f, 0.4f, 0.85f},
                {-0.38f, -0.48f, 0.30f, 0.26f, -0.3f, 0.9f},
                {-0.05f, -0.42f, 0.22f, 0.20f, 0.2f, 0.75f},
                {0.34f, -0.40f, 0.24f, 0.22f, 0.0f, 0.8f},
                {0.48f, -0.08f, 0.34f, 0.30f, 0.5f, 0.85f},
                {0.72f, 0.18f, 0.20f, 0.24f, -0.4f, 0.7f},
                {-0.18f, -0.05f, 0.20f, 0.18f, 0.0f, 0.55f},
                {-0.30f, 0.38f, 0.26f, 0.24f, 0.3f, 0.8f},
                {0.05f, 0.30f, 0.16f, 0.14f, 0.0f, 0.5f},
                {0.62f, -0.52f, 0.16f, 0.14f, 0.0f, 0.65f},
        };

        // Crateras: {x, y, raio} em coords do disco.
        private static final float[][] MOON_CRATERS = {
                {-0.42f, -0.30f, 0.075f}, {0.18f, -0.55f, 0.06f},
                {0.55f, 0.32f, 0.085f}, {-0.10f, 0.55f, 0.07f},
                {-0.58f, 0.28f, 0.06f}, {0.30f, 0.08f, 0.05f},
                {-0.25f, -0.68f, 0.055f}, {0.68f, -0.30f, 0.05f},
                {0.02f, -0.18f, 0.045f}, {-0.70f, -0.45f, 0.05f},
                {0.42f, 0.58f, 0.06f}, {-0.48f, 0.62f, 0.045f},
                {0.12f, 0.72f, 0.04f}, {-0.05f, -0.82f, 0.04f},
                {0.78f, 0.45f, 0.04f}, {-0.82f, 0.05f, 0.045f},
                {0.25f, -0.30f, 0.035f}, {-0.35f, 0.05f, 0.04f},
        };

        // Direção da luz normalizada (alto-esquerda, levemente frontal).
        private static final float MOON_LX = -0.421f;
        private static final float MOON_LY = -0.340f;
        private static final float MOON_LZ = 0.841f;

        private void drawMoon(Canvas canvas, float w, float h) {
            float radius = Math.min(w, h) * 0.052f;
            int radiusPx = Math.max(8, Math.round(radius));
            if (moonBitmap == null || Math.abs(radiusPx - moonBitmapRadius) > 1) {
                moonBitmap = renderMoonBitmap(radiusPx);
                moonBitmapRadius = radiusPx;
            }
            paint.setShader(null);
            paint.setAlpha(255);
            canvas.drawBitmap(moonBitmap,
                    w * 0.90f - moonBitmap.getWidth() / 2f,
                    h * 0.15f - moonBitmap.getHeight() / 2f, paint);
        }

        private static Bitmap renderMoonBitmap(int radius) {
            int side = (int) Math.ceil(radius * 6.4f);
            int[] pixels = new int[side * side];
            float center = side / 2f;
            float[] mariaCos = new float[MOON_MARIA.length];
            float[] mariaSin = new float[MOON_MARIA.length];
            for (int i = 0; i < MOON_MARIA.length; i++) {
                mariaCos[i] = (float) Math.cos(MOON_MARIA[i][4]);
                mariaSin[i] = (float) Math.sin(MOON_MARIA[i][4]);
            }
            for (int y = 0; y < side; y++) {
                float ny = (y + 0.5f - center) / radius;
                for (int x = 0; x < side; x++) {
                    float nx = (x + 0.5f - center) / radius;
                    float r2 = nx * nx + ny * ny;
                    if (r2 > 10.24f) {
                        continue;
                    }
                    pixels[y * side + x] = moonPixel(nx, ny, radius,
                            mariaCos, mariaSin);
                }
            }
            Bitmap bitmap = Bitmap.createBitmap(side, side,
                    Bitmap.Config.ARGB_8888);
            bitmap.setPixels(pixels, 0, side, 0, 0, side, side);
            return bitmap;
        }

        private static int moonPixel(float nx, float ny, int radius,
                                     float[] mariaCos, float[] mariaSin) {
            float r = (float) Math.sqrt(nx * nx + ny * ny);
            // Halo atmosférico difuso em duas camadas (sem anel marcado).
            float halo = 0.24f * (float) Math.exp(-Math.pow((r - 1f) * 2.6f, 2))
                    + 0.10f * (float) Math.exp(-Math.pow((r - 1f) * 1.1f, 2));
            if (r >= 1f) {
                float a = r > 1.6f ? halo * smoothstep(3.2f, 1.6f, r) : halo;
                return Color.argb((int) (clamp01(a) * 255), 186, 205, 232);
            }
            float nz = (float) Math.sqrt(1f - r * r);
            float diffuse = clamp01(nx * MOON_LX + ny * MOON_LY + nz * MOON_LZ);

            // Mares lunares: manchas escuras de borda difusa e irregular.
            float mare = 0f;
            for (int i = 0; i < MOON_MARIA.length; i++) {
                float[] m = MOON_MARIA[i];
                float dx = nx - m[0];
                float dy = ny - m[1];
                float ex = (dx * mariaCos[i] + dy * mariaSin[i]) / m[2];
                float ey = (-dx * mariaSin[i] + dy * mariaCos[i]) / m[3];
                float d = (float) Math.sqrt(ex * ex + ey * ey);
                d *= 0.74f + 0.52f * fbm(nx * 3.1f + m[0] * 7f,
                        ny * 3.1f + m[1] * 7f);
                mare = Math.max(mare, m[5] * smoothstep(1.35f, 0.25f, d));
            }
            mare = clamp01(mare);

            // Textura fina da superfície.
            float tex = fbm(nx * 7f + 3f, ny * 7f + 8f);
            float tex2 = valueNoise(nx * 26f, ny * 26f);

            // Albedo: terras altas claras -> mares cinza-azulados.
            float albR = 208f + (116f - 208f) * mare;
            float albG = 213f + (127f - 213f) * mare;
            float albB = 220f + (143f - 220f) * mare;
            float texF = (0.90f + 0.20f * tex) * (0.96f + 0.08f * tex2);
            albR *= texF;
            albG *= texF;
            albB *= texF;

            // Crateras: tigela sombreada e borda com realce do lado da luz.
            float shade = 1f;
            for (float[] crater : MOON_CRATERS) {
                float dx = nx - crater[0];
                float dy = ny - crater[1];
                float cr = crater[2];
                float d = (float) Math.sqrt(dx * dx + dy * dy);
                if (d > cr * 1.7f) {
                    continue;
                }
                if (d < cr) {
                    float along = (dx * MOON_LX + dy * MOON_LY) / cr;
                    float bowl = 0.88f + 0.12f * (d / cr);
                    shade *= bowl + 0.11f * along * (1f - d / cr);
                }
                float rim = (float) Math.exp(
                        -Math.pow((d - cr) / (cr * 0.22f), 2));
                float facing = d > 1e-6f
                        ? (dx * MOON_LX + dy * MOON_LY) / d : 0f;
                shade *= 1f + 0.13f * rim * facing
                        - 0.07f * rim * Math.max(0f, -facing);
            }

            // Iluminação difusa suave + ambiente + escurecimento do limbo.
            float light = 0.40f + 0.70f * (float) Math.pow(diffuse, 1.1f);
            float limb = 0.68f + 0.32f * (float) Math.pow(nz, 0.55f);
            float f = light * limb * shade;
            float colR = clamp01(albR * f / 255f) * 255f;
            float colG = clamp01(albG * f / 255f) * 255f;
            float colB = clamp01(albB * f / 255f) * 255f;

            // Véu do halo sobre a borda e antialiasing do limbo.
            float veil = halo * 0.55f;
            colR = colR * (1f - veil) + 186f * veil;
            colG = colG * (1f - veil) + 205f * veil;
            colB = colB * (1f - veil) + 232f * veil;
            float cover = clamp01((1f - r) * radius / 1.6f + 0.5f);
            float alpha = cover + (1f - cover) * clamp01(halo);
            return Color.argb((int) (clamp01(alpha) * 255),
                    (int) colR, (int) colG, (int) colB);
        }

        private static float clamp01(float v) {
            return v < 0f ? 0f : Math.min(v, 1f);
        }

        private static float smoothstep(float a, float b, float x) {
            float t = clamp01((x - a) / (b - a));
            return t * t * (3f - 2f * t);
        }

        private static float moonHash(int ix, int iy) {
            int hash = ix * 374761393 + iy * 668265263;
            hash = (hash ^ (hash >>> 13)) * 1274126177;
            return ((hash ^ (hash >>> 16)) & 0xFFFF) / 65535f;
        }

        private static float valueNoise(float x, float y) {
            int ix = (int) Math.floor(x);
            int iy = (int) Math.floor(y);
            float fx = x - ix;
            float fy = y - iy;
            float sx = fx * fx * (3f - 2f * fx);
            float sy = fy * fy * (3f - 2f * fy);
            float a = moonHash(ix, iy);
            float b = moonHash(ix + 1, iy);
            float c = moonHash(ix, iy + 1);
            float d = moonHash(ix + 1, iy + 1);
            return a + (b - a) * sx + (c - a) * sy
                    + (a - b - c + d) * sx * sy;
        }

        private static float fbm(float x, float y) {
            return 0.55f * valueNoise(x, y)
                    + 0.28f * valueNoise(x * 2.13f + 5.2f, y * 2.13f + 1.3f)
                    + 0.17f * valueNoise(x * 4.41f + 9.1f, y * 4.41f + 7.7f);
        }

        private float frac(float v) {
            return v - (float) Math.floor(v);
        }

        private void drawTriangle(Canvas canvas, float cx, float baseY, float size) {
            Path tri = new Path();
            tri.moveTo(cx, baseY - size);
            tri.lineTo(cx - size * 0.52f, baseY);
            tri.lineTo(cx + size * 0.52f, baseY);
            tri.close();
            canvas.drawPath(tri, paint);
        }

        private void drawRidge(Canvas canvas, float w, float h, float baseFrac,
                               int color, int seed) {
            paint.setColor(color);
            Path ridge = new Path();
            ridge.moveTo(0, h);
            int peaks = 9;
            for (int i = 0; i <= peaks; i++) {
                float x = w * i / peaks;
                float lift = (0.02f + frac(seed * 0.37f + i * 0.618f) * 0.075f) * h;
                ridge.lineTo(x, h * baseFrac - lift);
                if (i < peaks) {
                    float vx = w * (i + 0.5f) / peaks;
                    float vlift = frac(seed * 0.91f + i * 0.381f) * 0.03f * h;
                    ridge.lineTo(vx, h * baseFrac - vlift);
                }
            }
            ridge.lineTo(w, h);
            ridge.close();
            canvas.drawPath(ridge, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.OPAQUE;
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
