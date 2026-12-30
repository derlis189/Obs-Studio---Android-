// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;

/**
 * Lightweight zero-dependency router Activity.
 * Loads NEITHER Qt6 NOR Flutter until the user's chosen UI mode is selected.
 */
public final class LauncherActivity extends Activity {
    static final String PREFS_NAME = "obs_android_prefs";
    static final String KEY_UI_MODE = "ui_mode";

    private boolean isTrustedQuickActionSender() {
        try {
            android.net.Uri ref = getReferrer();
            if (ref == null) return false;
            String host = ref.getHost();
            if (host == null || host.isEmpty()) return false;
            if (getPackageName().equals(host)) return true;
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null && host.equals(ri.activityInfo.packageName)) return true;
            // Allow Android SystemUI / Quick Settings host
            if ("com.android.systemui".equals(host) || host.contains("launcher")) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String quickAction = getIntent() != null ? getIntent().getStringExtra(ObsQuickTiles.EXTRA_QUICK_ACTION) : null;
        if (ObsQuickTiles.ACTION_SHARE_DIAGNOSTIC_LOG.equals(quickAction)) {
            new Thread(() -> {
                DiagnosticLogExporter.shareDiagnosticLog(LauncherActivity.this);
                runOnUiThread(LauncherActivity.this::finish);
            }, "OBS-DiagShortcut").start();
            return;
        }
        if (quickAction != null && !quickAction.isEmpty() && !isTrustedQuickActionSender()) {
            // Never let untrusted third-party apps silently start streaming/recording.
            if (!ObsQuickTiles.ACTION_OPEN_VERTICAL.equals(quickAction)
                    && !ObsQuickTiles.ACTION_OPEN_QT.equals(quickAction)) {
                quickAction = null;
            }
        }
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String mode = prefs.getString(KEY_UI_MODE, "flutter");
        boolean qtAlreadyLive = QtObsActivity.getActiveInstance() != null;
        Class<?> target;
        if (ObsQuickTiles.ACTION_OPEN_QT.equals(quickAction)) {
            QtObsActivity.setUserChoseQtForSession(true);
            target = QtObsActivity.class;
        } else if (qtAlreadyLive) {
            // Never launch FlutterStudioActivity inside a live Qt6 libobs process!
            target = QtObsActivity.class;
            quickAction = null;
        } else if (quickAction != null && !quickAction.isEmpty()) {
            target = FlutterStudioActivity.class;
        } else {
            target = "qt".equals(mode) ? QtObsActivity.class : FlutterStudioActivity.class;
        }
        Intent intent = new Intent(this, target);
        if (quickAction != null && !quickAction.isEmpty()) {
            intent.putExtra(ObsQuickTiles.EXTRA_QUICK_ACTION, quickAction);
        }
        // The editor activities are singleTask. Reuse a background studio when
        // launched from the icon or capture notification, including live outputs.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }
}
