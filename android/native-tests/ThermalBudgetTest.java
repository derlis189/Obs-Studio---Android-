// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import org.obsandroid.port.ThermalBudget.StudioMode;

public final class ThermalBudgetTest {
    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        check(MobilePolicy.automatic(3500, 8, false, 35) == MobilePolicy.Profile.ECO, "Low memory");
        check(MobilePolicy.automatic(12000, 8, true, 35) == MobilePolicy.Profile.ECO, "Android low memory");
        check(MobilePolicy.automatic(12000, 8, false, 0) == MobilePolicy.Profile.BALANCED, "Unknown media class");
        check(MobilePolicy.automatic(11200, 8, false, 34) == MobilePolicy.Profile.PRO, "Media class");
        MobilePolicy trend = new MobilePolicy();
        check(!trend.poll(15000, .60f) && !trend.poll(30000, .67f), "No prediction from one rise");
        check(trend.poll(45000, .75f) && trend.poll(60000, .70f), "Predict and hold");
        check(!trend.poll(75000, .63f) && !trend.poll(90000, Float.NaN), "Cool or unavailable");
        check(!trend.poll(105000, .8f) && !trend.poll(160000, .9f), "Stale history");
        for (int s = 0; s <= 6; ++s) {
            for (MobilePolicy.Profile p : MobilePolicy.Profile.values()) {
                for (boolean guard : new boolean[]{false,true}) {
                    int fps = MobilePolicy.preview(p,s,guard,false,StudioMode.INTERACTIVE);
                    check(fps <= ThermalBudget.previewFps(s) && (!guard || fps <= 12), "Preview limit");
                    check(MobilePolicy.browser(p,s,guard) <= ThermalBudget.browserFpsCap(s), "Browser limit");
                    check(!MobilePolicy.canPreserveWebMotion(p,s,guard,true,StudioMode.INTERACTIVE), "USB");
                    check(!MobilePolicy.canPreserveWebMotion(p,s,guard,false,StudioMode.IDLE), "Idle");
                    boolean preserve = s == 2 && p != MobilePolicy.Profile.ECO && !guard;
                    check(MobilePolicy.canPreserveWebMotion(p,s,guard,false,StudioMode.MONITOR)
                            == preserve, "Moderate motion budget");
                    if (preserve) check(fps <= 12 && MobilePolicy.preview(p,s,guard,false,
                            StudioMode.MONITOR) <= 8, "Reserve preview budget");
                    check(MobilePolicy.preview(p,s,guard,true,StudioMode.IDLE)==ThermalBudget.previewFps(s), "USB");
                }
            }
        }
        check(MobilePolicy.retryDelayMs(1)==250 && MobilePolicy.retryDelayMs(40)==4000, "Retry bound");
        check("bible".equals(MobilePolicy.graphicForAction("bb_step")), "Selective Bible redraw");
        check("scoreboard".equals(MobilePolicy.graphicForAction("sb_score")), "Selective scoreboard redraw");
        check(MobilePolicy.graphicForAction("unknown")==null, "Unknown action must invalidate all");
        System.out.println("MOBILE_POLICY_PASS: profiles, rising forecasts, thermal caps, retries, graphic invalidation");
        check(ThermalBudget.unattendedMode(true, false, false) == StudioMode.MONITOR, "Live inputs must stay awake");
        check(ThermalBudget.unattendedMode(false, false, false) == StudioMode.IDLE, "Idle preview");
        check(ThermalBudget.unattendedMode(true, true, false) == StudioMode.INTERACTIVE, "Expanded overlay");
        check(ThermalBudget.unattendedMode(true, false, true) == StudioMode.INTERACTIVE, "USB preview");
        int[] monitor = {15, 12, 10, 6, 6, 6, 6};
        for (int s = 0; s < monitor.length; s++) {
            int normal = ThermalBudget.previewFps(s);
            check(ThermalBudget.studioPreviewFps(s, false, false, StudioMode.MONITOR) == monitor[s], "Monitor cap");
            check(ThermalBudget.studioPreviewFps(s, true, false, StudioMode.MONITOR) == Math.min(10, monitor[s]), "Eco monitor");
            check(ThermalBudget.studioPreviewFps(s, false, false, StudioMode.INTERACTIVE) == normal, "Touch recovery");
            check(ThermalBudget.studioPreviewFps(s, true, false, StudioMode.INTERACTIVE) == Math.min(15, normal), "Eco recovery");
            check(ThermalBudget.studioPreviewFps(s, false, false, StudioMode.IDLE) == ThermalBudget.IDLE_FPS, "Idle cap");
            for (StudioMode mode : StudioMode.values())
                check(ThermalBudget.studioPreviewFps(s, true, true, mode) == normal, "USB thermal priority");
        }
        check(ThermalBudget.effectiveStatus(0, Float.NaN, false) == 0, "Unknown headroom must not throttle");
        check(ThermalBudget.effectiveStatus(0, 0.92f, false) == 2, "Forecast must reduce auxiliary work before severe heat");
        check(ThermalBudget.effectiveStatus(3, 0.1f, false) == 3, "Forecast must not override a hotter actual status");
        check(ThermalBudget.effectiveStatus(0, 0.1f, true) == 1, "Battery saver must cap auxiliary work");
        int previousPreview = 30, previousBrowser = 60;
        for (int status = 0; status <= 6; ++status) {
            int preview = ThermalBudget.previewFps(status), browser = ThermalBudget.browserFpsCap(status);
            check(preview <= previousPreview && browser <= previousBrowser, "Hotter must not raise limits");
            check(preview >= 10 && preview <= 30, "Preview budget bounds");
            for (int requested : new int[]{1, 15, 24, 30, 60}) {
                int interval = ThermalBudget.captureIntervalMs(requested, browser);
                check(interval * Math.min(requested, browser) >= 1000, "Capture exceeds requested/capped FPS");
            }
            previousPreview = preview;
            previousBrowser = browser;
        }
        check(ThermalBudget.previewFps(0) == 30 && ThermalBudget.previewFps(3) == 15, "Baseline/severe preview");
        check(ThermalBudget.browserFpsCap(3) == 15, "Severe browser");
        check(ThermalBudget.captureIntervalMs(0, 0) == 1000, "Invalid FPS clamped");

        BrowserFrameGate gate = new BrowserFrameGate();
        check(!gate.hasFreshFrame(), "Static source must not copy repeatedly");
        gate.changed();
        long copying = gate.revision();
        gate.changed(); // A new frame arrives while the first PixelCopy is outstanding.
        gate.delivered(copying);
        check(gate.hasFreshFrame(), "An in-flight copy consumed a newer frame");
        gate.delivered(gate.revision());
        check(!gate.hasFreshFrame(), "A delivered frame is copied twice");
        Thread a = new Thread(() -> { for (int i=0; i<10000; ++i) gate.changed(); });
        Thread b = new Thread(() -> { for (int i=0; i<10000; ++i) gate.changed(); });
        a.start(); b.start(); a.join(); b.join();
        check(gate.revision() == 20002, "Concurrent notifications were lost");
        check(gate.hasFreshFrame(), "Concurrent frames not pending");
        System.out.println("THERMAL_POLICY_PASS: limits, caps, static frames and in-flight/concurrent notifications");
    }
}
