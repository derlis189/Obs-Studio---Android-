// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.system.Os;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.json.JSONObject;

/** Immutable plugin revisions; a single rename publishes the binary and its matching assets. */
final class PluginTransaction implements AutoCloseable {
    final File stage;
    private final File root;
    private final String name;
    private boolean committed;

    PluginTransaction(File root, String name) throws IOException {
        this.root = root;
        this.name = name;
        stage = new File(root, ".install-" + UUID.randomUUID());
        if (!stage.mkdirs()) throw new IOException("Cannot create plugin staging directory");
    }

    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] chunk = new byte[65536]; int count;
            while ((count = input.read(chunk)) != -1) digest.update(chunk, 0, count);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }

    File commit(String archiveHash) throws Exception {
        File binary = new File(stage, "lib" + name + ".so");
        if (!binary.isFile()) throw new IOException("Plugin binary missing from staging");
        JSONObject manifest = new JSONObject().put("schema", 1).put("name", name)
            .put("sha256", sha256(binary)).put("archive_sha256", archiveHash);
        try (FileOutputStream output = new FileOutputStream(new File(stage, ".integrity.json"))) {
            output.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
        File revisions = new File(root, ".revisions");
        if (!revisions.isDirectory() && !revisions.mkdirs()) throw new IOException("Cannot create plugin revision directory");
        File revision = new File(revisions, name + "-" + UUID.randomUUID());
        Os.rename(stage.getAbsolutePath(), revision.getAbsolutePath());
        File pointer = new File(root, ".pointer-" + UUID.randomUUID());
        File destination = new File(root, name);
        File legacy = null;
        try {
            Os.symlink(revision.getAbsolutePath(), pointer.getAbsolutePath());
            // One-time migration of installations made before revision pointers.
            if (destination.exists() && !java.nio.file.Files.isSymbolicLink(destination.toPath())) {
                legacy = new File(revisions, name + "-legacy-" + UUID.randomUUID());
                Os.rename(destination.getAbsolutePath(), legacy.getAbsolutePath());
            }
            Os.rename(pointer.getAbsolutePath(), destination.getAbsolutePath());
            committed = true;
            return destination;
        } catch (Exception failure) {
            if (legacy != null && !destination.exists()) Os.rename(legacy.getAbsolutePath(), destination.getAbsolutePath());
            throw failure;
        } finally { pointer.delete(); }
        // Retain old revisions: a loaded .so may still be mapped by the current engine.
    }

    @Override public void close() {
        if (!committed) removeStage(stage);
    }

    private static void removeStage(File file) {
        if (file.isDirectory() && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) removeStage(child);
        }
        file.setWritable(true, true);
        file.delete();
    }
}
