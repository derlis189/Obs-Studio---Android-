// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/** A portrait host keeps the system consent buttons reachable on landscape phones. */
public final class ScreenCapturePermissionActivity extends Activity {
    private static final int SCREEN_PERMISSION = 1;
    private boolean finishedConsent;

    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        TextView explanation = new TextView(this);
        explanation.setText("Autoriza la captura de pantalla para usarla como fuente en OBS.");
        explanation.setPadding(24, 48, 24, 24);
        setContentView(explanation);
        if (savedState != null) return;
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            if (manager == null) throw new IllegalStateException("MediaProjection unavailable");
            startActivityForResult(manager.createScreenCaptureIntent(), SCREEN_PERMISSION);
        } catch (Exception error) {
            Log.e("ObsScreenConsent", "Android could not show the consent dialog", error);
            finishConsent(RESULT_CANCELED, null);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SCREEN_PERMISSION) finishConsent(result, data);
    }

    private void finishConsent(int result, Intent data) {
        finishedConsent = true;
        ScreenCaptureController.complete(this, result, data);
        finish();
    }

    @Override protected void onDestroy() {
        if (isFinishing() && !finishedConsent) ScreenCaptureController.complete(this, RESULT_CANCELED, null);
        super.onDestroy();
    }
}
