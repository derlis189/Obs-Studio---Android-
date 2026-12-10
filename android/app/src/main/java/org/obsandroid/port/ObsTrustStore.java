// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.system.Os;
import android.util.AtomicFile;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Enumeration;

/** Exports Conscrypt's system and explicitly installed user anchors for native TLS clients. */
final class ObsTrustStore {
    static void prepare(Context context) {
        AtomicFile bundle = new AtomicFile(new File(context.getFilesDir(), "cacerts.pem"));
        FileOutputStream output = null;
        try {
            KeyStore store = KeyStore.getInstance("AndroidCAStore"); store.load(null);
            output = bundle.startWrite(); int count = 0;
            Enumeration<String> aliases = store.aliases();
            while (aliases.hasMoreElements()) {
                Certificate certificate = store.getCertificate(aliases.nextElement());
                if (certificate == null) continue;
                String encoded = Base64.encodeToString(certificate.getEncoded(), Base64.NO_WRAP);
                output.write("-----BEGIN CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII));
                for (int offset = 0; offset < encoded.length(); offset += 64)
                    output.write((encoded.substring(offset, Math.min(offset + 64, encoded.length())) + "\n").getBytes(StandardCharsets.US_ASCII));
                output.write("-----END CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII)); ++count;
            }
            if (count == 0) throw new java.io.IOException("Android trust store is empty");
            bundle.finishWrite(output); output = null;
            Os.setenv("OBS_ANDROID_CA_FILE", bundle.getBaseFile().getAbsolutePath(), true);
            Os.setenv("SSL_CERT_FILE", bundle.getBaseFile().getAbsolutePath(), true);
            Log.i("ObsTLS", "Native trust anchors=" + count);
        } catch (Exception error) {
            if (output != null) bundle.failWrite(output);
            Log.e("ObsTLS", "Could not export Android trust anchors", error);
        }
    }
    private ObsTrustStore() {}
}
