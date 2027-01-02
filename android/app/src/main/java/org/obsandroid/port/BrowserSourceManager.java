// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BrowserSourceManager {
    private static final String TAG = "ObsBrowserSource";
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Map<Long, BrowserInstance> sInstances = new ConcurrentHashMap<>();
    private static volatile int sThermalFpsCap = 60;
    private static String audioScript;
    private static final IdleWorkers[] sCapturePool = {
        new IdleWorkers("OBS-BrowserCap0"), new IdleWorkers("OBS-BrowserCap1")
    };

    private static Handler captureHandlerFor(long id) {
        return sCapturePool[(int) (Math.abs(id) & 1L)].handler();
    }

    private static final Runnable releaseUnusedWorkers = () -> {
        for (int index = 0; index < sCapturePool.length; index++) {
            boolean used = false;
            for (BrowserInstance inst : sInstances.values()) {
                if ((inst.id & 1L) == index && (inst.displayReader != null || inst.capturePending)) {
                    used = true;
                    break;
                }
            }
            if (!used) sCapturePool[index].releaseHandler();
        }
    };

    // Only the UI thread changes visibility. ImageReader can be called at
    // display rate, so it should not allocate an iterator per notification.
    private static volatile int activeVisibleBrowserCount = 1;
    private static void refreshActiveCount() {
        int n = 0;
        for (BrowserInstance bi : sInstances.values()) {
            if (bi != null && !bi.destroyed && bi.captureActive()) n++;
        }
        activeVisibleBrowserCount = Math.max(1, n);
    }

    static void trimMemory(boolean critical) {
        if (sInstances.isEmpty()) return;
        sMain.post(() -> {
            for (BrowserInstance inst : sInstances.values()) {
                if (inst == null || inst.destroyed || inst.webView == null) continue;
                try {
                    if (critical && !inst.captureActive() && inst.pausePageWhenHidden) {
                        inst.webView.onPause();
                        if (inst.presentation != null) {
                            sMain.removeCallbacks(inst.releaseHiddenDisplay);
                            inst.releaseHiddenDisplay.run();
                        }
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static final class BrowserInstance {
        final long id;
        final Object frameLock = new Object();
        FirefoxPage webView;
        Bitmap bitmap;
        Presentation presentation;
        FrameLayout presentationRoot;
        VirtualDisplay virtualDisplay;
        volatile ImageReader displayReader;
        LatestImagePump hardwarePump;
        boolean hardwareRejected;
        boolean useDefaultRefresh;
        boolean drawDrivenCopy;
        long framesAtAttach;
        int surfaceWidth;
        int surfaceHeight;
        int requestedDisplayHz;
        volatile float displayHz;
        final int[] windowLocation = new int[2];
        final Rect copyBounds = new Rect();
        volatile boolean surfaceZeroCopy;
        volatile boolean vtuberAlphaPack;
        volatile boolean capturePending;
        volatile int captureFailures;
        volatile long capturedFrames;
        final BrowserFrameGate frameGate = new BrowserFrameGate();
        final AtomicBoolean tickQueued = new AtomicBoolean();
        volatile long nextCaptureAtMs;
        long lastCaptureReportMs;
        volatile long lastCaptureWarningMs;
        final SourceWorkBudget workBudget = new SourceWorkBudget();
        final SourceWorkBudget hardwareBudget = new SourceWorkBudget();
        volatile float captureScale = 1;
        volatile boolean adaptiveCapture = true;
        volatile int captureIntervalMs = 34;
        volatile int capturedWidth, capturedHeight;
        long nextScaleQueryMs;
        String url = "";
        String customCss = "";
        int width = 1280;
        int height = 720;
        volatile int fps = 30;
        boolean transparent = true;
        volatile boolean captureAudio;
        PageAudioBridge audioBridge;
        volatile boolean visible = true;
        volatile boolean interacting = false;
        boolean pausePageWhenHidden;
        volatile boolean destroyed = false;
        Dialog interactDialog;
        Runnable onPageReady;
        org.json.JSONObject inlineDocument;

        void loadPage() {
            inlineDocument = null;
            if (!url.startsWith("obs-html:")) {
                webView.loadUrl(url);
                return;
            }
            try {
                inlineDocument = new org.json.JSONObject(url.substring(9));
                org.json.JSONObject font = inlineDocument.optJSONObject("font");
                String css = "html,body{background:transparent;margin:0}body{";
                if (font != null) {
                    String family = font.optString("face", "sans-serif").replace("\\", "\\\\")
                        .replace("'", "\\'").replace("\n", "").replace("\r", "");
                    int flags = font.optInt("flags", 0);
                    css += "font-family:'" + family + "';font-size:" + Math.max(1, Math.min(512, font.optInt("size", 32))) + "pt;"
                        + ((flags & 1) != 0 ? "font-weight:bold;" : "")
                        + ((flags & 2) != 0 ? "font-style:italic;" : "")
                        + ((flags & 12) != 0 ? "text-decoration:" + ((flags & 4) != 0 ? "underline " : "")
                            + ((flags & 8) != 0 ? "line-through" : "") + ";" : "");
                }
                if (inlineDocument.optBoolean("auto_size")) css += "display:inline-block;width:max-content;max-width:3840px;";
                css += "}";
                String base = inlineDocument.optString("base_url", "about:blank");
                // HTML Source is a document renderer. Keep page scripts and the
                // browser OBS-control API disabled while using native JS for sizing.
                String prefix = "<meta name='viewport' content='width=" + width + ",initial-scale="
                    + (1f / webView.getResources().getDisplayMetrics().density) + "'>"
                    + "<meta http-equiv='Content-Security-Policy' content=\"script-src 'none';object-src 'none'\">"
                    + "<style>" + css + "</style>";
                // Gecko composites onto opaque white. Use two synchronized backgrounds
                // for script-free HTML so the native consumer can reconstruct alpha.
                String doc = "<base href='" + android.text.TextUtils.htmlEncode(base) + "'>"
                    + prefix + inlineDocument.optString("html");
                String escaped = android.text.TextUtils.htmlEncode(doc);
                String pair = prefix + "<style>html,body{width:100%;height:100%;overflow:hidden}"
                    + "iframe{display:block;width:100%;height:50%;border:0}</style>"
                    + "<iframe style='background:black' srcdoc='" + escaped + "'></iframe>"
                    + "<iframe style='background:white' srcdoc='" + escaped + "'></iframe>";
                webView.loadDataWithBaseURL(base, pair, "text/html", "UTF-8", null);
            } catch (org.json.JSONException error) {
                Log.w(TAG, "Invalid HTML source configuration id=" + id);
                webView.loadUrl("about:blank");
            }
        }

        void measureInlineDocument() {
            if (destroyed || webView == null || inlineDocument == null || !inlineDocument.optBoolean("auto_size")) return;
            final FirefoxPage measuredView = webView;
            final String measuredDocument = url;
            measuredView.evaluateJavascript("(function(){var r=document.createRange();r.selectNodeContents(document.body);"
                + "var b=r.getBoundingClientRect();return [Math.ceil(Math.max(1,b.right)),Math.ceil(Math.max(1,b.bottom))]})()", result -> {
                    if (destroyed || webView != measuredView || !measuredDocument.equals(url)) return;
                    try {
                        org.json.JSONArray size = new org.json.JSONArray(result);
                        int w = Math.max(64, Math.min(3840, size.getInt(0)));
                        int h = Math.max(64, Math.min(2160, size.getInt(1)));
                        if (w == width && h == height) return;
                        width = w; height = h;
                        NativeBridge.setBrowserContentSize(id, w, h);
                        Activity activity = ObsHost.getActiveActivity();
                        if (activity != null && !activity.isFinishing()) ensurePresentation(activity);
                        layoutOffscreen();
                        markFrameChanged();
                    } catch (org.json.JSONException ignored) { }
                });
        }

        final Runnable tickRunnable = new Runnable() {
            @Override
            public void run() {
                tickQueued.set(false);
                if (destroyed || !captureActive() || capturePending || !frameGate.hasFreshFrame()) return;
                long delayMs = nextCaptureAtMs - SystemClock.uptimeMillis();
                if (delayMs > 0) {
                    if (tickQueued.compareAndSet(false, true)) sMain.postDelayed(this, delayMs);
                    return;
                }
                captureFrame();
            }
        };

        BrowserInstance(long id) {
            this.id = id;
        }

        boolean captureActive() { return (id > 0 || vtuberAlphaPack) && (visible || interacting); }

        void markFrameChanged() {
            frameGate.changed();
            scheduleTick();
        }

        void cancelTick() {
            sMain.removeCallbacks(tickRunnable);
            tickQueued.set(false);
        }

        // Retain the Firefox page (cookies, OAuth, WebSockets) while reclaiming
        // 30-66 MB offscreen VirtualDisplay/ImageReader VRAM after a short hidden grace period.
        final Runnable releaseHiddenDisplay = new Runnable() {
            @Override public void run() {
                if (destroyed || id <= 0 || visible || interacting) return;
                if (capturePending) {
                    sMain.postDelayed(this, 250);
                    return;
                }
                releasePresentation();
                releaseBuffers();
                sMain.removeCallbacks(releaseUnusedWorkers);
                sMain.postDelayed(releaseUnusedWorkers, 30000);
            }
        };

        void updateVisibility() {
            refreshActiveCount();
            sMain.removeCallbacks(releaseHiddenDisplay);
            if (id > 0 && !visible && !interacting) {
                sMain.postDelayed(releaseHiddenDisplay, pausePageWhenHidden ? 5000 : 8000);
            } else if (visible && !interacting && presentation == null && webView != null) {
                Activity activity = ObsHost.getActiveActivity();
                if (activity != null && !activity.isFinishing()) ensurePresentation(activity);
            }
            boolean active = visible || interacting;
            if (webView != null) {
                if (active || !pausePageWhenHidden) webView.onResume();
                else webView.onPause();
            }
            if (webView != null) webView.evaluateJavascript("if(window.__obsSourceState)window.__obsSourceState(" + active + ");", null);
            if (webView != null && captureAudio) {
                webView.evaluateJavascript("if(window.__obsAudioCapture)window.__obsAudioCapture.context."
                    + (active ? "resume" : "suspend") + "().catch(function(){});", null);
            }
            if (presentation != null) {
                if (visible && !interacting) presentation.show();
                else presentation.hide();
            }
            if (active) {
                if (id > 0 && !interacting && surfaceZeroCopy && capturedFrames == framesAtAttach) {
                    sMain.removeCallbacks(checkFirstImage);
                    sMain.postDelayed(checkFirstImage, 1500);
                }
                markFrameChanged();
            } else {
                sMain.removeCallbacks(checkFirstImage);
                cancelTick();
                releaseBuffers();
            }
            Log.i(TAG, "Browser capture " + (active ? "active" : "paused") + " id=" + id
                + " frames=" + capturedFrames + " pageKept=" + !pausePageWhenHidden);
        }

        boolean pairedHtml() { return id > 0 && url != null && url.startsWith("obs-html:"); }
        boolean pairedWeb() { return id > 0 && transparent && !pairedHtml() && !interacting; }
        boolean dualFrame() { return pairedHtml() || pairedWeb(); }

        void ensureBuffers(int w, int h) {
            int cw = Math.max(64, Math.min(3840, w));
            int ch = Math.max(64, Math.min(2160, h)) * (dualFrame() ? 2 : 1);
            synchronized (frameLock) {
                if (capturePending) return;
                if (bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() == cw && bitmap.getHeight() == ch) {
                    return;
                }
                if (bitmap != null) {
                    bitmap.recycle();
                    bitmap = null;
                }
                bitmap = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
            }
        }

        void releaseBuffers() {
            synchronized (frameLock) {
                if (capturePending) return; // PixelCopy still owns this bitmap.
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                bitmap = null;
            }
        }

        void releasePresentation() {
            sMain.removeCallbacks(checkFirstImage);
            if (presentationRoot != null && webView != null && webView.getParent() == presentationRoot) {
                presentationRoot.removeView(webView);
            }
            if (presentation != null) presentation.dismiss();
            presentation = null;
            presentationRoot = null;
            if (virtualDisplay != null) virtualDisplay.release();
            virtualDisplay = null;
            ImageReader old = displayReader;
            boolean hadHardware = surfaceZeroCopy;
            displayReader = null;
            displayHz = 0;
            surfaceZeroCopy = false;
            if (hardwarePump != null) hardwarePump.close();
            hardwarePump = null;
            if (old != null) {
                try { old.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
                Handler worker = captureHandlerFor(id);
                if (worker != null && worker.getLooper() != null && worker.getLooper().getThread().isAlive()) {
                    worker.post(() -> {
                        try { old.close(); } catch (Throwable ignored) {}
                        // Ordered before callbacks from any replacement reader.
                        // Retain the last composed image for a seamless resume.
                        if (hadHardware && id > 0 && !destroyed)
                            NativeBridge.releaseBrowserImports(id);
                    });
                } else {
                    try { old.close(); } catch (Throwable ignored) {}
                }
            }
        }

        boolean wantsZeroCopy(Activity activity) {
            if (Build.VERSION.SDK_INT < 29 || interacting) return false;
            if (id < 0) return vtuberAlphaPack;
            return !hardwareRejected;
        }

        // A driver can accept a virtual display without producing a single
        // image. Check once per attachment, never poll an unchanged page.
        final Runnable checkFirstImage = new Runnable() {
            @Override public void run() {
                if (destroyed || id <= 0 || !captureActive() || interacting || displayReader == null
                        || capturedFrames != framesAtAttach || !surfaceZeroCopy) return;
                Activity activity = ObsHost.getActiveActivity();
                if (activity == null || activity.isFinishing()) return;
                if (requestedDisplayHz > 0) {
                    useDefaultRefresh = true;
                    warnCapture("Sin imágenes, reintentando con la frecuencia del sistema");
                } else {
                    hardwareRejected = true;
                    drawDrivenCopy = true;
                    warnCapture("Sin imágenes GPU, reintentando con PixelCopy");
                }
                releasePresentation();
                ensurePresentation(activity);
                layoutOffscreen();
                markFrameChanged();
            }
        };

        int hardwareFps() {
            return SourceWorkBudget.hardwareFps(fps, sThermalFpsCap, activeVisibleBrowserCount,
                    id > 0, displayHz, ThermalController.preserveWebMotion());
        }

        void deliverHardware(ImageReader owner, GpuImageLease lease, long receivedNs) {
            if (owner != displayReader || destroyed || !captureActive() || interacting || Build.VERSION.SDK_INT < 29) return;
            final long startedNs = System.nanoTime();
            try {
                Image image = lease.image;
                int w = image.getWidth(), h = image.getHeight();
                try (HardwareBuffer hb = image.getHardwareBuffer()) {
                    final boolean dual = id > 0 && dualFrame();
                    final int dstW = w;
                    final int dstH = dual ? Math.max(1, h / 2) : h;
                    final int blitMode = dual ? 3 : (transparent ? 4 : 0);
                    if (hb != null && lease.submitted(id < 0
                            ? NativeBridge.pushVtuberHardwareBuffer(-id, hb, width, height, true, lease.allowAsync())
                            : NativeBridge.pushBrowserHardwareBufferMode(id, hb, dstW, dstH, blitMode, lease.allowAsync()))) {
                        capturedWidth = dstW;
                        captureFailures = 0;
                        capturedHeight = dstH;
                        long completedNs = System.nanoTime();
                        hardwareBudget.observe(completedNs - receivedNs, completedNs - startedNs);
                        ++capturedFrames;
                        long now = SystemClock.uptimeMillis();
                        if (capturedFrames == 1 || now - lastCaptureReportMs >= 10000) {
                            lastCaptureReportMs = now;
                            Log.i(TAG, "Zero-copy GPU " + (id < 0 ? "vtuber" : "browser") + " frames id=" + id
                                    + " frames=" + capturedFrames + " cap=" + hardwareFps());
                        }
                        return;
                    }
                }
            } catch (IllegalStateException released) {
                return; // Presentation replaced during delivery.
            }
            if (id <= 0) return; // Alpha-packed VTuber frames require their own shader.
            sMain.post(() -> {
                if (destroyed || owner != displayReader || interacting) return;
                Activity activity = ObsHost.getActiveActivity();
                if (activity == null || activity.isFinishing()) return;
                hardwareRejected = true;
                warnCapture("GPU rechazó la imagen, se usará PixelCopy");
                ensurePresentation(activity);
                markFrameChanged();
            });
        }

        void ensurePresentation(Activity activity) {
            if (interacting || destroyed) return;
            boolean wantZc = wantsZeroCopy(activity);
            float zcScale = (wantZc && id > 0 && adaptiveCapture && !interacting)
                ? Math.max(0.5f, Math.min(1.0f, captureScale))
                : 1.0f;
            int scaledW = (zcScale < 0.99f) ? SourceWorkBudget.captureDimension(width, zcScale) : width;
            int scaledH = (zcScale < 0.99f) ? SourceWorkBudget.captureDimension(height, zcScale) : height;
            int surfW = (id < 0 && vtuberAlphaPack && wantZc) ? Math.min(2560, width * 2) : scaledW;
            int surfH = dualFrame() ? scaledH * 2 : scaledH;
            int displayRequest = wantZc && !useDefaultRefresh && Build.VERSION.SDK_INT >= 34
                    ? SourceWorkBudget.browserDisplayHz(fps, id > 0) : 0;
            if (presentation != null && presentation.isShowing() &&
                    surfaceWidth == surfW && surfaceHeight == surfH && surfaceZeroCopy == wantZc
                    && requestedDisplayHz == displayRequest) return;
            releasePresentation();
            try {
                // Firefox offscreen path: an actual accelerated window
                // on a private display. For opaque sources (e.g. WebRTC video guests) and
                // alpha-packed VTuber WebGL2, use HardwareBuffer zero-copy GPU textures.
                ImageReader createdReader = null;
                boolean actualZc = false;
                if (wantZc && Build.VERSION.SDK_INT >= 29) {
                    try {
                        // One pending image, one GPU fence and two free slots for acquireLatestImage.
                        createdReader = ImageReader.newInstance(surfW, surfH, PixelFormat.RGBA_8888, 4,
                            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
                        actualZc = true;
                    } catch (Throwable ignored) {
                        createdReader = null;
                        actualZc = false;
                    }
                }
                if (createdReader == null) {
                    if (wantZc && id > 0) hardwareRejected = true;
                    surfW = width;
                    surfH = dualFrame() ? height * 2 : height;
                    createdReader = ImageReader.newInstance(surfW, surfH, PixelFormat.RGBA_8888, 3);
                }
                displayReader = createdReader;
                framesAtAttach = capturedFrames;
                surfaceZeroCopy = actualZc;
                if (actualZc) {
                    releaseBuffers(); // Free unused CPU Bitmap RAM immediately in zero-copy mode
                }
                final ImageReader owner = displayReader;
                final Handler worker = captureHandlerFor(id);
                final LatestImagePump pump = actualZc ? new LatestImagePump(worker,
                        (lease, timestamp) -> deliverHardware(owner, lease, timestamp)) : null;
                hardwarePump = pump;
                final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
                owner.setOnImageAvailableListener(reader -> {
                    if (reader != displayReader || destroyed) return;
                    if (pump == null || !captureActive() || interacting) {
                        // No GPU submission. Return the slot without a lease or
                        // a UI wakeup for each unused display frame.
                        try (Image available = reader.acquireLatestImage()) {
                            if (available != null && pump == null && !interacting && captureActive())
                                markFrameChanged();
                        } catch (IllegalStateException ignored) { }
                        return;
                    }
                    // Drain even while PixelCopy is busy, so WebView's render thread stays free.
                    GpuImageLease lease = GpuImageLease.tryAcquire(reader, inFlight, 1);
                    if (lease == null) return;
                    pump.offer(lease, System.nanoTime(), 1_000_000_000L / hardwareFps());
                }, worker);
                DisplayManager manager = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
                // Scale display DPI proportionally with zcScale so CSS pixel layout stays 1:1 while reducing Gralloc VRAM.
                int displayDpi = Math.max(80, Math.round(DisplayMetrics.DENSITY_DEFAULT * (actualZc ? zcScale : 1.0f)));
                int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY |
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
                String name = "OBS Browser " + id;
                if (displayRequest > 0 && Build.VERSION.SDK_INT >= 34) {
                    try {
                        virtualDisplay = manager.createVirtualDisplay(new VirtualDisplayConfig.Builder(
                            name, surfW, surfH, displayDpi).setFlags(flags).setSurface(owner.getSurface())
                            .setRequestedRefreshRate(displayRequest).build());
                        if (virtualDisplay != null && virtualDisplay.getDisplay().getRefreshRate() + 0.1f < fps) {
                            virtualDisplay.release();
                            virtualDisplay = null;
                        }
                    } catch (RuntimeException unsupported) {
                        if (virtualDisplay != null) virtualDisplay.release();
                        virtualDisplay = null;
                    }
                }
                if (virtualDisplay == null)
                    virtualDisplay = manager.createVirtualDisplay(name, surfW, surfH,
                            displayDpi, owner.getSurface(), flags);
                if (virtualDisplay == null) throw new IllegalStateException("VirtualDisplay no disponible");
                requestedDisplayHz = displayRequest;
                displayHz = virtualDisplay.getDisplay().getRefreshRate();
                presentation = new Presentation(activity, virtualDisplay.getDisplay(),
                    android.R.style.Theme_Translucent_NoTitleBar);
                presentation.setCancelable(false);
                Window window = presentation.getWindow();
                if (window == null) throw new IllegalStateException("Ventana de navegador no disponible");
                window.setBackgroundDrawable(new ColorDrawable((actualZc && !transparent) ? Color.BLACK : Color.TRANSPARENT));
                window.setFormat((actualZc && !transparent) ? PixelFormat.RGBA_8888 : PixelFormat.TRANSLUCENT);
                window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED |
                    WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                presentationRoot = new FrameLayout(presentation.getContext());
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                presentationRoot.addView(webView, new FrameLayout.LayoutParams(surfW, surfH));
                presentation.setContentView(presentationRoot);
                presentation.show();
                window.setLayout(surfW, surfH);
                surfaceWidth = surfW;
                surfaceHeight = surfH;
                if (actualZc && id > 0) sMain.postDelayed(checkFirstImage, 1500);
                Log.i(TAG, "Hardware browser window ready id=" + id + " " + surfW + "x" + surfH + " zeroCopy=" + actualZc);
                if (!actualZc) frameGate.changed();
            } catch (RuntimeException failure) {
                releasePresentation();
                warnCapture("No se pudo preparar la captura GPU: " + failure.getClass().getSimpleName());
            }
        }

        void warnCapture(String message) {
            long now = SystemClock.uptimeMillis();
            if (now - lastCaptureWarningMs >= 5000) {
                lastCaptureWarningMs = now;
                Log.w(TAG, "Browser id=" + id + ": " + message);
            }
        }

        void retryCapture() {
            if (destroyed || !captureActive()) return;
            int failures = captureFailures = Math.min(5, captureFailures + 1);
            nextCaptureAtMs = SystemClock.uptimeMillis() + MobilePolicy.retryDelayMs(failures);
            // Reattach the existing page once per incident. Do not reload URLs,
            // recreate user sessions or interrupt a live interaction.
            if (failures == 3 && !interacting) {
                ImageReader owner = displayReader;
                sMain.post(() -> {
                    if (destroyed || !captureActive() || interacting || captureFailures < 3
                            || owner != displayReader || surfaceZeroCopy) return;
                    Activity activity = ObsHost.getActiveActivity();
                    if (activity == null || activity.isFinishing()) return;
                    releasePresentation();
                    ensurePresentation(activity);
                    markFrameChanged();
                });
            }
        }

        void layoutOffscreen() {
            if (webView == null || interacting) return;
            int lw = (surfaceZeroCopy && surfaceWidth > 0)
                ? surfaceWidth
                : ((id < 0 && vtuberAlphaPack && surfaceZeroCopy) ? Math.min(2560, width * 2) : width);
            int lh = (surfaceZeroCopy && surfaceHeight > 0)
                ? surfaceHeight
                : (dualFrame() ? height * 2 : height);
            ViewGroup.LayoutParams lp = webView.getLayoutParams();
            if (lp == null || lp.width != lw || lp.height != lh) {
                webView.setLayoutParams(new FrameLayout.LayoutParams(lw, lh));
            }
            int wSpec = View.MeasureSpec.makeMeasureSpec(lw, View.MeasureSpec.EXACTLY);
            int hSpec = View.MeasureSpec.makeMeasureSpec(lh, View.MeasureSpec.EXACTLY);
            webView.measure(wSpec, hSpec);
            webView.layout(0, 0, lw, lh);
        }

        void injectCustomCss() {
            if (webView == null || destroyed) return;
            String css = customCss != null ? customCss : "";
            if (pairedWeb()) css += "\nhtml:root{position:relative!important;height:50%!important;"
                    + "overflow:hidden!important;background:black!important}"
                    + "html:root>body{height:100%!important;filter:url(#obs-source-alpha)!important}";
            else if (transparent && !pairedHtml() && id > 0)
                css += "\nhtml:root{background-color:#0102fd!important}";
            webView.css(css);
        }

        void captureFrame() {
            if (destroyed || webView == null || capturePending || !captureActive() || !frameGate.hasFreshFrame()) return;
            if (surfaceZeroCopy && !interacting) return;
            try {
                android.app.Activity activity = ObsHost.getActiveActivity();
                if (activity == null || activity.isFinishing()) return;
                if (!interacting) ensurePresentation(activity);
                Window target = interacting && interactDialog != null ? interactDialog.getWindow()
                    : presentation != null ? presentation.getWindow() : null;
                if (target == null || !webView.isAttachedToWindow() ||
                        webView.getWidth() <= 0 || webView.getHeight() <= 0) {
                    retryCapture();
                    scheduleTick();
                    return;
                }
                final Bitmap frameBitmap;
                final boolean dual = dualFrame();
                // PixelCopy scales the result, while FirefoxPage keeps its original
                // CSS viewport. Never scale VTuber's packed alpha or interaction.
                long nowMs = SystemClock.uptimeMillis();
                if (id > 0 && nowMs >= nextScaleQueryMs) {
                    float hint = NativeBridge.getBrowserCaptureScale(id);
                    adaptiveCapture = hint >= 0;
                    captureScale = hint > 0 ? hint : 1;
                    nextScaleQueryMs = nowMs + 100;
                }
                float scale = adaptiveCapture && transparent && id > 0 && !interacting ? captureScale : 1;
                synchronized (frameLock) {
                    if (destroyed || capturePending) return;
                    ensureBuffers(SourceWorkBudget.captureDimension(width, scale), SourceWorkBudget.captureDimension(height, scale));
                    frameBitmap = bitmap;
                    if (frameBitmap == null || frameBitmap.isRecycled()) return;
                    capturePending = true;
                }
                webView.getLocationInWindow(windowLocation);
                copyBounds.set(windowLocation[0], windowLocation[1], windowLocation[0] + webView.getWidth(),
                    windowLocation[1] + webView.getHeight());
                final long copiedRevision = frameGate.revision();
                int activeCount = activeVisibleBrowserCount;
                long baseInterval = workBudget.intervalMs(fps, sThermalFpsCap, activeCount,
                    System.nanoTime(), adaptiveCapture && id > 0);
                captureIntervalMs = (int) baseInterval;
                // Stagger multi-guest captures slightly so multiple PixelCopy calls don't collide on the same vsync
                long stagger = activeCount > 1 ? ((Math.abs(id) % activeCount) * Math.max(4L, baseInterval / (activeCount * 2L))) : 0L;
                nextCaptureAtMs = SystemClock.uptimeMillis() + baseInterval + (capturedFrames == 0 ? stagger : 0L);
                // Copy the window surface, before the virtual display compositor flattens
                // alpha against black. This preserves transparent HTML and captures video/WebGL.
                final long captureStartedNs = System.nanoTime();
                PixelCopy.request(target, copyBounds, frameBitmap, result -> {
                    try {
                        synchronized (frameLock) {
                            if (!destroyed && captureActive() && result == PixelCopy.SUCCESS && !frameBitmap.isRecycled()) {
                                long copyStartedNs = System.nanoTime();
                                boolean accepted = id < 0 ? NativeBridge.pushVtuberBitmap(-id, frameBitmap)
                                    : NativeBridge.pushBrowserBitmap(id, frameBitmap, dual, transparent);
                                long completedNs = System.nanoTime();
                                if (capturedFrames >= 3) workBudget.observe(completedNs - captureStartedNs, completedNs - copyStartedNs);
                                if (accepted) {
                                    captureFailures = 0;
                                    frameGate.delivered(copiedRevision);
                                    capturedWidth = frameBitmap.getWidth();
                                    capturedHeight = frameBitmap.getHeight() / (dual ? 2 : 1);
                                    ++capturedFrames;
                                    long now = SystemClock.uptimeMillis();
                                    if (capturedFrames == 1 || now - lastCaptureReportMs >= 10000) {
                                        lastCaptureReportMs = now;
                                        Log.i(TAG, "GPU browser frames id=" + id + " frames=" + capturedFrames
                                            + " revision=" + copiedRevision + " cap=" + Math.min(fps, sThermalFpsCap));
                                    }
                                } else retryCapture();
                            } else if (!destroyed && result != PixelCopy.SUCCESS) {
                                retryCapture();
                                warnCapture("PixelCopy=" + result);
                            }
                        }
                    } catch (RuntimeException failure) {
                        retryCapture();
                        if (!destroyed) warnCapture("Error al entregar el fotograma GPU");
                    } finally {
                        synchronized (frameLock) {
                            capturePending = false;
                            if (destroyed || !captureActive() || surfaceZeroCopy) releaseBuffers();
                        }
                        scheduleTick();
                    }
                }, captureHandlerFor(id));
            } catch (Throwable t) {
                synchronized (frameLock) {
                    capturePending = false;
                    if (destroyed || !captureActive() || surfaceZeroCopy) releaseBuffers();
                }
                retryCapture();
                warnCapture("Error de captura: " + t.getClass().getSimpleName());
                scheduleTick();
            }
        }

        void scheduleTick() {
            if (!destroyed && (!surfaceZeroCopy || interacting) && captureActive() && !capturePending && frameGate.hasFreshFrame()
                    && tickQueued.compareAndSet(false, true)) {
                sMain.postAtTime(tickRunnable, Math.max(SystemClock.uptimeMillis(), nextCaptureAtMs));
            }
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "deprecation"})
    private static String obsApiScript;

    private static FirefoxPage createFirefoxPage(Activity activity, BrowserInstance inst) {
        FirefoxPage wv = new FirefoxPage(activity);
        if (inst.id > 0 && !inst.url.startsWith("obs-html:")) {
            if (obsApiScript == null) try (java.io.InputStream input = activity.getAssets().open("browser-obs-api.js")) {
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192]; int count;
                while ((count = input.read(chunk)) != -1) bytes.write(chunk, 0, count);
                obsApiScript = bytes.toString("UTF-8");
            } catch (java.io.IOException error) { Log.w(TAG, "OBS browser API unavailable", error); }
            BrowserObsApi.install(wv, () -> !inst.destroyed, obsApiScript);
        }
        wv.setBackgroundColor(inst.transparent ? Color.TRANSPARENT : Color.BLACK);
        wv.sourceId = inst.id;
        wv.getViewTreeObserver().addOnDrawListener(() -> {
            // The private display supplies frame notifications normally. During
            // interaction FirefoxPage belongs to the main dialog's window instead.
            if (inst.interacting || (inst.drawDrivenCopy && !inst.surfaceZeroCopy && inst.visible))
                inst.markFrameChanged();
        });
        wv.finished = () -> {
                inst.injectCustomCss();
                sMain.postDelayed(inst::measureInlineDocument, 100);
                sMain.postDelayed(inst::measureInlineDocument, 500);
                if (inst.customCss != null && !inst.customCss.isEmpty()) {
                    // Re-inject once after SPA chat frameworks (YouTube/Twitch/Kick) finish mounting late styles
                    sMain.postDelayed(() -> {
                        if (!inst.destroyed && inst.webView != null) {
                            inst.injectCustomCss();
                            inst.markFrameChanged();
                        }
                    }, 1500);
                }

                if (inst.onPageReady != null) inst.onPageReady.run();
                inst.markFrameChanged();
        };
        wv.failed = () -> Log.w(TAG, "Firefox load error id=" + inst.id);
        return wv;
    }

    static boolean sameOrigin(Uri a, Uri b) {
        if (a == null || b == null || a.getHost() == null || b.getHost() == null) return false;
        String scheme = a.getScheme();
        boolean secure = "https".equalsIgnoreCase(scheme)
            || ("http".equalsIgnoreCase(scheme) && ("127.0.0.1".equals(a.getHost()) || "localhost".equals(a.getHost())));
        int ap = a.getPort() < 0 ? ("https".equalsIgnoreCase(scheme) ? 443 : 80) : a.getPort();
        int bp = b.getPort() < 0 ? ("https".equalsIgnoreCase(b.getScheme()) ? 443 : 80) : b.getPort();
        return secure && scheme.equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost()) && ap == bp;
    }

    public static void createOrUpdate(long id, String url, int width, int height, int fps,
                                      boolean transparent, String customCss, boolean visible, boolean pausePageWhenHidden, boolean captureAudio) {
        createOrUpdateInternal(id, url, width, height, fps, transparent, customCss, visible, pausePageWhenHidden, captureAudio, false, null);
    }

    private static void createOrUpdateInternal(long id, String url, int width, int height, int fps,
                                               boolean transparent, String customCss, boolean visible, boolean pausePageWhenHidden,
                                               boolean captureAudio, boolean vtuberAlphaPack, java.util.function.Consumer<FirefoxPage> ready) {
        Runnable update = () -> {
            android.app.Activity activity = ObsHost.getActiveActivity();
            if (activity == null || activity.isFinishing()) return;
            BrowserInstance inst = sInstances.get(id);
            boolean isNew = (inst == null);
            if (isNew) {
                inst = new BrowserInstance(id);
                sInstances.put(id, inst);
            }
            inst.width = Math.max(64, Math.min(3840, width));
            inst.height = Math.max(64, Math.min(2160, height));
            inst.fps = Math.max(1, Math.min(60, fps));
            inst.vtuberAlphaPack = vtuberAlphaPack;
            if (ready != null) {
                final BrowserInstance targetInst = inst;
                inst.onPageReady = () -> ready.accept(targetInst.webView);
            }
            boolean audioChanged = inst.captureAudio != captureAudio;
            inst.captureAudio = captureAudio;
            boolean alphaChanged = inst.transparent != transparent;
            inst.transparent = transparent;
            inst.visible = visible;
            inst.pausePageWhenHidden = pausePageWhenHidden;
            String nextCss = customCss != null ? customCss : "";
            boolean cssChanged = !nextCss.equals(inst.customCss);
            inst.customCss = nextCss;
            String targetUrl = (url != null && !url.isEmpty()) ? url : "about:blank";
            boolean urlChanged = isNew || audioChanged || !targetUrl.equals(inst.url);
            if (urlChanged || alphaChanged) {
                inst.hardwareRejected = false;
                inst.captureFailures = 0;
                inst.nextCaptureAtMs = 0;
            }
            inst.url = targetUrl;

            if (inst.webView == null && !visible && pausePageWhenHidden && id > 0) {
                refreshActiveCount();
                return;
            }
            if (captureAudio && audioScript == null) {
                try (java.io.InputStream input = activity.getAssets().open("browser-audio.js")) {
                    java.io.ByteArrayOutputStream scriptBytes = new java.io.ByteArrayOutputStream();
                    byte[] chunk = new byte[4096]; int count;
                    while ((count = input.read(chunk)) != -1) scriptBytes.write(chunk, 0, count);
                    audioScript = scriptBytes.toString("UTF-8");
                } catch (java.io.IOException error) { Log.w(TAG, "Browser audio script unavailable"); }
            }
            if (inst.webView == null) {
                urlChanged = true;
                inst.webView = createFirefoxPage(activity, inst);
                final PageAudioBridge audioBridge = new PageAudioBridge(inst);
                inst.audioBridge = audioBridge;
                inst.webView.audio = audioBridge::pcm;
                inst.webView.audioScript = inst.captureAudio ? audioScript : null;
            } else {
                inst.webView.setBackgroundColor(inst.transparent ? Color.TRANSPARENT : Color.BLACK);
                if (audioChanged) {
                    inst.webView.audioScript = inst.captureAudio ? audioScript : null;
                    inst.audioBridge.reset();
                }
            }

            inst.ensurePresentation(activity);
            inst.layoutOffscreen();

            if (urlChanged) {
                Log.i(TAG, "Loading browser source id=" + id + " (" + inst.width + "x" + inst.height + " @" + inst.fps + "fps) host=" + Uri.parse(targetUrl).getHost());
                inst.audioBridge.reset();
                inst.loadPage();
            } else if (cssChanged || alphaChanged) {
                inst.injectCustomCss();
            }

            inst.updateVisibility();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) update.run();
        else sMain.post(update);
    }

    // Negative IDs reserve an independent namespace for the local VTuber renderer.
    static void createVtuber(long id, String url, int width, int height, int fps, boolean zeroCopyAlphaPack,
                             java.util.function.Consumer<FirefoxPage> ready) {
        createOrUpdateInternal(-id, url, width, height, fps, !zeroCopyAlphaPack, "", true, true, false, zeroCopyAlphaPack, ready);
    }

    public static void requestCaptureRefresh(long id) {
        sMain.post(() -> {
            BrowserInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed || !inst.captureActive()) return;
            inst.nextScaleQueryMs = 0;
            if (id > 0 && !inst.interacting && inst.surfaceZeroCopy && inst.webView != null) {
                float hint = NativeBridge.getBrowserCaptureScale(id);
                inst.adaptiveCapture = hint >= 0;
                float nextScale = hint > 0 ? hint : 1.0f;
                if (Math.abs(nextScale - inst.captureScale) > 0.01f) {
                    inst.captureScale = nextScale;
                    Activity activity = ObsHost.getActiveActivity();
                    if (activity != null && !activity.isFinishing()) {
                        inst.ensurePresentation(activity);
                        inst.layoutOffscreen();
                    }
                }
            }
            inst.markFrameChanged();
        });
    }

    public static void setVisible(long id, boolean visible) {
        sMain.post(() -> {
            BrowserInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed) return;
            inst.visible = visible;
            if (visible && inst.webView == null && id > 0) {
                createOrUpdate(id,inst.url,inst.width,inst.height,inst.fps,inst.transparent,
                    inst.customCss,true,inst.pausePageWhenHidden,inst.captureAudio);
                return;
            }
            inst.updateVisibility();
        });
    }

    static void setThermalFpsCap(int cap) {
        int next = Math.max(1, Math.min(60, cap));
        if (sThermalFpsCap == next) return;
        sThermalFpsCap = next;
        sMain.post(() -> {
            for (BrowserInstance inst : sInstances.values()) inst.scheduleTick();
        });
    }

    private static String sanitizedTargetSummary(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return "empty";
        if (rawUrl.startsWith("obs-html:")) return "obs-html";
        if (rawUrl.startsWith("file://")) return "local-file";
        try {
            Uri u = Uri.parse(rawUrl);
            String scheme = u.getScheme();
            String host = u.getHost();
            if (host != null && !host.isEmpty()) {
                return (scheme != null ? scheme + "://" : "") + host;
            }
            return scheme != null ? scheme : "unknown";
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    static org.json.JSONObject getDiagnosticSnapshot() {
        org.json.JSONObject snap = new org.json.JSONObject();
        try {
            int total = 0;
            int active = 0;
            org.json.JSONArray items = new org.json.JSONArray();
            for (BrowserInstance inst : sInstances.values()) {
                if (inst == null || inst.destroyed || inst.id <= 0) continue;
                total++;
                if (inst.captureActive()) active++;
                if (items.length() < 12) {
                    boolean gpu = inst.surfaceZeroCopy && !inst.interacting;
                    org.json.JSONObject item = new org.json.JSONObject();
                    item.put("id", inst.id);
                    item.put("target", sanitizedTargetSummary(inst.url));
                    item.put("logicalSize", inst.width + "x" + inst.height);
                    item.put("capturedSize", inst.capturedWidth + "x" + inst.capturedHeight);
                    item.put("fps", inst.fps);
                    item.put("visible", inst.visible);
                    item.put("interacting", inst.interacting);
                    item.put("transparent", inst.transparent);
                    item.put("captureAudio", inst.captureAudio);
                    item.put("path", gpu ? "hardware_buffer" : "pixel_copy");
                    item.put("hardwareRejected", inst.hardwareRejected);
                    item.put("scale", inst.captureScale);
                    item.put("displayHz", inst.displayHz);
                    item.put("frames", inst.capturedFrames);
                    item.put("failures", inst.captureFailures);
                    items.put(item);
                }
            }
            snap.put("totalBrowserSources", total);
            snap.put("activeBrowserSources", active);
            snap.put("thermalFpsCap", sThermalFpsCap);
            snap.put("instances", items);
        } catch (Throwable ignored) {}
        return snap;
    }

    static org.json.JSONArray performanceStats() {
        org.json.JSONArray result = new org.json.JSONArray();
        for (BrowserInstance inst : sInstances.values()) {
            if (result.length() >= 12) break;
            if (inst.destroyed || !inst.captureActive()) continue;
            boolean gpu = inst.surfaceZeroCopy && !inst.interacting;
            SourceWorkBudget budget = gpu ? inst.hardwareBudget : inst.workBudget;
            org.json.JSONObject item = new org.json.JSONObject();
            try {
                item.put("id", inst.id);
                item.put("path", gpu ? "hardware_buffer" : "pixel_copy");
                item.put("display_hz", inst.displayHz);
                item.put("scale", inst.captureScale);
                item.put("interval_ms", gpu ? 1000.0 / inst.hardwareFps() : inst.captureIntervalMs);
                item.put("service_ms", budget.serviceMs());
                item.put("copy_ms", budget.workMs());
                item.put("samples", budget.samples());
                item.put("frames", inst.capturedFrames);
                item.put("capture_width", inst.capturedWidth);
                item.put("capture_height", inst.capturedHeight);
                result.put(item);
            } catch (org.json.JSONException ignored) { }
        }
        return result;
    }

    public static void reload(long id, boolean noCache) {
        sMain.post(() -> {
            BrowserInstance inst = sInstances.get(id);
            if (inst == null || inst.destroyed || inst.webView == null) return;
            if (noCache && !inst.pairedHtml()) { inst.webView.reload(); return; }
            if (inst.url != null && !inst.url.isEmpty()) {
                inst.loadPage();
            } else {
                inst.webView.reload();
            }
        });
    }

    public static void interact(long id) {
        sMain.post(() -> {
            android.app.Activity activity = ObsHost.getActiveActivity();
            BrowserInstance inst = sInstances.get(id);
            if (activity == null || activity.isFinishing() || inst == null || inst.destroyed || inst.webView == null) {
                return;
            }
            if (inst.interactDialog != null && inst.interactDialog.isShowing()) {
                return;
            }

            float density = activity.getResources().getDisplayMetrics().density;
            int pad = Math.round(8 * density);

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.parseColor("#1D1F27"));

            LinearLayout topBar = new LinearLayout(activity);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);
            topBar.setPadding(pad, Math.round(4 * density), pad, Math.round(4 * density));
            topBar.setBackgroundColor(Color.parseColor("#2A2E39"));

            TextView title = new TextView(activity);
            String hostOnly = null;
            if (inst.url != null && !inst.url.isEmpty()) {
                try { hostOnly = Uri.parse(inst.url).getHost(); } catch (Throwable ignored) {}
            }
            String fallbackTitle = ObsLanguage.t(activity, "Navegador", "Navegador", "Browser");
            title.setText(ObsLanguage.t(activity, "Interactuar: ", "Interagir: ", "Interact: ")
                + (hostOnly != null && !hostOnly.isEmpty() ? hostOnly : fallbackTitle));
            title.setTextColor(Color.WHITE);
            title.setSingleLine(true);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setTextSize(14f);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            topBar.addView(title, titleLp);

            Button backBtn = new Button(activity);
            backBtn.setText("←");
            backBtn.setContentDescription(ObsLanguage.t(activity, "Atrás", "Voltar", "Back"));
            backBtn.setOnClickListener(v -> {
                if (inst.webView != null && inst.webView.canGoBack()) inst.webView.goBack();
            });
            topBar.addView(backBtn);

            Button reloadBtn = new Button(activity);
            reloadBtn.setText(ObsLanguage.t(activity, "Recargar", "Recarregar", "Reload"));
            reloadBtn.setOnClickListener(v -> {
                if (inst.webView != null) inst.webView.reload();
            });
            topBar.addView(reloadBtn);

            Button closeBtn = new Button(activity);
            closeBtn.setText(ObsLanguage.t(activity, "Cerrar", "Fechar", "Close"));
            topBar.addView(closeBtn);

            root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout webSlot = new FrameLayout(activity);
            webSlot.setBackgroundColor(Color.parseColor("#12141A"));
            root.addView(webSlot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            ViewGroup parent = (ViewGroup) inst.webView.getParent();
            if (parent != null) parent.removeView(inst.webView);
            inst.interacting = true;
            inst.injectCustomCss();
            if (inst.presentation != null) inst.presentation.hide();
            inst.webView.setFocusable(true);
            inst.webView.setFocusableInTouchMode(true);
            webSlot.addView(inst.webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            Dialog dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(root);
            dialog.setCancelable(true);
            closeBtn.setOnClickListener(v -> dialog.dismiss());

            dialog.setOnDismissListener(d -> {
                inst.interactDialog = null;
                inst.interacting = false;
                if (!inst.destroyed && inst.webView != null) {
                    ViewGroup curParent = (ViewGroup) inst.webView.getParent();
                    if (curParent != null) curParent.removeView(inst.webView);
                    inst.webView.setFocusable(false);
                    inst.webView.setFocusableInTouchMode(false);
                    inst.releasePresentation();
                    inst.ensurePresentation(activity);
                    inst.layoutOffscreen();
                    inst.injectCustomCss();
                    inst.updateVisibility();
                }
                ObsHost.reapplyImmersiveMode(activity);
            });

            Window w = dialog.getWindow();
            if (w != null) {
                DisplayMetrics dm = activity.getResources().getDisplayMetrics();
                w.setLayout(Math.round(dm.widthPixels * 0.92f), Math.round(dm.heightPixels * 0.90f));
                w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            inst.interactDialog = dialog;
            dialog.show();
            inst.updateVisibility();
        });
    }

    private static void destroyOnMain(long id) {
        BrowserInstance inst = sInstances.remove(id);
        if (inst == null) return;
        refreshActiveCount();
        synchronized (inst.frameLock) {
            inst.destroyed = true;
        }
        inst.cancelTick();
        sMain.removeCallbacks(inst.releaseHiddenDisplay);
        sMain.removeCallbacks(releaseUnusedWorkers);
        sMain.postDelayed(releaseUnusedWorkers, 30000);
        if (inst.interactDialog != null && inst.interactDialog.isShowing()) {
            inst.interactDialog.dismiss();
            inst.interactDialog = null;
        }
        inst.releasePresentation();
        if (inst.webView != null) {
            ViewGroup parent = (ViewGroup) inst.webView.getParent();
            if (parent != null) parent.removeView(inst.webView);
            inst.webView.stopLoading();
            inst.webView.loadUrl("about:blank");
            inst.webView.destroy();
            inst.webView = null;
        }
        synchronized (inst.frameLock) {
            if (!inst.capturePending) inst.releaseBuffers();
        }
    }

    public static void destroy(long id) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyOnMain(id);
        } else {
            sMain.post(() -> destroyOnMain(id));
        }
    }

    public static void destroyAll() {
        Runnable task = () -> {
            for (Long id : new HashMap<>(sInstances).keySet()) {
                destroyOnMain(id);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
            return;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        sMain.post(() -> {
            try { task.run(); }
            finally { latch.countDown(); }
        });
        try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // The page receives only a bounded PCM sink for its own source: no files,
    // navigation, credentials, or application control are exposed to JavaScript.
    private static final class PageAudioBridge {
        final BrowserInstance instance;
        long base, frames, lastDelivery, nextAllowed;
        int previousRate;
        byte[] reusablePcm;
        byte[] encodedPcm;
        PageAudioBridge(BrowserInstance instance) { this.instance = instance; }
        synchronized void reset() { base = frames = lastDelivery = nextAllowed = 0; }
        synchronized void pcmBinary(byte[] packet) {
            if (!instance.captureAudio || instance.destroyed || !instance.captureActive() || instance.id <= 0
                    || packet == null || packet.length < 136 || packet.length > 8200) return;
            int sampleRate = (packet[0] & 0xFF) | ((packet[1] & 0xFF) << 8)
                    | ((packet[2] & 0xFF) << 16) | ((packet[3] & 0xFF) << 24);
            int channels = (packet[4] & 0xFF) | ((packet[5] & 0xFF) << 8)
                    | ((packet[6] & 0xFF) << 16) | ((packet[7] & 0xFF) << 24);
            int pcmLen = packet.length - 8;
            if (sampleRate < 8000 || sampleRate > 96000 || channels < 1 || channels > 2
                    || pcmLen % (channels * 2) != 0) return;
            if (reusablePcm == null || reusablePcm.length != pcmLen) reusablePcm = new byte[pcmLen];
            System.arraycopy(packet, 8, reusablePcm, 0, pcmLen);
            deliverPcm(reusablePcm, sampleRate, channels);
        }
        public synchronized void pcm(String encoded, int sampleRate, int channels) {
            if (!instance.captureAudio || instance.destroyed || !instance.captureActive() || instance.id <= 0
                    || encoded == null || encoded.length() > 12000 || sampleRate < 8000 || sampleRate > 96000
                    || channels < 1 || channels > 2) return;
            try {
                // The page bridge sends padded standard Base64. JNI consumes each
                // block synchronously, so this source can reuse both arrays.
                int n = encoded.length();
                if (n < 4 || n % 4 != 0) return;
                int bytes = n / 4 * 3 - (encoded.endsWith("==") ? 2 : encoded.endsWith("=") ? 1 : 0);
                if (bytes < 128 || bytes > 8192 || bytes % (channels * 2) != 0) return;
                if (encodedPcm == null || encodedPcm.length != n) encodedPcm = new byte[n];
                for (int i = 0; i < n; ++i) {
                    char c = encoded.charAt(i);
                    if (c > 127) return;
                    encodedPcm[i] = (byte)c;
                }
                if (reusablePcm == null || reusablePcm.length != bytes) reusablePcm = new byte[bytes];
                if (Base64.getDecoder().decode(encodedPcm, reusablePcm) == bytes)
                    deliverPcm(reusablePcm, sampleRate, channels);
            } catch (IllegalArgumentException ignored) { }
        }
        private void deliverPcm(byte[] pcm, int sampleRate, int channels) {
            long now = System.nanoTime();
            if (now + 100_000_000L < nextAllowed) return;
            int count = pcm.length / (channels * 2);
            long duration = count * 1_000_000_000L / sampleRate;
            nextAllowed = Math.max(now - 100_000_000L, nextAllowed) + duration;
            if (base == 0 || sampleRate != previousRate || now - lastDelivery > 250_000_000L) {
                base = now - duration; frames = 0; previousRate = sampleRate;
            }
            long timestamp = base + frames * 1_000_000_000L / sampleRate;
            NativeBridge.pushBrowserAudio(instance.id, pcm, channels, sampleRate, timestamp);
            frames += count; lastDelivery = now;
        }
    }

    private BrowserSourceManager() {}
}
