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
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String mode = prefs.getString(KEY_UI_MODE, "compose");
        Class<?> target;
        if ("qt".equals(mode)) target = QtObsActivity.class;
        else if ("flutter".equals(mode)) target = FlutterStudioActivity.class;
        else target = ComposeStudioActivity.class;
        Intent intent = new Intent(this, target);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
        finish();
    }
}
