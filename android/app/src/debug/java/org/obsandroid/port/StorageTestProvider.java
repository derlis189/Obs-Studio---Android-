// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;

/** Private debug provider exercising both seekable and pipe SAF contracts without user files. */
public final class StorageTestProvider extends DocumentsProvider {
    File root() { File root = new File(getContext().getFilesDir(), "storage-provider-test"); root.mkdirs(); return root; }
    @Override public boolean onCreate() { return true; }
    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(new String[]{DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_TITLE, DocumentsContract.Root.COLUMN_FLAGS});
        cursor.addRow(new Object[]{"root", "root", "Private test storage", DocumentsContract.Root.FLAG_SUPPORTS_CREATE}); return cursor;
    }
    @Override public Cursor queryDocument(String id, String[] projection) {
        MatrixCursor cursor = new MatrixCursor(new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS});
        cursor.addRow(new Object[]{id, id, "root".equals(id) || "pipe".equals(id) ? DocumentsContract.Document.MIME_TYPE_DIR : "video/mp4", DocumentsContract.Document.FLAG_SUPPORTS_WRITE | DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE}); return cursor;
    }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String order) { return new MatrixCursor(new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}); }
    @Override public boolean isChildDocument(String parent, String child) { return !child.contains("..") && child.startsWith(parent + "/"); }
    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        if (name.contains("/") || name.contains("..")) throw new FileNotFoundException();
        try { new File(root(), name).createNewFile(); return parent + "/" + name; }
        catch (Exception failure) { throw new FileNotFoundException(failure.toString()); }
    }
    @Override public void deleteDocument(String id) { new File(root(), id.substring(id.lastIndexOf('/') + 1)).delete(); }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        try {
            if (id.startsWith("pipe/")) { ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe(); pipe[0].close(); return pipe[1]; }
            return ParcelFileDescriptor.open(new File(root(), id.substring(id.lastIndexOf('/') + 1)), ParcelFileDescriptor.MODE_READ_WRITE);
        } catch (Exception failure) { throw new FileNotFoundException(failure.toString()); }
    }
}
