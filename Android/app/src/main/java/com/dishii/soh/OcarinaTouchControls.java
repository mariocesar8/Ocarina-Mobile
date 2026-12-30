package com.dishii.soh;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Controles touchscreen "Essencial Hyrule" do Ocarina Mobile.
 *
 * Overlay 100% programático (sem XML): substitui o antigo
 * touchcontrol_overlay, que fingia ser um controle de Xbox (X/Y/R mortos,
 * D-pad, Back na tela). Aqui só existem as funções reais do jogo:
 *
 *   Espada  = BUTTON_B (1)          Ação    = BUTTON_A (0), só o "A" (brilho dourado se há ação)
 *   Mira Z  = AXIS_LT (-4)          Escudo  = AXIS_RT (-5)
 *   Item ◀  = BUTTON_X (2)  C-left  Item ▼  = BUTTON_Y (3)   C-down
 *   Item ▶  = BUTTON_RB (10) C-right Ocarina = BUTTON_GUIDE (5) C-up
 *   Mapa    = BUTTON_LB (9) L       Pausa   = BUTTON_START (6)
 *
 * Os índices são do joystick virtual SDL (attachController); os mapeamentos
 * para os botões do N64 são garantidos no lado nativo. Valores negativos
 * (AXIS_LT/AXIS_RT) seguem a convenção antiga do overlay XML: vão por
 * setButton(códigoNegativo, pressionado) e o nativo escreve o eixo SDL.
 * Ação/Espada também injetam nativeMenuNavKey (dir 4/5), como antes, para
 * navegar nos menus. Não há botão Back na tela: o Back físico continua.
 *
 * Gestos:
 * - Analógico esquerdo em 3 modos (flutuante/fixo/invisível), área esquerda
 *   configurável, raio de 51dp e deadzone de 8%.
 * - Arrastar fora dos botões e fora da área do analógico = câmera livre:
 *   deltas relativos por evento via setCameraState, com
 *   setCameraTouchActive durante o arrastar. Vale igual mirando em 1ª
 *   pessoa. O toque de câmera NUNCA usa AXIS_RX/RY nem dispara item
 *   (setItemButtonPulse/Held): itens só saem dos botões de item.
 * - Mira: toque curto alterna (toggle, fica acesa); segurar por mais de
 *   300ms é "segurar para mirar" (soltar desliga). Escudo é segurar.
 *
 * Personalização: temas Zelda/N64, layout arrastável no modo edição,
 * tamanho geral e por botão, opacidade. A gameplay é limpa: NÃO há botão
 * de ocultar nem de editar na tela — edição só pelas Configurações do
 * launcher ou pela engrenagem ⚙ (mini-painel: áudio, editar controles,
 * voltar ao menu), e ocultar é opção nas Configurações (Mostrar /
 * Automático com gamepad / Ocultar). Tudo em
 * SharedPreferences (constantes em {@link OcarinaData}); o layout customizado
 * é JSON {id:[xFrac,yFrac,scale]} com centros em fração da tela.
 *
 * Todo o toque é tratado aqui (multitouch por pointerId): os botões são
 * apenas visuais (não clicáveis), exceto a barra do modo edição.
 */
public class OcarinaTouchControls extends FrameLayout {

    private static final String TAG = "OcarinaMobile";

    /** Ponte para os métodos nativos da MainActivity. */
    public interface Host {
        void setButton(int button, boolean value);

        void setAxis(int axis, short value);

        void setCameraState(int axis, float value);

        void setCameraTouchActive(boolean active);

        void nativeMenuNavKey(int dir, boolean pressed);

        /** Voltar ao menu (launcher), já confirmado pelo usuário. */
        void onExitToLauncher();

        /** Volume principal imediato no motor (slider do mini-painel). */
        void setMasterVolumeImmediate(int percent);

        /** Pausa/retoma o jogo (mini-painel da engrenagem aberto/fechado). */
        void setGearPanelPaused(boolean paused);
    }

    // Tipos de botão.
    private static final int KIND_BUTTON = 0;   // press/release direto
    private static final int KIND_MIRA = 1;     // toggle / segurar
    private static final int KIND_GEAR = 2;     // abre o mini-painel ⚙

    // Papéis de um dedo (pointer) em andamento.
    private static final int ROLE_BUTTON = 0;
    private static final int ROLE_STICK = 1;
    private static final int ROLE_CAMERA = 2;
    private static final int ROLE_EDIT_DRAG = 3;
    private static final int ROLE_SWALLOW = 4;

    private static final long MIRA_HOLD_MS = 300;
    private static final float STICK_RADIUS_DP = 51f;
    private static final float STICK_DEADZONE = 0.08f;
    private static final String STICK_ID = "stick";

    // DO_ACTION_* padrão do motor; diferente disso = há ação contextual
    // e o botão A ganha só o brilho dourado, sem texto (pedido do César).
    private static final int ACTION_LABEL_DEFAULT = 10;

    private static final class Def {
        final String id;
        // Nome só para acessibilidade/editor; na gameplay nenhum botão
        // mostra texto, só o símbolo desenhado (pedido do César).
        final String label;
        final float defX;
        final float defY;
        final float sizeDp;
        final int kind;
        final int code;    // BUTTON_* ou AXIS_* negativo (gatilho)
        final int navDir;  // nativeMenuNavKey, -1 = nenhum

        Def(String id, String label, float defX, float defY,
            float sizeDp, int kind, int code, int navDir) {
            this.id = id;
            this.label = label;
            this.defX = defX;
            this.defY = defY;
            this.sizeDp = sizeDp;
            this.kind = kind;
            this.code = code;
            this.navDir = navDir;
        }
    }

    // Layout padrão: centros em fração da tela (landscape), tamanhos em dp.
    // Sem texto na gameplay: cada botão é só o símbolo desenhado por
    // código (ver BtnView.onDraw). A ocarina fica EM CIMA do escudo e a
    // engrenagem tem tamanho normal de botão (46dp, igual a mapa/pausa).
    private static final Def[] DEFS = {
            new Def("sword", "Espada", 0.905f, 0.74f, 78, KIND_BUTTON,
                    ControllerButtons.BUTTON_B, 5),
            new Def("action", "Ação", 0.79f, 0.815f, 74, KIND_BUTTON,
                    ControllerButtons.BUTTON_A, 4),
            new Def("mira", "Mira", 0.79f, 0.60f, 58, KIND_MIRA,
                    ControllerButtons.AXIS_LT, -1),
            new Def("shield", "Escudo", 0.91f, 0.52f, 58, KIND_BUTTON,
                    ControllerButtons.AXIS_RT, -1),
            new Def("itemL", "Item", 0.685f, 0.68f, 52, KIND_BUTTON,
                    ControllerButtons.BUTTON_X, -1),
            new Def("itemD", "Item", 0.705f, 0.51f, 52, KIND_BUTTON,
                    ControllerButtons.BUTTON_Y, -1),
            new Def("itemR", "Item", 0.795f, 0.415f, 52, KIND_BUTTON,
                    ControllerButtons.BUTTON_RB, -1),
            new Def("ocarina", "Ocarina", 0.91f, 0.365f, 46, KIND_BUTTON,
                    ControllerButtons.BUTTON_GUIDE, -1),
            new Def("mapa", "Mapa", 0.515f, 0.085f, 46, KIND_BUTTON,
                    ControllerButtons.BUTTON_LB, -1),
            new Def("pausa", "Pausa", 0.59f, 0.085f, 46, KIND_BUTTON,
                    ControllerButtons.BUTTON_START, -1),
            new Def("gear", "Configurações", 0.665f, 0.085f, 46, KIND_GEAR,
                    -1, -1),
    };
    private static final float STICK_DEF_X = 0.13f;
    private static final float STICK_DEF_Y = 0.72f;

    /**
     * Botão visual: círculo de vidro com SÍMBOLO desenhado por código
     * (Canvas/vetor, sem glifo de fonte nem emoji) e nenhum texto na
     * gameplay, a pedido do César — inclusive o botão de ação, que
     * mostra só o "A" grandinho centralizado. Não é clicável.
     */
    private final class BtnView extends View {
        final Def def;
        float xFrac;
        float yFrac;
        float scale = 1f;
        boolean pressed;
        boolean active; // mira ligada (toggle)
        int iconColor = Color.WHITE;
        int accentColor = Color.rgb(232, 196, 106);
        // Cor escura do fundo do botão, para detalhes sobre o ícone
        // claro (furos da ocarina, emblema do escudo, furo da engrenagem).
        int detailColor = Color.rgb(10, 38, 34);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        BtnView(Context context, Def def) {
            super(context);
            this.def = def;
            this.xFrac = def.defX;
            this.yFrac = def.defY;
            setClickable(false);
            setFocusable(false);
        }

        float sizePx() {
            return dp(def.sizeDp) * globalScale * scale;
        }

        float centerXPx() {
            return xFrac * getWidthOfOverlay();
        }

        float centerYPx() {
            return yFrac * getHeightOfOverlay();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) / 2f;
            switch (def.id) {
                case "sword":
                    drawSword(canvas, cx, cy, r);
                    break;
                case "action":
                    drawAction(canvas, cx, cy, r);
                    break;
                case "mira":
                    drawCrosshair(canvas, cx, cy, r);
                    break;
                case "shield":
                    drawShield(canvas, cx, cy, r);
                    break;
                case "itemL":
                    drawCArrow(canvas, cx, cy, r, -1, 0);
                    break;
                case "itemD":
                    drawCArrow(canvas, cx, cy, r, 0, 1);
                    break;
                case "itemR":
                    drawCArrow(canvas, cx, cy, r, 1, 0);
                    break;
                case "ocarina":
                    drawOcarina(canvas, cx, cy, r);
                    break;
                case "mapa":
                    drawMap(canvas, cx, cy, r);
                    break;
                case "pausa":
                    drawPause(canvas, cx, cy, r);
                    break;
                case "gear":
                    drawGear(canvas, cx, cy, r);
                    break;
                default:
                    break;
            }
        }

        private Paint fill(int color) {
            paint.reset();
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            return paint;
        }

        private Paint stroke(int color, float width) {
            paint.reset();
            paint.setAntiAlias(true);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(width);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
            return paint;
        }

        /** Espada diagonal: lâmina, sulco, guarda, cabo e pomo. */
        private void drawSword(Canvas canvas, float cx, float cy, float r) {
            canvas.save();
            canvas.rotate(38f, cx, cy);
            // Lâmina
            path.reset();
            path.moveTo(cx, cy - r * 0.78f);
            path.lineTo(cx + r * 0.13f, cy - r * 0.52f);
            path.lineTo(cx + r * 0.10f, cy + r * 0.18f);
            path.lineTo(cx - r * 0.10f, cy + r * 0.18f);
            path.lineTo(cx - r * 0.13f, cy - r * 0.52f);
            path.close();
            canvas.drawPath(path, fill(iconColor));
            // Sulco central
            canvas.drawLine(cx, cy - r * 0.60f, cx, cy + r * 0.12f,
                    stroke(accentColor, r * 0.045f));
            // Guarda
            canvas.drawRoundRect(new RectF(cx - r * 0.34f, cy + r * 0.18f,
                    cx + r * 0.34f, cy + r * 0.32f), r * 0.07f, r * 0.07f,
                    fill(accentColor));
            // Cabo e pomo
            canvas.drawRoundRect(new RectF(cx - r * 0.075f, cy + r * 0.32f,
                    cx + r * 0.075f, cy + r * 0.62f), r * 0.06f, r * 0.06f,
                    fill(iconColor));
            canvas.drawCircle(cx, cy + r * 0.70f, r * 0.11f, fill(accentColor));
            canvas.restore();
        }

        /** Só o "A" grandinho, centralizado; sem texto contextual. */
        private void drawAction(Canvas canvas, float cx, float cy, float r) {
            paint.reset();
            paint.setAntiAlias(true);
            paint.setColor(iconColor);
            paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(r * 1.15f);
            Paint.FontMetrics fm = paint.getFontMetrics();
            float baseline = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText("A", cx, baseline, paint);
        }

        /** Mira: retícula com anéis, traços e ponto central. */
        private void drawCrosshair(Canvas canvas, float cx, float cy, float r) {
            canvas.drawCircle(cx, cy, r * 0.52f, stroke(iconColor, r * 0.09f));
            canvas.drawCircle(cx, cy, r * 0.26f, stroke(accentColor, r * 0.06f));
            float inner = r * 0.60f;
            float outer = r * 0.80f;
            Paint tick = stroke(iconColor, r * 0.10f);
            canvas.drawLine(cx, cy - outer, cx, cy - inner, tick);
            canvas.drawLine(cx, cy + inner, cx, cy + outer, tick);
            canvas.drawLine(cx - outer, cy, cx - inner, cy, tick);
            canvas.drawLine(cx + inner, cy, cx + outer, cy, tick);
            canvas.drawCircle(cx, cy, r * 0.09f, fill(iconColor));
        }

        /** Escudo bonitinho: formato clássico, borda dupla e emblema. */
        private void drawShield(Canvas canvas, float cx, float cy, float r) {
            path.reset();
            path.moveTo(cx - r * 0.52f, cy - r * 0.58f);
            path.lineTo(cx + r * 0.52f, cy - r * 0.58f);
            path.lineTo(cx + r * 0.52f, cy - r * 0.05f);
            path.cubicTo(cx + r * 0.52f, cy + r * 0.38f,
                    cx + r * 0.28f, cy + r * 0.62f, cx, cy + r * 0.78f);
            path.cubicTo(cx - r * 0.28f, cy + r * 0.62f,
                    cx - r * 0.52f, cy + r * 0.38f, cx - r * 0.52f, cy - r * 0.05f);
            path.close();
            canvas.drawPath(path, fill(iconColor));
            // Borda interna
            canvas.save();
            canvas.scale(0.80f, 0.80f, cx, cy);
            canvas.drawPath(path, stroke(accentColor, r * 0.07f));
            canvas.restore();
            // Emblema geométrico: três triângulos
            float t = r * 0.20f;
            drawTriangle(canvas, cx, cy - r * 0.34f, t, detailColor);
            drawTriangle(canvas, cx - t * 0.55f, cy - r * 0.34f + t * 0.92f, t,
                    detailColor);
            drawTriangle(canvas, cx + t * 0.55f, cy - r * 0.34f + t * 0.92f, t,
                    detailColor);
        }

        private void drawTriangle(Canvas canvas, float cx, float topY,
                                  float size, int color) {
            path.reset();
            path.moveTo(cx, topY);
            path.lineTo(cx + size * 0.55f, topY + size);
            path.lineTo(cx - size * 0.55f, topY + size);
            path.close();
            canvas.drawPath(path, fill(color));
        }

        /**
         * Botão C de item: só a setinha do Nintendo 64 (◀ ▼ ▶),
         * grande e centralizada, como nos botões C originais. Escura
         * sobre o botão amarelo no tema N64, dourada no tema Zelda.
         */
        private void drawCArrow(Canvas canvas, float cx, float cy, float r,
                                int dirX, int dirY) {
            float s = r * 0.52f;
            path.reset();
            if (dirX != 0) {
                path.moveTo(cx + dirX * s, cy);
                path.lineTo(cx - dirX * s * 0.75f, cy - s);
                path.lineTo(cx - dirX * s * 0.75f, cy + s);
            } else {
                path.moveTo(cx, cy + dirY * s);
                path.lineTo(cx - s, cy - dirY * s * 0.75f);
                path.lineTo(cx + s, cy - dirY * s * 0.75f);
            }
            path.close();
            int arrowColor = theme == OcarinaData.CONTROLS_THEME_N64
                    ? iconColor : accentColor;
            canvas.drawPath(path, fill(arrowColor));
        }

        /**
         * Ocarinazinha pela referência do César (desenho próprio
         * simplificado): corpo alongado em gota diagonal com a ponta
         * para cima-direita e a base arredondada embaixo-esquerda,
         * bocal cônico à esquerda com faixa na base e emblema
         * triangular, 6 furos de tamanhos variados. Tudo proporcional
         * a r, sem detalhe fino: legível em botão pequeno e em
         * qualquer tamanho que o usuário escolher na edição.
         */
        private void drawOcarina(Canvas canvas, float cx, float cy, float r) {
            canvas.save();
            canvas.scale(0.92f, 0.92f, cx, cy);
            // Corpo em gota diagonal
            path.reset();
            path.moveTo(cx + r * 0.80f, cy - r * 0.58f); // ponta
            path.cubicTo(cx + r * 0.35f, cy - r * 0.55f,
                    cx - r * 0.05f, cy - r * 0.30f,
                    cx - r * 0.28f, cy - r * 0.12f); // topo até a faixa
            path.cubicTo(cx - r * 0.55f, cy + r * 0.25f,
                    cx - r * 0.62f, cy + r * 0.62f,
                    cx - r * 0.30f, cy + r * 0.78f); // base arredondada
            path.cubicTo(cx + r * 0.05f, cy + r * 0.88f,
                    cx + r * 0.55f, cy + r * 0.25f,
                    cx + r * 0.80f, cy - r * 0.58f); // barriga até a ponta
            path.close();
            canvas.drawPath(path, fill(iconColor));
            canvas.drawPath(path, stroke(accentColor, r * 0.055f));
            // Bocal cônico à esquerda, por cima da base do corpo
            path.reset();
            path.moveTo(cx - r * 0.28f, cy - r * 0.12f);
            path.lineTo(cx - r * 0.66f, cy - r * 0.58f);
            path.quadTo(cx - r * 0.82f, cy - r * 0.72f,
                    cx - r * 0.80f, cy - r * 0.50f);
            path.lineTo(cx - r * 0.52f, cy + r * 0.28f);
            path.close();
            canvas.drawPath(path, fill(iconColor));
            canvas.drawPath(path, stroke(accentColor, r * 0.055f));
            // Faixa na base do bocal, com emblema triangular
            path.reset();
            path.moveTo(cx - r * 0.40f, cy - r * 0.28f);
            path.lineTo(cx - r * 0.14f, cy - r * 0.20f);
            path.lineTo(cx - r * 0.34f, cy + r * 0.34f);
            path.lineTo(cx - r * 0.58f, cy + r * 0.16f);
            path.close();
            canvas.drawPath(path, fill(accentColor));
            drawTriangle(canvas, cx - r * 0.36f, cy - r * 0.10f,
                    r * 0.20f, detailColor);
            // Furos: fileira de cima e fileira de baixo, como na referência
            float[][] holes = {
                    {0.08f, -0.18f, 0.105f}, {0.34f, -0.32f, 0.090f},
                    {0.56f, -0.42f, 0.070f}, {-0.28f, 0.38f, 0.110f},
                    {-0.02f, 0.30f, 0.100f}, {0.05f, 0.58f, 0.085f},
            };
            for (float[] hole : holes) {
                canvas.drawCircle(cx + hole[0] * r, cy + hole[1] * r,
                        hole[2] * r, fill(detailColor));
            }
            canvas.restore();
        }

        /** Mapa dobrado com rota tracejada e pino. */
        private void drawMap(Canvas canvas, float cx, float cy, float r) {
            float w = r * 0.62f;
            float h = r * 0.50f;
            float skew = r * 0.14f;
            // Três painéis do mapa dobrado
            float[] xs = {cx - w, cx - w / 3f, cx + w / 3f, cx + w};
            float[] tops = {cy - h + skew, cy - h, cy - h + skew, cy - h};
            for (int i = 0; i < 3; i++) {
                path.reset();
                path.moveTo(xs[i], tops[i]);
                path.lineTo(xs[i + 1], tops[i + 1]);
                path.lineTo(xs[i + 1], tops[i + 1] + h * 2f);
                path.lineTo(xs[i], tops[i] + h * 2f);
                path.close();
                canvas.drawPath(path, i == 1 ? fill(iconColor)
                        : stroke(iconColor, r * 0.07f));
            }
            // Rota
            Paint route = stroke(accentColor, r * 0.07f);
            canvas.drawLine(cx - w * 0.72f, cy + h * 0.55f,
                    cx - w * 0.25f, cy + h * 0.10f, route);
            canvas.drawLine(cx - w * 0.25f, cy + h * 0.10f,
                    cx + w * 0.30f, cy + h * 0.38f, route);
            canvas.drawCircle(cx - w * 0.72f, cy + h * 0.55f, r * 0.07f,
                    fill(accentColor));
            // Pino
            float px = cx + w * 0.42f;
            float py = cy - h * 0.28f;
            path.reset();
            path.moveTo(px, py + r * 0.34f);
            path.cubicTo(px - r * 0.20f, py + r * 0.08f,
                    px - r * 0.18f, py - r * 0.22f, px, py - r * 0.22f);
            path.cubicTo(px + r * 0.18f, py - r * 0.22f,
                    px + r * 0.20f, py + r * 0.08f, px, py + r * 0.34f);
            path.close();
            canvas.drawPath(path, fill(accentColor));
            canvas.drawCircle(px, py - r * 0.02f, r * 0.075f, fill(iconColor));
        }

        /** Pausa: só as duas barrinhas. */
        private void drawPause(Canvas canvas, float cx, float cy, float r) {
            canvas.drawRoundRect(new RectF(cx - r * 0.38f, cy - r * 0.52f,
                    cx - r * 0.10f, cy + r * 0.52f), r * 0.10f, r * 0.10f,
                    fill(iconColor));
            canvas.drawRoundRect(new RectF(cx + r * 0.10f, cy - r * 0.52f,
                    cx + r * 0.38f, cy + r * 0.52f), r * 0.10f, r * 0.10f,
                    fill(iconColor));
        }

        /** Engrenagem desenhada: 8 dentes, anel e furo central. */
        private void drawGear(Canvas canvas, float cx, float cy, float r) {
            canvas.save();
            for (int i = 0; i < 8; i++) {
                canvas.save();
                canvas.rotate(i * 45f, cx, cy);
                canvas.drawRoundRect(new RectF(cx - r * 0.13f, cy - r * 0.74f,
                        cx + r * 0.13f, cy - r * 0.44f), r * 0.05f, r * 0.05f,
                        fill(iconColor));
                canvas.restore();
            }
            canvas.restore();
            canvas.drawCircle(cx, cy, r * 0.50f, fill(iconColor));
            // Furo: anel na cor de destaque por dentro
            canvas.drawCircle(cx, cy, r * 0.24f, stroke(detailColor, r * 0.10f));
        }
    }

    private static final class Pointer {
        int role;
        String id;
        float lastX;
        float lastY;
        long downTimeMs;
    }

    private final Host host;
    private final float density;
    private final List<BtnView> buttons = new ArrayList<>();
    private final Map<String, BtnView> buttonsById = new HashMap<>();
    private final Map<Integer, Pointer> pointers = new HashMap<>();
    private final Map<String, Integer> pressCounts = new HashMap<>();

    private FrameLayout stickView;
    private View stickKnob;
    private float stickXFrac = STICK_DEF_X;
    private float stickYFrac = STICK_DEF_Y;
    private float stickScale = 1f;

    // Preferências (recarregadas em refreshFromPrefs).
    private int theme = OcarinaData.CONTROLS_THEME_ZELDA;
    private float globalScale = 1f;
    private float opacity = 0.9f;
    private int stickMode = OcarinaData.STICK_MODE_FLOATING;
    private float stickAreaFrac = 0.44f;
    private int cameraSensitivity = 100;
    private boolean cameraInvertY = false;

    // Estado.
    private int visibilityMode = OcarinaData.CONTROLS_VISIBILITY_AUTO;
    private boolean gamepadConnected;
    private boolean menuVisible;
    private boolean gearPanelOpen;
    private boolean aiming; // 1ª pessoa: apenas informativo (gesto igual)
    private boolean editMode;
    private String selectedId;
    private int actionLabel = ACTION_LABEL_DEFAULT;

    private int stickPointerId = MotionEvent.INVALID_POINTER_ID;
    private float stickOriginX;
    private float stickOriginY;
    private float knobOffsetX;
    private float knobOffsetY;
    private int cameraPointerId = MotionEvent.INVALID_POINTER_ID;

    private boolean miraActive;
    private boolean miraWasActive;
    private long miraDownTimeMs;
    private int miraPointerId = MotionEvent.INVALID_POINTER_ID;

    // Barra do modo edição.
    private LinearLayout gearPanel;
    private LinearLayout gearConfirmRow;
    private TextView gearVolumeLabel;
    private SeekBar gearVolumeSeek;
    private HorizontalScrollView editBar;
    private Button editThemeButton;
    private Button editStickButton;
    private TextView editSelectedLabel;

    public OcarinaTouchControls(Context context, Host host) {
        super(context);
        this.host = host;
        this.density = context.getResources().getDisplayMetrics().density;
        setClickable(false);
        setFocusable(false);

        // Analógico (base + knob), atrás dos botões.
        stickView = new FrameLayout(context);
        stickView.setClickable(false);
        stickKnob = new View(context);
        stickKnob.setClickable(false);
        FrameLayout.LayoutParams knobParams = new FrameLayout.LayoutParams(0, 0);
        knobParams.gravity = Gravity.CENTER;
        stickView.addView(stickKnob, knobParams);
        addView(stickView, new FrameLayout.LayoutParams(0, 0));

        for (Def def : DEFS) {
            BtnView button = new BtnView(context, def);
            button.setContentDescription(def.label);
            buttons.add(button);
            buttonsById.put(def.id, button);
            addView(button, new FrameLayout.LayoutParams(0, 0));
        }

        buildEditBar(context);
        buildGearPanel(context);
        refreshFromPrefs();

        // "Editar layout no jogo" (launcher): consome a pref e já abre o
        // editor assim que o overlay tiver tamanho.
        SharedPreferences prefs = OcarinaData.prefs(context);
        if (prefs.getBoolean(OcarinaData.PREF_EDIT_ON_START, false)) {
            prefs.edit().putBoolean(OcarinaData.PREF_EDIT_ON_START, false).apply();
            post(this::enterEditMode);
        }
    }

    private float dp(float value) {
        return value * density;
    }

    private int getWidthOfOverlay() {
        return getWidth();
    }

    private int getHeightOfOverlay() {
        return getHeight();
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ---------------------------------------------------------- Preferências

    /**
     * Recarrega todas as preferências dos controles e reaplica o visual.
     * Chamado na criação e quando a MainActivity volta ao primeiro plano
     * (o usuário pode ter mudado algo no launcher).
     */
    public void refreshFromPrefs() {
        if (editMode) {
            // Não sobrescrever escolhas ainda não salvas do editor.
            return;
        }
        SharedPreferences prefs = OcarinaData.prefs(getContext());
        theme = prefs.getInt(OcarinaData.PREF_CONTROLS_THEME,
                OcarinaData.CONTROLS_THEME_ZELDA) == OcarinaData.CONTROLS_THEME_N64
                ? OcarinaData.CONTROLS_THEME_N64 : OcarinaData.CONTROLS_THEME_ZELDA;
        globalScale = clampInt(prefs.getInt(OcarinaData.PREF_CONTROLS_SCALE, 100),
                70, 130) / 100f;
        opacity = clampInt(prefs.getInt(OcarinaData.PREF_CONTROLS_OPACITY, 90),
                40, 100) / 100f;
        int newStickMode = OcarinaData.getStickMode(getContext());
        if (newStickMode != stickMode) {
            releaseStick();
        }
        stickMode = newStickMode;
        stickAreaFrac = clampInt(prefs.getInt(OcarinaData.PREF_STICK_AREA, 44),
                30, 60) / 100f;
        cameraSensitivity = clampInt(
                prefs.getInt(OcarinaData.PREF_CAMERA_SENSITIVITY, 100), 50, 200);
        cameraInvertY = prefs.getBoolean(OcarinaData.PREF_CAMERA_INVERT_Y, false);
        visibilityMode = OcarinaData.getControlsVisibilityMode(getContext());
        loadLayout(prefs);
        applyVisibility();
        layoutButtons();
        refreshAllVisuals();
    }

    private void loadLayout(SharedPreferences prefs) {
        // Começa do padrão; o JSON customizado sobrescreve o que tiver.
        for (BtnView button : buttons) {
            button.xFrac = button.def.defX;
            button.yFrac = button.def.defY;
            button.scale = 1f;
        }
        stickXFrac = STICK_DEF_X;
        stickYFrac = STICK_DEF_Y;
        stickScale = 1f;

        String json = prefs.getString(OcarinaData.PREF_LAYOUT_V1, null);
        if (json == null || json.isEmpty()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(json);
            for (BtnView button : buttons) {
                float[] entry = readLayoutEntry(root, button.def.id);
                if (entry != null) {
                    button.xFrac = clamp(entry[0], 0.01f, 0.99f);
                    button.yFrac = clamp(entry[1], 0.01f, 0.99f);
                    button.scale = clamp(entry[2], 0.6f, 1.6f);
                    // Migração: a ocarina saiu do topo e foi para cima do
                    // escudo. Se o layout salvo ainda tem a posição antiga
                    // padrão (topo), reseta só ela para o novo padrão; se o
                    // usuário arrastou a ocarina para outro lugar, respeita.
                    if ("ocarina".equals(button.def.id)
                            && Math.abs(button.xFrac - 0.44f) < 0.02f
                            && Math.abs(button.yFrac - 0.085f) < 0.02f) {
                        button.xFrac = button.def.defX;
                        button.yFrac = button.def.defY;
                    }
                }
            }
            float[] stick = readLayoutEntry(root, STICK_ID);
            if (stick != null) {
                stickXFrac = clamp(stick[0], 0.01f, 0.99f);
                stickYFrac = clamp(stick[1], 0.01f, 0.99f);
                stickScale = clamp(stick[2], 0.6f, 1.6f);
            }
        } catch (Exception e) {
            Log.w(TAG, "Layout de controles inválido; usando o padrão.", e);
        }
    }

    private float[] readLayoutEntry(JSONObject root, String id) {
        JSONArray array = root.optJSONArray(id);
        if (array == null || array.length() < 3) {
            return null;
        }
        return new float[]{
                (float) array.optDouble(0, Double.NaN),
                (float) array.optDouble(1, Double.NaN),
                (float) array.optDouble(2, 1.0)};
    }

    private void saveLayout() {
        try {
            JSONObject root = new JSONObject();
            for (BtnView button : buttons) {
                root.put(button.def.id, new JSONArray()
                        .put(button.xFrac).put(button.yFrac).put(button.scale));
            }
            root.put(STICK_ID, new JSONArray()
                    .put(stickXFrac).put(stickYFrac).put(stickScale));
            OcarinaData.prefs(getContext()).edit()
                    .putString(OcarinaData.PREF_LAYOUT_V1, root.toString())
                    .putInt(OcarinaData.PREF_CONTROLS_THEME, theme)
                    .putInt(OcarinaData.PREF_STICK_MODE, stickMode)
                    .putBoolean(OcarinaData.PREF_TOUCH_LEFT_STICK_FLOATING,
                            stickMode == OcarinaData.STICK_MODE_FLOATING)
                    .putInt(OcarinaData.PREF_CONTROLS_OPACITY,
                            Math.round(opacity * 100))
                    .apply();
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível salvar o layout dos controles.", e);
        }
    }

    private void restoreDefaultLayout() {
        OcarinaData.prefs(getContext()).edit()
                .remove(OcarinaData.PREF_LAYOUT_V1).apply();
        for (BtnView button : buttons) {
            button.xFrac = button.def.defX;
            button.yFrac = button.def.defY;
            button.scale = 1f;
        }
        stickXFrac = STICK_DEF_X;
        stickYFrac = STICK_DEF_Y;
        stickScale = 1f;
        layoutButtons();
        refreshAllVisuals();
    }

    // --------------------------------------------------------------- Visual

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutButtons();
    }

    private void layoutButtons() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        for (BtnView button : buttons) {
            int size = Math.round(button.sizePx());
            FrameLayout.LayoutParams params =
                    new FrameLayout.LayoutParams(size, size);
            button.setLayoutParams(params);
            button.setX(button.xFrac * width - size / 2f);
            button.setY(button.yFrac * height - size / 2f);
            boolean uiButton = button.def.kind == KIND_GEAR;
            button.setAlpha(uiButton ? Math.max(opacity, 0.7f) : opacity);
            if (uiButton && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Engrenagem no topo: fora das zonas de gesto do
                // sistema, para o toque não virar gesto de voltar.
                button.setSystemGestureExclusionRects(Collections.singletonList(
                        new Rect(0, 0, size, size)));
            }
        }
        layoutStick();
    }

    private float stickRadiusPx() {
        return dp(STICK_RADIUS_DP) * globalScale * stickScale;
    }

    private void layoutStick() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        float radius = stickRadiusPx();
        int diameter = Math.round(radius * 2f);
        stickView.setLayoutParams(new FrameLayout.LayoutParams(diameter, diameter));
        float centerX;
        float centerY;
        if (stickMode == OcarinaData.STICK_MODE_FLOATING
                && stickPointerId != MotionEvent.INVALID_POINTER_ID && !editMode) {
            centerX = stickOriginX;
            centerY = stickOriginY;
        } else {
            centerX = stickXFrac * width;
            centerY = stickYFrac * height;
        }
        stickView.setX(centerX - radius);
        stickView.setY(centerY - radius);
        int knobSize = Math.round(dp(46) * globalScale * stickScale);
        FrameLayout.LayoutParams knobParams =
                new FrameLayout.LayoutParams(knobSize, knobSize);
        knobParams.gravity = Gravity.CENTER;
        stickKnob.setLayoutParams(knobParams);
        stickKnob.setTranslationX(knobOffsetX);
        stickKnob.setTranslationY(knobOffsetY);
        stickView.setAlpha(Math.max(opacity, 0.55f));
        refreshStickVisual();
        applyStickVisibility();
    }

    private void applyStickVisibility() {
        boolean show;
        if (!controlsShown() || menuVisible || gearPanelOpen) {
            show = false;
        } else if (editMode) {
            show = true; // fantasma arrastável, mesmo no modo invisível
        } else if (stickMode == OcarinaData.STICK_MODE_FIXED) {
            show = true;
        } else if (stickMode == OcarinaData.STICK_MODE_FLOATING) {
            show = stickPointerId != MotionEvent.INVALID_POINTER_ID;
        } else {
            show = false; // invisível: nada desenhado
        }
        stickView.setVisibility(show ? VISIBLE : INVISIBLE);
    }

    /**
     * Controles touch devem aparecer? Mostrar = sempre; Ocultar = nunca;
     * Automático = some quando um gamepad físico está conectado. No modo
     * edição sempre aparecem (o usuário pediu explicitamente para editar).
     */
    private boolean controlsShown() {
        if (editMode) {
            return true;
        }
        switch (visibilityMode) {
            case OcarinaData.CONTROLS_VISIBILITY_SHOW:
                return true;
            case OcarinaData.CONTROLS_VISIBILITY_HIDE:
                return false;
            default:
                return !gamepadConnected;
        }
    }

    private void applyVisibility() {
        // O overlay em si nunca some por completo: a engrenagem ⚙ continua
        // acessível mesmo com os controles ocultos (gamepad conectado).
        setVisibility(VISIBLE);
        boolean gameVisible = controlsShown() && !menuVisible && !gearPanelOpen;
        for (BtnView button : buttons) {
            boolean show;
            if (button.def.kind == KIND_GEAR) {
                show = !menuVisible && !editMode;
            } else {
                show = gameVisible || editMode;
            }
            button.setVisibility(show ? VISIBLE : INVISIBLE);
        }
        if (editBar != null) {
            editBar.setVisibility(editMode ? VISIBLE : GONE);
        }
        if (gearPanel != null) {
            gearPanel.setVisibility(gearPanelOpen ? VISIBLE : GONE);
        }
        applyStickVisibility();
    }

    private void refreshAllVisuals() {
        for (BtnView button : buttons) {
            refreshButtonVisual(button);
        }
        refreshStickVisual();
    }

    private void refreshStickVisual() {
        boolean n64 = theme == OcarinaData.CONTROLS_THEME_N64;
        int baseTop = n64 ? Color.argb(120, 90, 94, 102)
                : Color.argb(110, 30, 84, 66);
        int baseBottom = n64 ? Color.argb(150, 40, 42, 48)
                : Color.argb(150, 8, 34, 30);
        int stroke = n64 ? Color.argb(200, 200, 204, 212)
                : Color.argb(200, 232, 196, 106);
        boolean selected = editMode && STICK_ID.equals(selectedId);
        stickView.setBackground(glassOval(baseTop, baseBottom,
                selected ? Color.WHITE : stroke, selected ? 3f : 1.5f));
        int knobTop = n64 ? Color.argb(220, 170, 176, 188)
                : Color.argb(220, 246, 226, 170);
        int knobBottom = n64 ? Color.argb(230, 100, 106, 118)
                : Color.argb(230, 196, 158, 66);
        stickKnob.setBackground(glassOval(knobTop, knobBottom, stroke, 1.5f));
    }

    /** Círculo de vidro: gradiente translúcido, borda luminosa e fio de luz. */
    private LayerDrawable glassOval(int topColor, int bottomColor,
                                    int strokeColor, float strokeDp) {
        GradientDrawable base = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, bottomColor});
        base.setShape(GradientDrawable.OVAL);
        base.setStroke(Math.max(1, Math.round(dp(strokeDp))), strokeColor);

        GradientDrawable highlight = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(80, 255, 255, 255),
                        Color.argb(0, 255, 255, 255)});
        highlight.setShape(GradientDrawable.OVAL);

        LayerDrawable layers = new LayerDrawable(
                new android.graphics.drawable.Drawable[]{base, highlight});
        int inset = Math.max(1, Math.round(dp(3)));
        // Fio de luz: realce só na metade superior do círculo.
        layers.setLayerInset(1, inset, inset, inset, Math.round(dp(26)));
        return layers;
    }

    private static int brighten(int color, float factor) {
        int a = Color.alpha(color);
        int r = clampInt(Math.round(Color.red(color) * factor), 0, 255);
        int g = clampInt(Math.round(Color.green(color) * factor), 0, 255);
        int b = clampInt(Math.round(Color.blue(color) * factor), 0, 255);
        return Color.argb(a, r, g, b);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color),
                Color.blue(color));
    }

    /** Cores {topo, base, borda, texto} do botão no tema atual. */
    private int[] buttonColors(BtnView button) {
        String id = button.def.id;
        boolean highlightedAction = "action".equals(id)
                && actionLabel != ACTION_LABEL_DEFAULT;
        if (theme == OcarinaData.CONTROLS_THEME_N64) {
            int fill;
            int stroke = Color.argb(220, 235, 238, 245);
            int text = Color.rgb(248, 246, 238);
            switch (id) {
                case "action":
                    fill = Color.rgb(38, 84, 196); // azul
                    break;
                case "sword":
                    fill = Color.rgb(34, 160, 64); // verde
                    break;
                case "itemL":
                case "itemD":
                case "itemR":
                case "ocarina":
                    fill = Color.rgb(244, 196, 32); // amarelo C
                    text = Color.rgb(74, 54, 4);
                    break;
                case "mira":
                    fill = Color.rgb(198, 40, 40); // vermelho Z
                    stroke = Color.argb(230, 150, 154, 162); // borda cinza
                    break;
                case "pausa":
                    fill = Color.rgb(198, 40, 40);
                    break;
                case "shield":
                case "mapa":
                    fill = Color.rgb(120, 124, 130); // cinza
                    break;
                default: // engrenagem
                    fill = Color.rgb(52, 56, 62);
                    break;
            }
            if (highlightedAction) {
                // Destaque dourado também no tema N64 (ação contextual).
                fill = Color.rgb(232, 196, 106);
                stroke = Color.argb(255, 255, 240, 200);
                text = Color.rgb(74, 54, 4);
            }
            if (button.def.kind == KIND_MIRA && button.active) {
                stroke = Color.WHITE;
            }
            return new int[]{withAlpha(brighten(fill, 1.25f), 215),
                    withAlpha(brighten(fill, 0.72f), 230), stroke, text};
        }
        // Tema Zelda: vidro verde/dourado, igual ao launcher.
        int top = Color.argb(150, 38, 92, 74);
        int bottom = Color.argb(175, 10, 38, 34);
        int stroke = Color.argb(220, 232, 196, 106);
        int text = Color.rgb(248, 246, 238);
        if (highlightedAction || (button.def.kind == KIND_MIRA && button.active)) {
            // Destaque dourado: ação contextual disponível / mira ligada.
            top = Color.argb(205, 216, 172, 74);
            bottom = Color.argb(220, 140, 98, 24);
            stroke = Color.argb(255, 246, 226, 170);
            text = Color.rgb(255, 250, 235);
        }
        return new int[]{top, bottom, stroke, text};
    }

    private void refreshButtonVisual(BtnView button) {
        int[] colors = buttonColors(button);
        int top = colors[0];
        int bottom = colors[1];
        int stroke = colors[2];
        float strokeDp = 1.5f;
        if (button.pressed || button.active) {
            top = brighten(top, 1.45f);
            bottom = brighten(bottom, 1.45f);
            strokeDp = 2.5f;
        }
        if (editMode && button.def.id.equals(selectedId)) {
            stroke = Color.WHITE;
            strokeDp = 3f;
        }
        button.setBackground(glassOval(top, bottom, stroke, strokeDp));
        button.iconColor = colors[3];
        button.accentColor = stroke;
        button.detailColor = colors[1];
        button.invalidate();
        float scale = button.pressed ? 0.92f : 1f;
        button.animate().scaleX(scale).scaleY(scale).setDuration(60).start();
    }

    // ------------------------------------------------------- API pública
    // Chamadas pela MainActivity a partir dos callbacks nativos existentes.

    /**
     * Callback nativo legado "controles desligados": vira o modo de
     * visibilidade (desligado = Ocultar, ligado = Automático), sem botão
     * de ocultar na tela.
     */
    public void setControlsDisabled(boolean disabled) {
        visibilityMode = disabled ? OcarinaData.CONTROLS_VISIBILITY_HIDE
                : OcarinaData.CONTROLS_VISIBILITY_AUTO;
        OcarinaData.prefs(getContext()).edit()
                .putInt(OcarinaData.PREF_CONTROLS_VISIBILITY, visibilityMode)
                .putBoolean(OcarinaData.PREF_TOUCH_CONTROLS_DISABLED, disabled)
                .apply();
        if (!controlsShown()) {
            releaseAllInputs();
        }
        applyVisibility();
    }

    /** Gamepad físico conectado/desconectado (modo Automático). */
    public void setGamepadConnected(boolean connected) {
        if (gamepadConnected == connected) {
            return;
        }
        gamepadConnected = connected;
        if (!controlsShown()) {
            releaseAllInputs();
        }
        applyVisibility();
    }

    /** Menu interno do motor visível: botões somem e o toque passa adiante. */
    public void setMenuVisible(boolean visible) {
        menuVisible = visible;
        if (visible) {
            releaseAllInputs();
            gearPanelOpen = false;
        }
        applyVisibility();
    }

    /** Callback nativo legado do botão mostrar/ocultar: sem efeito visual. */
    public void setToggleButtonVisible(boolean visible) {
        // O botão ◐ saiu da gameplay; visibilidade é opção nas
        // Configurações. Mantido para o JNI continuar válido.
    }

    /**
     * Mira em 1ª pessoa ativa/inativa. Hoje é só informativo: o gesto de
     * câmera é o mesmo mirando ou não, e nenhum item é disparado pelo
     * arrastar. Mantido para o callback nativo continuar válido.
     */
    public void setAiming(boolean active) {
        aiming = active;
    }

    public boolean isAiming() {
        return aiming;
    }

    /** Rótulo contextual do botão de ação (DO_ACTION_* do motor). */
    public void setActionLabel(int doAction) {
        actionLabel = doAction;
        BtnView action = buttonsById.get("action");
        if (action != null) {
            action.invalidate();
            refreshButtonVisual(action);
        }
    }

    /**
     * Solta tudo: botões, mira, escudo, analógico e câmera. Usado no
     * onPause e ao ocultar/desligar os controles, para nada ficar preso
     * no motor.
     */
    public void releaseAllInputs() {
        for (BtnView button : buttons) {
            if (button.pressed) {
                button.pressed = false;
                refreshButtonVisual(button);
            }
        }
        for (Map.Entry<String, Integer> entry : pressCounts.entrySet()) {
            if (entry.getValue() > 0) {
                BtnView button = buttonsById.get(entry.getKey());
                if (button != null && button.def.kind == KIND_BUTTON) {
                    host.setButton(button.def.code, false);
                    if (button.def.navDir >= 0) {
                        host.nativeMenuNavKey(button.def.navDir, false);
                    }
                }
            }
        }
        pressCounts.clear();
        if (miraActive) {
            miraActive = false;
            host.setButton(ControllerButtons.AXIS_LT, false);
            BtnView mira = buttonsById.get("mira");
            if (mira != null) {
                mira.active = false;
                mira.pressed = false;
                refreshButtonVisual(mira);
            }
        }
        miraPointerId = MotionEvent.INVALID_POINTER_ID;
        releaseStick();
        releaseCamera();
        pointers.clear();
    }

    private void releaseStick() {
        stickPointerId = MotionEvent.INVALID_POINTER_ID;
        knobOffsetX = 0f;
        knobOffsetY = 0f;
        host.setAxis(ControllerButtons.AXIS_LX, (short) 0);
        host.setAxis(ControllerButtons.AXIS_LY, (short) 0);
        layoutStick();
    }

    private void releaseCamera() {
        if (cameraPointerId != MotionEvent.INVALID_POINTER_ID) {
            cameraPointerId = MotionEvent.INVALID_POINTER_ID;
            host.setCameraTouchActive(false);
            host.setCameraState(0, 0f);
            host.setCameraState(1, 0f);
        }
    }

    // ------------------------------------------------------------ Toque

    private BtnView hitButton(float x, float y, boolean includeUi) {
        // De trás para frente: o último desenhado fica por cima.
        for (int i = buttons.size() - 1; i >= 0; i--) {
            BtnView button = buttons.get(i);
            if (button.getVisibility() != VISIBLE) {
                continue;
            }
            boolean ui = button.def.kind == KIND_GEAR;
            if (ui && !includeUi) {
                continue;
            }
            float dx = x - button.centerXPx();
            float dy = y - button.centerYPx();
            float hitRadius = button.sizePx() / 2f * 1.12f;
            if (dx * dx + dy * dy <= hitRadius * hitRadius) {
                return button;
            }
        }
        return null;
    }

    private boolean hitStick(float x, float y) {
        float dx = x - stickXFrac * getWidth();
        float dy = y - stickYFrac * getHeight();
        float hitRadius = stickRadiusPx() * 1.12f;
        return dx * dx + dy * dy <= hitRadius * hitRadius;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (gearPanelOpen) {
            // Mini-painel aberto: os toques são dos controles do painel
            // (filhos clicáveis); o resto é engolido para nada vazar
            // para o jogo. A engrenagem continua tocável para fechar.
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                BtnView hit = hitButton(event.getX(), event.getY(), true);
                if (hit != null && hit.def.kind == KIND_GEAR) {
                    closeGearPanel();
                }
            }
            return true;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int index = event.getActionIndex();
                return onPointerDown(event.getPointerId(index),
                        event.getX(index), event.getY(index));
            }
            case MotionEvent.ACTION_MOVE: {
                boolean handled = false;
                for (int i = 0; i < event.getPointerCount(); i++) {
                    Pointer pointer = pointers.get(event.getPointerId(i));
                    if (pointer != null) {
                        onPointerMove(pointer, event.getX(i), event.getY(i));
                        handled = true;
                    }
                }
                return handled;
            }
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP: {
                int index = event.getActionIndex();
                return onPointerUp(event.getPointerId(index));
            }
            case MotionEvent.ACTION_CANCEL:
                if (editMode) {
                    pointers.clear();
                } else {
                    releaseAllInputs();
                }
                return true;
            default:
                return false;
        }
    }

    private boolean onPointerDown(int pointerId, float x, float y) {
        Pointer pointer = new Pointer();
        pointer.lastX = x;
        pointer.lastY = y;
        pointer.downTimeMs = SystemClock.uptimeMillis();

        if (editMode) {
            // No editor nenhum botão envia input ao jogo: toque seleciona,
            // arrastar move. A barra superior é clicável à parte.
            BtnView hit = hitButton(x, y, false);
            if (hit != null) {
                selectedId = hit.def.id;
                pointer.role = ROLE_EDIT_DRAG;
                pointer.id = hit.def.id;
            } else if (hitStick(x, y)) {
                selectedId = STICK_ID;
                pointer.role = ROLE_EDIT_DRAG;
                pointer.id = STICK_ID;
            } else {
                selectedId = null;
                pointer.role = ROLE_SWALLOW;
            }
            pointers.put(pointerId, pointer);
            updateEditBarLabels();
            refreshAllVisuals();
            return true;
        }

        // Controles ocultos (opção ou gamepad) ou menu aberto: só a
        // engrenagem responde; o resto do toque passa para a superfície
        // do jogo/menu abaixo.
        if (!controlsShown() || menuVisible) {
            BtnView hit = hitButton(x, y, true);
            if (hit != null && hit.def.kind == KIND_GEAR && !menuVisible) {
                haptic();
                openGearPanel();
                pointer.role = ROLE_SWALLOW;
                pointers.put(pointerId, pointer);
                return true;
            }
            return false;
        }

        BtnView hit = hitButton(x, y, true);
        if (hit != null) {
            switch (hit.def.kind) {
                case KIND_GEAR:
                    haptic();
                    openGearPanel();
                    pointer.role = ROLE_SWALLOW;
                    break;
                case KIND_MIRA:
                    if (miraPointerId == MotionEvent.INVALID_POINTER_ID) {
                        pressMira(pointerId);
                        pointer.role = ROLE_BUTTON;
                        pointer.id = hit.def.id;
                    } else {
                        pointer.role = ROLE_SWALLOW;
                    }
                    break;
                default:
                    pressButton(hit);
                    pointer.role = ROLE_BUTTON;
                    pointer.id = hit.def.id;
                    break;
            }
            pointers.put(pointerId, pointer);
            return true;
        }

        // Área esquerda = analógico (qualquer modo, inclusive invisível).
        if (x < stickAreaFrac * getWidth()
                && stickPointerId == MotionEvent.INVALID_POINTER_ID) {
            startStick(pointerId, x, y);
            pointer.role = ROLE_STICK;
            pointers.put(pointerId, pointer);
            return true;
        }

        // Fora dos botões e da área do analógico = câmera livre.
        if (cameraPointerId == MotionEvent.INVALID_POINTER_ID) {
            cameraPointerId = pointerId;
            host.setCameraTouchActive(true);
            pointer.role = ROLE_CAMERA;
            pointers.put(pointerId, pointer);
            return true;
        }

        pointer.role = ROLE_SWALLOW;
        pointers.put(pointerId, pointer);
        return true;
    }

    private void onPointerMove(Pointer pointer, float x, float y) {
        float dx = x - pointer.lastX;
        float dy = y - pointer.lastY;
        pointer.lastX = x;
        pointer.lastY = y;
        switch (pointer.role) {
            case ROLE_STICK:
                updateStick(x, y);
                break;
            case ROLE_CAMERA: {
                // Deltas relativos por evento, em dp, com sensibilidade.
                // Sem AXIS_RX/RY e sem disparar item: câmera pura, também
                // mirando em 1ª pessoa (aiming não muda o gesto).
                float factor = 2.2f * cameraSensitivity / 100f;
                float dxDp = dx / density;
                float dyDp = dy / density;
                host.setCameraState(0, dxDp * factor);
                host.setCameraState(1, (cameraInvertY ? -dyDp : dyDp) * factor);
                break;
            }
            case ROLE_EDIT_DRAG: {
                float xFrac = clamp(x / Math.max(1, getWidth()), 0.01f, 0.99f);
                float yFrac = clamp(y / Math.max(1, getHeight()), 0.01f, 0.99f);
                if (STICK_ID.equals(pointer.id)) {
                    stickXFrac = xFrac;
                    stickYFrac = yFrac;
                } else {
                    BtnView button = buttonsById.get(pointer.id);
                    if (button != null) {
                        button.xFrac = xFrac;
                        button.yFrac = yFrac;
                    }
                }
                layoutButtons();
                break;
            }
            default:
                break;
        }
    }

    private boolean onPointerUp(int pointerId) {
        Pointer pointer = pointers.remove(pointerId);
        if (pointer == null) {
            return false;
        }
        switch (pointer.role) {
            case ROLE_BUTTON: {
                BtnView button = buttonsById.get(pointer.id);
                if (button != null) {
                    if (button.def.kind == KIND_MIRA) {
                        releaseMira();
                    } else {
                        releaseButton(button);
                    }
                }
                break;
            }
            case ROLE_STICK:
                if (pointerId == stickPointerId) {
                    releaseStick();
                }
                break;
            case ROLE_CAMERA:
                if (pointerId == cameraPointerId) {
                    releaseCamera();
                }
                break;
            default:
                break;
        }
        return true;
    }

    private void haptic() {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void pressButton(BtnView button) {
        int count = pressCounts.containsKey(button.def.id)
                ? pressCounts.get(button.def.id) : 0;
        pressCounts.put(button.def.id, count + 1);
        if (count == 0) {
            host.setButton(button.def.code, true);
            if (button.def.navDir >= 0) {
                host.nativeMenuNavKey(button.def.navDir, true);
            }
            haptic();
        }
        button.pressed = true;
        refreshButtonVisual(button);
    }

    private void releaseButton(BtnView button) {
        int count = pressCounts.containsKey(button.def.id)
                ? pressCounts.get(button.def.id) : 0;
        count = Math.max(0, count - 1);
        pressCounts.put(button.def.id, count);
        if (count == 0) {
            host.setButton(button.def.code, false);
            if (button.def.navDir >= 0) {
                host.nativeMenuNavKey(button.def.navDir, false);
            }
            button.pressed = false;
            refreshButtonVisual(button);
        }
    }

    // Mira: toque curto alterna (toggle); segurar >300ms mira só enquanto
    // segura. Se já estava ligada no toggle, toque curto desliga e segurar
    // mantém ligada.
    private void pressMira(int pointerId) {
        miraPointerId = pointerId;
        miraDownTimeMs = SystemClock.uptimeMillis();
        miraWasActive = miraActive;
        BtnView mira = buttonsById.get("mira");
        if (!miraActive) {
            miraActive = true;
            host.setButton(ControllerButtons.AXIS_LT, true);
        }
        if (mira != null) {
            mira.active = true;
            mira.pressed = true;
            refreshButtonVisual(mira);
        }
        haptic();
    }

    private void releaseMira() {
        long heldMs = SystemClock.uptimeMillis() - miraDownTimeMs;
        boolean shortTap = heldMs <= MIRA_HOLD_MS;
        if ((shortTap && miraWasActive) || (!shortTap && !miraWasActive)) {
            miraActive = false;
            host.setButton(ControllerButtons.AXIS_LT, false);
        }
        miraPointerId = MotionEvent.INVALID_POINTER_ID;
        BtnView mira = buttonsById.get("mira");
        if (mira != null) {
            mira.active = miraActive;
            mira.pressed = false;
            refreshButtonVisual(mira);
        }
    }

    // ---------------------------------------------------------- Analógico

    private void startStick(int pointerId, float x, float y) {
        stickPointerId = pointerId;
        if (stickMode == OcarinaData.STICK_MODE_FIXED) {
            // Centro fixo na posição do layout.
            stickOriginX = stickXFrac * getWidth();
            stickOriginY = stickYFrac * getHeight();
        } else {
            // Flutuante e invisível: origem onde o dedo tocou.
            stickOriginX = x;
            stickOriginY = y;
        }
        knobOffsetX = 0f;
        knobOffsetY = 0f;
        layoutStick();
        updateStick(x, y);
    }

    private void updateStick(float x, float y) {
        float radius = stickRadiusPx();
        float dx = x - stickOriginX;
        float dy = y - stickOriginY;
        float distance = (float) Math.sqrt(dx * dx + dy * dy);
        if (distance > radius && distance > 0f) {
            dx *= radius / distance;
            dy *= radius / distance;
            distance = radius;
        }
        knobOffsetX = dx;
        knobOffsetY = dy;
        stickKnob.setTranslationX(dx);
        stickKnob.setTranslationY(dy);

        float magnitude = radius > 0f ? distance / radius : 0f;
        if (magnitude < STICK_DEADZONE) {
            host.setAxis(ControllerButtons.AXIS_LX, (short) 0);
            host.setAxis(ControllerButtons.AXIS_LY, (short) 0);
            return;
        }
        // Reescala para a deadzone não roubar o fim do curso.
        float scaled = (magnitude - STICK_DEADZONE) / (1f - STICK_DEADZONE);
        float unitX = distance > 0f ? dx / distance : 0f;
        float unitY = distance > 0f ? dy / distance : 0f;
        host.setAxis(ControllerButtons.AXIS_LX,
                (short) (unitX * scaled * Short.MAX_VALUE));
        host.setAxis(ControllerButtons.AXIS_LY,
                (short) (unitY * scaled * Short.MAX_VALUE));
    }

    // ------------------------------------------------------- Modo edição

    public void enterEditMode() {
        if (editMode) {
            return;
        }
        releaseAllInputs();
        gearPanelOpen = false;
        host.setGearPanelPaused(true);
        // Editar é um pedido explícito (engrenagem ou Configurações):
        // os botões aparecem no editor mesmo se estavam ocultos, sem
        // mudar a opção de visibilidade escolhida.
        editMode = true;
        selectedId = null;
        applyVisibility();
        layoutButtons();
        refreshAllVisuals();
        updateEditBarLabels();
    }

    private void exitEditMode(boolean save) {
        if (save) {
            saveLayout();
        }
        editMode = false;
        selectedId = null;
        pointers.clear();
        host.setGearPanelPaused(false);
        applyVisibility();
        layoutButtons();
        refreshAllVisuals();
    }

    // ------------------------------------------------------- Mini-painel ⚙
    // Só três coisas, a pedido do César: áudio, editar controles e voltar
    // ao menu. Abrir o painel PAUSA o jogo (o loop de frames congela na
    // fronteira do frame, via host.setGearPanelPaused; a música continua,
    // como na tela de pausa, para dar para ouvir o slider de volume) e
    // fechar retoma. É uma camada independente do pause do próprio jogo:
    // se o jogador já estava no menu de pausa, fechar o painel não
    // despausa o jogo. Com o painel aberto nenhum toque vaza para o jogo
    // (ver onTouchEvent) e todos os inputs são soltos ao abrir.

    private void openGearPanel() {
        releaseAllInputs();
        gearPanelOpen = true;
        host.setGearPanelPaused(true);
        gearConfirmRow.setVisibility(GONE);
        int volume = Math.max(0, Math.min(100, OcarinaData.getCVarInt(
                getContext(), "gSettings.Volume.Master", 100)));
        gearVolumeSeek.setProgress(volume);
        gearVolumeLabel.setText("Áudio — volume principal: " + volume + "%");
        applyVisibility();
    }

    private void closeGearPanel() {
        gearPanelOpen = false;
        gearConfirmRow.setVisibility(GONE);
        host.setGearPanelPaused(false);
        applyVisibility();
    }

    public boolean isGearPanelOpen() {
        return gearPanelOpen;
    }

    /** Jogo deve estar pausado pela engrenagem/editor? */
    public boolean isPauseRequested() {
        return gearPanelOpen || editMode;
    }

    private Button gearPanelButton(Context context, String label,
                                   OnClickListener listener) {
        Button button = editBarButton(context, label, listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, Math.round(dp(4)), 0, Math.round(dp(4)));
        button.setLayoutParams(params);
        button.setTextSize(14);
        return button;
    }

    private void buildGearPanel(Context context) {
        gearPanel = new LinearLayout(context);
        gearPanel.setOrientation(LinearLayout.VERTICAL);
        gearPanel.setPadding(Math.round(dp(16)), Math.round(dp(12)),
                Math.round(dp(16)), Math.round(dp(12)));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setCornerRadius(dp(24));
        background.setColor(Color.argb(225, 8, 30, 28));
        background.setStroke(Math.max(1, Math.round(dp(1.5f))),
                Color.argb(210, 232, 196, 106));
        gearPanel.setBackground(background);
        gearPanel.setClickable(true);

        TextView title = new TextView(context);
        title.setText("Configurações");
        title.setTextColor(Color.rgb(246, 226, 170));
        title.setTextSize(16);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        gearPanel.addView(title);

        gearVolumeLabel = new TextView(context);
        gearVolumeLabel.setTextColor(Color.rgb(248, 246, 238));
        gearVolumeLabel.setTextSize(14);
        gearVolumeLabel.setPadding(0, Math.round(dp(10)), 0, 0);
        gearPanel.addView(gearVolumeLabel);

        gearVolumeSeek = new SeekBar(context);
        gearVolumeSeek.setMax(100);
        gearVolumeSeek.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar seekBar,
                                                  int progress,
                                                  boolean fromUser) {
                        gearVolumeLabel.setText(
                                "Áudio — volume principal: " + progress + "%");
                        if (fromUser) {
                            // Imediato: o motor aplica o novo volume na
                            // hora (mesmo caminho do menu interno), sem
                            // esperar a próxima abertura.
                            host.setMasterVolumeImmediate(progress);
                        }
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar seekBar) {
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar seekBar) {
                        // Persiste no arquivo de config; o valor já foi
                        // aplicado no motor durante o arrastar do slider.
                        OcarinaData.setCVarInt(getContext(),
                                "gSettings.Volume.Master",
                                seekBar.getProgress());
                    }
                });
        gearPanel.addView(gearVolumeSeek);

        gearPanel.addView(gearPanelButton(context, "Editar controles",
                v -> enterEditMode()));
        gearPanel.addView(gearPanelButton(context, "Voltar ao menu",
                v -> gearConfirmRow.setVisibility(VISIBLE)));

        gearConfirmRow = new LinearLayout(context);
        gearConfirmRow.setOrientation(LinearLayout.VERTICAL);
        TextView confirmText = new TextView(context);
        confirmText.setText("Voltar ao menu fecha o jogo. "
                + "Salve antes de sair para não perder o progresso.");
        confirmText.setTextColor(Color.rgb(255, 214, 170));
        confirmText.setTextSize(13);
        gearConfirmRow.addView(confirmText);
        LinearLayout confirmButtons = new LinearLayout(context);
        confirmButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button confirm = editBarButton(context, "Voltar mesmo assim", v -> {
            closeGearPanel();
            host.onExitToLauncher();
        });
        Button cancel = editBarButton(context, "Cancelar",
                v -> gearConfirmRow.setVisibility(GONE));
        confirmButtons.addView(confirm, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        confirmButtons.addView(cancel, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        gearConfirmRow.addView(confirmButtons);
        gearConfirmRow.setVisibility(GONE);
        gearPanel.addView(gearConfirmRow);

        gearPanel.addView(gearPanelButton(context, "Fechar",
                v -> closeGearPanel()));

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                Math.round(dp(320)), FrameLayout.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER;
        gearPanel.setLayoutParams(params);
        gearPanel.setVisibility(GONE);
        addView(gearPanel);
    }

    private Button editBarButton(Context context, String label,
                                 OnClickListener listener) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(12);
        button.setTextColor(Color.rgb(248, 246, 238));
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setCornerRadius(dp(999));
        background.setColor(Color.argb(150, 38, 92, 74));
        background.setStroke(Math.max(1, Math.round(dp(1))),
                Color.argb(200, 232, 196, 106));
        button.setBackground(background);
        button.setPadding(Math.round(dp(10)), Math.round(dp(4)),
                Math.round(dp(10)), Math.round(dp(4)));
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(Math.round(dp(3)), Math.round(dp(3)),
                Math.round(dp(3)), Math.round(dp(3)));
        button.setLayoutParams(params);
        return button;
    }

    private void buildEditBar(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Math.round(dp(6)), Math.round(dp(4)),
                Math.round(dp(6)), Math.round(dp(4)));

        editSelectedLabel = new TextView(context);
        editSelectedLabel.setTextColor(Color.rgb(246, 226, 170));
        editSelectedLabel.setTextSize(12);
        editSelectedLabel.setPadding(Math.round(dp(6)), 0, Math.round(dp(6)), 0);
        row.addView(editSelectedLabel);

        row.addView(editBarButton(context, "Concluir", v -> exitEditMode(true)));
        row.addView(editBarButton(context, "Salvar", v -> {
            saveLayout();
            updateEditBarLabels();
        }));
        row.addView(editBarButton(context, "Restaurar padrão", v -> {
            restoreDefaultLayout();
            updateEditBarLabels();
        }));
        editThemeButton = editBarButton(context, "Tema", v -> {
            theme = theme == OcarinaData.CONTROLS_THEME_N64
                    ? OcarinaData.CONTROLS_THEME_ZELDA
                    : OcarinaData.CONTROLS_THEME_N64;
            refreshAllVisuals();
            updateEditBarLabels();
        });
        row.addView(editThemeButton);
        editStickButton = editBarButton(context, "Analógico", v -> {
            stickMode = (stickMode + 1) % 3;
            layoutStick();
            updateEditBarLabels();
        });
        row.addView(editStickButton);
        row.addView(editBarButton(context, "Tamanho −",
                v -> changeSelectedScale(-0.05f)));
        row.addView(editBarButton(context, "Tamanho +",
                v -> changeSelectedScale(0.05f)));
        row.addView(editBarButton(context, "Opacidade −",
                v -> changeOpacity(-0.10f)));
        row.addView(editBarButton(context, "Opacidade +",
                v -> changeOpacity(0.10f)));

        editBar = new HorizontalScrollView(context);
        editBar.setHorizontalScrollBarEnabled(false);
        GradientDrawable barBackground = new GradientDrawable();
        barBackground.setShape(GradientDrawable.RECTANGLE);
        barBackground.setCornerRadius(dp(20));
        barBackground.setColor(Color.argb(205, 8, 30, 28));
        barBackground.setStroke(Math.max(1, Math.round(dp(1))),
                Color.argb(180, 232, 196, 106));
        editBar.setBackground(barBackground);
        editBar.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        barParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        barParams.topMargin = Math.round(dp(6));
        barParams.leftMargin = Math.round(dp(8));
        barParams.rightMargin = Math.round(dp(8));
        editBar.setLayoutParams(barParams);
        editBar.setVisibility(GONE);
        addView(editBar);
        updateEditBarLabels();
    }

    private void changeSelectedScale(float delta) {
        if (selectedId == null) {
            return;
        }
        if (STICK_ID.equals(selectedId)) {
            stickScale = clamp(stickScale + delta, 0.6f, 1.6f);
        } else {
            BtnView button = buttonsById.get(selectedId);
            if (button == null) {
                return;
            }
            button.scale = clamp(button.scale + delta, 0.6f, 1.6f);
        }
        layoutButtons();
    }

    private void changeOpacity(float delta) {
        opacity = clamp(opacity + delta, 0.4f, 1.0f);
        layoutButtons();
        updateEditBarLabels();
    }

    private void updateEditBarLabels() {
        if (editThemeButton != null) {
            editThemeButton.setText("Tema: "
                    + (theme == OcarinaData.CONTROLS_THEME_N64 ? "N64" : "Zelda"));
        }
        if (editStickButton != null) {
            String mode;
            switch (stickMode) {
                case OcarinaData.STICK_MODE_FIXED:
                    mode = "Fixo";
                    break;
                case OcarinaData.STICK_MODE_INVISIBLE:
                    mode = "Invisível";
                    break;
                default:
                    mode = "Flutuante";
                    break;
            }
            editStickButton.setText("Analógico: " + mode);
        }
        if (editSelectedLabel != null) {
            String selected;
            if (selectedId == null) {
                selected = "Toque num botão";
            } else if (STICK_ID.equals(selectedId)) {
                selected = "Analógico";
            } else {
                BtnView button = buttonsById.get(selectedId);
                selected = button != null ? button.def.label : selectedId;
            }
            editSelectedLabel.setText("✎ " + selected
                    + " · opacidade " + Math.round(opacity * 100) + "%");
        }
    }
}
