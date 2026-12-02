// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.ComponentCallbacks2;
import android.util.Log;

/**
 * Proactive memory reclamation when Android signals memory pressure.
 * Releases auxiliary browser RAM caches and purges idle native heap pages
 * back to the OS kernel (Scudo/jemalloc M_PURGE) without disturbing active
 * video outputs or live capture pipelines.
 */
final class MemoryTrimController {
    private static final String TAG = "ObsMemoryTrim";

    @SuppressWarnings("deprecation")
    static void onTrimMemory(int level) {
        final boolean critical = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE;
        final boolean low = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
            || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
            || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN;
        if (!low && !critical) {
            return;
        }
        Log.i(TAG, "Trimming auxiliary memory (level=" + level + ", critical=" + critical + ")");
        try {
            BrowserSourceManager.trimMemory(critical);
        } catch (Throwable t) {
            Log.w(TAG, "BrowserSourceManager.trimMemory failed: " + t.getMessage());
        }
        try {
            NativeChatManager.trimMemory(critical);
        } catch (Throwable t) {
            Log.w(TAG, "NativeChatManager.trimMemory failed: " + t.getMessage());
        }
        try {
            NativeBridge.trimMemory(level);
        } catch (Throwable t) {
            Log.w(TAG, "NativeBridge.trimMemory failed: " + t.getMessage());
        }
    }

    private MemoryTrimController() {}
}
