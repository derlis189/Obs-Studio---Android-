// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.os.Process;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

final class GraphicsFeatureRegression {
    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }
    private static JSONObject probe(Context context, boolean crash) throws Exception {
        for (int attempt = 0; attempt < 20; ++attempt) {
            AtomicReference<JSONObject> result = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            GraphicsDiagnostics.run(context, crash, report -> { result.set(report); done.countDown(); });
            require(done.await(16, TimeUnit.SECONDS), "isolated diagnostic callback timed out");
            JSONObject report = result.get();
            if (report == null || !"diagnosticBusy".equals(report.optString("failedStage"))) return report;
            Thread.sleep(200);
        }
        throw new IllegalStateException("previous graphics diagnostic remained busy");
    }
    static void run(Context context, JSONObject report) throws Exception {
        String previous = GraphicsDriverSelector.currentChoice(context);
        boolean canSelect = GraphicsDriverSelector.canWriteSecureSettings(context);
        try {
            if (canSelect) require(GraphicsDriverSelector.applyChoice(context, GraphicsDriverSelector.CHOICE_NATIVE) == null, "cannot select native test driver");
            JSONObject first = probe(context, false);
            require(first.optBoolean("compatible"), "graphics diagnostic failed: " + first);
            require(first.getInt("probePid") != Process.myPid(), "graphics diagnostic ran in the engine process");
            require(first.getInt("encodedPackets") > 0 && first.getBoolean("ahbRgbaImport") && first.getBoolean("gpuFence"), "incomplete graphics checks");
            require(first.getBoolean("alphaBlend") && first.getBoolean("sRgbSampling"), "compositor pixel checks failed");
            require(first.getJSONObject("imageRetirement").getBoolean("pass")
                && first.getJSONObject("imageRetirement").getInt("frames") == 24, "GPU image retirement failed");
            if (canSelect) require(!first.optString("renderer").toLowerCase(java.util.Locale.ROOT).contains("angle"),
                "requested native GLES was not loaded in child process");
            report.put(canSelect ? "graphics_probe_native" : "graphics_probe_current", first);
            JSONObject next;
            if (canSelect) {
                require(GraphicsDriverSelector.applyChoice(context, GraphicsDriverSelector.CHOICE_ANGLE) == null, "cannot select ANGLE test driver");
                next = probe(context, false);
                require(next.optBoolean("compatible"), "ANGLE probe failed: " + next);
                String renderer = next.optString("renderer").toLowerCase(java.util.Locale.ROOT);
                require(renderer.contains("angle") && renderer.contains("vulkan"), "requested ANGLE Vulkan was not loaded in child process");
                report.put("graphics_probe_angle", next);
                require(GraphicsDiagnostics.validateBlocking(context, GraphicsDriverSelector.CHOICE_NATIVE) != null,
                    "diagnostic accepted ANGLE while native GLES was requested");
                report.put("graphics_probe_expected_driver_check", true);
            } else next = probe(context, false);
            require(next.optBoolean("compatible") && next.getInt("probePid") != first.getInt("probePid"), "probe process was reused across diagnostics");
            JSONObject crashed = probe(context, true);
            require(!crashed.optBoolean("compatible") && "serviceCrashed".equals(crashed.optString("failedStage")), "probe crash was not isolated/detected: " + crashed);
            report.put("graphics_probe_crash_isolated", true);
            report.put("graphics_probe_fresh_process", true);
        } finally {
            if (canSelect && previous != null) require(GraphicsDriverSelector.applyChoice(context, previous) == null, "test driver selection was not restored");
        }
    }
}
