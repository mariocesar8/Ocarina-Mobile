package com.dishii.soh;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serviço em primeiro plano (foreground, tipo dataSync) que prepara os
 * arquivos do jogo e extrai a ROM em segundo plano, com barrinha na tela
 * inicial e notificação com progresso. Sair do app não cancela: o serviço
 * continua, e ao voltar o launcher retoma o estado (memória + prefs).
 *
 * Estado persistido em prefs para o caso de o processo morrer: se a pref
 * diz "rodando" mas o serviço não está vivo, o launcher mostra
 * "interrompido, toque para retomar" em vez de fingir progresso.
 */
public class OcarinaPrepareService extends Service {

    private static final String TAG = "OcarinaMobile";
    public static final String ACTION_PREPARE = "com.dishii.soh.PREPARE";
    public static final String ACTION_EXTRACT = "com.dishii.soh.EXTRACT";
    public static final String EXTRA_ROM_PATH = "romPath";

    private static final String CHANNEL_ID = "ocarina-preparacao";
    private static final int NOTIFICATION_ID = 4201;
    private static final int DONE_NOTIFICATION_ID = 4202;

    // Estado vivo (mesmo processo do launcher).
    public static volatile boolean running;
    public static volatile String stageText = "";
    public static volatile int percent;
    public static volatile String lastError;
    public static volatile boolean lastWasExtract;

    private static final String PREF_STATE = "ocarinaPrepareState";
    private static final String PREF_STAGE = "ocarinaPrepareStage";
    private static final String PREF_PERCENT = "ocarinaPreparePercent";
    private static final String PREF_ERROR = "ocarinaPrepareError";
    private static final String PREF_WAS_EXTRACT = "ocarinaPrepareWasExtract";

    private ExecutorService executor;
    private PowerManager.WakeLock wakeLock;

    // Trabalho realmente em execução neste serviço. Separado de `running`
    // porque start() marca running=true de forma otimista (para a tela
    // inicial mostrar a barrinha já no redesenho imediato) antes de o
    // onStartCommand rodar; usar `running` como guarda aqui fazia o
    // serviço sempre retornar sem preparar/extrair nada.
    private static volatile boolean workerActive;

    public static void startPrepare(Context context) {
        Intent intent = new Intent(context, OcarinaPrepareService.class);
        intent.setAction(ACTION_PREPARE);
        start(context, intent);
    }

    public static void startExtract(Context context, File rom) {
        Intent intent = new Intent(context, OcarinaPrepareService.class);
        intent.setAction(ACTION_EXTRACT);
        intent.putExtra(EXTRA_ROM_PATH, rom.getAbsolutePath());
        start(context, intent);
    }

    private static void start(Context context, Intent intent) {
        // Estado otimista: a tela inicial já mostra a barrinha no redesenho
        // imediato, sem esperar o onStartCommand do serviço.
        running = true;
        percent = 0;
        lastError = null;
        lastWasExtract = ACTION_EXTRACT.equals(intent.getAction());
        stageText = lastWasExtract
                ? "Extraindo a ROM…" : "Preparando arquivos do jogo…";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    /** Estado salvo dizia "rodando", mas o serviço morreu (processo morto). */
    public static boolean wasInterrupted(Context context) {
        return !running && "running".equals(
                OcarinaData.prefs(context).getString(PREF_STATE, ""));
    }

    public static String savedError(Context context) {
        if (running) {
            return null;
        }
        if (lastError != null) {
            return lastError;
        }
        if (!"error".equals(OcarinaData.prefs(context).getString(PREF_STATE, ""))) {
            return null;
        }
        String error = OcarinaData.prefs(context).getString(PREF_ERROR, null);
        return error == null || error.isEmpty() ? null : error;
    }

    public static boolean savedWasExtract(Context context) {
        return lastWasExtract
                || OcarinaData.prefs(context).getBoolean(PREF_WAS_EXTRACT, false);
    }

    public static void clearSavedState(Context context) {
        lastError = null;
        OcarinaData.prefs(context).edit()
                .remove(PREF_STATE).remove(PREF_ERROR)
                .remove(PREF_STAGE).remove(PREF_PERCENT)
                .apply();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification("Preparando…", 0, true));
        if (workerActive) {
            return START_NOT_STICKY;
        }
        workerActive = true;
        running = true;
        lastError = null;
        percent = 0;
        final boolean extract = intent != null
                && ACTION_EXTRACT.equals(intent.getAction());
        lastWasExtract = extract;
        final String romPath = intent == null
                ? null : intent.getStringExtra(EXTRA_ROM_PATH);
        persistState("running", extract);

        acquireWakeLock();
        executor = Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            String error;
            try {
                error = extract ? runExtract(romPath) : runPrepare();
            } catch (Throwable t) {
                Log.e(TAG, "Falha inesperada na preparação/extração", t);
                error = "Falha inesperada: " + t.getMessage();
            }
            finish(error, extract);
        });
        return START_NOT_STICKY;
    }

    private String runPrepare() {
        return OcarinaPreparation.prepare(this, this::publishProgress);
    }

    private String runExtract(String romPath) {
        // Extração exige preparação completa antes.
        if (!OcarinaPreparation.isPrepared(this)) {
            String error = runPrepare();
            if (error != null) {
                return error;
            }
        }
        File rom = romPath == null ? OcarinaData.findRomFile(this) : new File(romPath);
        if (rom == null || !rom.isFile()) {
            return "ROM não encontrada. Selecione a ROM de novo.";
        }
        publishProgress(1, "Extraindo a ROM… validando o arquivo");
        String loadError = OcarinaExtractor.ensureLibrariesLoaded();
        if (loadError != null) {
            return loadError;
        }

        File root = OcarinaData.dataRoot(this);
        // Polling do progresso nativo enquanto a extração bloqueia aqui.
        final boolean[] extracting = {true};
        Thread poller = new Thread(() -> {
            while (extracting[0]) {
                try {
                    int[] progress = OcarinaExtractor.nativeExtractProgress();
                    if (progress != null && progress.length == 3 && progress[2] > 0) {
                        int pct = 5 + (int) (progress[1] * 90L / progress[2]);
                        publishProgress(Math.min(pct, 95),
                                "Extraindo a ROM… " + progress[1] + "/" + progress[2]
                                        + " arquivos");
                    }
                    Thread.sleep(400);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable ignored) {
                    return;
                }
            }
        });
        poller.setDaemon(true);
        poller.start();
        int result;
        try {
            result = OcarinaExtractor.nativeExtractRom(
                    rom.getAbsolutePath(), root.getAbsolutePath(),
                    root.getAbsolutePath());
        } finally {
            extracting[0] = false;
            poller.interrupt();
        }
        if (result != OcarinaExtractor.RESULT_OK) {
            return OcarinaExtractor.errorMessage(result);
        }
        if (!OcarinaData.hasExtractedGameData(this)) {
            return "A extração terminou sem gerar os dados do jogo. "
                    + "Tente de novo ou selecione outra ROM.";
        }
        publishProgress(100, "ROM extraída. Pronto para iniciar.");
        return null;
    }

    private void publishProgress(int newPercent, String stage) {
        percent = newPercent;
        stageText = stage;
        SharedPreferences.Editor editor = OcarinaData.prefs(this).edit();
        editor.putInt(PREF_PERCENT, newPercent).putString(PREF_STAGE, stage);
        editor.apply();
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID,
                    buildNotification(stage, newPercent, false));
        }
    }

    private void finish(String error, boolean extract) {
        workerActive = false;
        running = false;
        lastError = error;
        persistState(error == null ? "done" : "error", extract);
        if (error != null) {
            OcarinaData.prefs(this).edit().putString(PREF_ERROR, error).apply();
        } else {
            OcarinaData.prefs(this).edit().remove(PREF_ERROR).apply();
        }
        releaseWakeLock();
        NotificationManager manager =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            String title = error == null
                    ? (extract ? "ROM extraída" : "Arquivos preparados")
                    : "Algo deu errado";
            String text = error == null
                    ? (extract ? "Pronto para iniciar o jogo."
                               : "Agora selecione a ROM na tela inicial.")
                    : error;
            manager.notify(DONE_NOTIFICATION_ID, buildDoneNotification(title, text));
        }
        stopForeground(true);
        stopSelf();
        if (executor != null) {
            executor.shutdown();
        }
    }

    private void persistState(String state, boolean extract) {
        OcarinaData.prefs(this).edit()
                .putString(PREF_STATE, state)
                .putBoolean(PREF_WAS_EXTRACT, extract)
                .apply();
    }

    private void acquireWakeLock() {
        try {
            PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
            if (power != null) {
                wakeLock = power.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "OcarinaMobile:preparacao");
                wakeLock.acquire(30 * 60 * 1000L);
            }
        } catch (Exception e) {
            Log.w(TAG, "Wake lock indisponível", e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        workerActive = false;
        running = false;
        releaseWakeLock();
        super.onDestroy();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null
                    && manager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "Preparação do jogo",
                        NotificationManager.IMPORTANCE_LOW);
                channel.setDescription(
                        "Progresso da preparação dos arquivos e da extração da ROM");
                manager.createNotificationChannel(channel);
            }
        }
    }

    private PendingIntent openLauncherIntent() {
        Intent intent = new Intent(this, LauncherActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(this, 0, intent, flags);
    }

    private Notification buildNotification(String text, int progress,
                                           boolean indeterminate) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Ocarina Mobile")
                .setContentText(text)
                .setProgress(100, progress, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openLauncherIntent())
                .build();
    }

    private Notification buildDoneNotification(String title, String text) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openLauncherIntent())
                .build();
    }
}
