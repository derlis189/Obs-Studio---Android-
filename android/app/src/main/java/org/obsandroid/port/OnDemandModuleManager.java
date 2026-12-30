// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;
import com.google.android.play.core.splitcompat.SplitCompat;
import com.google.android.play.core.splitinstall.SplitInstallHelper;
import com.google.android.play.core.splitinstall.SplitInstallManager;
import com.google.android.play.core.splitinstall.SplitInstallManagerFactory;
import com.google.android.play.core.splitinstall.SplitInstallRequest;
import com.google.android.play.core.splitinstall.SplitInstallSessionState;
import com.google.android.play.core.splitinstall.SplitInstallStateUpdatedListener;
import com.google.android.play.core.splitinstall.model.SplitInstallSessionStatus;
import java.io.File;
import java.io.InputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Coordinates Google Play Feature Delivery on-demand modules (Qt Desktop, VLC,
 * MediaPipe AI VTuber/Segmentation, NDI) while keeping standalone sideload APKs
 * working seamlessly with zero Play Store dependency.
 */
final class OnDemandModuleManager {
    private static final String TAG = "ObsModules";

    static final String MODULE_QT = "feature_qt";
    static final String MODULE_VLC = "feature_vlc";
    static final String MODULE_AI = "feature_ai";
    static final String MODULE_NDI = "feature_ndi";

    private static final class ModuleSpec {
        final String id;
        final String label;
        final String description;
        final int approxSizeMb;
        final String probeLib;
        final String probeAsset;

        ModuleSpec(String id, String label, String description, int approxSizeMb, String probeLib, String probeAsset) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.approxSizeMb = approxSizeMb;
            this.probeLib = probeLib;
            this.probeAsset = probeAsset;
        }
    }

    private static final ModuleSpec[] SPECS = new ModuleSpec[] {
        new ModuleSpec(MODULE_QT, "Modo Escritorio (Qt)", "Interfaz completa clásica de escritorio OBS Qt6", 31, "libQt6Core_arm64-v8a.so", null),
        new ModuleSpec(MODULE_VLC, "Reproductor VLC", "Fuente de video y listas de reproducción con libVLC", 44, "libvlc.so", null),
        new ModuleSpec(MODULE_AI, "IA VTuber y Fondo (MediaPipe)", "Modelos de rostro, manos y recorte de fondo sin croma", 21, "libmediapipe_tasks_jni.so", "models/face_landmarker.task"),
        new ModuleSpec(MODULE_NDI, "Red de video NDI", "Recepción y envío NDI de baja latencia por red local", 5, "libndi.so", null),
    };

    private static final ConcurrentHashMap<String, Integer> sActiveProgress = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> sLastMessage = new ConcurrentHashMap<>();

    interface InstallCallback {
        void onComplete(boolean ok, String message);
    }

    private OnDemandModuleManager() {}

    static boolean isDynamicDeliveryBuild() {
        return BuildConfig.OBS_DYNAMIC_FEATURES;
    }

    static boolean isModuleReady(Context ctx, String moduleId) {
        if (ctx == null || moduleId == null) return false;
        ModuleSpec spec = findSpec(moduleId);
        if (spec == null) return false;
        if (!BuildConfig.OBS_DYNAMIC_FEATURES) {
            return isPayloadPresent(ctx, spec);
        }
        try {
            SplitInstallManager mgr = SplitInstallManagerFactory.create(ctx.getApplicationContext());
            Set<String> installed = mgr.getInstalledModules();
            if (installed != null && installed.contains(moduleId)) {
                return true;
            }
        } catch (Throwable ignored) {}
        return isPayloadPresent(ctx, spec);
    }

    static boolean loadNativeLibrary(Context ctx, String libName) {
        if (ctx != null) {
            try {
                SplitInstallHelper.loadLibrary(ctx.getApplicationContext(), libName);
                return true;
            } catch (Throwable ignored) {}
        }
        try {
            System.loadLibrary(libName);
            return true;
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "loadNativeLibrary(" + libName + ") unavailable: " + e.getMessage());
            return false;
        }
    }

    static String getModulesStatusJson(Context ctx) {
        JSONArray arr = new JSONArray();
        Set<String> installedSplits = null;
        if (ctx != null && BuildConfig.OBS_DYNAMIC_FEATURES) {
            try {
                SplitInstallManager mgr = SplitInstallManagerFactory.create(ctx.getApplicationContext());
                installedSplits = mgr.getInstalledModules();
            } catch (Throwable ignored) {}
        }
        for (ModuleSpec spec : SPECS) {
            try {
                boolean bundled = !BuildConfig.OBS_DYNAMIC_FEATURES && isPayloadPresent(ctx, spec);
                boolean installed = bundled
                    || (installedSplits != null && installedSplits.contains(spec.id))
                    || isPayloadPresent(ctx, spec);
                Integer prog = sActiveProgress.get(spec.id);
                JSONObject item = new JSONObject();
                item.put("id", spec.id);
                item.put("label", spec.label);
                item.put("description", spec.description);
                item.put("sizeMb", spec.approxSizeMb);
                item.put("installed", installed);
                item.put("bundled", bundled);
                item.put("dynamicBuild", BuildConfig.OBS_DYNAMIC_FEATURES);
                item.put("installing", prog != null);
                item.put("progress", prog != null ? prog : (installed ? 100 : 0));
                String msg = sLastMessage.get(spec.id);
                if (msg != null) item.put("message", msg);
                arr.put(item);
            } catch (Throwable ignored) {}
        }
        return arr.toString();
    }

    static void requestInstall(Context ctx, String moduleId, InstallCallback callback) {
        if (ctx == null || moduleId == null) {
            if (callback != null) callback.onComplete(false, ObsLanguage.t(ctx,
                "Módulo inválido.", "Módulo inválido.", "Invalid module."));
            return;
        }
        ModuleSpec spec = findSpec(moduleId);
        if (spec == null) {
            if (callback != null) callback.onComplete(false, ObsLanguage.t(ctx,
                "Módulo desconocido: ", "Módulo desconhecido: ", "Unknown module: ") + moduleId);
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        if (isModuleReady(appCtx, moduleId)) {
            if (callback != null) callback.onComplete(true, spec.label + ObsLanguage.t(appCtx,
                " ya está listo para usar.", " já está pronto para uso.", " is already ready to use."));
            return;
        }
        if (!BuildConfig.OBS_DYNAMIC_FEATURES) {
            String msg = MODULE_NDI.equals(moduleId)
                ? ObsLanguage.t(appCtx,
                    "Usa 'Instalar runtime NDI' para importar libndi.so en este APK.",
                    "Use 'Instalar runtime NDI' para importar libndi.so neste APK.",
                    "Use 'Install NDI runtime' to import libndi.so in this APK.")
                : (spec.label + ObsLanguage.t(appCtx,
                    " no está empaquetado en esta compilación.",
                    " não está incluído nesta compilação.",
                    " is not bundled in this build."));
            if (callback != null) callback.onComplete(false, msg);
            return;
        }
        try {
            final SplitInstallManager mgr = SplitInstallManagerFactory.create(appCtx);
            sActiveProgress.put(moduleId, 5);
            sLastMessage.put(moduleId, ObsLanguage.t(appCtx,
                "Solicitando descarga a Google Play...",
                "Solicitando download ao Google Play...",
                "Requesting download from Google Play..."));
            final int[] sessionIdRef = new int[] { -1 };
            final SplitInstallStateUpdatedListener[] listenerRef = new SplitInstallStateUpdatedListener[1];
            listenerRef[0] = new SplitInstallStateUpdatedListener() {
                @Override
                public void onStateUpdate(SplitInstallSessionState state) {
                    if (sessionIdRef[0] != -1 && state.sessionId() != sessionIdRef[0]) return;
                    if (!state.moduleNames().contains(moduleId)) return;
                    int status = state.status();
                    if (status == SplitInstallSessionStatus.DOWNLOADING) {
                        long total = Math.max(1L, state.totalBytesToDownload());
                        int pct = (int) Math.min(99L, (state.bytesDownloaded() * 100L) / total);
                        sActiveProgress.put(moduleId, pct);
                        sLastMessage.put(moduleId, ObsLanguage.t(appCtx,
                            "Descargando " + pct + "%...",
                            "Baixando " + pct + "%...",
                            "Downloading " + pct + "%..."));
                    } else if (status == SplitInstallSessionStatus.INSTALLING) {
                        sActiveProgress.put(moduleId, 99);
                        sLastMessage.put(moduleId, ObsLanguage.t(appCtx,
                            "Instalando módulo...",
                            "Instalando módulo...",
                            "Installing module..."));
                    } else if (status == SplitInstallSessionStatus.INSTALLED) {
                        mgr.unregisterListener(listenerRef[0]);
                        sActiveProgress.remove(moduleId);
                        sLastMessage.put(moduleId, ObsLanguage.t(appCtx, "Instalado", "Instalado", "Installed"));
                        try { SplitCompat.install(appCtx); } catch (Throwable ignored) {}
                        onModuleInstalled(appCtx, moduleId);
                        if (callback != null) callback.onComplete(true, spec.label + ObsLanguage.t(appCtx,
                            " instalado correctamente.", " instalado com sucesso.", " installed successfully."));
                    } else if (status == SplitInstallSessionStatus.FAILED || status == SplitInstallSessionStatus.CANCELED) {
                        mgr.unregisterListener(listenerRef[0]);
                        sActiveProgress.remove(moduleId);
                        String err = status == SplitInstallSessionStatus.CANCELED
                            ? ObsLanguage.t(appCtx, "Descarga cancelada.", "Download cancelado.", "Download canceled.")
                            : (ObsLanguage.t(appCtx,
                                "No se pudo descargar " + spec.label + " (código " + state.errorCode() + ").",
                                "Não foi possível baixar " + spec.label + " (código " + state.errorCode() + ").",
                                "Could not download " + spec.label + " (code " + state.errorCode() + ")."));
                        sLastMessage.put(moduleId, err);
                        if (callback != null) callback.onComplete(false, err);
                    }
                }
            };
            mgr.registerListener(listenerRef[0]);
            SplitInstallRequest request = SplitInstallRequest.newBuilder().addModule(moduleId).build();
            mgr.startInstall(request)
                .addOnSuccessListener(sessionId -> sessionIdRef[0] = sessionId)
                .addOnFailureListener(err -> {
                    mgr.unregisterListener(listenerRef[0]);
                    sActiveProgress.remove(moduleId);
                    String msg = ObsLanguage.t(appCtx,
                        "Google Play no disponible para descargar " + spec.label + ": ",
                        "Google Play indisponível para baixar " + spec.label + ": ",
                        "Google Play unavailable to download " + spec.label + ": ") + err.getMessage();
                    sLastMessage.put(moduleId, msg);
                    Log.w(TAG, msg, err);
                    if (callback != null) callback.onComplete(false, msg);
                });
        } catch (Throwable t) {
            sActiveProgress.remove(moduleId);
            String msg = ObsLanguage.t(appCtx,
                "Error iniciando descarga de " + spec.label + ": ",
                "Erro ao iniciar download de " + spec.label + ": ",
                "Error starting download for " + spec.label + ": ") + t.getMessage();
            sLastMessage.put(moduleId, msg);
            if (callback != null) callback.onComplete(false, msg);
        }
    }

    private static void onModuleInstalled(Context appCtx, String moduleId) {
        if (MODULE_VLC.equals(moduleId)) {
            NativeBridge.ensureVlcLoaded();
        } else if (MODULE_AI.equals(moduleId)) {
            loadNativeLibrary(appCtx, "mediapipe_tasks_jni");
        } else if (MODULE_NDI.equals(moduleId)) {
            loadNativeLibrary(appCtx, "ndi");
        }
    }

    private static ModuleSpec findSpec(String id) {
        for (ModuleSpec s : SPECS) {
            if (s.id.equals(id)) return s;
        }
        return null;
    }

    private static boolean isPayloadPresent(Context ctx, ModuleSpec spec) {
        if (ctx == null) return false;
        if (spec.probeAsset != null) {
            try (InputStream is = ctx.getAssets().open(spec.probeAsset)) {
                if (is.read() >= 0) return true;
            } catch (Throwable ignored) {}
        }
        if (spec.probeLib != null) {
            ApplicationInfo ai = ctx.getApplicationInfo();
            if (ai != null) {
                if (ai.nativeLibraryDir != null) {
                    File f = new File(ai.nativeLibraryDir, spec.probeLib);
                    if (f.isFile() && f.length() > 4096) return true;
                }
                if (MODULE_NDI.equals(spec.id)) {
                    File internalNdi = NdiDiscoveryManager.getInternalNdiLibFile(ctx);
                    if (internalNdi.isFile() && internalNdi.length() > 65536) return true;
                }
                if (apkContainsLib(ai.sourceDir, spec.probeLib)) return true;
                if (ai.splitSourceDirs != null) {
                    for (String split : ai.splitSourceDirs) {
                        if (apkContainsLib(split, spec.probeLib)) return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean apkContainsLib(String apkPath, String libName) {
        if (apkPath == null || apkPath.isEmpty()) return false;
        try (ZipFile zip = new ZipFile(apkPath)) {
            return zip.getEntry("lib/arm64-v8a/" + libName) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
