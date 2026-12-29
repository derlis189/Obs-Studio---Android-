// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

final class ThermalController {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static PowerManager power;
    private static int appliedStatus = -1;
    private static int latestStatus;
    private static long coolSince;
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_ECO_MODE = "thermal_eco_mode";
    private static final String KEY_PROFILE = "mobile_profile";
    private static volatile MobilePolicy.Profile selected = MobilePolicy.Profile.AUTO;
    private static volatile MobilePolicy.Profile automatic = MobilePolicy.Profile.BALANCED;
    private static MobilePolicy predictor = new MobilePolicy();
    private static volatile boolean guarding;
    private static volatile long ramMiB;
    private static volatile int cores, mediaClass;
    private static volatile float headroom = Float.NaN;
    private static volatile int previewLimit = 15;
    private static volatile boolean preserveWebMotion;
    private static boolean mobileAlerts;
    private static int lastAlert;
    static void setMobileAlerts(boolean enabled) {
        mobileAlerts = enabled;
        if (!enabled) lastAlert=0;
        else checkMobileAlert();
    }
    private static void checkMobileAlert() {
        if (!mobileAlerts) return;
        int risk = appliedStatus >= 3 ? 3 : appliedStatus >= 2 ? 2 : guarding ? 1 : 0;
        if (risk > lastAlert) {
            android.app.Activity activity = ObsHost.getActiveActivity();
            if (activity != null) android.widget.Toast.makeText(activity,
                risk >= 3 ? "Calor alto. Android está limitando el rendimiento." :
                risk == 2 ? "Carga térmica moderada. Usa la pantalla negra para reducir la carga." :
                "La temperatura está subiendo. Se limita la vista previa.",
                android.widget.Toast.LENGTH_LONG).show();
        }
        lastAlert = risk;
    }
    private static volatile int browserLimit = 60;
    private static volatile boolean ecoMode = false;
    private static final PowerManager.OnThermalStatusChangedListener LISTENER = ThermalController::onStatus;
    private static volatile boolean pollScheduled = false;
    private static final Runnable POLL = new Runnable() {
        @Override public void run() {
            pollScheduled = false;
            if (power == null) return;
            // Pause 15s Binder headroom polling when studio is backgrounded & idle; OnThermalStatusChangedListener still runs.
            if (!CaptureService.isStudioVisible() && !CaptureService.outputBusy()) {
                return;
            }
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    try { headroom = power.getThermalHeadroom(10); }
                    catch (RuntimeException unavailable) { headroom = Float.NaN; }
                }
                boolean previous = guarding;
                guarding = predictor.poll(SystemClock.elapsedRealtime(), headroom);
                onStatus(power.getCurrentThermalStatus());
                if (previous != guarding) apply(Math.max(0, appliedStatus));
            } catch (RuntimeException ignored) { }
            pollScheduled = true;
            MAIN.postDelayed(this, 15000); // Android requires infrequent headroom requests.
        }
    };

    private static void ensurePollScheduled() {
        if (power != null && !pollScheduled && (CaptureService.isStudioVisible() || CaptureService.outputBusy())) {
            pollScheduled = true;
            MAIN.postDelayed(POLL, 15000);
        }
    }
    private static final Runnable RECOVER = () -> onStatus(latestStatus);

    static boolean isEcoMode() { return ecoMode; }

    static MobilePolicy.Profile profile() {
        return selected == MobilePolicy.Profile.AUTO ? automatic : selected;
    }

    private static void loadProfile(Context context) {
        android.app.ActivityManager am = context.getSystemService(android.app.ActivityManager.class);
        android.app.ActivityManager.MemoryInfo mem = new android.app.ActivityManager.MemoryInfo();
        if (am != null) am.getMemoryInfo(mem);
        ramMiB = mem.totalMem / 1048576L;
        cores = Runtime.getRuntime().availableProcessors();
        mediaClass = Build.VERSION.SDK_INT >= 31 ? Build.VERSION.MEDIA_PERFORMANCE_CLASS : 0;
        automatic = MobilePolicy.automatic(ramMiB, cores, am != null && am.isLowRamDevice(), mediaClass);
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        try {
            selected = MobilePolicy.Profile.valueOf(prefs.getString(KEY_PROFILE,
                prefs.getBoolean(KEY_ECO_MODE, false) ? "ECO" : "AUTO"));
        } catch (IllegalArgumentException invalid) { selected = MobilePolicy.Profile.AUTO; }
        ecoMode = profile() == MobilePolicy.Profile.ECO;
    }

    static String statusJson() {
        org.json.JSONObject j = new org.json.JSONObject();
        try {
            j.put("selected", selected.name()).put("effective", profile().name()).put("automatic", automatic.name())
                .put("ram", ramMiB).put("cores", cores).put("mediaClass", mediaClass)
                .put("thermal", latestStatus).put("guard", guarding).put("preview", previewLimit)
                .put("browser", browserLimit).put("soc", Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE);
            if (Float.isFinite(headroom)) j.put("forecast", headroom);
        } catch (org.json.JSONException ignored) {}
        return j.toString();
    }

    private static void runOnMain(Runnable task) {
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else MAIN.post(task);
    }

    static void setProfile(Context context, String name) {
        selected = MobilePolicy.Profile.valueOf(name);
        boolean changed = ecoMode != (profile() == MobilePolicy.Profile.ECO);
        ecoMode = profile() == MobilePolicy.Profile.ECO;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROFILE, selected.name()).putBoolean(KEY_ECO_MODE, ecoMode).apply();
        runOnMain(() -> apply(Math.max(0, appliedStatus)));
        if (changed && CaptureService.cameraActive && !CaptureService.outputBusy()) {
            try {
                context.getApplicationContext().startService(
                    new android.content.Intent(context.getApplicationContext(), CaptureService.class)
                        .setAction(CaptureService.CAMERA_RECONFIGURE));
            } catch (Throwable ignored) {}
        }
        Log.i("ObsThermal", "Profile " + selected + " effective=" + profile());
    }

    static void start(Context context) {
        final Context appCtx = context != null ? context.getApplicationContext() : null;
        if (appCtx != null) loadProfile(appCtx);
        runOnMain(() -> {
            if (power != null) {
                apply(Math.max(0, appliedStatus));
                return;
            }
            if (appCtx == null) { apply(0); return; }
            power = appCtx.getSystemService(PowerManager.class);
            if (power == null) { apply(0); return; }
            try {
                latestStatus = power.getCurrentThermalStatus();
                apply(latestStatus);
                power.addThermalStatusListener(command -> MAIN.post(command), LISTENER);
                MAIN.post(POLL);
            } catch (RuntimeException error) {
                apply(0);
                Log.w("ObsThermal", "Thermal listener unavailable; using baseline savings");
            }
        });
    }

    private static void onStatus(int status) {
        if (power == null) return;
        latestStatus = Math.max(0, status);
        int effective = ThermalBudget.effectiveStatus(latestStatus, headroom, power.isPowerSaveMode());
        MAIN.removeCallbacks(RECOVER);
        if (effective >= appliedStatus) {
            coolSince = 0;
            if (effective != appliedStatus) apply(effective);
        } else {
            long now = SystemClock.uptimeMillis();
            if (coolSince == 0) coolSince = now;
            long remaining = 20000 - (now - coolSince);
            if (remaining <= 0) { coolSince = 0; apply(effective); }
            else MAIN.postDelayed(RECOVER, remaining);
        }
    }

    static void refreshPreview() {
        runOnMain(() -> {
            ensurePollScheduled();
            apply(Math.max(0, appliedStatus));
        });
    }

    static boolean preserveWebMotion() { return preserveWebMotion; }

    private static void applyDisplayBudget() {
        boolean usb = CaptureService.hasActiveUvc();
        ThermalBudget.StudioMode mode = StudioIdle.mode();
        int status = Math.max(0, appliedStatus);
        previewLimit = MobilePolicy.preview(profile(), status, guarding, usb, mode);
        NativeBridge.setPreviewFpsLimit(previewLimit);
        preserveWebMotion = MobilePolicy.canPreserveWebMotion(profile(), status, guarding, usb, mode);
    }

    static void refreshDisplayOnly() {
        runOnMain(ThermalController::applyDisplayBudget);
    }

    private static void apply(int status) {
        appliedStatus = status;
        checkMobileAlert();
        int effBrowser = MobilePolicy.browser(profile(), status, guarding);
        // Keep real hardware thermal tier separate from manual Eco Mode so Eco Mode
        // never closes ADPF or degrades on-air encoder bitrate on a cool device.
        int hardwareTier = status >= 4 ? 3 : (status >= 3 ? 2 : (status >= 2 ? 1 : 0));
        int auxTier = ecoMode || guarding ? Math.max(hardwareTier, 2) : hardwareTier;
        if (StudioIdle.active() && !CaptureService.hasActiveUvc()) {
            effBrowser = Math.min(effBrowser, StudioIdle.PREVIEW_FPS);
        }
        browserLimit = effBrowser;
        applyDisplayBudget();
        NativeBridge.setThermalTier(hardwareTier);
        BrowserSourceManager.setThermalFpsCap(browserLimit);
        VtuberSourceManager.setThermalFpsCap(browserLimit);
        MediaPipeVtuberTracker.setThermalTier(auxTier);
        LiveGraphicsManager.setThermalTier(auxTier);
        Log.i("ObsThermal", "Auxiliary budget: thermal=" + status + " eco=" + ecoMode
            + " hwTier=" + hardwareTier + " auxTier=" + auxTier
            + " preview=" + previewLimit + " browserCap=" + browserLimit + " outputFPS=unchanged");
    }

    static int previewFpsLimit() { return previewLimit; }
    static int browserFpsLimit() { return browserLimit; }
    static float thermalHeadroom() { return headroom; }

    static void stop() {
        runOnMain(() -> {
            MAIN.removeCallbacks(RECOVER);
            MAIN.removeCallbacks(POLL);
            if (power != null) {
                try { power.removeThermalStatusListener(LISTENER); } catch (RuntimeException ignored) {}
                power = null;
            }
            appliedStatus = -1;
            preserveWebMotion = false;
            predictor = new MobilePolicy();
            guarding = false;
            coolSince = 0;
            headroom = Float.NaN;
        });
    }

    private ThermalController() {}
}
