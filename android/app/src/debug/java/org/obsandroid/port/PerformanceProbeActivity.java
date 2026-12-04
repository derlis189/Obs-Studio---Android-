// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Debug-only: private test scene or real Program, local RTMP and MKV only. */
public final class PerformanceProbeActivity extends Activity {
    static { System.loadLibrary("obs-android-jni"); }
    private static native String command(String json);
    private static final class Run {
        volatile boolean stopRequested;
    }
    private static final AtomicReference<Run> activeRun = new AtomicReference<>();
    private static WeakReference<PerformanceProbeActivity> visibleProbe = new WeakReference<>(null);
    private Run attachedRun;
    private TextView status;
    private Button stop;

    private void attach(Run run) {
        attachedRun = run;
        visibleProbe = new WeakReference<>(this);
        stop.setEnabled(!run.stopRequested);
    }

    private void requestStop() {
        if (attachedRun == null) { finish(); return; }
        attachedRun.stopRequested = true;
        status.setText("Cerrando la grabación y las salidas de prueba…");
        stop.setEnabled(false);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra("stop_probe", false)) requestStop();
    }

    @Override public void onBackPressed() { requestStop(); }

    private static void writeAtomic(File destination, JSONObject report) throws Exception {
        File temporary = new File(destination.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(report.toString().getBytes(StandardCharsets.UTF_8));
        }
        java.nio.file.Files.move(temporary.toPath(), destination.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setText("Prueba local de rendimiento OBS en curso");
        content.addView(status);
        stop = new Button(this);
        stop.setText("Detener prueba");
        stop.setEnabled(false);
        stop.setOnClickListener(view -> requestStop());
        content.addView(stop);
        setContentView(content);

        Run existing = activeRun.get();
        if (existing != null) {
            attach(existing);
            if (getIntent().getBooleanExtra("stop_probe", false)) requestStop();
            return;
        }
        if (getIntent().getBooleanExtra("stop_probe", false)) { finish(); return; }
        String mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "smoke";
        final String selectedMode = mode;
        final int duration = Math.max(12, Math.min(3600, getIntent().getIntExtra("seconds", 15)));
        WebRemoteServer.ensureStarted(this);
        if ("editor".equals(selectedMode) || "vertical_editor".equals(selectedMode)) {
            boolean vertical = "vertical_editor".equals(selectedMode);
            String testAction = vertical ? "test_vertical_layout" : "test_editor_transform";
            String reportName = vertical ? "vertical-editor-checks.json" : "editor-checks.json";
            new Thread(() -> {
                try {
                    String request = new JSONObject().put("action", testAction).toString();
                    JSONObject report = new JSONObject(NativeBridge.flutterSceneSourceAction(request));
                    report.put("run_id", System.currentTimeMillis());
                    writeAtomic(new File(getFilesDir(), reportName), report);
                } catch (Exception error) { android.util.Log.e("ObsEditorCheck", "Editor regression failed", error); }
                runOnUiThread(this::finish);
            }, "OBS-EditorCheck").start();
            return;
        }
        if (getIntent().getBooleanExtra("remote_only", false)) { finish(); return; }
        Run run = new Run();
        if (!activeRun.compareAndSet(null, run)) { finish(); return; }
        attach(run);
        new Thread(() -> {
            JSONObject report = new JSONObject();
            JSONArray samples = new JSONArray();
            File destination = new File(getFilesDir(), "performance-" + selectedMode + ".json");
            boolean ownsProbe = false;
            try {
                if ("adaptive".equals(selectedMode)) {
                    report.put("prepare", new JSONObject(command("{\"action\":\"prepare\"}")));
                    Thread.sleep(2200);
                    report.put("prepared_health", new JSONObject(ObsHost.getDeviceHealthJson()));
                }
                report.put("run_id", System.currentTimeMillis());
                String fixture = getIntent().getStringExtra("fixture_url");
                if (fixture == null) fixture = new File(getFilesDir(), "performance-browser.html").getAbsolutePath();
                JSONObject request = new JSONObject().put("action", "begin").put("mode", selectedMode)
                    .put("file", fixture)
                    .put("recording", new File(getFilesDir(), "performance-" + selectedMode + ".mp4").getAbsolutePath());
                if ("screen_camera".equals(selectedMode) && !CaptureService.screenActive)
                    throw new IllegalStateException("Activa Pantalla en OBS antes de ejecutar este perfil.");
                report.put("begin", new JSONObject(command(request.toString())));
                if (!report.getJSONObject("begin").optBoolean("ok")) throw new IllegalStateException(report.getJSONObject("begin").toString());
                ownsProbe = true;
                for (int second = 0; second < duration && !run.stopRequested; ++second) {
                    Thread.sleep(1000);
                    if (run.stopRequested) break;
                    JSONObject sample = new JSONObject(command("{\"action\":\"sample\"}"));
                    sample.put("second", second + 1);
                    sample.put("health", new JSONObject(QtObsActivity.getDeviceHealthJson()));
                    samples.put(sample);
                    if (!sample.optBoolean("ok"))
                        throw new IllegalStateException(sample.optString("error", "La prueba de OBS dejó de responder."));
                    if (second >= 15 && ("camera".equals(selectedMode) || "screen_camera".equals(selectedMode)) && sample.optInt("camera_width") == 0)
                        throw new IllegalStateException("La cámara no entrega video al perfil de prueba.");
                    if (second >= 15 && "screen_camera".equals(selectedMode) && sample.optInt("screen_width") == 0)
                        throw new IllegalStateException("La pantalla no entrega video al perfil de prueba.");
                    if ("adaptive".equals(selectedMode)) {
                        if (second == 3 || second == 17) {
                            JSONArray sources = sample.getJSONObject("health").optJSONArray("browser_work");
                            if (sources != null) for (int i=0; i<sources.length(); ++i)
                                BrowserSourceManager.requestCaptureRefresh(sources.getJSONObject(i).getLong("id"));
                        }
                        if (second == 8) command("{\"action\":\"scale\",\"scale\":1}");
                        if (second == 14) command("{\"action\":\"scale\",\"scale\":0.5}");
                        if (second == 22) command("{\"action\":\"visibility\",\"visible\":false}");
                        if (second == 25) command("{\"action\":\"visibility\",\"visible\":true}");
                    }
                    if ("smoke".equals(selectedMode) && second == 7)
                        report.put("stop_first", new JSONObject(command("{\"action\":\"stop_first\"}")));
                    if ("codecs".equals(selectedMode)) {
                        if (second == 3) command("{\"action\":\"independent_start\"}");
                        if (second == 8) command("{\"action\":\"independent_stop\"}");
                    }
                    if (sample.getJSONObject("health").optInt("thermal") >= 4)
                        throw new IllegalStateException("Prueba local detenida por estado térmico crítico de Android");
                    if ("resize".equals(selectedMode)) {
                        if (second == 3 || second == 12) command("{\"action\":\"resize\",\"width\":1280,\"height\":720}");
                        if (second == 6) command("{\"action\":\"visibility\",\"visible\":false}");
                        if (second == 9) command("{\"action\":\"visibility\",\"visible\":true}");
                        if (second == 15) command("{\"action\":\"resize\",\"width\":640,\"height\":360}");
                    }
                    report.put("samples", samples);
                    try (FileOutputStream trace = new FileOutputStream(new File(getFilesDir(), "performance-" + selectedMode + ".ndjson"), second != 0)) {
                        trace.write((sample.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    JSONObject progress = new JSONObject().put("run_id", report.getLong("run_id"))
                        .put("mode", selectedMode).put("count", samples.length()).put("last", sample);
                    writeAtomic(new File(getFilesDir(), "performance-" + selectedMode + "-progress.json"), progress);
                }
                report.put("completed", !run.stopRequested);
                if (run.stopRequested) report.put("cancelled", true);
            } catch (Exception error) {
                try { report.put("error", error.toString()); } catch (Exception ignored) { }
            } finally {
                if (ownsProbe) {
                    try { report.put("end", new JSONObject(command("{\"action\":\"end\"}"))); }
                    catch (Exception ignored) { }
                }
            }
            try { writeAtomic(destination, report); } catch (Exception error) { android.util.Log.e("ObsPerformanceProbe", "Report write failed", error); }
            runOnUiThread(() -> {
                activeRun.compareAndSet(run, null);
                PerformanceProbeActivity screen = visibleProbe.get();
                if (screen != null && screen.attachedRun == run) screen.finish();
            });
        }, "OBS-PerformanceProbe").start();
    }
}
