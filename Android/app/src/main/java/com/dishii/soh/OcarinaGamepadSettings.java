package com.dishii.soh;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Configurações do controle físico, compartilhadas entre os dois caminhos:
 * Configurações do launcher (seção Controles) e o mini-painel do jogo
 * (engrenagem / Start+Select). Mesma tela, mesma persistência: CVars do
 * motor em shipofharkinian.json via {@link OcarinaData} (e a pref de
 * vibração em SharedPreferences).
 *
 * Só opções reais do motor, verificadas no código:
 * - Sensibilidade/zona morta dos analógicos: CVars
 *   gSettings.Controllers.Port1.{Left,Right}Stick.{Sensitivity,Deadzone}Percentage
 *   (lidas pelo ControllerStick; no jogo, aplicadas na hora via Applier).
 * - Inverter câmera: gSettings.FreeLook.Invert{X,Y}Axis. O arrastar touch
 *   compensa no overlay para não mudar junto (ver OcarinaTouchControls).
 * - Mirar com o analógico direito: gSettings.Controls.RightStickAim
 *   (ligado por padrão no Ocarina Mobile; desligado, a mira em 1ª pessoa
 *   volta a ser só no analógico esquerdo).
 * - Inverter mira: gSettings.Controls.InvertAiming{X,Y}Axis.
 * - Sensibilidade da mira: gSettings.FirstPersonCameraSensitivity.X/Y.
 *
 * O mapeamento de botões em si é fixo (garantido no lado nativo, patch
 * OCARINA_GAMEPAD) e aparece aqui só como resumo, sem remapeamento falso.
 */
public final class OcarinaGamepadSettings {

    /** Aplica a mudança no motor aberto (mini-painel); no launcher é no-op. */
    public interface Applier {
        void applyInt(String cvar, int value);

        void applyFloat(String cvar, float value);
    }

    public static final Applier NO_OP = new Applier() {
        @Override
        public void applyInt(String cvar, int value) {
        }

        @Override
        public void applyFloat(String cvar, float value) {
        }
    };

    // Mesma paleta do launcher/mini-painel (vidro verde/dourado).
    private static final int COLOR_TEXT = Color.rgb(248, 246, 238);
    private static final int COLOR_MUTED = Color.rgb(190, 205, 198);
    private static final int COLOR_GOLD = Color.rgb(232, 196, 106);
    private static final int COLOR_GOLD_SOFT = Color.rgb(246, 226, 170);

    private OcarinaGamepadSettings() {
    }

    /** Destaque visível de foco (navegação com D-pad no mini-painel). */
    static void addFocusHighlight(Context context, View view) {
        view.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                GradientDrawable ring = new GradientDrawable();
                ring.setShape(GradientDrawable.RECTANGLE);
                ring.setCornerRadius(dp(context, 12));
                ring.setColor(Color.argb(40, 232, 196, 106));
                ring.setStroke(Math.max(1, Math.round(dp(context, 2))),
                        COLOR_GOLD);
                v.setForeground(ring);
            } else {
                v.setForeground(null);
            }
        });
    }

    /**
     * No launcher, segue a escala adaptativa da tela (mesma das
     * Configurações, para o cartão do controle físico não ficar maior
     * que o resto); no mini-painel do jogo, tamanho de projeto, como
     * aprovado.
     */
    private static float uiScale(Context context) {
        return context instanceof LauncherActivity
                ? LauncherActivity.uiScaleFor(context) : 1f;
    }

    private static float dp(Context context, float value) {
        return value * context.getResources().getDisplayMetrics().density
                * uiScale(context);
    }

    private static TextView text(Context context, String value, float sizeSp,
                                 int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextColor(color);
        view.setTextSize(sizeSp * uiScale(context));
        if (bold) {
            view.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        }
        return view;
    }

    private static void spacer(Context context, LinearLayout parent, int heightDp) {
        android.view.View view = new android.view.View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.round(dp(context, heightDp))));
        parent.addView(view);
    }

    /** Slider ligado a uma CVar inteira, com faixa e padrão do motor. */
    private static void addIntSlider(Context context, LinearLayout parent,
                                     Applier applier, String title,
                                     String subtitle, String cvar,
                                     int defaultValue, int min, int max) {
        int current = Math.max(min, Math.min(max,
                OcarinaData.getCVarInt(context, cvar, defaultValue)));
        TextView label = text(context, title + ": " + current + "%", 14,
                COLOR_TEXT, true);
        parent.addView(label);
        if (subtitle != null && !subtitle.isEmpty()) {
            parent.addView(text(context, subtitle, 12, COLOR_MUTED, false));
        }
        SeekBar seek = new SeekBar(context);
        seek.setProgressTintList(ColorStateList.valueOf(COLOR_GOLD));
        seek.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
        seek.setMax(max - min);
        seek.setProgress(current - min);
        seek.setFocusable(true);
        addFocusHighlight(context, seek);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress,
                                          boolean fromUser) {
                label.setText(title + ": " + (progress + min) + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int value = seekBar.getProgress() + min;
                OcarinaData.setCVarInt(context, cvar, value);
                applier.applyInt(cvar, value);
            }
        });
        parent.addView(seek);
        spacer(context, parent, 6);
    }

    /** Interruptor ligado a uma CVar inteira 0/1, com padrão do motor. */
    private static void addSwitch(Context context, LinearLayout parent,
                                  Applier applier, String title,
                                  String subtitle, String cvar,
                                  int defaultValue) {
        boolean checked = OcarinaData.getCVarInt(context, cvar, defaultValue) != 0;
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(text(context, title, 14, COLOR_TEXT, true));
        if (subtitle != null && !subtitle.isEmpty()) {
            texts.addView(text(context, subtitle, 12, COLOR_MUTED, false));
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(context);
        toggle.setChecked(checked);
        toggle.setFocusable(true);
        addFocusHighlight(context, toggle);
        toggle.setOnCheckedChangeListener((buttonView, isChecked) -> {
            OcarinaData.setCVarInt(context, cvar, isChecked ? 1 : 0);
            applier.applyInt(cvar, isChecked ? 1 : 0);
        });
        row.addView(toggle);
        parent.addView(row);
        spacer(context, parent, 6);
    }

    /**
     * Monta as configurações do controle físico dentro de {@code parent}.
     *
     * @param inGame true no mini-painel do jogo (mudanças valem na hora via
     *               {@code applier}); false no launcher (valem na próxima
     *               abertura, como o resto das Configurações).
     */
    public static void build(Context context, LinearLayout parent,
                             Applier applier, boolean inGame) {
        parent.addView(text(context, "Controle físico", 16, COLOR_GOLD, true));
        parent.addView(text(context,
                "Analógico esquerdo move, analógico direito é só câmera. "
                        + "D-pad usa os itens (cima = Navi/ocarina). "
                        + "L3/R3 travam a mira, LT mira, RT escudo, LB mapa. "
                        + "X é a espada (igual ao B) e Y é a ação (igual ao A); "
                        + "segurar B ou X acelera os diálogos, se a opção estiver "
                        + "ligada na Jogabilidade. Start pausa; Start+Select abre "
                        + "estas configurações no jogo.",
                12, COLOR_MUTED, false));
        spacer(context, parent, 8);

        addIntSlider(context, parent, applier,
                "Sensibilidade da câmera (analógico direito)",
                "Quão rápido a câmera gira com o analógico direito",
                "gSettings.Controllers.Port1.RightStick.SensitivityPercentage",
                100, 25, 200);
        addIntSlider(context, parent, applier,
                "Zona morta do analógico direito",
                "Folga no centro antes de a câmera começar a girar",
                "gSettings.Controllers.Port1.RightStick.DeadzonePercentage",
                20, 0, 50);
        addSwitch(context, parent, applier,
                "Inverter câmera vertical (Y)",
                "Empurrar o analógico direito para cima olha para baixo",
                "gSettings.FreeLook.InvertYAxis", 0);
        addSwitch(context, parent, applier,
                "Inverter câmera horizontal (X)",
                "Empurrar o analógico direito para a esquerda gira para a direita",
                "gSettings.FreeLook.InvertXAxis", 0);

        addIntSlider(context, parent, applier,
                "Sensibilidade do analógico esquerdo",
                "Resposta do movimento do Link",
                "gSettings.Controllers.Port1.LeftStick.SensitivityPercentage",
                100, 25, 200);
        addIntSlider(context, parent, applier,
                "Zona morta do analógico esquerdo",
                "Folga no centro antes de o Link começar a andar",
                "gSettings.Controllers.Port1.LeftStick.DeadzonePercentage",
                20, 0, 50);

        addSwitch(context, parent, applier,
                "Mirar com o analógico direito",
                "Arco, gancho e 1ª pessoa miram no analógico direito "
                        + "(desligado: mira só no esquerdo)",
                "gSettings.Controls.RightStickAim", 1);
        // Sensibilidade da mira: uma só, gravada nos dois eixos do motor.
        int aimPercent = Math.max(25, Math.min(200, Math.round(
                OcarinaData.getCVarFloat(context,
                        "gSettings.FirstPersonCameraSensitivity.X", 1.0f) * 100f)));
        TextView aimLabel = text(context,
                "Sensibilidade da mira: " + aimPercent + "%", 14, COLOR_TEXT, true);
        parent.addView(aimLabel);
        SeekBar aimSeek = new SeekBar(context);
        aimSeek.setProgressTintList(ColorStateList.valueOf(COLOR_GOLD));
        aimSeek.setThumbTintList(ColorStateList.valueOf(COLOR_GOLD_SOFT));
        aimSeek.setMax(200 - 25);
        aimSeek.setProgress(aimPercent - 25);
        aimSeek.setFocusable(true);
        addFocusHighlight(context, aimSeek);
        aimSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress,
                                          boolean fromUser) {
                aimLabel.setText("Sensibilidade da mira: " + (progress + 25) + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                float value = (seekBar.getProgress() + 25) / 100f;
                OcarinaData.setCVarInt(context,
                        "gSettings.FirstPersonCameraSensitivity.Enabled", 1);
                applier.applyInt(
                        "gSettings.FirstPersonCameraSensitivity.Enabled", 1);
                OcarinaData.setCVarFloat(context,
                        "gSettings.FirstPersonCameraSensitivity.X", value);
                OcarinaData.setCVarFloat(context,
                        "gSettings.FirstPersonCameraSensitivity.Y", value);
                applier.applyFloat("gSettings.FirstPersonCameraSensitivity.X", value);
                applier.applyFloat("gSettings.FirstPersonCameraSensitivity.Y", value);
            }
        });
        parent.addView(aimSeek);
        spacer(context, parent, 6);
        addSwitch(context, parent, applier,
                "Inverter mira vertical (Y)",
                "Na mira em 1ª pessoa, empurrar para cima olha para baixo",
                "gSettings.Controls.InvertAimingYAxis", 0);
        addSwitch(context, parent, applier,
                "Inverter mira horizontal (X)", "",
                "gSettings.Controls.InvertAimingXAxis", 0);

        // Vibração: pref do app, checada no startRumble da MainActivity.
        SharedPreferences prefs = OcarinaData.prefs(context);
        LinearLayout rumbleRow = new LinearLayout(context);
        rumbleRow.setOrientation(LinearLayout.HORIZONTAL);
        rumbleRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout rumbleTexts = new LinearLayout(context);
        rumbleTexts.setOrientation(LinearLayout.VERTICAL);
        rumbleTexts.addView(text(context, "Vibração do controle", 14,
                COLOR_TEXT, true));
        rumbleTexts.addView(text(context,
                "O controle vibra nos impactos (se ele tiver vibração)",
                12, COLOR_MUTED, false));
        rumbleRow.addView(rumbleTexts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Switch rumble = new Switch(context);
        rumble.setChecked(prefs.getBoolean(OcarinaData.PREF_GAMEPAD_RUMBLE, true));
        rumble.setFocusable(true);
        addFocusHighlight(context, rumble);
        rumble.setOnCheckedChangeListener((buttonView, isChecked) ->
                prefs.edit().putBoolean(OcarinaData.PREF_GAMEPAD_RUMBLE, isChecked)
                        .apply());
        rumbleRow.addView(rumble);
        parent.addView(rumbleRow);
        spacer(context, parent, 4);

        parent.addView(text(context, inGame
                        ? "As mudanças valem na hora."
                        : "Vale na próxima abertura do jogo.",
                12, COLOR_MUTED, false));
    }
}
