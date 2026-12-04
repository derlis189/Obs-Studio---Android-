// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.system.Os;
import android.util.Log;
import java.io.File;

/** Configure profiling before either Qt or Flutter loads native libraries. */
public final class ObsApplication extends org.qtproject.qt.android.bindings.QtApplication {
    @Override public void onCreate() {
        if ("GENERATE".equals(BuildConfig.OBS_PGO_MODE)) {
            File directory = new File(getFilesDir(), "pgo");
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException("mkdir pgo");
                Os.setenv("LLVM_PROFILE_FILE", new File(directory, "obs-%p-%m.profraw").getAbsolutePath(), true);
            } catch (Exception error) { Log.e("ObsPGO", "Cannot configure profile output", error); }
        }
        super.onCreate();
    }
}
