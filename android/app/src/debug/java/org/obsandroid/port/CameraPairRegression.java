// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Surface;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Real Camera2 sessions against two independently routed libobs sources. */
final class CameraPairRegression {
    private static native boolean createSources();
    private static native int[] sourceWidths();
    private static native void releaseSources();

    private static final String REAR = "{\"spec\":\"back@720:30\",\"zoom\":1}";
    private static final String FRONT = "{\"spec\":\"front@480:30\",\"zoom\":1}";

    static void run(Activity activity, String files, String data, Surface surface, JSONObject report) throws Exception {
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            throw new IllegalStateException("Concurrent camera test requires CAMERA permission");
        if (!GpuCaptureRegression.begin(files, data, activity.getApplicationInfo().nativeLibraryDir, surface))
            throw new IllegalStateException("Camera pair test could not start OBS");
        ExecutorService stop = Executors.newSingleThreadExecutor();
        Handler main = new Handler(activity.getMainLooper());
        CameraGroup group = new CameraGroup(activity, main, stop, () -> true, active -> {});
        try {
            if (!createSources()) throw new IllegalStateException("Camera pair sources missing");
            main.post(() -> group.update("[" + REAR + "," + FRONT + "]"));
            int[] pair = awaitWidths(true);
            if (pair[0] <= pair[1]) throw new IllegalStateException("Camera signals were not independent");
            main.post(() -> group.update("[" + REAR + "]"));
            int[] single = awaitWidths(false);
            report.put("camera_pair_real", new JSONObject().put("rear_width", pair[0])
                .put("front_width", pair[1]).put("rear_after_hide", single[0]).put("front_after_hide", single[1]));
        } finally {
            CountDownLatch queued = new CountDownLatch(1);
            main.post(() -> { group.stop(); queued.countDown(); });
            queued.await(4, TimeUnit.SECONDS);
            stop.shutdown();
            if (!stop.awaitTermination(6, TimeUnit.SECONDS))
                throw new IllegalStateException("Camera producers did not close");
            releaseSources();
            GpuCaptureRegression.end();
        }
    }

    private static int[] awaitWidths(boolean dual) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 11000;
        int[] widths;
        do {
            widths = sourceWidths();
            if (widths[0] > 0 && (dual ? widths[1] > 0 : widths[1] == 0)) return widths;
            Thread.sleep(80);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IllegalStateException("No matching camera frames: " + java.util.Arrays.toString(widths));
    }
}
