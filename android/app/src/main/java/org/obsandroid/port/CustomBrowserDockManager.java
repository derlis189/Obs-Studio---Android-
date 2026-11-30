// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebRequestError;

/**
 * Hosts real Mozilla Firefox (GeckoView ARM64) browser instances synchronized to
 * Qt OBSDock panels ("Paneles de navegador personalizados").
 *
 * Unlike Android's embedded WebView, GeckoView runs the genuine Firefox Gecko
 * engine with persistent cookies/storage and OAuth popup support, enabling
 * YouTube Studio, Google, Twitch, Kick, and StreamElements login inside docks.
 *
 * The GeckoRuntime is created lazily only when a Custom Browser Dock is opened,
 * so memory cost is 0 MB until used.
 */
public final class CustomBrowserDockManager {
    private static final String TAG = "ObsBrowserDock";
    private static final int BG_COLOR = Color.parseColor("#181A20");
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Map<Long, DockGeckoInstance> sDocks = new HashMap<>();
    private static GeckoRuntime sRuntime;
    private static FrameLayout sOverlayHost;
    private static volatile boolean sQtSuspended = false;
    private static volatile boolean sActivityPaused = false;

    private static final class DockGeckoInstance {
        final long id;
        GeckoView geckoView;
        GeckoSession session;
        String url = "";
        boolean desktopMode = false;
        int zoomPercent = 100;
        int x, y, w, h;
        boolean qtVisible = false;
        boolean canGoBack = false;
        boolean canGoForward = false;
        boolean destroyed = false;

        DockGeckoInstance(long id) {
            this.id = id;
        }
    }

    private static GeckoRuntime ensureRuntime(Context ctx) {
        if (sRuntime != null) return sRuntime;
        try {
            GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .webFontsEnabled(true)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
                .build();
            sRuntime = GeckoRuntime.create(ctx.getApplicationContext(), settings);
            Log.i(TAG, "Mozilla GeckoView runtime initialized (Firefox engine)");
            return sRuntime;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize GeckoRuntime", t);
            return null;
        }
    }

    private static FrameLayout ensureOverlayHost(Activity activity) {
        if (sOverlayHost != null && sOverlayHost.isAttachedToWindow()) {
            return sOverlayHost;
        }
        View root = activity.findViewById(android.R.id.content);
        if (!(root instanceof ViewGroup)) {
            root = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        }
        if (!(root instanceof ViewGroup)) return null;
        FrameLayout host = new FrameLayout(activity);
        host.setClickable(false);
        host.setFocusable(false);
        host.setBackgroundColor(Color.TRANSPARENT);
        ((ViewGroup) root).addView(host, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sOverlayHost = host;
        return host;
    }

    private static String normalizeUrl(String raw) {
        if (raw == null) return "about:blank";
        String s = raw.trim();
        if (s.isEmpty()) return "about:blank";
        if (!s.contains("://") && !s.startsWith("about:")) {
            s = "https://" + s;
        }
        return s;
    }

    private static void applyEffectiveVisibility(DockGeckoInstance inst) {
        if (inst == null || inst.geckoView == null || inst.destroyed) return;
        boolean show = inst.qtVisible && !sQtSuspended && !sActivityPaused && inst.w >= 32 && inst.h >= 32;
        if (show) {
            if (inst.geckoView.getVisibility() != View.VISIBLE) {
                inst.geckoView.setVisibility(View.VISIBLE);
            }
            if (inst.session != null && inst.session.isOpen()) {
                inst.session.setActive(true);
            }
        } else {
            if (inst.geckoView.getVisibility() != View.GONE) {
                inst.geckoView.setVisibility(View.GONE);
            }
            if (inst.session != null && inst.session.isOpen()) {
                inst.session.setActive(false);
            }
        }
    }

    private static GeckoSessionSettings buildSessionSettings(boolean desktopMode) {
        return new GeckoSessionSettings.Builder()
            .usePrivateMode(false)
            .allowJavascript(true)
            .suspendMediaWhenInactive(false)
            .userAgentMode(desktopMode
                ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                : GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .viewportMode(desktopMode
                ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                : GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .build();
    }

    private static void attachDelegates(GeckoSession session, DockGeckoInstance inst, @Nullable AlertDialog popupDlg, @Nullable GeckoView popupView) {
        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onCanGoBack(@NonNull GeckoSession s, boolean canGoBack) {
                if (inst != null) inst.canGoBack = canGoBack;
            }

            @Override
            public void onCanGoForward(@NonNull GeckoSession s, boolean canGoForward) {
                if (inst != null) inst.canGoForward = canGoForward;
            }

            @Nullable
            @Override
            public GeckoResult<AllowOrDeny> onLoadRequest(@NonNull GeckoSession s,
                                                          @NonNull LoadRequest request) {
                String uri = request.uri;
                if (uri == null) return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                String low = uri.toLowerCase(Locale.US);
                if (low.startsWith("http://") || low.startsWith("https://") || low.startsWith("about:") || low.startsWith("data:") || low.startsWith("blob:")) {
                    return GeckoResult.fromValue(AllowOrDeny.ALLOW);
                }
                return GeckoResult.fromValue(AllowOrDeny.DENY);
            }

            @Nullable
            @Override
            public GeckoResult<GeckoSession> onNewSession(@NonNull GeckoSession s, @NonNull String uri) {
                Activity hostAct = ObsHost.getActiveActivity();
                GeckoRuntime rt = sRuntime;
                if (hostAct == null || hostAct.isFinishing() || hostAct.isDestroyed() || rt == null) {
                    return GeckoResult.fromValue(null);
                }
                boolean desk = inst != null && inst.desktopMode;
                GeckoSession child = new GeckoSession(buildSessionSettings(desk));
                GeckoView childView = new GeckoView(hostAct);
                childView.setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW);
                childView.coverUntilFirstPaint(BG_COLOR);
                childView.setBackgroundColor(BG_COLOR);
                int dlgH = Math.round(hostAct.getResources().getDisplayMetrics().heightPixels * 0.78f);
                childView.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dlgH));

                FrameLayout wrap = new FrameLayout(hostAct);
                wrap.setBackgroundColor(BG_COLOR);
                wrap.addView(childView);

                final AlertDialog dlg = new AlertDialog.Builder(hostAct)
                    .setView(wrap)
                    .setNegativeButton("Cerrar", (d, w) -> {
                        try { childView.releaseSession(); } catch (Throwable ignored) {}
                        try { child.close(); } catch (Throwable ignored) {}
                    })
                    .create();

                attachDelegates(child, null, dlg, childView);
                child.open(rt);
                childView.setSession(child);
                dlg.setOnDismissListener(d -> {
                    try { childView.releaseSession(); } catch (Throwable ignored) {}
                    try { child.close(); } catch (Throwable ignored) {}
                    ObsHost.reapplyImmersiveMode(hostAct);
                });
                dlg.show();
                return GeckoResult.fromValue(child);
            }

            @Nullable
            @Override
            public GeckoResult<String> onLoadError(@NonNull GeckoSession s, @Nullable String uri,
                                                   @NonNull WebRequestError error) {
                Log.w(TAG, "GeckoView load error code=" + error.code + " cat=" + error.category);
                return null;
            }
        });

        session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override
            public void onCloseRequest(@NonNull GeckoSession s) {
                if (popupDlg != null && popupDlg.isShowing()) {
                    popupDlg.dismiss();
                }
                if (popupView != null) {
                    try { popupView.releaseSession(); } catch (Throwable ignored) {}
                }
                try { s.close(); } catch (Throwable ignored) {}
            }

            @Override
            public void onCrash(@NonNull GeckoSession s) {
                Log.w(TAG, "GeckoView content process crashed; recovering...");
                if (inst != null && !inst.destroyed && sRuntime != null) {
                    try {
                        s.open(sRuntime);
                        if (inst.url != null && !inst.url.isEmpty()) s.loadUri(inst.url);
                    } catch (Throwable t) {
                        Log.w(TAG, "Recovery failed: " + t.getMessage());
                    }
                }
            }

            @Override
            public void onKill(@NonNull GeckoSession s) {
                Log.w(TAG, "GeckoView content process killed; recovering...");
                if (inst != null && !inst.destroyed && sRuntime != null) {
                    try {
                        s.open(sRuntime);
                        if (inst.url != null && !inst.url.isEmpty()) s.loadUri(inst.url);
                    } catch (Throwable ignored) {}
                }
            }
        });

        session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Nullable
            @Override
            public GeckoResult<Integer> onContentPermissionRequest(@NonNull GeckoSession s,
                                                                   @NonNull ContentPermission perm) {
                int p = perm.permission;
                if (p == PERMISSION_AUTOPLAY_INAUDIBLE
                        || p == PERMISSION_AUTOPLAY_AUDIBLE
                        || p == PERMISSION_PERSISTENT_STORAGE
                        || p == PERMISSION_STORAGE_ACCESS) {
                    return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
                }
                return GeckoResult.fromValue(ContentPermission.VALUE_DENY);
            }
        });
    }

    public static void createOrUpdate(long id, String url, boolean desktopMode) {
        sMain.post(() -> {
            Activity activity = ObsHost.getActiveActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            GeckoRuntime runtime = ensureRuntime(activity);
            if (runtime == null) return;
            FrameLayout host = ensureOverlayHost(activity);
            if (host == null) return;

            String normalized = normalizeUrl(url);
            DockGeckoInstance inst = sDocks.get(id);
            boolean created = false;
            if (inst == null) {
                inst = new DockGeckoInstance(id);
                sDocks.put(id, inst);
                created = true;
            }
            if (inst.geckoView == null) {
                GeckoView gv = new GeckoView(activity);
                gv.setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW);
                gv.coverUntilFirstPaint(BG_COLOR);
                gv.setBackgroundColor(BG_COLOR);
                gv.setFocusable(true);
                gv.setFocusableInTouchMode(true);
                gv.setVisibility(View.GONE);

                GeckoSession session = new GeckoSession(buildSessionSettings(desktopMode));
                attachDelegates(session, inst, null, null);
                session.open(runtime);
                gv.setSession(session);

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(1, 1);
                lp.gravity = Gravity.TOP | Gravity.START;
                host.addView(gv, lp);

                inst.geckoView = gv;
                inst.session = session;
                inst.desktopMode = desktopMode;
                inst.url = normalized;
                session.loadUri(normalized);
                String safeHost = Uri.parse(normalized).getHost();
                Log.i(TAG, "Created GeckoView dock id=" + id + " host=" + (safeHost != null ? safeHost : "local"));
            } else {
                boolean uaChanged = (inst.desktopMode != desktopMode);
                boolean urlChanged = !normalized.equals(inst.url);
                if (uaChanged && inst.session != null) {
                    inst.desktopMode = desktopMode;
                    inst.session.getSettings().setUserAgentMode(desktopMode
                        ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                    inst.session.getSettings().setViewportMode(desktopMode
                        ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                        : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
                }
                if (urlChanged && inst.session != null) {
                    inst.url = normalized;
                    inst.session.loadUri(normalized);
                } else if (uaChanged && !created && inst.session != null) {
                    inst.session.reload();
                }
            }
            applyEffectiveVisibility(inst);
        });
    }

    public static void setBounds(long id, int x, int y, int w, int h, boolean visible) {
        sMain.post(() -> {
            DockGeckoInstance inst = sDocks.get(id);
            if (inst == null || inst.geckoView == null || inst.destroyed) return;
            int hostW = sOverlayHost != null ? sOverlayHost.getWidth() : 0;
            int hostH = sOverlayHost != null ? sOverlayHost.getHeight() : 0;
            int cx = Math.max(0, x);
            int cy = Math.max(0, y);
            int cw = Math.max(0, w);
            int ch = Math.max(0, h);
            if (hostW > 0 && cx + cw > hostW) cw = Math.max(0, hostW - cx);
            if (hostH > 0 && cy + ch > hostH) ch = Math.max(0, hostH - cy);

            boolean changed = (inst.x != cx || inst.y != cy || inst.w != cw || inst.h != ch);
            inst.x = cx;
            inst.y = cy;
            inst.w = cw;
            inst.h = ch;
            inst.qtVisible = visible;
            if (changed && cw >= 32 && ch >= 32) {
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(cw, ch);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.leftMargin = cx;
                lp.topMargin = cy;
                inst.geckoView.setLayoutParams(lp);
            }
            applyEffectiveVisibility(inst);
        });
    }

    public static void navigate(long id, int action) {
        sMain.post(() -> {
            DockGeckoInstance inst = sDocks.get(id);
            if (inst == null || inst.session == null || inst.destroyed) return;
            switch (action) {
                case 0: // reload
                    inst.session.reload();
                    break;
                case 1: // back
                    if (inst.canGoBack) inst.session.goBack();
                    break;
                case 2: // forward
                    if (inst.canGoForward) inst.session.goForward();
                    break;
                case 3: // toggle desktop mode
                    inst.desktopMode = !inst.desktopMode;
                    inst.session.getSettings().setUserAgentMode(inst.desktopMode
                        ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                        : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
                    inst.session.getSettings().setViewportMode(inst.desktopMode
                        ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                        : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
                    inst.session.reload();
                    break;
                case 4: // zoom in
                    inst.zoomPercent = Math.min(200, inst.zoomPercent + 15);
                    if (sRuntime != null) {
                        sRuntime.getSettings().setAutomaticFontSizeAdjustment(false);
                        sRuntime.getSettings().setFontSizeFactor(inst.zoomPercent / 100.0f);
                    }
                    break;
                case 5: // zoom out
                    inst.zoomPercent = Math.max(55, inst.zoomPercent - 15);
                    if (sRuntime != null) {
                        sRuntime.getSettings().setAutomaticFontSizeAdjustment(false);
                        sRuntime.getSettings().setFontSizeFactor(inst.zoomPercent / 100.0f);
                    }
                    break;
                case 6: // reset zoom
                    inst.zoomPercent = 100;
                    if (sRuntime != null) {
                        sRuntime.getSettings().setFontSizeFactor(1.0f);
                    }
                    break;
                default:
                    break;
            }
        });
    }

    public static void setQtSuspended(boolean suspended) {
        if (sQtSuspended == suspended) return;
        sQtSuspended = suspended;
        sMain.post(() -> {
            for (DockGeckoInstance inst : sDocks.values()) {
                applyEffectiveVisibility(inst);
            }
        });
    }

    public static void onActivityPaused(boolean paused) {
        sActivityPaused = paused;
        sMain.post(() -> {
            for (DockGeckoInstance inst : sDocks.values()) {
                applyEffectiveVisibility(inst);
            }
        });
    }

    public static void destroy(long id) {
        sMain.post(() -> {
            DockGeckoInstance inst = sDocks.remove(id);
            if (inst == null) return;
            inst.destroyed = true;
            if (inst.geckoView != null) {
                try { inst.geckoView.releaseSession(); } catch (Throwable ignored) {}
                ViewGroup p = (ViewGroup) inst.geckoView.getParent();
                if (p != null) p.removeView(inst.geckoView);
                inst.geckoView = null;
            }
            if (inst.session != null) {
                try { inst.session.close(); } catch (Throwable ignored) {}
                inst.session = null;
            }
        });
    }

    public static void destroyAll() {
        sMain.post(() -> {
            for (Long id : sDocks.keySet().toArray(new Long[0])) {
                destroy(id);
            }
            if (sOverlayHost != null) {
                ViewGroup p = (ViewGroup) sOverlayHost.getParent();
                if (p != null) p.removeView(sOverlayHost);
                sOverlayHost = null;
            }
        });
    }

    private CustomBrowserDockManager() {}
}
