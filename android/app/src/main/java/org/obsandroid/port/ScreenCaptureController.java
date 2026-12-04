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
    private static boolean videoRequested;
    private static boolean playbackRequested;
    private static boolean videoWithAudio;
    private static volatile int maxDimension = 1920;
    private static volatile String lastState = "stopped";

    private ScreenCaptureController() {}

    public static synchronized void configure(Context context, int kind, boolean enabled, boolean wantAudio, int maxDim) {
        if (kind == 2) { videoRequested = enabled; videoWithAudio = wantAudio; }
        else { playbackRequested = enabled; }
        requested = videoRequested || playbackRequested || manualRequest;
        audio = playbackRequested || (videoRequested && videoWithAudio);
        if (maxDim >= 720 && maxDim <= 2560) maxDimension = maxDim;
        if (CaptureService.screenActive) {
            context.startService(new Intent(context, CaptureService.class)
                .setAction(requested ? CaptureService.SCREEN_AUDIO : CaptureService.STOP_SCREEN)
                .putExtra("audio", audio).putExtra("maxDim", maxDimension));
        } else if (!requesting && !"denied".equals(lastState)) {
            lastState = requested ? "needs_permission" : "stopped";
        }
    }

    public static String status() {
        if (CaptureService.screenActive) return "active";
        if (requesting) return "requesting";
        if (!requested) return "stopped";
        return "stopped".equals(lastState) || "active".equals(lastState) ? "needs_permission" : lastState;
    }

    public static void request(Activity activity) {
        if (activity == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || requesting) return;
            if (CaptureService.screenActive) {
                Toast.makeText(activity, "La captura de pantalla ya está activa.", Toast.LENGTH_SHORT).show();
                return;
            }
            synchronized (ScreenCaptureController.class) {
                // Preserve an explicit request if capture callbacks change while the consent UI is open.
                manualRequest = !videoRequested && !playbackRequested;
                requested = true;
                requesting = true;
            }
            lastState = "requesting";
            try {
                activity.startActivity(new Intent(activity, ScreenCapturePermissionActivity.class));
            } catch (Exception error) {
                requesting = false;
                lastState = "error";
                Log.e("ObsScreenConsent", "Could not open the consent activity", error);
                Toast.makeText(activity, "No se pudo abrir el permiso de captura. Puedes reintentarlo.", Toast.LENGTH_LONG).show();
            }
        });
    }

    static void captureStopped(boolean failed) {
        lastState = failed ? "error" : "needs_permission";
    }

    static void complete(Activity activity, int resultCode, Intent consent) {
        requesting = false;
        if (resultCode != Activity.RESULT_OK || consent == null) {
            synchronized (ScreenCaptureController.class) { manualRequest = false; }
            lastState = "denied";
            Toast.makeText(activity, "Captura sin activar. Puedes reintentarlo desde Pantalla.", Toast.LENGTH_LONG).show();
            return;
        }
        lastState = "starting";
        try {
            activity.startForegroundService(new Intent(activity, CaptureService.class)
                .setAction(CaptureService.SCREEN).putExtra("resultCode", resultCode)
                .putExtra("consent", consent).putExtra("audio", audio)
                .putExtra("maxDim", maxDimension));
        } catch (Exception error) {
            lastState = "error";
            Log.e("ObsScreenConsent", "Could not start the capture service", error);
            Toast.makeText(activity, "No se pudo iniciar la captura. Puedes reintentarlo.", Toast.LENGTH_LONG).show();
        }
    }
}
