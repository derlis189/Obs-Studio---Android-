// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.view.Surface;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Brief real capture test, only in the isolated package with a granted camera permission. */
final class GpuCaptureRegression {
    private static native boolean begin(String files, String data, String libs, Surface surface);
    private static native boolean selectSource(boolean camera, String file);
    private static native void end();
    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }
    static void run(Activity activity, String files, String data, Surface surface, JSONObject report) throws Exception {
        boolean begun = false;
        CameraController camera = null;
        try {
            begun = begin(files, data, activity.getApplicationInfo().nativeLibraryDir, surface);
            require(begun, "GPU capture fixture did not start");
            if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                require(selectSource(true, ""), "GPU camera source unavailable");
                JSONObject before = new JSONObject(NativeBridge.getGpuTransferStats());
                AtomicBoolean failed = new AtomicBoolean();
                for (int epoch = 0; epoch < 2; ++epoch) {
                    camera = new CameraController(activity, "default@720:30", 1.0f, 0, () -> failed.set(true));
                    camera.start();
                    Thread.sleep(2500);
                    camera.stop(); camera = null;
                    EngineRuntime.EXECUTOR.submit(() -> {}).get(3, java.util.concurrent.TimeUnit.SECONDS);
                    require(!failed.get(), "camera failed during GPU lifecycle test");
                }
                long deadline = android.os.SystemClock.elapsedRealtime() + 2000;
                while (GpuImageLease.pendingImages() != 0 && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(10);
                JSONObject after = new JSONObject(NativeBridge.getGpuTransferStats());
                long frames = after.getLong("async_releases") - before.getLong("async_releases");
                require(frames >= 20 && GpuImageLease.pendingImages() == 0, "camera GPU frames missing or not retired: " + after);
                report.put("camera_gpu_lifecycle", new JSONObject().put("pass", true).put("reopens", 2)
                    .put("asyncFrames", frames).put("pendingAfterStop", GpuImageLease.pendingImages()));
            } else report.put("camera_gpu_lifecycle", "permission_not_granted");

            String file = report.getJSONArray("recording_files").getString(0);
            JSONObject before = new JSONObject(NativeBridge.getGpuTransferStats());
            int blueBefore = EgmRegressionActivity.bluePreviewFrames();
            require(selectSource(false, file), "hardware decoder fixture unavailable");
            Thread.sleep(2500);
            JSONObject after = new JSONObject(NativeBridge.getGpuTransferStats());
            long frames = after.getLong("async_releases") - before.getLong("async_releases");
            int blueFrames = EgmRegressionActivity.bluePreviewFrames() - blueBefore;
            require(frames >= 10, "hardware decoder did not submit GPU frames: " + frames);
            report.put("decoder_gpu_release_fence", new JSONObject().put("pass", true)
                .put("asyncFrames", frames).put("bluePreviewFrames", blueFrames)
                .put("previewPixelsVerified", blueFrames >= 5));
        } finally {
            if (camera != null) camera.stop();
            if (begun) end();
        }
    }
}
