package com.dishii.soh;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

/**
 * Editor de layout dos controles direto do launcher, sem iniciar o
 * jogo (pedido do César).
 *
 * Reaproveita o mesmo overlay/editor do jogo ({@link
 * OcarinaTouchControls}: arrastar, tamanho por botão, opacidade, tema
 * e modo do analógico, com a mesma barra de edição) sobre um fundo
 * neutro na paleta do launcher, em tela cheia igual ao jogo para as
 * posições (fração da tela) baterem com as da gameplay. Salva nas
 * mesmas preferências que o jogo lê ({@link OcarinaData#controlsPrefs});
 * Concluir ou voltar salva e retorna ao launcher. O editor dentro do
 * jogo (engrenagem ⚙) continua igual: lá não há listener de saída e o
 * Host é a MainActivity de verdade; aqui o Host é vazio porque nenhum
 * input vai para o motor — no modo edição o overlay nem envia toque
 * de gameplay.
 */
public class ControlsEditorActivity extends Activity {

    private OcarinaTouchControls controls;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        applyImmersiveMode();

        FrameLayout root = new FrameLayout(this);
        // Fundo neutro "noite em Hyrule", mesma paleta do launcher,
        // sem vídeo: os botões aparecem como no jogo (inclusive a
        // opacidade escolhida, mesmo bem baixinha).
        root.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(10, 38, 34), Color.rgb(5, 18, 16)}));

        controls = new OcarinaTouchControls(this, NO_OP_HOST);
        controls.setOnEditFinished(this::finish);
        root.addView(controls, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        // Já abre no editor (o overlay lê as preferências atuais na
        // criação, inclusive layout/opacidade/tema salvos).
        controls.post(controls::enterEditMode);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    protected void onPause() {
        // Saiu da tela no meio da edição (Home, ligação...): guarda o
        // estado atual em vez de perder o arrasto feito até aqui.
        if (controls != null) {
            controls.saveLayoutIfEditing();
        }
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        // Voltar = concluir: salva e retorna ao launcher, igual ao
        // botão Concluir da barra de edição.
        if (controls != null) {
            controls.finishEditing();
        } else {
            finish();
        }
    }

    /** Tela cheia igual à do jogo/launcher, para a fração de tela bater. */
    private void applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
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
        controller.setSystemBarsBehavior(WindowInsetsControllerCompat
                .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        controller.hide(WindowInsetsCompat.Type.systemBars());
    }

    /** Sem motor: nenhum input/pausa/volume para onde enviar. */
    private static final OcarinaTouchControls.Host NO_OP_HOST =
            new OcarinaTouchControls.Host() {
                @Override
                public void setButton(int button, boolean value) {
                }

                @Override
                public void setAxis(int axis, short value) {
                }

                @Override
                public void setCameraState(int axis, float value) {
                }

                @Override
                public void setCameraTouchActive(boolean active) {
                }

                @Override
                public void nativeMenuNavKey(int dir, boolean pressed) {
                }

                @Override
                public void onExitToLauncher() {
                }

                @Override
                public void setMasterVolumeImmediate(int percent) {
                }

                @Override
                public void setGearPanelPaused(boolean paused) {
                }

                @Override
                public void applyCVarImmediate(String cvar, double value,
                                               boolean isFloat) {
                }
            };
}
