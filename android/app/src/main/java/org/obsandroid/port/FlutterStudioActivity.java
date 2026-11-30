// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import androidx.annotation.NonNull;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.MethodChannel;
import io.flutter.view.TextureRegistry;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class FlutterStudioActivity extends FlutterActivity {
    private static final String TAG = "FlutterStudioActivity";
    private static final String CHANNEL = "org.obsandroid.port/studio";
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_UI_MODE = "ui_mode";

    private static volatile boolean sForeground = false;

    private final ExecutorService mBridgeExec = Executors.newSingleThreadExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private TextureRegistry.SurfaceTextureEntry mPreviewEntry;
    private Surface mPreviewSurface;
    private boolean mSwitchingToQt = false;

    public static boolean isForeground() {
        return sForeground;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        sForeground = true;
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackInvokedCallback() {
                    @Override
                    public void onBackInvoked() {
                        moveTaskToBack(true);
                    }
                });
        }
    }

    @Override
    public void configureFlutterEngine(@NonNull FlutterEngine flutterEngine) {
        super.configureFlutterEngine(flutterEngine);
        new MethodChannel(flutterEngine.getDartExecutor().getBinaryMessenger(), CHANNEL)
            .setMethodCallHandler((call, result) -> handleMethodCall(flutterEngine, call, result));
    }

    private void handleMethodCall(FlutterEngine engine, MethodCall call, MethodChannel.Result result) {
        switch (call.method) {
            case "getState":
                mBridgeExec.execute(() -> {
                    String json = "";
                    try {
                        json = NativeBridge.remoteGetState();
                    } catch (Throwable t) {
                        Log.w(TAG, "remoteGetState failed: " + t.getMessage());
                    }
                    final String out = json != null ? json : "";
                    mMainHandler.post(() -> result.success(out));
                });
                break;

            case "executeAction": {
                final String actionJson = call.argument("json");
                mBridgeExec.execute(() -> {
                    String resp = "{\"ok\":false}";
                    try {
                        if (actionJson != null) {
                            String r = NativeBridge.remoteExecuteAction(actionJson);
                            if (r != null && !r.isEmpty()) resp = r;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "remoteExecuteAction failed: " + t.getMessage());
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
                    mBridgeExec.execute(() -> {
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

            case "switchToQt":
                mSwitchingToQt = true;
                QtObsActivity.setUserChoseQtForSession(true);
                releasePreviewLocked();
                result.success(null);
                finish();
                break;

            case "getDefaultUiMode": {
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                result.success(prefs.getString(KEY_UI_MODE, "flutter"));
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

            case "hasQtFallback":
                result.success(true);
                break;

            default:
                result.notImplemented();
                break;
        }
    }

    private void releasePreviewLocked() {
        try {
            NativeBridge.detachFlutterPreview();
        } catch (Throwable ignored) {}
        if (mPreviewSurface != null) {
            try { mPreviewSurface.release(); } catch (Throwable ignored) {}
            mPreviewSurface = null;
        }
        if (mPreviewEntry != null) {
            try { mPreviewEntry.release(); } catch (Throwable ignored) {}
            mPreviewEntry = null;
        }
    }

    private void applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            @SuppressWarnings("deprecation")
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveMode();
    }

    @Override
    protected void onResume() {
        sForeground = true;
        mSwitchingToQt = false;
        super.onResume();
        FloatingSceneOverlay.onAppForegrounded(this);
        if (CaptureService.sessionBgActive) {
            try {
                startService(new Intent(this, CaptureService.class)
                    .setAction(CaptureService.SESSION_KEEPALIVE)
                    .putExtra("active", false));
            } catch (Throwable ignored) {}
        }
    }

    @Override
    protected void onPause() {
        try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
        super.onPause();
    }

    @Override
    protected void onStop() {
        sForeground = false;
        releasePreviewLocked();
        if (!mSwitchingToQt && !isFinishing()) {
            FloatingSceneOverlay.onAppBackgrounded(this);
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
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        sForeground = false;
        releasePreviewLocked();
        mBridgeExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        moveTaskToBack(true);
    }
}
