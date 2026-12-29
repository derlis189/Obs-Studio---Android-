// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import org.obsandroid.port.ThermalBudget.StudioMode;

/** Foreground studio preview. Never change an encoder or the video configuration. */
final class StudioIdle {
    private static final Handler main = new Handler(Looper.getMainLooper());
    static final int PREVIEW_FPS = ThermalBudget.IDLE_FPS;
    private static final long TIMEOUT = 90000;
    private static boolean visible;
    private static volatile StudioMode mode = StudioMode.INTERACTIVE;
    private static long lastInput;
    private static final Runnable check = StudioIdle::check;

    // Camera and web sources may only slow down when there are no outputs.
    static boolean active() { return mode == StudioMode.IDLE; }
    static StudioMode mode() { return mode; }

    static void visible(boolean value) {
        visible = value;
        main.removeCallbacks(check);
        change(StudioMode.INTERACTIVE);
        if (visible) {
            lastInput = SystemClock.uptimeMillis();
            main.postDelayed(check, TIMEOUT);
        }
    }

    static void interact() {
        if (!visible) return;
        lastInput = SystemClock.uptimeMillis();
        change(StudioMode.INTERACTIVE);
    }

    static void outputStarting() {
        if (Looper.myLooper() == Looper.getMainLooper()) interact();
        else main.postAtFrontOfQueue(StudioIdle::interact);
    }

    private static void check() {
        if (!visible) return;
        long remaining = TIMEOUT - (SystemClock.uptimeMillis() - lastInput);
        if (remaining > 0) {
            main.postDelayed(check, remaining);
            return;
        }
        change(ThermalBudget.unattendedMode(CaptureService.outputBusy(),
                FloatingSceneOverlay.isExpanded(), CaptureService.hasActiveUvc()));
        // Catch remote/plugin operations that do not send a Qt keepalive without tight 500ms polling.
        main.postDelayed(check, 2000);
    }

    private static void change(StudioMode next) {
        if (mode == next) return;
        boolean wasIdle = active();
        mode = next;
        if (wasIdle != active()) {
            ThermalController.refreshPreview();
            CaptureService.pacePreview(active());
            CustomBrowserDockManager.previewIdle(active());
        } else {
            ThermalController.refreshDisplayOnly();
        }
        Log.i("ObsStudioIdle", "mode=" + next + " preview=" + ThermalController.previewFpsLimit());
    }
}
