// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Android host bridge shared by BOTH FlutterStudioActivity (direct libobs, zero Qt6)
 * and QtObsActivity (classic desktop OBS Qt6).
 * Has ZERO dependency on QtActivity or Qt6 native libraries.
 */
public final class ObsHost {
    private static final String TAG = "ObsHost";
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_SAF_TREE_URI = "saf_export_tree_uri";
    private static java.util.function.Consumer<String> sDirectoryResult;
    private static java.util.function.Consumer<String> sBiblePickResult;
    private static final ExecutorService RECORDING_EXPORT_EXECUTOR =
        IdleWorkers.pool(1, r -> new Thread(r, "flutter-rec-publish"));
    private static final ExecutorService PSS_SAMPLER_EXECUTOR =
        IdleWorkers.pool(1, r -> new Thread(r, "obs-pss-sampler"));
    private static final long PSS_SAMPLE_INTERVAL_MS = 30000L;
    private static final java.util.concurrent.atomic.AtomicBoolean sBatteryReceiverRegistered =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean sPssSampling =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile int sCachedBatteryPct = -1;
    private static volatile float sCachedBatteryTempC = 0f;
    private static volatile boolean sCachedBatteryCharging = false;
    private static volatile long sCachedPssMb = -1L;
    private static volatile long sLastPssSampleMs = 0L;
    private static volatile Activity sActivity;
    private static volatile Context sAppCtx;
    private static volatile String sPendingCamDevice = "default";
    private static volatile float sPendingCamZoom = 1.0f;
    private static volatile int sPendingCamExp = 0;
    private static volatile String sPendingMicDevice = "default";
    private static volatile int sPendingScreenMaxDim = 1920;
    private static final Object UI_SWITCH_LOCK = new Object();
    private static boolean sUiSwitchReserved;
    private static int sRecordingExports;
    private static final long DEVICE_HEALTH_SAMPLE_MS = 3000;
    private static volatile DeviceHealthSample sDeviceHealth;

    private static final class DeviceHealthSample {
        final long sampledAt;
        final String screenCapture;
        final boolean playbackSilenced;
        final String playbackBlockedSource;
        final String json;

        DeviceHealthSample(long sampledAt, String screenCapture, boolean playbackSilenced, String playbackBlockedSource, String json) {
            this.sampledAt = sampledAt;
            this.screenCapture = screenCapture;
            this.playbackSilenced = playbackSilenced;
            this.playbackBlockedSource = playbackBlockedSource != null ? playbackBlockedSource : "";
            this.json = json;
        }
    }

    static boolean reserveUiSwitch() {
        synchronized (UI_SWITCH_LOCK) {
            if (sUiSwitchReserved || sRecordingExports != 0) return false;
            sUiSwitchReserved = true;
            return true;
        }
    }

    static boolean reserveUiSwitchAfterExports() {
        synchronized (UI_SWITCH_LOCK) {
            long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
            while (sRecordingExports != 0 && !sUiSwitchReserved) {
                long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0) return false;
                try { UI_SWITCH_LOCK.wait(remaining); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return false; }
            }
            return reserveUiSwitch();
        }
    }

    static void cancelUiSwitch() {
        synchronized (UI_SWITCH_LOCK) { sUiSwitchReserved = false; }
    }

    static void recordingExportStarted() {
        synchronized (UI_SWITCH_LOCK) { ++sRecordingExports; }
    }

    static void recordingExportFinished() {
        synchronized (UI_SWITCH_LOCK) { --sRecordingExports; UI_SWITCH_LOCK.notifyAll(); }
    }

    static boolean canHandoffUiSwitch() {
        synchronized (UI_SWITCH_LOCK) {
            return sUiSwitchReserved && sRecordingExports == 0;
        }
    }

    static void setActiveActivity(Activity activity) {
        sActivity = activity;
        if (activity != null) {
            sAppCtx = activity.getApplicationContext();
            NativeBridge.setPerformanceHintsEnabled(GraphicsPerformanceSettings.isEnabled(sAppCtx));
            MonitorDevices.watch(sAppCtx);
        }
    }

    static void clearIfMatches(Activity activity) {
        if (sActivity == activity) sActivity = null;
    }

    static Activity getActiveActivity() {
        return sActivity;
    }

    public static void requestScreenCaptureFromSource(boolean audio, int maxDimension) {
        ScreenCaptureController.requestFromSource(getActiveActivity(), audio, maxDimension, 0);
    }

    public static void requestScreenCaptureFromSourceMode(boolean audio, int maxDimension, int mode) {
        ScreenCaptureController.requestFromSource(getActiveActivity(), audio, maxDimension, mode);
    }

    public static void stopScreenCaptureFromSource() {
        ScreenCaptureController.stop(getAppContext());
    }

    public static String getScreenCaptureStatus() {
        return ScreenCaptureController.statusDescription();
    }

    public static String getMicrophoneStatus(String spec) {
        return AudioCaptureController.statusDescription(spec);
    }

    public static void requestPlaybackCaptureFromSource(String spec) {
        ScreenCaptureController.requestPlaybackFromSource(getActiveActivity(), spec);
    }

    public static String getPlaybackAudioStatus() {
        return ScreenCaptureController.playbackStatusDescription(getAppContext());
    }

    public static void openPictureInPicture(int mode) {
        Activity act = getActiveActivity();
        Context ctx = act != null ? act : getAppContext();
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, PictureInPictureActivity.class)
                .putExtra(PictureInPictureActivity.EXTRA_MODE, mode)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "openPictureInPicture failed: " + t.getMessage());
        }
    }

    public static void openGraphicsDriverSettings() {
        Activity activity = getActiveActivity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !openGraphicsDriverSettings(activity)) {
                Toast.makeText(activity, ObsLanguage.t(activity,
                    "No se pudo abrir el selector de controlador gráfico.",
                    "Não foi possível abrir o seletor de driver gráfico.",
                    "Could not open the graphics driver selector."),
                    Toast.LENGTH_LONG).show();
            }
        });
    }

    /** Returns the persisted OBS/Android language code ("es-ES", "pt-BR", or "en-US"). */
    public static String getSavedLanguage() {
        return ObsLanguage.get(getAppContext());
    }

    /** Persists the language code to both SharedPreferences and obs-studio/user.ini. */
    public static String setSavedLanguage(String language) {
        return ObsLanguage.set(getAppContext(), language, true);
    }

    /** Syncs language selected in Qt OBS (already saved to user.ini) into SharedPreferences. */
    public static void syncLanguageFromQt(String language) {
        ObsLanguage.set(getAppContext(), language, false);
    }

    static boolean openGraphicsDriverSettings(Activity activity) {
        return GraphicsDriverSelector.showDialog(activity);
    }

    static Context getAppContext() {
        Activity a = sActivity;
        return a != null ? a.getApplicationContext() : sAppCtx;
    }

    static void reapplyImmersiveMode(Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = activity.getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            activity.getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    private static void copyAssetsRecursive(Context ctx, String path, File destination) throws Exception {
        String[] children = ctx.getAssets().list(path);
        if (children != null && children.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs()) {
                throw new IllegalStateException("Cannot create assets directory: " + destination);
            }
            for (String child : children) {
                copyAssetsRecursive(ctx, path + "/" + child, new File(destination, child));
            }
        } else {
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            try (InputStream input = ctx.getAssets().open(path);
                 FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }
        }
    }

    private static void deleteRecursiveQuiet(File target) {
        if (target == null || !target.exists()) return;
        try {
            if (target.isDirectory() && !java.nio.file.Files.isSymbolicLink(target.toPath())) {
                File[] children = target.listFiles();
                if (children != null) {
                    for (File c : children) deleteRecursiveQuiet(c);
                }
            }
            target.delete();
        } catch (Throwable ignored) {}
    }

    private static void atomicSwapDir(File staged, File target) throws Exception {
        File backup = null;
        if (target.exists()) {
            backup = new File(target.getParentFile(), "." + target.getName() + "-old-" + java.util.UUID.randomUUID());
            android.system.Os.rename(target.getAbsolutePath(), backup.getAbsolutePath());
        }
        try {
            android.system.Os.rename(staged.getAbsolutePath(), target.getAbsolutePath());
        } catch (Exception e) {
            if (backup != null && !target.exists()) {
                try { android.system.Os.rename(backup.getAbsolutePath(), target.getAbsolutePath()); } catch (Throwable ignored) {}
            }
            throw e;
        }
        deleteRecursiveQuiet(backup);
    }

    static synchronized void prepareObsAssets(Context ctx) {
        File files = ctx.getFilesDir();
        File data = new File(files, "obs-data");
        File modules = new File(files, "obs-modules");
        File stamp = new File(files, ".obs-qt-assets-v4");
        File stageRoot = null;
        try {
            String installedRevision = Long.toString(ctx.getPackageManager()
                .getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime);
            String extractedRevision = stamp.exists()
                ? new String(java.nio.file.Files.readAllBytes(stamp.toPath()),
                    java.nio.charset.StandardCharsets.US_ASCII) : "";
            if (!installedRevision.equals(extractedRevision)
                    || !new File(data, "obs-studio/striped_line.effect").exists()
                    || !modules.isDirectory()) {
                stageRoot = new File(files, ".obs-assets-stage-" + java.util.UUID.randomUUID());
                File stagedData = new File(stageRoot, "obs-data");
                File stagedModules = new File(stageRoot, "obs-modules");
                if (!stagedData.mkdirs() || !stagedModules.mkdirs()) {
                    throw new IllegalStateException("Cannot create asset staging directories");
                }
                copyAssetsRecursive(ctx, "libobs", stagedData);
                copyAssetsRecursive(ctx, "obs-modules", stagedModules);
                copyAssetsRecursive(ctx, "obs-studio", new File(stagedData, "obs-studio"));
                atomicSwapDir(stagedData, data);
                atomicSwapDir(stagedModules, modules);
                android.util.AtomicFile atomicStamp = new android.util.AtomicFile(stamp);
                FileOutputStream output = null;
                try {
                    output = atomicStamp.startWrite();
                    output.write(installedRevision.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    atomicStamp.finishWrite(output);
                    output = null;
                } catch (Exception e) {
                    if (output != null) atomicStamp.failWrite(output);
                    throw e;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to extract OBS assets", e);
        } finally {
            deleteRecursiveQuiet(stageRoot);
        }
    }

    static void switchUiProcess(Activity current, String targetMode) {
        synchronized (UI_SWITCH_LOCK) {
            if (!sUiSwitchReserved) throw new IllegalStateException("UI switch was not prepared");
            if (sRecordingExports != 0) {
                new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> switchUiProcess(current, targetMode), 100);
                return;
            }
        }
        Intent sw = new Intent(current, ModeSwitchActivity.class);
        sw.putExtra(ModeSwitchActivity.EXTRA_TARGET, targetMode);
        sw.putExtra(ModeSwitchActivity.EXTRA_OLD_PID, android.os.Process.myPid());
        // Explicit acknowledgement from the old process after native cleanup and export drain.
        sw.putExtra(ModeSwitchActivity.EXTRA_READY, true);
        sw.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        current.startActivity(sw);
        current.overridePendingTransition(0, 0);
        current.finish();
    }

    // ---- Static JNI callbacks used when FlutterStudioActivity hosts libobs directly ----

    public static void onNativeCaptureConfigured(int kind, boolean enabled, String deviceId, float zoom, int exposure) {
        Activity act = sActivity;
        Context ctx = getAppContext();
        if (ctx == null) return;
        Runnable work = () -> {
            try {
                if (kind == 0) {
                    sPendingCamDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "default";
                    sPendingCamZoom = zoom;
                    sPendingCamExp = exposure;
                    if (!enabled && !CaptureService.isCapturing()) return;
                    if (enabled && ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        if (act != null) act.requestPermissions(new String[]{Manifest.permission.CAMERA}, 200);
                        return;
                    }
                    Intent camIntent = new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.CAMERA_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", sPendingCamDevice)
                        .putExtra("zoom", zoom)
                        .putExtra("exposure", exposure);
                    if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try { ctx.startForegroundService(camIntent); } catch (Throwable ignored) { ctx.startService(camIntent); }
                    } else {
                        ctx.startService(camIntent);
                    }
                } else if (kind == 1) {
                    sPendingMicDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "default";
                    if (!enabled && !CaptureService.isCapturing()) return;
                    if (enabled && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        if (act != null) act.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 201);
                        return;
                    }
                    if (enabled && Build.VERSION.SDK_INT >= 31 && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                            && AudioCaptureController.needsBluetoothPermission(ctx, sPendingMicDevice)) {
                        if (act != null) act.requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 202);
                        return;
                    }
                    Intent micIntent = new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.MIC_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", sPendingMicDevice)
                        .putExtra("forceReconnect", exposure == 1);
                    if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try { ctx.startForegroundService(micIntent); } catch (Throwable ignored) { ctx.startService(micIntent); }
                    } else {
                        ctx.startService(micIntent);
                    }
                } else if (kind == 2 || kind == 3) {
                    if (kind == 2 && deviceId != null && !deviceId.isEmpty()) {
                        try {
                            int parsed = Integer.parseInt(deviceId);
                            if (parsed >= 720 && parsed <= 2560) sPendingScreenMaxDim = parsed;
                        } catch (NumberFormatException ignored) {}
                    }
                    ScreenCaptureController.configure(ctx, kind, enabled, exposure, sPendingScreenMaxDim,
                        kind == 3 ? deviceId : null);
                } else if (kind == 4) {
                    if (!enabled && !CaptureService.isCapturing()) return;
                    Intent uvcIntent = new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.UVC_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", deviceId != null ? deviceId : "default")
                        .putExtra("forceReconnect", exposure == 1);
                    CaptureService.startAction(ctx, uvcIntent, enabled);
                }
            } catch (Throwable t) {
                Log.e(TAG, "onNativeCaptureConfigured failed", t);
            }
        };
        if (act != null) act.runOnUiThread(work);
        else work.run();
    }

    static void handlePermissionResult(Activity act, int requestCode, int[] grantResults) {
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == ScreenCaptureController.REQUEST_CODE_RECORD_AUDIO) {
            ScreenCaptureController.onRecordAudioPermissionResult(act, granted);
            return;
        }
        if (!granted) return;
        if (requestCode == 200) {
            CaptureService.startAction(act, new Intent(act, CaptureService.class)
                .setAction(CaptureService.CAMERA_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", sPendingCamDevice)
                .putExtra("zoom", sPendingCamZoom)
                .putExtra("exposure", sPendingCamExp), true);
        } else if (requestCode == 201 || requestCode == 202) {
            CaptureService.startAction(act, new Intent(act, CaptureService.class)
                .setAction(CaptureService.MIC_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", sPendingMicDevice), true);
        }
    }

    static void handleActivityResult(Activity act, int requestCode, int resultCode, Intent data) {
        if (requestCode == 206 && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            String uri = data.getData().toString();
            RECORDING_EXPORT_EXECUTOR.execute(() -> {
                String installed = NdiDiscoveryManager.installNdiLibrary(act.getApplicationContext(), resolveContentUri(uri));
                String[] parts = installed.split("\t", 3);
                boolean ok = parts.length >= 2 && "OK".equals(parts[0]) && NativeBridge.reloadNdiRuntime(parts[1]);
                act.runOnUiThread(() -> Toast.makeText(act, ok ? "Runtime NDI instalado y cargado" : "No se pudo cargar el runtime NDI: " + installed, Toast.LENGTH_LONG).show());
            });
        }
        if (requestCode == 416) {
            String path = "";
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                try {
                    act.getContentResolver().takePersistableUriPermission(tree,
                        data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
                    act.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_SAF_TREE_URI, tree.toString()).apply();
                    File staging = new File(act.getFilesDir(), "saf-staging");
                    if (staging.isDirectory() || staging.mkdirs()) path = staging.getAbsolutePath();
                } catch (Exception error) { Log.e(TAG, "Could not select recording folder", error); }
            }
            java.util.function.Consumer<String> callback = sDirectoryResult;
            sDirectoryResult = null;
            if (callback != null) callback.accept(path);
        }
        if (requestCode == 418) {
            java.util.function.Consumer<String> callback = sBiblePickResult;
            sBiblePickResult = null;
            if (callback == null) return;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback.accept("");
                return;
            }
            final String uri = data.getData().toString();
            RECORDING_EXPORT_EXECUTOR.execute(() -> {
                String local = resolveContentUri(uri);
                callback.accept(local != null ? local : "");
            });
        }
    }

    public static String enumerateDevices(int kind) {
        Context ctx = getAppContext();
        if (ctx == null) return "";
        try {
            if (kind == 0) return CameraController.listCameras(ctx);
            if (kind == 1) return AudioCaptureController.listAudioInputs(ctx);
            if (kind == 4) return UsbUvcController.listUvcDevices(ctx);
        } catch (Throwable t) {
            Log.w(TAG, "enumerateDevices(" + kind + ") failed: " + t.getMessage());
        }
        return "";
    }

    public static long getFreeDiskSpaceBytes(String path) {
        try {
            File target = (path != null && !path.isEmpty()) ? new File(path) : null;
            if (target == null || !target.exists()) {
                Context ctx = getAppContext();
                target = (ctx != null) ? ctx.getFilesDir() : null;
            }
            if (target == null) return -1L;
            android.os.StatFs stat = new android.os.StatFs(target.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    public static String getDeviceHealthJson() {
        Context ctx = getAppContext();
        long now = SystemClock.elapsedRealtime();
        String screenCapture = ScreenCaptureController.status();
        boolean playbackSilenced = AudioCaptureController.isPlaybackCaptureSilenced();
        String playbackBlockedSource = AudioCaptureController.playbackBlockedSource();
        DeviceHealthSample last = sDeviceHealth;
        if (last != null && now - last.sampledAt < DEVICE_HEALTH_SAMPLE_MS) {
            if (screenCapture.equals(last.screenCapture)
                    && playbackSilenced == last.playbackSilenced
                    && playbackBlockedSource.equals(last.playbackBlockedSource)) {
                return last.json;
            }
            try {
                String patched = new org.json.JSONObject(last.json)
                    .put("screen_capture", screenCapture)
                    .put("playback_silenced", playbackSilenced)
                    .put("playback_blocked_source", playbackBlockedSource)
                    .toString();
                sDeviceHealth = new DeviceHealthSample(last.sampledAt, screenCapture, playbackSilenced, playbackBlockedSource, patched);
                return patched;
            } catch (org.json.JSONException ignored) { }
        }
        String json = sampleDeviceHealth(ctx, screenCapture);
        if (ctx != null) sDeviceHealth = new DeviceHealthSample(now, screenCapture, playbackSilenced, playbackBlockedSource, json);
        return json;
    }

    private static void updateBatteryFromIntent(Intent bi) {
        if (bi == null) return;
        int lvl = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        int scale = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        if (lvl >= 0 && scale > 0) sCachedBatteryPct = Math.round(lvl * 100f / scale);
        int t = bi.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
        if (t > 0) sCachedBatteryTempC = t / 10.0f;
        int st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
        sCachedBatteryCharging = (st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
            || st == android.os.BatteryManager.BATTERY_STATUS_FULL);
    }

    private static void ensureBatteryReceiver(Context ctx) {
        if (ctx == null || !sBatteryReceiverRegistered.compareAndSet(false, true)) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    updateBatteryFromIntent(intent);
                }
            };
            Intent sticky = appCtx.registerReceiver(
                receiver, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            updateBatteryFromIntent(sticky);
        } catch (Throwable ignored) {
            sBatteryReceiverRegistered.set(false);
        }
    }

    private static long readFastRssMb() {
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/statm"), 128)) {
            String line = br.readLine();
            if (line != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) {
                    long rssPages = Long.parseLong(parts[1]);
                    long pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
                    if (pageSize <= 0) pageSize = 4096L;
                    return (rssPages * pageSize) / 1048576L;
                }
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static long getProcessPssMbAsync() {
        long now = SystemClock.elapsedRealtime();
        long cached = sCachedPssMb;
        if ((cached < 0 || now - sLastPssSampleMs >= PSS_SAMPLE_INTERVAL_MS)
                && sPssSampling.compareAndSet(false, true)) {
            PSS_SAMPLER_EXECUTOR.execute(() -> {
                try {
                    android.os.Debug.MemoryInfo processMemory = new android.os.Debug.MemoryInfo();
                    android.os.Debug.getMemoryInfo(processMemory);
                    sCachedPssMb = processMemory.getTotalPss() / 1024L;
                    sLastPssSampleMs = SystemClock.elapsedRealtime();
                } catch (Throwable ignored) {
                } finally {
                    sPssSampling.set(false);
                }
            });
        }
        return cached >= 0 ? cached : readFastRssMb();
    }

    private static String sampleDeviceHealth(Context ctx, String screenCapture) {
        int thermal = 0;
        if (ctx != null) {
            ensureBatteryReceiver(ctx);
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) thermal = pm.getCurrentThermalStatus();
                }
            } catch (Throwable ignored) {}
        }
        int battery = sCachedBatteryPct;
        float tempC = sCachedBatteryTempC;
        boolean charging = sCachedBatteryCharging;
        org.json.JSONObject result = new org.json.JSONObject();
        try {
            long javaHeapUsedMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576;
            long javaHeapMaxMb = Runtime.getRuntime().maxMemory() / 1048576;
            long processPssMb = getProcessPssMbAsync();
            long systemRamTotalMb = 0, systemRamAvailableMb = 0;
            boolean lowMemory = false;
            if (ctx != null) {
                android.app.ActivityManager activityManager = ctx.getSystemService(android.app.ActivityManager.class);
                if (activityManager != null) {
                    android.app.ActivityManager.MemoryInfo memoryInfo = new android.app.ActivityManager.MemoryInfo();
                    activityManager.getMemoryInfo(memoryInfo);
                    systemRamTotalMb = memoryInfo.totalMem / 1048576;
                    systemRamAvailableMb = memoryInfo.availMem / 1048576;
                    lowMemory = memoryInfo.lowMemory;
                }
            }
            float headroom = ThermalController.thermalHeadroom();
            if (Float.isFinite(headroom)) result.put("thermal_headroom", headroom);
            result.put("thermal", thermal);
            result.put("screen_capture", screenCapture);
            result.put("playback_silenced", AudioCaptureController.isPlaybackCaptureSilenced());
            result.put("playback_blocked_source", AudioCaptureController.playbackBlockedSource());
            result.put("app_version", BuildConfig.VERSION_NAME);
            result.put("adaptive_performance", new org.json.JSONObject(NativeBridge.getPerformanceHintsStats()));
            org.json.JSONObject transfers = new org.json.JSONObject(NativeBridge.getGpuTransferStats());
            transfers.put("pending_images", GpuImageLease.pendingImages());
            result.put("gpu_transfers", transfers);
            result.put("browser_work", BrowserSourceManager.performanceStats());
            result.put("graphics_work", LiveGraphicsManager.performanceStats());
            result.put("segmentation_work", BgSegmenterManager.performanceStats());
            result.put("tracking_work", MediaPipeVtuberTracker.performanceStats());
            result.put("production_work", new org.json.JSONObject(NativeBridge.getProductionPerformanceStats()));
            result.put("temp_c", tempC);
            result.put("battery", battery);
            result.put("charging", charging);
            result.put("preview_fps_limit", ThermalController.previewFpsLimit());
            result.put("browser_fps_limit", ThermalController.browserFpsLimit());
            result.put("java_heap_mb", javaHeapUsedMb);
            result.put("java_heap_max_mb", javaHeapMaxMb);
            result.put("native_heap_mb", android.os.Debug.getNativeHeapAllocatedSize() / 1048576);
            result.put("process_pss_mb", processPssMb);
            result.put("system_ram_total_mb", systemRamTotalMb);
            result.put("system_ram_available_mb", systemRamAvailableMb);
            long storageFreeMb = -1, storageTotalMb = -1;
            if (ctx != null) {
                try {
                    android.os.StatFs statFs = new android.os.StatFs(ctx.getFilesDir().getAbsolutePath());
                    storageFreeMb = statFs.getAvailableBytes() / 1048576L;
                    storageTotalMb = statFs.getTotalBytes() / 1048576L;
                } catch (Throwable ignored) {}
            }
            result.put("system_ram_used_mb", Math.max(0, systemRamTotalMb - systemRamAvailableMb));
            result.put("low_memory", lowMemory);
            if (storageFreeMb >= 0) result.put("storage_free_mb", storageFreeMb);
            if (storageTotalMb >= 0) result.put("storage_total_mb", storageTotalMb);
        } catch (org.json.JSONException ignored) {}
        return result.toString();
    }

    public static String getDeviceHardwareProfileJson() {
        Context ctx = getAppContext();
        return ctx != null ? DeviceHardwareProfiler.collectJson(ctx) : "{}";
    }

    public static String getVideoCodecConfigJson(String requestJson) {
        return CodecSelector.videoConfig(requestJson);
    }

    public static void setBroadcastKeepalive(boolean active) {
        Context ctx = getAppContext();
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx, CaptureService.class)
                .setAction(CaptureService.STREAM_KEEPALIVE)
                .putExtra("active", active);
            if (active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setBroadcastKeepalive failed: " + t.getMessage());
        }
    }

    public static int openRecordingFd(String path) {
        Context context = getAppContext();
        if (context == null) return -1;
        String tree = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SAF_TREE_URI, "");
        return DirectSafRecording.open(context, path, tree);
    }

    public static void onRecordingFinished(String path) {
        Context ctx = getAppContext();
        if (ctx == null || path == null || path.isEmpty()) return;
        if (DirectSafRecording.finished(ctx, path)) return;
        final Context appCtx = ctx.getApplicationContext();
        recordingExportStarted();
        RECORDING_EXPORT_EXECUTOR.execute(() -> {
            try {
                File src = new File(path);
                if (!src.isFile()) {
                    Log.e(TAG, "Recording finished but source file is missing: " + path);
                    return;
                }

                if (src.getName().endsWith(".mp4") && !completedMp4(src)) return;
                String absPath = src.getCanonicalPath();
                File privateRecordings = new File(appCtx.getFilesDir(), "recordings");
                String privatePath = privateRecordings.getCanonicalPath() + File.separator;
                boolean isPrivateRecording = absPath.startsWith(privatePath);
                String mime = recordingMimeType(src);
                if (isSafStaging(appCtx, src)) {
                    if (!publishRecordingToSaf(appCtx, src, mime)) Log.e(TAG, "SAF export failed; recording retained: " + absPath);
                    return;
                }

                if ((isPrivateRecording || absPath.startsWith(appCtx.getApplicationInfo().dataDir + File.separator)
                        || (appCtx.getExternalFilesDir(null) != null && absPath.startsWith(appCtx.getExternalFilesDir(null).getCanonicalPath() + File.separator)))
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if (publishRecordingToMediaStore(appCtx, src, mime)) {
                        Activity activity = sActivity;
                        if (activity != null && !activity.isFinishing()) {
                            activity.runOnUiThread(() -> Toast.makeText(
                                appCtx, "Grabación guardada en Movies/OBS Studio", Toast.LENGTH_SHORT).show());
                        }
                        return;
                    }
                    Log.e(TAG, "Could not publish recording to Movies/OBS Studio; kept private copy: " + absPath);
                }

                MediaScannerConnection.scanFile(appCtx, new String[]{absPath}, new String[]{mime}, null);
                Log.i(TAG, "Indexed recording: " + absPath);
            } catch (Throwable t) {
                Log.e(TAG, "Recording publish failed", t);
            } finally {
                recordingExportFinished();
            }
        });
    }

    /** Moves completed Flutter recordings out of app-private storage so they are visible to the user. */
    public static void publishExistingFlutterRecordings() {
        Context ctx = getAppContext();
        if (ctx == null) return;
        File directory = new File(ctx.getFilesDir(), "recordings");
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.isFile() || file.length() < 4096) continue;
            String low = file.getName().toLowerCase(Locale.US);
            if (low.endsWith(".m3u8")) continue; // Keep HLS VOD playlists alongside their .ts segments
            if ((low.endsWith(".mp4") || low.endsWith(".mov")) && completedMp4(file)) {
                onRecordingFinished(file.getAbsolutePath());
            } else if (low.endsWith(".mkv") || low.endsWith(".ts") || low.endsWith(".flv")) {
                onRecordingFinished(file.getAbsolutePath());
            }
        }
    }

    private static boolean isSafStaging(Context ctx, File src) throws Exception {
        File ext = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        String path = src.getCanonicalPath();
        return path.startsWith(new File(ctx.getFilesDir(), "saf-staging").getCanonicalPath() + File.separator)
            || (ext != null && path.startsWith(new File(ext, "saf-staging").getCanonicalPath() + File.separator));
    }

    private static boolean publishRecordingToSaf(Context ctx, File src, String mime) {
        String tree = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SAF_TREE_URI, "");
        if (tree.isEmpty()) return false;
        ContentResolver resolver = ctx.getContentResolver();
        Uri created = null;
        boolean complete = false;
        try {
            Uri treeUri = Uri.parse(tree);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            created = DocumentsContract.createDocument(resolver, parent, mime, src.getName());
            if (created == null) return false;
            long expected = src.length(), copied = 0;
            try (InputStream input = new FileInputStream(src); OutputStream output = resolver.openOutputStream(created, "w")) {
                if (output == null) return false;
                byte[] buffer = new byte[131072]; int count;
                while ((count = input.read(buffer)) != -1) { output.write(buffer, 0, count); copied += count; }
                output.flush();
            }
            complete = copied > 0 && copied == expected && src.length() == expected;
            boolean replay = src.getName().startsWith("Replay_")
                || src.getAbsolutePath().contains(File.separator + "Replays" + File.separator);
            if (complete && !replay) src.delete();
            return complete;
        } catch (Exception error) { Log.e(TAG, "Recording SAF export failed", error); return false; }
        finally {
            if (!complete && created != null) try { DocumentsContract.deleteDocument(resolver, created); } catch (Exception ignored) {}
        }
    }

    private static boolean completedMp4(File file) {
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    if (format.containsKey(android.media.MediaFormat.KEY_DURATION)
                            && format.getLong(android.media.MediaFormat.KEY_DURATION) > 0) return true;
                    // Crash-recovered fragmented Hybrid MP4/MOV (`empty_moov`) may report duration=0
                    // while still containing playable video samples in `moof` fragments.
                    extractor.selectTrack(i);
                    if (extractor.getSampleTime() >= 0) return true;
                }
            }
        } catch (Exception error) { Log.w(TAG, "Incomplete MP4/MOV retained: " + file.getName()); }
        finally { extractor.release(); }
        return false;
    }

    private static String recordingMimeType(File file) {
        String name = file.getName().toLowerCase(java.util.Locale.US);
        if (name.endsWith(".mkv")) return "video/x-matroska";
        if (name.endsWith(".flv")) return "video/x-flv";
        if (name.endsWith(".mov")) return "video/quicktime";
        if (name.endsWith(".ts")) return "video/mp2t";
        return "video/mp4";
    }

    private static boolean publishRecordingToMediaStore(Context ctx, File src, String mime) {
        ContentResolver resolver = ctx.getContentResolver();
        String relativePath = Environment.DIRECTORY_MOVIES + "/OBS Studio/";
        String displayName = src.getName();

        // Avoid clobbering an existing clip if two recordings have the same second-resolution name.
        String stem = displayName;
        String extension = "";
        int dot = displayName.lastIndexOf('.');
        if (dot > 0) {
            stem = displayName.substring(0, dot);
            extension = displayName.substring(dot);
        }
        for (int suffix = 1; mediaStoreNameExists(resolver, displayName, relativePath); suffix++) {
            displayName = stem + "_" + suffix + extension;
        }

        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, displayName);
        values.put(MediaStore.Video.Media.MIME_TYPE, mime);
        values.put(MediaStore.Video.Media.RELATIVE_PATH, relativePath);
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri item = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (item == null) return false;

        long sourceBytes = src.length();
        boolean copied = false;
        try (InputStream in = new FileInputStream(src);
             OutputStream out = resolver.openOutputStream(item, "w")) {
            if (out != null) {
                byte[] buffer = new byte[131072];
                long bytes = 0;
                int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    bytes += count;
                }
                out.flush();
                copied = bytes > 0 && bytes == sourceBytes;
            }
        } catch (Throwable t) {
            Log.e(TAG, "MediaStore recording copy failed", t);
        }

        if (copied) {
            ContentValues published = new ContentValues();
            published.put(MediaStore.Video.Media.IS_PENDING, 0);
            try {
                copied = resolver.update(item, published, null, null) == 1;
            } catch (Throwable t) {
                copied = false;
                Log.e(TAG, "MediaStore recording publish failed", t);
            }
        }

        if (copied) {
            // Keep replay clips in place; the replay browser still uses their private path.
            boolean replayClip = src.getAbsolutePath().contains(File.separator + "Replays" + File.separator)
                || src.getName().startsWith("Replay_");
            if (!replayClip) src.delete();
            Log.i(TAG, "Published recording to Movies/OBS Studio: " + displayName
                + " (" + sourceBytes + " bytes)");
            return true;
        }

        try { resolver.delete(item, null, null); } catch (Throwable ignored) {}
        return false;
    }

    private static boolean mediaStoreNameExists(ContentResolver resolver, String name, String relativePath) {
        try (Cursor cursor = resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Video.Media._ID},
                MediaStore.Video.Media.DISPLAY_NAME + "=? AND "
                    + MediaStore.Video.Media.RELATIVE_PATH + "=?",
                new String[]{name, relativePath}, null)) {
            return cursor != null && cursor.moveToFirst();
        } catch (Throwable t) {
            Log.w(TAG, "MediaStore duplicate check failed: " + t.getMessage());
            return false;
        }
    }

    public static String getDefaultRecordingPath() {
        File movies = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "OBS Studio");
        if (movies.isDirectory() || movies.mkdirs()) return movies.getAbsolutePath();
        Context ctx = getAppContext();
        return ctx != null ? new File(ctx.getFilesDir(), "recordings").getAbsolutePath() : "";
    }

    public static synchronized String resolveContentUri(String uriStr) {
        Context activity = getAppContext();
        if (activity == null || uriStr == null || !uriStr.startsWith("content://")) {
            return uriStr != null ? uriStr : "";
        }
        try {
            Uri uri = Uri.parse(uriStr);
            if ("com.android.externalstorage.documents".equals(uri.getAuthority())) {
                try {
                    String docId = DocumentsContract.getDocumentId(uri);
                    if (docId != null && docId.startsWith("primary:")) {
                        File direct = new File(Environment.getExternalStorageDirectory(), docId.substring("primary:".length()));
                        if (direct.isFile() && direct.canRead()) {
                            Log.i(TAG, "Resolved external storage URI directly -> " + direct.getAbsolutePath());
                            return direct.getAbsolutePath();
                        }
                    }
                } catch (Exception ignored) {}
            }
            ContentResolver cr = activity.getContentResolver();
            String displayName = null;
            long expectedSize = -1;
            try (Cursor cursor = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx);
                    int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) expectedSize = cursor.getLong(sizeIdx);
                }
            } catch (Exception ignored) {}

            if (displayName == null || displayName.isEmpty()) {
                String last = uri.getLastPathSegment();
                displayName = (last != null && !last.isEmpty()) ? last : "media";
            }
            displayName = displayName.replaceAll("[^a-zA-Z0-9._-]", "_");
            if (!displayName.contains(".")) {
                String mime = cr.getType(uri);
                String ext = mime != null ? MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) : null;
                if (ext != null && !ext.isEmpty()) displayName = displayName + "." + ext;
            }

            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(uriStr.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6; ++i) hex.append(String.format(Locale.US, "%02x", digest[i]));

            File cacheDir = new File(activity.getFilesDir(), "obs-media-cache");
            if (!cacheDir.isDirectory()) cacheDir.mkdirs();
            File dst = new File(cacheDir, hex + "_" + displayName);
            if (dst.exists() && dst.length() > 0 && (expectedSize <= 0 || dst.length() == expectedSize)) {
                try { dst.setLastModified(System.currentTimeMillis()); } catch (Throwable ignored) {}
                return dst.getAbsolutePath();
            }

            File tmp = new File(cacheDir, hex + "_" + displayName + ".part");
            try (InputStream in = cr.openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                if (in == null) return "";
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            if (dst.exists()) dst.delete();
            if (!tmp.renameTo(dst)) return tmp.getAbsolutePath();
            trimMediaCacheLru(activity.getFilesDir(), cacheDir, 512L * 1024L * 1024L, dst);
            Log.i(TAG, "Resolved content URI -> " + dst.getAbsolutePath() + " (" + dst.length() + " bytes)");
            return dst.getAbsolutePath();
        } catch (Exception e) {
            Log.e(TAG, "resolveContentUri failed for " + uriStr, e);
            return "";
        }
    }

    private static java.util.Set<String> collectReferencedCacheNames(File filesDir) {
        java.util.Set<String> refs = new java.util.HashSet<>();
        File obsRoot = new File(filesDir, "obs-studio");
        if (!obsRoot.isDirectory()) return refs;
        java.util.List<File> configDirs = java.util.Arrays.asList(
            new File(obsRoot, "basic/scenes"),
            new File(obsRoot, "vertical"),
            obsRoot
        );
        final String marker = "obs-media-cache/";
        for (File dir : configDirs) {
            if (!dir.isDirectory()) continue;
            File[] entries = dir.listFiles();
            if (entries == null) continue;
            for (File cfg : entries) {
                if (!cfg.isFile()) continue;
                String nm = cfg.getName().toLowerCase(Locale.US);
                if (!nm.endsWith(".json") && !nm.endsWith(".json.bak") && !nm.endsWith(".ini")) continue;
                if (cfg.length() <= 0 || cfg.length() > 16L * 1024L * 1024L) continue;
                try {
                    byte[] raw = java.nio.file.Files.readAllBytes(cfg.toPath());
                    String text = new String(raw, StandardCharsets.UTF_8);
                    int idx = 0;
                    while ((idx = text.indexOf(marker, idx)) >= 0) {
                        int start = idx + marker.length();
                        int end = start;
                        while (end < text.length()) {
                            char c = text.charAt(end);
                            if (c == '"' || c == '\'' || c == '\n' || c == '\r' || c == '\\' || c == '/') break;
                            end++;
                        }
                        if (end > start) refs.add(text.substring(start, end));
                        idx = end;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return refs;
    }

    private static void trimMediaCacheLru(File filesDir, File cacheDir, long maxOrphanBytes, File keepFile) {
        try {
            File[] files = cacheDir.listFiles();
            if (files == null || files.length == 0) return;
            long now = System.currentTimeMillis();
            // Always clean stale incomplete .part files older than 5 minutes
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".part") && (now - f.lastModified()) > 300_000L) {
                    f.delete();
                }
            }
            // Protect EVERY media file still referenced by any OBS scene, Stinger transition, bug, or vertical config
            java.util.Set<String> referenced = collectReferencedCacheNames(filesDir);
            java.util.List<File> orphans = new java.util.ArrayList<>();
            long orphanTotal = 0L;
            for (File f : files) {
                if (!f.isFile() || f.equals(keepFile)) continue;
                if (referenced.contains(f.getName())) continue;
                orphans.add(f);
                orphanTotal += f.length();
            }
            if (orphanTotal <= maxOrphanBytes) return;
            orphans.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : orphans) {
                if (orphanTotal <= maxOrphanBytes) break;
                long len = f.length();
                if (f.delete()) {
                    orphanTotal -= len;
                    Log.i(TAG, "Evicted unreferenced media cache file: " + f.getName());
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void onNativeShutdown() {}

    public static String listNdiMdnsSources() {
        return NdiDiscoveryManager.listMdnsSources();
    }

    public static String listOmtMdnsSources() {
        Context ctx = getAppContext();
        if (ctx != null) NdiDiscoveryManager.startDiscovery(ctx);
        return NdiDiscoveryManager.listOmtMdnsSources();
    }

    public static String listLocalNetworkAddresses(int port, int latencyMs) {
        return QtObsActivity.listLocalNetworkAddresses(port, latencyMs);
    }

    public static void pickNdiLibrary() {
        Activity activity = getActiveActivity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            try { activity.startActivityForResult(pick, 206); }
            catch (Exception error) { Toast.makeText(activity, "No se pudo abrir el selector de NDI", Toast.LENGTH_LONG).show(); }
        });
    }

    public static void pickDirectory(long requestId, String title, String initialPath) {
        Activity activity = getActiveActivity();
        if (activity == null) { NativeBridge.onDirectoryPicked(requestId, ""); return; }
        activity.runOnUiThread(() -> pickRecordingDirectory(path -> NativeBridge.onDirectoryPicked(requestId, path)));
    }

    static void pickRecordingDirectory(java.util.function.Consumer<String> callback) {
        Activity activity = getActiveActivity();
        if (activity == null || sDirectoryResult != null) { callback.accept(""); return; }
        sDirectoryResult = callback;
        try {
            activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 416);
        } catch (Exception error) { sDirectoryResult = null; callback.accept(""); }
    }

    static void pickBibleFile(java.util.function.Consumer<String> callback) {
        Activity activity = getActiveActivity();
        if (activity == null || sBiblePickResult != null) { callback.accept(""); return; }
        sBiblePickResult = callback;
        activity.runOnUiThread(() -> {
            try {
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*");
                activity.startActivityForResult(pick, 418);
            } catch (Exception error) {
                sBiblePickResult = null;
                callback.accept("");
            }
        });
    }

    public static void vtuberCreateOrUpdate(long id, String configJson, int width, int height, int fps) {
        VtuberSourceManager.createOrUpdate(id, configJson, width, height, fps);
    }

    public static void vtuberSetVisible(long id, boolean visible) {
        VtuberSourceManager.setVisible(id, visible);
    }

    public static void vtuberDestroy(long id) {
        VtuberSourceManager.destroy(id);
    }

    public static void vtuberDestroyAll() {
        VtuberSourceManager.destroyAll();
    }

    public static void vtuberTriggerGesture(String gestureId, int durationMs) {
        VtuberSourceManager.triggerQuickGesture(gestureId, durationMs);
    }

    public static void vtuberTriggerLive2dExpr(String exprKey, boolean active) {
        VtuberSourceManager.triggerLive2dExpression(exprKey, active);
    }

    public static void pickLive2dCubismCore() {
        Activity activity = getActiveActivity();
        if (activity instanceof FlutterStudioActivity) {
            ((FlutterStudioActivity) activity).pickLive2dCubismCore();
        } else if (activity instanceof QtObsActivity) {
            QtObsActivity.pickLive2dCubismCore();
        }
    }

    public static boolean pcRemoteIsConnected() {
        return ObsPcRemoteClient.get().isConnected();
    }

    public static String pcRemoteCall(String op, String a1, String a2, String a3) {
        return ObsPcRemoteClient.get().dispatchOp(getAppContext(), op, a1, a2, a3, null);
    }

    public static byte[] pcRemoteGetScreenshotBytes(String source, int width, int height, int quality) {
        return ObsPcRemoteClient.get().getScreenshotBytes(source, width, height, quality);
    }

    private ObsHost() {}
}
