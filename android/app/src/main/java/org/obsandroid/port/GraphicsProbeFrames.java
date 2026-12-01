// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.media.ImageReader;
import android.os.SystemClock;

/** Private synthetic frames for the isolated diagnostic; never opens capture devices. */
final class GraphicsProbeFrames implements AutoCloseable {
    private final ImageReader reader = ImageReader.newInstance(64, 64, PixelFormat.RGBA_8888, 3,
        android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
        | android.hardware.HardwareBuffer.USAGE_CPU_WRITE_OFTEN);

    GpuImageLease next(int color) throws InterruptedException {
        Canvas canvas = reader.getSurface().lockCanvas(null);
        try { canvas.drawColor(color); } finally { reader.getSurface().unlockCanvasAndPost(canvas); }
        long deadline = SystemClock.elapsedRealtime() + 1000;
        do {
            GpuImageLease lease = GpuImageLease.acquire(reader);
            if (lease.image != null) return lease;
            lease.close();
            Thread.sleep(1);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IllegalStateException("Synthetic image queue stalled");
    }

    @Override public void close() {
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (GpuImageLease.pendingImages() != 0 && SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(1); } catch (InterruptedException error) { Thread.currentThread().interrupt(); break; }
        }
        int pending = GpuImageLease.pendingImages();
        reader.close();
        if (pending != 0) throw new IllegalStateException("GPU images were not retired");
    }
}
