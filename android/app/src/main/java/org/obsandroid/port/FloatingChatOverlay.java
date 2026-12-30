// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.annotation.SuppressLint;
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
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Floating gaming chat overlay (TYPE_APPLICATION_OVERLAY) with:
 * - Game Mode (click-through via FLAG_NOT_TOUCHABLE) + tiny unlock handle
 * - Adjustable opacity & size presets
 * - Optional FLAG_SECURE privacy flag (plus Android 14+ single-app capture guidance
 *   so the chat never appears in screen-captured streams).
 */
public final class FloatingChatOverlay {
    private static final String TAG = "ObsFloatingChat";
    private static final String PREFS = "obs_android_prefs";
    private static final String KEY_URL = "floating_chat_url";
    private static final String KEY_ALPHA = "floating_chat_alpha";
    private static final String KEY_SIZE = "floating_chat_size";
    private static final String KEY_FONT_PX = "floating_chat_font_px";
    private static final String KEY_SECURE = "floating_chat_secure";
    private static final String KEY_X = "floating_chat_x";
    private static final String KEY_Y = "floating_chat_y";

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static WindowManager sWm;
    private static Context sAppCtx;
    private static LinearLayout sRoot;
    private static LinearLayout sHeader;
    private static FirefoxPage sWebView;
    private static WindowManager.LayoutParams sParams;
    private static View sUnlockHandle;
    private static WindowManager.LayoutParams sHandleParams;
    private static boolean sShowing = false;
    private static boolean sClickThrough = false;
    private static int sCurrentFontPx = 12;

    public static boolean isShowing() {
        return sShowing;
    }

    public static void toggleQuick(Context ctx) {
        if (ctx == null) return;
        if (sShowing) {
            hide();
            return;
        }
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String url = sp.getString(KEY_URL, "");
        if (url.isEmpty()) {
            Activity act = ObsHost.getActiveActivity();
            if (act != null && !act.isFinishing()) {
                openConfig(act);
            } else {
                sMain.post(() -> Toast.makeText(ctx.getApplicationContext(),
                    "Configura primero la URL del Chat Flotante en OBS", Toast.LENGTH_LONG).show());
            }
            return;
        }
        show(ctx, url, sp.getInt(KEY_ALPHA, 55), sp.getInt(KEY_SIZE, 1),
            sp.getInt(KEY_FONT_PX, 12), sp.getBoolean(KEY_SECURE, false));
    }

    public static void openConfig(Activity act) {
        if (act == null || act.isFinishing()) return;
        sAppCtx = act.getApplicationContext();
        act.runOnUiThread(() -> showConfigDialog(act));
    }

    private static boolean ensureOverlayPermission(Activity act) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(act)) {
            return true;
        }
        new AlertDialog.Builder(act)
            .setTitle("Permiso de ventana flotante")
            .setMessage("Para mostrar el Chat Flotante sobre tu juego, activa 'Mostrar sobre otras apps' para OBS Android.")
            .setPositiveButton("Abrir ajustes", (d, w) -> {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + act.getPackageName()));
                    act.startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(act, "Activa 'Mostrar sobre otras apps' en Ajustes", Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton("Cancelar", null)
            .show();
        return false;
    }

    private static void showConfigDialog(Activity act) {
        SharedPreferences sp = act.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String savedUrl = sp.getString(KEY_URL, "");
        int savedAlpha = sp.getInt(KEY_ALPHA, 55);
        int savedSize = sp.getInt(KEY_SIZE, 1); // 0=S, 1=M, 2=L
        int savedFontPx = sp.getInt(KEY_FONT_PX, 12);
        boolean savedSecure = sp.getBoolean(KEY_SECURE, false);

        float d = act.getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * d);

        LinearLayout layout = new LinearLayout(act);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, Math.round(12 * d), pad, Math.round(8 * d));

        TextView urlLabel = new TextView(act);
        urlLabel.setText("URL del chat (YouTube pop-out, Twitch, Kick, StreamElements...)");
        urlLabel.setTextSize(13f);
        layout.addView(urlLabel);

        EditText urlInput = new EditText(act);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setHint("https://www.youtube.com/live_chat?is_popout=1&v=...");
        urlInput.setText(savedUrl);
        urlInput.setSingleLine(true);
        layout.addView(urlInput);

        TextView alphaLabel = new TextView(act);
        alphaLabel.setText(ObsLanguage.t(act,
            "Opacidad del fondo: " + savedAlpha + "% (texto 100% nítido)",
            "Opacidade do fundo: " + savedAlpha + "% (texto 100% nítido)",
            "Background opacity: " + savedAlpha + "% (100% sharp text)"));
        alphaLabel.setPadding(0, Math.round(10 * d), 0, Math.round(4 * d));
        layout.addView(alphaLabel);

        SeekBar alphaBar = new SeekBar(act);
        alphaBar.setMax(100); // 0..100 background opacity only; text stays 100% crisp
        alphaBar.setProgress(Math.max(0, Math.min(100, savedAlpha)));
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                alphaLabel.setText(ObsLanguage.t(act,
                    "Opacidad del fondo: " + p + "% (texto 100% nítido)",
                    "Opacidade do fundo: " + p + "% (texto 100% nítido)",
                    "Background opacity: " + p + "% (100% sharp text)"));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        layout.addView(alphaBar);

        TextView sizeLabel = new TextView(act);
        sizeLabel.setText(ObsLanguage.t(act, "Tamaño del panel", "Tamanho do painel", "Panel size"));
        sizeLabel.setPadding(0, Math.round(10 * d), 0, Math.round(4 * d));
        layout.addView(sizeLabel);

        RadioGroup sizeGroup = new RadioGroup(act);
        sizeGroup.setOrientation(RadioGroup.HORIZONTAL);
        String[] sizeNames = {
            ObsLanguage.t(act, "Pequeño", "Pequeno", "Small"),
            ObsLanguage.t(act, "Mediano", "Médio", "Medium"),
            ObsLanguage.t(act, "Grande", "Grande", "Large")
        };
        for (int i = 0; i < 3; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(100 + i);
            rb.setText(sizeNames[i]);
            rb.setChecked(i == savedSize);
            sizeGroup.addView(rb);
        }
        layout.addView(sizeGroup);

        TextView fontLabel = new TextView(act);
        fontLabel.setText(ObsLanguage.t(act, "Tamaño del texto: ", "Tamanho do texto: ", "Text size: ") + savedFontPx + " px");
        fontLabel.setPadding(0, Math.round(10 * d), 0, Math.round(4 * d));
        layout.addView(fontLabel);

        SeekBar fontBar = new SeekBar(act);
        fontBar.setMax(40); // 8..48 px
        fontBar.setProgress(Math.max(0, Math.min(40, savedFontPx - 8)));
        fontBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                fontLabel.setText(ObsLanguage.t(act, "Tamaño del texto: ", "Tamanho do texto: ", "Text size: ") + (p + 8) + " px");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        layout.addView(fontBar);

        CheckBox secureCb = new CheckBox(act);
        secureCb.setText(ObsLanguage.t(act,
            "Usar FLAG_SECURE (en pantalla completa deja cuadro negro)",
            "Usar FLAG_SECURE (em tela cheia deixa quadro preto)",
            "Use FLAG_SECURE (leaves a black box in full-screen capture)"));
        secureCb.setChecked(savedSecure);
        layout.addView(secureCb);

        TextView tip = new TextView(act);
        tip.setText(ObsLanguage.t(act,
            "Para que el chat NO salga en el directo NI deje cuadro negro: deja FLAG_SECURE desactivado y elige \"Una sola app\" (tu juego) al iniciar la captura de pantalla en Android 14+.",
            "Para que o chat NÃO apareça na live NEM deixe quadro preto: deixe FLAG_SECURE desativado e escolha \"Um único app\" (seu jogo) ao iniciar a captura de tela no Android 14+.",
            "So chat does NOT appear on stream OR leave a black box: leave FLAG_SECURE off and choose \"A single app\" (your game) when starting screen capture on Android 14+."));
        tip.setTextSize(12f);
        tip.setAlpha(0.8f);
        tip.setPadding(0, Math.round(8 * d), 0, 0);
        layout.addView(tip);

        AlertDialog.Builder b = new AlertDialog.Builder(act)
            .setTitle(ObsLanguage.t(act, "Chat Flotante (Modo Gaming)", "Chat Flutuante (Modo Gaming)", "Floating Chat (Gaming Mode)"))
            .setView(layout)
            .setPositiveButton(sShowing
                ? ObsLanguage.t(act, "Actualizar", "Atualizar", "Update")
                : ObsLanguage.t(act, "Mostrar Chat", "Mostrar Chat", "Show Chat"), (dlg, which) -> {
                String url = urlInput.getText() != null ? urlInput.getText().toString().trim() : "";
                if (url.isEmpty()) {
                    Toast.makeText(act, ObsLanguage.t(act,
                        "Ingresa una URL de chat", "Informe uma URL de chat", "Enter a chat URL"), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://" + url;
                }
                int alpha = alphaBar.getProgress();
                int sz = Math.max(0, Math.min(2, sizeGroup.getCheckedRadioButtonId() - 100));
                int fontPx = fontBar.getProgress() + 8;
                boolean sec = secureCb.isChecked();
                sp.edit()
                    .putString(KEY_URL, url)
                    .putInt(KEY_ALPHA, alpha)
                    .putInt(KEY_SIZE, sz)
                    .putInt(KEY_FONT_PX, fontPx)
                    .putBoolean(KEY_SECURE, sec)
                    .apply();
                if (!ensureOverlayPermission(act)) return;
                show(act.getApplicationContext(), url, alpha, sz, fontPx, sec);
            })
            .setNegativeButton("Cancelar", null);

        if (sShowing) {
            b.setNeutralButton("Ocultar", (dlg, which) -> hide());
        }
        b.show();
    }

    @SuppressLint("SetJavaScriptEnabled")
    public static void show(Context ctx, String url, int alphaPct, int sizePreset, int fontPx, boolean secure) {
        if (ctx == null || url == null || url.isEmpty()) return;
        sAppCtx = ctx.getApplicationContext();
        sCurrentFontPx = Math.max(8, Math.min(48, fontPx));
        sMain.post(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(sAppCtx)) {
                Toast.makeText(sAppCtx, "Falta permiso de ventana flotante", Toast.LENGTH_SHORT).show();
                return;
            }
            hideOnMain();

            sWm = (WindowManager) sAppCtx.getSystemService(Context.WINDOW_SERVICE);
            if (sWm == null) return;

            float d = sAppCtx.getResources().getDisplayMetrics().density;
            int wDp = sizePreset == 0 ? 240 : (sizePreset == 2 ? 360 : 300);
            int hDp = sizePreset == 0 ? 220 : (sizePreset == 2 ? 380 : 300);
            int wPx = Math.round(wDp * d);
            int hPx = Math.round(hDp * d);

            SharedPreferences sp = sAppCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int savedX = sp.getInt(KEY_X, Math.round(16 * d));
            int savedY = sp.getInt(KEY_Y, Math.round(90 * d));

            int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            if (secure) {
                flags |= WindowManager.LayoutParams.FLAG_SECURE;
            }

            sParams = new WindowManager.LayoutParams(
                wPx, hPx, overlayType, flags, PixelFormat.TRANSLUCENT);
            sParams.gravity = Gravity.TOP | Gravity.START;
            sParams.x = savedX;
            sParams.y = savedY;
            // Keep window alpha at 1.0 so chat text stays 100% crisp; apply opacity only to background/border.
            sParams.alpha = 1.0f;

            final int bgAlphaByte = Math.round(Math.max(0, Math.min(100, alphaPct)) * 2.55f);
            final int borderAlphaByte = bgAlphaByte == 0 ? 0 : Math.min(220, bgAlphaByte);

            sRoot = new LinearLayout(sAppCtx);
            sRoot.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(bgAlphaByte, 15, 23, 42));
            bg.setCornerRadius(10 * d);
            bg.setStroke(bgAlphaByte == 0 ? 0 : Math.round(1 * d), Color.argb(borderAlphaByte, 56, 189, 248));
            sRoot.setBackground(bg);

            // Compact draggable header bar
            sHeader = new LinearLayout(sAppCtx);
            sHeader.setOrientation(LinearLayout.HORIZONTAL);
            sHeader.setGravity(Gravity.CENTER_VERTICAL);
            sHeader.setPadding(Math.round(8 * d), Math.round(4 * d), Math.round(6 * d), Math.round(4 * d));
            sHeader.setBackgroundColor(Color.argb(Math.max(150, bgAlphaByte), 30, 41, 59));

            TextView title = new TextView(sAppCtx);
            title.setText(secure ? "Chat (Privado)" : "Chat Flotante");
            title.setTextColor(Color.WHITE);
            title.setTextSize(12f);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sHeader.addView(title, titleLp);

            TextView fontMinus = makeHeaderBtn(sAppCtx, d, "A-");
            fontMinus.setOnClickListener(v -> adjustFontSize(-1));
            sHeader.addView(fontMinus);

            TextView fontPlus = makeHeaderBtn(sAppCtx, d, "A+");
            fontPlus.setOnClickListener(v -> adjustFontSize(+1));
            sHeader.addView(fontPlus);

            TextView lockBtn = makeHeaderBtn(sAppCtx, d, "Juego");
            lockBtn.setOnClickListener(v -> setClickThrough(true));
            sHeader.addView(lockBtn);

            TextView closeBtn = makeHeaderBtn(sAppCtx, d, "✕");
            closeBtn.setOnClickListener(v -> hide());
            sHeader.addView(closeBtn);

            attachDrag(sHeader);
            sRoot.addView(sHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            sWebView = new FirefoxPage(sAppCtx);
            sWebView.setBackgroundColor(Color.TRANSPARENT);
            sWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            final FirefoxPage current = sWebView;
            current.finished = () -> applyChatCss(current, sCurrentFontPx);
            sWebView.loadUrl(url);

            sRoot.addView(sWebView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            try {
                sWm.addView(sRoot, sParams);
                sShowing = true;
                sClickThrough = false;
                Log.i(TAG, "Floating chat shown (" + wDp + "x" + hDp + "dp, alpha=" + alphaPct + "%, secure=" + secure + ")");
            } catch (Throwable t) {
                Log.e(TAG, "Failed to add floating chat overlay", t);
                hideOnMain();
            }
        });
    }

    private static void adjustFontSize(int delta) {
        sCurrentFontPx = Math.max(8, Math.min(48, sCurrentFontPx + delta));
        if (sAppCtx != null) {
            sAppCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_FONT_PX, sCurrentFontPx).apply();
        }
        if (sWebView != null) {
            try {
                applyChatCss(sWebView, sCurrentFontPx);
            } catch (Throwable ignored) {}
        }
    }

    private static void applyChatCss(FirefoxPage view, int fontPx) {
        if (view == null) return;
        int avPx = Math.max(18, Math.round(fontPx * 1.45f));
        int emPx = Math.max(16, Math.round(fontPx * 1.35f));
        int bdPx = Math.max(12, Math.round(fontPx * 0.95f));
        String js = "(function(){"
            + "var st=document.getElementById('obs-float-chat-css')||document.createElement('style');"
            + "st.id='obs-float-chat-css';"
            + "st.textContent='"
            + "html,body,yt-live-chat-app,yt-live-chat-renderer,yt-live-chat-item-list-renderer,#chat,#items,#item-scroller,#contents,"
            + ".chat-room,.chat-scrollable-area__message-container,[class*=chat],[class*=Chat]"
            + "{background:transparent !important;background-color:transparent !important;"
            + "max-width:100% !important;overflow-x:hidden !important;box-sizing:border-box !important;}"
            + "p,span,a,yt-formatted-string,yt-live-chat-text-message-renderer,#content,#message,#author-name,.chat-line__message,.text-fragment,.chat-entry,.message-row,.chat-message"
            + "{font-size:" + fontPx + "px !important;line-height:1.32 !important;"
            + "max-width:100% !important;box-sizing:border-box !important;white-space:normal !important;"
            + "word-break:break-word !important;overflow-wrap:anywhere !important;"
            + "text-shadow:0 1px 3px rgba(0,0,0,0.95) !important;}"
            + "yt-live-chat-text-message-renderer #author-photo,yt-live-chat-text-message-renderer #author-photo img,"
            + "yt-img-shadow#author-photo,yt-img-shadow#author-photo img,.chat-entry-avatar,.avatar"
            + "{width:" + avPx + "px !important;height:" + avPx + "px !important;min-width:" + avPx + "px !important;border-radius:50% !important;object-fit:cover !important;}"
            + "#message img.emoji,img.emoji,.chat-line__message--emote,.chat-image,img[class*=emote],img[class*=emoji],.emote"
            + "{width:auto !important;height:" + emPx + "px !important;max-height:" + emPx + "px !important;vertical-align:middle !important;}"
            + "yt-live-chat-author-badge-renderer,yt-live-chat-author-badge-renderer img,yt-live-chat-author-badge-renderer yt-icon,.chat-badge,img.chat-badge"
            + "{width:" + bdPx + "px !important;height:" + bdPx + "px !important;vertical-align:middle !important;}"
            + "yt-live-chat-header-renderer,yt-live-chat-message-input-renderer,#ticker"
            + "{display:none !important;}';"
            + "(document.head||document.documentElement).appendChild(st);"
            + "})();";
        try { view.evaluateJavascript(js, null); } catch (Throwable ignored) {}
    }

    private static TextView makeHeaderBtn(Context ctx, float d, String label) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(11.5f);
        tv.setPadding(Math.round(8 * d), Math.round(4 * d), Math.round(8 * d), Math.round(4 * d));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#334155"));
        bg.setCornerRadius(6 * d);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Math.round(6 * d);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static void setClickThrough(boolean enabled) {
        if (!sShowing || sWm == null || sRoot == null || sParams == null) return;
        sClickThrough = enabled;
        if (enabled) {
            sParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (sHeader != null) sHeader.setVisibility(View.GONE);
            try { sWm.updateViewLayout(sRoot, sParams); } catch (Throwable ignored) {}
            showUnlockHandle();
            Toast.makeText(sAppCtx, "Modo Juego activo: los toques pasan al juego. Toca 🔓 para mover/cerrar.", Toast.LENGTH_SHORT).show();
        } else {
            removeUnlockHandle();
            sParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (sHeader != null) sHeader.setVisibility(View.VISIBLE);
            try { sWm.updateViewLayout(sRoot, sParams); } catch (Throwable ignored) {}
        }
    }

    private static void showUnlockHandle() {
        removeUnlockHandle();
        if (sWm == null || sAppCtx == null || sParams == null) return;
        float d = sAppCtx.getResources().getDisplayMetrics().density;
        int sz = Math.round(34 * d);
        int overlayType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if ((sParams.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            flags |= WindowManager.LayoutParams.FLAG_SECURE;
        }
        sHandleParams = new WindowManager.LayoutParams(sz, sz, overlayType, flags, PixelFormat.TRANSLUCENT);
        sHandleParams.gravity = Gravity.TOP | Gravity.START;
        sHandleParams.x = Math.max(0, sParams.x + sParams.width - sz);
        sHandleParams.y = Math.max(0, sParams.y - sz / 2);
        sHandleParams.alpha = 0.75f;

        TextView btn = new TextView(sAppCtx);
        btn.setText("🔓");
        btn.setTextSize(14f);
        btn.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#CC0F172A"));
        bg.setCornerRadius(sz / 2f);
        bg.setStroke(Math.round(1 * d), Color.parseColor("#38BDF8"));
        btn.setBackground(bg);
        btn.setOnClickListener(v -> setClickThrough(false));
        sUnlockHandle = btn;
        try { sWm.addView(sUnlockHandle, sHandleParams); } catch (Throwable ignored) { sUnlockHandle = null; }
    }

    private static void removeUnlockHandle() {
        if (sUnlockHandle != null && sWm != null) {
            try { sWm.removeView(sUnlockHandle); } catch (Throwable ignored) {}
        }
        sUnlockHandle = null;
        sHandleParams = null;
    }

    private static void attachDrag(View dragView) {
        dragView.setOnTouchListener(new View.OnTouchListener() {
            int initX, initY;
            float downX, downY;
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (sParams == null || sWm == null || sRoot == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        initX = sParams.x;
                        initY = sParams.y;
                        downX = e.getRawX();
                        downY = e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        sParams.x = initX + Math.round(e.getRawX() - downX);
                        sParams.y = initY + Math.round(e.getRawY() - downY);
                        try { sWm.updateViewLayout(sRoot, sParams); } catch (Throwable ignored) {}
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (sAppCtx != null) {
                            sAppCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                .edit().putInt(KEY_X, sParams.x).putInt(KEY_Y, sParams.y).apply();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    public static void hide() {
        sMain.post(FloatingChatOverlay::hideOnMain);
    }

    private static void hideOnMain() {
        removeUnlockHandle();
        if (sWebView != null) {
            try {
                sWebView.stopLoading();
                sWebView.loadUrl("about:blank");
                sWebView.onPause();
                sWebView.destroy();
            } catch (Throwable ignored) {}
            sWebView = null;
        }
        if (sRoot != null && sWm != null) {
            try { sWm.removeView(sRoot); } catch (Throwable ignored) {}
        }
        sRoot = null;
        sHeader = null;
        sParams = null;
        sShowing = false;
        sClickThrough = false;
    }

    private FloatingChatOverlay() {}
}
