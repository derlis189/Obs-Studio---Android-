// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import org.json.JSONObject;

final class GraphicsPerformanceSettings {
    static boolean isEnabled(Context context) {
        return context.getSharedPreferences("obs_android_prefs", Context.MODE_PRIVATE)
            .getBoolean("adaptive_performance", false);
    }

    static void setEnabled(Context context, boolean enabled) {
        NativeBridge.setPerformanceHintsEnabled(enabled);
        context.getSharedPreferences("obs_android_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("adaptive_performance", enabled).apply();
    }

    static void show(Activity activity) {
        if (Build.VERSION.SDK_INT < 33) {
            new AlertDialog.Builder(activity).setTitle("Rendimiento adaptativo")
                .setMessage("Los avisos nativos de rendimiento requieren Android 13 o posterior. OBS sigue usando el control térmico habitual.")
                .setPositiveButton("Cerrar", null).show();
            return;
        }
        String status = "Se comprobará la disponibilidad al activarlo.";
        try {
            JSONObject stats = new JSONObject(NativeBridge.getPerformanceHintsStats());
            if (stats.optBoolean("thermalSuspended")) status = "Suspendido por temperatura.";
            else if (stats.optBoolean("active")) status = "Activo en el hilo de composición.";
            else if (stats.optInt("availability") < 0) status = "Este sistema no ofrece ADPF nativo.";
            else if (stats.optInt("lastError") != 0) status = "El sistema no pudo crear o mantener la sesión.";
            else if (!stats.optBoolean("enabled")) status = "Desactivado.";
        } catch (Exception ignored) {}
        boolean[] choice = {isEnabled(activity)};
        new AlertDialog.Builder(activity).setTitle("Rendimiento adaptativo (ADPF)")
            .setMessage(status + "\n\nOBS informa a Android cuánto tarda la composición. Android decide cómo repartir los recursos. No cambia resolución, bitrate ni FPS; se suspende con temperatura alta. La mejora depende del dispositivo.")
            .setPositiveButton(choice[0] ? "Desactivar" : "Activar", (dialog, which) -> setEnabled(activity, !choice[0]))
            .setNegativeButton("Cerrar", null).show();
    }
    private GraphicsPerformanceSettings() {}
}
