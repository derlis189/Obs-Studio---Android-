// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.util.AtomicFile;
import android.util.Base64;
import android.util.Log;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Enumeration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Exports Conscrypt's system and explicitly installed user anchors for native TLS clients. */
final class ObsTrustStore {
    private static final byte[] BEGIN_CERT = "-----BEGIN CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] END_CERT = "-----END CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII);
    private static volatile CountDownLatch sReadyLatch = new CountDownLatch(0);

    private static String computeStamp(boolean debuggable) {
        long apexMtime = new File("/apex/com.android.conscrypt/cacerts").lastModified();
        long sysMtime = new File("/system/etc/security/cacerts").lastModified();
        long userMtime = debuggable ? new File("/data/misc/user/0/cacerts-added").lastModified() : 0L;
        return Build.FINGERPRINT + ":" + apexMtime + ":" + sysMtime + ":" + userMtime + ":" + (debuggable ? "1" : "0");
    }

    private static String readSmallFile(File f) {
        if (!f.isFile() || f.length() <= 0 || f.length() > 1024) return "";
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.US_ASCII).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static void prepareAsync(Context context) {
        final Context appCtx = context.getApplicationContext();
        final File bundleFile = new File(appCtx.getFilesDir(), "cacerts.pem");
        final File stampFile = new File(appCtx.getFilesDir(), "cacerts.stamp");
        final boolean debuggable = appCtx.getApplicationInfo() != null
            && (appCtx.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        final String stamp = computeStamp(debuggable);

        // Fast path: unchanged OS trust store -> set env vars in <0.2 ms with zero KeyStore/fsync I/O.
        if (bundleFile.isFile() && bundleFile.length() > 1024 && stamp.equals(readSmallFile(stampFile))) {
            try {
                Os.setenv("OBS_ANDROID_CA_FILE", bundleFile.getAbsolutePath(), true);
                Os.setenv("SSL_CERT_FILE", bundleFile.getAbsolutePath(), true);
                return;
            } catch (Throwable ignored) {}
        }

        final CountDownLatch latch = new CountDownLatch(1);
        sReadyLatch = latch;
        Thread worker = new Thread(() -> {
            try {
                prepareInternal(appCtx, bundleFile, stampFile, debuggable, stamp);
            } finally {
                latch.countDown();
            }
        }, "OBS-TrustStore");
        worker.setPriority(Thread.NORM_PRIORITY + 1);
        worker.start();
    }

    static void awaitReady() {
        try {
            sReadyLatch.await(8, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    static void prepare(Context context) {
        final boolean debuggable = context.getApplicationInfo() != null
            && (context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        final File bundleFile = new File(context.getFilesDir(), "cacerts.pem");
        final File stampFile = new File(context.getFilesDir(), "cacerts.stamp");
        prepareInternal(context, bundleFile, stampFile, debuggable, computeStamp(debuggable));
    }

    private static void prepareInternal(
            Context context, File bundleFile, File stampFile, boolean debuggable, String stamp) {
        AtomicFile bundle = new AtomicFile(bundleFile);
        FileOutputStream rawOut = null;
        try {
            KeyStore store = KeyStore.getInstance("AndroidCAStore");
            store.load(null);
            rawOut = bundle.startWrite();
            BufferedOutputStream output = new BufferedOutputStream(rawOut, 65536);
            int count = 0;
            Enumeration<String> aliases = store.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (!debuggable && alias != null && alias.startsWith("user:")) continue;
                Certificate certificate = store.getCertificate(alias);
                if (certificate == null) continue;
                byte[] encoded = Base64.encode(certificate.getEncoded(), Base64.NO_WRAP);
                output.write(BEGIN_CERT);
                for (int offset = 0; offset < encoded.length; offset += 64) {
                    output.write(encoded, offset, Math.min(64, encoded.length - offset));
                    output.write('\n');
                }
                output.write(END_CERT);
                ++count;
            }
            if (count == 0) throw new java.io.IOException("Android trust store is empty");
            output.flush();
            bundle.finishWrite(rawOut);
            rawOut = null;
            try (FileOutputStream so = new FileOutputStream(stampFile)) {
                so.write(stamp.getBytes(StandardCharsets.US_ASCII));
            } catch (Throwable ignored) {}
            Os.setenv("OBS_ANDROID_CA_FILE", bundle.getBaseFile().getAbsolutePath(), true);
            Os.setenv("SSL_CERT_FILE", bundle.getBaseFile().getAbsolutePath(), true);
            Log.i("ObsTLS", "Native trust anchors=" + count);
        } catch (Exception error) {
            if (rawOut != null) bundle.failWrite(rawOut);
            Log.e("ObsTLS", "Could not export Android trust anchors", error);
        }
    }
    private ObsTrustStore() {}
}
