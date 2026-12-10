package org.obsandroid.port;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class ScreenController {
    private final Context context;
    private final Runnable stoppedCallback;
    private final HandlerThread thread = new HandlerThread(
        "OBS-MediaProjection", android.os.Process.THREAD_PRIORITY_DISPLAY);
    private Handler handler;
    private MediaProjection projection;
    private VirtualDisplay display;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private ImageReader reader;
    private AudioCaptureController audio;
    private int audioGeneration;
    private volatile boolean stopped;
    private volatile int maxDimension = 1920;
    private int lastRawWidth = 0;
    private int lastRawHeight = 0;
    private long lastFrame;
    private long lastFpsCheck;
    private long minFrameIntervalNs = 31_000_000L; // Matches OBS canvas FPS (default 30 fps)
    private final AtomicInteger inFlightImages = new AtomicInteger();
    private int readerMaxImages = 8;
    private long lastBusyDropLogMs;
    ScreenController(Context context, Runnable stoppedCallback) { this.context = context; this.stoppedCallback = stoppedCallback; }
    void start(int resultCode, Intent permission, boolean captureAudio) {
        start(resultCode, permission, captureAudio, 1920);
    }
    void start(int resultCode, Intent permission, boolean captureAudio, int maxDim) {
        this.maxDimension = (maxDim >= 720 && maxDim <= 2560) ? maxDim : 1920;
        thread.start(); handler = new Handler(thread.getLooper());
        EngineRuntime.EXECUTOR.execute(() -> {
            if (stopped) return;
            if (!NativeBridge.enableCapture(2, true)) { stoppedCallback.run(); return; }
            handler.post(() -> {
                if (stopped) return;
                try {
                    projection = context.getSystemService(MediaProjectionManager.class).getMediaProjection(resultCode, permission);
                    if (projection == null) throw new IllegalStateException("MediaProjection was not granted");
                    projection.registerCallback(new MediaProjection.Callback() {
                        @Override public void onStop() { if (!stopped) stoppedCallback.run(); }
                        @Override public void onCapturedContentResize(int width, int height) { if (!stopped) resize(width, height); }
                        @Override public void onCapturedContentVisibilityChanged(boolean isVisible) {
                            if (!stopped) Log.i("ObsScreen", "Captured content visibility changed: visible=" + isVisible);
                        }
                    }, handler);
                    // On Android 10-13 (API 29-33), MediaProjection.Callback.onCapturedContentResize does not exist;
                    // listen to DisplayManager changes so rotating the phone resizes the persistent VirtualDisplay.
                    if (android.os.Build.VERSION.SDK_INT < 34) {
                        displayManager = context.getSystemService(DisplayManager.class);
                        if (displayManager != null) {
                            displayListener = new DisplayManager.DisplayListener() {
                                @Override public void onDisplayAdded(int displayId) {}
                                @Override public void onDisplayRemoved(int displayId) {}
                                @Override public void onDisplayChanged(int displayId) {
                                    if (stopped || displayId != Display.DEFAULT_DISPLAY) return;
                                    int[] dims = queryScreenDimensions();
                                    if (dims[0] > 0 && dims[1] > 0 &&
                                        (dims[0] != lastRawWidth || dims[1] != lastRawHeight)) {
                                        resize(dims[0], dims[1]);
                                    }
                                }
                            };
                            displayManager.registerDisplayListener(displayListener, handler);
                        }
                    }
                    int[] dims = queryScreenDimensions();
                    resize(dims[0], dims[1]);
                    if (captureAudio) updatePlaybackAudio(true);
                    Log.i("ObsScreen", "MediaProjection started with new user consent; playbackAudio=" + captureAudio);
                } catch (Exception error) { Log.e("ObsScreen", "Projection start failed", error); stoppedCallback.run(); }
            });
        });
    }
    private int[] queryScreenDimensions() {
        WindowManager manager = context.getSystemService(WindowManager.class);
        if (manager == null) return new int[]{1280, 720};
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            Rect bounds = manager.getMaximumWindowMetrics().getBounds();
            return new int[]{bounds.width(), bounds.height()};
        }
        DisplayMetrics metrics = new DisplayMetrics();
        manager.getDefaultDisplay().getRealMetrics(metrics);
        return new int[]{metrics.widthPixels, metrics.heightPixels};
    }

    private void resize(int width, int height) {
        if (stopped || projection == null || width <= 0 || height <= 0) return;
        lastRawWidth = width;
        lastRawHeight = height;
        ImageReader next = null;
        try {
            float scale = Math.min(1f, floatMaxDim() / Math.max(width, height));
            int outputWidth = Math.max(2, Math.round(width*scale) & ~1), outputHeight = Math.max(2, Math.round(height*scale) & ~1);
            if (reader != null && reader.getWidth() == outputWidth && reader.getHeight() == outputHeight) return;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    readerMaxImages = 8;
                    next = ImageReader.newInstance(outputWidth, outputHeight, PixelFormat.RGBA_8888, readerMaxImages,
                        android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
                } catch (Exception ignored) {
                    next = null;
                }
            }
            if (next == null) {
                readerMaxImages = 5;
                next = ImageReader.newInstance(outputWidth, outputHeight, PixelFormat.RGBA_8888, readerMaxImages);
            }
            next.setOnImageAvailableListener(this::frame, handler);
            int density = context.getResources().getDisplayMetrics().densityDpi;
            if (display == null) display = projection.createVirtualDisplay("OBS Android screen", outputWidth, outputHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.getSurface(), null, handler);
            else { display.resize(outputWidth, outputHeight, density); display.setSurface(next.getSurface()); }
            if (display == null) throw new IllegalStateException("MediaProjection did not create a display");
            ImageReader previous = reader;
            reader = next;
            next = null;
            if (previous != null) previous.close();
            Log.i("ObsScreen", "Projection size=" + outputWidth + "x" + outputHeight + " zeroCopyGpu=" + (android.os.Build.VERSION.SDK_INT >= 29));
        } catch (Exception error) {
            Log.e("ObsScreen", "Projection resize failed", error);
            stoppedCallback.run();
        } finally {
            if (next != null) next.close();
        }
    }
    private void frame(ImageReader source) {
        if (source != reader || stopped) return;
        final long now = System.nanoTime();
        if (now - lastFpsCheck > 2_000_000_000L) {
            lastFpsCheck = now;
            int fps = 30;
            try { fps = NativeBridge.targetVideoFps(); } catch (Throwable ignored) {}
            if (fps < 15 || fps > 60) fps = 30;
            if (ThermalController.isEcoMode() && fps > 30) fps = 30;
            minFrameIntervalNs = Math.max(15_500_000L, (1_000_000_000L / fps) - 1_500_000L);
        }
        final int maxAsync = Math.max(1, readerMaxImages - 3);
        try (GpuImageLease lease = GpuImageLease.tryAcquire(source, inFlightImages, maxAsync)) {
            if (lease == null || lease.image == null || stopped
                    || (!lease.allowAsync() && inFlightImages.get() >= maxAsync)) {
                if (!stopped && inFlightImages.get() > 0) {
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsScreen", "Dropping transient screen frame while GPU drains (" + inFlightImages.get() + "/" + readerMaxImages + " in-flight)");
                    }
                }
                return;
            }
            // Enforce target OBS FPS cap BEFORE GPU blit so 90/120Hz displays never blit excess frames
            // into a 30/60fps OBS canvas (closes image immediately via try-with-resources with zero GPU work).
            if (now - lastFrame < minFrameIntervalNs) return;
            lastFrame = now;
            Image image = lease.image;
            // GPU blit completes asynchronously; the lease retains the input until its release fence signals.
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                android.hardware.HardwareBuffer hb = image.getHardwareBuffer();
                if (hb != null) {
                    try {
                        lease.submitted(NativeBridge.screenHardwareBuffer(hb, image.getWidth(), image.getHeight(), now, lease.allowAsync()));
                    } finally {
                        hb.close();
                    }
                    return;
                }
            }
            Image.Plane plane = image.getPlanes()[0];
            if (plane.getPixelStride() != 4) throw new IllegalStateException("Unsupported projection pixel stride");
            NativeBridge.screenFrame(plane.getBuffer().slice(), plane.getRowStride(), image.getWidth(), image.getHeight(), now);
        } catch (IllegalStateException busy) {
            if (!stopped && source == reader) {
                String msg = busy.getMessage();
                if (msg != null && (msg.contains("maxImages") || msg.contains("already been acquired"))) {
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsScreen", "Ignoring transient Screen ImageReader state: " + msg);
                    }
                } else {
                    Log.e("ObsScreen", "Projection frame", busy);
                    stoppedCallback.run();
                }
            }
        } catch (Exception error) {
            if (!stopped && source == reader) { Log.e("ObsScreen", "Projection frame", error); stoppedCallback.run(); }
        }
    }
    private float floatMaxDim() {
        return (maxDimension >= 720 && maxDimension <= 2560) ? (float) maxDimension : 1920f;
    }
    void setMaxDimension(int maxDim) {
        int clamped = (maxDim >= 720 && maxDim <= 2560) ? maxDim : 1920;
        if (clamped == maxDimension) return;
        maxDimension = clamped;
        if (stopped || handler == null) return;
        handler.post(() -> {
            if (!stopped && projection != null && lastRawWidth > 0 && lastRawHeight > 0) {
                resize(lastRawWidth, lastRawHeight);
            }
        });
    }
    void setAudioEnabled(boolean enableAudio) {
        if (stopped || handler == null) return;
        handler.post(() -> updatePlaybackAudio(enableAudio));
    }

    private void updatePlaybackAudio(boolean enable) {
        if (stopped || projection == null) return;
        if (!enable) {
            stopPlaybackAudio();
            return;
        }
        if (audio != null) return;
        int generation = ++audioGeneration;
        audio = new AudioCaptureController(projection, () -> handler.post(() -> {
            if (stopped || generation != audioGeneration) return;
            Log.w("ObsScreen", "Playback audio unavailable; continuing MediaProjection video");
            stopPlaybackAudio();
        }));
        audio.start();
    }

    private void stopPlaybackAudio() {
        ++audioGeneration;
        if (audio == null) return;
        AudioCaptureController previous = audio;
        audio = null;
        previous.stop();
    }

    void stop() {
        if (stopped) return;
        stopped = true;
        if (handler != null) {
            CountDownLatch closed = new CountDownLatch(1);
            handler.post(() -> {
                try {
                    if (displayManager != null && displayListener != null) {
                        displayManager.unregisterDisplayListener(displayListener);
                    }
                    displayListener = null;
                    displayManager = null;
                    stopPlaybackAudio();
                    if (display != null) display.release();
                    display = null;
                    if (reader != null) reader.close();
                    reader = null;
                    if (projection != null) projection.stop();
                    projection = null;
                } finally {
                    closed.countDown();
                }
            });
            try { closed.await(2, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            thread.quitSafely();
        }
        EngineRuntime.EXECUTOR.execute(() -> { NativeBridge.enableCapture(2, false); NativeBridge.enableCapture(3, false); });
    }
}
