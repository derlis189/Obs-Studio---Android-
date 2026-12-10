// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.system.Os;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import androidx.annotation.NonNull;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.TextureRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Standalone Flutter Studio UI running DIRECTLY on libobs (ZERO Qt6 loaded in RAM).
 */
public final class FlutterStudioActivity extends FlutterActivity {
    private static final String TAG = "FlutterStudioActivity";
    private static final String CHANNEL = "org.obsandroid.port/studio";
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_UI_MODE = "ui_mode";
    private static final int REQ_PICK_BUG_MEDIA = 410;
    private static final int REQ_PICK_GRAPHICS_LOGO = 411;
    private static final int REQ_PICK_IMPORT_FILE = 412;
    private static final int REQ_PICK_CUBISM_CORE = 414;

    private static volatile boolean sForeground = false;

    private final ExecutorService mEngineExec = Executors.newSingleThreadExecutor();
    private final ExecutorService mMeterExec = Executors.newSingleThreadExecutor();
    private final ExecutorService mImportExec = Executors.newSingleThreadExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private TextureRegistry.SurfaceTextureEntry mPreviewEntry;
    private Surface mPreviewSurface;
    private TextureRegistry.SurfaceTextureEntry mStudioPreviewEntry;
    private Surface mStudioPreviewSurface;
    private volatile boolean mEngineReady = false;
    private volatile boolean mSafeLockActive = false;
    private boolean mSwitchingMode = false;
    private MethodChannel.Result mPendingBugMediaResult;
    private MethodChannel.Result mPendingGraphicsLogoResult;
    private MethodChannel.Result mPendingImportFileResult;
    private ArrayList<String> mPendingImportExtensions = new ArrayList<>();

    public static boolean isForeground() {
        return sForeground;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        sForeground = true;
        ObsHost.setActiveActivity(this);
        super.onCreate(savedInstanceState);
        ObsHost.publishExistingFlutterRecordings();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ObsHost.reapplyImmersiveMode(this);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackInvokedCallback() {
                    @Override
                    public void onBackInvoked() {
                        if (!mSafeLockActive) {
                            moveTaskToBack(true);
                        }
                    }
                });
        }

        bootDirectLibObsAsync();
    }

    private void bootDirectLibObsAsync() {
        mEngineExec.execute(() -> {
            try {
                ObsHost.prepareObsAssets(this);
                File files = getFilesDir();
                File data = new File(files, "obs-data");
                File frontendData = new File(data, "obs-studio");
                String libs = getApplicationInfo().nativeLibraryDir;

                try {
                    Os.setenv("HOME", files.getAbsolutePath(), true);
                    Os.setenv("OBS_DATA_PATH", frontendData.getAbsolutePath() + "/", true);
                    Os.setenv("OBS_ANDROID_FILES_PATH", files.getAbsolutePath(), true);
                    Os.setenv("OBS_ANDROID_DATA_PATH", data.getAbsolutePath(), true);
                    Os.setenv("OBS_ANDROID_LIBRARIES_PATH", libs, true);
                    File omtStorage = new File(files, "omt");
                    if (new File(libs, "libomtplugin.so").isFile()
                            && (omtStorage.isDirectory() || omtStorage.mkdirs())) {
                        Os.setenv("OMT_STORAGE_PATH", omtStorage.getAbsolutePath(), true);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "setenv warning: " + t.getMessage());
                }

                CaptureService.resetForNewSession();
                NativeBridge.reopenSession();
                NativeBridge.configurePaths(files.getAbsolutePath(), data.getAbsolutePath(), libs);
                NativeBridge.registerCaptureHost(ObsHost.class);
                NativeBridge.registerActivityHost(ObsHost.class);
                NativeBridge.registerBrowserHost(BrowserSourceManager.class);
                NativeBridge.registerChatHost(NativeChatManager.class);
                NativeBridge.registerBrowserDockHost(CustomBrowserDockManager.class);
                NativeBridge.registerNdiHost(ObsHost.class);
                NativeBridge.registerVtuberHost(ObsHost.class);
                NativeBridge.registerGraphicsHost(LiveGraphicsManager.class);
                NativeBridge.registerBgSegmenterHost(BgSegmenterManager.class);

                mMainHandler.post(() -> {
                    ThermalController.start(FlutterStudioActivity.this);
                    LiveGraphicsManager.init(FlutterStudioActivity.this);
                    PtzControlManager.init(FlutterStudioActivity.this);
                });

                boolean ok = NativeBridge.flutterStartEngine(
                    files.getAbsolutePath(), data.getAbsolutePath(), libs);
                mEngineReady = ok;
                Log.i(TAG, "Direct libobs boot (zero Qt6) ok=" + ok);
            } catch (Throwable t) {
                Log.e(TAG, "Direct libobs boot failed", t);
            }
        });
    }

    @Override
    public void configureFlutterEngine(@NonNull FlutterEngine flutterEngine) {
        super.configureFlutterEngine(flutterEngine);
        new MethodChannel(flutterEngine.getDartExecutor().getBinaryMessenger(), CHANNEL)
            .setMethodCallHandler((call, result) -> handleMethodCall(flutterEngine, call, result));
    }

    private void handleMethodCall(FlutterEngine engine, MethodCall call, MethodChannel.Result result) {
        if (mSwitchingMode) {
            result.error("switching", "La interfaz se está cerrando.", null);
            return;
        }
        switch (call.method) {
            case "getState":
                mEngineExec.execute(() -> {
                    String json = "";
                    if (mEngineReady) {
                        try {
                            json = NativeBridge.flutterGetState();
                        } catch (Throwable t) {
                            Log.w(TAG, "flutterGetState failed: " + t.getMessage());
                        }
                    }
                    final String out = json != null ? json : "";
                    mMainHandler.post(() -> result.success(out));
                });
                break;

            case "executeAction": {
                final String actionJson = call.argument("json");
                mEngineExec.execute(() -> {
                    String resp = "{\"ok\":false}";
                    if (mEngineReady && actionJson != null) {
                        try {
                            String r = NativeBridge.flutterExecuteAction(actionJson);
                            if (r != null && !r.isEmpty()) resp = r;
                        } catch (Throwable t) {
                            Log.w(TAG, "flutterExecuteAction failed: " + t.getMessage());
                        }
                    }
                    final String out = resp;
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "graphicsGetState":
                mEngineExec.execute(() -> {
                    String json = "{}";
                    try {
                        json = LiveGraphicsManager.buildStateJsonObject(getApplicationContext()).toString();
                    } catch (Throwable t) {
                        Log.w(TAG, "graphicsGetState failed: " + t.getMessage());
                    }
                    final String out = json;
                    mMainHandler.post(() -> result.success(out));
                });
                break;

            case "graphicsExecuteAction": {
                final String actionJson = call.argument("json");
                mEngineExec.execute(() -> {
                    String resp = "{\"ok\":false}";
                    if (actionJson != null) {
                        try {
                            String r = LiveGraphicsManager.executeActionJson(getApplicationContext(), actionJson);
                            if (r != null && !r.isEmpty()) resp = r;
                        } catch (Throwable t) {
                            Log.w(TAG, "graphicsExecuteAction failed: " + t.getMessage());
                        }
                    }
                    final String out = resp;
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "graphicsGetBibleBooks":
                mMainHandler.post(() -> result.success(LiveGraphicsManager.getBibleBooksJson()));
                break;

            case "graphicsSearchBible": {
                final String query = call.argument("query");
                mEngineExec.execute(() -> {
                    String json = "[]";
                    try {
                        json = LiveGraphicsManager.searchBibleJson(getApplicationContext(), query != null ? query : "");
                    } catch (Throwable t) {
                        Log.w(TAG, "graphicsSearchBible failed: " + t.getMessage());
                    }
                    final String out = json;
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "getSettings":
                mEngineExec.execute(() -> {
                    String json = "{}";
                    try {
                        String r = NativeBridge.flutterGetSettings();
                        if (r != null && !r.isEmpty()) json = r;
                    } catch (Throwable t) {
                        Log.w(TAG, "flutterGetSettings failed: " + t.getMessage());
                    }
                    final String out = json;
                    mMainHandler.post(() -> result.success(out));
                });
                break;

            case "openGraphicsDriverSettings":
                result.success(ObsHost.openGraphicsDriverSettings(this));
                break;

            case "saveSettings": {
                final String settingsJson = call.argument("json");
                mEngineExec.execute(() -> {
                    String resp = "{\"ok\":false}";
                    if (settingsJson != null) {
                        try {
                            String r = NativeBridge.flutterSaveSettings(settingsJson);
                            if (r != null && !r.isEmpty()) resp = r;
                        } catch (Throwable t) {
                            Log.w(TAG, "flutterSaveSettings failed: " + t.getMessage());
                        }
                    }
                    final String out = resp;
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "attachPreview": {
                Integer wObj = call.argument("width");
                Integer hObj = call.argument("height");
                int width = (wObj != null && wObj > 0) ? wObj : 1280;
                int height = (hObj != null && hObj > 0) ? hObj : 720;
                if (!mEngineReady) {
                    result.success(null);
                    return;
                }
                releasePreviewLocked();
                try {
                    TextureRegistry.SurfaceTextureEntry entry = engine.getRenderer().createSurfaceTexture();
                    SurfaceTexture st = entry.surfaceTexture();
                    st.setDefaultBufferSize(width, height);
                    Surface surface = new Surface(st);
                    boolean ok = NativeBridge.attachFlutterPreview(surface, width, height);
                    if (ok) {
                        mPreviewEntry = entry;
                        mPreviewSurface = surface;
                        result.success((int) entry.id());
                    } else {
                        surface.release();
                        entry.release();
                        result.success(null);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "attachPreview failed", t);
                    releasePreviewLocked();
                    result.success(null);
                }
                break;
            }

            case "detachPreview":
                releasePreviewLocked();
                result.success(null);
                break;

            case "attachStudioPreview": {
                Integer wObj = call.argument("width");
                Integer hObj = call.argument("height");
                int width = (wObj != null && wObj > 0) ? wObj : 960;
                int height = (hObj != null && hObj > 0) ? hObj : 540;
                if (!mEngineReady) {
                    result.success(null);
                    return;
                }
                releaseStudioPreviewLocked();
                try {
                    TextureRegistry.SurfaceTextureEntry entry = engine.getRenderer().createSurfaceTexture();
                    SurfaceTexture st = entry.surfaceTexture();
                    st.setDefaultBufferSize(width, height);
                    Surface surface = new Surface(st);
                    boolean ok = NativeBridge.attachFlutterStudioPreview(surface, width, height);
                    if (ok) {
                        mStudioPreviewEntry = entry;
                        mStudioPreviewSurface = surface;
                        result.success((int) entry.id());
                    } else {
                        surface.release();
                        entry.release();
                        result.success(null);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "attachStudioPreview failed", t);
                    releaseStudioPreviewLocked();
                    result.success(null);
                }
                break;
            }

            case "detachStudioPreview":
                releaseStudioPreviewLocked();
                result.success(null);
                break;

            case "getAudioLevels":
                mMeterExec.execute(() -> {
                    String out = "{}";
                    if (mEngineReady) {
                        try {
                            String r = NativeBridge.flutterGetAudioLevels();
                            if (r != null && !r.isEmpty()) out = r;
                        } catch (Throwable ignored) {}
                    }
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;

            case "getCollections":
                mEngineExec.execute(() -> {
                    String out = "{\"current\":\"\",\"collections\":[]}";
                    try {
                        String r = NativeBridge.flutterGetCollections();
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;

            case "pickFile": {
                if (mPendingImportFileResult != null) {
                    try { mPendingImportFileResult.success(null); } catch (Throwable ignored) {}
                }
                mPendingImportFileResult = result;
                mPendingImportExtensions = new ArrayList<>();
                ArrayList<String> requested = call.argument("extensions");
                if (requested != null) {
                    for (String extension : requested) {
                        if (extension == null) continue;
                        String normalized = extension.trim().toLowerCase(Locale.US);
                        while (normalized.startsWith(".")) normalized = normalized.substring(1);
                        if (!normalized.isEmpty()) mPendingImportExtensions.add(normalized);
                    }
                }
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                try {
                    startActivityForResult(pick, REQ_PICK_IMPORT_FILE);
                } catch (Throwable t) {
                    mPendingImportFileResult = null;
                    mPendingImportExtensions.clear();
                    result.success(null);
                }
                break;
            }

            case "installNdiRuntime": {
                final String path = call.argument("path");
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    String message = "No se pudo instalar el runtime NDI.";
                    try {
                        String install = NdiDiscoveryManager.installNdiLibrary(
                            getApplicationContext(), path != null ? path : "");
                        String[] parts = install != null ? install.split("\t", 2) : new String[0];
                        if (parts.length >= 2 && "OK".equals(parts[0])) {
                            boolean loaded = NativeBridge.reloadNdiRuntime(parts[1]);
                            ok = loaded;
                            message = loaded
                                ? "Runtime NDI instalado y cargado. Cierra y vuelve a abrir las propiedades de la fuente NDI."
                                : "libndi.so se instaló, pero el motor no pudo cargarlo.";
                        } else if (parts.length >= 2) {
                            message = parts[1];
                        }
                    } catch (Throwable t) {
                        message = "Error instalando runtime NDI: " + t.getMessage();
                        Log.w(TAG, "installNdiRuntime failed", t);
                    }
                    final boolean resultOk = ok;
                    final String resultMessage = message;
                    Map<String, Object> response = new HashMap<>();
                    response.put("ok", resultOk);
                    response.put("message", resultMessage);
                    mMainHandler.post(() -> result.success(response));
                });
                break;
            }

            case "triggerVtuberGesture": {
                String id = call.argument("id");
                Integer durObj = call.argument("durationMs");
                int dur = (durObj != null && durObj > 0) ? durObj : 4500;
                VtuberSourceManager.triggerQuickGesture(id != null ? id : "reset", dur);
                result.success(null);
                break;
            }

            case "setVtuberExpression": {
                String key = call.argument("key");
                Boolean active = call.argument("active");
                VtuberSourceManager.triggerLive2dExpression(key != null ? key : "reset", Boolean.TRUE.equals(active));
                result.success(null);
                break;
            }

            case "setVtuberFraming": {
                String framing = call.argument("framing");
                if (framing != null && !framing.isEmpty()) {
                    mEngineExec.execute(() -> {
                        try {
                            NativeBridge.setVtuberFraming(framing);
                        } catch (Throwable t) {
                            Log.w(TAG, "setVtuberFraming failed: " + t.getMessage());
                        }
                    });
                }
                result.success(null);
                break;
            }

            case "pickRecordingDirectory":
                ObsHost.pickRecordingDirectory(path -> result.success(path));
                break;

            case "switchToQt":
                if (mSwitchingMode) { result.error("busy", "Ya se está cambiando la interfaz", null); break; }
                mSwitchingMode = true;
                shutdownAndSwitchToMode("qt", result);
                break;

            case "switchToCompose":
                if (mSwitchingMode) { result.error("busy", "Ya se está cambiando la interfaz", null); break; }
                mSwitchingMode = true;
                shutdownAndSwitchToMode("compose", result);
                break;

            case "getDefaultUiMode": {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                result.success(prefs.getString(KEY_UI_MODE, "flutter"));
                break;
            }

            case "setDefaultUiMode": {
                String mode = call.argument("mode");
                if ("qt".equals(mode) || "flutter".equals(mode) || "compose".equals(mode)) {
                    SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    prefs.edit().putString(KEY_UI_MODE, mode).apply();
                }
                result.success(null);
                break;
            }

            case "openWebRemoteQr":
                WebRemoteServer.showQrDialog(FlutterStudioActivity.this);
                result.success(null);
                break;

            case "toggleFloatingOverlay":
                FloatingSceneOverlay.toggleFromTools(FlutterStudioActivity.this);
                result.success(null);
                break;
            case "openFloatingChat":
                FloatingChatOverlay.openConfig(FlutterStudioActivity.this);
                result.success(null);
                break;

            case "requestScreenCapture":
                ScreenCaptureController.request(this);
                result.success(null);
                break;

            case "setSafeLockMode": {
                final boolean locked = Boolean.TRUE.equals(call.argument("locked"));
                final boolean dimScreen = Boolean.TRUE.equals(call.argument("dimScreen"));
                mSafeLockActive = locked;
                mMainHandler.post(() -> {
                    try {
                        WindowManager.LayoutParams lp = getWindow().getAttributes();
                        float target = (locked && dimScreen)
                            ? 0.01f
                            : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                        if (lp != null && lp.screenBrightness != target) {
                            lp.screenBrightness = target;
                            getWindow().setAttributes(lp);
                        }
                        if (locked) {
                            ObsHost.reapplyImmersiveMode(FlutterStudioActivity.this);
                        }
                    } catch (Throwable ignored) {}
                });
                result.success(null);
                break;
            }

            case "pickBugMedia": {
                if (mPendingBugMediaResult != null) {
                    try { mPendingBugMediaResult.success(null); } catch (Throwable ignored) {}
                }
                mPendingBugMediaResult = result;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                try {
                    startActivityForResult(pick, REQ_PICK_BUG_MEDIA);
                } catch (Throwable t) {
                    mPendingBugMediaResult = null;
                    result.success(null);
                }
                break;
            }

            case "pickGraphicsLogo": {
                if (mPendingGraphicsLogoResult != null) {
                    try { mPendingGraphicsLogoResult.success(null); } catch (Throwable ignored) {}
                }
                mPendingGraphicsLogoResult = result;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("image/*");
                try {
                    startActivityForResult(pick, REQ_PICK_GRAPHICS_LOGO);
                } catch (Throwable t) {
                    mPendingGraphicsLogoResult = null;
                    result.success(null);
                }
                break;
            }

            case "getBrowserDocks":
                mEngineExec.execute(() -> {
                    String json = "[]";
                    try {
                        String r = NativeBridge.flutterGetBrowserDocks();
                        if (r != null && !r.isEmpty()) json = r;
                    } catch (Throwable ignored) {}
                    final String out = json;
                    mMainHandler.post(() -> result.success(out));
                });
                break;

            case "saveBrowserDocks": {
                final String docksJson = call.argument("json");
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    if (docksJson != null) {
                        try { ok = NativeBridge.flutterSaveBrowserDocks(docksJson); } catch (Throwable ignored) {}
                    }
                    final boolean fOk = ok;
                    mMainHandler.post(() -> result.success(fOk));
                });
                break;
            }

            case "browserDockUpsert": {
                Number idObj = call.argument("id");
                String url = call.argument("url");
                Boolean desktop = call.argument("desktop");
                if (idObj != null && url != null) {
                    CustomBrowserDockManager.createOrUpdate(idObj.longValue(), url, Boolean.TRUE.equals(desktop));
                }
                result.success(null);
                break;
            }

            case "browserDockBounds": {
                Number idObj = call.argument("id");
                Number x = call.argument("x");
                Number y = call.argument("y");
                Number w = call.argument("w");
                Number h = call.argument("h");
                Boolean vis = call.argument("visible");
                if (idObj != null && x != null && y != null && w != null && h != null) {
                    CustomBrowserDockManager.setBounds(
                        idObj.longValue(), x.intValue(), y.intValue(), w.intValue(), h.intValue(),
                        Boolean.TRUE.equals(vis));
                }
                result.success(null);
                break;
            }

            case "browserDockNavigate": {
                Number idObj = call.argument("id");
                Number actObj = call.argument("action");
                if (idObj != null && actObj != null) {
                    CustomBrowserDockManager.navigate(idObj.longValue(), actObj.intValue());
                }
                result.success(null);
                break;
            }

            case "browserDockDestroy": {
                Number idObj = call.argument("id");
                if (idObj != null) {
                    CustomBrowserDockManager.destroy(idObj.longValue());
                }
                result.success(null);
                break;
            }

            case "browserDockSuspend": {
                Boolean susp = call.argument("suspended");
                CustomBrowserDockManager.setQtSuspended(Boolean.TRUE.equals(susp));
                result.success(null);
                break;
            }

            case "getMultistream":
                mEngineExec.execute(() -> {
                    String out = "{\"targets\":[],\"vertical\":{\"configured\":false},\"extraActiveCount\":0}";
                    try {
                        String r = NativeBridge.flutterGetMultistream();
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;

            case "multistreamAction": {
                final String body = call.argument("json");
                mEngineExec.execute(() -> {
                    String out = "{\"ok\":false}";
                    if (body != null) {
                        try {
                            String r = NativeBridge.flutterMultistreamAction(body);
                            if (r != null && !r.isEmpty()) out = r;
                        } catch (Throwable t) {
                            Log.w(TAG, "multistreamAction failed: " + t.getMessage());
                        }
                    }
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "getCatalog":
                mEngineExec.execute(() -> {
                    String out = "{\"sources\":[],\"filters\":[]}";
                    try {
                        String r = NativeBridge.flutterGetCatalog();
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;

            case "sceneSourceAction": {
                final String body = call.argument("json");
                mEngineExec.execute(() -> {
                    String out = "{\"ok\":false}";
                    if (body != null) {
                        try {
                            String r = NativeBridge.flutterSceneSourceAction(body);
                            if (r != null && !r.isEmpty()) out = r;
                        } catch (Throwable t) {
                            Log.w(TAG, "sceneSourceAction failed: " + t.getMessage());
                        }
                    }
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "getProperties": {
                final String src = call.argument("source");
                final String flt = call.argument("filter");
                mEngineExec.execute(() -> {
                    String out = "{\"properties\":[]}";
                    try {
                        String r = NativeBridge.flutterGetProperties(src != null ? src : "", flt != null ? flt : "");
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "updateProperties": {
                final String src = call.argument("source");
                final String flt = call.argument("filter");
                final String vals = call.argument("values");
                mEngineExec.execute(() -> {
                    String out = "{\"ok\":false}";
                    try {
                        String r = NativeBridge.flutterUpdateProperties(
                            src != null ? src : "", flt != null ? flt : "", vals != null ? vals : "{}");
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "clickPropertyButton": {
                final String src = call.argument("source");
                final String flt = call.argument("filter");
                final String prop = call.argument("property");
                mEngineExec.execute(() -> {
                    String out = "{\"ok\":false}";
                    try {
                        String r = NativeBridge.flutterClickPropertyButton(
                            src != null ? src : "", flt != null ? flt : "", prop != null ? prop : "");
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "getFilters": {
                final String src = call.argument("source");
                mEngineExec.execute(() -> {
                    String out = "[]";
                    try {
                        String r = NativeBridge.flutterGetFilters(src != null ? src : "");
                        if (r != null && !r.isEmpty()) out = r;
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "filterAction": {
                final String body = call.argument("json");
                mEngineExec.execute(() -> {
                    String out = "{\"ok\":false}";
                    if (body != null) {
                        try {
                            String r = NativeBridge.flutterFilterAction(body);
                            if (r != null && !r.isEmpty()) out = r;
                        } catch (Throwable ignored) {}
                    }
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "hasQtFallback":
                result.success(true);
                break;

            default:
                result.notImplemented();
                break;
        }
    }

    public void pickLive2dCubismCore() {
        runOnUiThread(() -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            try {
                startActivityForResult(pick, REQ_PICK_CUBISM_CORE);
            } catch (Throwable t) {
                Toast.makeText(this, "No se pudo abrir el selector de Cubism Core.", Toast.LENGTH_LONG).show();
            }
        });
    }

    void applyGraphicsDriverAndRestart(String driverChoice) {
        if (!ObsHost.reserveUiSwitch()) {
            Toast.makeText(this, "Esperá a que terminen las exportaciones antes de cambiar el controlador gráfico.", Toast.LENGTH_LONG).show();
            return;
        }
        mSwitchingMode = true;
        mEngineExec.execute(() -> {
            boolean ready = false;
            try { ready = NativeBridge.beginUiSwitch(); }
            catch (Throwable error) { Log.e(TAG, "Driver restart preflight failed", error); }
            if (!ready) {
                ObsHost.cancelUiSwitch();
                mMainHandler.post(() -> {
                    mSwitchingMode = false;
                    Toast.makeText(this, "Detené las salidas y esperá las operaciones pendientes antes de cambiar el controlador gráfico.", Toast.LENGTH_LONG).show();
                });
                return;
            }
            String previousChoice = GraphicsDriverSelector.currentChoice(getApplicationContext());
            String applyError = previousChoice == null ? "No se pudo leer el controlador anterior."
                : GraphicsDriverSelector.applyChoice(getApplicationContext(), driverChoice);
            if (applyError == null) {
                applyError = GraphicsDiagnostics.validateBlocking(getApplicationContext(), driverChoice);
                if (applyError != null) {
                    String rollback = GraphicsDriverSelector.applyChoice(getApplicationContext(), previousChoice);
                    if (rollback != null) applyError += " No se pudo restaurar la selección anterior: " + rollback;
                }
            }
            final String applyFailure = applyError;
            if (applyFailure != null) {
                NativeBridge.reopenSession();
                ObsHost.cancelUiSwitch();
                Log.e(TAG, "Graphics driver preflight failed: " + applyFailure);
                mMainHandler.post(() -> {
                    mSwitchingMode = false;
                    Toast.makeText(this, applyFailure, Toast.LENGTH_LONG).show();
                });
                return;
            }
            shutdownDirectRuntimeLocked();
            NativeBridge.prepareUiSwitch();
            mMainHandler.post(() -> {
                releasePreviewLocked();
                ObsHost.switchUiProcess(FlutterStudioActivity.this, "flutter");
            });
        });
    }

    private void shutdownAndSwitchToMode(String targetMode, MethodChannel.Result result) {
        mEngineExec.execute(() -> {
            boolean ready = false;
            try { ready = ObsHost.reserveUiSwitchAfterExports() && NativeBridge.beginUiSwitch(); }
            catch (Throwable error) { Log.e(TAG, "UI switch preflight failed", error); }
            if (!ready) {
                ObsHost.cancelUiSwitch();
                mMainHandler.post(() -> {
                    mSwitchingMode = false;
                    android.widget.Toast.makeText(this, "Detené las salidas y esperá las operaciones pendientes antes de cambiar de interfaz.", android.widget.Toast.LENGTH_LONG).show();
                    result.error("busy", "Detené las salidas y esperá las operaciones pendientes antes de cambiar de interfaz.", null);
                });
                return;
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_UI_MODE, targetMode).apply();
            shutdownDirectRuntimeLocked();
            NativeBridge.prepareUiSwitch();
            mMainHandler.post(() -> {
                releasePreviewLocked();
                result.success(null);
                ObsHost.switchUiProcess(FlutterStudioActivity.this, targetMode);
            });
        });
    }

    private void shutdownDirectRuntimeLocked() {
        mEngineReady = false;
        try { NativeBridge.quiesceCallbacks(); } catch (Throwable ignored) {}
        try { CaptureService.prepareForNativeShutdown(); } catch (Throwable ignored) {}
        try { FloatingSceneOverlay.hide(); } catch (Throwable ignored) {}
        try { FloatingChatOverlay.hide(); } catch (Throwable ignored) {}
        try { WebRemoteServer.stop(); } catch (Throwable ignored) {}
        try { FaceTrackerManager.stopVmcReceiver(); } catch (Throwable ignored) {}
        try { FaceTrackerManager.stopBackgroundFrontCamera(); } catch (Throwable ignored) {}
        try { VtuberSourceManager.destroyAll(); } catch (Throwable ignored) {}
        try { LiveGraphicsManager.destroyAll(); } catch (Throwable ignored) {}
        try { PtzControlManager.shutdown(); } catch (Throwable ignored) {}
        try { BrowserSourceManager.destroyAll(); } catch (Throwable ignored) {}
        try { NativeChatManager.destroyAll(); } catch (Throwable ignored) {}
        try { CustomBrowserDockManager.destroyAll(); } catch (Throwable ignored) {}
        try { ThermalController.stop(); } catch (Throwable ignored) {}
        try { NativeBridge.flutterStopEngine(); } catch (Throwable ignored) {}
        try { stopService(new Intent(this, CaptureService.class)); } catch (Throwable ignored) {}
    }

    private void releaseStudioPreviewLocked() {
        try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored) {}
        if (mStudioPreviewSurface != null) {
            try { mStudioPreviewSurface.release(); } catch (Throwable ignored) {}
            mStudioPreviewSurface = null;
        }
        if (mStudioPreviewEntry != null) {
            try { mStudioPreviewEntry.release(); } catch (Throwable ignored) {}
            mStudioPreviewEntry = null;
        }
    }

    private void releasePreviewLocked() {
        releaseStudioPreviewLocked();
        try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored) {}
        if (mPreviewSurface != null) {
            try { mPreviewSurface.release(); } catch (Throwable ignored) {}
            mPreviewSurface = null;
        }
        if (mPreviewEntry != null) {
            try { mPreviewEntry.release(); } catch (Throwable ignored) {}
            mPreviewEntry = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        ObsHost.handlePermissionResult(this, requestCode, grantResults);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_CUBISM_CORE) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            final Uri uri = data.getData();
            final ArrayList<String> extensions = new ArrayList<>();
            extensions.add("js");
            extensions.add("zip");
            extensions.add("tgz");
            extensions.add("gz");
            mImportExec.execute(() -> {
                Map<String, Object> imported = copyImportedFile(uri, extensions);
                String message = "Selecciona live2dcubismcore.min.js, el ZIP del SDK o su paquete TGZ.";
                if (imported != null && imported.get("path") instanceof String) {
                    String status = VtuberSourceManager.installCubismCore(
                        getApplicationContext(), (String) imported.get("path"));
                    String[] parts = status != null ? status.split("\t", 2) : new String[0];
                    if (parts.length >= 2) {
                        message = "OK".equals(parts[0])
                            ? "Live2D Cubism Core instalado."
                            : parts[1];
                    }
                }
                final String resultMessage = message;
                mMainHandler.post(() -> Toast.makeText(
                    FlutterStudioActivity.this, resultMessage, Toast.LENGTH_LONG).show());
            });
            return;
        }
        if (requestCode == REQ_PICK_IMPORT_FILE) {
            MethodChannel.Result pending = mPendingImportFileResult;
            mPendingImportFileResult = null;
            ArrayList<String> extensions = mPendingImportExtensions;
            mPendingImportExtensions = new ArrayList<>();
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(null);
                return;
            }
            final Uri uri = data.getData();
            mImportExec.execute(() -> {
                Map<String, Object> imported = copyImportedFile(uri, extensions);
                mMainHandler.post(() -> pending.success(imported));
            });
            return;
        }
        if (requestCode == REQ_PICK_GRAPHICS_LOGO) {
            MethodChannel.Result pending = mPendingGraphicsLogoResult;
            mPendingGraphicsLogoResult = null;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(null);
                return;
            }
            final Uri uri = data.getData();
            mEngineExec.execute(() -> {
                String path = copyGraphicsLogoUri(uri);
                mMainHandler.post(() -> pending.success(path));
            });
            return;
        }
        if (requestCode == REQ_PICK_BUG_MEDIA) {
            MethodChannel.Result pending = mPendingBugMediaResult;
            mPendingBugMediaResult = null;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(null);
                return;
            }
            final Uri uri = data.getData();
            mEngineExec.execute(() -> {
                Map<String, Object> out = copyBugMediaUri(uri);
                mMainHandler.post(() -> pending.success(out));
            });
            return;
        }
        ObsHost.handleActivityResult(this, requestCode, resultCode, data);
    }

    private Map<String, Object> copyImportedFile(Uri uri, ArrayList<String> allowedExtensions) {
        File dst = null;
        try {
            String name = "";
            try (Cursor c = getContentResolver().query(
                    uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Throwable ignored) {}
            if (name == null || name.trim().isEmpty()) name = "archivo";

            String lowerName = name.toLowerCase(Locale.US);
            if (allowedExtensions != null && !allowedExtensions.isEmpty()) {
                boolean matched = false;
                for (String extension : allowedExtensions) {
                    if (lowerName.endsWith("." + extension)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) return null;
            }

            StringBuilder safe = new StringBuilder(name.length());
            for (int i = 0; i < name.length(); i++) {
                char ch = name.charAt(i);
                safe.append(ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?'
                    || ch == '"' || ch == '<' || ch == '>' || ch == '|' ? '_' : ch);
            }
            String safeName = safe.toString().trim();
            if (safeName.isEmpty() || ".".equals(safeName) || "..".equals(safeName)) safeName = "archivo";

            File directory = new File(getFilesDir(), "obs-studio/imports");
            if (!directory.isDirectory() && !directory.mkdirs()) return null;
            dst = new File(directory, UUID.randomUUID().toString() + "_" + safeName);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dst)) {
                if (in == null) {
                    dst.delete();
                    return null;
                }
                byte[] buffer = new byte[65536];
                long total = 0;
                int count;
                while ((count = in.read(buffer)) > 0) {
                    total += count;
                    if (total > 512L * 1024L * 1024L) {
                        throw new IllegalArgumentException("El archivo supera el límite de 512 MiB.");
                    }
                    out.write(buffer, 0, count);
                }
            }
            Map<String, Object> result = new HashMap<>();
            result.put("path", dst.getAbsolutePath());
            result.put("name", safeName);
            return result;
        } catch (Throwable t) {
            if (dst != null) dst.delete();
            Log.w(TAG, "copyImportedFile failed: " + t.getMessage());
            return null;
        }
    }

    private String copyGraphicsLogoUri(Uri uri) {
        File dst = null;
        try {
            String mime = getContentResolver().getType(uri);
            String name = "";
            try (Cursor c = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Throwable ignored) {}

            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length()) ext = name.substring(dot + 1).toLowerCase(Locale.US);
            if (!("png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext)
                    || "webp".equals(ext) || "gif".equals(ext) || "bmp".equals(ext))) {
                if ("image/jpeg".equalsIgnoreCase(mime)) ext = "jpg";
                else if ("image/webp".equalsIgnoreCase(mime)) ext = "webp";
                else if ("image/gif".equalsIgnoreCase(mime)) ext = "gif";
                else if ("image/bmp".equalsIgnoreCase(mime)) ext = "bmp";
                else if ("image/png".equalsIgnoreCase(mime)) ext = "png";
                else return null;
            }

            File directory = new File(getFilesDir(), "graphics/logos");
            if (!directory.isDirectory() && !directory.mkdirs()) return null;
            dst = new File(directory, UUID.randomUUID().toString() + "." + ext);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(dst)) {
                if (in == null) {
                    dst.delete();
                    return null;
                }
                byte[] buffer = new byte[16384];
                long total = 0;
                int count;
                while ((count = in.read(buffer)) > 0) {
                    total += count;
                    if (total > 20L * 1024L * 1024L) throw new IllegalArgumentException("Logo exceeds 20 MiB");
                    out.write(buffer, 0, count);
                }
            }

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(dst.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 8192 || bounds.outHeight > 8192) {
                dst.delete();
                return null;
            }
            return dst.getAbsolutePath();
        } catch (Throwable t) {
            if (dst != null) dst.delete();
            Log.w(TAG, "copyGraphicsLogoUri failed: " + t.getMessage());
            return null;
        }
    }

    private Map<String, Object> copyBugMediaUri(Uri uri) {
        try {
            String mime = getContentResolver().getType(uri);
            String name = "";
            try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) name = c.getString(0);
            } catch (Throwable ignored) {}
            String ext = "";
            if (name != null) {
                int dot = name.lastIndexOf('.');
                if (dot >= 0 && dot + 1 < name.length()) {
                    ext = name.substring(dot + 1).toLowerCase(Locale.US);
                }
            }
            boolean isVideo = (mime != null && mime.startsWith("video/"))
                || "mp4".equals(ext) || "mov".equals(ext) || "webm".equals(ext) || "mkv".equals(ext);
            if (ext.isEmpty()) ext = isVideo ? "mp4" : "png";

            File dir = new File(getFilesDir(), "obs-studio/overlay-media");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, UUID.randomUUID().toString() + "." + ext);
            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream fout = new FileOutputStream(dst)) {
                if (in == null) return null;
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) fout.write(buf, 0, n);
            }
            Map<String, Object> res = new HashMap<>();
            res.put("path", dst.getAbsolutePath());
            res.put("isVideo", isVideo);
            return res;
        } catch (Throwable t) {
            Log.w(TAG, "copyBugMediaUri failed: " + t.getMessage());
            return null;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) ObsHost.reapplyImmersiveMode(this);
    }

    @Override
    protected void onResume() {
        sForeground = true;
        ObsHost.setActiveActivity(this);
        super.onResume();
        CustomBrowserDockManager.onActivityPaused(false);
        FloatingSceneOverlay.onAppForegrounded(this);
        if (CaptureService.sessionBgActive) {
            try {
                startService(new Intent(this, CaptureService.class)
                    .setAction(CaptureService.SESSION_KEEPALIVE)
                    .putExtra("active", false));
            } catch (Throwable ignored) {}
        }
        if (CaptureService.needsCameraRecovery()) {
            try {
                CaptureService.startAction(this, new Intent(this, CaptureService.class)
                    .setAction(CaptureService.CAMERA_RECOVER), true);
            } catch (Throwable ignored) {}
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        NativeBridge.setAppForeground(true);
    }

    @Override
    protected void onPause() {
        // Promote SPECIAL_USE keepalive while still foreground/TOP on Android 14-17.
        if (!mSwitchingMode && !isFinishing() && !CaptureService.hasHardwareOrBroadcastForeground()) {
            try {
                Intent keepalive = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.SESSION_KEEPALIVE)
                    .putExtra("active", true);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(keepalive);
                } else {
                    startService(keepalive);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Background keepalive skipped: " + t.getMessage());
            }
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        sForeground = false;
        NativeBridge.setAppForeground(false);
        CustomBrowserDockManager.onActivityPaused(true);
        releasePreviewLocked();
        if (!mSwitchingMode && !isFinishing()) {
            FloatingSceneOverlay.onAppBackgrounded(this);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        sForeground = false;
        mSafeLockActive = false;
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (lp != null && lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {}
        ObsHost.clearIfMatches(this);
        releasePreviewLocked();
        if (isFinishing() && !mSwitchingMode) {
            mEngineExec.execute(this::shutdownDirectRuntimeLocked);
        }
        mEngineExec.shutdown();
        mMeterExec.shutdown();
        mImportExec.shutdown();
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        MemoryTrimController.onTrimMemory(level);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!mSafeLockActive) {
            moveTaskToBack(true);
        }
    }
}
