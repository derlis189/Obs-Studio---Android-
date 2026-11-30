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
    private static native String runProbe(String files, String data, String libs, Surface surface);
    private final AtomicBoolean completed = new AtomicBoolean();
    private static final AtomicInteger recordingFinishedCallbacks = new AtomicInteger();

    public static void onRecordingFinished(String path) {
        if (path != null && !path.isEmpty()) recordingFinishedCallbacks.incrementAndGet();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        recordingFinishedCallbacks.set(0);
        NativeBridge.registerActivityHost(EgmRegressionActivity.class);
        final String runId = getIntent().getStringExtra("run_id");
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
                try (Image frame = r.acquireLatestImage()) {} catch (Throwable ignored) {}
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
                    getApplicationInfo().nativeLibraryDir, reader.getSurface());
                org.json.JSONObject result = new org.json.JSONObject(report);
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
