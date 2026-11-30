// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

/**
 * Runs in an isolated ":switch" process to cleanly terminate the previous UI process
 * (reclaiming 100% of Qt6 or Flutter RAM and EGL contexts) and launch the target UI
 * in a fresh main process alongside CaptureService.
 */
public final class ModeSwitchActivity extends Activity {
    static final String EXTRA_TARGET = "target_mode";
    static final String EXTRA_OLD_PID = "old_pid";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0A0E17);
        ProgressBar spinner = new ProgressBar(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER);
        root.addView(spinner, lp);
        setContentView(root);

        final String target = getIntent().getStringExtra(EXTRA_TARGET);
        final int oldPid = getIntent().getIntExtra(EXTRA_OLD_PID, -1);

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (oldPid > 0 && oldPid != Process.myPid()) {
                try {
                    Process.killProcess(oldPid);
                } catch (Throwable ignored) {}
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                Class<?> cls = "qt".equals(target) ? QtObsActivity.class : FlutterStudioActivity.class;
                Intent launch = new Intent(ModeSwitchActivity.this, cls);
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivity(launch);
                finish();
                overridePendingTransition(0, 0);
            }, 220);
        }, 120);
    }
}
