// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * The files shared from the device (ShareReceiver), read-only, at
 * content://app.iemu.idroid.host.incoming/ID/NAME for the activity they were
 * shared to.
 */
public final class IncomingProvider extends ContentProvider {
    static final String AUTHORITY = "app.iemu.idroid.host.incoming";

    static Uri uri(int id, String name) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(Integer.toString(id)).appendPath(name).build();
    }

    /** A file name without a path, so a share cannot name a file outside its folder. */
    static String safeName(String name) {
        String safe = name.replace('/', '_');
        while (safe.startsWith(".")) safe = safe.substring(1);
        return safe.isEmpty() ? "file" : safe;
    }

    private File file(Uri uri) throws FileNotFoundException {
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 2 || !segments.get(0).matches("\\d+")
                || !segments.get(1).equals(safeName(segments.get(1)))) {
            throw new FileNotFoundException(uri.toString());
        }
        File file = new File(new File(ShareReceiver.root(getContext()), segments.get(0)), segments.get(1));
        if (!file.isFile()) throw new FileNotFoundException(uri.toString());
        return file;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only: " + uri);
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String extension = MimeTypeMap.getFileExtensionFromUrl(uri.getLastPathSegment());
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return type == null ? "application/octet-stream" : type;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = file(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] columns = projection == null
                ? new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = file.length();
        }
        MatrixCursor cursor = new MatrixCursor(columns, 1);
        cursor.addRow(row);
        return cursor;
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
