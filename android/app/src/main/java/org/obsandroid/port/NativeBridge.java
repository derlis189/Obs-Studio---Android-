package org.obsandroid.port;

final class NativeBridge {
    static {
        for (String ff : new String[]{"avutil", "swresample", "swscale", "avcodec", "avformat"}) {
            try { System.loadLibrary(ff); } catch (UnsatisfiedLinkError ignored) {}
        }
        System.loadLibrary("obs");
        System.loadLibrary("obs-android-jni");
    }
    private static volatile boolean sVlcLoaded = false;

    /**
     * Loads libvlc.so via ART System.loadLibrary so libvlc's JNI_OnLoad(JavaVM*, NULL)
     * initializes s_jvm before libvlc-video.so invokes libvlc_new().
     */
    static synchronized boolean ensureVlcLoaded() {
        if (sVlcLoaded) return true;
        if (OnDemandModuleManager.loadNativeLibrary(ObsHost.getAppContext(), "vlc")) {
            sVlcLoaded = true;
            return true;
        }
        android.util.Log.w("ObsVlc", "libvlc preload unavailable (module not installed or excluded)");
        return false;
    }
    static native void configurePaths(String files, String data, String libraries);
    static native void registerCaptureHost(Class<?> hostClass);
    static native void registerActivityHost(Class<?> hostClass);
    static native void registerBrowserHost(Class<?> hostClass);
    static native void registerChatHost(Class<?> hostClass);
    static native void registerBrowserDockHost(Class<?> hostClass);
    static native void setPreviewFpsLimit(int fps);
    static native void monitorDevices(int[] ids, String[] labels);
    static native void routeAvailable();
    static native boolean attachPipPreview(android.view.Surface surface, int width, int height);
    static native void setPipPreviewMode(int mode);
    static native void detachPipPreview();
    static native void setAppForeground(boolean foreground);
    static native void setPerformanceHintsEnabled(boolean enabled);
    static native String getPerformanceHintsStats();
    static native String getGpuTransferStats();
    static native String getProductionPerformanceStats();
    static native int dumpPgoProfiles();
    static native boolean hasActiveVideoOutputs();
    static native void registerNdiHost(Class<?> hostClass);
    static native boolean reloadNdiRuntime(String libPath);
    static native void registerVtuberHost(Class<?> hostClass);
    static native void registerGraphicsHost(Class<?> hostClass);
    static native void registerBgSegmenterHost(Class<?> hostClass);
    static native void pushBgMask(long instanceId, byte[] maskBytes, int width, int height);
    static native void pushBgMaskFloatBuffer(long instanceId, java.nio.ByteBuffer floatBuf, int width, int height);
    static native float getMicLevel();
    static native void pushVtuberFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native boolean pushGraphicsFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native boolean pushGraphicsBitmap(long instanceId, android.graphics.Bitmap bitmap);
    static native String sourceTimings(boolean enabled);
    static native void saveAllState();
    static native boolean beginUiSwitch();
    static native void prepareUiSwitch();
    static native void quiesceCallbacks();
    static native void reopenSession();
    static native void setThermalTier(int tier);
    static native void trimMemory(int level);
    static native void setReplayMemoryBudgetMb(int mb);
    static native boolean replayStart(String source, int maxSec, int width, int height, int bitrateKbps);
    static native void replayStop();
    static native boolean replaySaveClip(int seconds, String outPath);
    static native String replayGetStats();
    static native boolean isoStart(String configJson);
    static native void isoStop();
    static native String isoGetStats();
    static native boolean srtOutputStart(String mode, String host, int port, int latencyMs, String streamId, String passphrase, int bitrateKbps);
    static native void srtOutputStop();
    static native String srtOutputStatus();
    static native boolean ndiOutputStart(String name);
    static native void ndiOutputStop();
    static native String ndiOutputStatus();
    static native byte[] captureProgramRgba(int[] outDims);
    static native String remoteGetState();
    static String remoteExecuteAction(String actionJson) {
        if (actionJson != null) {
            try {
                String action = new org.json.JSONObject(actionJson).optString("action");
                if (("toggle_stream".equals(action) || "start_stream".equals(action)
                        || "toggle_record".equals(action) || "start_record".equals(action))
                        && !CaptureService.outputBusy()) CaptureService.prepareOutput();
            } catch (org.json.JSONException ignored) { /* Native action handler validates the request. */ }
        }
        return remoteExecuteActionNative(actionJson);
    }
    private static native String remoteExecuteActionNative(String actionJson);
    static native boolean handleAndroidBack();
    static native void onNativeTextInputResult(long requestId, boolean accepted, String text);
    static native void onDirectoryPicked(long requestId, String path);
    static native void pushBrowserAudio(long id, byte[] pcm, int channels, int sampleRate, long timestamp);
    static native boolean pushBrowserBitmap(long instanceId, android.graphics.Bitmap bitmap, boolean paired, boolean transparent);
    static native void releaseBrowserImports(long instanceId);
    static native void setBrowserContentSize(long instanceId, int width, int height);
    static native float getBrowserCaptureScale(long instanceId);
    static native int pushBrowserHardwareBuffer(long instanceId, android.hardware.HardwareBuffer buffer, int width, int height, boolean allowAsync);
    static native int pushBrowserHardwareBufferMode(long instanceId, android.hardware.HardwareBuffer buffer, int width, int height, int blitMode, boolean allowAsync);
    static native boolean pushVtuberArray(long id, byte[] bytes, int offset, int width, int height, boolean flip);
    static native boolean pushVtuberBitmap(long instanceId, android.graphics.Bitmap bitmap);
    static native int pushVtuberHardwareBuffer(long instanceId, android.hardware.HardwareBuffer buffer, int width, int height, boolean sideBySideAlpha, boolean allowAsync);
    static native void pushBrowserFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native int[] probeUvcInterfaces(byte[] rawDescriptors);
    static native void setUvcBusDeviceCount(int count);
    static native boolean startUvcSession(String sessionKey, int fd, byte[] rawDescriptors, int targetHeight, int targetFps, int preferFmt);
    static native void stopUvcSession(String sessionKey);
    static native boolean startUvcCapture(int fd, byte[] rawDescriptors, int targetHeight);
    static native void stopUvcCapture();
    static native void registerPtpHost(Class<?> hostClass);
    static native boolean startPtpCapture(int fd, int vendorId, int epIn, int epOut, int maxPkt);
    static native void stopPtpCapture();
    static native boolean isPtpCaptureRunning();
    static native String getPtpStatus();
    static native String getHwVideoDiagnostics();
    static native String getNetworkSourcesDiagnostics();
    static native boolean attachExternalDisplay(android.view.Surface surface, int width, int height);
    static native void detachExternalDisplay();
    static native boolean attachFlutterPreview(android.view.Surface surface, int width, int height);
    static native void detachFlutterPreview();
    static native boolean attachFlutterVerticalPreview(android.view.Surface surface, int width, int height, String scene);
    static native boolean attachFlutterStudioPreview(android.view.Surface surface, int width, int height);
    static native void detachFlutterStudioPreview();
    static native String flutterGetAudioLevels();
    static native String flutterGetCollections();
    static native void setVtuberFraming(String framing);
    static native boolean flutterStartEngine(String files, String data, String libraries);
    static native void flutterStopEngine();
    static native String flutterGetState();
    static native String flutterGetStateCompact();
    static native String flutterExecuteAction(String actionJson);
    static native String flutterGetSettings();
    static native String flutterSaveSettings(String settingsJson);
    static native boolean flutterSetLanguage(String language);
    static native boolean enableCapture(int kind, boolean enabled);
    static native void setCameraRoutes(String routes);
    static native String queryCameraRequests();
    static native void cameraFrame(java.nio.ByteBuffer y, java.nio.ByteBuffer u, java.nio.ByteBuffer v,
        int yStride, int uStride, int vStride, int uPixelStride, int vPixelStride,
        int width, int height, long timestamp, int rotation, boolean mirror, boolean fullRange, boolean rec709, String cameraId);
    static native int cameraHardwareBuffer(android.hardware.HardwareBuffer buffer,
        int width, int height, long timestamp, int rotation, boolean mirror, boolean allowAsync, String cameraId);
    static native boolean cameraSurfaceTextureFrame(android.graphics.SurfaceTexture surfaceTexture,
        int width, int height, long timestamp, int rotation, boolean mirror, boolean render, String cameraId);
    static native void cameraSurfaceTextureRelease(android.graphics.SurfaceTexture surfaceTexture, String cameraId);
    static native void screenFrame(java.nio.ByteBuffer rgba, int stride, int width, int height, long timestamp);
    static native int screenHardwareBuffer(android.hardware.HardwareBuffer buffer,
        int width, int height, long timestamp, boolean allowAsync);
    static native void audioFrame(int kind, java.nio.ByteBuffer pcm, int bytes, int channels, int sampleRate, long timestamp);
    static native void audioFrameForDevice(String deviceSpec, java.nio.ByteBuffer pcm, int bytes, int channels, int sampleRate, long timestamp);
    static native void captureGain(int kind, float gain, boolean mute);
    static native int targetVideoFps();
    static native long targetVideoIntervalNs();
    static native String flutterGetBrowserDocks();
    static native boolean flutterSaveBrowserDocks(String json);
    static native String flutterGetMultistream();
    static native String flutterMultistreamAction(String actionJson);
    static native String flutterGetCatalog();
    static native String flutterSceneSourceAction(String actionJson);
    static native String flutterGetProperties(String sourceName, String filterName);
    static native String flutterUpdateProperties(String sourceName, String filterName, String valuesJson);
    static native String flutterClickPropertyButton(String sourceName, String filterName, String propName);
    static native String flutterGetFilters(String sourceName);
    static native String flutterFilterAction(String actionJson);
    static native long rustSrtlaCreate();
    static native int rustSrtlaPort(long handle);
    static native int rustSrtlaActivePaths(long handle);
    static native boolean rustSrtlaSetRoute(long handle, int index, long netHandle, byte[] ipBytes, int port);
    static native void rustSrtlaDestroy(long handle);
    static native boolean rustWsMaskInplace(byte[] payload, int len, int maskLe);
    static native byte[] rustExtractJsonImageB64(byte[] jsonBytes);
    static native int rustParseVmcOsc(byte[] data, int len, int[] metaOut, float[] floatsOut);
    static native boolean rustConstTimeEq(byte[] a, byte[] b);
    static native int rustWsParseHeader(byte[] hdr, int len, long maxPayload, boolean requireMasked, long[] outInfo);
    static native byte[] rustPtzPelcoD(int addr, int cmd1, int cmd2, int d1, int d2);
    static native byte[] rustPtzPelcoDMove(int addr, float pan, float tilt, float zoom);
    static native byte[] rustPtzViscaWrapUdp(int seq, byte[] payload);
    static native boolean rustParseTwitchIrc(byte[] line, int len, int[] outMeta);
    static native int rustParseHexColor(byte[] hexBytes, int fallbackArgb);
    static native void setScreenTouchCursor(float normX, float normY, boolean pressed);
    static native String remuxRecordingFd(int inFd, int outFd, String extHint);
    static native String remuxRecordingToPath(int inFd, String outPath, String extHint);
    static native boolean attachFlutterMultiview(android.view.Surface surface, int width, int height, String[] sceneNames);
    static native void detachFlutterMultiview();
    private NativeBridge() {}
}
