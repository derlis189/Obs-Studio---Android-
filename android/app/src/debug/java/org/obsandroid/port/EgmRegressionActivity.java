package org.obsandroid.port;

import android.app.Activity;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.Os;
import android.view.Surface;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Debug-only isolated libobs regression. Never registers camera/microphone hosts. */
public final class EgmRegressionActivity extends Activity {
    private static native String runProbe(String files, String data, String libs, Surface surface, boolean nativeOnly);
    private static EgmRegressionActivity regressionActivity;
    private final AtomicBoolean completed = new AtomicBoolean();
    private static final AtomicInteger recordingFinishedCallbacks = new AtomicInteger();
    private static final AtomicInteger blueFrames = new AtomicInteger();
    static int bluePreviewFrames() { return blueFrames.get(); }

    private static final AtomicBoolean broadcastKeepalive = new AtomicBoolean();
    private static final AtomicBoolean invalidRecordingCallback = new AtomicBoolean();
    public static String getVideoCodecConfigJson(String request) { return CodecSelector.videoConfig(request); }
    public static void setBroadcastKeepalive(boolean active) { broadcastKeepalive.set(active); }
    public static boolean isBroadcastKeepaliveActive() { return broadcastKeepalive.get(); }

    public static void onRecordingFinished(String path) {
        if (path != null && !path.isEmpty()) {
            recordingFinishedCallbacks.incrementAndGet();
            if (new File(path).getName().startsWith("OBS_") && path.endsWith(".mp4")) {
                android.media.MediaExtractor extractor = new android.media.MediaExtractor();
                try {
                    extractor.setDataSource(path);
                    if (extractor.getTrackCount() != 3) invalidRecordingCallback.set(true);
                } catch (Exception error) { invalidRecordingCallback.set(true); }
                finally { extractor.release(); }
            }
        }
    }

    public static boolean diagnosticRejectsActiveOutputs() throws InterruptedException {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean rejected = new AtomicBoolean();
        GraphicsDiagnostics.run(regressionActivity, result -> {
            rejected.set("outputsActive".equals(result.optString("failedStage"))); done.countDown();
        });
        return done.await(2, java.util.concurrent.TimeUnit.SECONDS) && rejected.get();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        regressionActivity = this;
        recordingFinishedCallbacks.set(0);
        NativeBridge.registerActivityHost(EgmRegressionActivity.class);
        final String runId = getIntent().getStringExtra("run_id");
        final boolean nativeOnly = getIntent().getBooleanExtra("native_integration_only", false);
        TextView label = new TextView(this);
        label.setText("Verificando regresiones EGM con datos aislados…");
        setContentView(label);
        new Handler(getMainLooper()).postDelayed(() -> {
            if (completed.get()) return;
            try {
                Files.write(new File(getFilesDir(), "egm-regression.json").toPath(),
                    "{\"pass\":false,\"error\":\"regression timed out\"}".getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
            // Only the dedicated :egmtest process; the production process is independent.
            android.os.Process.killProcess(android.os.Process.myPid());
        }, 60000);
        new Thread(() -> {
            HandlerThread consumer = new HandlerThread("egm-image-consumer");
            consumer.start();
            ImageReader reader = ImageReader.newInstance(320, 240, PixelFormat.RGBA_8888, 3);
            reader.setOnImageAvailableListener(r -> {
                try (Image frame = r.acquireLatestImage()) {
                    if (frame == null) return;
                    Image.Plane plane = frame.getPlanes()[0];
                    java.nio.ByteBuffer pixels = plane.getBuffer();
                    int offset = frame.getHeight() / 2 * plane.getRowStride() + frame.getWidth() / 2 * plane.getPixelStride();
                    if ((pixels.get(offset) & 255) < 50 && (pixels.get(offset + 1) & 255) < 50 && (pixels.get(offset + 2) & 255) > 180)
                        blueFrames.incrementAndGet();
                } catch (Throwable ignored) {}
            }, new Handler(consumer.getLooper()));
            String report;
            try {
                ObsHost.recordingExportStarted();
                boolean exportBlocked = !ObsHost.reserveUiSwitch();
                ObsHost.recordingExportFinished();
                if (!exportBlocked || !ObsHost.reserveUiSwitch()) throw new IllegalStateException("export reservation failed");
                ObsHost.recordingExportStarted();
                boolean lateExportBlocksHandoff = !ObsHost.canHandoffUiSwitch();
                ObsHost.recordingExportFinished();
                if (!lateExportBlocksHandoff || !ObsHost.canHandoffUiSwitch())
                    throw new IllegalStateException("late export did not block handoff");
                ObsHost.cancelUiSwitch();
                ObsHost.prepareObsAssets(this);
                File isolated = new File(getFilesDir(), "egm-regression-" + System.currentTimeMillis());
                if (!isolated.mkdirs()) throw new IllegalStateException("isolated directory unavailable");
                Os.symlink(new File(getFilesDir(), "obs-modules").getAbsolutePath(), new File(isolated, "obs-modules").getAbsolutePath());
                NativeBridge.configurePaths(isolated.getAbsolutePath(), new File(getFilesDir(), "obs-data").getAbsolutePath(),
                    getApplicationInfo().nativeLibraryDir);
                NativeBridge.reopenSession();
                report = runProbe(isolated.getAbsolutePath(), new File(getFilesDir(), "obs-data").getAbsolutePath(),
                    getApplicationInfo().nativeLibraryDir, reader.getSurface(), nativeOnly);
                org.json.JSONObject result = new org.json.JSONObject(report);
                if (!nativeOnly) {
                    if (result.optBoolean("pass")) GpuCaptureRegression.run(this, isolated.getAbsolutePath(),
                        new File(getFilesDir(), "obs-data").getAbsolutePath(), reader.getSurface(), result);
                    GraphicsFeatureRegression.run(this, result);
                    VtsApiRegression.run(result);
                }
                if (nativeOnly && result.optBoolean("pass") && getIntent().getBooleanExtra("camera_pair", false)) {
                    CameraPairRegression.run(this, isolated.getAbsolutePath(),
                        new File(getFilesDir(), "obs-data").getAbsolutePath(), reader.getSurface(), result);
                }
                if (invalidRecordingCallback.get()) result.put("pass", false).put("error", "recording callback ran before MP4 tracks were readable");
                result.put("mp4_tracks_readable_in_finished_callback", !invalidRecordingCallback.get());
                if (nativeOnly) {
                    int[] rear = {90, 180, 270, 0};
                    int[] front = {270, 180, 90, 0};
                    for (int i = 0; i < rear.length; ++i) {
                        if (CameraController.cameraFrameRotation(90, i * 90, false) != rear[i] ||
                                CameraController.cameraFrameRotation(270, i * 90, true) != front[i]) {
                            throw new IllegalStateException("Camera frame compensation mismatch at " + i * 90);
                        }
                    }
                    result.put("camera_portrait_and_landscape_compensation", true);
                }
                org.json.JSONObject hardware = new org.json.JSONObject(DeviceHardwareProfiler.collectJson(this));
                org.json.JSONObject platform = new org.json.JSONObject();
                for (String key : new String[]{"h264_hw", "h264_1080p60", "h264_2160p60",
                        "hevc_hw", "hevc_1080p60", "av1_hw", "camera2", "camera2_concurrent_ids"}) {
                    if (hardware.has(key)) platform.put(key, hardware.get(key));
                }
                result.put("advertised_android_capabilities", platform);
                boolean handoffTestRan = result.optBoolean("mode_switch_waits_for_recording_finished_callback", false);
                boolean callbackReachedJava = recordingFinishedCallbacks.get() > 0;
                result.put("java_recording_finished_callback", callbackReachedJava);
                if (result.optBoolean("pass", false) && handoffTestRan && !callbackReachedJava) {
                    result.put("pass", false).put("error", "recording-finished callback did not reach Java");
                }
                report = result.put("run_id", runId)
                    .put("java_export_reservation", true)
                    .put("java_late_export_blocks_handoff", true).toString();
            } catch (Throwable error) {
                report = "{\"pass\":false,\"run_id\":" + org.json.JSONObject.quote(runId)
                    + ",\"error\":" + org.json.JSONObject.quote(error.toString()) + "}";
            } finally {
                reader.close();
                consumer.quitSafely();
            }
            completed.set(true);
            try { Files.write(new File(getFilesDir(), "egm-regression.json").toPath(), report.getBytes(StandardCharsets.UTF_8)); }
            catch (Exception error) { android.util.Log.e("EgmRegression", "report write", error); }
            android.util.Log.i("EgmRegression", report);
            final String result = report;
            runOnUiThread(() -> label.setText(result));
        }, "egm-regression").start();
    }
}
