// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.system.Os;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import org.qtproject.qt.android.bindings.QtActivity;

public final class QtObsActivity extends QtActivity {
    private static final String PREFS_NAME = "obs_android_prefs";
    private static final String KEY_SAF_TREE_URI = "saf_export_tree_uri";
    private static final String KEY_UI_MODE = "ui_mode";
    private static volatile QtObsActivity sInstance;
    private static volatile Context sAppCtx;
    private static volatile boolean sUserChoseQtForSession = false;
    private static volatile boolean sAutoLaunchedFlutter = false;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(newBase);
        try { com.google.android.play.core.splitcompat.SplitCompat.installActivity(this); } catch (Throwable ignored) {}
    }

    static void setUserChoseQtForSession(boolean choseQt) {
        sUserChoseQtForSession = choseQt;
    }

    public static void openFlutterStudioFromNative() {
        QtObsActivity act = sInstance;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.runOnUiThread(act::openFlutterStudioUi);
    }

    public static void restartQtFromNative() {
        QtObsActivity act = sInstance;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.runOnUiThread(act::restartQtUi);
    }
    private AlertDialog mActiveTextDialog;
    private AlertDialog mActiveQrDialog;
    private long pendingDirReqId = 0;
    private String pendingCameraDevice = "default";
    private float pendingCameraZoom = 1.0f;
    private int pendingCameraExposure = 0;
    private int pendingScreenMaxDim = 1920;
    private String pendingMicDevice = "default";

    static QtObsActivity getActiveInstance() {
        return sInstance;
    }

    static Context getAppContext() {
        return sAppCtx;
    }

    void reapplyImmersiveMode() {
        applyImmersiveMode();
    }

    private void copyAssets(String path, File destination) throws Exception {
        String[] children = getAssets().list(path);
        if (children != null && children.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs()) {
                throw new IllegalStateException("Cannot create assets directory: " + destination);
            }
            for (String child : children) {
                copyAssets(path + "/" + child, new File(destination, child));
            }
        } else {
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            try (InputStream input = getAssets().open(path);
                 FileOutputStream output = new FileOutputStream(destination)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }
        }
    }

    private void prepareObsAssets() {
        ObsHost.prepareObsAssets(this);
    }

    public static String resolveContentUri(String uri) { return ObsHost.resolveContentUri(uri); }

    public static String enumerateDevices(int kind) {
        QtObsActivity activity = sInstance;
        if (activity == null) return "";
        if (kind == 0) return CameraController.listCameras(activity);
        if (kind == 1) return AudioCaptureController.listAudioInputs(activity);
        if (kind == 4) return UsbUvcController.listUvcDevices(activity);
        return "";
    }

    public static String getDefaultRecordingPath() {
        QtObsActivity activity = sInstance;
        if (activity == null) return "/storage/emulated/0/Movies/OBS Studio";
        try {
            File movies = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "OBS Studio");
            if ((movies.isDirectory() || movies.mkdirs()) && movies.canWrite()) {
                return movies.getAbsolutePath();
            }
            File dcim = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "OBS Studio");
            if ((dcim.isDirectory() || dcim.mkdirs()) && dcim.canWrite()) {
                return dcim.getAbsolutePath();
            }
            File[] mediaDirs = activity.getExternalMediaDirs();
            if (mediaDirs != null && mediaDirs.length > 0 && mediaDirs[0] != null) {
                File recDir = new File(mediaDirs[0], "OBS Studio");
                if (recDir.isDirectory() || recDir.mkdirs()) {
                    return recDir.getAbsolutePath();
                }
            }
            File extMovies = activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            if (extMovies != null && (extMovies.isDirectory() || extMovies.mkdirs())) {
                return extMovies.getAbsolutePath();
            }
        } catch (Throwable t) {
            Log.w("QtObsActivity", "getDefaultRecordingPath fallback", t);
        }
        return activity.getFilesDir().getAbsolutePath();
    }

    public static String listLocalNetworkAddresses(int port, int latencyMs) {
        StringBuilder sb = new StringBuilder();
        java.util.LinkedHashMap<String, String> found = new java.util.LinkedHashMap<>();
        int safePort = Math.max(1024, Math.min(65535, port));
        int safeLatUs = Math.max(20, Math.min(4000, latencyMs)) * 1000;
        try {
            java.util.Enumeration<java.net.NetworkInterface> nics = java.net.NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                try {
                    if (!nic.isUp() || nic.isLoopback()) continue;
                    String name = nic.getName() != null ? nic.getName().toLowerCase(Locale.ROOT) : "";
                    String label = "Red";
                    if (name.startsWith("wlan") || name.startsWith("wifi")) label = "Wi-Fi";
                    else if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap")) label = "Hotspot";
                    else if (name.startsWith("rndis") || name.startsWith("ncm") || name.startsWith("usb") || name.startsWith("eth")) label = "USB/Ethernet";
                    else if (name.startsWith("tun") || name.startsWith("wg") || name.startsWith("tailscale") || name.startsWith("zt")) label = "VPN";
                    else if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") || name.startsWith("wwan")) label = "Datos móviles";
                    else continue;

                    java.util.Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                    while (addrs != null && addrs.hasMoreElements()) {
                        java.net.InetAddress a = addrs.nextElement();
                        if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress() && !a.isAnyLocalAddress()) {
                            String ip = a.getHostAddress();
                            if (ip != null && !ip.isEmpty() && !found.containsKey(ip)) {
                                found.put(ip, label);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        try {
            QtObsActivity act = sInstance;
            if (act != null) {
                ConnectivityManager cm = act.getSystemService(ConnectivityManager.class);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    if (active != null) {
                        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                        LinkProperties lp = cm.getLinkProperties(active);
                        if (caps != null && lp != null) {
                            String label = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                                : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "Datos móviles"
                                : caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ? "VPN"
                                : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "Ethernet/USB" : "Red";
                            for (LinkAddress la : lp.getLinkAddresses()) {
                                java.net.InetAddress a = la.getAddress();
                                if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                                    String ip = a.getHostAddress();
                                    if (ip != null && !ip.isEmpty() && !found.containsKey(ip)) found.put(ip, label);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        for (java.util.Map.Entry<String, String> e : found.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getValue()).append(": srt://").append(e.getKey()).append(':')
              .append(safePort).append("?mode=caller&latency=").append(safeLatUs);
        }
        return sb.toString();
    }

    public static String installPlugin(String sourcePath) {
        QtObsActivity activity = sInstance;
        if (activity == null) return "ERR\tActividad de Android no disponible.";
        return PluginInstaller.installFromPath(activity, sourcePath);
    }

    public static String listNdiMdnsSources() {
        Context ctx = sAppCtx != null ? sAppCtx : sInstance;
        if (ctx != null) NdiDiscoveryManager.startDiscovery(ctx);
        return NdiDiscoveryManager.listMdnsSources();
    }

    public static String listOmtMdnsSources() {
        Context ctx = sAppCtx != null ? sAppCtx : sInstance;
        if (ctx != null) NdiDiscoveryManager.startDiscovery(ctx);
        return NdiDiscoveryManager.listOmtMdnsSources();
    }

    public static void setBroadcastKeepalive(boolean active) {
        if (active) StudioIdle.outputStarting();
        Context ctx = sAppCtx != null ? sAppCtx : sInstance;
        if (ctx == null) return;
        if (!active && !CaptureService.isCapturing()) return;
        try {
            Intent i = new Intent(ctx, CaptureService.class)
                .setAction(CaptureService.STREAM_KEEPALIVE)
                .putExtra("active", active);
            if (active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w("QtObsActivity", "setBroadcastKeepalive error: " + t.getMessage());
        }
    }

    // Runs from Qt. Native deliveries are already gated; UI cleanup must not block Qt.
    public static void onNativeShutdown() {
        Context ctx = sAppCtx;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            FloatingSceneOverlay.hide();
            ThermalController.stop();
            ExternalDisplayManager.stop(sInstance);
            VtuberSourceManager.destroyAll();
            BrowserSourceManager.destroyAll();
            LiveGraphicsManager.destroyAll();
            PtzControlManager.shutdown();
            NativeChatManager.destroyAll();
            CustomBrowserDockManager.destroyAll();
            CustomBrowserDockManager.shutdownForQtExit();
            FaceTrackerManager.stopBackgroundFrontCamera();
            FaceTrackerManager.stopVmcReceiver();
            NdiDiscoveryManager.stopDiscovery();
            WebRemoteServer.stop();
            if (ctx != null) ctx.stopService(new Intent(ctx, CaptureService.class));
        });
    }

    public static String getVideoCodecConfigJson(String request) { return CodecSelector.videoConfig(request); }

    public static String getDeviceHardwareProfileJson() {
        Context ctx = sAppCtx != null ? sAppCtx : sInstance;
        return DeviceHardwareProfiler.collectJson(ctx);
    }

    public static String getDeviceHealthJson() { return ObsHost.getDeviceHealthJson(); }

    public static String getBuildIdentity() { return "OBS Android " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")"; }

    public static void requestScreenCapture() { ScreenCaptureController.request(sInstance); }

    public static void requestScreenCaptureFromSource(boolean audio, int maxDimension) {
        ScreenCaptureController.requestFromSource(sInstance, audio, maxDimension);
    }

    public static void requestScreenCaptureFromSourceMode(boolean audio, int maxDimension, int mode) {
        ScreenCaptureController.requestFromSource(sInstance, audio, maxDimension, mode);
    }

    public static void stopScreenCaptureFromSource() {
        ScreenCaptureController.stop(sAppCtx != null ? sAppCtx : sInstance);
    }

    public static String getScreenCaptureStatus() {
        return ScreenCaptureController.statusDescription();
    }

    public static String getMicrophoneStatus(String spec) {
        return AudioCaptureController.statusDescription(spec);
    }

    public static void requestPlaybackCaptureFromSource(String spec) {
        ScreenCaptureController.requestPlaybackFromSource(sInstance, spec);
    }

    public static String getPlaybackAudioStatus() {
        return ScreenCaptureController.playbackStatusDescription(sAppCtx != null ? sAppCtx : sInstance);
    }

    public static void pickNdiLibrary() { ObsHost.pickNdiLibrary(); }

    public static void openWebRemoteQr() {
        QtObsActivity activity = sInstance;
        if (activity != null) WebRemoteServer.showQrDialog(activity);
    }

    public static void openGraphicsPanel() {
        LiveGraphicsManager.openControlPanel("scoreboard");
    }

    public static void toggleFloatingOverlay() {
        QtObsActivity activity = sInstance;
        if (activity != null) FloatingSceneOverlay.toggleFromTools(activity);
    }

    public static void openFloatingChat() {
        QtObsActivity activity = sInstance;
        if (activity != null) FloatingChatOverlay.openConfig(activity);
    }

    public static void openPictureInPicture(int mode) {
        ObsHost.openPictureInPicture(mode);
    }

    public static void vtuberCreateOrUpdate(long id, String configJson, int width, int height, int fps) {
        VtuberSourceManager.createOrUpdate(id, configJson, width, height, fps);
    }

    public static void vtuberSetVisible(long id, boolean visible) { VtuberSourceManager.setVisible(id, visible); }

    public static void vtuberDestroy(long id) {
        VtuberSourceManager.destroy(id);
    }

    public static void vtuberDestroyAll() {
        VtuberSourceManager.destroyAll();
    }

    public static void vtuberTriggerGesture(String gestureId, int durationMs) {
        VtuberSourceManager.triggerQuickGesture(gestureId, durationMs);
    }

    public static void vtuberTriggerLive2dExpr(String exprKey, boolean active) {
        VtuberSourceManager.triggerLive2dExpression(exprKey, active);
    }

    public static void pickLive2dCubismCore() {
        QtObsActivity activity = sInstance;
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                activity.startActivityForResult(intent, 207);
            } catch (Exception e) {
                Log.e("QtObsActivity", "pickLive2dCubismCore failed", e);
            }
        });
    }

    public static void pickDirectory(long requestId, String title, String initialPath) {
        QtObsActivity activity = sInstance;
        if (activity == null) {
            NativeBridge.onDirectoryPicked(requestId, "");
            return;
        }
        activity.runOnUiThread(() -> activity.startDirectoryPickerFlow(requestId, title));
    }

    private void startDirectoryPickerFlow(long requestId, String title) {
        pendingDirReqId = requestId;
        launchDocumentTreePicker();
    }

    private void launchDocumentTreePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            startActivityForResult(intent, 204);
        } catch (Exception e) {
            Log.e("QtObsActivity", "ACTION_OPEN_DOCUMENT_TREE failed", e);
            long id = pendingDirReqId;
            pendingDirReqId = 0;
            if (id != 0) NativeBridge.onDirectoryPicked(id, "");
        }
    }

    private static String translateTreeUriToPosix(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId == null || docId.isEmpty()) return null;
            int colon = docId.indexOf(':');
            String volume = colon >= 0 ? docId.substring(0, colon) : docId;
            String rel = colon >= 0 ? docId.substring(colon + 1) : "";
            String base;
            if ("primary".equalsIgnoreCase(volume)) {
                base = Environment.getExternalStorageDirectory().getAbsolutePath();
            } else if ("home".equalsIgnoreCase(volume)) {
                base = new File(Environment.getExternalStorageDirectory(), "Documents").getAbsolutePath();
            } else {
                base = "/storage/" + volume;
            }
            if (rel.isEmpty()) return base;
            return base + "/" + rel;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isPosixDirWritable(String path) {
        if (path == null || path.isEmpty()) return false;
        File dir = new File(path);
        if (!dir.isDirectory() && !dir.mkdirs()) return false;
        File probe = new File(dir, ".obs_write_probe_" + System.currentTimeMillis());
        try {
            if (probe.createNewFile()) {
                probe.delete();
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static File getSafStagingDir(Context ctx) {
        if (ctx == null) return null;
        File baseExt = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        File staging = new File(baseExt != null ? baseExt : ctx.getFilesDir(), "saf-staging");
        if (!staging.isDirectory()) staging.mkdirs();
        return staging;
    }

    private File getSafStagingDir() {
        return getSafStagingDir(this);
    }

    public static int openRecordingFd(String path) { return ObsHost.openRecordingFd(path); }

    public static void onRecordingFinished(String filePath) { ObsHost.onRecordingFinished(filePath); }

    public static void onNativeCaptureConfigured(int kind, boolean enabled, String deviceId, float zoom, int exposure) {
        QtObsActivity activity = sInstance;
        if (activity == null) return;
        activity.runOnUiThread(() -> activity.handleCaptureRequest(kind, enabled, deviceId, zoom, exposure));
    }

    public static void onNativeCaptureRequested(int kind, boolean enabled, boolean frontCamera) {
        onNativeCaptureConfigured(kind, enabled, frontCamera ? "front" : "default", 1.0f, 0);
    }

    public static void openNativeTextInput(long requestId, String title, String initialText, boolean isPassword) {
        QtObsActivity activity = sInstance;
        if (activity == null) {
            NativeBridge.onNativeTextInputResult(requestId, false, "");
            return;
        }
        activity.runOnUiThread(() -> activity.showNativeTextDialog(requestId, title, initialText, isPassword));
    }

    private void showNativeTextDialog(long requestId, String title, String initialText, boolean isPassword) {
        if (mActiveTextDialog != null && mActiveTextDialog.isShowing()) {
            mActiveTextDialog.dismiss();
            mActiveTextDialog = null;
        }
        final boolean[] completed = new boolean[]{false};
        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * density);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, Math.round(8 * density), pad, Math.round(4 * density));

        boolean multiline = false;
        String displayTitle = title;
        if (displayTitle != null && displayTitle.startsWith("__ML__")) {
            multiline = true;
            displayTitle = displayTitle.substring(6);
        }

        EditText edit = new EditText(this);
        if (multiline) {
            edit.setSingleLine(false);
            edit.setMinLines(3);
            edit.setMaxLines(8);
            edit.setGravity(Gravity.TOP | Gravity.START);
            edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            edit.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        } else {
            edit.setSingleLine(true);
            edit.setInputType(isPassword
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
            edit.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        }
        String safeInit = initialText != null ? initialText : "";
        edit.setText(safeInit);
        edit.setSelection(safeInit.length());
        container.addView(edit, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsParams.topMargin = Math.round(8 * density);

        Button pasteBtn = new Button(this);
        pasteBtn.setText("Pegar");
        pasteBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence pasted = clip.getItemAt(0).coerceToText(this);
                    if (pasted != null) {
                        int start = Math.max(0, edit.getSelectionStart());
                        int end = Math.max(0, edit.getSelectionEnd());
                        if (start == 0 && end == 0 && edit.length() > 0) {
                            edit.setText(pasted.toString());
                            edit.setSelection(edit.length());
                        } else {
                            int lo = Math.min(start, end);
                            int hi = Math.max(start, end);
                            edit.getText().replace(lo, hi, pasted.toString());
                        }
                    }
                }
            }
        });

        Button clearBtn = new Button(this);
        clearBtn.setText("Borrar todo");
        clearBtn.setOnClickListener(v -> {
            edit.setText("");
            edit.requestFocus();
        });

        actions.addView(clearBtn);
        actions.addView(pasteBtn);
        container.addView(actions, actionsParams);

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle((displayTitle != null && !displayTitle.isEmpty()) ? displayTitle : "Editar texto")
            .setView(container)
            .setPositiveButton("Aceptar", (d, w) -> {
                if (!completed[0]) {
                    completed[0] = true;
                    NativeBridge.onNativeTextInputResult(requestId, true, edit.getText().toString());
                }
            })
            .setNegativeButton("Cancelar", (d, w) -> {
                if (!completed[0]) {
                    completed[0] = true;
                    NativeBridge.onNativeTextInputResult(requestId, false, "");
                }
            })
            .create();

        dialog.setOnCancelListener(d -> {
            if (!completed[0]) {
                completed[0] = true;
                NativeBridge.onNativeTextInputResult(requestId, false, "");
            }
        });
        dialog.setOnDismissListener(d -> {
            if (!completed[0]) {
                completed[0] = true;
                NativeBridge.onNativeTextInputResult(requestId, false, "");
            }
            if (mActiveTextDialog == dialog) mActiveTextDialog = null;
            applyImmersiveMode();
        });
        if (!multiline) {
            edit.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    if (!completed[0]) {
                        completed[0] = true;
                        NativeBridge.onNativeTextInputResult(requestId, true, edit.getText().toString());
                    }
                    dialog.dismiss();
                    return true;
                }
                return false;
            });
        }

        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        mActiveTextDialog = dialog;
        dialog.show();
        edit.requestFocus();
        edit.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
        }, 100);
    }

    private void handleCaptureRequest(int kind, boolean enabled, String deviceId, float zoom, int exposure) {
        try {
            if (kind == 0) {
                pendingCameraDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "default";
                pendingCameraZoom = zoom;
                pendingCameraExposure = exposure;
                if (!enabled && !CaptureService.isCapturing()) return;
                if (enabled && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, 200);
                    return;
                }
                Intent camIntent = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.CAMERA_CONFIG)
                    .putExtra("enabled", enabled)
                    .putExtra("deviceId", pendingCameraDevice)
                    .putExtra("zoom", zoom)
                    .putExtra("exposure", exposure);
                if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try { startForegroundService(camIntent); } catch (Throwable ignored) { startService(camIntent); }
                } else {
                    startService(camIntent);
                }
            } else if (kind == 1) {
                pendingMicDevice = (deviceId != null && !deviceId.isEmpty()) ? deviceId : "default";
                if (!enabled && !CaptureService.isCapturing()) return;
                if (enabled && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 201);
                    return;
                }
                if (enabled && Build.VERSION.SDK_INT >= 31
                        && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                        && AudioCaptureController.needsBluetoothPermission(this, pendingMicDevice)) {
                    requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 202);
                    return;
                }
                Intent micIntent = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.MIC_CONFIG)
                    .putExtra("enabled", enabled)
                    .putExtra("deviceId", pendingMicDevice)
                    .putExtra("forceReconnect", exposure == 1);
                if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try { startForegroundService(micIntent); } catch (Throwable ignored) { startService(micIntent); }
                } else {
                    startService(micIntent);
                }
            } else if (kind == 2 || kind == 3) {
                if (kind == 2 && deviceId != null && !deviceId.isEmpty()) {
                    try {
                        int parsed = Integer.parseInt(deviceId);
                        if (parsed >= 720 && parsed <= 2560) pendingScreenMaxDim = parsed;
                    } catch (NumberFormatException ignored) {}
                }
                ScreenCaptureController.configure(this, kind, enabled, exposure, pendingScreenMaxDim,
                    kind == 3 ? deviceId : null);
            } else if (kind == 4) {
                if (!enabled && !CaptureService.isCapturing()) return;
                Intent uvcIntent = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.UVC_CONFIG)
                    .putExtra("enabled", enabled)
                    .putExtra("deviceId", deviceId != null ? deviceId : "default")
                    .putExtra("forceReconnect", exposure == 1);
                CaptureService.startAction(this, uvcIntent, enabled);
            }
        } catch (Exception e) {
            Log.e("QtObsActivity", "handleCaptureRequest failed", e);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == ScreenCaptureController.REQUEST_CODE_RECORD_AUDIO) {
            ScreenCaptureController.onRecordAudioPermissionResult(this, granted);
            return;
        }
        if (!granted) {
            return;
        }
        if (requestCode == 200) {
            CaptureService.startAction(this, new Intent(this, CaptureService.class)
                .setAction(CaptureService.CAMERA_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", pendingCameraDevice)
                .putExtra("zoom", pendingCameraZoom)
                .putExtra("exposure", pendingCameraExposure), true);
        } else if (requestCode == 201 || requestCode == 202) {
            CaptureService.startAction(this, new Intent(this, CaptureService.class)
                .setAction(CaptureService.MIC_CONFIG)
                .putExtra("enabled", true)
                .putExtra("deviceId", pendingMicDevice), true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == ScreenCaptureController.REQUEST_CODE) {
            ScreenCaptureController.complete(this, resultCode, data);
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 205) {
            if (pendingDirReqId != 0) {
                launchDocumentTreePicker();
            }
        } else if (requestCode == 204) {
            long reqId = pendingDirReqId;
            pendingDirReqId = 0;
            String chosenPath = "";
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(
                        treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Throwable ignored) {}
                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                String posix = translateTreeUriToPosix(treeUri);
                if (posix != null && isPosixDirWritable(posix)) {
                    prefs.edit().remove(KEY_SAF_TREE_URI).apply();
                    chosenPath = posix;
                    Log.i("QtObsActivity", "Direct recording directory selected: " + chosenPath);
                } else {
                    prefs.edit().putString(KEY_SAF_TREE_URI, treeUri.toString()).apply();
                    chosenPath = getSafStagingDir().getAbsolutePath();
                    Log.i("QtObsActivity", "SAF export tree selected: " + treeUri + " (staging=" + chosenPath + ")");
                    Toast.makeText(
                        this,
                        "Carpeta seleccionada (las grabaciones se exportarán automáticamente al detenerse)",
                        Toast.LENGTH_LONG).show();
                }
            }
            if (reqId != 0) {
                NativeBridge.onDirectoryPicked(reqId, chosenPath);
            }
        } else if (requestCode == 206 || requestCode == 416 || requestCode == 418) {
            ObsHost.handleActivityResult(this, requestCode, resultCode, data);
        } else if (requestCode == 207 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri pickedUri = data.getData();
            new Thread(() -> {
                String localPath = resolveContentUri(pickedUri.toString());
                String res = VtuberSourceManager.installCubismCore(this, localPath);
                String[] parts = res.split("\t", 2);
                final String msg = (parts.length >= 1 && "OK".equals(parts[0]))
                    ? "live2dcubismcore.min.js instalado correctamente. Vuelve a seleccionar tu modelo Live2D (.zip / .model3.json)."
                    : ("No se pudo instalar Live2D Cubism Core: " + (parts.length >= 2 ? parts[1] : ""));
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Live2D Cubism Core")
                            .setMessage(msg)
                            .setPositiveButton("Aceptar", null)
                            .show();
                    }
                });
            }, "obs-l2d-core").start();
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
    public void onCreate(Bundle savedInstanceState) {
        sInstance = this;
        ObsHost.setActiveActivity(this);
        ObsLanguage.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (lp != null && lp.preferredRefreshRate != 60.0f) {
                lp.preferredRefreshRate = 60.0f;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable ignored) {}
        prepareObsAssets();
        File files = getFilesDir();
        File data = new File(files, "obs-data");
        File frontendData = new File(data, "obs-studio");
        String libs = getApplicationInfo().nativeLibraryDir;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int maxDim = Math.max(dm.widthPixels, dm.heightPixels);
        int minDim = Math.min(dm.widthPixels, dm.heightPixels);
        float targetDpr = Math.min(maxDim / 1280.0f, minDim / 600.0f);
        targetDpr = Math.max(1.0f, Math.min(targetDpr, dm.density));
        float qtScaleFactor = dm.density > 0.0f ? (targetDpr / dm.density) : 1.0f;
        try {
            Os.setenv("HOME", files.getAbsolutePath(), true);
            Os.setenv("OBS_DATA_PATH", frontendData.getAbsolutePath() + "/", true);
            Os.setenv("OBS_ANDROID_FILES_PATH", files.getAbsolutePath(), true);
            File omtStorage = new File(files, "omt");
            if (new File(getApplicationInfo().nativeLibraryDir, "libomtplugin.so").isFile()
                    && (omtStorage.isDirectory() || omtStorage.mkdirs())) {
                Os.setenv("OMT_STORAGE_PATH", omtStorage.getAbsolutePath(), true);
            }
            Os.setenv("OBS_ANDROID_DATA_PATH", data.getAbsolutePath(), true);
            Os.setenv("OBS_ANDROID_LIBRARIES_PATH", libs, true);
            Os.setenv("OBS_ANDROID_UI_HANDOFF",
                getIntent().getBooleanExtra(ModeSwitchActivity.EXTRA_UI_HANDOFF, false) ? "1" : "0", true);
            Os.setenv("QT_QPA_PLATFORM", "android", true);
            Os.setenv("QT_BLOCK_EVENT_LOOPS_WHEN_SUSPENDED", "0", true);
            Os.setenv("QT_SCALE_FACTOR", String.format(Locale.US, "%.3f", qtScaleFactor), true);
        } catch (Exception e) {
            Log.e("QtObsActivity", "setenv failed", e);
        }
        ObsApplication.ensureNativePreloaded();
        CaptureService.resetForNewSession();
        NativeBridge.ensureVlcLoaded();
        NativeBridge.reopenSession();
        NativeBridge.configurePaths(files.getAbsolutePath(), data.getAbsolutePath(), libs);
        NativeBridge.registerCaptureHost(QtObsActivity.class);
        NativeBridge.registerActivityHost(QtObsActivity.class);
        NativeBridge.registerBrowserHost(BrowserSourceManager.class);
        NativeBridge.registerChatHost(NativeChatManager.class);
        NativeBridge.registerBrowserDockHost(CustomBrowserDockManager.class);
        ThermalController.start(this);
        NativeBridge.registerNdiHost(QtObsActivity.class);
        NativeBridge.registerPtpHost(UsbPtpController.class);
        NativeBridge.registerVtuberHost(QtObsActivity.class);
        NativeBridge.registerGraphicsHost(LiveGraphicsManager.class);
        NativeBridge.registerBgSegmenterHost(BgSegmenterManager.class);
        sAppCtx = getApplicationContext();
        LiveGraphicsManager.init(this);
        PtzControlManager.init(this);
        DeviceDiagnostics.applyReplayBudgetForDevice(this);
        NdiDiscoveryManager.initContext(this);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            PluginInstaller.syncExternalDropInPlugins(this);
            NdiDiscoveryManager.syncExternalDropInNdiLib(this);
        }
        // NdiDiscoveryManager and WebRemoteServer start lazily on first use (NDI / Web Remote QR / VTuber WebGL)
        super.onCreate(savedInstanceState);
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackInvokedCallback() {
                    @Override
                    public void onBackInvoked() {
                        if (!NativeBridge.handleAndroidBack()) {
                            moveTaskToBack(true);
                        }
                    }
                });
        }
    }

    public void openFlutterStudioUi() {
        switchToMobileMode("flutter");
    }

    public void restartQtUi() {
        if (!ObsHost.reserveUiSwitch()) {
            Toast.makeText(this, ObsLanguage.t(this,
                "Esperá a que terminen las grabaciones o exportaciones antes de reiniciar OBS.",
                "Aguarde a conclusão das gravações ou exportações antes de reiniciar o OBS.",
                "Wait for recordings or exports to finish before restarting OBS."), Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(() -> {
            boolean ready = false;
            try { ready = NativeBridge.beginUiSwitch(); }
            catch (Throwable error) { Log.e("QtObsActivity", "Qt restart preflight failed", error); }
            if (!ready) {
                ObsHost.cancelUiSwitch();
                runOnUiThread(() -> Toast.makeText(this, ObsLanguage.t(this,
                    "Detené las salidas activas antes de reiniciar OBS.",
                    "Interrompa as saídas ativas antes de reiniciar o OBS.",
                    "Stop active outputs before restarting OBS."), Toast.LENGTH_LONG).show());
                return;
            }
            runOnUiThread(() -> completeProcessSwitch("qt"));
        }, "obs-qt-restart").start();
    }

    private void switchToMobileMode(String targetMode) {
        if (!ObsHost.reserveUiSwitch()) {
            Toast.makeText(this, ObsLanguage.t(this,
                "Esperá a que terminen las grabaciones o exportaciones antes de cambiar de interfaz.",
                "Aguarde a conclusão das gravações ou exportações antes de mudar a interface.",
                "Wait for recordings or exports to finish before switching interfaces."), Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(() -> {
            boolean ready = false;
            try { ready = NativeBridge.beginUiSwitch(); }
            catch (Throwable error) { Log.e("QtObsActivity", "UI switch preflight failed", error); }
            if (!ready) {
                ObsHost.cancelUiSwitch();
                runOnUiThread(() -> Toast.makeText(this, ObsLanguage.t(this,
                    "Detené las salidas y esperá las operaciones pendientes antes de cambiar de interfaz.",
                    "Interrompa as saídas e aguarde as operações pendentes antes de mudar a interface.",
                    "Stop active outputs and wait for pending operations before switching interfaces."), Toast.LENGTH_LONG).show());
                return;
            }
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(KEY_UI_MODE, targetMode).commit();
            runOnUiThread(() -> completeProcessSwitch(targetMode));
        }, "obs-ui-switch").start();
    }

    void applyGraphicsDriverAndRestart(String driverChoice) {
        if (!ObsHost.reserveUiSwitch()) {
            Toast.makeText(this, ObsLanguage.t(this,
                "Esperá a que terminen las grabaciones o exportaciones antes de cambiar el controlador gráfico.",
                "Aguarde a conclusão das gravações ou exportações antes de alterar o driver gráfico.",
                "Wait for recordings or exports to finish before changing the graphics driver."), Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(() -> {
            boolean ready = false;
            try { ready = NativeBridge.beginUiSwitch(); }
            catch (Throwable error) { Log.e("QtObsActivity", "Driver restart preflight failed", error); }
            if (!ready) {
                ObsHost.cancelUiSwitch();
                runOnUiThread(() -> Toast.makeText(this, ObsLanguage.t(this,
                    "Detené las salidas y esperá las operaciones pendientes antes de cambiar el controlador gráfico.",
                    "Interrompa as saídas e aguarde as operações pendentes antes de alterar o driver gráfico.",
                    "Stop active outputs and wait for pending operations before changing the graphics driver."), Toast.LENGTH_LONG).show());
                return;
            }
            String previousChoice = GraphicsDriverSelector.currentChoice(getApplicationContext());
            String applyError = previousChoice == null ? ObsLanguage.t(this,
                    "No se pudo leer el controlador anterior.",
                    "Não foi possível ler o driver anterior.",
                    "Could not read the previous driver.")
                : GraphicsDriverSelector.applyChoice(getApplicationContext(), driverChoice);
            if (applyError == null) {
                applyError = GraphicsDiagnostics.validateBlocking(getApplicationContext(), driverChoice);
                if (applyError != null) {
                    String rollback = GraphicsDriverSelector.applyChoice(getApplicationContext(), previousChoice);
                    if (rollback != null) applyError += " " + ObsLanguage.t(this,
                        "No se pudo restaurar la selección anterior: ",
                        "Não foi possível restaurar a seleção anterior: ",
                        "Could not restore the previous selection: ") + rollback;
                }
            }
            final String applyFailure = applyError;
            if (applyFailure != null) {
                NativeBridge.reopenSession();
                ObsHost.cancelUiSwitch();
                Log.e("QtObsActivity", "Graphics driver preflight failed: " + applyFailure);
                runOnUiThread(() -> Toast.makeText(this, applyFailure, Toast.LENGTH_LONG).show());
                return;
            }
            runOnUiThread(() -> completeProcessSwitch("qt"));
        }, "obs-driver-restart").start();
    }

    private void completeProcessSwitch(String targetMode) {
        try {
            LiveGraphicsManager.saveState();
            NativeBridge.quiesceCallbacks();
            CaptureService.prepareForNativeShutdown();
            FloatingSceneOverlay.hide();
            FloatingChatOverlay.hide();
            WebRemoteServer.stop();
            FaceTrackerManager.stopVmcReceiver();
            FaceTrackerManager.stopBackgroundFrontCamera();
            VtuberSourceManager.destroyAll();
            LiveGraphicsManager.destroyAll();
            PtzControlManager.shutdown();
            NdiDiscoveryManager.stopDiscovery();
            BrowserSourceManager.destroyAll();
            NativeChatManager.destroyAll();
            CustomBrowserDockManager.destroyAll();
            CustomBrowserDockManager.shutdownForQtExit();
            ExternalDisplayManager.stop(this);
            ThermalController.stop();
            stopService(new Intent(this, CaptureService.class));
            NativeBridge.prepareUiSwitch();
            ObsHost.switchUiProcess(this, targetMode);
        } catch (Throwable t) {
            ObsHost.cancelUiSwitch();
            Log.e("QtObsActivity", "Failed to restart into " + targetMode, t);
            Toast.makeText(this, ObsLanguage.t(this,
                "No se pudo reiniciar OBS: ",
                "Não foi possível reiniciar o OBS: ",
                "Could not restart OBS: ") + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!NativeBridge.handleAndroidBack()) {
            moveTaskToBack(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        try { NativeBridge.setAppForeground(true); } catch (Throwable ignored) {}
        StudioIdle.visible(true);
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
    protected void onPause() {
        try { NativeBridge.setScreenTouchCursor(-1.0f, -1.0f, false); } catch (Throwable ignored) {}
        try { NativeBridge.setAppForeground(false); } catch (Throwable ignored) {}
        StudioIdle.visible(false);
        CustomBrowserDockManager.onActivityPaused(true);
        try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
        LiveGraphicsManager.saveState();
        // Promote SPECIAL_USE keepalive in onPause() while the Activity still holds foreground/TOP state
        // on Android 14-17, avoiding ForegroundServiceStartNotAllowedException in onStop().
        if (!isFinishing() && !FlutterStudioActivity.isForeground()
                && !CaptureService.hasHardwareOrBroadcastForeground()) {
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
                Log.w("QtObsActivity", "Background session keepalive skipped: " + t.getMessage());
            }
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
        LiveGraphicsManager.saveState();
        if (!isFinishing() && !FlutterStudioActivity.isForeground()) {
            FloatingSceneOverlay.onAppBackgrounded(this);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        boolean finishing = isFinishing();
        try { NativeBridge.saveAllState(); } catch (Throwable ignored) {}
        LiveGraphicsManager.saveState();
        if (mActiveTextDialog != null && mActiveTextDialog.isShowing()) {
            mActiveTextDialog.dismiss();
            mActiveTextDialog = null;
        }
        if (mActiveQrDialog != null && mActiveQrDialog.isShowing()) {
            mActiveQrDialog.dismiss();
            mActiveQrDialog = null;
        }
        if (finishing) {
            NativeBridge.quiesceCallbacks();
            CaptureService.prepareForNativeShutdown();
            FloatingSceneOverlay.hide();
            WebRemoteServer.stop();
            FaceTrackerManager.stopVmcReceiver();
            FaceTrackerManager.stopBackgroundFrontCamera();
            VtuberSourceManager.destroyAll();
            LiveGraphicsManager.destroyAll();
            PtzControlManager.shutdown();
            NdiDiscoveryManager.stopDiscovery();
            BrowserSourceManager.destroyAll();
            NativeChatManager.destroyAll();
            CustomBrowserDockManager.destroyAll();
            CustomBrowserDockManager.shutdownForQtExit();
            ExternalDisplayManager.stop(this);
            ThermalController.stop();
        }
        ObsHost.clearIfMatches(this);
        if (sInstance == this) sInstance = null;
        super.onDestroy();
        if (finishing) {
            stopService(new Intent(this, CaptureService.class));
        }
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent ev) {
        if (PtzControlManager.handleGenericMotionEvent(ev)) {
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        StudioIdle.interact();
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
                    try { NativeBridge.setScreenTouchCursor(ev.getRawX() / w, ev.getRawY() / h, pressed); } catch (Throwable ignored) {}
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent ev) {
        StudioIdle.interact();
        if (PtzControlManager.handleKeyEvent(ev)) {
            return true;
        }
        return super.dispatchKeyEvent(ev);
    }

    public static String ptzGetStateJson() {
        return PtzControlManager.getStateJson();
    }

    public static String ptzExecuteJson(String json) {
        return PtzControlManager.executeActionJson(json);
    }

    public static void showQrDialog(String title, String subtitle, String url) {
        QtObsActivity act = sInstance;
        if (act == null || act.isFinishing() || url == null || url.isEmpty()) return;
        act.runOnUiThread(() -> {
            try {
                android.widget.ScrollView scroll = new android.widget.ScrollView(act);
                LinearLayout box = new LinearLayout(act);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setGravity(Gravity.CENTER_HORIZONTAL);
                float density = act.getResources().getDisplayMetrics().density;
                int pad = Math.round(14 * density);
                box.setPadding(pad, pad, pad, pad);
                scroll.addView(box);

                if (subtitle != null && !subtitle.isEmpty()) {
                    android.widget.TextView sub = new android.widget.TextView(act);
                    sub.setText(subtitle);
                    sub.setGravity(Gravity.CENTER);
                    sub.setPadding(0, 0, 0, pad / 2);
                    box.addView(sub);
                }

                android.graphics.Bitmap qr = QrCodeGenerator.generateBitmap(url, 560);
                if (qr != null) {
                    android.widget.ImageView iv = new android.widget.ImageView(act);
                    iv.setBackgroundColor(android.graphics.Color.WHITE);
                    iv.setContentDescription(ObsLanguage.t(act,
                        "Código QR de invitación", "QR Code de convite", "Invitation QR code"));
                    iv.setImageBitmap(qr);
                    int sz = Math.round(200 * density);
                    box.addView(iv, new LinearLayout.LayoutParams(sz, sz));
                }

                android.widget.TextView urlTv = new android.widget.TextView(act);
                urlTv.setText(url);
                urlTv.setTextSize(12f);
                urlTv.setGravity(Gravity.CENTER);
                urlTv.setTextIsSelectable(true);
                urlTv.setPadding(0, pad / 2, 0, 0);
                box.addView(urlTv);

                if (act.mActiveQrDialog != null && act.mActiveQrDialog.isShowing()) {
                    act.mActiveQrDialog.dismiss();
                    act.mActiveQrDialog = null;
                }
                AlertDialog dlg = new AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(title != null && !title.isEmpty() ? title : ObsLanguage.t(act, "Código QR", "QR Code", "QR Code"))
                    .setView(scroll)
                    .setPositiveButton(ObsLanguage.t(act, "WhatsApp / Enviar", "WhatsApp / Enviar", "WhatsApp / Share"), (d, w) ->
                        shareText(title, ObsLanguage.t(act,
                            "¡Hola! Entra a la transmisión en vivo tocando este enlace (no necesitas instalar nada):\n",
                            "Olá! Entre na transmissão ao vivo tocando neste link (não precisa instalar nada):\n",
                            "Hi! Join the live stream by tapping this link (no app install needed):\n") + url))
                    .setNeutralButton(ObsLanguage.t(act, "Copiar enlace", "Copiar link", "Copy link"), (d, w) -> {
                        ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("OBS", url));
                            Toast.makeText(act, ObsLanguage.t(act, "Enlace copiado", "Link copiado", "Link copied"), Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNegativeButton(ObsLanguage.t(act, "Cerrar", "Fechar", "Close"), null)
                    .create();
                dlg.setOnDismissListener(d -> {
                    if (act.mActiveQrDialog == dlg) act.mActiveQrDialog = null;
                    act.applyImmersiveMode();
                });
                act.mActiveQrDialog = dlg;
                dlg.show();
            } catch (Throwable t) {
                Log.w("QtObsActivity", "showQrDialog failed: " + t.getMessage());
            }
        });
    }

    public static void shareText(String title, String text) {
        QtObsActivity act = sInstance;
        if (act == null || act.isFinishing() || text == null || text.isEmpty()) return;
        act.runOnUiThread(() -> {
            try {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                if (title != null && !title.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, title);
                send.putExtra(Intent.EXTRA_TEXT, text);
                act.startActivity(Intent.createChooser(send, title != null && !title.isEmpty() ? title : "Compartir enlace"));
            } catch (Throwable t) {
                Log.w("QtObsActivity", "shareText failed: " + t.getMessage());
            }
        });
    }

    public static boolean shareDiagnosticLog() {
        QtObsActivity act = sInstance;
        if (act == null || act.isFinishing()) return false;
        new Thread(() -> DiagnosticLogExporter.shareDiagnosticLog(act), "OBS-QtDiagExport").start();
        return true;
    }

    public static String listExternalDisplaysJson() {
        QtObsActivity act = sInstance;
        return ExternalDisplayManager.listExternalDisplaysJson(act);
    }

    public static boolean startExternalDisplay(int displayId) {
        QtObsActivity act = sInstance;
        return act != null && ExternalDisplayManager.start(act, displayId);
    }

    public static void stopExternalDisplay() {
        ExternalDisplayManager.stop(sInstance);
    }

    public static void openWirelessDisplaySettings() {
        ExternalDisplayManager.openWirelessDisplaySettings(sInstance);
    }

    public static boolean zipDirectory(String srcDirPath, String zipFilePath) {
        if (srcDirPath == null || zipFilePath == null) return false;
        java.io.File srcDir = new java.io.File(srcDirPath);
        if (!srcDir.isDirectory()) return false;
        java.io.File zipFile = new java.io.File(zipFilePath);
        if (zipFile.getParentFile() != null) zipFile.getParentFile().mkdirs();
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                new java.io.BufferedOutputStream(new java.io.FileOutputStream(zipFile)))) {
            zipRecursive(srcDir, srcDir, zos);
            return true;
        } catch (Throwable t) {
            Log.e("QtObsActivity", "zipDirectory failed: " + t.getMessage());
            return false;
        }
    }

    private static void zipRecursive(java.io.File root, java.io.File current, java.util.zip.ZipOutputStream zos)
            throws java.io.IOException {
        java.io.File[] children = current.listFiles();
        if (children == null) return;
        byte[] buf = new byte[16384];
        String rootPath = root.getCanonicalPath();
        String rootPrefix = rootPath + java.io.File.separator;
        for (java.io.File f : children) {
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) continue;
            String canon = f.getCanonicalPath();
            if (!canon.startsWith(rootPrefix)) continue;
            String rel = canon.substring(rootPrefix.length()).replace('\\', '/');
            if (f.isDirectory()) {
                zos.putNextEntry(new java.util.zip.ZipEntry(rel + "/"));
                zos.closeEntry();
                zipRecursive(root, f, zos);
            } else {
                zos.putNextEntry(new java.util.zip.ZipEntry(rel));
                try (java.io.BufferedInputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(f))) {
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        MemoryTrimController.onTrimMemory(level);
    }

    public static boolean unzipToDirectory(String zipFilePath, String dstDirPath) {
        if (zipFilePath == null || dstDirPath == null) return false;
        final int MAX_ENTRIES = 2000;
        final long MAX_TOTAL_BYTES = 256L * 1024L * 1024L;
        java.io.File dstDir = new java.io.File(dstDirPath);
        dstDir.mkdirs();
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                new java.io.BufferedInputStream(new java.io.FileInputStream(zipFilePath)))) {
            String dstCanonical = dstDir.getCanonicalPath() + java.io.File.separator;
            byte[] buf = new byte[16384];
            java.util.zip.ZipEntry entry;
            int entryCount = 0;
            long totalBytes = 0;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > MAX_ENTRIES) {
                    throw new SecurityException("Zip archive exceeds entry limit");
                }
                java.io.File outFile = new java.io.File(dstDir, entry.getName());
                String outCanonical = outFile.getCanonicalPath();
                if (!outCanonical.startsWith(dstCanonical) && !outCanonical.equals(dstDir.getCanonicalPath())) {
                    throw new SecurityException("Zip slip entry rejected: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    if (outFile.getParentFile() != null) outFile.getParentFile().mkdirs();
                    try (java.io.BufferedOutputStream out = new java.io.BufferedOutputStream(
                            new java.io.FileOutputStream(outFile))) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            totalBytes += n;
                            if (totalBytes > MAX_TOTAL_BYTES) {
                                throw new SecurityException("Zip archive exceeds maximum uncompressed size");
                            }
                            out.write(buf, 0, n);
                        }
                    }
                }
                zis.closeEntry();
            }
            return true;
        } catch (Throwable t) {
            Log.e("QtObsActivity", "unzipToDirectory failed: " + t.getMessage());
            return false;
        }
    }

    public static boolean pcRemoteIsConnected() {
        return ObsHost.pcRemoteIsConnected();
    }

    public static String pcRemoteCall(String op, String a1, String a2, String a3) {
        return ObsHost.pcRemoteCall(op, a1, a2, a3);
    }

    public static byte[] pcRemoteGetScreenshotBytes(String source, int width, int height, int quality) {
        return ObsHost.pcRemoteGetScreenshotBytes(source, width, height, quality);
    }
}
