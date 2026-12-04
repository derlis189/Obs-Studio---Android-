// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

/** Measures completed work, never queues frames or changes the production clock. */
final class SourceWorkBudget {
    private double serviceNs;
    private double workNs;
    private long samples;
    private int interval;
    private long lastRecoveryNs;

    synchronized void observe(long service, long work) {
        if (service <= 0 || work < 0) return;
        // A suspended app or a first-use driver stall must not dominate forever.
        double s = Math.min(service, 250_000_000L);
        double w = Math.min(work, 250_000_000L);
        serviceNs = samples == 0 ? s : serviceNs * 0.875 + s * 0.125;
        workNs = samples == 0 ? w : workNs * 0.875 + w * 0.125;
        ++samples;
    }

    synchronized int intervalMs(int requestedFps, int cap, int concurrent, long nowNs, boolean adaptive) {
        int fps = Math.max(1, Math.min(60, Math.min(requestedFps, cap)));
        int base = (1000 + fps - 1) / fps;
        int desired = base;
        if (adaptive && samples >= 4) {
            // Leave time for composition. Two capture workers share a bounded
            // CPU budget; include service latency so slow consumers cannot pile up.
            double loadNs = Math.max(serviceNs * 1.2, workNs * Math.max(1, concurrent) * 2.0);
            desired = Math.max(base, Math.min(125, (int) Math.ceil(loadNs / 1_000_000.0)));
        }
        if (!adaptive || interval == 0 || desired >= interval) {
            interval = desired;
            lastRecoveryNs = nowNs;
        } else if (nowNs - lastRecoveryNs >= 2_000_000_000L) {
            interval = Math.max(desired, interval - Math.max(1, interval / 8));
            lastRecoveryNs = nowNs;
        }
        interval = Math.max(base, interval);
        return interval;
    }

    synchronized double serviceMs() { return serviceNs / 1_000_000.0; }
    synchronized double workMs() { return workNs / 1_000_000.0; }
    synchronized long samples() { return samples; }

    static int captureDimension(int logical, float scale) {
        if (!Float.isFinite(scale) || scale <= 0) scale = 1;
        return Math.max(64, Math.min(logical, (int) Math.ceil(logical * Math.min(1, scale))));
    }
}
