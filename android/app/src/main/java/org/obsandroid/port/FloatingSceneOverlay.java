// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Dual-window floating scene/broadcast overlay (persistent compact pill + separate fixed-size panel).
 * Toggling visibility avoids WindowManager size mutations (SurfaceFlinger flicker), and in-place
 * state diffing avoids destroying the ScrollView during touch gestures.
 */
public final class FloatingSceneOverlay {
    private static final String TAG = "ObsFloating";
    private static final String PREFS = "obs_android_prefs";
    private static final String KEY_ENABLED = "floating_overlay_enabled";
    private static final String KEY_X = "floating_overlay_x";
    private static final String KEY_Y = "floating_overlay_y";
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ExecutorService sBg =
        IdleWorkers.pool(1, r -> {
            Thread t = new Thread(r, "OBS-FloatBg");
            t.setDaemon(true);
            return t;
        });
    private static volatile String sCachedStateJson = "{}";
    private static volatile boolean sPendingStreamPicker = false;

    private static WindowManager sWm;
    private static View sPillView;
    private static WindowManager.LayoutParams sPillParams;
    private static LinearLayout sPanelView;
    private static WindowManager.LayoutParams sPanelParams;

    // Persistent subviews inside sPanelView updated in-place on 1.5s polls
    private static TextView sStatusDot;
    private static TextView sStatusText;
    private static ScrollView sSceneScroll;
    private static LinearLayout sSceneList;
    private static TextView sStreamButton;
    private static TextView sRecordButton;
    private static TextView sChatButton;
    private static final List<String> sRenderedScenes = new ArrayList<>();
    private static final List<TextView> sSceneButtons = new ArrayList<>();
    private static boolean sLastStreaming = false;
    private static int sPanelWidthPx = 0;

    private static volatile boolean sExpanded = false;
    static boolean isExpanded() { return sShowing && sExpanded; }
    private static volatile boolean sShowing = false;
    private static Context sAppCtx;

    private static final Runnable sPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!sShowing || !sExpanded) return;
            sBg.execute(() -> {
                try {
                    String st = NativeBridge.remoteGetState();
                    if (st != null && !st.isEmpty()) sCachedStateJson = st;
                } catch (Throwable ignored) {}
                sMain.post(() -> {
                    if (!sShowing || !sExpanded) return;
                    refreshExpandedPanel();
                    sMain.postDelayed(sPollRunnable, 1500L);
                });
            });
        }
    };

    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static void toggleFromTools(Activity act) {
        if (act == null || act.isFinishing()) return;
        sAppCtx = act.getApplicationContext();
        act.runOnUiThread(() -> {
            if (isEnabled(act)) {
                setEnabled(act, false);
                hide();
                Toast.makeText(act, "Boton flotante de escenas desactivado", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!Settings.canDrawOverlays(act)) {
                new AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Boton flotante de escenas")
                    .setMessage("Para mostrar el boton flotante sobre otras aplicaciones cuando salgas de OBS, habilita el permiso 'Mostrar sobre otras aplicaciones'.")
                    .setPositiveButton("Abrir permiso", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + act.getPackageName()));
                            act.startActivity(i);
                            setEnabled(act, true);
                        } catch (Exception e) {
                            Log.e(TAG, "Failed to open overlay settings", e);
                        }
                    })
                    .setNegativeButton("Cancelar", null)
                    .show();
                return;
            }
            setEnabled(act, true);
            Toast.makeText(act, "Boton flotante activado: aparecera al salir de OBS", Toast.LENGTH_LONG).show();
        });
    }

    public static void onAppBackgrounded(Context ctx) {
        if (ctx == null) return;
        sAppCtx = ctx.getApplicationContext();
        if (!isEnabled(sAppCtx)) return;
        if (!Settings.canDrawOverlays(sAppCtx)) return;
        sMain.post(() -> showCollapsed(sAppCtx));
    }

    public static void onAppForegrounded(Activity activity) {
        sMain.post(() -> {
            hide();
            if (!sPendingStreamPicker || activity == null || activity.isFinishing()) return;
            sPendingStreamPicker = false;
            sMain.postDelayed(() -> sBg.execute(() -> {
                try {
                    NativeBridge.remoteExecuteAction("{\"action\":\"pick_stream_destinations\"}");
                } catch (Throwable t) {
                    Log.e(TAG, "Could not open stream destination picker", t);
                    sMain.post(() -> Toast.makeText(activity, "No se pudo abrir la selección de destinos", Toast.LENGTH_SHORT).show());
                }
            }), 450L);
        });
    }

    private static GradientDrawable roundedBg(int color, float radiusPx, int strokeColor, int strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) gd.setStroke(strokePx, strokeColor);
        return gd;
    }

    private static void showCollapsed(Context ctx) {
        if (sShowing && sPillView != null) return;
        try {
            sWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (sWm == null) return;
            float d = ctx.getResources().getDisplayMetrics().density;
            int screenWidthDp = Math.round(ctx.getResources().getDisplayMetrics().widthPixels / d);
            sPanelWidthPx = Math.round(Math.min(320, Math.max(220, screenWidthDp - 28)) * d);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;

            SharedPreferences position = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int savedX = position.getInt(KEY_X, Math.round(16 * d));
            int savedY = position.getInt(KEY_Y, Math.round(120 * d));

            // Window 1: Fixed-size compact pill
            sPillParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type, flags, PixelFormat.TRANSLUCENT);
            sPillParams.gravity = Gravity.TOP | Gravity.START;
            sPillParams.x = savedX;
            sPillParams.y = savedY;
            sPillView = buildPillView(ctx);

            // Window 2: Fixed-width expanded control panel (starts GONE to avoid resize flicker)
            sPanelParams = new WindowManager.LayoutParams(
                sPanelWidthPx + Math.round(20 * d),
                WindowManager.LayoutParams.WRAP_CONTENT,
                type, flags, PixelFormat.TRANSLUCENT);
            sPanelParams.gravity = Gravity.TOP | Gravity.START;
            sPanelParams.x = savedX;
            sPanelParams.y = savedY;
            sPanelView = buildPanelView(ctx);
            sPanelView.setVisibility(View.GONE);

            sExpanded = false;
            sWm.addView(sPillView, sPillParams);
            sWm.addView(sPanelView, sPanelParams);
            sShowing = true;
            sPillView.post(() -> clampWindowPosition(ctx, sPillView, sPillParams, false));
        } catch (Throwable t) {
            Log.e(TAG, "showCollapsed failed", t);
            hide();
        }
    }

    private static View buildPillView(Context ctx) {
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout pill = new LinearLayout(ctx);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        int px = Math.round(10 * d), py = Math.round(7 * d);
        pill.setPadding(px, py, Math.round(12 * d), py);
        pill.setMinimumHeight(Math.round(48 * d));
        pill.setBackground(roundedBg(Color.parseColor("#292B31"), 8 * d, Color.parseColor("#454851"), Math.round(d)));

        ImageView logoIv = new ImageView(ctx);
        logoIv.setImageResource(R.drawable.obs_splash_logo);
        int iconPx = Math.round(22 * d);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconPx, iconPx);
        iconLp.rightMargin = Math.round(6 * d);
        pill.addView(logoIv, iconLp);

        TextView label = new TextView(ctx);
        label.setText("OBS  ·  CONTROL");
        label.setTextColor(Color.WHITE);
        label.setTextSize(13f);
        label.setTypeface(null, android.graphics.Typeface.BOLD);
        pill.addView(label);

        attachDragAndTap(pill, sPillParams, () -> setExpanded(ctx, true));
        return pill;
    }

    private static LinearLayout buildPanelView(Context ctx) {
        float d = ctx.getResources().getDisplayMetrics().density;
        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(10 * d);
        container.setPadding(pad, pad, pad, pad);
        container.setBackground(roundedBg(Color.parseColor("#202127"), 8 * d, Color.parseColor("#41434A"), Math.round(d)));

        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Math.round(3 * d), 0, 0, Math.round(7 * d));

        LinearLayout brand = new LinearLayout(ctx);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(ctx);
        logo.setImageResource(R.drawable.obs_splash_logo);
        int icon = Math.round(20 * d);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(icon, icon);
        iconLp.rightMargin = Math.round(7 * d);
        brand.addView(logo, iconLp);
        TextView title = new TextView(ctx);
        title.setText("OBS Studio");
        title.setTextColor(Color.parseColor("#F2F2F3"));
        title.setTextSize(14f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        brand.addView(title);
        header.addView(brand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        attachDragAndTap(brand, sPanelParams, null);

        TextView pip = makeActionChip(ctx, "PiP", Color.parseColor("#34363D"), () -> {
            setExpanded(ctx, false);
            try { ctx.startActivity(new Intent(ctx, PictureInPictureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (RuntimeException unavailable) { Toast.makeText(ctx, "No se pudo abrir la vista flotante", Toast.LENGTH_SHORT).show(); }
        });
        pip.setContentDescription("Vista flotante del Programa"); header.addView(pip);
        TextView minimize = makeActionChip(ctx, "—", Color.parseColor("#34363D"), () -> setExpanded(ctx, false));
        minimize.setContentDescription("Minimizar controles OBS");
        header.addView(minimize);
        TextView close = makeActionChip(ctx, "×", Color.parseColor("#34363D"), () -> {
            setEnabled(ctx, false);
            hide();
            Toast.makeText(ctx, "Control flotante desactivado", Toast.LENGTH_SHORT).show();
        });
        close.setContentDescription("Desactivar control flotante");
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.leftMargin = Math.round(4 * d);
        header.addView(close, closeLp);
        container.addView(header, new LinearLayout.LayoutParams(sPanelWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout statusRow = new LinearLayout(ctx);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(Math.round(8 * d), Math.round(5 * d), Math.round(8 * d), Math.round(5 * d));
        statusRow.setBackground(roundedBg(Color.parseColor("#2B2D33"), 5 * d, 0, 0));
        sStatusDot = new TextView(ctx);
        sStatusDot.setText("●");
        sStatusDot.setTextSize(12f);
        sStatusText = new TextView(ctx);
        sStatusText.setTextColor(Color.parseColor("#D7D8DB"));
        sStatusText.setTextSize(10f);
        sStatusText.setTypeface(null, android.graphics.Typeface.BOLD);
        sStatusText.setPadding(Math.round(6 * d), 0, 0, 0);
        statusRow.addView(sStatusDot);
        statusRow.addView(sStatusText);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(sPanelWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.bottomMargin = Math.round(6 * d);
        container.addView(statusRow, statusLp);

        TextView sceneHeader = new TextView(ctx);
        sceneHeader.setText("ESCENAS · PROGRAMA");
        sceneHeader.setTextColor(Color.parseColor("#AEB0B5"));
        sceneHeader.setTextSize(10f);
        sceneHeader.setTypeface(null, android.graphics.Typeface.BOLD);
        sceneHeader.setPadding(Math.round(3 * d), Math.round(2 * d), 0, Math.round(3 * d));
        container.addView(sceneHeader);

        sSceneScroll = new ScrollView(ctx);
        sSceneScroll.setVerticalScrollBarEnabled(false);
        sSceneList = new LinearLayout(ctx);
        sSceneList.setOrientation(LinearLayout.VERTICAL);
        sSceneScroll.addView(sSceneList);
        container.addView(sSceneScroll, new LinearLayout.LayoutParams(sPanelWidthPx, Math.round(120 * d)));

        LinearLayout firstActions = new LinearLayout(ctx);
        firstActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(sPanelWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Math.round(6 * d);
        sStreamButton = makeActionChip(ctx, ObsLanguage.t(ctx, "Iniciar transmisión", "Iniciar transmissão", "Start streaming"), Color.parseColor("#3559B8"), () -> {
            if (sLastStreaming) {
                runRemoteAction(ctx, "{\"action\":\"stop_all_streams\"}",
                    ObsLanguage.t(ctx, "Transmisiones detenidas", "Transmissões paradas", "Streams stopped"),
                    ObsLanguage.t(ctx, "No se pudieron detener", "Não foi possível parar", "Could not stop streams"));
            } else {
                requestStreamPicker(ctx);
            }
        });
        sRecordButton = makeActionChip(ctx, ObsLanguage.t(ctx, "Iniciar grabación", "Iniciar gravação", "Start recording"), Color.parseColor("#34363D"),
            () -> runRemoteAction(ctx, "{\"action\":\"toggle_record\"}",
                ObsLanguage.t(ctx, "Grabación actualizada", "Gravação atualizada", "Recording updated"),
                ObsLanguage.t(ctx, "No se pudo cambiar la grabación", "Não foi possível alterar a gravação", "Could not toggle recording")));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = Math.round(4 * d);
        firstActions.addView(sStreamButton, half);
        firstActions.addView(sRecordButton, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        container.addView(firstActions, rowLp);

        LinearLayout secondActions = new LinearLayout(ctx);
        secondActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(sPanelWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = Math.round(4 * d);
        TextView lowerThird = makeActionChip(ctx, "Lower Third", Color.parseColor("#34363D"),
            () -> LiveGraphicsManager.executeActionJson(ctx, "{\"action\":\"lt_toggle\"}"));
        TextView openObs = makeActionChip(ctx, ObsLanguage.t(ctx, "Abrir OBS", "Abrir OBS", "Open OBS"), Color.parseColor("#34363D"), () -> {
            try {
                Intent i = new Intent(ctx, LauncherActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                ctx.startActivity(i);
            } catch (Throwable t) {
                Log.e(TAG, "Could not reopen OBS", t);
            }
        });
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half2.rightMargin = Math.round(4 * d);
        secondActions.addView(lowerThird, half2);
        secondActions.addView(openObs, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        container.addView(secondActions, row2Lp);

        LinearLayout thirdActions = new LinearLayout(ctx);
        thirdActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row3Lp = new LinearLayout.LayoutParams(sPanelWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT);
        row3Lp.topMargin = Math.round(4 * d);
        sChatButton = makeActionChip(ctx, ObsLanguage.t(ctx, "Chat Flotante (Gaming)", "Chat Flutuante (Gaming)", "Floating Chat (Gaming)"), Color.parseColor("#2563EB"), () -> {
            FloatingChatOverlay.toggleQuick(ctx);
            refreshExpandedPanel();
        });
        thirdActions.addView(sChatButton, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.addView(thirdActions, row3Lp);

        return container;
    }

    private static void setExpanded(Context ctx, boolean expanded) {
        if (!sShowing || sPillView == null || sPanelView == null) return;
        sExpanded = expanded;
        if (expanded) {
            if (sPillParams != null && sPanelParams != null) {
                sPanelParams.x = sPillParams.x;
                sPanelParams.y = sPillParams.y;
            }
            refreshExpandedPanel();
            sPillView.setVisibility(View.GONE);
            sPanelView.setVisibility(View.VISIBLE);
            sPanelView.post(() -> clampWindowPosition(ctx, sPanelView, sPanelParams, false));
            sMain.removeCallbacks(sPollRunnable);
            sMain.post(sPollRunnable);
        } else {
            sMain.removeCallbacks(sPollRunnable);
            if (sPillParams != null && sPanelParams != null) {
                sPillParams.x = sPanelParams.x;
                sPillParams.y = sPanelParams.y;
            }
            sPanelView.setVisibility(View.GONE);
            sPillView.setVisibility(View.VISIBLE);
            sPillView.post(() -> clampWindowPosition(ctx, sPillView, sPillParams, true));
        }
    }

    private static void refreshExpandedPanel() {
        if (!sShowing || !sExpanded || sPanelView == null || sAppCtx == null) return;
        Context ctx = sAppCtx;
        float d = ctx.getResources().getDisplayMetrics().density;

        JSONObject st;
        try { st = new JSONObject(sCachedStateJson != null ? sCachedStateJson : "{}"); }
        catch (Throwable t) { st = new JSONObject(); }
        boolean streaming = st.optBoolean("streaming", false);
        boolean recording = st.optBoolean("recording", false);
        String progScene = st.optString("programScene", "");
        JSONArray scenes = st.optJSONArray("scenes");
        sLastStreaming = streaming;

        if (sStatusDot != null) {
            sStatusDot.setTextColor(streaming ? Color.parseColor("#F04452") : Color.parseColor("#747780"));
        }
        if (sStatusText != null) {
            String stateText = streaming
                ? ObsLanguage.t(ctx, "TRANSMITIENDO", "TRANSMITINDO", "STREAMING")
                : ObsLanguage.t(ctx, "TRANSMISIÓN DETENIDA", "TRANSMISSÃO PARADA", "STREAM STOPPED");
            if (recording) stateText += ObsLanguage.t(ctx, "  ·  GRABANDO", "  ·  GRAVANDO", "  ·  RECORDING");
            sStatusText.setText(stateText);
        }
        if (sStreamButton != null) {
            sStreamButton.setText(streaming
                ? ObsLanguage.t(ctx, "Detener transmisión", "Parar transmissão", "Stop streaming")
                : ObsLanguage.t(ctx, "Iniciar transmisión", "Iniciar transmissão", "Start streaming"));
            sStreamButton.setBackground(roundedBg(
                streaming ? Color.parseColor("#C83E48") : Color.parseColor("#3559B8"),
                5 * d, Color.parseColor("#464950"), Math.round(d)));
        }
        if (sRecordButton != null) {
            sRecordButton.setText(recording
                ? ObsLanguage.t(ctx, "Detener grabación", "Parar gravação", "Stop recording")
                : ObsLanguage.t(ctx, "Iniciar grabación", "Iniciar gravação", "Start recording"));
            sRecordButton.setBackground(roundedBg(
                recording ? Color.parseColor("#C83E48") : Color.parseColor("#34363D"),
                5 * d, Color.parseColor("#464950"), Math.round(d)));
        }
        if (sChatButton != null) {
            boolean chatOn = FloatingChatOverlay.isShowing();
            sChatButton.setText(chatOn
                ? ObsLanguage.t(ctx, "Ocultar Chat Flotante", "Ocultar Chat Flutuante", "Hide Floating Chat")
                : ObsLanguage.t(ctx, "Chat Flotante (Gaming)", "Chat Flutuante (Gaming)", "Floating Chat (Gaming)"));
            sChatButton.setBackground(roundedBg(
                chatOn ? Color.parseColor("#C83E48") : Color.parseColor("#2563EB"),
                5 * d, Color.parseColor("#464950"), Math.round(d)));
        }

        // Diff scene list in-place so ScrollView position & touches are never interrupted on 1.5s polls
        List<String> incoming = new ArrayList<>();
        if (scenes != null) {
            for (int i = 0; i < scenes.length(); i++) {
                String scene = scenes.optString(i, "");
                if (!scene.isEmpty()) incoming.add(scene);
            }
        }
        if (sSceneList != null) {
            boolean listChanged = !incoming.equals(sRenderedScenes)
                || (incoming.isEmpty() && sSceneList.getChildCount() == 0);
            if (listChanged) {
                sSceneList.removeAllViews();
                sRenderedScenes.clear();
                sSceneButtons.clear();
                if (incoming.isEmpty()) {
                    TextView empty = new TextView(ctx);
                    empty.setText("No se cargaron escenas. Toca para actualizar.");
                    empty.setTextColor(Color.parseColor("#AEB0B5"));
                    empty.setTextSize(11f);
                    empty.setGravity(Gravity.CENTER_VERTICAL);
                    empty.setPadding(Math.round(8 * d), 0, Math.round(8 * d), 0);
                    empty.setOnClickListener(v -> refreshStateAsync(ctx));
                    sSceneList.addView(empty, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.round(44 * d)));
                } else {
                    for (String scene : incoming) {
                        TextView btn = makeActionChip(ctx, scene, Color.parseColor("#303238"),
                            () -> runRemoteAction(ctx,
                                "{\"action\":\"switch_scene\",\"scene\":" + JSONObject.quote(scene) + "}",
                                "Escena cambiada", "No se pudo cambiar la escena"));
                        btn.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                        btn.setSingleLine(true);
                        btn.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        LinearLayout.LayoutParams sceneLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Math.round(38 * d));
                        sceneLp.bottomMargin = Math.round(3 * d);
                        sSceneList.addView(btn, sceneLp);
                        sRenderedScenes.add(scene);
                        sSceneButtons.add(btn);
                    }
                }
                if (sSceneScroll != null) {
                    int count = incoming.size();
                    int sceneHeight = Math.round(Math.min(count == 0 ? 44 : 120, Math.max(44, count * 41)) * d);
                    ViewGroup.LayoutParams lp = sSceneScroll.getLayoutParams();
                    if (lp != null && lp.height != sceneHeight) {
                        lp.height = sceneHeight;
                        sSceneScroll.setLayoutParams(lp);
                    }
                }
            }
            for (int i = 0; i < sRenderedScenes.size() && i < sSceneButtons.size(); i++) {
                String scene = sRenderedScenes.get(i);
                TextView btn = sSceneButtons.get(i);
                boolean active = scene.equals(progScene);
                String desiredLabel = active ? "●  " + scene : scene;
                if (!desiredLabel.contentEquals(btn.getText())) {
                    btn.setText(desiredLabel);
                }
                btn.setBackground(roundedBg(
                    active ? Color.parseColor("#3559B8") : Color.parseColor("#303238"),
                    5 * d, Color.parseColor("#464950"), Math.round(d)));
            }
        }
    }

    private static TextView makeActionChip(Context ctx, String text, int bgColor, Runnable onClick) {
        float d = ctx.getResources().getDisplayMetrics().density;
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(12f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(Math.round(8 * d), Math.round(7 * d), Math.round(8 * d), Math.round(7 * d));
        tv.setMinHeight(Math.round(42 * d));
        tv.setBackground(roundedBg(bgColor, 5 * d, Color.parseColor("#464950"), Math.round(d)));
        tv.setOnClickListener(v -> { if (onClick != null) onClick.run(); });
        return tv;
    }

    private static void requestStreamPicker(Context ctx) {
        try {
            sPendingStreamPicker = true;
            Intent i = new Intent(ctx, LauncherActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ctx.startActivity(i);
        } catch (Throwable t) {
            sPendingStreamPicker = false;
            Log.e(TAG, "Could not bring OBS to foreground", t);
            Toast.makeText(ctx, "No se pudo abrir OBS", Toast.LENGTH_SHORT).show();
        }
    }

    private static void runRemoteAction(Context ctx, String action, String success, String failure) {
        sBg.execute(() -> {
            boolean ok = false;
            try {
                String response = NativeBridge.remoteExecuteAction(action);
                ok = response != null && new JSONObject(response).optBoolean("ok", false);
                String updated = NativeBridge.remoteGetState();
                if (updated != null && !updated.isEmpty()) sCachedStateJson = updated;
            } catch (Throwable t) {
                Log.e(TAG, "Floating action failed", t);
            }
            final boolean succeeded = ok;
            sMain.post(() -> {
                if (!succeeded) Toast.makeText(ctx, failure, Toast.LENGTH_SHORT).show();
                else if (!success.isEmpty()) Toast.makeText(ctx, success, Toast.LENGTH_SHORT).show();
                refreshExpandedPanel();
            });
        });
    }

    private static void refreshStateAsync(Context ctx) {
        sBg.execute(() -> {
            try {
                String updated = NativeBridge.remoteGetState();
                if (updated != null && !updated.isEmpty()) sCachedStateJson = updated;
            } catch (Throwable t) {
                Log.w(TAG, "Could not refresh OBS state", t);
            }
            sMain.post(FloatingSceneOverlay::refreshExpandedPanel);
        });
    }

    private static void attachDragAndTap(View handle, WindowManager.LayoutParams targetParams, Runnable onTap) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            int initX, initY;
            float downX, downY;
            boolean moved;

            @Override
            public boolean onTouch(View view, MotionEvent ev) {
                View targetRoot = (targetParams == sPanelParams) ? sPanelView : sPillView;
                if (targetParams == null || sWm == null || targetRoot == null) return false;
                switch (ev.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initX = targetParams.x; initY = targetParams.y;
                        downX = ev.getRawX(); downY = ev.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = Math.round(ev.getRawX() - downX);
                        int dy = Math.round(ev.getRawY() - downY);
                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true;
                        targetParams.x = initX + dx;
                        targetParams.y = initY + dy;
                        clampWindowPosition(view.getContext(), targetRoot, targetParams, false);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) clampWindowPosition(view.getContext(), targetRoot, targetParams, targetRoot == sPillView);
                        if (!moved && onTap != null) onTap.run();
                        return true;
                }
                return false;
            }
        });
    }

    private static void clampWindowPosition(Context ctx, View targetView, WindowManager.LayoutParams params, boolean snapToSide) {
        if (ctx == null || params == null || targetView == null) return;
        float d = ctx.getResources().getDisplayMetrics().density;
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        int viewW = Math.max(targetView.getWidth(), targetView.getMeasuredWidth());
        int viewH = Math.max(targetView.getHeight(), targetView.getMeasuredHeight());
        int maxX = Math.max(0, screenW - viewW);
        int maxY = Math.max(Math.round(24 * d), screenH - viewH - Math.round(36 * d));
        params.x = Math.max(0, Math.min(maxX, params.x));
        params.y = Math.max(Math.round(24 * d), Math.min(maxY, params.y));
        if (snapToSide) {
            int margin = Math.round(8 * d);
            params.x = (params.x + viewW / 2 < screenW / 2) ? margin : Math.max(0, maxX - margin);
            if (sAppCtx != null) {
                sAppCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply();
            }
        }
        try {
            if (sWm != null && targetView.isAttachedToWindow()) {
                sWm.updateViewLayout(targetView, params);
            }
        } catch (Throwable ignored) {}
    }

    public static void hide() {
        sMain.removeCallbacks(sPollRunnable);
        if (sWm != null) {
            if (sPillView != null) {
                try { sWm.removeView(sPillView); } catch (Throwable ignored) {}
            }
            if (sPanelView != null) {
                try { sWm.removeView(sPanelView); } catch (Throwable ignored) {}
            }
        }
        sPillView = null;
        sPillParams = null;
        sPanelView = null;
        sPanelParams = null;
        sStatusDot = null;
        sStatusText = null;
        sSceneScroll = null;
        sSceneList = null;
        sStreamButton = null;
        sRecordButton = null;
        sChatButton = null;
        sRenderedScenes.clear();
        sSceneButtons.clear();
        sShowing = false;
        sExpanded = false;
    }

    private FloatingSceneOverlay() {}
}
