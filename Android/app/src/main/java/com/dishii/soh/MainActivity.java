
package com.dishii.soh;
import org.libsdl.app.SDLActivity;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;

import android.provider.Settings;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import android.Manifest;
import android.content.pm.PackageManager;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.WindowManager;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import android.util.Log;

import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.graphics.Color;
import android.view.View;

import java.util.concurrent.Executors;
import android.app.AlertDialog;

import android.hardware.input.InputManager;
import android.view.InputDevice;
import android.os.Vibrator;
import android.os.VibrationEffect;

//This class is the main SDLActivity and just sets up a bunch of default files
public class MainActivity extends SDLActivity implements OcarinaTouchControls.Host {

    SharedPreferences preferences;
    private static final CountDownLatch setupLatch = new CountDownLatch(1);
    private volatile boolean mIsAiming = false;
    private static final int COPY_BUFFER_SIZE = 65536;
    private static final int RUMBLE_MAX_DURATION_MS = 5000;
    private static String currentDataRootPath = "/storage/emulated/0/OcarinaMobile";
    private static final String PREF_DATA_ROOT_PATH = "dataRootPath";
    private static final String PREF_LEGACY_DATA_MIGRATION_COMPLETE = "legacyDataMigrationComplete";
    private static final String PREF_TOUCH_CONTROLS_DISABLED = "touchControlsDisabled";
    private static final String PREF_TOUCH_FACE_BUTTON_LAYOUT = "touchFaceButtonLayout";
    private static final String PREF_TOUCH_LEFT_STICK_FLOATING = "touchLeftStickFloating";
    private static final String SUPPORT_FILES_VERSION_MARKER = ".android_support_files_version";
    // Bump this only when bundled Android support assets or archive layout changes.
    private static final String SUPPORT_FILES_VERSION = "soh-android-support-1";
    private AlertDialog dataRootMigrationDialog;
    private AlertDialog setupProgressDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Log.i("OcarinaMobile", "onCreate start");

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Tela cheia de verdade no jogo (sem barra de notificações nem
        // de navegação). O launcher faz o mesmo na tela dele.
        setupImmersiveMode();
        requestHighestRefreshRateMode();

        preferences = getSharedPreferences("com.dishii.soh.prefs", Context.MODE_PRIVATE);
        updateCurrentDataRootPath();
        // Beta 0.2: câmera/mira normais por padrão (migração única,
        // antes de gravar CVars e de o overlay ler as preferências).
        OcarinaData.migrateCameraInvertOnce(this);

        // Ocarina Mobile: câmera livre (FreeLook) sempre ligada. É o
        // comportamento pedido para os controles Essencial Hyrule: arrastar
        // a tela gira a câmera (setCameraState no overlay). O motor traz o
        // FreeLook desligado por padrão e o menu interno é bloqueado no
        // Android, então gravamos o CVar aqui a cada abertura. Efeito
        // colateral assumido: desligar o FreeLook por outro caminho não
        // persiste entre aberturas do jogo.
        OcarinaData.setCVarInt(this, "gSettings.FreeLook.Enabled", 1);
        // Ocarina Mobile: analógico direito do controle físico é só
        // câmera, inclusive mirando (arco/1ª pessoa). Padrão ligado;
        // quem desligar nas configurações do controle mantém a escolha
        // (só gravamos se a CVar ainda não existir).
        if (OcarinaData.getCVarInt(this, "gSettings.Controls.RightStickAim", -1) < 0) {
            OcarinaData.setCVarInt(this, "gSettings.Controls.RightStickAim", 1);
        }
        // D-pad virou itens C: slots extras no D-pad (DpadEquips) não
        // têm mais fonte no controle físico nem no touch.
        OcarinaData.setCVarInt(this, "gEnhancements.DpadEquips", 0);

        Log.i("OcarinaMobile", "hasStoragePermission=" + hasStoragePermission());

        // Check if storage permissions are granted
        if (hasStoragePermission()) {
            beginSetupOrChooseDataRoot();
        } else {
            requestStoragePermission();
        }

        setupTouchControls();
        attachController();

        // Marcador para o launcher saber que o jogo está vivo e com
        // qual configuração gráfica ele abriu (um toque só ao mudar
        // opção gráfica: ver OcarinaData.graphicsSignature).
        String signature = getIntent() == null ? null
                : getIntent().getStringExtra(
                        OcarinaData.EXTRA_GRAPHICS_SIGNATURE);
        OcarinaData.writeGameMarker(this,
                signature != null ? signature
                        : OcarinaData.graphicsSignature(this));

        Log.i("OcarinaMobile", "onCreate complete");
    }

    @Override
    protected void onDestroy() {
        if (inputManager != null) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
        }
        // super.onDestroy() (SDLActivity) envia o quit ao motor e
        // espera a thread do jogo terminar.
        super.onDestroy();
        OcarinaData.clearGameMarker(this);
        // O jogo roda em processo próprio (":game"): encerrar o
        // processo aqui garante que a próxima abertura seja um motor
        // novo, lendo a configuração atual do arquivo. Sem isto, o
        // SDL_main rodaria de novo no mesmo processo, com estado
        // nativo antigo, e a configuração nova só valeria depois de
        // fechar e abrir outra vez. O launcher vive em outro
        // processo e não é afetado.
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /**
     * Ocarina Mobile: pede ao Android o modo de tela com a maior taxa de
     * atualizacao na mesma resolucao (90/120 Hz quando o painel suporta).
     * Sem isto, o sistema pode manter o painel em 60 Hz e os modos de
     * 90/120 FPS do launcher nunca aparecem, mesmo com o motor capaz.
     * E apenas uma preferencia: o Android decide e pode ignorar.
     */
    private void requestHighestRefreshRateMode() {
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode current = display.getMode();
            android.view.Display.Mode best = current;
            for (android.view.Display.Mode mode : display.getSupportedModes()) {
                if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                        && mode.getPhysicalHeight() == current.getPhysicalHeight()
                        && mode.getRefreshRate() > best.getRefreshRate()) {
                    best = mode;
                }
            }
            if (best.getModeId() != current.getModeId()) {
                WindowManager.LayoutParams params = getWindow().getAttributes();
                params.preferredDisplayModeId = best.getModeId();
                params.preferredRefreshRate = best.getRefreshRate();
                getWindow().setAttributes(params);
                Log.i("OcarinaMobile", "Requested display mode " + best.getModeId()
                        + " at " + best.getRefreshRate() + " Hz");
            }
        } catch (Exception e) {
            Log.w("OcarinaMobile", "Could not request high refresh rate mode", e);
        }
    }

    // ------------------------------------------------ Tela cheia (immersive)
    // O SDL abre a janela como "não fullscreen": no onCreate ele enfileira
    // setWindowStyle(false), que limpa FLAG_FULLSCREEN, marca
    // FLAG_FORCE_NOT_FULLSCREEN e mostra as barras — por isso a barra de
    // notificações (horário, Wi-Fi) ficava no jogo apesar do tema
    // Fullscreen do manifesto, e o motor nunca pede fullscreen. Esconder
    // uma vez só no onCreate não basta: a mensagem enfileirada do SDL
    // desfaz em seguida, e o mesmo pode acontecer ao criar a janela
    // nativa, ao voltar de outra tela (permissão, seletor de arquivo) ou
    // ao arrastar da borda. Então reaplicamos ao retomar foco/resume e
    // vigiamos os insets: se as barras reaparecerem com o jogo em foco,
    // escondemos de novo. O launcher tem o immersive dele (outra
    // Activity, outro processo) e nada aqui intercepta toque: controles touch,
    // engrenagem e painel seguem recebendo tudo normalmente.

    private final Handler immersiveHandler =
            new Handler(Looper.getMainLooper());
    private final Runnable rehideSystemBars = this::applyImmersiveMode;
    private volatile boolean systemBarsVisible;

    private void setupImmersiveMode() {
        // Conteúdo até as bordas da tela (inclusive sob o recorte da
        // câmera): sem isto, mostrar/esconder as barras redimensiona o
        // jogo e a superfície do SDL fica menor que a tela.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        View decor = getWindow().getDecorView();
        // Não substituímos o OnSystemUiVisibilityChangeListener do SDL;
        // só observamos os insets, sem consumir (o layout não muda).
        ViewCompat.setOnApplyWindowInsetsListener(decor, (view, insets) -> {
            boolean visible = insets.isVisible(
                    WindowInsetsCompat.Type.statusBars()
                            | WindowInsetsCompat.Type.navigationBars());
            systemBarsVisible = visible;
            if (!visible) {
                immersiveHandler.removeCallbacks(rehideSystemBars);
            } else if (hasWindowFocus()) {
                // FLAG_FORCE_NOT_FULLSCREEN presente = o SDL (ou o
                // sistema) desfez o fullscreen: re-esconde já. Sem a
                // flag, foi arrastar da borda: as barras são temporárias
                // e somem sozinhas; o atraso é só rede de segurança.
                boolean undoneBySdl = (getWindow().getAttributes().flags
                        & WindowManager.LayoutParams
                                .FLAG_FORCE_NOT_FULLSCREEN) != 0;
                scheduleRehideSystemBars(undoneBySdl ? 0 : 2500);
            }
            return insets;
        });
        applyImmersiveMode();
        // Depois da mensagem enfileirada do SDL no onCreate dele.
        decor.post(this::applyImmersiveMode);
    }

    private void scheduleRehideSystemBars(long delayMs) {
        immersiveHandler.removeCallbacks(rehideSystemBars);
        immersiveHandler.postDelayed(rehideSystemBars, delayMs);
    }

    private void applyImmersiveMode() {
        // Desfaz o "não fullscreen" do SDL e reforça o pedido.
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
        // horário/sair) e elas somem sozinhas, como nos jogos.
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
        // super primeiro: é ele que retoma/pausa o motor no SDL.
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // Voltou de permissão/seletor/outra tela: tela cheia de novo.
            applyImmersiveMode();
        }
    }

    public static void waitForSetupFromNative() {
        try {
            setupLatch.await();  // Block until setup is complete
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }

    public static String getDataRootPathFromNative() {
        // O motor grava o log em <pasta do app>/logs/Ship of
        // Harkinian.log (spdlog rotativo). Garantir a subpasta antes de
        // ele abrir o arquivo, para o Exportar log sempre encontrar.
        try {
            if (currentDataRootPath != null) {
                new File(currentDataRootPath, "logs").mkdirs();
            }
        } catch (Exception ignored) {
        }
        return currentDataRootPath;
    }

    private void doVersionCheck() {
        int currentVersion = BuildConfig.VERSION_CODE;
        int storedVersion = preferences.getInt("appVersion", 1);

        if (!isSupportFilesMarkerCurrent()) {
            deleteOutdatedAssets();
        }

        if (currentVersion > storedVersion) {
            preferences.edit().putInt("appVersion", currentVersion).apply();
        }
    }

    private void deleteOutdatedAssets() {
        File targetRootFolder = getTargetRootFolder();

        deleteIfExists(new File(targetRootFolder, "soh.otr"));
        deleteIfExists(new File(targetRootFolder, "oot.otr"));
        deleteIfExists(new File(targetRootFolder, "oot-mq.otr"));
        deleteIfExists(new File(targetRootFolder, "soh.o2r"));
        // Ocarina Mobile: NAO apagar oot.o2r/oot-mq.o2r aqui. Eles sao os dados
        // extraidos da ROM do usuario; apaga-los forca uma re-extracao completa
        // (minutos) so porque os arquivos de suporte mudaram. O motor ja valida
        // a versao do oot.o2r e regenera apenas se o major divergir.
        deleteRecursiveIfExists(new File(targetRootFolder, "assets"));
        deleteIfExists(getSupportFilesMarkerFile(targetRootFolder));
    }

    private File getSupportFilesMarkerFile(File targetRootFolder) {
        return new File(targetRootFolder, SUPPORT_FILES_VERSION_MARKER);
    }

    private boolean isSupportFilesMarkerCurrent() {
        File markerFile = getSupportFilesMarkerFile(getTargetRootFolder());
        if (!markerFile.exists()) {
            return false;
        }

        try (InputStream in = new FileInputStream(markerFile)) {
            byte[] buffer = new byte[(int) markerFile.length()];
            int read = in.read(buffer);
            if (read <= 0) {
                return false;
            }
            String markerVersion = new String(buffer, 0, read).trim();
            return markerVersion.equals(SUPPORT_FILES_VERSION);
        } catch (IOException e) {
            Log.w("setupFiles", "Unable to read support files marker", e);
            return false;
        }
    }

    private void writeSupportFilesMarker(File targetRootFolder) throws IOException {
        File markerFile = getSupportFilesMarkerFile(targetRootFolder);
        try (OutputStream out = new FileOutputStream(markerFile)) {
            out.write(SUPPORT_FILES_VERSION.getBytes());
        }
    }

    private void deleteIfExists(File file) {
        if (file.exists()) {
            if (file.delete()) {
                Log.i("deleteAssets", "Deleted file: " + file.getAbsolutePath());
            } else {
                Log.w("deleteAssets", "Failed to delete file: " + file.getAbsolutePath());
            }
        } else {
            Log.i("deleteAssets", "File not found (skipped): " + file.getAbsolutePath());
        }
    }

    private void deleteRecursiveIfExists(File dir) {
        if (dir.exists()) {
            deleteRecursive(dir);
            Log.i("deleteAssets", "Deleted directory: " + dir.getAbsolutePath());
        } else {
            Log.i("deleteAssets", "Directory not found (skipped): " + dir.getAbsolutePath());
        }
    }

    private void deleteRecursive(File fileOrDirectory) {
        if (fileOrDirectory.isDirectory()) {
            File[] children = fileOrDirectory.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        fileOrDirectory.delete();
    }

    private File getTargetRootFolder() {
        // Ocarina Mobile: resolve (e migra a pasta antiga "SOH" para
        // "OcarinaMobile" por rename, se preciso) pela lógica única do
        // OcarinaData, a mesma usada pelo launcher. O caminho resolvido é o
        // que o lado nativo recebe via getDataRootPathFromNative().
        return OcarinaData.resolveDataRoot(this);
    }

    private File getDefaultDataRootFolder() {
        return new File(Environment.getExternalStorageDirectory(), OcarinaData.DATA_FOLDER_NAME);
    }

    private void updateCurrentDataRootPath() {
        currentDataRootPath = getTargetRootFolder().getAbsolutePath();
        Log.i("setupFiles", "Current data root: " + currentDataRootPath);
    }

    private void beginSetupOrChooseDataRoot() {
        // Grava/migra a pasta de dados (SOH -> OcarinaMobile) antes do setup.
        OcarinaData.resolveDataRoot(this);
        beginSetupIfStorageReady();
    }

    private static class DataRootOption {
        final String label;
        final File folder;

        DataRootOption(String label, File folder) {
            this.label = label;
            this.folder = folder;
        }
    }

    private List<DataRootOption> getDataRootOptions() {
        Map<String, DataRootOption> options = new LinkedHashMap<>();
        File defaultFolder = getDefaultDataRootFolder();
        options.put(defaultFolder.getAbsolutePath(),
                new DataRootOption("Internal storage: " + defaultFolder.getAbsolutePath(), defaultFolder));

        File[] externalDirs = getExternalFilesDirs(null);
        if (externalDirs != null) {
            for (File externalDir : externalDirs) {
                if (externalDir == null || !Environment.isExternalStorageRemovable(externalDir)) {
                    continue;
                }

                File volumeRoot = getVolumeRootFromExternalFilesDir(externalDir);
                if (volumeRoot == null) {
                    continue;
                }

                File sdFolder = new File(volumeRoot, OcarinaData.DATA_FOLDER_NAME);
                options.put(sdFolder.getAbsolutePath(),
                        new DataRootOption("SD card: " + sdFolder.getAbsolutePath(), sdFolder));
            }
        }

        return new ArrayList<>(options.values());
    }

    private File getVolumeRootFromExternalFilesDir(File externalDir) {
        String path = externalDir.getAbsolutePath();
        String suffix = "/Android/data/" + getPackageName() + "/files";
        int suffixIndex = path.indexOf(suffix);
        if (suffixIndex > 0) {
            return new File(path.substring(0, suffixIndex));
        }

        File parent = externalDir;
        for (int i = 0; i < 4 && parent != null; i++) {
            parent = parent.getParentFile();
        }
        return parent;
    }

    private void showDataRootChooser(boolean restartRequired) {
        List<DataRootOption> options = getDataRootOptions();

        if (options.size() < 2) {
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Change Data Folder")
                    .setMessage("No alternate writable data folder was found. Insert or mount an SD card and try again.")
                    .setPositiveButton("OK", null)
                    .setCancelable(true)
                    .show());
            return;
        }

        runOnUiThread(() -> {
            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(LinearLayout.VERTICAL);
            int padding = (int) (20 * getResources().getDisplayMetrics().density);
            layout.setPadding(padding, padding, padding, padding);

            TextView message = new TextView(this);
            message.setText("Choose where Ocarina Mobile stores saves, mods, settings, and support files.");
            message.setTextColor(Color.BLACK);
            layout.addView(message);

            AlertDialog dialog = new AlertDialog.Builder(this)
                    .setTitle("Change Data Folder")
                    .setView(layout)
                    .setNegativeButton("Cancel", null)
                    .setCancelable(true)
                    .create();

            for (DataRootOption option : options) {
                Button optionButton = new Button(this);
                optionButton.setAllCaps(false);
                optionButton.setText(option.label);
                optionButton.setTextColor(Color.BLACK);
                optionButton.setOnClickListener((view) -> {
                    dialog.dismiss();
                    Executors.newSingleThreadExecutor()
                            .execute(() -> applyDataRootSelection(option.folder, restartRequired));
                });
                layout.addView(optionButton);
            }

            dialog.show();
        });
    }

    private void applyDataRootSelection(File targetRootFolder, boolean restartRequired) {
        // Cartão SD com a pasta antiga "SOH": renomeia para "OcarinaMobile"
        // no próprio volume antes de adotar (se o rename falhar, usa a
        // pasta antiga e os dados ficam onde estão).
        targetRootFolder = OcarinaData.migrateLegacyFolderFor(targetRootFolder);
        File previousRoot = getTargetRootFolder();
        Log.i("setupFiles", "Changing data root from " + previousRoot.getAbsolutePath() +
                " to " + targetRootFolder.getAbsolutePath());
        preferences.edit().putString(PREF_DATA_ROOT_PATH, targetRootFolder.getAbsolutePath()).apply();
        updateCurrentDataRootPath();

        if (!ensureTargetRootFolderReady(targetRootFolder)) {
            preferences.edit().putString(PREF_DATA_ROOT_PATH, previousRoot.getAbsolutePath()).apply();
            updateCurrentDataRootPath();
            showSetupFailure("The selected data folder is not writable.");
            return;
        }

        boolean willMigrateData = shouldMigrateExistingRoot(previousRoot, targetRootFolder) ||
                shouldMigrateExistingRoot(getDefaultDataRootFolder(), targetRootFolder);
        if (willMigrateData) {
            showDataRootMigrationDialog();
        }
        migrateExistingRootIfNeeded(previousRoot, targetRootFolder);
        migrateExistingRootIfNeeded(getDefaultDataRootFolder(), targetRootFolder);
        if (willMigrateData) {
            dismissDataRootMigrationDialog();
        }

        if (restartRequired) {
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Restart Required")
                    .setMessage("Ocarina Mobile will use the new data folder after restarting. Existing data was copied when needed; the old folder was left in place.")
                    .setCancelable(false)
                    .setPositiveButton("Close App", (dialog, which) -> finish())
                    .show());
            return;
        }

        beginSetupIfStorageReady();
    }

    private void showDataRootMigrationDialog() {
        runOnUiThread(() -> {
            if (dataRootMigrationDialog != null && dataRootMigrationDialog.isShowing()) {
                return;
            }

            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(LinearLayout.VERTICAL);
            int padding = (int) (20 * getResources().getDisplayMetrics().density);
            layout.setPadding(padding, padding, padding, padding);

            ProgressBar progressBar = new ProgressBar(this);
            progressBar.setIndeterminate(true);
            layout.addView(progressBar);

            TextView message = new TextView(this);
            message.setText("Copying saves, mods, settings, and support files. This may take a few minutes.");
            message.setTextColor(Color.BLACK);
            layout.addView(message);

            dataRootMigrationDialog = new AlertDialog.Builder(this)
                    .setTitle("Moving Data Folder")
                    .setView(layout)
                    .setCancelable(false)
                    .create();
            dataRootMigrationDialog.show();
        });
    }

    private void dismissDataRootMigrationDialog() {
        runOnUiThread(() -> {
            if (dataRootMigrationDialog != null && dataRootMigrationDialog.isShowing()) {
                dataRootMigrationDialog.dismiss();
            }
            dataRootMigrationDialog = null;
        });
    }

    private void showSetupProgressDialog(String title, String text) {
        runOnUiThread(() -> {
            if (setupProgressDialog != null && setupProgressDialog.isShowing()) {
                return;
            }

            LinearLayout layout = new LinearLayout(this);
            layout.setOrientation(LinearLayout.VERTICAL);
            int padding = (int) (20 * getResources().getDisplayMetrics().density);
            layout.setPadding(padding, padding, padding, padding);

            ProgressBar progressBar = new ProgressBar(this);
            progressBar.setIndeterminate(true);
            layout.addView(progressBar);

            TextView message = new TextView(this);
            message.setText(text);
            message.setTextColor(Color.BLACK);
            layout.addView(message);

            setupProgressDialog = new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setView(layout)
                    .setCancelable(false)
                    .create();
            setupProgressDialog.show();
        });
    }

    private void dismissSetupProgressDialog() {
        runOnUiThread(() -> {
            if (setupProgressDialog != null && setupProgressDialog.isShowing()) {
                setupProgressDialog.dismiss();
            }
            setupProgressDialog = null;
        });
    }

    private void migrateExistingRootIfNeeded(File sourceRoot, File targetRoot) {
        if (!shouldMigrateExistingRoot(sourceRoot, targetRoot)) {
            return;
        }

        try {
            Log.i("setupFiles", "Copying existing data from " + sourceRoot.getAbsolutePath() +
                    " to " + targetRoot.getAbsolutePath());
            AssetCopyUtil.copyDirectoryContentsNoOverwrite(sourceRoot, targetRoot);
            Log.i("setupFiles", "Copied existing data from: " + sourceRoot.getAbsolutePath());
        } catch (IOException e) {
            Log.e("setupFiles", "Failed to copy existing data from: " + sourceRoot.getAbsolutePath(), e);
            runOnUiThread(() -> Toast.makeText(this, "Could not copy existing data", Toast.LENGTH_LONG).show());
        }
    }

    private boolean shouldMigrateExistingRoot(File sourceRoot, File targetRoot) {
        return sourceRoot != null && targetRoot != null &&
                !sourceRoot.getAbsolutePath().equals(targetRoot.getAbsolutePath()) &&
                sourceRoot.isDirectory() && isDirectoryEmpty(targetRoot);
    }

    private boolean isDirectoryEmpty(File directory) {
        File[] files = directory.listFiles();
        return files == null || files.length == 0;
    }



    // Check if storage permission is granted
    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11 and above
            return Environment.isExternalStorageManager();
        } else {
            // Android 10 and below
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            == PackageManager.PERMISSION_GRANTED;
        }
    }

    private static final int STORAGE_PERMISSION_REQUEST_CODE = 2296;
    private static final int FILE_PICKER_REQUEST_CODE = 0;

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ → MANAGE_EXTERNAL_STORAGE
            if (!Environment.isExternalStorageManager()) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, STORAGE_PERMISSION_REQUEST_CODE);
            } else {
                beginSetupOrChooseDataRoot();
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Android 6–10 → request READ/WRITE at runtime
            ActivityCompat.requestPermissions(this,
                    new String[]{
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                    },
                    STORAGE_PERMISSION_REQUEST_CODE);
        } else {
            // Below Android 6 → permissions granted at install time
            beginSetupOrChooseDataRoot();
        }
    }

    private void beginSetupIfStorageReady() {
        updateCurrentDataRootPath();
        File targetRootFolder = getTargetRootFolder();
        Log.i("setupFiles", "Beginning setup for data root: " + targetRootFolder.getAbsolutePath());
        if (!ensureTargetRootFolderReady(targetRootFolder)) {
            showStorageAccessFailure();
            return;
        }

        doVersionCheck();
        checkAndSetupFiles();
    }

    private boolean ensureTargetRootFolderReady(File targetRootFolder) {
        if (!isExternalStorageWritable() || !hasStoragePermission()) {
            return false;
        }

        if (!targetRootFolder.exists() && !targetRootFolder.mkdirs()) {
            Log.e("setupFiles", "Failed to create root folder: " + targetRootFolder.getAbsolutePath());
            return false;
        }

        if (!targetRootFolder.isDirectory() || !targetRootFolder.canWrite()) {
            Log.e("setupFiles", "Root folder is not writable: " + targetRootFolder.getAbsolutePath());
            return false;
        }

        File probeFile = new File(targetRootFolder, ".write_test");
        try (OutputStream out = new FileOutputStream(probeFile)) {
            out.write(0);
        } catch (IOException e) {
            Log.e("setupFiles", "Write probe failed for: " + targetRootFolder.getAbsolutePath(), e);
            return false;
        }

        if (probeFile.exists() && !probeFile.delete()) {
            Log.w("setupFiles", "Failed to delete write probe: " + probeFile.getAbsolutePath());
        }

        return true;
    }

    public void checkAndSetupFiles() {
        File targetRootFolder = getTargetRootFolder();
        File assetsFolder = new File(targetRootFolder, "assets");
        // Support both .otr (9.0.x) and .o2r (9.2.x) archive formats
        File sohOtrFile = new File(targetRootFolder, "soh.o2r");
        File sohOtrFileLegacy = new File(targetRootFolder, "soh.otr");
        // oot.o2r / oot-mq.o2r also count; soh.o2r is not bundled, game can run with just the ROM archive
        File ootO2rFile = new File(targetRootFolder, "oot.o2r");
        File ootMqO2rFile = new File(targetRootFolder, "oot-mq.o2r");

        boolean isMissingAssets = !assetsFolder.exists() || assetsFolder.listFiles() == null || assetsFolder.listFiles().length == 0;
        boolean isMissingSohOtr = !sohOtrFile.exists() && !sohOtrFileLegacy.exists() && !ootO2rFile.exists() && !ootMqO2rFile.exists();

        if (!targetRootFolder.exists() || isMissingAssets || isMissingSohOtr) {
            showSetupProgressDialog("Preparing Data Folder",
                    "Copying required support files. Please keep Ocarina Mobile open; SD cards may take a few minutes.");
            Executors.newSingleThreadExecutor().execute(() -> setupFilesInBackground(targetRootFolder));
        } else {
            // No setup needed; but always ensure soh.o2r is present from APK assets.
            // Ocarina Mobile: tambem recopiar quando o APK foi atualizado, senao um
            // soh.o2r antigo fica na pasta e o motor recusa abrir ("outdated").
            boolean sohO2rFromOlderApk = preferences.getInt("sohO2rAppVersion", 0) != BuildConfig.VERSION_CODE;
            if (!sohOtrFile.exists() || sohO2rFromOlderApk) {
                Executors.newSingleThreadExecutor().execute(() -> {
                    try {
                        try (InputStream in = getAssets().open("soh.o2r");
                             OutputStream out = new FileOutputStream(sohOtrFile)) {
                            byte[] buffer = new byte[COPY_BUFFER_SIZE];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                out.write(buffer, 0, read);
                            }
                        }
                        preferences.edit().putInt("sohO2rAppVersion", BuildConfig.VERSION_CODE).apply();
                    } catch (IOException e) {
                        // not bundled, nothing to do
                    }
                    setupLatch.countDown();
                });
            } else {
                setupLatch.countDown();
            }
        }
    }


    private void setupFilesInBackground(File targetRootFolder) {
        boolean setupFailed = false;
        Log.i("setupFiles", "Copying support files to: " + targetRootFolder.getAbsolutePath());

        if (!ensureTargetRootFolderReady(targetRootFolder)) {
            dismissSetupProgressDialog();
            showStorageAccessFailure();
            return;
        }

        migrateLegacyAppDataIfNeeded(targetRootFolder);

        // Always ensure mods folder exists
        File targetModsDir = new File(targetRootFolder, "mods");
        if (!targetModsDir.exists() && !targetModsDir.mkdirs()) {
            dismissSetupProgressDialog();
            showSetupFailure("Failed to create the mods folder.");
            return;
        }

        // Copy assets/ from internal
        File targetAssetsDir = new File(targetRootFolder, "assets");
        try {
            if (!targetAssetsDir.exists() && !targetAssetsDir.mkdirs()) {
                throw new IOException("Failed to create assets folder: " + targetAssetsDir.getAbsolutePath());
            }
            AssetCopyUtil.copyAssetsToExternal(this, "assets", targetAssetsDir.getAbsolutePath());
            runOnUiThread(() -> Toast.makeText(this, "Assets copied", Toast.LENGTH_SHORT).show());
        } catch (IOException e) {
            e.printStackTrace();
            setupFailed = true;
            runOnUiThread(() -> Toast.makeText(this, "Error copying assets", Toast.LENGTH_LONG).show());
        }

        // Copy soh.o2r from internal assets if bundled (optional)
        try (InputStream assetIn = getAssets().open("soh.o2r")) {
            File targetOtrFile = new File(targetRootFolder, "soh.o2r");
            targetOtrFile.delete();
            try (OutputStream out = new FileOutputStream(targetOtrFile)) {
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                int read;
                while ((read = assetIn.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
            runOnUiThread(() -> Toast.makeText(this, "Support files copied", Toast.LENGTH_SHORT).show());
        } catch (IOException e) {
            // soh.o2r not bundled in APK assets or copy failed; user must provide their own
        }

        if (setupFailed) {
            dismissSetupProgressDialog();
            showSetupFailure("Required support files could not be copied. Please install a complete APK build.");
            return;
        }

        try {
            writeSupportFilesMarker(targetRootFolder);
        } catch (IOException e) {
            Log.e("setupFiles", "Failed to write support files marker", e);
            dismissSetupProgressDialog();
            showSetupFailure("Required support files could not be finalized.");
            return;
        }

        dismissSetupProgressDialog();
        setupLatch.countDown();
    }

    private void migrateLegacyAppDataIfNeeded(File targetRootFolder) {
        if (preferences.getBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, false)) {
            return;
        }

        File sourceOldRoot = getExternalFilesDir(null);
        File sourceSavesDir = sourceOldRoot == null ? null : new File(sourceOldRoot, "Save");
        if (sourceOldRoot == null || sourceSavesDir == null || !sourceSavesDir.isDirectory()) {
            preferences.edit().putBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, true).apply();
            return;
        }

        Log.i("setupFiles", "Migrating old data without overwriting current files: " + sourceOldRoot.getAbsolutePath());

        File[] sourceFiles = sourceOldRoot.listFiles();
        if (sourceFiles != null) {
            for (File file : sourceFiles) {
                String name = file.getName();
                if (name.equals("assets") || name.equals("soh.otr") || name.equals("oot-mq.otr") ||
                        name.equals("oot.otr") || name.equals("soh.o2r") || name.equals("oot-mq.o2r") ||
                        name.equals("oot.o2r")) {
                    continue;
                }

                File dest = new File(targetRootFolder, name);
                try {
                    if (file.isDirectory()) {
                        AssetCopyUtil.copyDirectoryNoOverwrite(file, dest);
                    } else {
                        AssetCopyUtil.copyFileNoOverwrite(file, dest);
                    }
                    Log.i("setupFiles", "Migrated missing legacy data: " + name);
                } catch (IOException e) {
                    Log.e("setupFiles", "Failed to migrate legacy data: " + name, e);
                }
            }
        }

        preferences.edit().putBoolean(PREF_LEGACY_DATA_MIGRATION_COMPLETE, true).apply();
        runOnUiThread(() -> Toast.makeText(this, "Existing save data checked", Toast.LENGTH_SHORT).show());
    }

    private void showSetupFailure(String message) {
        setupLatch.countDown();
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle("Setup Failed")
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton("Close", (dialog, which) -> finish())
                .show());
    }




    private native void nativeHandleSelectedFile(String filePath);
    private native void nativeDialogResult(int result);

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == FILE_PICKER_REQUEST_CODE && resultCode == RESULT_OK && data != null) {
            // Handle file selection
            Uri selectedFileUri = data.getData();
            String fileName = "OOT.z64";

            File destinationDirectory = getTargetRootFolder();
            File destinationFile = new File(destinationDirectory, fileName);

            if (selectedFileUri != null && ensureTargetRootFolderReady(destinationDirectory)) {
                destinationFile.delete();
                try (InputStream in = getContentResolver().openInputStream(selectedFileUri);
                     OutputStream out = new FileOutputStream(destinationFile)) {
                    byte[] buffer = new byte[COPY_BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = in.read(buffer)) != -1) {
                        out.write(buffer, 0, bytesRead);
                    }
                } catch (IOException e) {
                    e.printStackTrace();
                    showSetupFailure("The selected file could not be copied into the OcarinaMobile folder.");
                    return;
                }
            } else {
                showStorageAccessFailure();
                return;
            }

            if (destinationFile.exists() && destinationFile.length() > 0) {
                nativeHandleSelectedFile(destinationFile.getPath());
            } else {
                runOnUiThread(() -> Toast.makeText(this, "Failed to copy ROM file", Toast.LENGTH_LONG).show());
                nativeHandleSelectedFile(null);
            }

        } else if (requestCode == STORAGE_PERMISSION_REQUEST_CODE) {
            // Handle MANAGE_EXTERNAL_STORAGE result
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Environment.isExternalStorageManager()) {
                    beginSetupOrChooseDataRoot();
                } else {
                    showStorageAccessFailure();
                }
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == STORAGE_PERMISSION_REQUEST_CODE) {
            if (hasStoragePermission()) {
                beginSetupOrChooseDataRoot();
            } else {
                showStorageAccessFailure();
            }
        }
    }

    public void showAlertDialog(String title, String message, String btn1, String btn2) {
        runOnUiThread(() -> {
            AlertDialog.Builder builder = new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton(btn1, (dialog, which) -> nativeDialogResult(0));
            if (btn2 != null && !btn2.isEmpty()) {
                builder.setNegativeButton(btn2, (dialog, which) -> nativeDialogResult(1));
            }
            AlertDialog dialog = builder.create();
            // FLAG_NOT_FOCUSABLE prevents stealing SDL window focus so onWindowFocusChanged
            // is never called — SDL never fires FOCUS_LOST, ImGui keeps gamepad state intact,
            // SELECT/BACK menu toggle continues to work after dialog dismissal.
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            dialog.show();
        });
    }

    public void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        runOnUiThread(() -> startActivityForResult(intent, 0));
    }

    public void changeDataFolderFromNative() {
        showDataRootChooser(true);
    }

    public String getAndroidVersionFromNative() {
        String release = Build.VERSION.RELEASE;
        if (release == null || release.isEmpty()) {
            return "Android API " + Build.VERSION.SDK_INT;
        }

        return "Android " + release + " (API " + Build.VERSION.SDK_INT + ")";
    }

    // Check if external storage is available and writable
    private boolean isExternalStorageWritable() {
        String state = Environment.getExternalStorageState();
        return Environment.MEDIA_MOUNTED.equals(state);
    }

    private void showStorageAccessFailure() {
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle("Storage Permission Required")
                .setMessage("The app needs file access to create and update the OcarinaMobile folder. Please grant storage access and try again.")
                .setCancelable(false)
                .setPositiveButton("Open Settings", (dialog, which) -> requestStoragePermission())
                .setNegativeButton("Close", (dialog, which) -> finish())
                .show());
    }

    public native void attachController();
    public native void detachController();
    // Native method for setting button state
    public native void setButton(int button, boolean value);
    public native void setCameraState(int axis, float value);
    public native void setCameraTouchActive(boolean active);
    // Legado do overlay antigo (toque disparava item mirando). As
    // declarações ficam para o registro JNI nativo continuar válido, mas o
    // caminho foi removido: itens só saem dos botões de item do overlay.
    private native void setItemButtonPulse();
    private native void setItemButtonHeld(boolean held);

    // Native method for setting joystick axis value
    public native void setAxis(int axis, short value);

    // Signals C++ that the gamepad BACK/SELECT button was pressed, bypassing SDL.
    public native void nativeGamepadBackPressed();
    // Injects a directional menu nav key: dir 0=up 1=down 2=left 3=right.
    public native void nativeMenuNavKey(int dir, boolean pressed);

    // Mini-painel da engrenagem: volume principal aplicado no motor na
    // hora e pausa do loop de frames enquanto o painel/editor está aberto.
    public native void nativeSetMasterVolume(int percent);
    public native void nativeSetGearPanelPaused(boolean paused);
    // Configurações do controle físico aplicadas na hora no motor.
    public native void nativeSetCVarImmediate(String cvar, double value,
                                              boolean isFloat);

    public void SetFirstPersonAimingActive(boolean active) {
        mIsAiming = active;
        // Só informativo: o gesto de câmera é o mesmo mirando ou não, e o
        // arrastar nunca dispara item (itens só nos botões de item).
        if (touchControls != null) {
            touchControls.setAiming(active);
        }
    }

    /**
     * Rótulo contextual do botão de ação (DO_ACTION_* do motor), chamado
     * pelo lado nativo. Delega ao overlay; se ele ainda não existe, guarda
     * para aplicar na criação.
     */
    public void setActionLabelFromNative(int doAction) {
        pendingActionLabel = doAction;
        runOnUiThread(() -> {
            if (touchControls != null) {
                touchControls.setActionLabel(doAction);
            }
        });
    }

    @Override
    protected void onPause() {
        // Solta mira/escudo/botões/analógico/câmera antes de pausar, para
        // nada ficar preso no motor.
        if (touchControls != null) {
            touchControls.releaseAllInputs();
        }
        // Libera a espera da pausa da engrenagem para o ciclo de vida do
        // SDL não travar com o painel aberto; ao voltar, onResume pausa
        // de novo se o painel/editor continuar aberto.
        setGearPanelPaused(false);
        if (perfPanel != null) {
            perfPanel.onHostPause();
        }
        setItemButtonHeld(false);
        mIsAiming = false;
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
        // O usuário pode ter mudado tema/analógico/câmera no launcher.
        if (touchControls != null) {
            touchControls.refreshFromPrefs();
            if (touchControls.isPauseRequested()) {
                setGearPanelPaused(true);
            }
        }
        if (perfPanel != null) {
            perfPanel.refreshFromPrefs();
            perfPanel.onHostResume();
        }
        updateGamepadConnected();
    }

    // Start+Select no controle físico abre/fecha o mini-painel de
    // configurações (a engrenagem touch some com o controle conectado).
    private boolean gamepadStartHeld;
    private boolean gamepadSelectHeld;
    private boolean gamepadComboFired;

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        // Só observa, nunca consome: se as barras apareceram (arrastar
        // da borda) e o jogador tocou no jogo, elas somem logo depois.
        // Toque na própria barra de navegação é do sistema e não passa
        // por aqui, então sair do jogo continua funcionando.
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                && systemBarsVisible) {
            scheduleRehideSystemBars(1200);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        boolean isGamepad = (event.getSource() & android.view.InputDevice.SOURCE_GAMEPAD) != 0
                         || (event.getSource() & android.view.InputDevice.SOURCE_JOYSTICK) != 0;
        if (isGamepad && (keyCode == KeyEvent.KEYCODE_BUTTON_START
                || keyCode == KeyEvent.KEYCODE_BUTTON_SELECT)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_BUTTON_START) {
                    gamepadStartHeld = true;
                } else {
                    gamepadSelectHeld = true;
                }
                if (gamepadStartHeld && gamepadSelectHeld && !gamepadComboFired) {
                    gamepadComboFired = true;
                    if (touchControls != null) {
                        touchControls.toggleGearPanelFromGamepad();
                    }
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (keyCode == KeyEvent.KEYCODE_BUTTON_START) {
                    gamepadStartHeld = false;
                } else {
                    gamepadSelectHeld = false;
                }
                if (!gamepadStartHeld && !gamepadSelectHeld) {
                    gamepadComboFired = false;
                }
            }
        }
        // Mini-painel/sub-painel aberto: D-pad/A/B navegam no painel e
        // não vazam para o jogo (pausado pelo painel). Start+Select
        // continua abrindo/fechando pelo combo acima.
        if (isGamepad && touchControls != null
                && (touchControls.isGearPanelOpen()
                        || touchControls.isGamepadPanelOpen())
                && keyCode != KeyEvent.KEYCODE_BUTTON_START
                && keyCode != KeyEvent.KEYCODE_BUTTON_SELECT) {
            if (touchControls.handleGamepadPanelKey(keyCode, event.getAction())) {
                return true;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            // SDL loses controller tracking after activity transitions; catch BACK at the activity level.
            if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT ||
                    (keyCode == KeyEvent.KEYCODE_BACK && isGamepad)) {
                nativeGamepadBackPressed();
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ------------------------------------------------ Controles touchscreen
    // Overlay programático "Essencial Hyrule" (OcarinaTouchControls). O
    // antigo overlay XML (touchcontrol_overlay) não é mais inflado; o XML e
    // os drawables foram mantidos no projeto por segurança, sem uso.

    private OcarinaTouchControls touchControls;
    private OcarinaPerfPanel perfPanel;
    private InputManager inputManager;
    private volatile int pendingActionLabel = 10; // DO_ACTION: Ação

    // Gamepad físico: no modo Automático os controles touch somem quando
    // um gamepad/joystick de verdade está conectado e voltam ao
    // desconectar. Detecção pelo InputManager do Android (mesma fonte
    // dos botões físicos que o SDL lê), ignorando dispositivos virtuais.
    private final InputManager.InputDeviceListener inputDeviceListener =
            new InputManager.InputDeviceListener() {
                @Override
                public void onInputDeviceAdded(int deviceId) {
                    updateGamepadConnected();
                }

                @Override
                public void onInputDeviceRemoved(int deviceId) {
                    updateGamepadConnected();
                }

                @Override
                public void onInputDeviceChanged(int deviceId) {
                    updateGamepadConnected();
                }
            };

    private void updateGamepadConnected() {
        boolean connected = false;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null || device.isVirtual()) {
                continue;
            }
            int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD)
                            == InputDevice.SOURCE_GAMEPAD
                    || (sources & InputDevice.SOURCE_JOYSTICK)
                            == InputDevice.SOURCE_JOYSTICK) {
                connected = true;
                break;
            }
        }
        if (touchControls != null) {
            touchControls.setGamepadConnected(connected);
        }
    }

    @Override
    public void setMasterVolumeImmediate(int percent) {
        try {
            nativeSetMasterVolume(percent);
        } catch (UnsatisfiedLinkError e) {
            // Biblioteca ainda não carregada: o valor já foi persistido
            // no arquivo de config e vale na abertura.
        }
    }

    @Override
    public void applyCVarImmediate(String cvar, double value, boolean isFloat) {
        try {
            nativeSetCVarImmediate(cvar, value, isFloat);
        } catch (UnsatisfiedLinkError e) {
            // Biblioteca ainda não carregada: o valor já foi persistido
            // no arquivo de config e vale na abertura.
        }
    }

    @Override
    public void setGearPanelPaused(boolean paused) {
        try {
            nativeSetGearPanelPaused(paused);
        } catch (UnsatisfiedLinkError e) {
            // Sem motor carregado não há o que pausar.
        }
    }

    /**
     * Voltar ao menu (engrenagem ⚙, já confirmado): abre o launcher e
     * fecha esta Activity. O onDestroy do SDLActivity envia o quit ao
     * motor e espera a thread terminar; em seguida o processo do
     * jogo (":game") encerra, então reabrir é sempre um motor novo
     * lendo a configuração atual.
     */
    @Override
    public void onExitToLauncher() {
        Intent intent = new Intent(this, LauncherActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    /**
     * FPS/tempo de frame reais do motor e velocidade da simulação em %
     * (100% = normal), reportados pelo lado nativo a cada ~500ms.
     */
    public void onFrameStatsFromNative(float fps, float frameMs,
            float gameSpeedPercent) {
        if (perfPanel != null) {
            perfPanel.onNativeFrameStats(fps, frameMs, gameSpeedPercent);
        }
    }

    private void setupTouchControls() {
        touchControls = new OcarinaTouchControls(this, this);
        touchControls.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        ViewGroup view = (ViewGroup) findViewById(android.R.id.content);
        view.addView(touchControls);
        perfPanel = new OcarinaPerfPanel(this);
        view.addView(perfPanel);
        perfPanel.refreshFromPrefs();
        inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(
                    inputDeviceListener, null);
        }
        updateGamepadConnected();
        view.setKeepScreenOn(true);
        touchControls.setActionLabel(pendingActionLabel);
        touchControls.setAiming(mIsAiming);
    }

    // Callbacks nativos existentes: assinaturas preservadas (JNI).

    public void setTouchControlsDisabledFromNative(boolean disabled) {
        // O motor chama isto a cada abertura (sincroniza o CVar antigo
        // TouchControls.Disabled do menu interno). Se a visibilidade já
        // foi escolhida no launcher/editor, ela manda: sem esta guarda
        // a sincronização apagava o "Mostrar" escolhido lá. Só vale
        // como migração quando ainda não há escolha gravada.
        // controlsPrefs (arquivo próprio): SharedPreferences entre o
        // launcher e o processo ":game" não enxerga a mudança do outro.
        if (OcarinaData.controlsPrefs(this)
                .contains(OcarinaData.PREF_CONTROLS_VISIBILITY)) {
            runOnUiThread(() -> {
                if (touchControls != null) {
                    touchControls.refreshFromPrefs();
                }
            });
            return;
        }
        OcarinaData.controlsPrefs(this).edit()
                .putBoolean(PREF_TOUCH_CONTROLS_DISABLED, disabled)
                .putInt(OcarinaData.PREF_CONTROLS_VISIBILITY, disabled
                        ? OcarinaData.CONTROLS_VISIBILITY_HIDE
                        : OcarinaData.CONTROLS_VISIBILITY_AUTO)
                .apply();
        runOnUiThread(() -> {
            if (touchControls != null) {
                touchControls.setControlsDisabled(disabled);
            }
        });
    }

    public void setTouchFaceButtonLayoutFromNative(int layout) {
        // Layout ABXY/BAYX/GameCube não existe mais (botões são funções do
        // jogo, não um controle desenhado). Aceita e guarda a pref para não
        // quebrar o JNI nem perder o valor gravado pelo motor.
        OcarinaData.controlsPrefs(this).edit()
                .putInt(PREF_TOUCH_FACE_BUTTON_LAYOUT, layout).apply();
    }

    public void setTouchLeftStickFloatingFromNative(boolean floating) {
        // Causa do "troquei de fixo para invisível no launcher e no
        // jogo voltou fixo": o motor chama isto a cada abertura
        // (SohMenuSettings sincroniza o CVar antigo
        // TouchControls.FloatingLeftStick, que só conhece
        // flutuante/fixo) e a escrita abaixo sobrescrevia o modo
        // escolhido no launcher/editor — invisível (2) virava fixo
        // (1) ou flutuante (0). Se já há modo gravado, ele manda e a
        // sincronização antiga é ignorada; só vale como migração
        // quando ainda não há escolha (flutuante -> 0, fixo -> 1).
        if (OcarinaData.controlsPrefs(this)
                .contains(OcarinaData.PREF_STICK_MODE)) {
            runOnUiThread(() -> {
                if (touchControls != null) {
                    touchControls.refreshFromPrefs();
                }
            });
            return;
        }
        OcarinaData.controlsPrefs(this).edit()
                .putBoolean(PREF_TOUCH_LEFT_STICK_FLOATING, floating)
                .putInt(OcarinaData.PREF_STICK_MODE, floating
                        ? OcarinaData.STICK_MODE_FLOATING
                        : OcarinaData.STICK_MODE_FIXED)
                .apply();
        runOnUiThread(() -> {
            if (touchControls != null) {
                touchControls.refreshFromPrefs();
            }
        });
    }

    public void setTouchControlsMenuVisibleFromNative(boolean visible) {
        runOnUiThread(() -> {
            if (touchControls != null) {
                touchControls.setMenuVisible(visible);
            }
        });
    }

    void SetToggleButtonVisible(boolean visible) {
        runOnUiThread(() -> {
            preferences.edit().putBoolean("toggleButtonVisible", visible).apply();
            if (touchControls != null) {
                touchControls.setToggleButtonVisible(visible);
            }
        });
    }

    public void startRumble(int lowIntensity, int highIntensity) {
        // Vibração do controle físico pode ser desligada nas
        // configurações do controle (launcher ou Start+Select).
        if (!OcarinaData.controlsPrefs(this)
                .getBoolean(OcarinaData.PREF_GAMEPAD_RUMBLE, true)) {
            return;
        }
        int amplitude = Math.max(lowIntensity, highIntensity);
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null) continue;
            int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD &&
                (sources & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) continue;
            Vibrator dv = device.getVibrator();
            if (dv != null && dv.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    dv.vibrate(VibrationEffect.createOneShot(RUMBLE_MAX_DURATION_MS, amplitude > 0 ? amplitude : VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    dv.vibrate(RUMBLE_MAX_DURATION_MS);
                }
                return;
            }
        }
        Vibrator sv = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (sv != null && sv.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                sv.vibrate(VibrationEffect.createOneShot(RUMBLE_MAX_DURATION_MS, amplitude > 0 ? amplitude : VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                sv.vibrate(RUMBLE_MAX_DURATION_MS);
            }
        }
    }

    public void stopRumble() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null) continue;
            int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD &&
                (sources & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) continue;
            Vibrator dv = device.getVibrator();
            if (dv != null && dv.hasVibrator()) dv.cancel();
        }
        Vibrator sv = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (sv != null) sv.cancel();
    }

}
