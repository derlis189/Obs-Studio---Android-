// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.port;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Minimal read-only ContentProvider that exposes generated diagnostic log files
 * strictly from {@code <cacheDir>/diagnostic-logs/*.txt} to Android's share sheet
 * without depending on external AndroidX FileProvider authority configuration.
 */
public final class ObsLogProvider extends ContentProvider {
    static final String SUBDIR = "diagnostic-logs";

    static String authority(Context ctx) {
        return ctx.getPackageName() + ".logprovider";
    }

    static File directory(Context ctx) {
        File dir = new File(ctx.getCacheDir(), SUBDIR);
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static Uri uriFor(Context ctx, File file) {
        return new Uri.Builder()
            .scheme("content")
            .authority(authority(ctx))
            .appendPath(file.getName())
            .build();
    }

    private File resolveSafeFile(Uri uri) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null) throw new FileNotFoundException("Missing context or URI");
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.contains("..") || !name.endsWith(".txt")) {
            throw new FileNotFoundException("Invalid log filename");
        }
        try {
            File baseDir = directory(ctx).getCanonicalFile();
            File target = new File(baseDir, name).getCanonicalFile();
            String basePrefix = baseDir.getPath() + File.separator;
            if (!target.getPath().startsWith(basePrefix) || !target.isFile()) {
                throw new FileNotFoundException("Log file not found");
            }
            return target;
        } catch (FileNotFoundException e) {
            throw e;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolveSafeFile(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] cols = (projection != null && projection.length > 0)
            ? projection
            : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override public String getType(Uri uri) { return "text/plain"; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode == null || !"r".equals(mode)) {
            throw new SecurityException("Read-only log provider");
        }
        return ParcelFileDescriptor.open(resolveSafeFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
}
