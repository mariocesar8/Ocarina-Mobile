package com.dishii.soh;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Locale;

/**
 * Painel de desempenho do Ocarina Mobile (opcional, padrão desligado;
 * liga em Configurações → Gráficos → "Painel de desempenho").
 *
 * Overlay pequeno no canto superior esquerdo, atualizado 2x por segundo,
 * sem alocação relevante por quadro (só a String do texto a cada 500ms):
 *
 * - FPS e tempo de frame REAIS do motor: o lado nativo conta os quadros
 *   apresentados (SwapBuffersBegin do backend SDL, que também faz o
 *   pacing da Vulkan) e reporta a cada ~500ms via
 *   MainActivity.onFrameStatsFromNative. Não é a taxa da tela.
 * - Velocidade do jogo em %: o lado nativo soma o avanço de tempo de
 *   cada frame de lógica (1/20s na gameplay, 1/60s em menus) e divide
 *   pelo tempo real — 100% é a velocidade normal, abaixo disso é
 *   slowdown. Não deriva do FPS: com interpolação o FPS pode estar
 *   alto e a simulação lenta, e é isso que o número revela.
 * - RAM: PSS do processo (Debug.getMemoryInfo) em MB e % da RAM total do
 *   aparelho (ActivityManager.MemoryInfo.totalMem).
 * - CPU: tempo de CPU do processo (/proc/self/stat, utime+stime) dividido
 *   pelo tempo decorrido e pelo número de núcleos = % da capacidade total.
 * - GPU %: NÃO existe API pública confiável no Android sem root para uso
 *   de GPU por app (o que alguns aparelhos mostram é estimativa do
 *   fabricante, não comparável). Em vez de inventar um número, o painel
 *   mostra a API gráfica e a resolução interna em uso — que, junto do
 *   tempo de frame, dizem onde está o custo.
 *
 * Enquanto ligado, acumula média/mínimo de FPS da sessão e grava o resumo
 * nas preferências ao pausar, para o log exportado nas Configurações.
 */
public class OcarinaPerfPanel extends TextView {

    private static final long UPDATE_MS = 500;
    private static final long CLOCK_TICKS_PER_SECOND = 100; // USER_HZ no Android

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ActivityManager activityManager;
    private final int cpuCores;
    private final float density;

    private volatile float nativeFps = -1f;
    private volatile float nativeFrameMs = -1f;
    private volatile float nativeGameSpeed = -1f;
    private volatile long nativeStatsAtMs;

    private boolean running;
    private long lastCpuTicks = -1;
    private long lastCpuSampleMs;
    private float lastCpuPercent = -1f;

    // Resumo da sessão (só amostras com FPS válido do motor).
    private double fpsSum;
    private long fpsSamples;
    private float fpsMin = Float.MAX_VALUE;
    private double speedSum;
    private long speedSamples;
    private float speedMin = Float.MAX_VALUE;

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            refreshText();
            handler.postDelayed(this, UPDATE_MS);
        }
    };

    public OcarinaPerfPanel(Context context) {
        super(context);
        activityManager = (ActivityManager)
                context.getSystemService(Context.ACTIVITY_SERVICE);
        cpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        density = context.getResources().getDisplayMetrics().density;

        setTextColor(Color.rgb(240, 248, 238));
        setTextSize(12);
        setTypeface(android.graphics.Typeface.MONOSPACE);
        setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setCornerRadius(dp(12));
        background.setColor(Color.argb(170, 6, 24, 22));
        background.setStroke(Math.max(1, dp(1)),
                Color.argb(160, 232, 196, 106));
        setBackground(background);
        setClickable(false);
        setFocusable(false);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.leftMargin = dp(8);
        params.topMargin = dp(8);
        setLayoutParams(params);
        setVisibility(GONE);
    }

    private int dp(float value) {
        return Math.round(value * density);
    }

    /** Estatísticas reais do motor, vindas do lado nativo (~2x/s). */
    public void onNativeFrameStats(float fps, float frameMs,
            float gameSpeedPercent) {
        nativeFps = fps;
        nativeFrameMs = frameMs;
        nativeGameSpeed = gameSpeedPercent;
        nativeStatsAtMs = SystemClock.uptimeMillis();
        if (running && fps > 0f) {
            fpsSum += fps;
            fpsSamples++;
            if (fps < fpsMin) {
                fpsMin = fps;
            }
            if (gameSpeedPercent >= 0f) {
                speedSum += gameSpeedPercent;
                speedSamples++;
                if (gameSpeedPercent < speedMin) {
                    speedMin = gameSpeedPercent;
                }
            }
            // O processo do jogo morre ao voltar ao launcher; gravar
            // durante a sessao para o log exportado nao ficar sem dados.
            if (fpsSamples % 20 == 0) {
                saveSummary();
            }
        }
    }

    private void saveSummary() {
        if (fpsSamples <= 0) {
            return;
        }
        String summary = String.format(Locale.US,
                "FPS medio %.1f, minimo %.1f (%d amostras de ~0,5s)",
                fpsSum / fpsSamples,
                fpsMin == Float.MAX_VALUE ? 0f : fpsMin,
                fpsSamples);
        if (speedSamples > 0) {
            summary += String.format(Locale.US,
                    "; velocidade media %.0f%%, minima %.0f%%",
                    speedSum / speedSamples,
                    speedMin == Float.MAX_VALUE ? 0f : speedMin);
        }
        try {
            java.io.File file = new java.io.File(
                    OcarinaData.dataRoot(getContext()),
                    "perf_last_session.txt");
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(file)) {
                out.write(summary.getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        OcarinaData.prefs(getContext()).edit()
                .putString(OcarinaData.PREF_PERF_LAST_SESSION, summary)
                .apply();
    }

    /** Liga/desliga conforme a preferência; custo zero quando desligado. */
    public void refreshFromPrefs() {
        boolean enabled = OcarinaData.prefs(getContext())
                .getBoolean(OcarinaData.PREF_PERF_PANEL, false);
        if (enabled == running) {
            setVisibility(enabled ? VISIBLE : GONE);
            return;
        }
        running = enabled;
        setVisibility(enabled ? VISIBLE : GONE);
        handler.removeCallbacks(updater);
        if (enabled) {
            lastCpuTicks = -1;
            refreshText();
            handler.postDelayed(updater, UPDATE_MS);
        }
    }

    /** Pausa o relógio e grava o resumo da sessão para o log exportado. */
    public void onHostPause() {
        handler.removeCallbacks(updater);
        saveSummary();
    }

    public void onHostResume() {
        if (running) {
            handler.removeCallbacks(updater);
            refreshText();
            handler.postDelayed(updater, UPDATE_MS);
        }
    }

    private void refreshText() {
        long now = SystemClock.uptimeMillis();
        StringBuilder sb = new StringBuilder(96);

        if (nativeFps > 0f && now - nativeStatsAtMs < 3000) {
            sb.append(String.format(Locale.US, "FPS %.0f · %.1f ms · ",
                    nativeFps, nativeFrameMs));
            if (nativeGameSpeed >= 0f) {
                sb.append(String.format(Locale.US, "%.0f%%",
                        nativeGameSpeed));
            } else {
                sb.append("--%");
            }
        } else {
            sb.append("FPS -- · -- ms · --%");
        }

        Debug.MemoryInfo memoryInfo = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memoryInfo);
        long pssMb = memoryInfo.getTotalPss() / 1024L;
        long totalMb = 0;
        if (activityManager != null) {
            ActivityManager.MemoryInfo systemMemory =
                    new ActivityManager.MemoryInfo();
            activityManager.getMemoryInfo(systemMemory);
            totalMb = systemMemory.totalMem / (1024L * 1024L);
        }
        sb.append('\n').append("RAM ").append(pssMb).append(" MB");
        if (totalMb > 0) {
            sb.append(String.format(Locale.US, "  %.1f%% do aparelho",
                    100.0 * pssMb / totalMb));
        }

        float cpu = sampleCpuPercent(now);
        sb.append('\n').append("CPU ");
        if (cpu >= 0f) {
            sb.append(String.format(Locale.US, "%.0f%%", cpu));
        } else {
            sb.append("--%");
        }
        sb.append("  (").append(cpuCores).append(" núcleos)");

        int backend = OcarinaData.getGraphicsBackend(getContext());
        float internalRes = OcarinaData.getCVarFloat(
                getContext(), "gSettings.InternalResolution", 1.0f);
        sb.append('\n')
                .append(backend == OcarinaData.BACKEND_VULKAN_BETA
                        ? "Vulkan (experimental)" : "OpenGL ES")
                .append("  res ").append(Math.round(internalRes * 100))
                .append('%');
        setText(sb.toString());
    }

    /**
     * % de CPU do processo desde a última amostra, sobre a capacidade
     * total (todos os núcleos). -1 na primeira amostra ou se /proc não
     * estiver acessível.
     */
    private float sampleCpuPercent(long nowMs) {
        long ticks = readProcessCpuTicks();
        if (ticks < 0) {
            return lastCpuPercent;
        }
        if (lastCpuTicks >= 0 && nowMs > lastCpuSampleMs) {
            double cpuSeconds = (ticks - lastCpuTicks)
                    / (double) CLOCK_TICKS_PER_SECOND;
            double elapsedSeconds = (nowMs - lastCpuSampleMs) / 1000.0;
            lastCpuPercent = (float) Math.max(0.0, Math.min(100.0,
                    100.0 * cpuSeconds / elapsedSeconds / cpuCores));
        }
        lastCpuTicks = ticks;
        lastCpuSampleMs = nowMs;
        return lastCpuPercent;
    }

    private long readProcessCpuTicks() {
        // /proc/self/stat: campos 14 (utime) e 15 (stime), em ticks.
        // O nome do processo entre parênteses pode conter espaços, então
        // contamos a partir do último ')'.
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/self/stat"))) {
            String line = reader.readLine();
            if (line == null) {
                return -1;
            }
            int close = line.lastIndexOf(')');
            if (close < 0) {
                return -1;
            }
            String[] fields = line.substring(close + 2).split(" ");
            // fields[0] é o campo 3 (state); utime é o campo 14.
            long utime = Long.parseLong(fields[11]);
            long stime = Long.parseLong(fields[12]);
            return utime + stime;
        } catch (Exception e) {
            return -1;
        }
    }
}
