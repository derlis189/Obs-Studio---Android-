// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.media.Image;
import android.media.ImageReader;
import android.util.Log;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** Keep the BufferQueue slot owned until the GPU copy completes, off the producer thread. */
final class GpuImageLease implements AutoCloseable {
    static { System.loadLibrary("obs-gpu-sync"); }
    private static native boolean waitAndCloseFence(int fd);
    private static final Semaphore BUDGET = new Semaphore(24);
    private static final AtomicInteger PENDING = new AtomicInteger();
    private static final ExecutorService RELEASE = IdleWorkers.pool(2, task -> {
        Thread thread = new Thread(task, "obs-gpu-image-release");
        thread.setDaemon(true);
        return thread;
    });
    final Image image;
    private final AtomicInteger readerInFlight;
    private final int maxAsyncInFlight;
    private boolean reserved;
    private int fence = -1;
    private boolean closed;

    private GpuImageLease(Image image, AtomicInteger readerInFlight, int maxAsyncInFlight) {
        this.image = image;
        this.readerInFlight = readerInFlight;
        this.maxAsyncInFlight = maxAsyncInFlight;
    }
    static GpuImageLease acquire(ImageReader reader) {
        return new GpuImageLease(reader.acquireLatestImage(), null, Integer.MAX_VALUE);
    }
    /**
     * Acquire the latest image safely without throwing on transient maxImages saturation.
     * Caps per-reader async GPU leases to maxAsyncInFlight so the reader never starves under
     * heavy background gaming/recording load; excess frames fall back to synchronous GPU wait.
     */
    static GpuImageLease tryAcquire(ImageReader reader, AtomicInteger readerInFlight, int maxAsyncInFlight) {
        final Image img;
        try {
            img = reader.acquireLatestImage();
        } catch (IllegalStateException busy) {
            return null;
        }
        if (img == null) return null;
        return new GpuImageLease(img, readerInFlight, Math.max(1, maxAsyncInFlight));
    }
    // Pending images can be replaced without ever reaching the GPU. Reserve
    // capacity only on submission, on the reader's single producer thread.
    boolean allowAsync() {
        if (closed || image == null) return false;
        if (reserved) return true;
        if (readerInFlight != null && readerInFlight.get() >= maxAsyncInFlight) return false;
        if (!BUDGET.tryAcquire()) return false;
        if (readerInFlight != null) readerInFlight.incrementAndGet();
        reserved = true;
        return true;
    }
    // -2 means rejected; -1 means accepted and already synchronized; fd >= 0 is owned here.
    boolean submitted(int result) {
        if (result >= 0) fence = result;
        return result != -2;
    }
    static int pendingImages() { return PENDING.get(); }

    private void releaseReservation() {
        if (!reserved) return;
        if (readerInFlight != null) readerInFlight.decrementAndGet();
        BUDGET.release();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (image == null) return;
        if (fence < 0) {
            try { image.close(); } finally { releaseReservation(); }
            return;
        }
        final int ownedFd = fence;
        PENDING.incrementAndGet();
        RELEASE.execute(() -> {
            try {
                if (!waitAndCloseFence(ownedFd))
                    Log.e("ObsGpu", "Invalid GPU release fence; image ownership contract violated");
            } finally {
                try { image.close(); } catch (IllegalStateException ignored) { /* Reader already stopped. */ }
                PENDING.decrementAndGet();
                releaseReservation();
            }
        });
    }
}
