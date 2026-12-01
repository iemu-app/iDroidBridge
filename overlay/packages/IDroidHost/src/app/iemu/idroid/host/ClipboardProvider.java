// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ClipDescription;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The text of the host's clipboard offers (ClipboardBridge), as text/plain
 * streams at content://app.iemu.idroid.host.clipboard/ID. Reading one has the host
 * read its clipboard.
 */
public final class ClipboardProvider extends ContentProvider {
    static final String AUTHORITY = "app.iemu.idroid.host.clipboard";

    static Uri uri(long offer) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(Long.toString(offer)).build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return ClipDescription.MIMETYPE_TEXT_PLAIN;
    }

    @Override
    public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        return ClipDescription.compareMimeTypes(ClipDescription.MIMETYPE_TEXT_PLAIN, mimeTypeFilter)
                ? new String[] {ClipDescription.MIMETYPE_TEXT_PLAIN} : null;
    }

    @Override
    public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts)
            throws FileNotFoundException {
        if (!ClipDescription.compareMimeTypes(ClipDescription.MIMETYPE_TEXT_PLAIN, mimeTypeFilter)) {
            throw new FileNotFoundException("only text/plain: " + uri);
        }
        long offer;
        try {
            offer = Long.parseLong(uri.getLastPathSegment());
        } catch (NumberFormatException | NullPointerException e) {
            throw new FileNotFoundException("no offer: " + uri);
        }
        byte[] text = HostLink.get(getContext()).clipboard().readOffer(offer)
                .getBytes(StandardCharsets.UTF_8);
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        ParcelFileDescriptor write = pipe[1];
        new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(write)) {
                out.write(text);
            } catch (IOException e) {
                Log.w(HostLink.TAG, "clipboard pipe: " + e);
            }
        }, "idroid-host-clipboard").start();
        return new AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
            String sortOrder) {
        return null;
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
