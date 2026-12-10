package org.obsandroid.port;

final class NativeBridge {
    static { System.loadLibrary("obs"); System.loadLibrary("obs-android-jni"); }
    static native void configurePaths(String files, String data, String libraries);
    static native void registerCaptureHost(Class<?> hostClass);
    static native void registerActivityHost(Class<?> hostClass);
    static native void registerBrowserHost(Class<?> hostClass);
    static native void registerChatHost(Class<?> hostClass);
    static native void registerBrowserDockHost(Class<?> hostClass);
    static native void setPreviewFpsLimit(int fps);
    static native boolean attachPipPreview(android.view.Surface surface, int width, int height);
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
    static native float getMicLevel();
    static native void pushVtuberFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native void pushGraphicsFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native void saveAllState();
    static native boolean beginUiSwitch();
    static native void prepareUiSwitch();
    static native void quiesceCallbacks();
    static native void reopenSession();
    static native void setThermalTier(int tier);
    static native void trimMemory(int level);
    static native byte[] captureProgramRgba(int[] outDims);
    static native String remoteGetState();
    static native String remoteExecuteAction(String actionJson);
    static native boolean handleAndroidBack();
    static native void onNativeTextInputResult(long requestId, boolean accepted, String text);
    static native void onDirectoryPicked(long requestId, String path);
    static native void pushBrowserAudio(long id, byte[] pcm, int channels, int sampleRate, long timestamp);
    static native boolean pushBrowserBitmap(long instanceId, android.graphics.Bitmap bitmap);
    static native float getBrowserCaptureScale(long instanceId);
    static native int pushBrowserHardwareBuffer(long instanceId, android.hardware.HardwareBuffer buffer, int width, int height, boolean allowAsync);
    static native boolean pushVtuberArray(long id, byte[] bytes, int offset, int width, int height, boolean flip);
    static native boolean pushVtuberBitmap(long instanceId, android.graphics.Bitmap bitmap);
    static native int pushVtuberHardwareBuffer(long instanceId, android.hardware.HardwareBuffer buffer, int width, int height, boolean sideBySideAlpha, boolean allowAsync);
    static native void pushBrowserFrame(long instanceId, java.nio.ByteBuffer rgba, int width, int height, long timestampNs);
    static native boolean startUvcCapture(int fd, byte[] rawDescriptors, int targetHeight);
    static native void stopUvcCapture();
    static native String inspectCore(String files, String data, String libraries);
    static native boolean attachExternalDisplay(android.view.Surface surface, int width, int height);
    static native void detachExternalDisplay();
    static native boolean attachFlutterPreview(android.view.Surface surface, int width, int height);
    static native void detachFlutterPreview();
    static native boolean attachFlutterStudioPreview(android.view.Surface surface, int width, int height);
    static native void detachFlutterStudioPreview();
    static native String flutterGetAudioLevels();
    static native String flutterGetCollections();
    static native void setVtuberFraming(String framing);
    static native boolean flutterStartEngine(String files, String data, String libraries);
    static native void flutterStopEngine();
    static native String flutterGetState();
    static native String flutterExecuteAction(String actionJson);
    static native String flutterGetSettings();
    static native String flutterSaveSettings(String settingsJson);
    static native boolean enableCapture(int kind, boolean enabled);
    static native void setCameraRoutes(String routes);
    static native void cameraFrame(java.nio.ByteBuffer y, java.nio.ByteBuffer u, java.nio.ByteBuffer v,
        int yStride, int uStride, int vStride, int uPixelStride, int vPixelStride,
        int width, int height, long timestamp, int rotation, boolean mirror, boolean fullRange, boolean rec709, String cameraId);
    static native int cameraHardwareBuffer(android.hardware.HardwareBuffer buffer,
        int width, int height, long timestamp, int rotation, boolean mirror, boolean allowAsync, String cameraId);
    static native void screenFrame(java.nio.ByteBuffer rgba, int stride, int width, int height, long timestamp);
    static native int screenHardwareBuffer(android.hardware.HardwareBuffer buffer,
        int width, int height, long timestamp, boolean allowAsync);
    static native void audioFrame(int kind, java.nio.ByteBuffer pcm, int bytes, int channels, int sampleRate, long timestamp);
    static native void audioFrameForDevice(String deviceSpec, java.nio.ByteBuffer pcm, int bytes, int channels, int sampleRate, long timestamp);
    static native void captureGain(int kind, float gain, boolean mute);
    static native int targetVideoFps();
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
    private NativeBridge() {}
}
