// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

public final class SourceWorkBudgetTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        SourceWorkBudget light = new SourceWorkBudget();
        for (int i = 0; i < 50; ++i) light.observe(2_000_000, 100_000);
        check(light.intervalMs(30, 60, 8, 1, true) == 34);
        SourceWorkBudget heavy = new SourceWorkBudget();
        for (int i = 0; i < 8; ++i) heavy.observe(90_000_000, 20_000_000);
        check(heavy.intervalMs(30, 60, 4, 1, true) == 125);
        check(heavy.intervalMs(1, 60, 4, 2, true) == 1000);
        check(heavy.intervalMs(60, 15, 4, 3, false) == 67);
        for (int i = 0; i < 150; ++i) heavy.observe(1_000_000, 100_000);
        for (int i = 1; i < 30; ++i) heavy.intervalMs(30, 60, 1, i * 3_000_000_000L, true);
        check(heavy.intervalMs(30, 60, 1, 100_000_000_000L, true) == 34);
        check(SourceWorkBudget.captureDimension(1920, .5f) == 960);
        check(SourceWorkBudget.captureDimension(1080, .5f) == 540);
        check(SourceWorkBudget.captureDimension(64, .25f) == 64);
        check(SourceWorkBudget.captureDimension(1920, Float.NaN) == 1920);
        check(SourceWorkBudget.captureDimension(1920, 4) == 1920);
        Thread worker = new Thread(() -> { for (int i=0;i<10000;++i) light.observe(2_000_000, 100_000); });
        worker.start();
        for (int i=0;i<10000;++i) check(light.intervalMs(30,60,2,i,true) >= 34);
        worker.join();
        check(light.samples() == 10050);
        System.out.println("SOURCE_WORK_BUDGET_PASS: load, concurrency, recovery, FPS limits and capture sizes");
    }
}
