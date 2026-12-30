// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * In-app selector for Android's per-app ANGLE (Vulkan) vs native OpenGL ES graphics driver.
 * Updates Settings.Global when WRITE_SECURE_SETTINGS is granted and restarts OBS through
 * ModeSwitchActivity so the fresh process loads the chosen driver after saving state.
 */
final class GraphicsDriverSelector {
    private static final String TAG = "GraphicsDriverSelector";
    static final String CHOICE_DEFAULT = "default";
    static final String CHOICE_NATIVE = "native";
    static final String CHOICE_ANGLE = "angle";

    private static final String KEY_ANGLE_PKGS = "angle_gl_driver_selection_pkgs";
    private static final String KEY_ANGLE_VALUES = "angle_gl_driver_selection_values";
    private static final String KEY_ANGLE_ALL = "angle_gl_driver_all_angle";
    private static final String KEY_ANGLE_FEATURES = "angle_egl_features";
    private static final Pattern SAFE_SETTING_PATTERN = Pattern.compile("^[A-Za-z0-9.,_:-]*$");

    private static final class DriverState {
        final String rawPkgs;
        final String rawVals;
        final List<String> pkgs;
        final List<String> vals;
        final int pkgIndex;
        final String currentChoice; // CHOICE_DEFAULT, CHOICE_NATIVE, or CHOICE_ANGLE
        final boolean allAngleForced;
        final String error;

        DriverState(String rawPkgs, String rawVals, List<String> pkgs, List<String> vals,
                    int pkgIndex, String currentChoice, boolean allAngleForced, String error) {
            this.rawPkgs = rawPkgs;
            this.rawVals = rawVals;
            this.pkgs = pkgs;
            this.vals = vals;
            this.pkgIndex = pkgIndex;
            this.currentChoice = currentChoice;
            this.allAngleForced = allAngleForced;
            this.error = error;
        }
    }

    static boolean canWriteSecureSettings(Context ctx) {
        return ctx != null && ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;
    }

    static String grantCommand(Context ctx) {
        return "adb shell pm grant " + ctx.getPackageName() + " " + Manifest.permission.WRITE_SECURE_SETTINGS;
    }

    static boolean showDialog(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        new AlertDialog.Builder(activity)
            .setTitle(ObsLanguage.t(activity, "Gráficos y rendimiento", "Gráficos e desempenho", "Graphics & performance"))
            .setItems(new String[]{
                ObsLanguage.t(activity, "Controlador gráfico", "Driver gráfico", "Graphics driver"),
                ObsLanguage.t(activity, "Comprobar compatibilidad", "Verificar compatibilidade", "Check compatibility"),
                ObsLanguage.t(activity, "Rendimiento adaptativo (ADPF)", "Desempenho adaptativo (ADPF)", "Adaptive performance (ADPF)")
            }, (dialog, item) -> {
                if (item == 0) showDriverDialog(activity);
                else if (item == 1) GraphicsDiagnostics.show(activity);
                else GraphicsPerformanceSettings.show(activity);
            }).setNegativeButton(ObsLanguage.t(activity, "Cerrar", "Fechar", "Close"), null).show();
        return true;
    }

    static String currentChoice(Context context) {
        DriverState state = readState(context);
        return state.error == null ? state.currentChoice : null;
    }

    static boolean showDriverDialog(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        Context appCtx = activity.getApplicationContext();
        DriverState state = readState(appCtx);
        if (!canWriteSecureSettings(appCtx)) {
            showPermissionRequiredDialog(activity, state);
            return true;
        }
        if (state.error != null) {
            showConfigMismatchDialog(activity, state.error);
            return true;
        }
        showSelectorDialog(activity, state);
        return true;
    }

    private static void showPermissionRequiredDialog(Activity activity, DriverState state) {
        final String cmd = grantCommand(activity);
        String currentLabel = choiceLabel(state.error == null ? state.currentChoice : CHOICE_DEFAULT);
        String message = ObsLanguage.t(activity,
            "Controlador configurado actualmente: " + currentLabel + "\n\n"
                + "Para cambiar entre Vulkan (ANGLE) y OpenGL ES directamente desde el celular, "
                + "otorgá este permiso una sola vez por ADB:\n\n" + cmd,
            "Driver configurado atualmente: " + currentLabel + "\n\n"
                + "Para alternar entre Vulkan (ANGLE) e OpenGL ES diretamente pelo celular, "
                + "conceda esta permissão uma única vez via ADB:\n\n" + cmd,
            "Currently configured driver: " + currentLabel + "\n\n"
                + "To switch between Vulkan (ANGLE) and OpenGL ES directly from the phone, "
                + "grant this permission once via ADB:\n\n" + cmd);
        AlertDialog dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(ObsLanguage.t(activity, "Controlador gráfico", "Driver gráfico", "Graphics driver"))
            .setMessage(message)
            .setPositiveButton(ObsLanguage.t(activity, "Copiar comando", "Copiar comando", "Copy command"), (d, w) -> {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Permiso ADB OBS", cmd));
                    Toast.makeText(activity, ObsLanguage.t(activity,
                        "Comando ADB copiado", "Comando ADB copiado", "ADB command copied"), Toast.LENGTH_SHORT).show();
                }
            })
            .setNeutralButton(ObsLanguage.t(activity, "Opciones del sistema", "Opções do sistema", "System options"), (d, w) -> {
                if (!openSystemGraphicsSettings(activity)) {
                    Toast.makeText(activity, ObsLanguage.t(activity,
                        "Android no ofrece este panel. Puedes usar ADB.",
                        "O Android não oferece este painel. Você pode usar o ADB.",
                        "Android does not offer this panel. You can use ADB."),
                        Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton(ObsLanguage.t(activity, "Cerrar", "Fechar", "Close"), null)
            .create();
        dialog.setOnDismissListener(d -> ObsHost.reapplyImmersiveMode(activity));
        dialog.show();
    }

    private static void showConfigMismatchDialog(Activity activity, String error) {
        AlertDialog dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(ObsLanguage.t(activity, "Controlador gráfico", "Driver gráfico", "Graphics driver"))
            .setMessage(error)
            .setPositiveButton(ObsLanguage.t(activity, "Opciones del sistema", "Opções do sistema", "System options"), (d, w) -> {
                if (!openSystemGraphicsSettings(activity)) {
                    Toast.makeText(activity, ObsLanguage.t(activity,
                        "Android no ofrece este panel. Puedes usar ADB.",
                        "O Android não oferece este painel. Você pode usar o ADB.",
                        "Android does not offer this panel. You can use ADB."),
                        Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton(ObsLanguage.t(activity, "Cerrar", "Fechar", "Close"), null)
            .create();
        dialog.setOnDismissListener(d -> ObsHost.reapplyImmersiveMode(activity));
        dialog.show();
    }

    private static void showSelectorDialog(Activity activity, DriverState state) {
        float density = activity.getResources().getDisplayMetrics().density;
        int padH = Math.round(20 * density);
        int padV = Math.round(12 * density);
        int radioPadV = Math.round(10 * density);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(padH, padV, padH, Math.round(4 * density));
        scroll.addView(container);

        TextView subtitle = new TextView(activity);
        String note = ObsLanguage.t(activity,
            "Al aplicar un cambio, OBS guarda la colección, prueba el controlador en otro proceso y se reinicia si supera la comprobación.",
            "Ao aplicar uma alteração, o OBS salva a coleção, testa o driver em outro processo e reinicia se passar na verificação.",
            "When applying a change, OBS saves the collection, tests the driver in another process, and restarts if it passes the check.");
        if (state.allAngleForced) {
            note += "\n\n" + ObsLanguage.t(activity,
                "Aviso: Android tiene ANGLE forzado para todas las apps en Opciones de desarrollador.",
                "Aviso: O Android está com ANGLE forçado para todos os apps nas Opções do desenvolvedor.",
                "Notice: Android has ANGLE forced for all apps in Developer options.");
        }
        subtitle.setText(note);
        subtitle.setTextSize(13f);
        subtitle.setPadding(0, 0, 0, padV);
        container.addView(subtitle);

        RadioGroup group = new RadioGroup(activity);
        group.setOrientation(RadioGroup.VERTICAL);

        final String[] choices = new String[]{CHOICE_DEFAULT, CHOICE_NATIVE, CHOICE_ANGLE};
        final String[] labels = new String[]{
            ObsLanguage.t(activity, "Predeterminado de Android", "Padrão do Android", "Android default"),
            ObsLanguage.t(activity, "OpenGL ES nativo", "OpenGL ES nativo", "Native OpenGL ES"),
            ObsLanguage.t(activity, "Vulkan mediante ANGLE", "Vulkan via ANGLE", "Vulkan via ANGLE")
        };
        final int[] ids = new int[]{1001, 1002, 1003};

        int checkedId = ids[0];
        for (int i = 0; i < choices.length; i++) {
            RadioButton rb = new RadioButton(activity);
            rb.setId(ids[i]);
            rb.setText(labels[i]);
            rb.setPadding(Math.round(8 * density), radioPadV, 0, radioPadV);
            group.addView(rb);
            if (choices[i].equals(state.currentChoice)) {
                checkedId = ids[i];
            }
        }
        group.check(checkedId);
        container.addView(group);

        AlertDialog dialog = new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(ObsLanguage.t(activity, "Controlador gráfico", "Driver gráfico", "Graphics driver"))
            .setView(scroll)
            .setPositiveButton(ObsLanguage.t(activity, "Aplicar y reiniciar", "Aplicar e reiniciar", "Apply and restart"), (d, w) -> {
                int selectedId = group.getCheckedRadioButtonId();
                String selectedChoice = CHOICE_DEFAULT;
                for (int i = 0; i < ids.length; i++) {
                    if (ids[i] == selectedId) {
                        selectedChoice = choices[i];
                        break;
                    }
                }
                if (selectedChoice.equals(state.currentChoice)) {
                    Toast.makeText(activity, ObsLanguage.t(activity,
                        "Ese controlador ya está seleccionado.",
                        "Esse driver já está selecionado.",
                        "That driver is already selected."), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (activity instanceof FlutterStudioActivity) {
                    ((FlutterStudioActivity) activity).applyGraphicsDriverAndRestart(selectedChoice);
                } else if (activity instanceof QtObsActivity) {
                    ((QtObsActivity) activity).applyGraphicsDriverAndRestart(selectedChoice);
                } else {
                    String err = applyChoice(activity.getApplicationContext(), selectedChoice);
                    Toast.makeText(activity,
                        err != null ? err : ObsLanguage.t(activity,
                            "Controlador guardado. Reiniciá OBS para aplicarlo.",
                            "Driver salvo. Reinicie o OBS para aplicá-lo.",
                            "Driver saved. Restart OBS to apply it."),
                        Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton(ObsLanguage.t(activity, "Cancelar", "Cancelar", "Cancel"), null)
            .create();
        dialog.setOnDismissListener(d -> ObsHost.reapplyImmersiveMode(activity));
        dialog.show();
    }

    /**
     * Validates and writes the requested driver choice to Android's Settings.Global.
     * Returns null on success, or a Spanish error message if the change could not be applied.
     */
    static String applyChoice(Context ctx, String requestedChoice) {
        if (ctx == null) return "Contexto de Android no disponible.";
        if (!canWriteSecureSettings(ctx)) {
            return "Falta el permiso WRITE_SECURE_SETTINGS para cambiar el controlador desde el celular.";
        }
        if (!CHOICE_DEFAULT.equals(requestedChoice)
                && !CHOICE_NATIVE.equals(requestedChoice)
                && !CHOICE_ANGLE.equals(requestedChoice)) {
            return "Controlador gráfico no válido.";
        }

        DriverState state = readState(ctx);
        if (state.error != null) return state.error;
        if (requestedChoice.equals(state.currentChoice)) return null;

        ContentResolver cr = ctx.getContentResolver();
        String pkgName = ctx.getPackageName();
        List<String> pkgs = new ArrayList<>(state.pkgs);
        List<String> vals = new ArrayList<>(state.vals);
        int index = state.pkgIndex;

        if (CHOICE_DEFAULT.equals(requestedChoice)) {
            if (index >= 0) {
                String features = safeGetGlobal(cr, KEY_ANGLE_FEATURES);
                boolean hasTrailingFeatures = index < (pkgs.size() - 1)
                    && features != null && !features.isEmpty()
                    && splitCsv(features).size() > (index + 1);
                if (hasTrailingFeatures) {
                    vals.set(index, CHOICE_DEFAULT);
                } else {
                    pkgs.remove(index);
                    vals.remove(index);
                }
            }
        } else if (index < 0) {
            pkgs.add(pkgName);
            vals.add(requestedChoice);
        } else {
            vals.set(index, requestedChoice);
        }

        String nextPkgs = pkgs.isEmpty() ? null : joinCsv(pkgs);
        String nextVals = vals.isEmpty() ? null : joinCsv(vals);

        boolean pkgsModified = false;
        boolean valsModified = false;
        try {
            if (!Objects.equals(nextPkgs, state.rawPkgs)) {
                writeAndVerifyGlobal(cr, KEY_ANGLE_PKGS, nextPkgs);
                pkgsModified = true;
            }
            if (!Objects.equals(nextVals, state.rawVals)) {
                writeAndVerifyGlobal(cr, KEY_ANGLE_VALUES, nextVals);
                valsModified = true;
            }
            Log.i(TAG, "Updated Android ANGLE driver policy for " + pkgName + " -> " + requestedChoice);
            return null;
        } catch (Throwable error) {
            Log.e(TAG, "Failed to update Android ANGLE driver settings", error);
            try {
                if (pkgsModified) Settings.Global.putString(cr, KEY_ANGLE_PKGS, state.rawPkgs);
                if (valsModified) Settings.Global.putString(cr, KEY_ANGLE_VALUES, state.rawVals);
            } catch (Throwable rollbackError) {
                Log.w(TAG, "Rollback of Android ANGLE settings failed", rollbackError);
            }
            return "Android no permitió guardar el controlador gráfico.";
        }
    }

    static boolean openSystemGraphicsSettings(Activity activity) {
        if (activity == null) return false;
        try {
            activity.startActivity(new Intent().setClassName("com.android.angle",
                "com.android.angle.MainActivity"));
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                return true;
            } catch (ActivityNotFoundException | SecurityException noDeveloperSettings) {
                return false;
            }
        }
    }

    private static DriverState readState(Context ctx) {
        ContentResolver cr = ctx.getContentResolver();
        String pkgName = ctx.getPackageName();
        String rawPkgs = safeGetGlobal(cr, KEY_ANGLE_PKGS);
        String rawVals = safeGetGlobal(cr, KEY_ANGLE_VALUES);
        boolean allAngle = "1".equals(safeGetGlobal(cr, KEY_ANGLE_ALL));

        if (!isValidSettingText(rawPkgs) || !isValidSettingText(rawVals)) {
            return new DriverState(rawPkgs, rawVals, new ArrayList<>(), new ArrayList<>(), -1, CHOICE_DEFAULT, allAngle,
                "Formato inesperado en la configuración de ANGLE del teléfono. Revisala en Opciones de desarrollador.");
        }

        List<String> pkgs = splitCsv(rawPkgs);
        List<String> vals = splitCsv(rawVals);
        if (pkgs.size() != vals.size() || pkgs.contains("")) {
            return new DriverState(rawPkgs, rawVals, pkgs, vals, -1, CHOICE_DEFAULT, allAngle,
                "Las listas de ANGLE del dispositivo no coinciden. Revisalas en Opciones de desarrollador antes de cambiar OBS.");
        }

        int firstIdx = pkgs.indexOf(pkgName);
        if (firstIdx >= 0 && pkgs.lastIndexOf(pkgName) != firstIdx) {
            return new DriverState(rawPkgs, rawVals, pkgs, vals, firstIdx, CHOICE_DEFAULT, allAngle,
                "Hay más de una entrada de OBS en las opciones de ANGLE del dispositivo.");
        }

        String choice = CHOICE_DEFAULT;
        if (firstIdx >= 0) {
            String rawChoice = vals.get(firstIdx);
            if (CHOICE_ANGLE.equals(rawChoice)) choice = CHOICE_ANGLE;
            else if (CHOICE_NATIVE.equals(rawChoice)) choice = CHOICE_NATIVE;
        }
        return new DriverState(rawPkgs, rawVals, pkgs, vals, firstIdx, choice, allAngle, null);
    }

    private static String safeGetGlobal(ContentResolver cr, String key) {
        try {
            return Settings.Global.getString(cr, key);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read global setting " + key + ": " + t.getMessage());
            return null;
        }
    }

    private static void writeAndVerifyGlobal(ContentResolver cr, String key, String value) {
        if (value != null && !SAFE_SETTING_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid value for " + key);
        }
        boolean ok = Settings.Global.putString(cr, key, value);
        if (!ok) {
            throw new IllegalStateException("Settings.Global.putString returned false for " + key);
        }
        String readBack = Settings.Global.getString(cr, key);
        boolean matches = (value == null)
            ? (readBack == null || readBack.isEmpty())
            : value.equals(readBack);
        if (!matches) {
            throw new IllegalStateException("Android did not apply setting " + key);
        }
    }

    private static boolean isValidSettingText(String s) {
        return s == null || SAFE_SETTING_PATTERN.matcher(s).matches();
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        String[] parts = raw.split(",", -1);
        for (String p : parts) out.add(p);
        return out;
    }

    private static String joinCsv(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static String choiceLabel(String choice) {
        if (CHOICE_ANGLE.equals(choice)) return "Vulkan mediante ANGLE";
        if (CHOICE_NATIVE.equals(choice)) return "OpenGL ES nativo";
        return "Predeterminado de Android";
    }

    private GraphicsDriverSelector() {}
}
