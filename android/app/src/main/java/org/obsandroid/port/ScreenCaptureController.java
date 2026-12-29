// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

/** Consent is an explicit user action, never a side effect of loading a scene. */
public final class ScreenCaptureController {
    private static volatile boolean requested;
    private static volatile boolean requesting;
    private static boolean manualRequest;
    private static volatile boolean audio;
    static final int REQUEST_CODE = 0x4f42;
    // Flags from notify_screen_configuration in android-sources.cpp.
    private static final int AUDIO = 1, VISIBLE = 2, KEEP = 4, PRESENT = 8, MODE_FULLSCREEN = 16;
    private static boolean videoVisible, keepSession, hasSource;
    private static boolean videoRequested;
    private static boolean playbackRequested;
    private static boolean videoWithAudio;
    private static boolean sourceAudio;
    private static int sourceMaxDimension;
    private static int sourceCaptureMode;
    private static int configuredCaptureMode;
    private static volatile int maxDimension = 1920;
    private static volatile String lastState = "stopped";

    private ScreenCaptureController() {}

    public static synchronized void configure(Context context, int kind, boolean enabled, int flags, int maxDim) {
        if (kind == 2) {
            boolean wasEnabled = videoRequested;
            videoRequested = enabled;
            videoWithAudio = (flags & AUDIO) != 0;
            videoVisible = (flags & VISIBLE) != 0;
            keepSession = (flags & KEEP) != 0;
            hasSource = (flags & PRESENT) != 0;
            configuredCaptureMode = (flags & MODE_FULLSCREEN) != 0 ? 1 : 0;
            if (wasEnabled || !hasSource) manualRequest = false;
        } else playbackRequested = enabled;
        requested = (videoRequested && videoVisible) || playbackRequested || manualRequest;
        audio = playbackRequested || (videoVisible && videoWithAudio);
        if (maxDim >= 720 && maxDim <= 2560) maxDimension = maxDim;
        if (CaptureService.screenActive) {
            // Multiple scenes may hide and show sources in successive callbacks.
            // Coalesce them so a transition cannot revoke the current projection.
            MAIN.removeCallbacks(applyDemand);
            MAIN.postDelayed(applyDemand, videoVisible || playbackRequested ? 0 : 350);
        } else if (!requesting && !"starting".equals(lastState) && !"denied".equals(lastState)) {
            lastState = requested ? "needs_permission" : "stopped";
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable applyDemand = ScreenCaptureController::applyDemand;
    private static synchronized void applyDemand() {
        boolean video = videoVisible && (videoRequested || manualRequest);
        boolean retain = hasSource && keepSession && (videoRequested || manualRequest);
        CaptureService.updateProjection(video, playbackRequested || (video && videoWithAudio),
                maxDimension, retain);
    }

    static synchronized void started() {
        lastState = "active";
        MAIN.removeCallbacks(applyDemand);
        if (hasSource || playbackRequested || !manualRequest) MAIN.post(applyDemand);
    }

    public static String status() {
        if (CaptureService.screenActive) return "active";
        if (requesting) return "requesting";
        if (!requested) return "stopped";
        return "stopped".equals(lastState) || "active".equals(lastState) ? "needs_permission" : lastState;
    }

    public static String statusDescription() {
        String st = status();
        if ("active".equals(st)) {
            return "Activa · Captura de pantalla en ejecución (" + maxDimension + "p max · GPU zero-copy)";
        }
        if ("requesting".equals(st) || "starting".equals(st)) {
            return "Solicitando permiso de captura de pantalla al sistema...";
        }
        if ("denied".equals(st)) {
            return "Permiso denegado · Pulsa 'Autorizar / Cambiar captura de pantalla' para reintentar.";
        }
        if ("error".equals(st)) {
            return "Error al iniciar captura · Pulsa 'Autorizar / Cambiar captura de pantalla' para reintentar.";
        }
        if ("needs_permission".equals(st)) {
            return "Esperando autorización · Pulsa 'Autorizar / Cambiar captura de pantalla' para comenzar.";
        }
        return "Detenida · Pulsa 'Autorizar / Cambiar captura de pantalla' para iniciar.";
    }

    public static void stop(Context context) {
        if (context == null || !CaptureService.screenActive) return;
        MAIN.post(() -> {
            if (!CaptureService.screenActive) return;
            try {
                context.startService(new Intent(context, CaptureService.class)
                    .setAction(CaptureService.STOP_SCREEN));
            } catch (Throwable error) {
                Log.w("ObsScreenConsent", "Could not stop screen capture: " + error.getMessage());
            }
        });
    }

    public static void request(Activity activity) {
        request(activity, false, 0, -1);
    }

    public static void requestWithMode(Activity activity, int captureMode) {
        request(activity, false, 0, captureMode);
    }

    static void requestFromSource(Activity activity, boolean audio, int maxDim) {
        request(activity, audio, maxDim >= 720 && maxDim <= 2560 ? maxDim : 1920, -1);
    }

    static void requestFromSource(Activity activity, boolean audio, int maxDim, int captureMode) {
        request(activity, audio, maxDim >= 720 && maxDim <= 2560 ? maxDim : 1920, captureMode);
    }

    private static void request(Activity activity, boolean captureAudio, int captureMaxDim, int captureMode) {
        if (activity == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || requesting) return;
            if ("starting".equals(lastState)) return;
            final int effectiveMode;
            synchronized (ScreenCaptureController.class) {
                // Preserve an explicit request if capture callbacks change while the consent UI is open.
                manualRequest = !videoRequested && (captureMaxDim > 0 || !playbackRequested);
                requested = true;
                requesting = true;
                sourceAudio = captureAudio;
                sourceMaxDimension = captureMaxDim;
                effectiveMode = captureMode >= 0 ? captureMode : configuredCaptureMode;
                sourceCaptureMode = effectiveMode;
            }
            if (!CaptureService.screenActive) lastState = "requesting";
            try {
                android.media.projection.MediaProjectionManager manager =
                    activity.getSystemService(android.media.projection.MediaProjectionManager.class);
                if (manager == null) throw new IllegalStateException("MediaProjection unavailable");
                Intent consentIntent;
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    android.media.projection.MediaProjectionConfig cfg = (effectiveMode == 1)
                        ? android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
                        : android.media.projection.MediaProjectionConfig.createConfigForUserChoice();
                    consentIntent = manager.createScreenCaptureIntent(cfg);
                } else {
                    consentIntent = manager.createScreenCaptureIntent();
                }
                activity.startActivityForResult(consentIntent, REQUEST_CODE);
            } catch (Exception error) {
                synchronized (ScreenCaptureController.class) {
                    requesting = false;
                    manualRequest = false;
                    sourceMaxDimension = 0;
                }
                if (!CaptureService.screenActive) lastState = "error";
                Log.e("ObsScreenConsent", "Could not open the consent activity", error);
                Toast.makeText(activity, "No se pudo abrir el permiso de captura. Puedes reintentarlo.", Toast.LENGTH_LONG).show();
            }
        });
    }

    static synchronized void captureStopped(boolean failed) {
        MAIN.removeCallbacks(applyDemand);
        manualRequest = false;
        requested = (videoRequested && videoVisible) || playbackRequested;
        lastState = failed ? "error" : (requested ? "needs_permission" : "stopped");
    }

    static void complete(Activity activity, int resultCode, Intent consent) {
        final boolean granted = resultCode == Activity.RESULT_OK && consent != null;
        final boolean captureAudio;
        final int captureMaxDimension;
        synchronized (ScreenCaptureController.class) {
            captureAudio = sourceMaxDimension == 0 ? audio : sourceAudio || playbackRequested;
            captureMaxDimension = sourceMaxDimension == 0 ? maxDimension : sourceMaxDimension;
            sourceMaxDimension = 0;
            requesting = false;
            if (!granted) {
                manualRequest = false;
                requested = (videoRequested && videoVisible) || playbackRequested;
            }
        }
        if (!granted) {
            if (CaptureService.screenActive) {
                // User cancelled re-authorization; keep the existing active projection intact.
                lastState = "active";
                return;
            }
            lastState = "denied";
            Toast.makeText(activity, "Captura sin activar. Puedes reintentarlo desde Pantalla.", Toast.LENGTH_LONG).show();
            return;
        }
        lastState = "starting";
        try {
            activity.startForegroundService(new Intent(activity, CaptureService.class)
                .setAction(CaptureService.SCREEN).putExtra("resultCode", resultCode)
                .putExtra("consent", consent).putExtra("audio", captureAudio)
                .putExtra("maxDim", captureMaxDimension));
        } catch (Exception error) {
            if (!CaptureService.screenActive) lastState = "error";
            Log.e("ObsScreenConsent", "Could not start the capture service", error);
            Toast.makeText(activity, "No se pudo iniciar la captura. Puedes reintentarlo.", Toast.LENGTH_LONG).show();
        }
    }
}
