// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

/** Single producer clock. A late event consumes one slot without shifting future deadlines. */
final class FrameCadence {
    static final long FPS_30 = 1_000_000_000L / 30;
    static final long FPS_60 = 1_000_000_000L / 60;
    private long period, deadline;

    static long screenPeriod(long intervalNs, boolean eco) {
        if (intervalNs <= 0 || intervalNs > 1_000_000_000L / 15)
            return FPS_30;
        long clamped = Math.max(FPS_60, intervalNs);
        return eco ? Math.max(FPS_30, clamped) : clamped;
    }

    static boolean cameraAt30(long intervalNs, boolean active, boolean manual, boolean tracking) {
        return active && !manual && !tracking && intervalNs >= FPS_30;
    }

    long delayNs(long now, long interval) {
        if (period != interval) {
            period = interval;
            deadline = now;
        }
        // Allow small scheduling jitter. Never advance phase on an early callback.
        long remaining = deadline - now;
        if (remaining > 500_000L) return remaining;
        deadline = (remaining <= -period ? now : deadline) + period;
        return 0;
    }
}
