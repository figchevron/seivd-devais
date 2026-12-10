package com.fig.collector;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal zero-dependency ContentProvider for sharing generated ZIP dumps
 * directly from the app's persistent internal storage (survives reboots!)
 * or /sdcard/Download over Bluetooth OPP (com.android.bluetooth).
 */
public final class DumpFileProvider extends ContentProvider {

    public static final String AUTHORITY = "com.fig.collector.provider";

    public static Uri uriForFile(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("dump")
                .appendPath(file.getName())
                .build();
    }

    private File resolveTarget(Uri uri) throws FileNotFoundException {
        if (uri == null || uri.getLastPathSegment() == null) {
            throw new FileNotFoundException("Invalid URI");
        }
        String name = new File(uri.getLastPathSegment()).getName();
        if (!name.endsWith(".zip") && !name.endsWith(".txt")) {
            throw new FileNotFoundException("Unsupported file type: " + name);
        }

        // 1. Check in-app persistent storage first (survives reboots & external cleanups!)
        if (getContext() != null) {
            File internalSaved = new File(new File(getContext().getFilesDir(), "saved_dumps"), name);
            if (internalSaved.isFile()) return internalSaved;

            File internalRoot = new File(getContext().getFilesDir(), name);
            if (internalRoot.isFile()) return internalRoot;

            File extSaved = getContext().getExternalFilesDir("saved_dumps");
            if (extSaved != null) {
                File ef = new File(extSaved, name);
                if (ef.isFile()) return ef;
            }
            File ext = getContext().getExternalFilesDir(null);
            if (ext != null) {
                File f = new File(ext, name);
                if (f.isFile()) return f;
            }
        }

        // 2. Fallback to public Download folder
        File dl = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name);
        if (dl.isFile()) return dl;

        File sdRoot = new File("/sdcard/Download", name);
        if (sdRoot.isFile()) return sdRoot;

        throw new FileNotFoundException("Dump file not found: " + name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveTarget(uri);
            String[] cols = projection != null ? projection : new String[]{
                    OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE
            };
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                    row[i] = f.getName();
                } else if (OpenableColumns.SIZE.equals(cols[i])) {
                    row[i] = f.length();
                } else {
                    row[i] = null;
                }
            }
            cursor.addRow(row);
            return cursor;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        String last = uri != null ? uri.getLastPathSegment() : "";
        if (last != null && last.endsWith(".txt")) return "text/plain";
        return "application/zip";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveTarget(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
