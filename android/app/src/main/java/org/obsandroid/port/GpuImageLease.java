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
    private static final Semaphore BUDGET = new Semaphore(16);
    private static final AtomicInteger PENDING = new AtomicInteger();
    private static final ExecutorService RELEASE = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "obs-gpu-image-release");
        thread.setDaemon(true);
        return thread;
    });
    final Image image;
    private final boolean reserved;
    private int fence = -1;
    private boolean closed;

    private GpuImageLease(Image image) {
        this.image = image;
        reserved = image != null && BUDGET.tryAcquire();
    }
    static GpuImageLease acquire(ImageReader reader) {
        return new GpuImageLease(reader.acquireLatestImage());
    }
    boolean allowAsync() { return reserved; }
    // -2 means rejected; -1 means accepted and already synchronized; fd >= 0 is owned here.
    boolean submitted(int result) {
        if (result >= 0) fence = result;
        return result != -2;
    }
    static int pendingImages() { return PENDING.get(); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (image == null) return;
        if (fence < 0) {
            try { image.close(); } finally { if (reserved) BUDGET.release(); }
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
                if (reserved) BUDGET.release();
            }
        });
    }
}
