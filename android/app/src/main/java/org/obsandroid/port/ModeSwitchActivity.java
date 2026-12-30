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
    static final String EXTRA_READY = "shutdown_ready";
    static final String EXTRA_UI_HANDOFF = "ui_handoff";

    private static int instances;

    @Override protected void onDestroy() {
        super.onDestroy();
        --instances;
        if (isFinishing() && getPackageName().concat(":switch").equals(android.app.Application.getProcessName())) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (instances == 0) Process.killProcess(Process.myPid());
            }, 500);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ++instances;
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

        // The old process must acknowledge idle outputs, drained workers and completed cleanup.
        if (!getIntent().getBooleanExtra(EXTRA_READY, false) || oldPid <= 0 || oldPid == Process.myPid()
                || !("qt".equals(target) || "flutter".equals(target))) {
            finish();
            return;
        }
        Process.killProcess(oldPid);
        awaitProcessExit(oldPid, target, android.os.SystemClock.elapsedRealtime());
    }

    private void awaitProcessExit(int oldPid, String target, long startedAt) {
        try {
            android.system.Os.kill(oldPid, 0);
            if (android.os.SystemClock.elapsedRealtime() - startedAt > 10000) {
                android.widget.Toast.makeText(this, ObsLanguage.t(this,
                    "La sesión anterior todavía no terminó. Volvé a abrir OBS.",
                    "A sessão anterior ainda não terminou. Abra o OBS novamente.",
                    "The previous session has not finished yet. Please reopen OBS."),
                    android.widget.Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> awaitProcessExit(oldPid, target, startedAt), 50);
        } catch (android.system.ErrnoException error) {
            if (error.errno != android.system.OsConstants.ESRCH) {
                finish();
                return;
            }
            Class<?> cls = "qt".equals(target) ? QtObsActivity.class : FlutterStudioActivity.class;
            Intent launch = new Intent(this, cls);
            launch.putExtra(EXTRA_UI_HANDOFF, true);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(launch);
            finish();
            overridePendingTransition(0, 0);
        }
    }
}
