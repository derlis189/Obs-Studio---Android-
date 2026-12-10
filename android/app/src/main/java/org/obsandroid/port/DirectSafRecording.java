// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.util.concurrent.ConcurrentHashMap;

/** Seekable SAF descriptors for native muxers. Non-seekable providers retain the staging fallback. */
final class DirectSafRecording {
    private static final ConcurrentHashMap<String, Uri> documents = new ConcurrentHashMap<>();
    static int open(Context context, String path, String tree) {
        if (context == null || tree == null || tree.isEmpty() || path == null) return -1;
        Uri document = null;
        try {
            File file = new File(path);
            File external = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            String canonical = file.getCanonicalPath();
            boolean staging = canonical.startsWith(new File(context.getFilesDir(), "saf-staging").getCanonicalPath() + File.separator)
                || (external != null && canonical.startsWith(new File(external, "saf-staging").getCanonicalPath() + File.separator));
            if (!staging || file.getName().startsWith(".") || !file.getName().matches("(?i).+\\.(mp4|mov|mkv|flv|ts)")) return -1;
            Uri treeUri = Uri.parse(tree);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            String mime = file.getName().endsWith(".mkv") ? "video/x-matroska" : file.getName().endsWith(".ts") ? "video/mp2t" : "video/mp4";
            document = DocumentsContract.createDocument(context.getContentResolver(), parent, mime, file.getName());
            if (document == null) return -1;
            try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(document, "rw")) {
                if (descriptor == null) throw new java.io.IOException("SAF provider returned no descriptor");
                Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                Os.ftruncate(descriptor.getFileDescriptor(), 0);
                android.system.StructStatVfs space = Os.fstatvfs(descriptor.getFileDescriptor());
                if (space.f_blocks > 0 && space.f_bavail * space.f_frsize < 150L * 1024 * 1024)
                    throw new java.io.IOException("SAF destination has less than 150 MB free");
                // Persist a recovery pointer before handing ownership to native code.
                if (!context.getSharedPreferences("obs_saf_direct", Context.MODE_PRIVATE).edit().putString(path, document.toString()).commit())
                    throw new java.io.IOException("Cannot persist SAF recording journal");
                documents.put(path, document);
                int fd = descriptor.detachFd();
                Log.i("ObsSAF", "Recording directly to seekable SAF descriptor");
                return fd;
            }
        } catch (Exception error) {
            Log.w("ObsSAF", "Direct recording unavailable; retaining staging export", error);
            if (document != null) try { DocumentsContract.deleteDocument(context.getContentResolver(), document); } catch (Exception ignored) {}
            return -1;
        }
    }

    static boolean finished(Context context, String path) {
        if (documents.remove(path) == null) return false;
        context.getSharedPreferences("obs_saf_direct", Context.MODE_PRIVATE).edit().remove(path).apply();
        Log.i("ObsSAF", "Direct SAF recording finalized");
        return true;
    }
    private DirectSafRecording() {}
}
