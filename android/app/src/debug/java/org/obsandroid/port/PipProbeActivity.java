// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import org.json.JSONObject;

/** Debug-only storage transactions and PiP integration in the same process as the engine. */
public final class PipProbeActivity extends Activity {
    private static native boolean writeSafFile(String path);
    private static native boolean colorScene();
    private static void require(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private void storage(JSONObject result) throws Exception {
        File testDirectory = new File(getCacheDir(), "plugin-transaction-test"); testDirectory.mkdirs();
        File source = new File(testDirectory, "libtransaction-test.so");
        try (FileInputStream input = new FileInputStream(new File(getApplicationInfo().nativeLibraryDir, "libimage-source.so")); FileOutputStream output = new FileOutputStream(source)) {
            byte[] chunk = new byte[65536]; int count; while ((count = input.read(chunk)) != -1) output.write(chunk, 0, count);
        }
        String hash = PluginTransaction.sha256(source);
        require(PluginInstaller.installFromPath(this, source.getAbsolutePath(), hash).startsWith("OK\t"), "Plugin transaction failed");
        File plugin = new File(PluginInstaller.getPluginsRoot(this), "transaction-test"); String revision = plugin.getCanonicalPath();
        require(new File(plugin, ".integrity.json").isFile(), "Plugin integrity manifest missing");
        require(PluginInstaller.installFromPath(this, source.getAbsolutePath(), "0".repeat(64)).startsWith("ERR\t"), "Incorrect publisher SHA-256 was accepted");
        require(plugin.getCanonicalPath().equals(revision), "Failed hash check changed the installed revision");
        File invalid = new File(testDirectory, "invalid.zip");
        try (java.util.zip.ZipOutputStream archive = new java.util.zip.ZipOutputStream(new FileOutputStream(invalid))) {
            archive.putNextEntry(new java.util.zip.ZipEntry("libtransaction-test.so")); Files.copy(source.toPath(), archive); archive.closeEntry();
            for (int i = 0; i < 1001; ++i) { archive.putNextEntry(new java.util.zip.ZipEntry("data/entry-" + i)); archive.closeEntry(); }
        }
        require(PluginInstaller.installFromPath(this, invalid.getAbsolutePath()).startsWith("ERR\t"), "Oversized ZIP index was accepted");
        require(plugin.getCanonicalPath().equals(revision), "Rejected archive changed the installed revision");
        require(PluginInstaller.installFromPath(this, source.getAbsolutePath(), hash).startsWith("OK\t"), "Plugin update failed");
        require(!plugin.getCanonicalPath().equals(revision) && new File(revision, "libtransaction-test.so").isFile(), "Mapped old plugin revision was removed");
        result.put("plugin_sha256_atomic_revisions_and_rollback", true);

        android.content.SharedPreferences prefs = getSharedPreferences("obs_android_prefs", MODE_PRIVATE);
        String previous = prefs.getString("saf_export_tree_uri", "");
        try {
            File staging = new File(getFilesDir(), "saf-staging"); staging.mkdirs();
            File virtual = new File(staging, "direct-test-" + System.nanoTime() + ".mp4");
            String authority = getPackageName() + ".testdocuments";
            Uri tree = DocumentsContract.buildTreeDocumentUri(authority, "root");
            prefs.edit().putString("saf_export_tree_uri", tree.toString()).commit();
            require(writeSafFile(virtual.getAbsolutePath()), "Native SAF fd writer failed");
            File physical = new File(new File(getFilesDir(), "storage-provider-test"), virtual.getName());
            require(!virtual.exists() && physical.length() == 4, "SAF recording used a staging copy");
            byte[] bytes = Files.readAllBytes(physical.toPath());
            require(bytes[0] == 1 && bytes[1] == 2 && bytes[2] == 9 && bytes[3] == 4, "SAF fd seek failed");
            require(DirectSafRecording.finished(this, virtual.getAbsolutePath()), "SAF completion journal failed");
            prefs.edit().putString("saf_export_tree_uri", DocumentsContract.buildTreeDocumentUri(authority, "pipe").toString()).commit();
            File fallback = new File(staging, "pipe-test-" + System.nanoTime() + ".mp4");
            require(writeSafFile(fallback.getAbsolutePath()) && fallback.length() == 4, "Non-seekable SAF provider did not retain fallback");
            result.put("native_seekable_saf_without_staging_and_pipe_fallback", true);
        } finally { prefs.edit().putString("saf_export_tree_uri", previous).commit(); }
    }
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved); ObsHost.setActiveActivity(this);
        EngineRuntime.EXECUTOR.execute(() -> {
            JSONObject result = new JSONObject();
            try { result.put("run_id", getIntent().getStringExtra("run_id")); } catch (Exception ignored) {}
            try {
                ObsHost.prepareObsAssets(this); NativeBridge.registerActivityHost(ObsHost.class);
                storage(result);
                File isolated = new File(getFilesDir(), "pip-probe-engine"); isolated.mkdirs();
                File modules = new File(isolated, "obs-modules");
                if (!modules.exists()) android.system.Os.symlink(new File(getFilesDir(), "obs-modules").getAbsolutePath(), modules.getAbsolutePath());
                String data = new File(getFilesDir(), "obs-data").getAbsolutePath(), libs = getApplicationInfo().nativeLibraryDir;
                NativeBridge.configurePaths(isolated.getAbsolutePath(), data, libs); NativeBridge.reopenSession();
                require(NativeBridge.flutterStartEngine(isolated.getAbsolutePath(), data, libs), "PiP engine failed");
                require(colorScene(), "PiP test scene failed");
                result.put("pass", true);
                runOnUiThread(() -> startActivity(new Intent(this, PictureInPictureActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
            } catch (Throwable error) { try { result.put("pass", false).put("error", error.toString()); } catch (Exception ignored) {} }
            try { Files.write(new File(getFilesDir(), "p2-storage-pip.json").toPath(), result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
            catch (Exception ignored) {}
        });
    }
}
