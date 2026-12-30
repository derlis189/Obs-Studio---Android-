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
    private volatile String playbackSpec = "7:0:1";
    private String activePlaybackSpec = "";
    private int playbackRetryAttempt;
    private static final int MAX_PLAYBACK_RETRIES = 3;
    private Runnable pendingPlaybackRetry;
    private volatile boolean videoEnabled = true;
    private volatile boolean audioEnabled;
    private volatile boolean stopped;
    private volatile boolean gpuOnlyReader;
    private volatile int maxDimension = 1920;
    private int lastRawWidth = 0;
    private int lastRawHeight = 0;
    private boolean hasExplicitContentResize;
    private LatestImagePump pump;
    private long lastFpsCheck;
    private long minFrameIntervalNs = FrameCadence.FPS_30;
    private final AtomicInteger inFlightImages = new AtomicInteger();
    private int readerMaxImages = 5;
    private long lastBusyDropLogMs;
    ScreenController(Context context, Runnable stoppedCallback) { this.context = context; this.stoppedCallback = stoppedCallback; }

    private boolean postToHandler(Runnable task) {
        Handler h = handler;
        if (stopped || h == null || !thread.isAlive()) return false;
        try {
            return h.post(task);
        } catch (Throwable ignored) {
            return false;
        }
    }
    void start(int resultCode, Intent permission, boolean captureAudio) {
        start(resultCode, permission, true, captureAudio, 1920, "7:0:1");
    }
    void start(int resultCode, Intent permission, boolean captureAudio, int maxDim) {
        start(resultCode, permission, true, captureAudio, maxDim, "7:0:1");
    }
    void start(int resultCode, Intent permission, boolean captureVideo, boolean captureAudio, int maxDim, String spec) {
        this.maxDimension = (maxDim >= 720 && maxDim <= 2560) ? maxDim : 1920;
        this.videoEnabled = captureVideo;
        this.audioEnabled = captureAudio;
        this.playbackSpec = AudioCaptureController.normalizePlaybackSpec(spec);
        final int initialCaptureKind = (!captureVideo && captureAudio) ? 3 : 2;
        thread.start(); handler = new Handler(thread.getLooper());
        EngineRuntime.EXECUTOR.execute(() -> {
            if (stopped) return;
            if (!NativeBridge.enableCapture(initialCaptureKind, true)) { stoppedCallback.run(); return; }
            postToHandler(() -> {
                if (stopped) return;
                try {
                    projection = context.getSystemService(MediaProjectionManager.class).getMediaProjection(resultCode, permission);
                    if (projection == null) throw new IllegalStateException("MediaProjection was not granted");
                    projection.registerCallback(new MediaProjection.Callback() {
                        @Override public void onStop() { if (!stopped) stoppedCallback.run(); }
                        @Override public void onCapturedContentResize(int width, int height) {
                            if (!stopped) {
                                hasExplicitContentResize = true;
                                if (videoEnabled) resize(width, height);
                                else {
                                    lastRawWidth = width;
                                    lastRawHeight = height;
                                }
                            }
                        }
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
                                    if (stopped || displayId != Display.DEFAULT_DISPLAY || !videoEnabled) return;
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
                    if (videoEnabled) {
                        int[] dims = queryScreenDimensions();
                        resize(dims[0], dims[1]);
                    }
                    if (audioEnabled) updatePlaybackAudio(true);
                    Log.i("ObsScreen", "MediaProjection started with new user consent; video=" + videoEnabled
                        + " playbackAudio=" + audioEnabled + " spec=" + playbackSpec);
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
        if (!videoEnabled && display != null) return;
        ImageReader next = null;
        try {
            float scale = Math.min(1f, floatMaxDim() / Math.max(width, height));
            int outputWidth = Math.max(2, Math.round(width*scale) & ~1), outputHeight = Math.max(2, Math.round(height*scale) & ~1);
            if (reader != null && reader.getWidth() == outputWidth && reader.getHeight() == outputHeight) return;
            // Release previous ImageReader Gralloc buffers BEFORE allocating the resized reader to avoid 2x RAM spikes.
            if (display != null) {
                display.setSurface(null);
            }
            if (pump != null) {
                pump.close();
                pump = null;
            }
            if (reader != null) {
                closeReaderSafely();
            }
            boolean createdGpuOnly = false;
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                try {
                    readerMaxImages = 5;
                    next = ImageReader.newInstance(outputWidth, outputHeight, PixelFormat.RGBA_8888, readerMaxImages,
                        android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
                    createdGpuOnly = (next != null);
                } catch (Exception ignored) {
                    next = null;
                }
            }
            if (next == null) {
                readerMaxImages = 4;
                next = ImageReader.newInstance(outputWidth, outputHeight, PixelFormat.RGBA_8888, readerMaxImages);
            }
            gpuOnlyReader = createdGpuOnly;
            next.setOnImageAvailableListener(this::frame, handler);
            int density = context.getResources().getDisplayMetrics().densityDpi;
            if (display == null) display = projection.createVirtualDisplay("OBS Android screen", outputWidth, outputHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.getSurface(), null, handler);
            else { display.resize(outputWidth, outputHeight, density); display.setSurface(next.getSurface()); }
            if (display == null) throw new IllegalStateException("MediaProjection did not create a display");
            reader = next;
            pump = new LatestImagePump(handler, this::deliver);
            lastFpsCheck = 0;
            next = null;
            if (!videoEnabled) detachVideo();
            Log.i("ObsScreen", "Projection size=" + outputWidth + "x" + outputHeight + " zeroCopyGpu=" + gpuOnlyReader);
        } catch (Exception error) {
            Log.e("ObsScreen", "Projection resize failed", error);
            stoppedCallback.run();
        } finally {
            if (next != null) next.close();
        }
    }
    void setVideoEnabled(boolean enabled) {
        if (stopped || handler == null || videoEnabled == enabled) return;
        videoEnabled = enabled;
        postToHandler(() -> {
            if (stopped || projection == null || enabled != videoEnabled) return;
            if (enabled) {
                EngineRuntime.EXECUTOR.execute(() -> NativeBridge.enableCapture(2, true));
                int w = lastRawWidth;
                int h = lastRawHeight;
                int[] dims = queryScreenDimensions();
                // If the device rotated while video surface was detached (Android 14+ may not fire
                // onCapturedContentResize while VirtualDisplay has a null surface), refresh swapped full-display dims.
                if (w <= 0 || h <= 0 || !hasExplicitContentResize || (w == dims[1] && h == dims[0])) {
                    w = dims[0];
                    h = dims[1];
                }
                resize(w, h);
            } else if (display != null) {
                detachVideo();
            }
        });
    }

    private void detachVideo() {
        if (display == null) return;
        try {
            display.setSurface(null);
            if (pump != null) pump.close();
            pump = null;
            closeReaderSafely();
            Log.i("ObsScreen", "Video paused, projection retained");
        } catch (RuntimeException error) {
            Log.w("ObsScreen", "Could not detach projection surface", error);
            stoppedCallback.run();
        }
    }

    private void closeReaderSafely() {
        ImageReader old = reader;
        reader = null;
        if (old == null) return;
        try { old.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
        long drainDeadline = android.os.SystemClock.uptimeMillis() + 80L;
        while (inFlightImages.get() > 0 && android.os.SystemClock.uptimeMillis() < drainDeadline) {
            try { Thread.sleep(10); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        try { old.close(); } catch (Throwable ignored) {}
    }

    private void frame(ImageReader source) {
        if (source != reader || stopped || !videoEnabled) return;
        final long now = System.nanoTime();
        if (lastFpsCheck == 0 || now - lastFpsCheck > 1_000_000_000L) {
            lastFpsCheck = now;
            minFrameIntervalNs = FrameCadence.screenPeriod(NativeBridge.targetVideoIntervalNs(),
                    ThermalController.isEcoMode());
        }
        final int maxAsync = Math.max(1, readerMaxImages - 3);
        GpuImageLease lease = GpuImageLease.tryAcquire(source, inFlightImages, maxAsync);
        if (lease == null || stopped || pump == null) {
            if (lease != null) lease.close();
            if (!stopped && inFlightImages.get() > 0) {
                long nowMs = android.os.SystemClock.uptimeMillis();
                if (nowMs - lastBusyDropLogMs >= 5000) {
                    lastBusyDropLogMs = nowMs;
                    Log.w("ObsScreen", "Dropping transient screen frame while GPU drains (" + inFlightImages.get() + "/" + readerMaxImages + " in-flight)");
                }
            }
            return;
        }
        pump.offer(lease, now, minFrameIntervalNs);
    }

    private void deliver(GpuImageLease lease, long now) {
        if (stopped || !videoEnabled) return;
        ImageReader source = reader;
        try {
            Image image = lease.image;
            // GPU blit completes asynchronously; the lease retains the input until its release fence signals.
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                if (!lease.allowAsync()) {
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsScreen", "Dropping screen frame while GPU drains (" + inFlightImages.get() + "/" + readerMaxImages + " in-flight)");
                    }
                    return;
                }
                android.hardware.HardwareBuffer hb = image.getHardwareBuffer();
                if (hb != null) {
                    boolean deliveredZeroCopy;
                    try {
                        deliveredZeroCopy = lease.submitted(NativeBridge.screenHardwareBuffer(hb, image.getWidth(), image.getHeight(), now, true));
                    } finally {
                        hb.close();
                    }
                    if (deliveredZeroCopy) return;
                }
                if (gpuOnlyReader) {
                    // USAGE_GPU_SAMPLED_IMAGE-only readers cannot be CPU-mapped via getPlanes();
                    // drop this single transient frame instead of throwing and killing MediaProjection.
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastBusyDropLogMs >= 5000) {
                        lastBusyDropLogMs = nowMs;
                        Log.w("ObsScreen", "Transient GPU screen blit rejected; dropping frame while keeping projection alive");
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
        postToHandler(() -> {
            if (!stopped && videoEnabled && projection != null && lastRawWidth > 0 && lastRawHeight > 0) {
                resize(lastRawWidth, lastRawHeight);
            }
        });
    }
    void setAudioEnabled(boolean enableAudio) {
        setAudioEnabled(enableAudio, playbackSpec);
    }
    void setAudioEnabled(boolean enableAudio, String spec) {
        if (stopped || handler == null) return;
        audioEnabled = enableAudio;
        if (spec != null && !spec.isEmpty()) {
            playbackSpec = AudioCaptureController.normalizePlaybackSpec(spec);
        }
        postToHandler(() -> updatePlaybackAudio(audioEnabled));
    }

    private void cancelPlaybackRetry() {
        if (pendingPlaybackRetry != null && handler != null) {
            handler.removeCallbacks(pendingPlaybackRetry);
        }
        pendingPlaybackRetry = null;
    }

    private void updatePlaybackAudio(boolean enable) {
        if (stopped || projection == null) return;
        cancelPlaybackRetry();
        if (!enable) {
            playbackRetryAttempt = 0;
            stopPlaybackAudio();
            return;
        }
        final String wantSpec = AudioCaptureController.normalizePlaybackSpec(playbackSpec);
        if (audio != null && wantSpec.equals(activePlaybackSpec)) return;
        if (audio != null) {
            // Reconfigure live (e.g. usage filter, Stereo<->Mono, or exclude-self changed) without touching MediaProjection video.
            stopPlaybackAudio(false);
        }
        final int generation = ++audioGeneration;
        activePlaybackSpec = wantSpec;
        audio = new AudioCaptureController(context, projection, wantSpec, () -> postToHandler(() -> {
            if (stopped || generation != audioGeneration) return;
            stopPlaybackAudio(false);
            final int retryGeneration = audioGeneration;
            if (audioEnabled && projection != null
                    && !AudioCaptureController.isPlaybackMissingRecordAudio()
                    && playbackRetryAttempt < MAX_PLAYBACK_RETRIES) {
                long delayMs = 1000L << playbackRetryAttempt;
                playbackRetryAttempt++;
                Log.w("ObsScreen", "Playback audio interrupted; retrying in " + delayMs + "ms (attempt " + playbackRetryAttempt + ")");
                Runnable retry = () -> {
                    pendingPlaybackRetry = null;
                    if (!stopped && audioEnabled && projection != null && retryGeneration == audioGeneration) {
                        updatePlaybackAudio(true);
                    }
                };
                pendingPlaybackRetry = retry;
                if (handler != null) handler.postDelayed(retry, delayMs);
                return;
            }
            if (!videoEnabled) {
                Log.w("ObsScreen", "Audio-only MediaProjection playback capture failed; stopping projection cleanly");
                stoppedCallback.run();
            } else {
                Log.w("ObsScreen", "Playback audio unavailable; continuing MediaProjection video");
            }
        }));
        audio.start();
        if (handler != null) {
            handler.postDelayed(() -> {
                if (!stopped && generation == audioGeneration && audio != null) {
                    playbackRetryAttempt = 0;
                }
            }, 30000L);
        }
    }

    private void stopPlaybackAudio() {
        stopPlaybackAudio(true);
    }

    private void stopPlaybackAudio(boolean notifyDisable) {
        cancelPlaybackRetry();
        ++audioGeneration;
        activePlaybackSpec = "";
        if (audio == null) return;
        AudioCaptureController previous = audio;
        audio = null;
        previous.stop(notifyDisable);
    }

    void stop() {
        stop(true);
    }

    void stop(boolean notifyNativeDisable) {
        if (stopped) return;
        stopped = true;
        Handler h = handler;
        if (h != null && thread.isAlive()) {
            CountDownLatch closed = new CountDownLatch(1);
            boolean posted = false;
            try {
                posted = h.post(() -> {
                    try {
                        if (displayManager != null && displayListener != null) {
                            displayManager.unregisterDisplayListener(displayListener);
                        }
                        displayListener = null;
                        displayManager = null;
                        stopPlaybackAudio();
                        if (display != null) display.release();
                        display = null;
                        if (pump != null) pump.close();
                        pump = null;
                        closeReaderSafely();
                        if (projection != null) projection.stop();
                        projection = null;
                    } finally {
                        closed.countDown();
                    }
                });
            } catch (Throwable ignored) {}
            if (posted) {
                try { closed.await(2, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            }
            thread.quitSafely();
        }
        if (notifyNativeDisable) {
            EngineRuntime.EXECUTOR.execute(() -> { NativeBridge.enableCapture(2, false); NativeBridge.enableCapture(3, false); });
        }
    }
}
