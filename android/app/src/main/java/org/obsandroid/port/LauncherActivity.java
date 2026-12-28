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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String quickAction = getIntent() != null ? getIntent().getStringExtra(ObsQuickTiles.EXTRA_QUICK_ACTION) : null;
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String mode = prefs.getString(KEY_UI_MODE, "flutter");
        Class<?> target;
        if (ObsQuickTiles.ACTION_OPEN_QT.equals(quickAction)) {
            QtObsActivity.setUserChoseQtForSession(true);
            target = QtObsActivity.class;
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
