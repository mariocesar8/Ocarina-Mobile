package com.dishii.soh;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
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
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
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
import android.view.WindowManager;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ProgressBar;
import android.os.Handler;
import android.os.Looper;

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
    private static final int REQUEST_EXPORT_SAVES = 1003;
    private static final int REQUEST_IMPORT_SAVES = 1004;

    // Paleta "noite em Hyrule": verde-azulado profundo, dourado e vidro claro.
    private static final int COLOR_GOLD = Color.rgb(232, 196, 106);
    private static final int COLOR_GOLD_SOFT = Color.rgb(246, 226, 170);
    private static final int COLOR_TEXT = Color.rgb(248, 246, 238);
    private static final int COLOR_MUTED = Color.argb(215, 205, 220, 205);
    private static final int COLOR_OK = Color.rgb(150, 230, 170);
    private static final int COLOR_MISSING = Color.rgb(255, 190, 140);
    private static final String APP_VERSION = "1.0.0";

    // Presets graficos (topo de Configuracoes > Graficos): cada preset e
    // so um conjunto das opcoes reais que ja existem abaixo no card
    // (resolucao interna, FPS, anti-aliasing, distancia e VSync, este
    // ligado em todos). Nao ha estado guardado do preset: o ativo e
    // calculado dos valores atuais das CVars a cada desenho da tela,
    // entao mudar qualquer opcao na mao depois vira "Personalizado"
    // sem quebrar nada.
    private static final String[] PRESET_NAMES = {"Leve", "Normal", "Alto", "Ultra"};
    private static final float[] PRESET_RESOLUTION = {0.5f, 1.0f, 1.0f, 1.5f};
    private static final int[] PRESET_FPS = {30, 60, 90, 120};
    // Anti-aliasing no mesmo esquema dos botoes abaixo: FXAA e o
    // pos-filtro ligado com MSAA desligado (1); MSAA desliga o pos-filtro.
    private static final int[] PRESET_MSAA = {1, 1, 2, 4};
    private static final int[] PRESET_POST_FILTER = {0, 1, 0, 0};
    private static final int[] PRESET_DRAW_DISTANCE = {1, 1, 2, 3};

    private String currentScreen = "home";
    // Tela do conteúdo atualmente exibido e sua rolagem: ao reconstruir a
    // mesma tela (ex.: mudar uma configuração), a posição é restaurada em
    // vez de "teletransportar" para o topo.
    private String displayedScreen;
    // Barrinha da tela inicial (preparação/extração em segundo plano).
    private final Handler homeHandler = new Handler(Looper.getMainLooper());
    private ProgressBar homeProgressBar;
    private TextView homeProgressLabel;
    private String homeStateKey;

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

    // Música ambiente original, embutida no APK (assets/musica.m4a):
    // loop baixinho só no launcher, com fade-in/out. Mecânica reativada
    // do histórico (1fedad9), adaptada: sem seletor de arquivo, a música
    // já vem no aplicativo e toca para todo mundo. O loop NÃO usa o
    // looping nativo do MediaPlayer (emenda com corte seco): um monitor
    // observa a posição, faz fade-out nos últimos segundos e, ao
    // terminar, reinicia do começo com fade-in — emenda suave.
    private static final long MUSIC_LOOP_FADE_MS = 2000;
    private static final long MUSIC_LOOP_MONITOR_MS = 200;
    private MediaPlayer musicPlayer;
    private boolean musicPrepared;
    private boolean musicExtracting;
    private boolean musicLoopFadeOutActive;
    private float musicVolumeNow;
    private float musicDuckFactor = 1f;
    private final Handler musicFadeHandler = new Handler(Looper.getMainLooper());
    private Runnable musicFadeStep;
    private final Runnable musicLoopMonitor = new Runnable() {
        @Override
        public void run() {
            checkAmbientMusicLoopSeam();
        }
    };
    private AudioManager audioManager;
    private AudioFocusRequest musicFocusRequest;
    private boolean musicFocusHeld;
    private final AudioManager.OnAudioFocusChangeListener musicFocusListener =
            change -> {
                if (change == AudioManager.AUDIOFOCUS_LOSS
                        || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    musicFocusHeld = false;
                    pauseAmbientMusicNow();
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    musicDuckFactor = 0.25f;
                    applyMusicVolume();
                } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                    musicDuckFactor = 1f;
                    musicFocusHeld = true;
                    if (activityResumed) {
                        refreshAmbientMusic();
                    }
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Tela cheia de verdade também na interface inicial: barra de
        // notificações (horário, Wi-Fi) e de navegação escondidas em
        // todo o aplicativo, igual ao jogo (MainActivity). Antes do
        // setContentView para a primeira tela já nascer em tela cheia.
        setupImmersiveMode();
        // Migra a pasta antiga para OcarinaMobile antes de qualquer uso.
        OcarinaData.resolveDataRoot(this);
        // Beta 0.2: câmera/mira normais por padrão (migração única).
        OcarinaData.migrateCameraInvertOnce(this);
        setContentView(buildLayers());
        showHome();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Voltou do jogo, de permissão ou do seletor de arquivo: as
        // barras podem ter reaparecido, tela cheia de novo.
        applyImmersiveMode();
        activityResumed = true;
        // Atualiza status (arquivos/mods) ao voltar do jogo ou de outra tela.
        showScreen(currentScreen);
        refreshBackgroundVideo();
        refreshAmbientMusic();
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        pauseBackgroundVideo();
        // Fade-out curto e pausa ao sair do launcher/iniciar o jogo.
        fadeOutAmbientMusic();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseBackgroundVideo();
        releaseAmbientMusic();
        super.onDestroy();
    }

    // ------------------------------------------------ Tela cheia (immersive)
    // Mesmo comportamento do jogo (MainActivity): barra de notificações
    // e de navegação escondidas; arrastar da borda mostra as barras por
    // instantes e elas somem sozinhas. O tema do launcher não é
    // fullscreen, por isso a barra de notificações aparecia na tela
    // inicial. Esconder uma vez só não basta: voltar de permissão,
    // seletor de arquivo, diálogo ou do jogo pode trazer as barras de
    // volta, então reaplicamos ao retomar foco/resume e vigiamos os
    // insets: se as barras reaparecerem com o launcher em foco,
    // escondemos de novo. Nada aqui intercepta toque nem muda o
    // desenho: o conteúdo só passa a ocupar a tela inteira, e a escala
    // adaptativa (uiScale) continua valendo do mesmo jeito.

    private final Handler immersiveHandler =
            new Handler(Looper.getMainLooper());
    private final Runnable rehideSystemBars = this::applyImmersiveMode;

    private void setupImmersiveMode() {
        // Conteúdo até as bordas da tela (inclusive sob o recorte da
        // câmera): sem isto, mostrar/esconder as barras redimensiona a
        // interface e o layout adaptativo fica pulando de tamanho.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        View decor = getWindow().getDecorView();
        // Só observamos os insets, sem consumir (o layout não muda).
        ViewCompat.setOnApplyWindowInsetsListener(decor, (view, insets) -> {
            boolean visible = insets.isVisible(
                    WindowInsetsCompat.Type.statusBars()
                            | WindowInsetsCompat.Type.navigationBars());
            if (!visible) {
                immersiveHandler.removeCallbacks(rehideSystemBars);
            } else if (hasWindowFocus()) {
                // Arrastar da borda: as barras são temporárias e somem
                // sozinhas; o atraso é só rede de segurança.
                immersiveHandler.removeCallbacks(rehideSystemBars);
                immersiveHandler.postDelayed(rehideSystemBars, 2500);
            }
            return insets;
        });
        applyImmersiveMode();
    }

    private void applyImmersiveMode() {
        getWindow().clearFlags(
                WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams params = getWindow().getAttributes();
            if (params.layoutInDisplayCutoutMode
                    != WindowManager.LayoutParams
                            .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                params.layoutInDisplayCutoutMode = WindowManager
                        .LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(params);
            }
        }
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(),
                        getWindow().getDecorView());
        // Arrastar da borda mostra as barras por instantes (para ver
        // horário/sair) e elas somem sozinhas, como no jogo.
        controller.setSystemBarsBehavior(WindowInsetsControllerCompat
                .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.systemBars());
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Android 10 e anteriores: immersive sticky pelas flags
            // clássicas (o controller acima já cobre, isto garante o
            // layout sob as barras nessas versões).
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // Voltou de diálogo/permissão/seletor/outra tela: tela
            // cheia de novo.
            applyImmersiveMode();
        }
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
        int restoreScrollY = -1;
        if (currentScreen.equals(displayedScreen)
                && contentContainer.getChildCount() > 0
                && contentContainer.getChildAt(0) instanceof ScrollView
                && content instanceof ScrollView) {
            restoreScrollY = ((ScrollView) contentContainer.getChildAt(0)).getScrollY();
        }
        contentContainer.removeAllViews();
        contentContainer.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        displayedScreen = currentScreen;
        if (restoreScrollY > 0) {
            final ScrollView scroll = (ScrollView) content;
            final int y = restoreScrollY;
            scroll.post(() -> scroll.scrollTo(0, y));
        }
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
            // Ligado = sempre em loop (sem opcao separada de loop).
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

    // ---------------------------------------------------- Música ambiente
    // Música original embutida em assets/musica.m4a. Toca inteira e
    // fica em loop, bem baixinho, só no launcher: fade-in ao abrir,
    // fade-out nos últimos segundos e fade-in ao reiniciar (emenda
    // suave, sem corte seco), fade-out ao iniciar o jogo ou sair,
    // pausa em onPause, retoma em onResume, libera em onDestroy.
    // Desligada nas Configurações = silêncio, custo zero.
    // O asset pode estar comprimido no APK; extrai uma vez para o cache
    // (nome com a versão), como o vídeo de fundo. Foco de áudio
    // transitório que permite "duck": se outro app assumir o áudio,
    // pausa sem brigar e retoma quando o foco voltar.

    private float ambientMusicTargetVolume() {
        // Volume fixo, bem baixinho: 15% do volume original do
        // arquivo. Sem controle de volume — só ligar/desligar.
        return OcarinaData.AMBIENT_MUSIC_VOLUME_FRACTION;
    }

    private void refreshAmbientMusic() {
        boolean enabled = OcarinaData.prefs(this).getBoolean(
                OcarinaData.PREF_AMBIENT_MUSIC_ENABLED, true);
        if (!enabled) {
            stopAmbientMusic();
            return;
        }
        if (musicPlayer != null) {
            if (activityResumed && musicPrepared) {
                startAmbientMusicWithFadeIn();
            }
            return;
        }
        if (musicExtracting) {
            return;
        }
        musicExtracting = true;
        new Thread(() -> {
            File extracted = extractBundledAmbientMusic();
            runOnUiThread(() -> {
                musicExtracting = false;
                boolean stillEnabled = OcarinaData.prefs(this).getBoolean(
                        OcarinaData.PREF_AMBIENT_MUSIC_ENABLED, true);
                if (extracted != null && stillEnabled && musicPlayer == null) {
                    startAmbientMusicPlayer(extracted);
                }
            });
        }).start();
    }

    private File extractBundledAmbientMusic() {
        File extracted = new File(getCacheDir(),
                "musica-asset-" + APP_VERSION + ".m4a");
        if (extracted.isFile() && extracted.length() > 0) {
            return extracted;
        }
        try (InputStream in = getAssets().open(OcarinaData.AMBIENT_MUSIC_ASSET);
             OutputStream out = new FileOutputStream(extracted)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return extracted.length() > 0 ? extracted : null;
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível extrair a música ambiente embutida", e);
            return null;
        }
    }

    private void startAmbientMusicPlayer(File sourceFile) {
        try {
            MediaPlayer player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            player.setDataSource(sourceFile.getAbsolutePath());
            // Sem looping nativo: o reinício é manual, com fade-out no
            // final e fade-in ao recomeçar (ver monitor da emenda).
            player.setLooping(false);
            player.setVolume(0f, 0f);
            player.setOnPreparedListener(mp -> {
                musicPrepared = true;
                if (activityResumed) {
                    startAmbientMusicWithFadeIn();
                }
            });
            player.setOnCompletionListener(mp -> onAmbientMusicCompleted(mp));
            player.setOnErrorListener((mp, what, extra) -> {
                Log.w(TAG, "Erro na música ambiente (" + what + "/" + extra
                        + "); silêncio no launcher.");
                stopAmbientMusic();
                return true;
            });
            musicPlayer = player;
            musicPrepared = false;
            musicVolumeNow = 0f;
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível abrir a música ambiente.", e);
            stopAmbientMusic();
        }
    }

    private boolean requestMusicAudioFocus() {
        if (musicFocusHeld) {
            return true;
        }
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        }
        if (audioManager == null) {
            return true;
        }
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (musicFocusRequest == null) {
                musicFocusRequest = new AudioFocusRequest.Builder(
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(musicFocusListener)
                        .build();
            }
            result = audioManager.requestAudioFocus(musicFocusRequest);
        } else {
            result = audioManager.requestAudioFocus(musicFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
        }
        musicFocusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return musicFocusHeld;
    }

    private void abandonMusicAudioFocus() {
        if (audioManager != null && musicFocusHeld) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && musicFocusRequest != null) {
                audioManager.abandonAudioFocusRequest(musicFocusRequest);
            } else {
                audioManager.abandonAudioFocus(musicFocusListener);
            }
        }
        musicFocusHeld = false;
        musicDuckFactor = 1f;
    }

    private void applyMusicVolume() {
        if (musicPlayer != null) {
            float volume = Math.max(0f, Math.min(
                    OcarinaData.AMBIENT_MUSIC_VOLUME_FRACTION,
                    musicVolumeNow * musicDuckFactor));
            try {
                musicPlayer.setVolume(volume, volume);
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private void cancelMusicFade() {
        if (musicFadeStep != null) {
            musicFadeHandler.removeCallbacks(musicFadeStep);
            musicFadeStep = null;
        }
    }

    /** Fade suave do volume atual até o alvo, em passos de 50 ms. */
    private void fadeMusicTo(float target, long durationMs, Runnable onDone) {
        cancelMusicFade();
        final float start = musicVolumeNow;
        final long startTime = System.currentTimeMillis();
        musicFadeStep = new Runnable() {
            @Override
            public void run() {
                float fraction = durationMs <= 0 ? 1f
                        : Math.min(1f, (System.currentTimeMillis() - startTime)
                                / (float) durationMs);
                musicVolumeNow = start + (target - start) * fraction;
                applyMusicVolume();
                if (fraction < 1f) {
                    musicFadeHandler.postDelayed(this, 50);
                } else {
                    musicFadeStep = null;
                    if (onDone != null) {
                        onDone.run();
                    }
                }
            }
        };
        musicFadeHandler.post(musicFadeStep);
    }

    private void scheduleMusicLoopMonitor() {
        musicFadeHandler.removeCallbacks(musicLoopMonitor);
        musicFadeHandler.postDelayed(musicLoopMonitor, MUSIC_LOOP_MONITOR_MS);
    }

    private void cancelMusicLoopMonitor() {
        musicFadeHandler.removeCallbacks(musicLoopMonitor);
        musicLoopFadeOutActive = false;
    }

    /**
     * Emenda do loop: perto do final, fade-out até o silêncio no tempo
     * que resta da música. O reinício com fade-in fica no
     * OnCompletionListener. Roda só enquanto a música toca.
     */
    private void checkAmbientMusicLoopSeam() {
        if (musicPlayer == null || !musicPrepared) {
            return;
        }
        try {
            if (!musicPlayer.isPlaying()) {
                return;
            }
            int duration = musicPlayer.getDuration();
            int position = musicPlayer.getCurrentPosition();
            if (duration > 0 && !musicLoopFadeOutActive) {
                long remainingMs = (long) duration - position;
                if (remainingMs <= MUSIC_LOOP_FADE_MS) {
                    musicLoopFadeOutActive = true;
                    fadeMusicTo(0f, Math.max(remainingMs, 1), null);
                }
            }
        } catch (IllegalStateException ignored) {
            return;
        }
        scheduleMusicLoopMonitor();
    }

    /** Terminou de tocar inteira: volta ao começo e entra com fade-in. */
    private void onAmbientMusicCompleted(MediaPlayer mp) {
        cancelMusicLoopMonitor();
        if (musicPlayer != mp) {
            return;
        }
        // Deixa já posicionada no começo: se o launcher estiver pausado
        // ou a música desligada, o próximo start toca do início.
        try {
            mp.seekTo(0);
        } catch (IllegalStateException ignored) {
        }
        boolean enabled = OcarinaData.prefs(this).getBoolean(
                OcarinaData.PREF_AMBIENT_MUSIC_ENABLED, true);
        if (!enabled || !activityResumed || !requestMusicAudioFocus()) {
            musicVolumeNow = 0f;
            applyMusicVolume();
            return;
        }
        try {
            musicVolumeNow = 0f;
            applyMusicVolume();
            mp.start();
        } catch (IllegalStateException ignored) {
            return;
        }
        fadeMusicTo(ambientMusicTargetVolume(), MUSIC_LOOP_FADE_MS, null);
        scheduleMusicLoopMonitor();
    }

    private void startAmbientMusicWithFadeIn() {
        if (musicPlayer == null || !musicPrepared || !activityResumed) {
            return;
        }
        if (!requestMusicAudioFocus()) {
            return;
        }
        try {
            if (!musicPlayer.isPlaying()) {
                musicVolumeNow = 0f;
                applyMusicVolume();
                musicPlayer.start();
            }
        } catch (IllegalStateException ignored) {
            return;
        }
        // Não desfaz o fade-out da emenda do loop se ele já começou.
        if (!musicLoopFadeOutActive) {
            fadeMusicTo(ambientMusicTargetVolume(), 1200, null);
        }
        scheduleMusicLoopMonitor();
    }

    /** Fade-out curto e pausa (iniciar o jogo, sair do launcher). */
    private void fadeOutAmbientMusic() {
        if (musicPlayer == null || !musicPrepared) {
            return;
        }
        boolean playing;
        try {
            playing = musicPlayer.isPlaying();
        } catch (IllegalStateException e) {
            playing = false;
        }
        if (!playing) {
            return;
        }
        cancelMusicLoopMonitor();
        fadeMusicTo(0f, 600, this::pauseAmbientMusicNow);
    }

    private void pauseAmbientMusicNow() {
        cancelMusicLoopMonitor();
        cancelMusicFade();
        if (musicPlayer != null) {
            try {
                if (musicPlayer.isPlaying()) {
                    musicPlayer.pause();
                }
            } catch (IllegalStateException ignored) {
            }
        }
        musicVolumeNow = 0f;
        applyMusicVolume();
    }

    private void stopAmbientMusic() {
        cancelMusicLoopMonitor();
        cancelMusicFade();
        if (musicPlayer != null) {
            try {
                musicPlayer.release();
            } catch (Exception ignored) {
            }
            musicPlayer = null;
        }
        musicPrepared = false;
        musicVolumeNow = 0f;
        abandonMusicAudioFocus();
    }

    private void releaseAmbientMusic() {
        stopAmbientMusic();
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
            showFiles();
        } else if ("settings".equals(screen)) {
            showSettings();
        } else if ("about".equals(screen)) {
            showAbout();
        } else {
            showHome();
        }
    }

    // ------------------------------------------------------------ Tela inicial

    /**
     * Tela inicial adaptativa, sem rolagem: o conteúdo tem largura máxima
     * legível centralizada (tablet não estica, vídeo respira) e ocupa a
     * altura toda com espaçadores flexíveis. O botão principal reflete o
     * estado real: preparar arquivos → selecionar ROM → extraindo (com
     * barrinha, em segundo plano) → INICIAR JOGO só quando tudo pronto.
     * O usuário nunca vê a tela de extração antiga do motor.
     */
    private void showHome() {
        currentScreen = "home";
        homeHandler.removeCallbacksAndMessages(null);
        LinearLayout root = screenRoot();
        root.setPadding(sdp(24), sdp(18), sdp(24), sdp(16));

        TextView emblem = text("▲\n▲  ▲", 15, COLOR_GOLD, true);
        emblem.setGravity(Gravity.CENTER);
        emblem.setLineSpacing(0f, 0.82f);
        emblem.setShadowLayer(dp(10), 0, 0, Color.argb(160, 232, 196, 106));
        root.addView(emblem);
        root.addView(spacer(6));

        TextView title = text("OCARINA MOBILE", 34,
                COLOR_TEXT, true);
        title.setGravity(Gravity.CENTER);
        title.setLetterSpacing(0.14f);
        title.setShadowLayer(dp(14), 0, dp(2), Color.argb(140, 0, 0, 0));
        root.addView(title);
        root.addView(spacer(10));
        root.addView(goldDivider());
        root.addView(flexSpacer());

        // ---- Estado e botão principal
        boolean permission = OcarinaData.hasStoragePermission();
        boolean prepared = permission && OcarinaPreparation.isPrepared(this);
        boolean extracted = permission && OcarinaData.hasExtractedGameData(this);
        File rom = permission ? OcarinaData.findRomFile(this) : null;
        boolean running = OcarinaPrepareService.running;
        boolean interrupted = OcarinaPrepareService.wasInterrupted(this);
        String error = running ? null : OcarinaPrepareService.savedError(this);
        boolean ready = prepared && extracted && !running;

        String statusMessage;
        int statusColor;
        String buttonLabel;
        Runnable buttonAction;
        boolean buttonEnabled = true;
        if (running) {
            statusMessage = OcarinaPrepareService.lastWasExtract
                    ? "Extraindo a ROM…"
                    : "Preparando arquivos do jogo…";
            statusColor = COLOR_GOLD_SOFT;
            buttonLabel = OcarinaPrepareService.lastWasExtract
                    ? "EXTRAINDO A ROM…" : "PREPARANDO ARQUIVOS…";
            buttonAction = null;
            buttonEnabled = false;
        } else if (!permission) {
            statusMessage = "○  Permissão de armazenamento pendente";
            statusColor = COLOR_MISSING;
            buttonLabel = "PERMITIR ACESSO AO ARMAZENAMENTO";
            buttonAction = this::requestStoragePermission;
        } else if (error != null) {
            statusMessage = "⚠  " + error;
            statusColor = COLOR_MISSING;
            buttonLabel = "TENTAR DE NOVO";
            boolean wasExtract = OcarinaPrepareService.savedWasExtract(this);
            buttonAction = () -> {
                OcarinaPrepareService.clearSavedState(this);
                if (wasExtract && rom != null) {
                    startExtractService(rom);
                } else {
                    startPrepareService();
                }
                showHome();
            };
        } else if (interrupted) {
            statusMessage = "○  Preparação interrompida. Toque para retomar.";
            statusColor = COLOR_MISSING;
            buttonLabel = "RETOMAR PREPARAÇÃO";
            buttonAction = () -> {
                OcarinaPrepareService.clearSavedState(this);
                if (prepared && rom != null && !extracted) {
                    startExtractService(rom);
                } else {
                    startPrepareService();
                }
                showHome();
            };
        } else if (!prepared) {
            statusMessage = "○  Prepare os arquivos do jogo para começar";
            statusColor = COLOR_MISSING;
            buttonLabel = "PREPARAR ARQUIVOS DO JOGO";
            buttonAction = () -> {
                startPrepareService();
                showHome();
            };
        } else if (!extracted && rom == null) {
            statusMessage = "○  Selecione uma ROM para começar";
            statusColor = COLOR_MISSING;
            buttonLabel = "▤  SELECIONAR ROM";
            buttonAction = () -> openPicker(REQUEST_IMPORT_ROM);
        } else if (!extracted) {
            statusMessage = "○  ROM pronta para extrair: " + rom.getName();
            statusColor = COLOR_MISSING;
            buttonLabel = "EXTRAIR ROM";
            buttonAction = () -> {
                startExtractService(rom);
                showHome();
            };
        } else {
            statusMessage = "●  Pronto para iniciar";
            statusColor = COLOR_OK;
            buttonLabel = "▶  INICIAR JOGO";
            buttonAction = this::startGame;
        }
        homeStateKey = buttonLabel + "|" + statusMessage;

        LinearLayout statusCard = card();
        TextView status = text(statusMessage, 16, statusColor, true);
        status.setGravity(Gravity.CENTER);
        statusCard.addView(status);
        if (running) {
            statusCard.addView(spacer(10));
            homeProgressBar = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleHorizontal);
            homeProgressBar.setMax(100);
            homeProgressBar.setProgress(OcarinaPrepareService.percent);
            homeProgressBar.setProgressTintList(
                    ColorStateList.valueOf(COLOR_GOLD));
            homeProgressBar.setProgressBackgroundTintList(
                    ColorStateList.valueOf(Color.argb(90, 255, 255, 255)));
            statusCard.addView(homeProgressBar);
            homeProgressLabel = text(OcarinaPrepareService.stageText
                            + "  (" + OcarinaPrepareService.percent + "%)",
                    13, COLOR_MUTED, false);
            homeProgressLabel.setGravity(Gravity.CENTER);
            statusCard.addView(spacer(6));
            statusCard.addView(homeProgressLabel);
        } else {
            homeProgressBar = null;
            homeProgressLabel = null;
        }
        root.addView(statusCard);
        root.addView(spacer(14));

        Button play = primaryButton(buttonLabel);
        play.setEnabled(buttonEnabled);
        if (!buttonEnabled) {
            play.setAlpha(0.65f);
        }
        if (buttonAction != null) {
            play.setOnClickListener(v -> buttonAction.run());
        }
        root.addView(play);
        root.addView(flexSpacer());

        // Grade: Configurações | Arquivos do jogo (ROM + Texturas/Mods) /
        //        Sobre (largura toda).
        root.addView(menuRow(
                menuTile("⚙", "Configurações",
                        "FPS, gráficos, jogabilidade e controles",
                        v -> showSettings()),
                menuTile("▤", "Arquivos do jogo",
                        "ROM, pasta raiz e Texturas/Mods",
                        v -> showFiles())));
        Button aboutTile = menuTile("ⓘ", "Sobre",
                "Versão e informações", v -> showAbout());
        LinearLayout.LayoutParams aboutParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        aboutParams.setMargins(0, 0, 0, dp(10));
        root.addView(aboutTile, aboutParams);

        TextView version = text("Ocarina Mobile " + APP_VERSION,
                12, COLOR_MUTED, false);
        version.setGravity(Gravity.CENTER);
        root.addView(version);

        setScreenContent(centeredContent(root));
        if (running) {
            scheduleHomeProgressPoll();
        }
    }

    private View flexSpacer() {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return view;
    }

    /** Atualiza a barrinha; quando o estado muda, redesenha a tela inicial. */
    private void scheduleHomeProgressPoll() {
        homeHandler.postDelayed(() -> {
            if (!"home".equals(currentScreen) || !activityResumed) {
                return;
            }
            if (!OcarinaPrepareService.running) {
                showHome();
                return;
            }
            if (homeProgressBar != null) {
                homeProgressBar.setProgress(OcarinaPrepareService.percent);
            }
            if (homeProgressLabel != null) {
                homeProgressLabel.setText(OcarinaPrepareService.stageText
                        + "  (" + OcarinaPrepareService.percent + "%)");
            }
            scheduleHomeProgressPoll();
        }, 500);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{"android.permission.POST_NOTIFICATIONS"}, 4203);
        }
    }

    private void startPrepareService() {
        requestNotificationPermissionIfNeeded();
        OcarinaPrepareService.clearSavedState(this);
        OcarinaPrepareService.startPrepare(this);
    }

    private void startExtractService(File rom) {
        requestNotificationPermissionIfNeeded();
        OcarinaPrepareService.clearSavedState(this);
        OcarinaPrepareService.startExtract(this, rom);
    }

    private void startGame() {
        // O vídeo de fundo é só do launcher: para antes de abrir o jogo
        // (onPause também pausa, mas aqui é explícito e imediato).
        pauseBackgroundVideo();
        fadeOutAmbientMusic();
        // Garante que o menu interno do motor nao comece aberto (o estado
        // fica gravado no config; as configuracoes vivem neste launcher).
        OcarinaData.setCVarInt(this, "gOpenWindows.Menu", 0);
        // Um toque só: o motor lê a configuração uma vez, ao abrir. Se
        // o jogo ainda estiver vivo em segundo plano com configuração
        // gráfica antiga, trazer a tarefa dele para a frente não
        // atualizaria nada (era o fecha-e-abre de novo). Nesse caso,
        // encerra o processo antigo do jogo e abre um novo já com a
        // configuração atual — tudo neste mesmo toque. Sem mudança
        // gráfica, o jogo vivo volta como estava.
        final String signature = OcarinaData.graphicsSignature(this);
        String[] marker = OcarinaData.readGameMarker(this);
        if (marker != null && !signature.equals(marker[1])) {
            final int oldPid = Integer.parseInt(marker[0]);
            OcarinaData.clearGameMarker(this);
            android.os.Process.killProcess(oldPid);
            // Espera o processo antigo morrer antes de abrir o novo,
            // para a tarefa singleInstance antiga não ser reaproveitada.
            new Thread(() -> {
                for (int i = 0; i < 60; i++) {
                    if (!new java.io.File("/proc/" + oldPid).exists()) {
                        break;
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                runOnUiThread(() -> launchGame(signature));
            }, "ocarina-restart-game").start();
            return;
        }
        launchGame(signature);
    }

    private void launchGame(String signature) {
        // Cadeia real existente: MainActivity -> SDLActivity -> SDL_main.
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(OcarinaData.EXTRA_GRAPHICS_SIGNATURE, signature);
        startActivity(intent);
    }

    // --------------------------------------------------------------- Arquivos

    private void showFiles() {
        currentScreen = "files";
        LinearLayout root = screenRoot();
        root.addView(header("Arquivos do jogo",
                "Você fornece seus próprios arquivos. Nenhuma ROM é incluída no aplicativo."));
        root.addView(spacer(12));

        // Abrir a pasta do jogo acima de tudo.
        Button openFolder = primaryButton("Abrir pasta do jogo");
        openFolder.setOnClickListener(v -> openDataFolder());
        root.addView(openFolder);
        root.addView(spacer(6));
        root.addView(text("Pasta raiz: " + OcarinaData.dataRoot(this).getAbsolutePath(),
                13, COLOR_MUTED, false));
        root.addView(spacer(14));

        if (!OcarinaData.hasStoragePermission()) {
            LinearLayout card = card();
            card.addView(text("Permissão de armazenamento pendente: sem ela não é "
                    + "possível detectar a ROM na pasta raiz.", 14, COLOR_MISSING, false));
            root.addView(card);
            root.addView(spacer(14));
            Button permission = primaryButton("Permitir acesso ao armazenamento");
            permission.setOnClickListener(v -> requestStoragePermission());
            root.addView(permission);
            root.addView(spacer(14));
            root.addView(backButton());
            setScreenContent(scroll(root));
            return;
        }

        // ROM como item principal. Várias ROMs podem ficar na pasta; a
        // escolhida é a que o jogo abre/extrai.
        LinearLayout romCard = card();
        romCard.addView(text("ROM", 16, COLOR_GOLD, true));
        romCard.addView(spacer(6));
        File activeRom = OcarinaData.findRomFile(this);
        List<File> roms = OcarinaData.listRomFiles(this);
        if (activeRom != null) {
            romCard.addView(text(activeRom.getName(), 15, COLOR_TEXT, true));
            romCard.addView(text(OcarinaData.formatSize(activeRom.length())
                    + "  •  ROM escolhida, na pasta raiz", 13, COLOR_MUTED, false));
        } else if (OcarinaData.hasExtractedGameData(this)) {
            romCard.addView(text("Dados do jogo já extraídos", 15, COLOR_TEXT, true));
            romCard.addView(text("Nenhuma ROM na pasta raiz; o jogo já tem os "
                    + "dados extraídos.", 13, COLOR_MUTED, false));
        } else {
            romCard.addView(text("Nenhuma ROM encontrada", 15, COLOR_TEXT, true));
            romCard.addView(text("Selecione a sua ROM (.z64, .n64 ou .v64) "
                    + "para começar.", 13, COLOR_MUTED, false));
        }
        romCard.addView(spacer(10));
        Button selectRom = smallButton(activeRom == null
                ? "Selecionar ROM" : "Selecionar outra ROM");
        selectRom.setOnClickListener(v -> openPicker(REQUEST_IMPORT_ROM));
        romCard.addView(selectRom);
        if (activeRom != null) {
            Button deleteRom = smallButton("Excluir ROM escolhida");
            deleteRom.setOnClickListener(v -> confirmDeleteRom(activeRom));
            romCard.addView(deleteRom);
        }
        if (roms.size() > 1) {
            romCard.addView(spacer(8));
            romCard.addView(text("ROMs na pasta — toque para escolher qual abrir:",
                    13, COLOR_MUTED, false));
            for (File rom : roms) {
                boolean isActive = activeRom != null
                        && rom.getName().equals(activeRom.getName());
                Button romButton = smallButton((isActive ? "✓ " : "")
                        + rom.getName() + "  (" + OcarinaData.formatSize(rom.length()) + ")");
                romButton.setOnClickListener(v -> {
                    OcarinaData.setActiveRom(this, rom);
                    toast("ROM escolhida: " + rom.getName());
                    showFiles();
                });
                romCard.addView(romButton);
            }
        }
        root.addView(romCard);
        root.addView(spacer(14));

        // Saves: exportar/importar backup, aqui em Arquivos do jogo.
        LinearLayout savesCard = card();
        savesCard.addView(text("Saves", 16, COLOR_GOLD, true));
        savesCard.addView(spacer(6));
        List<File> saves = OcarinaData.listSaveFiles(this);
        if (saves.isEmpty()) {
            savesCard.addView(text("Nenhum save ainda", 15, COLOR_TEXT, true));
            savesCard.addView(text("Jogue e salve uma vez; depois o backup "
                    + "dos saves aparece aqui.", 13, COLOR_MUTED, false));
        } else {
            for (File save : saves) {
                savesCard.addView(text("•  "
                        + OcarinaData.saveDisplayName(save.getName())
                        + "  (" + OcarinaData.formatSize(save.length()) + ")",
                        13, COLOR_MUTED, false));
            }
            savesCard.addView(spacer(6));
            savesCard.addView(text("Exportar guarda um ZIP com esses saves "
                    + "onde você escolher. Importar restaura um ZIP desses; "
                    + "antes, o aplicativo guarda uma cópia dos saves "
                    + "atuais na pasta backups, sem apagar nada.",
                    13, COLOR_MUTED, false));
        }
        savesCard.addView(spacer(10));
        Button exportSaves = smallButton("Exportar saves");
        exportSaves.setOnClickListener(v -> {
            if (OcarinaData.listSaveFiles(this).isEmpty()) {
                toast("Nenhum save para exportar ainda.");
                return;
            }
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.setType("application/zip");
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm",
                    java.util.Locale.US).format(new java.util.Date());
            intent.putExtra(Intent.EXTRA_TITLE,
                    "ocarina-mobile-saves-" + stamp + ".zip");
            try {
                startActivityForResult(intent, REQUEST_EXPORT_SAVES);
            } catch (Exception e) {
                toast("Não consegui abrir o seletor de arquivos.");
            }
        });
        savesCard.addView(exportSaves);
        Button importSaves = smallButton("Importar saves");
        importSaves.setOnClickListener(v -> openPicker(REQUEST_IMPORT_SAVES));
        savesCard.addView(importSaves);
        root.addView(savesCard);
        root.addView(spacer(14));

        // Texturas/Mods: chave única. Ligada, tudo que está na pasta mods
        // entra no jogo automaticamente; sem seleção item a item.
        boolean modsEnabled = OcarinaData.areModsEnabled(this);
        root.addView(switchRow("Texturas/Mods",
                "Ligado, tudo que está na pasta mods entra no jogo "
                        + "automaticamente. Vale na próxima abertura.",
                modsEnabled,
                checked -> {
                    OcarinaData.setAllModsEnabled(this, checked);
                    toast(checked
                            ? "Texturas/Mods ligados. Vale na próxima abertura."
                            : "Texturas/Mods desligados. Vale na próxima abertura.");
                }));
        root.addView(spacer(10));
        Button importMod = smallButton("Importar pacote (.o2r) para a pasta mods");
        importMod.setOnClickListener(v -> openPicker(REQUEST_IMPORT_MOD));
        root.addView(importMod);
        root.addView(spacer(10));
        List<File> mods = OcarinaData.listModFiles(this);
        LinearLayout modsCard = card();
        if (mods.isEmpty()) {
            modsCard.addView(text("Nenhum pacote na pasta mods", 15, COLOR_TEXT, true));
            modsCard.addView(text("Coloque texture packs ou mods .o2r em "
                    + OcarinaData.modsDir(this).getAbsolutePath()
                    + " e eles entram sozinhos com a chave ligada.",
                    13, COLOR_MUTED, false));
        } else {
            modsCard.addView(text(mods.size() + (mods.size() == 1
                    ? " pacote na pasta mods" : " pacotes na pasta mods"),
                    15, COLOR_TEXT, true));
            for (File mod : mods) {
                modsCard.addView(text("•  " + OcarinaData.modName(mod)
                        + "  (" + OcarinaData.formatSize(mod.length()) + ")",
                        13, COLOR_MUTED, false));
            }
        }
        root.addView(modsCard);
        root.addView(spacer(14));
        root.addView(backButton());
        setScreenContent(scroll(root));
    }

    /** Excluir a ROM escolhida só com confirmação; dados extraídos ficam. */
    private void confirmDeleteRom(File rom) {
        new AlertDialog.Builder(this)
                .setTitle("Excluir ROM?")
                .setMessage("Apagar " + rom.getName() + " da pasta raiz? "
                        + "Saves e dados já extraídos não são apagados.")
                .setPositiveButton("Excluir", (dialog, which) -> {
                    boolean deleted = rom.delete();
                    if (deleted) {
                        OcarinaData.setActiveRom(this, null);
                        toast("ROM excluída.");
                    } else {
                        toast("Não consegui excluir. Confira a permissão "
                                + "de armazenamento.");
                    }
                    showFiles();
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /**
     * Abre a pasta raiz no gerenciador de arquivos. Cadeia de fallbacks
     * seguros — nenhum caminho pode fechar o app (bug corrigido: antes só
     * ActivityNotFoundException era tratada e outras falhas derrubavam o
     * launcher):
     * 1. ACTION_OPEN_DOCUMENT_TREE com URI inicial da pasta;
     * 2. ACTION_VIEW no documento da pasta;
     * 3. toast com o caminho completo.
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
            try {
                Uri treeUri = DocumentsContract.buildTreeDocumentUri(
                        "com.android.externalstorage.documents", documentId);
                Intent treeIntent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                treeIntent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, treeUri);
                treeIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                startActivity(treeIntent);
                return;
            } catch (Exception e) {
                Log.w(TAG, "Abrir pasta (tree) falhou; tentando documento", e);
            }
            try {
                Uri uri = DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", documentId);
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, "vnd.android.document/directory");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                startActivity(intent);
                return;
            } catch (Exception e) {
                Log.w(TAG, "Abrir pasta (documento) falhou", e);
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
            File destination = new File(OcarinaData.dataRoot(this), name);
            copyInBackground(uri, destination, "ROM importada: " + name,
                    () -> {
                        OcarinaData.setActiveRom(this, destination);
                        // Selecionou a ROM: extração começa sozinha, com
                        // barrinha na tela inicial, em segundo plano.
                        if (!OcarinaData.hasExtractedGameData(this)) {
                            startExtractService(destination);
                        }
                        showHome();
                    });
        } else if (requestCode == REQUEST_IMPORT_MOD) {
            if (!name.toLowerCase().endsWith(".o2r")) {
                toast("Pacote não reconhecido. Selecione um arquivo .o2r.");
                return;
            }
            File destination = new File(OcarinaData.modsDir(this), name);
            copyInBackground(uri, destination, "Pacote importado para a pasta mods.",
                    () -> {
                        if (OcarinaData.areModsEnabled(this)) {
                            OcarinaData.setAllModsEnabled(this, true);
                        }
                    });
        } else if (requestCode == REQUEST_EXPORT_SAVES) {
            toast("Exportando saves…");
            new Thread(() -> {
                int count = OcarinaData.exportSavesToUri(this, uri);
                runOnUiThread(() -> toast(count > 0
                        ? "Saves exportados: " + count
                                + (count == 1 ? " arquivo." : " arquivos.")
                        : "Não consegui exportar os saves."));
            }).start();
        } else if (requestCode == REQUEST_IMPORT_SAVES) {
            // Valida o backup primeiro, sem tocar nos saves atuais;
            // só depois pede confirmacao mostrando o que sera trocado.
            toast("Conferindo o backup…");
            new Thread(() -> {
                List<String> names =
                        OcarinaData.inspectSaveBackup(this, uri);
                runOnUiThread(() -> {
                    if (names == null) {
                        toast("Esse arquivo não é um backup de saves válido "
                                + "do Ocarina Mobile. Nada foi mexido.");
                        return;
                    }
                    confirmImportSaves(uri, name, names);
                });
            }).start();
        }
    }

    /** Confirmacao antes de importar: lista o que muda e avisa da copia. */
    private void confirmImportSaves(Uri uri, String fileName,
                                    List<String> saveNames) {
        StringBuilder message = new StringBuilder();
        message.append("Arquivo: ").append(fileName).append("\n\n");
        message.append("Estes saves serão substituídos:\n");
        for (String saveName : saveNames) {
            message.append("•  ")
                    .append(OcarinaData.saveDisplayName(saveName))
                    .append("\n");
        }
        message.append("\nAntes, o aplicativo guarda uma cópia dos saves "
                + "atuais na pasta backups, dentro da pasta do jogo. "
                + "Nada é apagado sem essa cópia.");
        new AlertDialog.Builder(this)
                .setTitle("Importar saves?")
                .setMessage(message.toString())
                .setPositiveButton("Importar", (dialog, which) -> {
                    toast("Importando saves…");
                    new Thread(() -> {
                        String safetyCopy =
                                OcarinaData.importSaveBackup(this, uri);
                        runOnUiThread(() -> {
                            if (safetyCopy == null) {
                                toast("Não consegui importar. Seus saves "
                                        + "atuais foram mantidos.");
                            } else if (safetyCopy.isEmpty()) {
                                toast("Saves importados.");
                            } else {
                                toast("Saves importados. Cópia dos "
                                        + "anteriores guardada em backups.");
                            }
                            showFiles();
                        });
                    }).start();
                })
                .setNegativeButton("Cancelar", null)
                .show();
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

    // ----------------------------------------------------------- Configurações

    private void showSettings() {
        currentScreen = "settings";
        LinearLayout root = screenRoot();
        root.addView(header("Configurações",
                "Opções reais do motor. Valem na próxima abertura do jogo."));
        root.addView(spacer(12));

        // Primeira abertura, sem permissão de armazenamento: as opções
        // vivem no arquivo do motor na pasta do jogo, que ainda não é
        // gravável — tocar parecia não fazer nada (a tela redesenhava
        // com o valor antigo). Avisar e oferecer o botão, como em
        // Arquivos do jogo, em vez de deixar a tela "bugada".
        if (!OcarinaData.hasStoragePermission()) {
            LinearLayout permissionCard = card();
            permissionCard.addView(text("Permissão de armazenamento pendente: "
                    + "permita o acesso para as opções abaixo serem salvas.",
                    14, COLOR_MISSING, false));
            permissionCard.addView(spacer(10));
            Button permission = primaryButton("Permitir acesso ao armazenamento");
            permission.setOnClickListener(v -> requestStoragePermission());
            permissionCard.addView(permission);
            root.addView(permissionCard);
            root.addView(spacer(14));
        }

        // Ordem das secoes (pedido do Cesar): Graficos (VSync junto) ->
        // Controles -> Jogabilidade -> Volume -> Exportar log por ultimo.
        // ------------------------------------------------------ Gráficos
        LinearLayout gfxCard = card();
        gfxCard.addView(text("Gráficos", 16, COLOR_GOLD, true));

        // Preset grafico no topo: um toque aplica de uma vez as opcoes
        // reais abaixo (resolucao, FPS, anti-aliasing, distancia e
        // VSync). O titulo mostra o preset cujos valores batem com os
        // atuais; se nao bater nenhum, e Personalizado.
        int activePreset = activeGraphicsPreset();
        gfxCard.addView(text("Preset gráfico: " + (activePreset >= 0
                        ? PRESET_NAMES[activePreset] : "Personalizado"),
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Um toque ajusta resolução, FPS, anti-aliasing, "
                + "distância e VSync juntos. Leve: 50%, 30 FPS, sem "
                + "anti-aliasing, distância original. Normal: 100%, 60 FPS, "
                + "FXAA, distância original. Alto: 100%, 90 FPS, MSAA 2x, "
                + "distância 2x. Ultra: 150%, 120 FPS, MSAA 4x, distância "
                + "3x. Todos com VSync ligado. Mudar qualquer dessas opções "
                + "abaixo vira Personalizado.", 12, COLOR_MUTED, false));
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < PRESET_NAMES.length; i++) {
            final int preset = i;
            Button button = smallButton(PRESET_NAMES[i]
                    + (activePreset == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                applyGraphicsPreset(preset);
                toast("Preset gráfico: " + PRESET_NAMES[preset]
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            presetRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(presetRow);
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
        // Título mostra a resolução real equivalente à porcentagem (a tela
        // do aparelho é a base: 100% = resolução da tela). Nos botões fica
        // só a porcentagem.
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        int screenW = Math.max(metrics.widthPixels, metrics.heightPixels);
        int screenH = Math.min(metrics.widthPixels, metrics.heightPixels);
        gfxCard.addView(text("Resolução interna: " + Math.round(internalRes * 100)
                        + "% da tela (" + Math.round(screenW * internalRes) + "×"
                        + Math.round(screenH * internalRes) + ")",
                14, COLOR_TEXT, true));
        gfxCard.addView(text("A tela deste aparelho é " + screenW + "×" + screenH
                + " (100%). Menor = mais FPS e menos bateria; 50–75% ajuda "
                + "muito em aparelhos fracos. 150–200% é supersampling: imagem "
                + "mais nítida, bem mais pesado.", 12, COLOR_MUTED, false));
        float[] resolutions = {0.5f, 0.75f, 1.0f, 1.5f, 2.0f};
        LinearLayout resRow = null;
        for (int i = 0; i < resolutions.length; i++) {
            if (i % 3 == 0) {
                resRow = new LinearLayout(this);
                resRow.setOrientation(LinearLayout.HORIZONTAL);
                gfxCard.addView(resRow);
            }
            final float res = resolutions[i];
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
        gfxCard.addView(spacer(8));

        // Anti-aliasing mutuamente exclusivo: Off / FXAA (barato, pós-
        // filtro) / MSAA 2x / MSAA 4x. FXAA usa gSettings.PostFilter=1 e
        // desliga o MSAA; MSAA desliga o pós-filtro.
        int msaa = OcarinaData.getCVarInt(this, "gSettings.MSAAValue", 1);
        int postFilter = OcarinaData.getCVarInt(this, "gSettings.PostFilter", 0);
        if (postFilter != 0 && postFilter != 1) {
            // O upscale nitido (valor 2) foi removido na beta 0.2: quem
            // tinha ele ligado volta para desligado, sem opcao fantasma.
            OcarinaData.setCVarInt(this, "gSettings.PostFilter", 0);
            postFilter = 0;
        }
        final int postFilterFinal = postFilter;
        String aaLabel = postFilter == 1 ? "FXAA"
                : msaa <= 1 ? "desligado" : "MSAA " + msaa + "x";
        gfxCard.addView(text("Anti-aliasing: " + aaLabel, 14, COLOR_TEXT, true));
        gfxCard.addView(text("Suaviza bordas serrilhadas. FXAA é o mais "
                + "barato (bom para aparelho fraco); MSAA 4x é o mais bonito "
                + "e o mais pesado. Desligado é o mais rápido.",
                12, COLOR_MUTED, false));
        String[] aaLabels = {"Off", "FXAA", "MSAA 2x", "MSAA 4x"};
        int aaSelected = postFilter == 1 ? 1 : msaa == 2 ? 2 : msaa >= 4 ? 3 : 0;
        LinearLayout aaRow = new LinearLayout(this);
        aaRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < aaLabels.length; i++) {
            final int mode = i;
            Button button = smallButton(aaLabels[i]
                    + (aaSelected == i ? " ✓" : ""));
            button.setOnClickListener(v -> {
                if (mode == 1) {
                    OcarinaData.setCVarInt(this, "gSettings.PostFilter", 1);
                    OcarinaData.setCVarInt(this, "gSettings.MSAAValue", 1);
                } else {
                    if (postFilterFinal == 1) {
                        OcarinaData.setCVarInt(this, "gSettings.PostFilter", 0);
                    }
                    OcarinaData.setCVarInt(this, "gSettings.MSAAValue",
                            mode == 0 ? 1 : mode == 2 ? 2 : 4);
                }
                toast("Anti-aliasing: " + aaLabels[mode]
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            aaRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(aaRow);
        gfxCard.addView(spacer(8));

        // Proporção da tela: usa o mecanismo real do motor
        // (gSettings.AdvancedResolution.*). Automática = desligado, o jogo
        // preenche a tela na proporção dela, sem distorcer (padrão atual).
        // 16:9 e 4:3 renderizam nessa proporção com barras pretas
        // centralizadas. Esticar renderiza em 16:9 e estica pra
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
            aspectMode = 3; // Esticar
        } else if (aspectY > 0 && Math.abs(aspectX / aspectY - 4.0f / 3.0f) < 0.01f) {
            aspectMode = 1; // 4:3
        } else {
            aspectMode = 2; // 16:9 (e qualquer proporção personalizada)
        }
        // Ordem pedida: 4:3, 16:9, Esticar (por último). Automática fica
        // antes do 4:3 até César decidir se ela sai.
        String[] aspectLabels = {"Automática", "4:3", "16:9", "Esticar"};
        gfxCard.addView(text("Proporção da tela: " + aspectLabels[aspectMode],
                14, COLOR_TEXT, true));
        gfxCard.addView(text("Automática preenche a tela na proporção dela, sem "
                + "distorcer. 4:3 é o formato original e 16:9 mantém a "
                + "proporção com barras pretas. Esticar preenche a tela toda, "
                + "distorcendo se a tela for mais larga que 16:9.",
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
                            mode == 1 ? 4.0f : 16.0f);
                    OcarinaData.setCVarFloat(this, advRes + "AspectRatioY",
                            mode == 1 ? 3.0f : 9.0f);
                    OcarinaData.setCVarInt(this,
                            advRes + "IgnoreAspectCorrection", mode == 3 ? 1 : 0);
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
        gfxCard.addView(text("Quanto mais longe árvores, objetos e "
                + "personagens aparecem. Maior distância custa FPS em áreas "
                + "abertas, principalmente com resolução interna alta e "
                + "MSAA; 2x é o equilíbrio recomendado.", 12, COLOR_MUTED, false));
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
                // Os Kokiri tem um fade proprio que o multiplicador nao
                // escala (o corpo sumia e so a fadinha aparecia): com a
                // distancia aumentada, o fade desliga junto para os
                // personagens aparecerem de longe.
                OcarinaData.setCVarInt(this,
                        "gEnhancements.DisableKokiriDrawDistance",
                        mode > 1 ? 1 : 0);
                toast("Distância de renderização: "
                        + (mode == 1 ? "Original" : mode + "x")
                        + ". Vale na próxima abertura.");
                showSettings();
            });
            drawRow.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        gfxCard.addView(drawRow);
        // Renderizacao dinamica (pedido do Cesar): slowdown sustentado
        // baixa a distancia pra Original por 30 segundos e depois
        // volta sozinho ao que ele escolheu acima.
        addCvarSwitch(gfxCard, "Renderização dinâmica",
                "Se a velocidade do jogo cair, a distância de "
                        + "renderização volta pra Original por 30 "
                        + "segundos e depois retorna ao que você "
                        + "escolheu. A baixa e a volta são suaves, "
                        + "sem corte seco.",
                "gEnhancements.DynamicRenderDistance", 0);
        // Resolucao dinamica (pedido do Cesar): no slowdown, durante
        // a partida, desce um degrau por vez (200/150/100/75/50%),
        // segura 30 segundos e tenta voltar ao que ele escolheu.
        addCvarSwitch(gfxCard, "Resolução dinâmica",
                "Se a velocidade do jogo cair, a resolução interna "
                        + "desce um degrau por vez durante a partida "
                        + "(200% → 150% → 100% → 75% → 50%), segura "
                        + "30 segundos e depois tenta voltar ao que "
                        + "você escolheu. Só desce no slowdown.",
                "gEnhancements.DynamicResolution", 0);
        gfxCard.addView(spacer(8));

        // Vídeo de fundo do launcher (sem seletor de vídeo: vale o vídeo
        // embutido, ou um fundo.mp4 colocado manualmente na pasta raiz).
        boolean videoEnabled = OcarinaData.prefs(this)
                .getBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, true);
        gfxCard.addView(switchInline("Vídeo de fundo",
                "Vídeo atrás do vidro do launcher, sem som, em loop", videoEnabled,
                checked -> {
                    OcarinaData.prefs(this).edit()
                            .putBoolean(OcarinaData.PREF_BACKGROUND_VIDEO_ENABLED, checked)
                            .apply();
                    refreshBackgroundVideo();
                }));
        // VSync junto dos graficos (pedido do Cesar), nao solto fora.
        boolean vsync = OcarinaData.getCVarInt(this, "gSettings.VsyncEnabled", 1) != 0;
        gfxCard.addView(switchInline("VSync",
                "Evita cortes na imagem; limita o FPS à taxa da tela", vsync,
                checked -> {
                    OcarinaData.setCVarInt(this, "gSettings.VsyncEnabled",
                            checked ? 1 : 0);
                    // Redesenha para o titulo do preset no topo virar
                    // Personalizado na hora, como nas outras opcoes.
                    showSettings();
                }));
        boolean perfPanel = OcarinaData.controlsPrefs(this)
                .getBoolean(OcarinaData.PREF_PERF_PANEL, false);
        gfxCard.addView(switchInline("Painel de desempenho",
                "FPS real, tempo de frame, velocidade do jogo (100% = "
                        + "normal), RAM e CPU no canto da tela do "
                        + "jogo. GPU em % não existe de forma confiável no "
                        + "Android sem root, então o painel mostra a API "
                        + "gráfica e a resolução em vez de inventar número.",
                perfPanel,
                checked -> OcarinaData.controlsPrefs(this).edit()
                        .putBoolean(OcarinaData.PREF_PERF_PANEL, checked)
                        .apply()));
        root.addView(gfxCard);
        root.addView(spacer(10));

        // ------------------------------------------------------ Controles
        // Controles touchscreen "Essencial Hyrule": as prefs são lidas pelo
        // overlay programático na tela do jogo (OcarinaTouchControls).
        // Arquivo próprio (controlsPrefs), não SharedPreferences: launcher
        // e jogo são processos diferentes e a cópia em memória do
        // SharedPreferences fazia a mudança daqui não valer no jogo.
        OcarinaData.ControlsPrefs prefs = OcarinaData.controlsPrefs(this);
        LinearLayout visibilityCard = card();
        visibilityCard.addView(text("Controles touchscreen", 16, COLOR_GOLD, true));
        visibilityCard.addView(text("Automático: os botões e a engrenagem ⚙ "
                + "somem quando um controle físico é conectado e voltam ao "
                + "desconectar. Com o controle conectado, Start+Select abre "
                + "as configurações no jogo.",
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
                + "fica aqui nas Configurações, sem entrar no jogo (ou na "
                + "engrenagem ⚙ do jogo) — na gameplay não há botão de "
                + "editar nem de ocultar.",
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
                OcarinaData.PREF_STICK_AREA, 34, 30, 60);
        addControlsSeekBar(controlsCard, "Sensibilidade da câmera", "%",
                OcarinaData.PREF_CAMERA_SENSITIVITY, 100, 50, 200);
        addControlsSeekBar(controlsCard, "Transparência dos botões (opacidade)", "%",
                OcarinaData.PREF_CONTROLS_OPACITY, 90, 10, 100);
        addControlsSeekBar(controlsCard, "Tamanho geral dos botões", "%",
                OcarinaData.PREF_CONTROLS_SCALE, 100, 70, 130);
        controlsCard.addView(spacer(4));

        boolean invertY = prefs.getBoolean(OcarinaData.PREF_CAMERA_INVERT_Y, false);
        controlsCard.addView(switchInline("Inverter câmera vertical (Y)",
                "Arrastar para cima olha para baixo, e vice-versa", invertY,
                checked -> prefs.edit()
                        .putBoolean(OcarinaData.PREF_CAMERA_INVERT_Y, checked)
                        .apply()));
        controlsCard.addView(spacer(4));

        Button editLayout = smallButton("Editar layout dos controles");
        // Editor direto do launcher, sem iniciar o jogo: mesma tela de
        // edição do jogo (OcarinaTouchControls) sobre fundo neutro,
        // salvando nas mesmas preferências que o jogo lê.
        editLayout.setOnClickListener(v -> startActivity(
                new Intent(this, ControlsEditorActivity.class)));
        controlsCard.addView(editLayout);
        Button restoreLayout = smallButton("Restaurar layout padrão");
        restoreLayout.setOnClickListener(v -> {
            prefs.edit().remove(OcarinaData.PREF_LAYOUT_V1).apply();
            toast("Layout dos controles restaurado para o padrão.");
        });
        controlsCard.addView(restoreLayout);
        root.addView(controlsCard);
        root.addView(spacer(10));

        // Controle físico: mesma tela compartilhada com o mini-painel
        // do jogo (Start+Select), mesma persistência (CVars do motor).
        LinearLayout gamepadCard = card();
        OcarinaGamepadSettings.build(this, gamepadCard,
                OcarinaGamepadSettings.NO_OP, false);
        root.addView(gamepadCard);
        root.addView(spacer(10));

        // ------------------------------------------------------ Jogabilidade
        // Só opções reais do motor (CVars gEnhancements/gCheats verificadas
        // no código); valem na próxima abertura do jogo.
        LinearLayout gameplayCard = card();
        gameplayCard.addView(text("Jogabilidade", 16, COLOR_GOLD, true));
        gameplayCard.addView(text("Conforto e qualidade de vida do motor. "
                + "Tudo desligado por padrão; vale na próxima abertura.",
                12, COLOR_MUTED, false));
        gameplayCard.addView(spacer(8));

        String[] skipCutsceneCvars = {
                "gEnhancements.TimeSavers.SkipCutscene.Intro",
                "gEnhancements.TimeSavers.SkipCutscene.Entrances",
                "gEnhancements.TimeSavers.SkipCutscene.Story",
                "gEnhancements.TimeSavers.SkipCutscene.LearnSong",
                "gEnhancements.TimeSavers.SkipCutscene.BossIntro",
                "gEnhancements.TimeSavers.SkipCutscene.QuickBossDeaths",
                "gEnhancements.TimeSavers.SkipCutscene.OnePoint",
                "gEnhancements.TimeSavers.SkipOwlInteractions",
                "gEnhancements.TimeSavers.SkipMiscInteractions",
                "gEnhancements.TimeSavers.DisableTitleCard",
        };
        boolean skipCutscenes = OcarinaData.getCVarInt(this,
                skipCutsceneCvars[0], 0) != 0;
        gameplayCard.addView(switchInline("Pular cutscenes",
                "Pula cenas de história, entradas, aprendizado de músicas e "
                        + "apresentações de chefes", skipCutscenes,
                checked -> {
                    for (String cvar : skipCutsceneCvars) {
                        OcarinaData.setCVarInt(this, cvar, checked ? 1 : 0);
                    }
                    toast("Pular cutscenes: " + (checked ? "ligado" : "desligado")
                            + ". Vale na próxima abertura.");
                    showSettings();
                }));

        addCvarSelector(gameplayCard, "Pular diálogos forçados",
                "Conversas que o jogo força (Navi chamando, NPCs parando você)",
                "gEnhancements.TimeSavers.SkipForcedDialog", 0,
                new int[]{0, 1, 2, 3},
                new String[]{"Nenhum", "Navi", "NPCs", "Todos"});

        addCvarSwitch(gameplayCard, "Segurar a espada (B) pula o texto",
                "Segurar o botão da espada acelera/pula os diálogos",
                "gEnhancements.SkipText", 0);

        addCvarSelector(gameplayCard, "Velocidade do texto",
                "Quão rápido as letras dos diálogos aparecem",
                "gEnhancements.TextSpeed", 1,
                new int[]{1, 2, 3, 4, 5},
                new String[]{"1x", "2x", "3x", "4x", "5x"});

        addCvarSwitch(gameplayCard, "Vida dos inimigos ao mirar",
                "Barra de vida do inimigo/chefe enquanto mira com Z",
                "gEnhancements.EnemyHealthBar", 0);

        boolean quickEquip = OcarinaData.getCVarInt(this,
                "gEnhancements.AssignableTunicsAndBoots", 0) != 0;
        gameplayCard.addView(switchInline("Equipamento rápido",
                "Atribua túnica/bota/escudo aos itens C e troque sem abrir "
                        + "o menu (a atribuição inicial é no inventário)",
                quickEquip,
                checked -> {
                    OcarinaData.setCVarInt(this,
                            "gEnhancements.AssignableTunicsAndBoots",
                            checked ? 1 : 0);
                    // D-pad virou itens C (controle físico e touch):
                    // slots extras no D-pad não têm mais fonte.
                    OcarinaData.setCVarInt(this,
                            "gEnhancements.DpadEquips", 0);
                    toast("Equipamento rápido: " + (checked ? "ligado" : "desligado")
                            + ". Vale na próxima abertura.");
                    showSettings();
                }));

        addCvarSelector(gameplayCard, "Correr mais rápido (Bunny Hood)",
                "Com a máscara Bunny Hood vestida, o Link corre mais rápido",
                "gEnhancements.MMBunnyHood", 0,
                new int[]{0, 1, 2},
                new String[]{"Original", "Mais rápido", "Rápido + pulo longo"});

        boolean autosave = OcarinaData.getCVarInt(this,
                "gEnhancements.Autosave", 0) != 0;
        gameplayCard.addView(switchInline("Autosave a cada 1 minuto",
                "Salva sozinho a cada 1 minuto no próprio arquivo que você "
                        + "está jogando (fora de diálogos e cenas) e também ao "
                        + "sair do jogo. Entrar no jogo continua normal: "
                        + "intro e seleção de arquivo, sem carregar save direto",
                autosave,
                checked -> {
                    OcarinaData.setCVarInt(this, "gEnhancements.Autosave",
                            checked ? 1 : 0);
                    // Sem aviso na tela a cada minuto.
                    OcarinaData.setCVarInt(this,
                            "gEnhancements.AutosaveNotification", 0);
                    toast("Autosave a cada 1 minuto: "
                            + (checked ? "ligado" : "desligado")
                            + ". Vale na próxima abertura.");
                    showSettings();
                }));
        addCvarSwitch(gameplayCard, "Voltar onde salvou",
                "Ao carregar, volta à última entrada usada em vez do ponto "
                        + "padrão (não vale em grutas e dungeons)",
                "gEnhancements.RememberSaveLocation", 0);

        boolean skipBoot = OcarinaData.getCVarInt(this,
                "gSettings.BootSequence", 0) == 2;
        gameplayCard.addView(switchInline("Pular abertura",
                "Abre direto na seleção de arquivo, sem logos e tela de título",
                skipBoot,
                checked -> {
                    OcarinaData.setCVarInt(this, "gSettings.BootSequence",
                            checked ? 2 : 0);
                    toast("Pular abertura: " + (checked ? "ligado" : "desligado")
                            + ". Vale na próxima abertura.");
                    showSettings();
                }));

        addCvarSwitch(gameplayCard, "Minimapa lembra ligado/desligado",
                "O minimapa mantém o estado ao trocar de área",
                "gEnhancements.RememberMapToggleState", 0);
        addCvarSwitch(gameplayCard, "Entradas de dungeon no minimapa",
                "Ícones de entrada sempre visíveis no minimapa da dungeon",
                "gEnhancements.AlwaysShowDungeonMinimapIcon", 0);
        addCvarSwitch(gameplayCard, "Interface mínima",
                "Esconde a maior parte do HUD quando não é necessário",
                "gEnhancements.MinimalUI", 0);
        root.addView(gameplayCard);
        root.addView(spacer(10));

        // Hacks/cheats reais do motor, desligados por padrão.
        LinearLayout cheatsCard = card();
        cheatsCard.addView(text("Hacks", 16, COLOR_GOLD, true));
        cheatsCard.addView(text("Trapaças do próprio motor. Desligadas por "
                + "padrão; valem na próxima abertura.", 12, COLOR_MUTED, false));
        cheatsCard.addView(spacer(8));
        addCvarSwitch(cheatsCard, "Vida infinita", "",
                "gCheats.InfiniteHealth", 0);
        addCvarSwitch(cheatsCard, "Magia infinita", "",
                "gCheats.InfiniteMagic", 0);
        addCvarSwitch(cheatsCard, "Munição infinita",
                "Bombas, flechas, sementes, gravetos, nozes e bombchus",
                "gCheats.InfiniteAmmo", 0);
        addCvarSwitch(cheatsCard, "Dinheiro infinito", "",
                "gCheats.InfiniteMoney", 0);
        addCvarSwitch(cheatsCard, "Pulo da lua (moon jump)",
                "Segurar o botão do mapa (L) faz o Link subir voando",
                "gCheats.MoonJumpOnL", 0);
        root.addView(cheatsCard);
        root.addView(spacer(10));

        // ------------------------------------------------------ Volume
        LinearLayout audioCard = card();
        audioCard.addView(text("Volume", 16, COLOR_GOLD, true));
        audioCard.addView(spacer(4));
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
        audioCard.addView(spacer(8));
        boolean musicEnabled = OcarinaData.prefs(this)
                .getBoolean(OcarinaData.PREF_AMBIENT_MUSIC_ENABLED, true);
        audioCard.addView(switchInline("Música ambiente",
                "Música original do Ocarina Mobile, baixinho e em loop, "
                        + "só neste menu", musicEnabled,
                checked -> {
                    OcarinaData.prefs(this).edit()
                            .putBoolean(OcarinaData.PREF_AMBIENT_MUSIC_ENABLED, checked)
                            .apply();
                    if (checked) {
                        refreshAmbientMusic();
                    } else {
                        fadeOutAmbientMusic();
                    }
                }));
        root.addView(audioCard);
        root.addView(spacer(10));

        // ------------------------------------------ Exportar log (ultimo)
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

    /**
     * Preset cujos valores batem com as CVars atuais, ou -1
     * (Personalizado). Usa os mesmos padroes e leituras das opcoes
     * abaixo no card de Graficos.
     */
    private int activeGraphicsPreset() {
        int fps = OcarinaData.getCVarInt(this, "gSettings.InterpolationFPS", 20);
        boolean matchRefresh = OcarinaData.getCVarInt(this,
                "gSettings.MatchRefreshRate", 0) != 0;
        float internalRes = OcarinaData.getCVarFloat(this,
                "gSettings.InternalResolution", 1.0f);
        int msaa = OcarinaData.getCVarInt(this, "gSettings.MSAAValue", 1);
        // So o valor 1 e FXAA; qualquer outro (inclusive o pos-filtro
        // antigo removido, que a tela zera ao desenhar) vale desligado.
        int postFilter = OcarinaData.getCVarInt(this,
                "gSettings.PostFilter", 0) == 1 ? 1 : 0;
        int drawDistance = OcarinaData.getCVarInt(this,
                "gEnhancements.DisableDrawDistance", 1);
        if (drawDistance < 1) {
            drawDistance = 1;
        } else if (drawDistance > 5) {
            drawDistance = 5;
        }
        boolean vsync = OcarinaData.getCVarInt(this,
                "gSettings.VsyncEnabled", 1) != 0;
        for (int i = 0; i < PRESET_NAMES.length; i++) {
            if (!matchRefresh && fps == PRESET_FPS[i]
                    && Math.abs(internalRes - PRESET_RESOLUTION[i]) < 0.01f
                    && msaa == PRESET_MSAA[i]
                    && postFilter == PRESET_POST_FILTER[i]
                    && drawDistance == PRESET_DRAW_DISTANCE[i]
                    && vsync) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Aplica um preset gravando as mesmas CVars das opcoes manuais,
     * inclusive as acopladas: FPS fixo desliga o "acompanhar taxa da
     * tela" e distancia aumentada desliga o fade proprio dos Kokiri,
     * igual aos botoes abaixo. API grafica e proporcao nao fazem parte
     * do preset e ficam como estao.
     */
    private void applyGraphicsPreset(int preset) {
        OcarinaData.setCVarFloat(this, "gSettings.InternalResolution",
                PRESET_RESOLUTION[preset]);
        OcarinaData.setCVarInt(this, "gSettings.InterpolationFPS",
                PRESET_FPS[preset]);
        OcarinaData.setCVarInt(this, "gSettings.MatchRefreshRate", 0);
        OcarinaData.setCVarInt(this, "gSettings.PostFilter",
                PRESET_POST_FILTER[preset]);
        OcarinaData.setCVarInt(this, "gSettings.MSAAValue",
                PRESET_MSAA[preset]);
        OcarinaData.setCVarInt(this, "gEnhancements.DisableDrawDistance",
                PRESET_DRAW_DISTANCE[preset]);
        OcarinaData.setCVarInt(this,
                "gEnhancements.DisableKokiriDrawDistance",
                PRESET_DRAW_DISTANCE[preset] > 1 ? 1 : 0);
        OcarinaData.setCVarInt(this, "gSettings.VsyncEnabled", 1);
    }

    /** Interruptor ligado a uma CVar inteira 0/1 do motor. */
    private void addCvarSwitch(LinearLayout card, String title, String subtitle,
                               String cvar, int defaultValue) {
        boolean checked = OcarinaData.getCVarInt(this, cvar, defaultValue) != 0;
        card.addView(switchInline(title, subtitle, checked,
                value -> {
                    OcarinaData.setCVarInt(this, cvar, value ? 1 : 0);
                    toast(title + ": " + (value ? "ligado" : "desligado")
                            + ". Vale na próxima abertura.");
                    showSettings();
                }));
    }

    /** Seletor de botões ligado a uma CVar inteira do motor. */
    private void addCvarSelector(LinearLayout card, String title, String subtitle,
                                 String cvar, int defaultValue,
                                 int[] values, String[] labels) {
        int current = OcarinaData.getCVarInt(this, cvar, defaultValue);
        card.addView(text(title, 14, COLOR_TEXT, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            card.addView(text(subtitle, 12, COLOR_MUTED, false));
        }
        LinearLayout row = null;
        for (int i = 0; i < values.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                card.addView(row);
            }
            final int value = values[i];
            final String label = labels[i];
            Button button = smallButton(label
                    + (current == value ? " ✓" : ""));
            button.setOnClickListener(v -> {
                OcarinaData.setCVarInt(this, cvar, value);
                toast(title + ": " + label + ". Vale na próxima abertura.");
                showSettings();
            });
            row.addView(button, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        card.addView(spacer(6));
    }

    /** SeekBar de uma pref inteira dos controles, com rótulo e faixa. */
    private void addControlsSeekBar(LinearLayout card, String title, String unit,
                                    String prefKey, int defaultValue,
                                    int minValue, int maxValue) {
        OcarinaData.ControlsPrefs prefs = OcarinaData.controlsPrefs(this);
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
        card.addView(spacer(4));
        card.addView(text("por César Davi", 15, COLOR_GOLD, true));
        card.addView(spacer(2));
        card.addView(text("Com apoio de Muse, GPT e Gemini.",
                14, COLOR_MUTED, false));
        card.addView(spacer(8));
        card.addView(text("Este port é totalmente baseado no Ship of "
                + "Harkinian (SoH). É graças ao trabalho deles que consegui "
                + "modificar o jogo, deixar ele com cara de Android — a cara "
                + "que a gente estava precisando — e melhorar o desempenho "
                + "também, algo de que gostei bastante.",
                14, COLOR_TEXT, false));
        card.addView(spacer(8));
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

    /**
     * Converte dp de projeto para px já com a escala adaptativa da tela
     * (ver {@link #uiScale()}). Toda a interface do launcher passa por
     * aqui (padding, margem, raio, espaçador, elevação), então a escala
     * vale para a tela inicial e para as Configurações ao mesmo tempo,
     * sem mudar o desenho: é o mesmo layout, proporcional à tela.
     */
    private int dp(int value) {
        return Math.round(value
                * getResources().getDisplayMetrics().density * uiScale());
    }

    private LinearLayout screenRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(26), dp(24), dp(30));
        // Sem fundo próprio: atrás ficam o fundo desenhado e o vídeo opcional.
        return root;
    }

    /**
     * Largura máxima do conteúdo: em celular usa a tela toda; em tablet a
     * interface para de crescer num tamanho legível e o vídeo/fundo
     * respira dos lados, sem distorcer nada.
     */
    private int contentMaxWidthPx() {
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        return Math.min(screenWidth, dp(920));
    }

    /**
     * Escala adaptativa da interface pela altura DISPONÍVEL da janela
     * (configuration.screenHeightDp, que já desconta barras do sistema),
     * não pela resolução bruta: num Galaxy S20 FE em paisagem
     * (2400x1080) a altura útil fica em torno de 390-410dp, e o conteúdo
     * da tela inicial em tamanho de projeto passa de 480dp — era isso
     * que cortava a tela embaixo e deixava tudo "muito grande": só o
     * título e o padding escalavam, o resto era dp/sp fixo.
     *
     * A referência de projeto é 520dp de altura (conteúdo inicial +
     * respiro dos espaçadores flexíveis). Abaixo disso tudo encolhe
     * junto (texto, botões, cartões, espaçamentos); acima, cresce só um
     * pouco (tablet). Piso de 0,70 para continuar legível e tocável em
     * telas baixas; fonte do sistema grande compensa só em parte, para
     * a tela inicial continuar cabendo sem rolar.
     */
    private float uiScale() {
        return uiScaleFor(this);
    }

    /** Mesma escala para telas montadas fora daqui (controle físico). */
    static float uiScaleFor(android.content.Context context) {
        android.content.res.Configuration config =
                context.getResources().getConfiguration();
        float heightDp = config.screenHeightDp;
        if (heightDp <= 0) {
            android.util.DisplayMetrics metrics =
                    context.getResources().getDisplayMetrics();
            heightDp = metrics.heightPixels / metrics.density;
        }
        float scale = heightDp / 520f;
        if (config.screenWidthDp > 0) {
            // Paisagem estreita (ex.: dobrável): não deixar o título e os
            // blocos estourarem a largura.
            scale = Math.min(scale, config.screenWidthDp / 720f);
        }
        if (config.fontScale > 1f) {
            scale /= Math.min(1.15f, (float) Math.sqrt(config.fontScale));
        }
        return Math.max(0.70f, Math.min(1.08f, scale));
    }

    private int sdp(int value) {
        // dp() já aplica a escala adaptativa; mantido para os pontos da
        // tela inicial que já chamavam sdp().
        return dp(value);
    }

    /** Centraliza o conteúdo com largura máxima, ocupando a altura toda. */
    private FrameLayout centeredContent(LinearLayout root) {
        FrameLayout frame = new FrameLayout(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                contentMaxWidthPx(), ViewGroup.LayoutParams.MATCH_PARENT);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        frame.addView(root, params);
        return frame;
    }

    private ScrollView scroll(LinearLayout root) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        // Transparente: o fundo desenhado/vídeo aparece atrás do vidro.
        // Conteúdo com largura máxima centralizado (tablet não estica).
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.HORIZONTAL);
        wrapper.setGravity(Gravity.CENTER_HORIZONTAL);
        wrapper.addView(root, new LinearLayout.LayoutParams(
                contentMaxWidthPx(), ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(wrapper, new ViewGroup.LayoutParams(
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
        view.setTextSize(sizeSp * uiScale());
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
        button.setTextSize(17 * uiScale());
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setLetterSpacing(0.06f);
        button.setTextColor(Color.rgb(43, 30, 5));
        button.setMinHeight(0);
        button.setMinimumHeight(0);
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
        button.setTextSize(13 * uiScale());
        button.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        button.setTextColor(selected ? COLOR_GOLD_SOFT : COLOR_TEXT);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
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
        button.setTextSize(16 * uiScale());
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(COLOR_TEXT);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setLineSpacing(0f, 1.3f);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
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

            // Realce de vidro no topo. A altura do realce tem teto pelo
            // raio do canto: antes era 55% da altura do cartao, entao num
            // cartao alto (Jogabilidade) virava uma faixa branca enorme
            // no topo. Em botao/cartao baixo o visual fica o mesmo.
            float highlightHeight = Math.min(rect.height() * 0.55f, r * 2.4f);
            canvas.save();
            Path clip = new Path();
            clip.addRoundRect(rect, r, r, Path.Direction.CW);
            canvas.clipPath(clip);
            paint.setShader(new LinearGradient(0, rect.top, 0,
                    rect.top + highlightHeight,
                    Color.argb(gold ? 110 : 72, 255, 255, 255), Color.TRANSPARENT,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(rect.left, rect.top, rect.right,
                    rect.top + highlightHeight, paint);
            paint.setShader(null);
            canvas.restore();

            // Borda luminosa + fio de luz no topo. A espessura tambem tem
            // teto pelo raio: era 1,2% da altura sem limite, e num cartao
            // alto o "fio" virava um retangulo branco grosso atravessando
            // o topo (o bug visto em Jogabilidade). Agora e sempre um fio
            // fino, em qualquer cartao ou botao.
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f,
                    Math.min(rect.height() * 0.012f, r * 0.06f)));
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
