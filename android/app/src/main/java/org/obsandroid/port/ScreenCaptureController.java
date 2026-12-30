// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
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
    static final int REQUEST_CODE_RECORD_AUDIO = 203;
    // Flags from notify_screen_configuration in android-sources.cpp.
    private static final int AUDIO = 1, VISIBLE = 2, KEEP = 4, PRESENT = 8, MODE_FULLSCREEN = 16;
    private static boolean videoVisible, keepSession, hasSource;
    private static boolean videoRequested;
    private static boolean playbackRequested;
    private static boolean videoWithAudio;
    private static boolean sourceVideoRequested = true;
    private static boolean sourceAudio;
    private static int sourceMaxDimension;
    private static int sourceCaptureMode;
    private static int configuredCaptureMode;
    private static volatile int maxDimension = 1920;
    private static volatile String playbackSpec = "7:0:1";
    private static volatile String lastState = "stopped";

    private static boolean pendingAfterRecordAudio;
    private static boolean pendingRecordAudioVideo;
    private static boolean pendingRecordAudioCaptureAudio;
    private static int pendingRecordAudioMaxDim;
    private static int pendingRecordAudioMode;

    private ScreenCaptureController() {}

    public static synchronized void configure(Context context, int kind, boolean enabled, int flags, int maxDim) {
        configure(context, kind, enabled, flags, maxDim, null);
    }

    public static synchronized void configure(Context context, int kind, boolean enabled, int flags, int maxDim, String spec) {
        if (kind == 2) {
            boolean wasEnabled = videoRequested;
            videoRequested = enabled;
            videoWithAudio = (flags & AUDIO) != 0;
            videoVisible = (flags & VISIBLE) != 0;
            keepSession = (flags & KEEP) != 0;
            hasSource = (flags & PRESENT) != 0;
            configuredCaptureMode = (flags & MODE_FULLSCREEN) != 0 ? 1 : 0;
            if (wasEnabled || !hasSource) manualRequest = false;
        } else {
            playbackRequested = enabled;
            if (spec != null && !spec.isEmpty()) {
                playbackSpec = AudioCaptureController.normalizePlaybackSpec(spec);
            }
        }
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
        boolean wantAudio = playbackRequested || (video && videoWithAudio);
        CaptureService.updateProjection(video, wantAudio, maxDimension, retain, playbackSpec);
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
        Context ctx = ObsHost.getAppContext();
        String st = status();
        if ("active".equals(st)) {
            return ObsLanguage.t(ctx,
                "Activa · Captura de pantalla en ejecución (" + maxDimension + "p max · GPU zero-copy)",
                "Ativa · Captura de tela em execução (" + maxDimension + "p máx · GPU zero-copy)",
                "Active · Screen capture running (" + maxDimension + "p max · GPU zero-copy)");
        }
        if ("requesting".equals(st) || "starting".equals(st)) {
            return ObsLanguage.t(ctx,
                "Solicitando permiso de captura de pantalla al sistema...",
                "Solicitando permissão de captura de tela ao sistema...",
                "Requesting screen capture permission from system...");
        }
        if ("denied".equals(st)) {
            return ObsLanguage.t(ctx,
                "Permiso denegado · Pulsa 'Autorizar / Cambiar captura de pantalla' para reintentar.",
                "Permissão negada · Toque em 'Autorizar / Alterar captura de tela' para tentar novamente.",
                "Permission denied · Tap 'Authorize / Change screen capture' to retry.");
        }
        if ("error".equals(st)) {
            return ObsLanguage.t(ctx,
                "Error al iniciar captura · Pulsa 'Autorizar / Cambiar captura de pantalla' para reintentar.",
                "Erro ao iniciar captura · Toque em 'Autorizar / Alterar captura de tela' para tentar novamente.",
                "Error starting capture · Tap 'Authorize / Change screen capture' to retry.");
        }
        if ("needs_permission".equals(st)) {
            return ObsLanguage.t(ctx,
                "Esperando autorización · Pulsa 'Autorizar / Cambiar captura de pantalla' para comenzar.",
                "Aguardando autorização · Toque em 'Autorizar / Alterar captura de tela' para começar.",
                "Awaiting authorization · Tap 'Authorize / Change screen capture' to begin.");
        }
        return ObsLanguage.t(ctx,
            "Detenida · Pulsa 'Autorizar / Cambiar captura de pantalla' para iniciar.",
            "Parada · Toque em 'Autorizar / Alterar captura de tela' para iniciar.",
            "Stopped · Tap 'Authorize / Change screen capture' to start.");
    }

    public static String playbackStatusDescription(Context context) {
        Context ctx = context != null ? context : ObsHost.getAppContext();
        if (Build.VERSION.SDK_INT < 29) {
            return ObsLanguage.t(ctx,
                "No compatible · Android 10 o superior es necesario para capturar audio interno.",
                "Incompatível · Android 10 ou superior é necessário para capturar áudio interno.",
                "Unsupported · Android 10 or higher is required for internal audio capture.");
        }
        String activeSummary = AudioCaptureController.playbackActiveSummary(ctx);
        if (!activeSummary.isEmpty()) {
            return activeSummary;
        }
        boolean hasRecordPerm = ctx == null
            || ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!hasRecordPerm) {
            return ObsLanguage.t(ctx,
                "Falta permiso de audio (RECORD_AUDIO) · Pulsa 'Autorizar / Reconectar audio interno'.",
                "Falta permissão de áudio (RECORD_AUDIO) · Toque em 'Autorizar / Reconectar áudio interno'.",
                "Audio permission required (RECORD_AUDIO) · Tap 'Authorize / Reconnect internal audio'.");
        }
        String st = status();
        if ("active".equals(st)) {
            return playbackRequested
                ? ObsLanguage.t(ctx,
                    "Iniciando captura de audio interno sobre la proyección activa...",
                    "Iniciando captura de áudio interno na projeção ativa...",
                    "Starting internal audio capture on active projection...")
                : ObsLanguage.t(ctx,
                    "Detenido · Activa 'Captura activa' o pulsa 'Autorizar / Reconectar audio interno'.",
                    "Parado · Ative 'Captura ativa' ou toque em 'Autorizar / Reconectar áudio interno'.",
                    "Stopped · Enable 'Capture active' or tap 'Authorize / Reconnect internal audio'.");
        }
        if ("requesting".equals(st) || "starting".equals(st)) {
            return ObsLanguage.t(ctx,
                "Solicitando permiso de captura al sistema...",
                "Solicitando permissão de captura ao sistema...",
                "Requesting capture permission from system...");
        }
        if ("denied".equals(st)) {
            return ObsLanguage.t(ctx,
                "Permiso denegado · Pulsa 'Autorizar / Reconectar audio interno' para reintentar.",
                "Permissão negada · Toque em 'Autorizar / Reconectar áudio interno' para tentar novamente.",
                "Permission denied · Tap 'Authorize / Reconnect internal audio' to retry.");
        }
        if ("error".equals(st)) {
            return ObsLanguage.t(ctx,
                "Error al iniciar audio interno · Pulsa 'Autorizar / Reconectar audio interno' para reintentar.",
                "Erro ao iniciar áudio interno · Toque em 'Autorizar / Reconectar áudio interno' para tentar novamente.",
                "Error starting internal audio · Tap 'Authorize / Reconnect internal audio' to retry.");
        }
        if ("needs_permission".equals(st) || playbackRequested) {
            return ObsLanguage.t(ctx,
                "Esperando autorización · Pulsa 'Autorizar / Reconectar audio interno' para comenzar.",
                "Aguardando autorização · Toque em 'Autorizar / Reconectar áudio interno' para começar.",
                "Awaiting authorization · Tap 'Authorize / Reconnect internal audio' to begin.");
        }
        return ObsLanguage.t(ctx,
            "Detenido · Pulsa 'Autorizar / Reconectar audio interno' para iniciar.",
            "Parado · Toque em 'Autorizar / Reconectar áudio interno' para iniciar.",
            "Stopped · Tap 'Authorize / Reconnect internal audio' to start.");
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
        final boolean wantVideo;
        final boolean wantAudio;
        synchronized (ScreenCaptureController.class) {
            wantVideo = (videoRequested && videoVisible) || !playbackRequested;
            wantAudio = playbackRequested || audio;
        }
        request(activity, wantVideo, wantAudio, 0, wantVideo ? -1 : 1);
    }

    public static void requestWithMode(Activity activity, int captureMode) {
        request(activity, true, audio, 0, captureMode);
    }

    static void requestFromSource(Activity activity, boolean audio, int maxDim) {
        request(activity, true, audio, maxDim >= 720 && maxDim <= 2560 ? maxDim : 1920, -1);
    }

    static void requestFromSource(Activity activity, boolean audio, int maxDim, int captureMode) {
        request(activity, true, audio, maxDim >= 720 && maxDim <= 2560 ? maxDim : 1920, captureMode);
    }

    static void requestPlaybackFromSource(Activity activity, String spec) {
        if (activity == null) return;
        final String normSpec = AudioCaptureController.normalizePlaybackSpec(spec);
        final boolean wantVideo;
        synchronized (ScreenCaptureController.class) {
            playbackRequested = true;
            playbackSpec = normSpec;
            requested = true;
            audio = true;
            wantVideo = videoRequested && videoVisible;
        }
        MAIN.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (Build.VERSION.SDK_INT < 29) {
                Toast.makeText(activity, ObsLanguage.t(activity,
                    "La captura de audio interno requiere Android 10 o superior.",
                    "A captura de áudio interno requer Android 10 ou superior.",
                    "Internal audio capture requires Android 10 or higher."), Toast.LENGTH_LONG).show();
                return;
            }
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                synchronized (ScreenCaptureController.class) {
                    pendingAfterRecordAudio = true;
                    pendingRecordAudioVideo = wantVideo;
                    pendingRecordAudioCaptureAudio = true;
                    pendingRecordAudioMaxDim = 0;
                    pendingRecordAudioMode = wantVideo ? -1 : 1;
                }
                if (!CaptureService.screenActive) lastState = "requesting";
                activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_CODE_RECORD_AUDIO);
                return;
            }
            if (CaptureService.screenActive) {
                applyDemand();
                return;
            }
            request(activity, wantVideo, true, 0, wantVideo ? -1 : 1);
        });
    }

    static void onRecordAudioPermissionResult(Activity activity, boolean granted) {
        final boolean hadPending;
        final boolean wantVideo;
        final boolean wantAudio;
        final int maxDim;
        final int mode;
        synchronized (ScreenCaptureController.class) {
            hadPending = pendingAfterRecordAudio;
            wantVideo = pendingRecordAudioVideo;
            wantAudio = pendingRecordAudioCaptureAudio;
            maxDim = pendingRecordAudioMaxDim;
            mode = pendingRecordAudioMode;
            pendingAfterRecordAudio = false;
        }
        if (!hadPending || activity == null) return;
        if (!granted) {
            if (wantVideo) {
                // Screen video can still proceed without internal audio if the user denied RECORD_AUDIO.
                launchProjectionConsent(activity, true, false, maxDim, mode);
            } else {
                if (!CaptureService.screenActive) lastState = "denied";
                Toast.makeText(activity, ObsLanguage.t(activity,
                    "Android requiere el permiso de audio (RECORD_AUDIO) para capturar audio interno.",
                    "O Android exige a permissão de áudio (RECORD_AUDIO) para capturar áudio interno.",
                    "Android requires audio permission (RECORD_AUDIO) to capture internal audio."), Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (CaptureService.screenActive) {
            applyDemand();
            return;
        }
        launchProjectionConsent(activity, wantVideo, wantAudio, maxDim, mode);
    }

    private static void request(Activity activity, boolean captureVideo, boolean captureAudio, int captureMaxDim, int captureMode) {
        if (activity == null) return;
        MAIN.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || requesting) return;
            if ("starting".equals(lastState)) return;
            final boolean needAudio = captureAudio || playbackRequested;
            if (needAudio && Build.VERSION.SDK_INT >= 29
                    && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                synchronized (ScreenCaptureController.class) {
                    pendingAfterRecordAudio = true;
                    pendingRecordAudioVideo = captureVideo;
                    pendingRecordAudioCaptureAudio = needAudio;
                    pendingRecordAudioMaxDim = captureMaxDim;
                    pendingRecordAudioMode = captureMode;
                }
                if (!CaptureService.screenActive) lastState = "requesting";
                activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_CODE_RECORD_AUDIO);
                return;
            }
            launchProjectionConsent(activity, captureVideo, needAudio, captureMaxDim, captureMode);
        });
    }

    private static void launchProjectionConsent(Activity activity, boolean captureVideo, boolean captureAudio, int captureMaxDim, int captureMode) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || requesting) return;
        if ("starting".equals(lastState)) return;
        final int effectiveMode;
        synchronized (ScreenCaptureController.class) {
            // Preserve an explicit request if capture callbacks change while the consent UI is open.
            manualRequest = captureVideo && !videoRequested && (captureMaxDim > 0 || !playbackRequested);
            requested = true;
            requesting = true;
            sourceVideoRequested = captureVideo;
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
                android.media.projection.MediaProjectionConfig cfg = (effectiveMode == 1 || !captureVideo)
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
            Toast.makeText(activity, ObsLanguage.t(activity,
                "No se pudo abrir el permiso de captura. Puedes reintentarlo.",
                "Não foi possível abrir a permissão de captura. Você pode tentar novamente.",
                "Could not open the capture permission dialog. Please try again."), Toast.LENGTH_LONG).show();
        }
    }

    static synchronized void captureStopped(boolean failed) {
        MAIN.removeCallbacks(applyDemand);
        manualRequest = false;
        requested = (videoRequested && videoVisible) || playbackRequested;
        lastState = failed ? "error" : (requested ? "needs_permission" : "stopped");
    }

    static void complete(Activity activity, int resultCode, Intent consent) {
        final boolean granted = resultCode == Activity.RESULT_OK && consent != null;
        final boolean captureVideo;
        final boolean captureAudio;
        final int captureMaxDimension;
        final String spec;
        synchronized (ScreenCaptureController.class) {
            captureVideo = sourceVideoRequested || (videoRequested && videoVisible) || manualRequest;
            captureAudio = sourceMaxDimension == 0 ? (sourceAudio || audio || playbackRequested) : (sourceAudio || playbackRequested);
            captureMaxDimension = sourceMaxDimension == 0 ? maxDimension : sourceMaxDimension;
            spec = playbackSpec;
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
            Toast.makeText(activity, captureVideo
                ? ObsLanguage.t(activity,
                    "Captura sin activar. Puedes reintentarlo desde Pantalla.",
                    "Captura não ativada. Você pode tentar novamente em Tela.",
                    "Capture not enabled. You can retry from Screen properties.")
                : ObsLanguage.t(activity,
                    "Audio interno sin activar. Puedes reintentarlo desde Audio interno.",
                    "Áudio interno não ativado. Você pode tentar novamente em Áudio interno.",
                    "Internal audio not enabled. You can retry from Internal Audio properties."),
                Toast.LENGTH_LONG).show();
            return;
        }
        lastState = "starting";
        try {
            activity.startForegroundService(new Intent(activity, CaptureService.class)
                .setAction(CaptureService.SCREEN)
                .putExtra("resultCode", resultCode)
                .putExtra("consent", consent)
                .putExtra("video", captureVideo)
                .putExtra("audio", captureAudio)
                .putExtra("maxDim", captureMaxDimension)
                .putExtra("playbackSpec", spec));
        } catch (Exception error) {
            if (!CaptureService.screenActive) lastState = "error";
            Log.e("ObsScreenConsent", "Could not start the capture service", error);
            Toast.makeText(activity, ObsLanguage.t(activity,
                "No se pudo iniciar la captura. Puedes reintentarlo.",
                "Não foi possível iniciar a captura. Você pode tentar novamente.",
                "Could not start capture. Please try again."), Toast.LENGTH_LONG).show();
        }
    }
}
