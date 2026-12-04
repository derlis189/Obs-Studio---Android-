// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Debug training only. One LLVM dump per module/process, no production action. */
public final class PgoProfileReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!"GENERATE".equals(BuildConfig.OBS_PGO_MODE)) return;
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                int written = NativeBridge.dumpPgoProfiles();
                result.setResultCode(written);
                Log.i("ObsPGO", "Profile modules written: " + written);
            }
            finally { result.finish(); }
        }, "obs-pgo-dump").start();
    }
}
