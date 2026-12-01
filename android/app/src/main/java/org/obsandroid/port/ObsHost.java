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
import android.provider.MediaStore;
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
    private static final ExecutorService RECORDING_EXPORT_EXECUTOR =
        Executors.newSingleThreadExecutor(r -> new Thread(r, "flutter-rec-publish"));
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

    static boolean reserveUiSwitch() {
        synchronized (UI_SWITCH_LOCK) {
            if (sUiSwitchReserved || sRecordingExports != 0) return false;
            sUiSwitchReserved = true;
            return true;
        }
    }

    static void cancelUiSwitch() {
        synchronized (UI_SWITCH_LOCK) { sUiSwitchReserved = false; }
    }

    static void recordingExportStarted() {
        synchronized (UI_SWITCH_LOCK) { ++sRecordingExports; }
    }

    static void recordingExportFinished() {
        synchronized (UI_SWITCH_LOCK) { --sRecordingExports; }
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
        }
    }

    static void clearIfMatches(Activity activity) {
        if (sActivity == activity) sActivity = null;
    }

    static Activity getActiveActivity() {
        return sActivity;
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

    static void prepareObsAssets(Context ctx) {
        File files = ctx.getFilesDir();
        File data = new File(files, "obs-data");
        File stamp = new File(files, ".obs-qt-assets-v4");
        try {
            String installedRevision = Long.toString(ctx.getPackageManager()
                .getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime);
            String extractedRevision = stamp.exists()
                ? new String(java.nio.file.Files.readAllBytes(stamp.toPath()),
                    java.nio.charset.StandardCharsets.US_ASCII) : "";
            if (!installedRevision.equals(extractedRevision)
                    || !new File(data, "obs-studio/striped_line.effect").exists()) {
                copyAssetsRecursive(ctx, "libobs", data);
                copyAssetsRecursive(ctx, "obs-modules", new File(files, "obs-modules"));
                copyAssetsRecursive(ctx, "obs-studio", new File(data, "obs-studio"));
                try (FileOutputStream output = new FileOutputStream(stamp)) {
                    output.write(installedRevision.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to extract OBS assets", e);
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
                    ctx.startService(new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.CAMERA_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", sPendingCamDevice)
                        .putExtra("zoom", zoom)
                        .putExtra("exposure", exposure));
                } else if (kind == 1) {
                    sPendingMicDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "default";
                    if (!enabled && !CaptureService.isCapturing()) return;
                    if (enabled && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        if (act != null) act.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 201);
                        return;
                    }
                    ctx.startService(new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.MIC_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", sPendingMicDevice));
                } else if (kind == 2 || kind == 3) {
                    boolean wantAudio = (kind == 3) || (exposure != 0);
                    if (kind == 2 && deviceId != null && !deviceId.isEmpty()) {
                        try {
                            int parsed = Integer.parseInt(deviceId);
                            if (parsed >= 720 && parsed <= 2560) sPendingScreenMaxDim = parsed;
                        } catch (NumberFormatException ignored) {}
                    }
                    if (enabled && !CaptureService.screenActive && act != null) {
                        MediaProjectionManager mgr = act.getSystemService(MediaProjectionManager.class);
                        if (mgr != null) {
                            act.startActivityForResult(mgr.createScreenCaptureIntent(), wantAudio ? 203 : 202);
                        }
                    } else if (!enabled && CaptureService.screenActive) {
                        ctx.startService(new Intent(ctx, CaptureService.class).setAction(CaptureService.SCREEN));
                    }
                } else if (kind == 4) {
                    if (!enabled && !CaptureService.isCapturing()) return;
                    ctx.startService(new Intent(ctx, CaptureService.class)
                        .setAction(CaptureService.UVC_CONFIG)
                        .putExtra("enabled", enabled)
                        .putExtra("deviceId", deviceId != null ? deviceId : "default"));
                }
            } catch (Throwable t) {
                Log.e(TAG, "onNativeCaptureConfigured failed", t);
            }
        };
        if (act != null) act.runOnUiThread(work);
        else work.run();
    }

    static void handlePermissionResult(Activity act, int requestCode, int[] grantResults) {
        if (grantResults == null || grantResults.length == 0 || grantResults[0] != PackageManager.PERMISSION_GRANTED) return;
        if (requestCode == 200) {
            act.startService(new Intent(act, CaptureService.class)
                .setAction(CaptureService.CAMERA_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", sPendingCamDevice)
                .putExtra("zoom", sPendingCamZoom)
                .putExtra("exposure", sPendingCamExp));
        } else if (requestCode == 201) {
            act.startService(new Intent(act, CaptureService.class)
                .setAction(CaptureService.MIC_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", sPendingMicDevice));
        }
    }

    static void handleActivityResult(Activity act, int requestCode, int resultCode, Intent data) {
        if ((requestCode == 202 || requestCode == 203) && resultCode == Activity.RESULT_OK && data != null) {
            act.startService(new Intent(act, CaptureService.class)
                .setAction(CaptureService.SCREEN)
                .putExtra("resultCode", resultCode)
                .putExtra("consent", data)
                .putExtra("audio", requestCode == 203)
                .putExtra("maxDim", sPendingScreenMaxDim));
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

    public static String getDeviceHealthJson() {
        Context ctx = getAppContext();
        int thermal = 0, battery = -1;
        float tempC = 0f;
        boolean charging = false;
        if (ctx != null) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) thermal = pm.getCurrentThermalStatus();
                }
            } catch (Throwable ignored) {}
            try {
                Intent bi = ctx.registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (bi != null) {
                    int lvl = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                    int scale = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                    if (lvl >= 0 && scale > 0) battery = Math.round(lvl * 100f / scale);
                    int t = bi.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
                    if (t > 0) tempC = t / 10.0f;
                    int st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                    charging = (st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || st == android.os.BatteryManager.BATTERY_STATUS_FULL);
                }
            } catch (Throwable ignored) {}
        }
        org.json.JSONObject result = new org.json.JSONObject();
        try {
            result.put("thermal", thermal);
            result.put("temp_c", tempC);
            result.put("battery", battery);
            result.put("charging", charging);
            result.put("preview_fps_limit", ThermalController.previewFpsLimit());
            result.put("browser_fps_limit", ThermalController.browserFpsLimit());
            result.put("java_heap_mb", (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576);
            result.put("native_heap_mb", android.os.Debug.getNativeHeapAllocatedSize() / 1048576);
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

    public static void onRecordingFinished(String path) {
        Context ctx = getAppContext();
        if (ctx == null || path == null || path.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext();
        recordingExportStarted();
        RECORDING_EXPORT_EXECUTOR.execute(() -> {
            try {
                File src = new File(path);
                if (!src.isFile()) {
                    Log.e(TAG, "Recording finished but source file is missing: " + path);
                    return;
                }

                String absPath = src.getCanonicalPath();
                File privateRecordings = new File(appCtx.getFilesDir(), "recordings");
                String privatePath = privateRecordings.getCanonicalPath() + File.separator;
                boolean isPrivateRecording = absPath.startsWith(privatePath);
                String mime = recordingMimeType(src);

                if (isPrivateRecording && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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
            if (file.isFile()) onRecordingFinished(file.getAbsolutePath());
        }
    }

    private static String recordingMimeType(File file) {
        String name = file.getName().toLowerCase(java.util.Locale.US);
        if (name.endsWith(".mkv")) return "video/x-matroska";
        if (name.endsWith(".flv")) return "video/x-flv";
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

    public static String resolveContentUri(String uriStr) {
        return uriStr != null ? uriStr : "";
    }

    public static void onNativeShutdown() {}

    public static String listNdiMdnsSources() {
        return NdiDiscoveryManager.listMdnsSources();
    }

    public static void pickNdiLibrary() {}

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

    private ObsHost() {}
}
