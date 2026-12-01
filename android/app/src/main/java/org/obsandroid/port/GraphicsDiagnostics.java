// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;
import android.widget.Toast;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

final class GraphicsDiagnostics {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    static JSONObject failure(String reason) {
        JSONObject out = new JSONObject();
        try { out.put("compatible", false).put("failedStage", reason); } catch (Exception ignored) {}
        return out;
    }

    static void run(Context context, Consumer<JSONObject> callback) { run(context, false, callback); }

    static void run(Context context, boolean simulateCrash, Consumer<JSONObject> callback) {
        Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (!BUSY.compareAndSet(false, true)) { callback.accept(failure("diagnosticBusy")); return; }
            if (NativeBridge.hasActiveVideoOutputs()) {
                BUSY.set(false); callback.accept(failure("outputsActive")); return;
            }
            new Request(app, simulateCrash, callback).start();
        });
    }

    private static final class Request implements ServiceConnection {
        final Context context;
        final boolean crash;
        final Consumer<JSONObject> callback;
        final long started = SystemClock.elapsedRealtime();
        final Intent intent;
        boolean bound, done;
        JSONObject report;
        Messenger service;
        final Runnable timeout;
        Request(Context context, boolean crash, Consumer<JSONObject> callback) {
            this.context = context; this.crash = crash; this.callback = callback;
            intent = new Intent(context, GraphicsProbeService.class);
            timeout = () -> {
                report = failure("diagnosticTimeout");
                context.stopService(intent);
                MAIN.postDelayed(() -> finish(report), 1000);
            };
        }
        void start() {
            MAIN.postDelayed(timeout, 12000);
            try {
                bound = context.bindService(intent, this, Context.BIND_AUTO_CREATE);
                if (!bound) finish(failure("serviceBindFailed"));
            } catch (Exception error) { finish(failure("serviceBindException")); }
        }
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (done) return;
            service = new Messenger(binder);
            Message request = Message.obtain(null, crash && (context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 ? 3 : 1);
            try {
                // Send only video requirements; profile credentials stay in the studio process.
                JSONObject settings = new JSONObject(NativeBridge.flutterGetSettings());
                String encoder = settings.optString("encoder");
                JSONObject video = new JSONObject().put("mime", encoder.contains("hevc") ? "video/hevc" : "video/avc")
                    .put("width", settings.optInt("outW", 320)).put("height", settings.optInt("outH", 240))
                    .put("fps", settings.optInt("fps", 30)).put("bitrate", settings.optInt("vBitrate", 1000) * 1000)
                    .put("mode", 2);
                Bundle data = new Bundle(); data.putString("codec_request", video.toString()); request.setData(data);
            } catch (Exception ignored) { /* The service retains its small default workload. */ }
            request.replyTo = new Messenger(new Handler(Looper.getMainLooper(), message -> {
                if (done) return true;
                try { report = new JSONObject(message.getData().getString("report", "{}")); }
                catch (Exception error) { report = failure("invalidProbeReport"); }
                // Completion is published only after the child process has gone away.
                // The next probe must load its driver in a fresh process.
                try { service.send(Message.obtain(null, 2)); }
                catch (Exception error) { finish(failure("serviceStopFailed")); }
                return true;
            }));
            try { service.send(request); } catch (Exception error) { finish(failure("serviceRequestFailed")); }
        }
        @Override public void onServiceDisconnected(ComponentName name) { finish(report != null ? report : failure("serviceCrashed")); }
        @Override public void onBindingDied(ComponentName name) { finish(report != null ? report : failure("serviceCrashed")); }
        @Override public void onNullBinding(ComponentName name) { finish(failure("nullService")); }
        void finish(JSONObject result) {
            if (done) return;
            done = true; MAIN.removeCallbacks(timeout);
            if (bound) { try { context.unbindService(this); } catch (Exception ignored) {} bound = false; }
            context.stopService(intent);
            try {
                result.put("elapsedTotalMs", SystemClock.elapsedRealtime() - started)
                    .put("timestampMs", System.currentTimeMillis());
                JSONArray history;
                try { history = new JSONArray(context.getSharedPreferences("obs_android_prefs", Context.MODE_PRIVATE).getString("graphics_diagnostics", "[]")); }
                catch (Exception error) { history = new JSONArray(); }
                JSONArray bounded = new JSONArray();
                for (int i = Math.max(0, history.length() - 2); i < history.length(); i++) bounded.put(history.get(i));
                bounded.put(result);
                context.getSharedPreferences("obs_android_prefs", Context.MODE_PRIVATE).edit()
                    .putString("graphics_diagnostics", bounded.toString()).apply();
            } catch (Exception ignored) {}
            BUSY.set(false); callback.accept(result);
        }
    }

    /** Called only from an engine/control worker, never Android's UI thread. */
    static String validateBlocking(Context context, String choice) {
        if (Looper.myLooper() == Looper.getMainLooper()) return "El diagnóstico no puede bloquear la interfaz.";
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<JSONObject> result = new AtomicReference<>();
        run(context, report -> { result.set(report); completed.countDown(); });
        try {
            if (!completed.await(15, TimeUnit.SECONDS)) return "El diagnóstico gráfico excedió el tiempo de espera.";
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); return "Diagnóstico interrumpido."; }
        JSONObject report = result.get();
        if (report == null || !report.optBoolean("compatible")) return "El controlador no superó el diagnóstico: " + (report == null ? "sin respuesta" : report.optString("failedStage", "desconocido"));
        String renderer = report.optString("renderer", "").toLowerCase(java.util.Locale.ROOT);
        if (GraphicsDriverSelector.CHOICE_ANGLE.equals(choice) && (!renderer.contains("angle") || !renderer.contains("vulkan")))
            return "Android no cargó Vulkan mediante ANGLE en el proceso de prueba.";
        if (GraphicsDriverSelector.CHOICE_NATIVE.equals(choice) && renderer.contains("angle"))
            return "Android sigue forzando ANGLE; no se pudo probar OpenGL ES nativo.";
        return null;
    }

    static void show(Activity activity) {
        Toast.makeText(activity, "Comprobando gráficos en un proceso separado…", Toast.LENGTH_SHORT).show();
        run(activity, report -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            String text = report.optBoolean("compatible")
                ? "Prueba completada: colores, transparencia, reutilización de imágenes y codificación por hardware.\n\n"
                    + report.optInt("width") + "×" + report.optInt("height") + " a " + report.optInt("fps") + " FPS\n"
                    + report.optString("renderer")
                : "No se pudo completar la prueba: " + report.optString("failedStage") + "\n\nDetené grabaciones y emisiones antes de comprobar los gráficos.";
            new AlertDialog.Builder(activity).setTitle("Diagnóstico gráfico")
                .setMessage(text).setPositiveButton("Cerrar", null)
                .setNeutralButton("Copiar informe", (dialog, which) -> {
                    android.content.ClipboardManager clipboard = activity.getSystemService(android.content.ClipboardManager.class);
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Diagnóstico OBS", report.toString()));
                }).show();
        });
    }
    private GraphicsDiagnostics() {}
}
