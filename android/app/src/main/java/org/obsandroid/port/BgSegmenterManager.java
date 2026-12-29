// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Per-filter MediaPipe/LiteRT selfie segmentation workers. */
public final class BgSegmenterManager {
    private static final String TAG = "ObsBgSegmenter";
    private static final String MODEL = "models/selfie_segmenter_landscape.tflite";

    private static final class WorkerInstance {
        final long id;
        volatile ImageSegmenter segmenter;
        final ExecutorService executor;
        final AtomicBoolean busy = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean initFailed = new AtomicBoolean(false);
        Bitmap reusableBitmap;
        byte[] maskBytes;
        byte[] stagingRgba;
        long lastTimestampMs;
        final SourceWorkBudget workBudget = new SourceWorkBudget();
        volatile long nextInferenceNs;

        WorkerInstance(long id, Context context) {
            this.id = id;
            final Context appCtx = context.getApplicationContext();
            this.executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "OBS-BgSeg-" + id);
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            });
            // Initialize MediaPipe/TFLite GPU delegate off the OBS render thread so opening the filter never stalls frames.
            this.executor.execute(() -> {
                if (closed.get()) return;
                if (!OnDemandModuleManager.isModuleReady(appCtx, OnDemandModuleManager.MODULE_AI)) {
                    Log.w(TAG, "AI feature module not installed yet; skipping ImageSegmenter init");
                    initFailed.set(true);
                    return;
                }
                OnDemandModuleManager.loadNativeLibrary(appCtx, "mediapipe_tasks_jni");
                ImageSegmenter created = null;
                try {
                    BaseOptions gpuBase = BaseOptions.builder()
                        .setModelAssetPath(MODEL)
                        .setDelegate(Delegate.GPU)
                        .build();
                    ImageSegmenter.ImageSegmenterOptions gpuOpts = ImageSegmenter.ImageSegmenterOptions.builder()
                        .setBaseOptions(gpuBase)
                        .setRunningMode(RunningMode.VIDEO)
                        .setOutputCategoryMask(false)
                        .setOutputConfidenceMasks(true)
                        .build();
                    created = ImageSegmenter.createFromOptions(appCtx, gpuOpts);
                    Log.i(TAG, "MediaPipe ImageSegmenter initialized async with GPU delegate (id=" + id + ")");
                } catch (Throwable gpuErr) {
                    Log.w(TAG, "MediaPipe GPU delegate unavailable, falling back to CPU: " + gpuErr.getMessage());
                    try {
                        BaseOptions cpuBase = BaseOptions.builder()
                            .setModelAssetPath(MODEL)
                            .setDelegate(Delegate.CPU)
                            .build();
                        ImageSegmenter.ImageSegmenterOptions cpuOpts = ImageSegmenter.ImageSegmenterOptions.builder()
                            .setBaseOptions(cpuBase)
                            .setRunningMode(RunningMode.VIDEO)
                            .setOutputCategoryMask(false)
                            .setOutputConfidenceMasks(true)
                            .build();
                        created = ImageSegmenter.createFromOptions(appCtx, cpuOpts);
                    } catch (Throwable cpuErr) {
                        Log.e(TAG, "Failed to initialize MediaPipe ImageSegmenter on CPU fallback", cpuErr);
                        initFailed.set(true);
                        return;
                    }
                }
                if (closed.get()) {
                    try { if (created != null) created.close(); } catch (Throwable ignored) {}
                    return;
                }
                this.segmenter = created;
            });
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            executor.execute(() -> {
                ImageSegmenter seg = this.segmenter;
                this.segmenter = null;
                if (seg != null) {
                    try { seg.close(); } catch (Throwable ignored) {}
                }
                if (reusableBitmap != null && !reusableBitmap.isRecycled()) {
                    reusableBitmap.recycle();
                    reusableBitmap = null;
                }
            });
            executor.shutdown();
        }
    }

    private static final ConcurrentHashMap<Long, WorkerInstance> sInstances = new ConcurrentHashMap<>();

    public static void submitFrame(long instanceId, byte[] rgba, int width, int height) {
        if (rgba == null || width <= 0 || height <= 0 || rgba.length < width * height * 4) return;
        WorkerInstance worker = sInstances.get(instanceId);
        if (worker == null) {
            Context context = ObsHost.getAppContext();
            if (context == null) return;
            try {
                WorkerInstance created = new WorkerInstance(instanceId, context);
                WorkerInstance previous = sInstances.putIfAbsent(instanceId, created);
                if (previous != null) {
                    created.close();
                    worker = previous;
                } else {
                    worker = created;
                }
            } catch (Throwable t) {
                Log.e(TAG, "Failed to allocate MediaPipe ImageSegmenter worker", t);
                return;
            }
        }
        if (worker.closed.get() || worker.initFailed.get() || worker.segmenter == null
                || System.nanoTime() < worker.nextInferenceNs
                || !worker.busy.compareAndSet(false, true)) return;

        final WorkerInstance current = worker;
        final int length = width * height * 4;
        if (current.stagingRgba == null || current.stagingRgba.length != length)
            current.stagingRgba = new byte[length];
        System.arraycopy(rgba, 0, current.stagingRgba, 0, length);
        final byte[] frame = current.stagingRgba;

        try {
            current.executor.execute(() -> {
                final long workStartedNs = System.nanoTime();
                final ImageSegmenter seg = current.segmenter;
                if (current.closed.get() || seg == null) {
                    current.busy.set(false);
                    return;
                }
                try {
                    if (current.reusableBitmap == null || current.reusableBitmap.getWidth() != width
                            || current.reusableBitmap.getHeight() != height || current.reusableBitmap.isRecycled()) {
                        if (current.reusableBitmap != null && !current.reusableBitmap.isRecycled())
                            current.reusableBitmap.recycle();
                        current.reusableBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    }
                    current.reusableBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(frame));
                    MPImage input = new BitmapImageBuilder(current.reusableBitmap).build();
                    long timestamp = Math.max(android.os.SystemClock.uptimeMillis(), current.lastTimestampMs + 1);
                    current.lastTimestampMs = timestamp;
                    ImageSegmenterResult result = seg.segmentForVideo(input, timestamp);
                    Optional<List<MPImage>> masks = result.confidenceMasks();
                    if (!current.closed.get() && masks.isPresent() && !masks.get().isEmpty()) {
                        MPImage personMask = masks.get().get(0);
                        ByteBuffer bytes = ByteBufferExtractor.extract(personMask);
                        int mw = personMask.getWidth();
                        int mh = personMask.getHeight();
                        if (bytes.isDirect() && bytes.capacity() >= mw * mh * 4) {
                            // Zero-copy Rust ARM64 NEON float32->u8 conversion (<0.04 ms, zero Java loop/copy).
                            NativeBridge.pushBgMaskFloatBuffer(current.id, bytes, mw, mh);
                        } else {
                            FloatBuffer values = bytes.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
                            int count = Math.min(mw * mh, values.remaining());
                            if (current.maskBytes == null || current.maskBytes.length != count)
                                current.maskBytes = new byte[count];
                            for (int i = 0; i < count; ++i) {
                                int value = Math.round(values.get(i) * 255.0f);
                                current.maskBytes[i] = (byte) Math.max(0, Math.min(255, value));
                            }
                            NativeBridge.pushBgMask(current.id, current.maskBytes, mw, mh);
                        }
                        for (MPImage mask : masks.get()) mask.close();
                    }
                    input.close();
                } catch (Throwable t) {
                    Log.w(TAG, "MediaPipe segmentation failed", t);
                } finally {
                    long finishedNs = System.nanoTime();
                    current.workBudget.observe(finishedNs - workStartedNs, finishedNs - workStartedNs);
                    int interval = current.workBudget.intervalMs(30, 30, Math.max(1, sInstances.size()), finishedNs, true);
                    current.nextInferenceNs = Math.max(finishedNs, workStartedNs + interval * 1_000_000L);
                    current.busy.set(false);
                }
            });
        } catch (Throwable t) {
            current.busy.set(false);
        }
    }

    static org.json.JSONObject performanceStats() {
        org.json.JSONObject stats = new org.json.JSONObject();
        double worst = 0;
        long samples = 0;
        for (WorkerInstance worker : sInstances.values()) {
            worst = Math.max(worst, worker.workBudget.serviceMs());
            samples += worker.workBudget.samples();
        }
        try { stats.put("workers", sInstances.size()).put("max_service_ms", worst).put("samples", samples); }
        catch (org.json.JSONException ignored) { }
        return stats;
    }

    public static void destroyInstance(long instanceId) {
        WorkerInstance worker = sInstances.remove(instanceId);
        if (worker != null) worker.close();
    }

    public static void destroyAll() {
        for (Long id : sInstances.keySet()) {
            WorkerInstance worker = sInstances.remove(id);
            if (worker != null) worker.close();
        }
    }

    private BgSegmenterManager() {}
}
