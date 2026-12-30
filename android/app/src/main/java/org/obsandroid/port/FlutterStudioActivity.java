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
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.TextureRegistry;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Standalone Flutter Studio UI running DIRECTLY on libobs (ZERO Qt6 loaded in RAM).
 */
public final class FlutterStudioActivity extends FlutterActivity {
    private static final String TAG = "FlutterStudioActivity";
    private static final String CHANNEL = "org.obsandroid.port/studio";
    private static final String VU_EVENTS_CHANNEL = "org.obsandroid.port/studio_vu";
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_UI_MODE = "ui_mode";
    private static final int REQ_PICK_BUG_MEDIA = 410;
    private static final int REQ_PICK_GRAPHICS_LOGO = 411;
    private static final int REQ_PICK_IMPORT_FILE = 412;
    private static final int REQ_PICK_CUBISM_CORE = 414;
    private static final int REQ_EXPORT_BACKUP = 415;
    private static final int REQ_PICK_REMUX_SOURCE = 417;
    private static final int REQ_IMPORT_BACKUP = 418; // Avoid collision with ObsHost.pickRecordingDirectory (416)
    private static final int REQ_EXPORT_DIAG_LOG = 419;

    private static volatile boolean sForeground = false;
    private static volatile boolean sEngineAlive = false;

    public static boolean isEngineAlive() {
        return sEngineAlive;
    }

    private final ExecutorService mEngineExec =
        Executors.newSingleThreadExecutor(task -> new Thread(task, "OBS-FlutterCore"));
    private final ExecutorService mDisplayExec =
        IdleWorkers.pool(1, task -> new Thread(task, "OBS-FlutterDisplay"));
    private final ExecutorService mAuxExec =
        IdleWorkers.pool(1, task -> new Thread(task, "OBS-FlutterAux"));
    private final ExecutorService mMeterExec =
        IdleWorkers.pool(1, task -> new Thread(task, "OBS-FlutterVU"));
    private final ExecutorService mImportExec =
        IdleWorkers.pool(1, task -> new Thread(task, "OBS-FlutterImport"));
    private final ExecutorService mPcRemoteExec =
        IdleWorkers.pool(2, task -> new Thread(task, "OBS-PcRemote"));
    private final ExecutorService mPcShotExec =
        IdleWorkers.pool(2, task -> new Thread(task, "OBS-PcShot"));
    private final Object mPreviewLock = new Object();
    private final java.util.concurrent.atomic.AtomicLong mProgramPreviewGen = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong mStudioPreviewGen = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong mMultiviewGen = new java.util.concurrent.atomic.AtomicLong();
    private volatile java.util.Set<String> mLocalFilterIds;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private boolean profilingSources;
    private final Runnable stopProfiler = () -> {
        if (!profilingSources) return;
        profilingSources = false;
        if (!mEngineExec.isShutdown()) mEngineExec.execute(() -> NativeBridge.sourceTimings(false));
    };
    private TextureRegistry.SurfaceTextureEntry mPreviewEntry;
    private Surface mPreviewSurface;
    private TextureRegistry.SurfaceTextureEntry mStudioPreviewEntry;
    private Surface mStudioPreviewSurface;
    private TextureRegistry.SurfaceTextureEntry mMultiviewEntry;
    private Surface mMultiviewSurface;
    private volatile boolean mEngineReady = false;
    private StudioAutomation automation;
    private BondedSrt bond; // accessed on mEngineExec
    private void closeBond() {
        if (bond != null) { bond.close(); bond = null; }
    }
    private volatile boolean mSafeLockActive = false;
    private volatile boolean mLastHlsLanActive = false;
    private volatile EventChannel.EventSink mVuEventSink = null;
    private volatile boolean mVuPushRunning = false;
    private boolean mSwitchingMode = false;
    private MethodChannel.Result mPendingBugMediaResult;
    private MethodChannel.Result mPendingGraphicsLogoResult;
    private MethodChannel.Result mPendingImportFileResult;
    private MethodChannel.Result mPendingBackupExportResult;
    private MethodChannel.Result mPendingBackupImportResult;
    private MethodChannel.Result mPendingRemuxResult;
    private MethodChannel.Result mPendingDiagExportResult;
    private volatile String mPendingNativeQuickAction = null;
    private volatile String mPendingUiQuickAction = null;
    private boolean mPendingBackupIncludeKeys = false;
    private ArrayList<String> mPendingImportExtensions = new ArrayList<>();

    public static boolean isForeground() {
        return sForeground;
    }

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(newBase);
        try { com.google.android.play.core.splitcompat.SplitCompat.installActivity(this); } catch (Throwable ignored) {}
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        sForeground = true;
        ObsHost.setActiveActivity(this);
        super.onCreate(savedInstanceState);
        captureQuickActionFromIntent(getIntent());
        mAuxExec.execute(ObsHost::publishExistingFlutterRecordings);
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
                ObsApplication.ensureNativePreloaded();
                ObsLanguage.get(this);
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
                NativeBridge.ensureVlcLoaded();
                NativeBridge.reopenSession();
                NativeBridge.configurePaths(files.getAbsolutePath(), data.getAbsolutePath(), libs);
                NativeBridge.registerCaptureHost(ObsHost.class);
                NativeBridge.registerActivityHost(ObsHost.class);
                NativeBridge.registerBrowserHost(BrowserSourceManager.class);
                NativeBridge.registerChatHost(NativeChatManager.class);
                NativeBridge.registerBrowserDockHost(CustomBrowserDockManager.class);
                NativeBridge.registerNdiHost(ObsHost.class);
                NativeBridge.registerPtpHost(UsbPtpController.class);
                NativeBridge.registerVtuberHost(ObsHost.class);
                NativeBridge.registerGraphicsHost(LiveGraphicsManager.class);
                NativeBridge.registerBgSegmenterHost(BgSegmenterManager.class);

                mMainHandler.post(() -> ThermalController.start(FlutterStudioActivity.this));
                mAuxExec.execute(() -> {
                    LiveGraphicsManager.init(FlutterStudioActivity.this);
                    PtzControlManager.init(FlutterStudioActivity.this);
                });

                boolean ok = NativeBridge.flutterStartEngine(
                    files.getAbsolutePath(), data.getAbsolutePath(), libs);
                mEngineReady = ok;
                sEngineAlive = ok;
                if (ok) {
                    DeviceDiagnostics.applyReplayBudgetForDevice(FlutterStudioActivity.this);
                    NdiDiscoveryManager.initContext(FlutterStudioActivity.this);
                    ObsQuickTiles.syncFromNativeAsync(FlutterStudioActivity.this);
                    executePendingNativeQuickAction();
                }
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
        new EventChannel(flutterEngine.getDartExecutor().getBinaryMessenger(), VU_EVENTS_CHANNEL)
            .setStreamHandler(new EventChannel.StreamHandler() {
                @Override
                public void onListen(Object arguments, EventChannel.EventSink events) {
                    mVuEventSink = events;
                    startVuPushLoop();
                }

                @Override
                public void onCancel(Object arguments) {
                    mVuEventSink = null;
                    mVuPushRunning = false;
                }
            });
    }

    private void startVuPushLoop() {
        if (mVuPushRunning || mMeterExec.isShutdown()) return;
        mVuPushRunning = true;
        mMeterExec.execute(() -> {
            String lastPayload = "";
            while (mVuPushRunning && !isFinishing() && !isDestroyed()) {
                EventChannel.EventSink sink = mVuEventSink;
                if (sink == null) break;
                if (sForeground && mEngineReady && !mSafeLockActive && !ObsPcRemoteClient.get().isConnected()) {
                    try {
                        String raw = NativeBridge.flutterGetAudioLevels();
                        if (raw != null && !raw.isEmpty() && !raw.equals(lastPayload)) {
                            lastPayload = raw;
                            final String out = raw;
                            mMainHandler.post(() -> {
                                EventChannel.EventSink cur = mVuEventSink;
                                if (cur != null) {
                                    try { cur.success(out); } catch (Throwable ignored) {}
                                }
                            });
                        }
                    } catch (Throwable ignored) {}
                }
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            mVuPushRunning = false;
        });
    }

    private void handleMethodCall(FlutterEngine engine, MethodCall call, MethodChannel.Result result) {
        if (mSwitchingMode) {
            result.error("switching", "La interfaz se está cerrando.", null);
            return;
        }
        switch (call.method) {
            case "mobilePluginState":
            case "mobilePluginApply":
                if (automation==null) automation=new StudioAutomation(this,mEngineExec);
                if (call.method.equals("mobilePluginState")) result.success(automation.state());
                else if (ObsPcRemoteClient.get().isConnected()) result.error("remote","Solo disponible en el estudio local",null);
                else automation.configure(call.argument("config"),result);
                break;
            case "getState": {
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String json = ObsPcRemoteClient.get().getUnifiedStudioStateJson(ensureLocalFilterIds());
                        mMainHandler.post(() -> result.success(json != null ? json : ""));
                    });
                    break;
                }
                final boolean includeSceneDetails = !Boolean.FALSE.equals(call.argument("includeSceneDetails"));
                mEngineExec.execute(() -> {
                    String json = "";
                    if (mEngineReady) {
                        try {
                            json = includeSceneDetails ? NativeBridge.flutterGetState()
                                : NativeBridge.flutterGetStateCompact();
                        } catch (Throwable t) {
                            Log.w(TAG, "flutterGetState failed: " + t.getMessage());
                        }
                    }
                    final String out = json != null ? json : "";
                    boolean hlsActive = out.contains("\"hlsLanActive\":true");
                    if (hlsActive != mLastHlsLanActive) {
                        mLastHlsLanActive = hlsActive;
                        WebRemoteServer.setHlsLanEnabled(FlutterStudioActivity.this, hlsActive);
                    }
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "executeAction": {
                final String actionJson = call.argument("json");
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String resp = ObsPcRemoteClient.get().executeActionJson(actionJson);
                        mMainHandler.post(() -> result.success(resp != null ? resp : "{\"ok\":false}"));
                    });
                    break;
                }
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
                mAuxExec.execute(() -> {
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
                mAuxExec.execute(() -> {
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
                mAuxExec.execute(() -> {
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String json = ObsPcRemoteClient.get().getSettingsJson();
                        mMainHandler.post(() -> result.success(json != null ? json : "{}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String resp = ObsPcRemoteClient.get().saveSettingsJson(settingsJson);
                        mMainHandler.post(() -> result.success(resp != null ? resp : "{\"ok\":false}"));
                    });
                    break;
                }
                mEngineExec.execute(() -> {
                    String resp = "{\"ok\":false}";
                    if (settingsJson != null) {
                        try {
                            org.json.JSONObject parsed = new org.json.JSONObject(settingsJson);
                            String lang = parsed.optString("language", "");
                            if (!lang.isEmpty()) {
                                ObsLanguage.set(FlutterStudioActivity.this, lang, false);
                            }
                        } catch (Throwable ignored) {}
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
                final int width = (wObj != null && wObj > 0) ? wObj : 1280;
                final int height = (hObj != null && hObj > 0) ? hObj : 720;
                if (!mEngineReady || mSwitchingMode) {
                    result.success(null);
                    return;
                }
                final TextureRegistry.SurfaceTextureEntry entry;
                final Surface surface;
                final long gen = mProgramPreviewGen.incrementAndGet();
                final Surface oldSurface;
                final TextureRegistry.SurfaceTextureEntry oldEntry;
                try {
                    entry = engine.getRenderer().createSurfaceTexture();
                    SurfaceTexture st = entry.surfaceTexture();
                    st.setDefaultBufferSize(width, height);
                    surface = new Surface(st);
                    synchronized (mPreviewLock) {
                        oldSurface = mPreviewSurface;
                        oldEntry = mPreviewEntry;
                        mPreviewSurface = surface;
                        mPreviewEntry = entry;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "attachPreview texture creation failed", t);
                    result.success(null);
                    return;
                }
                mDisplayExec.execute(() -> {
                    try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored) {}
                    releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
                    boolean ok = false;
                    if (mProgramPreviewGen.get() == gen && mEngineReady && !mSwitchingMode && surface.isValid()) {
                        try { ok = NativeBridge.attachFlutterPreview(surface, width, height); }
                        catch (Throwable t) { Log.e(TAG, "attachPreview native failed", t); }
                    }
                    if (ok) {
                        final int texId = (int) entry.id();
                        mMainHandler.post(() -> result.success(texId));
                    } else {
                        synchronized (mPreviewLock) {
                            if (mPreviewSurface == surface) {
                                mPreviewSurface = null;
                                mPreviewEntry = null;
                            }
                        }
                        releaseSurfaceAndEntryOnMain(surface, entry);
                        mMainHandler.post(() -> result.success(null));
                    }
                });
                break;
            }

            case "detachPreview":
                releaseProgramPreviewAsync();
                result.success(null);
                break;

            case "attachStudioPreview": {
                final String verticalScene = call.argument("verticalScene");
                Integer wObj = call.argument("width");
                Integer hObj = call.argument("height");
                final int width = (wObj != null && wObj > 0) ? wObj : 960;
                final int height = (hObj != null && hObj > 0) ? hObj : 540;
                if (!mEngineReady || mSwitchingMode) {
                    result.success(null);
                    return;
                }
                final TextureRegistry.SurfaceTextureEntry entry;
                final Surface surface;
                final long gen = mStudioPreviewGen.incrementAndGet();
                final Surface oldSurface;
                final TextureRegistry.SurfaceTextureEntry oldEntry;
                try {
                    entry = engine.getRenderer().createSurfaceTexture();
                    SurfaceTexture st = entry.surfaceTexture();
                    st.setDefaultBufferSize(width, height);
                    surface = new Surface(st);
                    synchronized (mPreviewLock) {
                        oldSurface = mStudioPreviewSurface;
                        oldEntry = mStudioPreviewEntry;
                        mStudioPreviewSurface = surface;
                        mStudioPreviewEntry = entry;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "attachStudioPreview texture creation failed", t);
                    result.success(null);
                    return;
                }
                mDisplayExec.execute(() -> {
                    try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored) {}
                    releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
                    boolean ok = false;
                    if (mStudioPreviewGen.get() == gen && mEngineReady && !mSwitchingMode && surface.isValid()) {
                        try {
                            ok = verticalScene == null
                                    ? NativeBridge.attachFlutterStudioPreview(surface, width, height)
                                    : NativeBridge.attachFlutterVerticalPreview(surface, width, height, verticalScene);
                        }
                        catch (Throwable t) { Log.e(TAG, "attachStudioPreview native failed", t); }
                    }
                    if (ok) {
                        final int texId = (int) entry.id();
                        mMainHandler.post(() -> result.success(texId));
                    } else {
                        synchronized (mPreviewLock) {
                            if (mStudioPreviewSurface == surface) {
                                mStudioPreviewSurface = null;
                                mStudioPreviewEntry = null;
                            }
                        }
                        releaseSurfaceAndEntryOnMain(surface, entry);
                        mMainHandler.post(() -> result.success(null));
                    }
                });
                break;
            }

            case "detachStudioPreview":
                releaseStudioPreviewAsync();
                result.success(null);
                break;

            case "attachMultiview": {
                Integer wObj = call.argument("width");
                Integer hObj = call.argument("height");
                java.util.List<String> scenesList = call.argument("scenes");
                final int width = (wObj != null && wObj > 0) ? wObj : 1280;
                final int height = (hObj != null && hObj > 0) ? hObj : 720;
                final String[] sceneArr = scenesList != null
                        ? scenesList.toArray(new String[0])
                        : new String[0];
                if (!mEngineReady || mSwitchingMode || sceneArr.length == 0) {
                    result.success(null);
                    return;
                }
                final TextureRegistry.SurfaceTextureEntry entry;
                final Surface surface;
                final long gen = mMultiviewGen.incrementAndGet();
                final Surface oldSurface;
                final TextureRegistry.SurfaceTextureEntry oldEntry;
                try {
                    entry = engine.getRenderer().createSurfaceTexture();
                    SurfaceTexture st = entry.surfaceTexture();
                    st.setDefaultBufferSize(width, height);
                    surface = new Surface(st);
                    synchronized (mPreviewLock) {
                        oldSurface = mMultiviewSurface;
                        oldEntry = mMultiviewEntry;
                        mMultiviewSurface = surface;
                        mMultiviewEntry = entry;
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "attachMultiview texture creation failed", t);
                    result.success(null);
                    return;
                }
                mDisplayExec.execute(() -> {
                    try { NativeBridge.detachFlutterMultiview(); } catch (Throwable ignored) {}
                    releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
                    boolean ok = false;
                    if (mMultiviewGen.get() == gen && mEngineReady && !mSwitchingMode && surface.isValid()) {
                        try { ok = NativeBridge.attachFlutterMultiview(surface, width, height, sceneArr); }
                        catch (Throwable t) { Log.e(TAG, "attachMultiview native failed", t); }
                    }
                    if (ok) {
                        final int texId = (int) entry.id();
                        mMainHandler.post(() -> result.success(texId));
                    } else {
                        synchronized (mPreviewLock) {
                            if (mMultiviewSurface == surface) {
                                mMultiviewSurface = null;
                                mMultiviewEntry = null;
                            }
                        }
                        releaseSurfaceAndEntryOnMain(surface, entry);
                        mMainHandler.post(() -> result.success(null));
                    }
                });
                break;
            }

            case "detachMultiview": {
                mMultiviewGen.incrementAndGet();
                final Surface oldS;
                final TextureRegistry.SurfaceTextureEntry oldE;
                synchronized (mPreviewLock) {
                    oldS = mMultiviewSurface;
                    oldE = mMultiviewEntry;
                    mMultiviewSurface = null;
                    mMultiviewEntry = null;
                }
                mDisplayExec.execute(() -> {
                    try { NativeBridge.detachFlutterMultiview(); } catch (Throwable ignored) {}
                    releaseSurfaceAndEntryOnMain(oldS, oldE);
                });
                result.success(null);
                break;
            }

            case "getAudioLevels":
                if (ObsPcRemoteClient.get().isConnected()) {
                    mMeterExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().getAudioLevelsJson();
                        mMainHandler.post(() -> result.success(out != null ? out : "{}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().getCollectionsJson();
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"current\":\"\",\"collections\":[]}"));
                    });
                    break;
                }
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

            case "getOnDemandModules":
                result.success(OnDemandModuleManager.getModulesStatusJson(this));
                break;

            case "installOnDemandModule": {
                final String moduleId = call.argument("moduleId");
                OnDemandModuleManager.requestInstall(this, moduleId, (ok, msg) -> runOnUiThread(() -> {
                    Map<String, Object> resp = new HashMap<>();
                    resp.put("ok", ok);
                    resp.put("message", msg);
                    result.success(resp);
                }));
                break;
            }

            case "switchToQt":
                if (mSwitchingMode) {
                    result.error("busy", ObsLanguage.t(this,
                        "Ya se está cambiando la interfaz",
                        "A interface já está sendo alterada",
                        "Interface is already switching"), null);
                    break;
                }
                if (!OnDemandModuleManager.isModuleReady(this, OnDemandModuleManager.MODULE_QT)) {
                    result.error("module_missing", ObsLanguage.t(this,
                        "El módulo Escritorio (Qt) aún no está descargado. Descárgalo desde Ajustes → Módulos bajo demanda.",
                        "O módulo Desktop (Qt) ainda não foi baixado. Baixe-o em Configurações → Módulos sob demanda.",
                        "The Desktop (Qt) module is not downloaded yet. Download it from Settings → On-demand modules."), null);
                    break;
                }
                mSwitchingMode = true;
                shutdownAndSwitchToMode("qt", result);
                break;

            case "getLanguage": {
                result.success(ObsLanguage.get(this));
                break;
            }

            case "setLanguage": {
                final String rawLang = call.argument("language");
                final String norm = ObsLanguage.set(this, rawLang, true);
                mEngineExec.execute(() -> {
                    try {
                        NativeBridge.flutterSetLanguage(norm);
                    } catch (Throwable t) {
                        Log.w(TAG, "flutterSetLanguage failed: " + t.getMessage());
                    }
                });
                result.success(norm);
                break;
            }

            case "getDefaultUiMode": {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                String saved = prefs.getString(KEY_UI_MODE, "flutter");
                result.success("qt".equals(saved) ? "qt" : "flutter");
                break;
            }

            case "setDefaultUiMode": {
                String mode = call.argument("mode");
                if ("qt".equals(mode) || "flutter".equals(mode)) {
                    SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    prefs.edit().putString(KEY_UI_MODE, mode).apply();
                }
                result.success(null);
                break;
            }

            case "uiPrefs": {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                String tcThemeArg = call.argument("tcTheme");
                Boolean dockArg = call.argument("operatorDock");
                Number previewEdgeArg = call.argument("previewMaxEdge");
                Boolean hotkeysArg = call.argument("hotkeysEnabled");
                String langArg = call.argument("language");
                if (tcThemeArg != null || dockArg != null || previewEdgeArg != null || hotkeysArg != null) {
                    SharedPreferences.Editor ed = prefs.edit();
                    if (tcThemeArg != null && !tcThemeArg.isEmpty()) {
                        ed.putString("tc_ui_theme", tcThemeArg);
                    }
                    if (dockArg != null) {
                        ed.putBoolean("tc_operator_dock", dockArg);
                    }
                    if (previewEdgeArg != null) {
                        int v = previewEdgeArg.intValue();
                        int norm = v <= 960 ? 960 : (v <= 1280 ? 1280 : 1920);
                        ed.putInt("tc_preview_max_edge", norm);
                    }
                    if (hotkeysArg != null) {
                        ed.putBoolean("tc_hw_hotkeys", hotkeysArg);
                    }
                    ed.apply();
                }
                if (langArg != null && !langArg.isEmpty()) {
                    final String normLang = ObsLanguage.set(this, langArg, true);
                    mEngineExec.execute(() -> {
                        try {
                            NativeBridge.flutterSetLanguage(normLang);
                        } catch (Throwable t) {
                            Log.w(TAG, "flutterSetLanguage (uiPrefs) failed: " + t.getMessage());
                        }
                    });
                }
                Map<String, Object> out = new HashMap<>();
                out.put("tcTheme", prefs.getString("tc_ui_theme", "dark"));
                out.put("operatorDock", prefs.getBoolean("tc_operator_dock", true));
                out.put("previewMaxEdge", prefs.getInt("tc_preview_max_edge", 1920));
                out.put("hotkeysEnabled", prefs.getBoolean("tc_hw_hotkeys", true));
                out.put("language", ObsLanguage.get(this));
                result.success(out);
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
            case "openPictureInPicture": {
                Number modeArg = call.argument("mode");
                ObsHost.openPictureInPicture(modeArg != null ? modeArg.intValue() : 0);
                result.success(null);
                break;
            }

            case "requestScreenCapture": {
                Number modeArg = call.argument("mode");
                if (modeArg != null) {
                    ScreenCaptureController.requestWithMode(this, modeArg.intValue());
                } else {
                    ScreenCaptureController.request(this);
                }
                result.success(null);
                break;
            }

            case "getEncoderCapabilities": {
                mAuxExec.execute(() -> {
                    String json = CodecSelector.capabilitiesJson();
                    mMainHandler.post(() -> result.success(json));
                });
                break;
            }

            case "getHlsBaseUrl": {
                mAuxExec.execute(() -> {
                    String url = WebRemoteServer.getHlsBaseUrl();
                    mMainHandler.post(() -> result.success(url));
                });
                break;
            }

            case "consumeQuickAction": {
                String qa = mPendingUiQuickAction;
                mPendingUiQuickAction = null;
                result.success(qa != null ? qa : "");
                break;
            }

            case "remuxRecording": {
                if (mPendingRemuxResult != null) {
                    try { mPendingRemuxResult.success(backupResult(false, "Ya hay un Remux en curso.")); } catch (Throwable ignored) {}
                }
                mPendingRemuxResult = result;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "video/x-matroska", "video/mp2t", "video/x-flv", "video/mp4", "video/quicktime", "video/*"
                });
                try {
                    startActivityForResult(pick, REQ_PICK_REMUX_SOURCE);
                } catch (Throwable t) {
                    mPendingRemuxResult = null;
                    result.success(backupResult(false, "No se pudo abrir el selector de grabaciones: " + t.getMessage()));
                }
                break;
            }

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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().getCatalogJson(ensureLocalFilterIds());
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"sources\":[],\"filters\":[]}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().sceneSourceActionJson(body);
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"ok\":false}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().getPropertiesJson(src != null ? src : "", flt != null ? flt : "");
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"properties\":[]}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().updatePropertiesJson(
                            src != null ? src : "", flt != null ? flt : "", vals != null ? vals : "{}");
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"ok\":false}"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    result.success("{\"ok\":false,\"error\":\"Los botones de propiedad no son compatibles en modo OBS PC remoto.\"}");
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().getFiltersArrayJson(src != null ? src : "");
                        mMainHandler.post(() -> result.success(out != null ? out : "[]"));
                    });
                    break;
                }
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
                if (ObsPcRemoteClient.get().isConnected()) {
                    mPcRemoteExec.execute(() -> {
                        String out = ObsPcRemoteClient.get().filterActionJson(body);
                        mMainHandler.post(() -> result.success(out != null ? out : "{\"ok\":false}"));
                    });
                    break;
                }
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

            case "pcRemoteGetSavedConfig": {
                result.success(ObsPcRemoteClient.loadSavedConfigJson(this));
                break;
            }

            case "pcRemoteConnect": {
                final String host = call.argument("host");
                final Integer portObj = call.argument("port");
                final int port = portObj != null ? portObj : 4455;
                final String password = call.argument("password");
                mPcRemoteExec.execute(() -> {
                    String out = ObsPcRemoteClient.get().connect(host, port, password);
                    try {
                        org.json.JSONObject r = new org.json.JSONObject(out);
                        if (r.optBoolean("ok", false)) {
                            ObsPcRemoteClient.saveConfig(this, r.optString("host", host), r.optInt("port", port), password);
                        }
                    } catch (Throwable ignored) {}
                    final String fOut = out;
                    mMainHandler.post(() -> result.success(fOut));
                });
                break;
            }

            case "pcRemoteDisconnect": {
                mPcRemoteExec.execute(() -> {
                    final String out = ObsPcRemoteClient.get().disconnect();
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteGetState": {
                final String scene = call.argument("scene");
                mPcRemoteExec.execute(() -> {
                    java.util.Set<String> localIds = ensureLocalFilterIds();
                    final String out = ObsPcRemoteClient.get().getStudioStateJson(scene, localIds);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteGetScreenshot": {
                final String source = call.argument("source");
                final Integer wObj = call.argument("width");
                final Integer hObj = call.argument("height");
                final Integer qObj = call.argument("quality");
                final int w = wObj != null ? wObj : 1280;
                final int h = hObj != null ? hObj : 0;
                final int q = qObj != null ? qObj : 88;
                mPcShotExec.execute(() -> {
                    final String out = ObsPcRemoteClient.get().getScreenshotJson(source, w, h, q);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteGetScreenshotBytes": {
                final String source = call.argument("source");
                final Integer wObj = call.argument("width");
                final Integer hObj = call.argument("height");
                final Integer qObj = call.argument("quality");
                final int w = wObj != null ? wObj : 1280;
                final int h = hObj != null ? hObj : 0;
                final int q = qObj != null ? qObj : 88;
                mPcShotExec.execute(() -> {
                    final byte[] out = ObsPcRemoteClient.get().getScreenshotBytes(source, w, h, q);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteAction": {
                final String body = call.argument("json");
                mPcRemoteExec.execute(() -> {
                    final String out = ObsPcRemoteClient.get().executeActionJson(body);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteGetFilters": {
                final String source = call.argument("source");
                mPcRemoteExec.execute(() -> {
                    java.util.Set<String> localIds = ensureLocalFilterIds();
                    final String out = ObsPcRemoteClient.get().getSourceFiltersJson(source, localIds);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteGetFilterDetail": {
                final String source = call.argument("source");
                final String filter = call.argument("filter");
                final String kind = call.argument("kind");
                mPcRemoteExec.execute(() -> {
                    final String out = ObsPcRemoteClient.get().getFilterDetailJson(source, filter, kind);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "pcRemoteFilterAction": {
                final String body = call.argument("json");
                mPcRemoteExec.execute(() -> {
                    final String out = ObsPcRemoteClient.get().filterActionJson(body);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "hasQtFallback":
                result.success(true);
                break;

            case "mobilePolicy": {
                final String requested = call.argument("profile");
                if (requested != null) {
                    try { ThermalController.setProfile(this, requested); }
                    catch (IllegalArgumentException invalid) {
                        result.error("profile", "Perfil desconocido", null);
                        break;
                    }
                }
                result.success(ThermalController.statusJson());
                break;
            }
            case "oneHand": {
                android.content.SharedPreferences prefs = getSharedPreferences("obs_android_prefs", MODE_PRIVATE);
                final Boolean enabled = call.argument("enabled");
                if (enabled != null) prefs.edit().putBoolean("one_hand", enabled).apply();
                result.success(prefs.getBoolean("one_hand", false));
                break;
            }
            case "sourceTimings": {
                boolean enabled = Boolean.TRUE.equals(call.argument("enabled"));
                mMainHandler.removeCallbacks(stopProfiler);
                if (!enabled || !mEngineReady || !sForeground) {
                    stopProfiler.run();
                    result.success("[]");
                    break;
                }
                profilingSources = true;
                // Stop after a missed polling cycle, even if Flutter is detached.
                mMainHandler.postDelayed(stopProfiler, 6000);
                mEngineExec.execute(() -> {
                    String data = mEngineReady ? NativeBridge.sourceTimings(true) : "[]";
                    mMainHandler.post(() -> result.success(data));
                });
                break;
            }
            case "getDiagnostics": {
                mAuxExec.execute(() -> {
                    final String out = DeviceDiagnostics.getDiagnosticsJson(FlutterStudioActivity.this);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "shareDiagnosticLog": {
                mAuxExec.execute(() -> {
                    final Map<String, Object> out = DiagnosticLogExporter.shareDiagnosticLog(FlutterStudioActivity.this);
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "saveDiagnosticLog": {
                if (mPendingDiagExportResult != null) {
                    mPendingDiagExportResult.success(backupResult(false, ObsLanguage.t(
                        FlutterStudioActivity.this,
                        "Ya hay una exportación de log en curso.",
                        "Já há uma exportação de log em andamento.",
                        "A log export is already in progress.")));
                    mPendingDiagExportResult = null;
                }
                mPendingDiagExportResult = result;
                Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType("text/plain");
                create.putExtra(Intent.EXTRA_TITLE, DiagnosticLogExporter.suggestedFilename());
                try {
                    startActivityForResult(create, REQ_EXPORT_DIAG_LOG);
                } catch (Throwable t) {
                    mPendingDiagExportResult = null;
                    result.success(backupResult(false, ObsLanguage.t(
                        FlutterStudioActivity.this,
                        "No se pudo abrir el selector de destino: " + t.getMessage(),
                        "Não foi possível abrir o seletor de destino: " + t.getMessage(),
                        "Could not open destination picker: " + t.getMessage())));
                }
                break;
            }

            case "pickCubismCore":
                pickLive2dCubismCore();
                result.success(true);
                break;

            case "focusCamera": {
                double nx = call.argument("x") instanceof Number ? ((Number) call.argument("x")).doubleValue() : -1.0;
                double ny = call.argument("y") instanceof Number ? ((Number) call.argument("y")).doubleValue() : -1.0;
                CaptureService.focusCamera((float) nx, (float) ny);
                result.success(true);
                break;
            }

            case "exportStudioBackup": {
                if (mPendingBackupExportResult != null) {
                    mPendingBackupExportResult.success(backupResult(false, "Ya hay una exportación en curso."));
                    mPendingBackupExportResult = null;
                }
                mPendingBackupIncludeKeys = Boolean.TRUE.equals(call.argument("includeStreamKeys"));
                mPendingBackupExportResult = result;
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
                Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType("application/zip");
                create.putExtra(Intent.EXTRA_TITLE, "obs-studio-backup-" + stamp + ".zip");
                try {
                    startActivityForResult(create, REQ_EXPORT_BACKUP);
                } catch (Throwable t) {
                    mPendingBackupExportResult = null;
                    result.success(backupResult(false, "No se pudo abrir el selector de destino: " + t.getMessage()));
                }
                break;
            }

            case "importStudioBackup": {
                if (mPendingBackupImportResult != null) {
                    mPendingBackupImportResult.success(backupResult(false, "Ya hay una importación en curso."));
                    mPendingBackupImportResult = null;
                }
                mPendingBackupImportResult = result;
                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                open.addCategory(Intent.CATEGORY_OPENABLE);
                open.setType("*/*");
                open.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
                try {
                    startActivityForResult(open, REQ_IMPORT_BACKUP);
                } catch (Throwable t) {
                    mPendingBackupImportResult = null;
                    result.success(backupResult(false, "No se pudo abrir el selector de archivos: " + t.getMessage()));
                }
                break;
            }

            case "replayAction": {
                final String op = call.argument("op");
                final String source = call.argument("source");
                final int maxSec = call.argument("maxSec") instanceof Number ? ((Number) call.argument("maxSec")).intValue() : 30;
                final int clipSec = call.argument("clipSec") instanceof Number ? ((Number) call.argument("clipSec")).intValue() : 15;
                final int bitrate = call.argument("bitrateKbps") instanceof Number ? ((Number) call.argument("bitrateKbps")).intValue() : 4500;
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    String msg = "";
                    String savedPath = "";
                    if ("start".equals(op)) {
                        CaptureService.prepareOutput();
                        ok = NativeBridge.replayStart(source != null ? source : "__PROGRAM__", maxSec, 1280, 720, bitrate);
                        msg = ok ? "Buffer de Replay iniciado." : "No se pudo iniciar Instant Replay (verifica MediaCodec).";
                    } else if ("stop".equals(op)) {
                        NativeBridge.replayStop();
                        ok = true;
                        msg = "Buffer de Replay detenido.";
                    } else if ("save".equals(op)) {
                        File dir = new File(getFilesDir(), "obs-studio/replays");
                        if (!dir.isDirectory()) dir.mkdirs();
                        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new java.util.Date());
                        File out = new File(dir, "replay_" + ts + ".mp4");
                        ok = NativeBridge.replaySaveClip(clipSec, out.getAbsolutePath());
                        savedPath = ok ? out.getAbsolutePath() : "";
                        if (ok) {
                            try { ObsHost.onRecordingFinished(savedPath); } catch (Throwable ignored) {}
                        }
                        msg = ok ? ("Clip guardado: " + out.getName()) : "Buffer vacío o inactivo.";
                    } else {
                        ok = true;
                    }
                    final String stats = NativeBridge.replayGetStats();
                    final boolean fOk = ok;
                    final String fMsg = msg;
                    final String fPath = savedPath;
                    mMainHandler.post(() -> {
                        try {
                            org.json.JSONObject r = new org.json.JSONObject();
                            r.put("ok", fOk);
                            r.put("message", fMsg);
                            r.put("path", fPath);
                            r.put("stats", new org.json.JSONObject(stats != null ? stats : "{}"));
                            result.success(r.toString());
                        } catch (Throwable t) {
                            result.success("{\"ok\":false}");
                        }
                    });
                });
                break;
            }

            case "isoAction": {
                final String op = call.argument("op");
                final String configJson = call.argument("configJson");
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    String msg = "";
                    if ("start".equals(op)) {
                        CaptureService.prepareOutput();
                        String cfg = configJson != null ? configJson.trim() : "";
                        try {
                            org.json.JSONObject obj = cfg.isEmpty() ? new org.json.JSONObject() : new org.json.JSONObject(cfg);
                            if (!obj.has("dir") || obj.optString("dir", "").isEmpty()) {
                                File dir = new File(getFilesDir(), "obs-studio/iso");
                                if (!dir.isDirectory()) dir.mkdirs();
                                obj.put("dir", dir.getAbsolutePath());
                            }
                            cfg = obj.toString();
                        } catch (Throwable ignored) {}
                        ok = NativeBridge.isoStart(cfg);
                        msg = ok ? "Grabación ISO iniciada." : "Selecciona al menos 1 fuente de video para iniciar ISO.";
                    } else if ("stop".equals(op)) {
                        NativeBridge.isoStop();
                        ok = true;
                        msg = "Grabación ISO detenida.";
                    } else {
                        ok = true;
                    }
                    final String stats = NativeBridge.isoGetStats();
                    final boolean fOk = ok;
                    final String fMsg = msg;
                    mMainHandler.post(() -> {
                        try {
                            org.json.JSONObject r = new org.json.JSONObject();
                            r.put("ok", fOk);
                            r.put("message", fMsg);
                            r.put("stats", new org.json.JSONObject(stats != null ? stats : "{}"));
                            result.success(r.toString());
                        } catch (Throwable t) {
                            result.success("{\"ok\":false}");
                        }
                    });
                });
                break;
            }

            case "srtAction": {
                final String op = call.argument("op");
                final String mode = call.argument("mode");
                final String host = call.argument("host");
                final int port = call.argument("port") instanceof Number ? ((Number) call.argument("port")).intValue() : 9999;
                final int latency = call.argument("latencyMs") instanceof Number ? ((Number) call.argument("latencyMs")).intValue() : 250;
                final String streamId = call.argument("streamId");
                final String passphrase = call.argument("passphrase");
                final int bitrate = call.argument("bitrateKbps") instanceof Number ? ((Number) call.argument("bitrateKbps")).intValue() : 3500;
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    String msg = "";
                    if ("start".equals(op)) {
                        CaptureService.prepareOutput();
                        closeBond();
                        if ("srtla".equals(mode)) {
                            try { bond = new BondedSrt(getApplicationContext(),host,port); }
                            catch (java.io.IOException e) {
                                mMainHandler.post(() -> result.error("srtla",e.getMessage(),null));
                                return;
                            }
                        }
                        ok = NativeBridge.srtOutputStart(
                            bond != null ? "caller" : mode != null ? mode : "caller",
                            bond != null ? "127.0.0.1" : host != null ? host : "",
                            bond != null ? bond.port() : port, latency,
                            streamId != null ? streamId : "",
                            passphrase != null ? passphrase : "",
                            bitrate);
                        if (!ok) closeBond();
                        msg = ok ? "Salida SRT iniciada." : "No se pudo iniciar la salida SRT.";
                    } else if ("stop".equals(op)) {
                        NativeBridge.srtOutputStop();
                        closeBond();
                        ok = true;
                        msg = "Salida SRT detenida.";
                    } else {
                        ok = true;
                    }
                    final String status = NativeBridge.srtOutputStatus();
                    final int bondedPaths = bond != null ? bond.paths() : -1;
                    final boolean fOk = ok;
                    final String fMsg = msg;
                    mMainHandler.post(() -> {
                        try {
                            org.json.JSONObject r = new org.json.JSONObject();
                            r.put("ok", fOk);
                            r.put("message", fMsg);
                            org.json.JSONObject state = new org.json.JSONObject(status != null ? status : "{}");
                            if (bondedPaths >= 0) state.put("bondedPaths",bondedPaths);
                            r.put("status",state);
                            result.success(r.toString());
                        } catch (Throwable t) {
                            result.success("{\"ok\":false}");
                        }
                    });
                });
                break;
            }

            case "ndiAction": {
                final String op = call.argument("op");
                final String name = call.argument("name");
                mEngineExec.execute(() -> {
                    boolean ok = false;
                    String msg = "";
                    if ("start".equals(op)) {
                        CaptureService.prepareOutput();
                        ok = NativeBridge.ndiOutputStart(name != null && !name.trim().isEmpty() ? name.trim() : "OBS Android");
                        msg = ok ? "Salida NDI iniciada." : "No se pudo iniciar NDI (importa libndi.so ARM64 con soporte de envío).";
                    } else if ("stop".equals(op)) {
                        NativeBridge.ndiOutputStop();
                        ok = true;
                        msg = "Salida NDI detenida.";
                    } else {
                        ok = true;
                    }
                    final String status = NativeBridge.ndiOutputStatus();
                    final boolean fOk = ok;
                    final String fMsg = msg;
                    mMainHandler.post(() -> {
                        try {
                            org.json.JSONObject r = new org.json.JSONObject();
                            r.put("ok", fOk);
                            r.put("message", fMsg);
                            r.put("status", new org.json.JSONObject(status != null ? status : "{}"));
                            result.success(r.toString());
                        } catch (Throwable t) {
                            result.success("{\"ok\":false}");
                        }
                    });
                });
                break;
            }

            case "hdmiAction": {
                final String op = call.argument("op");
                final int displayId = call.argument("displayId") instanceof Number ? ((Number) call.argument("displayId")).intValue() : -1;
                boolean ok = true;
                if ("start".equals(op)) {
                    ok = ExternalDisplayManager.start(FlutterStudioActivity.this, displayId);
                } else if ("stop".equals(op)) {
                    ExternalDisplayManager.stop(FlutterStudioActivity.this);
                }
                final String displays = ExternalDisplayManager.listExternalDisplaysJson(FlutterStudioActivity.this);
                try {
                    org.json.JSONObject r = new org.json.JSONObject();
                    r.put("ok", ok);
                    r.put("displays", new org.json.JSONArray(displays));
                    result.success(r.toString());
                } catch (Throwable t) {
                    result.success("{\"ok\":false,\"displays\":[]}");
                }
                break;
            }

            case "ptzGetState": {
                mAuxExec.execute(() -> {
                    final String out = PtzControlManager.getStateJson();
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

            case "ptzAction": {
                final String body = call.argument("json");
                mAuxExec.execute(() -> {
                    final String out = PtzControlManager.executeActionJson(body != null ? body : "{}");
                    mMainHandler.post(() -> result.success(out));
                });
                break;
            }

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
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_UI_MODE, targetMode).commit();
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
        if (automation != null) {
            try { automation.close(); } catch (Throwable ignored) {}
        }
        try { closeBond(); } catch (Throwable ignored) {}
        NativeBridge.sourceTimings(false);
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
        try { NdiDiscoveryManager.stopDiscovery(); } catch (Throwable ignored) {}
        try { BrowserSourceManager.destroyAll(); } catch (Throwable ignored) {}
        try { NativeChatManager.destroyAll(); } catch (Throwable ignored) {}
        try { CustomBrowserDockManager.destroyAll(); } catch (Throwable ignored) {}
        try { CustomBrowserDockManager.shutdownForQtExit(); } catch (Throwable ignored) {}
        try { ExternalDisplayManager.stop(this); } catch (Throwable ignored) {}
        try { ThermalController.stop(); } catch (Throwable ignored) {}
        try { detachAllPreviewsSync(); } catch (Throwable ignored) {}
        try { NativeBridge.flutterStopEngine(); } catch (Throwable ignored) {}
        try { stopService(new Intent(this, CaptureService.class)); } catch (Throwable ignored) {}
    }

    private void releaseSurfaceAndEntryOnMain(Surface surface, TextureRegistry.SurfaceTextureEntry entry) {
        if (surface == null && entry == null) return;
        Runnable r = () -> {
            if (surface != null) {
                try { surface.release(); } catch (Throwable ignored) {}
            }
            if (entry != null) {
                try { entry.release(); } catch (Throwable ignored) {}
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else mMainHandler.post(r);
    }

    private void releaseProgramPreviewAsync() {
        mProgramPreviewGen.incrementAndGet();
        final Surface oldSurface;
        final TextureRegistry.SurfaceTextureEntry oldEntry;
        synchronized (mPreviewLock) {
            oldSurface = mPreviewSurface;
            oldEntry = mPreviewEntry;
            mPreviewSurface = null;
            mPreviewEntry = null;
        }
        try {
            mDisplayExec.execute(() -> {
                try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored) {}
                releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
            });
        } catch (Throwable ignored) {
            try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored2) {}
            releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
        }
    }

    private void releaseStudioPreviewAsync() {
        mStudioPreviewGen.incrementAndGet();
        final Surface oldSurface;
        final TextureRegistry.SurfaceTextureEntry oldEntry;
        synchronized (mPreviewLock) {
            oldSurface = mStudioPreviewSurface;
            oldEntry = mStudioPreviewEntry;
            mStudioPreviewSurface = null;
            mStudioPreviewEntry = null;
        }
        try {
            mDisplayExec.execute(() -> {
                try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored) {}
                releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
            });
        } catch (Throwable ignored) {
            try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored2) {}
            releaseSurfaceAndEntryOnMain(oldSurface, oldEntry);
        }
    }

    private void detachAllPreviewsSync() {
        mProgramPreviewGen.incrementAndGet();
        mStudioPreviewGen.incrementAndGet();
        final Surface pSurf, sSurf;
        final TextureRegistry.SurfaceTextureEntry pEntry, sEntry;
        synchronized (mPreviewLock) {
            pSurf = mPreviewSurface; pEntry = mPreviewEntry;
            sSurf = mStudioPreviewSurface; sEntry = mStudioPreviewEntry;
            mPreviewSurface = null; mPreviewEntry = null;
            mStudioPreviewSurface = null; mStudioPreviewEntry = null;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        try {
            mDisplayExec.execute(() -> {
                try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored) {}
                try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored) {}
                latch.countDown();
            });
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            try { NativeBridge.detachFlutterStudioPreview(); } catch (Throwable ignored2) {}
            try { NativeBridge.detachFlutterPreview(); } catch (Throwable ignored2) {}
        }
        releaseSurfaceAndEntryOnMain(sSurf, sEntry);
        releaseSurfaceAndEntryOnMain(pSurf, pEntry);
    }

    private void releasePreviewLocked() {
        releaseStudioPreviewAsync();
        releaseProgramPreviewAsync();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        ObsHost.handlePermissionResult(this, requestCode, grantResults);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == ScreenCaptureController.REQUEST_CODE) {
            ScreenCaptureController.complete(this, resultCode, data);
            return;
        }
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
            mImportExec.execute(() -> {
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
            mImportExec.execute(() -> {
                Map<String, Object> out = copyBugMediaUri(uri);
                mMainHandler.post(() -> pending.success(out));
            });
            return;
        }
        if (requestCode == REQ_EXPORT_DIAG_LOG) {
            MethodChannel.Result pending = mPendingDiagExportResult;
            mPendingDiagExportResult = null;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(backupResult(false, ObsLanguage.t(
                    FlutterStudioActivity.this,
                    "Exportación de log cancelada.",
                    "Exportação de log cancelada.",
                    "Log export cancelled.")));
                return;
            }
            final Uri uri = data.getData();
            mAuxExec.execute(() -> {
                final Map<String, Object> out = DiagnosticLogExporter.writeReportToUri(FlutterStudioActivity.this, uri);
                mMainHandler.post(() -> pending.success(out));
            });
            return;
        }
        if (requestCode == REQ_EXPORT_BACKUP) {
            MethodChannel.Result pending = mPendingBackupExportResult;
            mPendingBackupExportResult = null;
            final boolean includeKeys = mPendingBackupIncludeKeys;
            mPendingBackupIncludeKeys = false;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(backupResult(false, "Exportación cancelada."));
                return;
            }
            final Uri uri = data.getData();
            // Flush state briefly on mEngineExec, then perform heavy ZIP I/O on mImportExec so controls never freeze.
            mEngineExec.execute(() -> {
                if (mEngineReady) {
                    try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
                }
                mImportExec.execute(() -> {
                    Map<String, Object> out = exportStudioBackupToUri(uri, includeKeys);
                    mMainHandler.post(() -> pending.success(out));
                });
            });
            return;
        }
        if (requestCode == REQ_IMPORT_BACKUP) {
            MethodChannel.Result pending = mPendingBackupImportResult;
            mPendingBackupImportResult = null;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(backupResult(false, "Importación cancelada."));
                return;
            }
            final Uri uri = data.getData();
            // Extract ZIP off mEngineExec, hopping to mEngineExec strictly for the fast reload_studio_state call.
            mImportExec.execute(() -> {
                Map<String, Object> out = importStudioBackupFromUri(uri);
                if (Boolean.TRUE.equals(out.get("ok")) && mEngineReady) {
                    mEngineExec.execute(() -> {
                        try {
                            String reload = NativeBridge.flutterExecuteAction("{\"action\":\"reload_studio_state\"}");
                            if (reload != null && reload.contains("\"ok\":false")) {
                                out.put("ok", false);
                                out.put("message", "Backup extraído pero no se pudo recargar (detené la emisión/grabación y reintentá).");
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "Backup reload warning: " + t.getMessage());
                        }
                        mMainHandler.post(() -> pending.success(out));
                    });
                } else {
                    mMainHandler.post(() -> pending.success(out));
                }
            });
            return;
        }
        if (requestCode == REQ_PICK_REMUX_SOURCE) {
            MethodChannel.Result pending = mPendingRemuxResult;
            mPendingRemuxResult = null;
            if (pending == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pending.success(backupResult(false, "Remux cancelado."));
                return;
            }
            final Uri srcUri = data.getData();
            mImportExec.execute(() -> {
                Map<String, Object> out = remuxSafRecordingToMovies(srcUri);
                mMainHandler.post(() -> pending.success(out));
            });
            return;
        }
        ObsHost.handleActivityResult(this, requestCode, resultCode, data);
    }

    private void captureQuickActionFromIntent(Intent intent) {
        if (intent == null) return;
        String qa = intent.getStringExtra(ObsQuickTiles.EXTRA_QUICK_ACTION);
        if (qa != null && !qa.isEmpty()) {
            intent.removeExtra(ObsQuickTiles.EXTRA_QUICK_ACTION);
            if (ObsQuickTiles.ACTION_OPEN_VERTICAL.equals(qa)) {
                mPendingUiQuickAction = qa;
            } else {
                mPendingNativeQuickAction = qa;
            }
        }
    }

    private void executePendingNativeQuickAction() {
        String qa = mPendingNativeQuickAction;
        if (qa == null || qa.isEmpty()) return;
        if (ObsQuickTiles.ACTION_START_RECORD.equals(qa)
                || ObsQuickTiles.ACTION_TOGGLE_RECORD.equals(qa)
                || ObsQuickTiles.ACTION_START_STREAM.equals(qa)
                || ObsQuickTiles.ACTION_TOGGLE_STREAM.equals(qa)
                || ObsQuickTiles.ACTION_SAVE_REPLAY.equals(qa)) {
            mPendingNativeQuickAction = null;
            try {
                CaptureService.prepareOutput();
                String payload = new org.json.JSONObject().put("action", qa).toString();
                NativeBridge.flutterExecuteAction(payload);
                ObsQuickTiles.syncFromNativeAsync(this);
            } catch (Throwable t) {
                Log.w(TAG, "Quick action execution warning: " + t.getMessage());
            }
        }
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        captureQuickActionFromIntent(intent);
        if (mEngineReady) {
            mEngineExec.execute(this::executePendingNativeQuickAction);
        }
    }

    private Map<String, Object> remuxSafRecordingToMovies(Uri srcUri) {
        ObsHost.recordingExportStarted();
        File tmpMp4 = new File(getCacheDir(), "obs_remux_" + System.nanoTime() + ".mp4");
        Uri outUri = null;
        android.content.ContentResolver cr = getContentResolver();
        try {
            String displayName = "grabacion";
            try (android.database.Cursor c = cr.query(srcUri,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.trim().isEmpty()) displayName = n.trim();
                }
            } catch (Throwable ignored) {}
            String extHint = "mkv";
            String baseName = displayName;
            int dot = displayName.lastIndexOf('.');
            if (dot > 0 && dot < displayName.length() - 1) {
                extHint = displayName.substring(dot + 1).toLowerCase(Locale.US);
                baseName = displayName.substring(0, dot);
            }
            String outName = baseName + "_remux.mp4";

            // 1. Remux via native FFmpeg into a real seekable cache file so +faststart works 100% natively
            long pkts;
            try (android.os.ParcelFileDescriptor inPfd = cr.openFileDescriptor(srcUri, "r")) {
                if (inPfd == null) return backupResult(false, "No se pudo abrir el archivo de origen.");
                String resJson = NativeBridge.remuxRecordingToPath(inPfd.getFd(), tmpMp4.getAbsolutePath(), extHint);
                org.json.JSONObject obj = new org.json.JSONObject(resJson != null ? resJson : "{}");
                if (!obj.optBoolean("ok", false)) {
                    return backupResult(false, obj.optString("error", "Falló el remux MP4."));
                }
                pkts = obj.optLong("packets", 0);
            }
            if (!tmpMp4.isFile() || tmpMp4.length() == 0) {
                return backupResult(false, "El archivo MP4 remuxeado resultó vacío.");
            }

            // 2. Publish finalized faststart MP4 to Movies/OBS Studio, closing outPfd BEFORE clearing IS_PENDING
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, outName);
            cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_MOVIES + "/OBS Studio");
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
            }
            outUri = cr.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
            if (outUri == null) return backupResult(false, "No se pudo crear el MP4 destino en Movies/OBS Studio.");

            long expected = tmpMp4.length();
            long copied = 0;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(tmpMp4);
                 java.io.OutputStream os = cr.openOutputStream(outUri, "w")) {
                if (os == null) throw new java.io.IOException("MediaStore no devolvió stream de salida.");
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    copied += n;
                }
                os.flush();
            }
            if (copied != expected) {
                try { cr.delete(outUri, null, null); } catch (Throwable ignored) {}
                return backupResult(false, "Copia incompleta al publicar el MP4 en Movies/OBS Studio.");
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.content.ContentValues done = new android.content.ContentValues();
                done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(outUri, done, null, null);
            }
            Map<String, Object> m = backupResult(true, "Remux faststart guardado en Movies/OBS Studio/" + outName + " (" + pkts + " paquetes, sin recodificar).");
            m.put("outputName", outName);
            m.put("packets", pkts);
            return m;
        } catch (Throwable t) {
            if (outUri != null) {
                try { cr.delete(outUri, null, null); } catch (Throwable ignored) {}
            }
            return backupResult(false, "Error en Remux SAF: " + t.getMessage());
        } finally {
            try { tmpMp4.delete(); } catch (Throwable ignored) {}
            ObsHost.recordingExportFinished();
        }
    }

    private static Map<String, Object> backupResult(boolean ok, String message) {
        Map<String, Object> m = new HashMap<>();
        m.put("ok", ok);
        m.put("message", message);
        return m;
    }

    private static boolean shouldSkipBackupRelPath(String relPath, boolean includeKeys) {
        String norm = relPath.replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        if (norm.isEmpty()) return true;
        if (norm.startsWith("logs/") || norm.equals("logs")
                || norm.startsWith("crashes/") || norm.equals("crashes")
                || norm.startsWith("replays/") || norm.equals("replays")
                || norm.startsWith("iso/") || norm.equals("iso")
                || norm.startsWith("plugin_config/cache/")) {
            return true;
        }
        if (!includeKeys) {
            String lower = norm.toLowerCase(Locale.US);
            if (lower.endsWith("/service.json") || lower.equals("service.json")
                    || lower.endsWith("/service.json.bak") || lower.equals("service.json.bak")
                    || lower.endsWith("/android-stream-profiles.json")
                    || lower.equals("android-stream-profiles.json")) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> exportStudioBackupToUri(Uri dstUri, boolean includeKeys) {
        File studioRoot = new File(getFilesDir(), "obs-studio");
        if (!studioRoot.isDirectory()) {
            return backupResult(false, "No se encontró el directorio del estudio OBS.");
        }
        int[] stats = new int[2]; // [filesAdded, skippedLarge]
        long[] totalBytes = new long[1];
        byte[] buf = new byte[32768];
        try (OutputStream rawOut = getContentResolver().openOutputStream(dstUri, "w")) {
            if (rawOut == null) return backupResult(false, "No se pudo abrir el archivo destino.");
            try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(rawOut))) {
                zipDirectoryRecursive(studioRoot, studioRoot, zos, includeKeys, buf, stats, totalBytes);
                zos.finish();
            }
            long kb = Math.max(1L, totalBytes[0] / 1024L);
            String note = stats[1] > 0
                ? String.format(Locale.US, " (%d video(s) >100 MB omitidos)", stats[1]) : "";
            String keyNote = includeKeys ? " · con claves" : " · sin claves de stream";
            Map<String, Object> res = backupResult(true,
                String.format(Locale.US, "Backup guardado: %d archivos (%d KB%s)%s.", stats[0], kb, keyNote, note));
            res.put("filesCount", stats[0]);
            res.put("sizeKb", kb);
            return res;
        } catch (Throwable t) {
            Log.e(TAG, "exportStudioBackup failed", t);
            return backupResult(false, "Error al exportar backup: " + t.getMessage());
        }
    }

    private void zipDirectoryRecursive(
            File root, File cur, ZipOutputStream zos, boolean includeKeys,
            byte[] buf, int[] stats, long[] totalBytes) throws Exception {
        File[] children = cur.listFiles();
        if (children == null) return;
        String rootPrefix = root.getCanonicalPath() + File.separator;
        for (File f : children) {
            String canon = f.getCanonicalPath();
            if (!canon.startsWith(rootPrefix)) continue;
            String rel = canon.substring(rootPrefix.length()).replace('\\', '/');
            if (shouldSkipBackupRelPath(rel, includeKeys)) continue;
            if (f.isDirectory()) {
                zipDirectoryRecursive(root, f, zos, includeKeys, buf, stats, totalBytes);
            } else if (f.isFile()) {
                if (f.length() > 100L * 1024L * 1024L) {
                    stats[1]++;
                    continue;
                }
                ZipEntry entry = new ZipEntry(rel);
                entry.setTime(f.lastModified());
                zos.putNextEntry(entry);
                try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        zos.write(buf, 0, n);
                        totalBytes[0] += n;
                    }
                }
                zos.closeEntry();
                stats[0]++;
            }
        }
    }

    private static void deleteRecursive(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] kids = target.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private Map<String, Object> importStudioBackupFromUri(Uri srcUri) {
        File filesDir = getFilesDir();
        File studioRoot = new File(filesDir, "obs-studio");
        File stageDir = new File(filesDir, "obs-studio.import_tmp_" + System.nanoTime());
        File backupDir = new File(filesDir, "obs-studio.import_bak_" + System.nanoTime());
        final int MAX_ENTRIES = 2000;
        final long MAX_BYTES = 512L * 1024L * 1024L;
        if (!stageDir.mkdirs()) {
            return backupResult(false, "No se pudo preparar la carpeta temporal de importación.");
        }
        boolean looksLikeObs = false;
        int entryCount = 0;
        int extracted = 0;
        long totalRead = 0;
        byte[] buf = new byte[32768];
        boolean swapped = false;
        try {
            // Single-pass validated extraction into isolated staging directory (atomic swap on success)
            String stageCanon = stageDir.getCanonicalPath() + File.separator;
            try (InputStream rawIn = getContentResolver().openInputStream(srcUri)) {
                if (rawIn == null) return backupResult(false, "No se pudo leer el archivo seleccionado.");
                try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(rawIn))) {
                    ZipEntry e;
                    while ((e = zis.getNextEntry()) != null) {
                        entryCount++;
                        if (entryCount > MAX_ENTRIES) {
                            return backupResult(false, "El archivo ZIP contiene demasiados elementos.");
                        }
                        String name = e.getName();
                        if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("..")) {
                            return backupResult(false, "Archivo ZIP inválido (ruta no segura detectada).");
                        }
                        File target = new File(stageDir, name);
                        if (!target.getCanonicalPath().startsWith(stageCanon)) {
                            return backupResult(false, "Archivo ZIP rechazado por seguridad de rutas.");
                        }
                        String norm = name.replace('\\', '/');
                        if (norm.startsWith("basic/") || norm.equals("global.ini")
                                || norm.equals("user.ini") || norm.equals("android-bugs.json")) {
                            looksLikeObs = true;
                        }
                        if (e.isDirectory()) {
                            target.mkdirs();
                        } else {
                            File parent = target.getParentFile();
                            if (parent != null && !parent.isDirectory()) parent.mkdirs();
                            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(target))) {
                                int n;
                                while ((n = zis.read(buf)) > 0) {
                                    totalRead += n;
                                    if (totalRead > MAX_BYTES) {
                                        return backupResult(false, "El archivo ZIP supera el tamaño máximo seguro (512 MB).");
                                    }
                                    out.write(buf, 0, n);
                                }
                            }
                            extracted++;
                        }
                        zis.closeEntry();
                    }
                }
            }
            if (!looksLikeObs || entryCount == 0 || extracted == 0) {
                return backupResult(false, "El ZIP seleccionado no es un backup válido de OBS Studio.");
            }
            // Atomic directory swap with automatic rollback if rename fails
            boolean hadExisting = studioRoot.exists();
            if (hadExisting && !studioRoot.renameTo(backupDir)) {
                return backupResult(false, "No se pudo respaldar la configuración actual antes de aplicar el backup.");
            }
            if (!stageDir.renameTo(studioRoot)) {
                if (hadExisting) backupDir.renameTo(studioRoot);
                return backupResult(false, "No se pudo aplicar el backup restaurado; se mantuvo la configuración anterior.");
            }
            swapped = true;
            Map<String, Object> res = backupResult(true,
                String.format(Locale.US, "Backup restaurado de forma atómica: %d archivos aplicados al estudio.", extracted));
            res.put("filesCount", extracted);
            return res;
        } catch (Throwable t) {
            Log.e(TAG, "importStudioBackup failed", t);
            return backupResult(false, "Error al importar backup: " + t.getMessage());
        } finally {
            deleteRecursive(stageDir);
            if (swapped) {
                deleteRecursive(backupDir);
            } else if (!studioRoot.exists() && backupDir.exists()) {
                backupDir.renameTo(studioRoot);
            }
        }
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
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        StudioIdle.interact();
        if (CaptureService.screenActive && ev != null) {
            android.view.View decor = getWindow() != null ? getWindow().getDecorView() : null;
            int w = decor != null ? decor.getWidth() : 0;
            int h = decor != null ? decor.getHeight() : 0;
            if (w > 0 && h > 0) {
                int act = ev.getActionMasked();
                boolean pressed = (act == android.view.MotionEvent.ACTION_DOWN || act == android.view.MotionEvent.ACTION_MOVE);
                if (pressed || act == android.view.MotionEvent.ACTION_UP || act == android.view.MotionEvent.ACTION_CANCEL) {
                    NativeBridge.setScreenTouchCursor(ev.getRawX() / w, ev.getRawY() / h, pressed);
                }
            }
        }
        return super.dispatchTouchEvent(ev);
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
        mMainHandler.removeCallbacks(stopProfiler);
        stopProfiler.run();
        if (mEngineReady) {
            try { NativeBridge.setScreenTouchCursor(-1.0f, -1.0f, false); } catch (Throwable ignored) {}
        }
        if (mEngineReady && !mSwitchingMode) {
            try {
                mEngineExec.execute(() -> {
                    if (mEngineReady) {
                        try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
        }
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
        if (automation!=null) automation.close();
        sForeground = false;
        mVuPushRunning = false;
        mVuEventSink = null;
        if (isFinishing() && !mSwitchingMode) {
            sEngineAlive = false;
            mLastHlsLanActive = false;
            WebRemoteServer.setHlsLanEnabled(this, false);
            ObsQuickTiles.updateLiveFlags(this, false, false, false);
        }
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
        final boolean shouldShutdownEngine = isFinishing() && !mSwitchingMode;
        mEngineExec.execute(() -> {
            if (shouldShutdownEngine) {
                shutdownDirectRuntimeLocked();
            } else {
                closeBond();
            }
            mDisplayExec.shutdown();
        });
        mEngineExec.shutdown();
        mAuxExec.shutdown();
        mMeterExec.shutdown();
        mImportExec.shutdown();
        mPcRemoteExec.shutdownNow();
        mPcShotExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent ev) {
        if (PtzControlManager.handleGenericMotionEvent(ev)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
        StudioIdle.interact();
        if (PtzControlManager.handleKeyEvent(ev)) {
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    private java.util.Set<String> ensureLocalFilterIds() {
        java.util.Set<String> cached = mLocalFilterIds;
        if (cached != null) return cached;
        java.util.Set<String> ids = new java.util.HashSet<>();
        if (mEngineReady) {
            try {
                java.util.concurrent.Future<String> fut = mEngineExec.submit(NativeBridge::flutterGetCatalog);
                String raw = fut.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
                ids = ObsPcRemoteClient.parseLocalFilterIds(raw);
                if (!ids.isEmpty()) mLocalFilterIds = ids;
            } catch (Throwable ignored) {}
        }
        return ids;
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
