// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.system.Os;
import android.util.Log;
import com.google.android.play.core.splitcompat.SplitCompat;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Configure profiling before either Qt or Flutter loads native libraries. */
public final class ObsApplication extends org.qtproject.qt.android.bindings.QtApplication {
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        try { SplitCompat.install(this); } catch (Throwable ignored) {}
    }

    private static volatile CountDownLatch sPreloadLatch = new CountDownLatch(0);
    private static volatile boolean sFfmpegLoaded = false;

    static void preloadFfmpegNow() {
        if (sFfmpegLoaded) return;
        synchronized (ObsApplication.class) {
            if (sFfmpegLoaded) return;
            for (String ff : new String[]{"avutil", "swresample", "swscale", "avcodec", "avformat"}) {
                try { System.loadLibrary(ff); } catch (UnsatisfiedLinkError ignored) {}
            }
            sFfmpegLoaded = true;
        }
    }

    /** Ensure shared FFmpeg libs and TLS trust store are ready before native engine/Qt startup. */
    static void ensureNativePreloaded() {
        try {
            sPreloadLatch.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        preloadFfmpegNow();
        ObsTrustStore.awaitReady();
    }

    @Override public void onCreate() {
        final boolean isMainProcess = getPackageName().equals(getProcessName());
        try {
            // Keep Qt event loops unblocked while backgrounded so OBS streaming/recording & JNI calls never stall.
            Os.setenv("QT_BLOCK_EVENT_LOOPS_WHEN_SUSPENDED", "0", true);
        } catch (Exception error) {
            Log.w("ObsApplication", "Cannot set QT_BLOCK_EVENT_LOOPS_WHEN_SUSPENDED", error);
        }
        if ("GENERATE".equals(BuildConfig.OBS_PGO_MODE)) {
            File directory = new File(getFilesDir(), "pgo");
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException("mkdir pgo");
                Os.setenv("LLVM_PROFILE_FILE", new File(directory, "obs-%p-%m.profraw").getAbsolutePath(), true);
            } catch (Exception error) { Log.e("ObsPGO", "Cannot configure profile output", error); }
        }
        super.onCreate();
        if (isMainProcess) {
            installCrashRecorder(this);
            // Fast-path cached TLS check + async background preload of FFmpeg .so & orphan plugin cleanup
            // so Application.onCreate() never blocks first-frame Flutter/Qt UI bring-up.
            ObsTrustStore.prepareAsync(this);
            final CountDownLatch preloadLatch = new CountDownLatch(1);
            sPreloadLatch = preloadLatch;
            final File pluginsRoot = PluginInstaller.getPluginsRoot(this);
            Thread preloadThread = new Thread(() -> {
                try {
                    preloadFfmpegNow();
                } finally {
                    preloadLatch.countDown();
                }
                try {
                    PluginTransaction.purgeOrphanedRevisions(pluginsRoot);
                } catch (Throwable ignored) {}
            }, "OBS-Preload");
            preloadThread.setPriority(Thread.NORM_PRIORITY + 1);
            preloadThread.start();
            registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
                private int started;
                public void onActivityStarted(android.app.Activity a) {
                    if (++started == 1) CaptureService.studioVisible(true);
                }
                public void onActivityStopped(android.app.Activity a) {
                    if (--started == 0) CaptureService.studioVisible(false);
                }
                public void onActivityCreated(android.app.Activity a, android.os.Bundle b) {}
                public void onActivityDestroyed(android.app.Activity a) {}
                public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle b) {}
                public void onActivityResumed(android.app.Activity a) {
                    if (a instanceof FlutterStudioActivity || a instanceof QtObsActivity) {
                        StudioIdle.visible(true);
                    }
                }
                public void onActivityPaused(android.app.Activity a) {
                    if (a instanceof FlutterStudioActivity || a instanceof QtObsActivity) {
                        StudioIdle.visible(false);
                    }
                }
            });
        }
    }

    private static void installCrashRecorder(Context context) {
        final Context appCtx = context.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                File crashDir = new File(appCtx.getFilesDir(), "obs-studio/crashes");
                if (!crashDir.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    crashDir.mkdirs();
                }
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                    .format(new java.util.Date());
                File out = new File(crashDir, "java-crash-" + stamp + ".txt");
                StringBuilder sb = new StringBuilder(4096);
                sb.append("TimestampUTC=").append(stamp).append('\n');
                sb.append("Version=").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n");
                sb.append("Device=").append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL)
                    .append(" (SDK ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
                sb.append("Thread=").append(thread != null ? thread.getName() : "unknown").append('\n');
                java.io.StringWriter sw = new java.io.StringWriter();
                java.io.PrintWriter pw = new java.io.PrintWriter(sw);
                throwable.printStackTrace(pw);
                pw.flush();
                sb.append(sw.toString());
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                    fos.write(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    fos.flush();
                }
                File[] files = crashDir.listFiles((d, n) -> n.startsWith("java-crash-") && n.endsWith(".txt"));
                if (files != null && files.length > 5) {
                    java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                    for (int i = 0; i < files.length - 5; i++) {
                        //noinspection ResultOfMethodCallIgnored
                        files[i].delete();
                    }
                }
            } catch (Throwable ignored) {}
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }
}
