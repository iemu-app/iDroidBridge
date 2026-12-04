// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * The files an application chose for a page's file input
 * (onShowFileChooser), sent to the device: the application reads its
 * content: and file: URIs, where its picker's grant lets it, and each file
 * goes in pieces (`webview.file`), then the answer names how many arrived
 * (`webview.files.answer`). The page gets the files the device then holds.
 */
final class Uploads {
    /** A message to the device about the WebView; false without one. */
    interface Sender {
        boolean send(String type, JSONObject header, byte[] body);
    }

    private static final int CHUNK = 256 * 1024;

    private Uploads() {}

    /** Sends `uris` for the device's request `request`, on a thread of its own; null or none is a cancel. */
    static void send(Context context, Sender sender, int request, Uri[] uris) {
        Loader.execute(() -> {
            int sent = 0;
            for (Uri uri : uris == null ? new Uri[0] : uris) {
                if (uri != null && sendOne(context, sender, request, sent, uri)) sent++;
            }
            sender.send("webview.files.answer", Host.fields("req", request, "handled", true, "count", sent), null);
        });
    }

    private static boolean sendOne(Context context, Sender sender, int request, int index, Uri uri) {
        ContentResolver resolver = context.getContentResolver();
        String name = name(resolver, uri);
        String mime = "file".equals(uri.getScheme()) ? null : resolver.getType(uri);
        try (InputStream in = "file".equals(uri.getScheme()) ? new FileInputStream(uri.getPath())
                : resolver.openInputStream(uri)) {
            if (in == null) return false;
            byte[] buffer = new byte[CHUNK];
            int filled = 0;
            while (true) {
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read > 0) filled += read;
                boolean end = read < 0;
                if (filled == buffer.length || end) {
                    JSONObject header = Host.fields("req", request, "index", index, "name", name,
                            "mime", mime == null ? "" : mime, "last", end);
                    if (!sender.send("webview.file", header, Arrays.copyOf(buffer, filled))) return false;
                    filled = 0;
                }
                if (end) return true;
            }
        } catch (IOException | SecurityException e) {
            Log.w(Host.TAG, "a chosen file " + uri + ": " + e);
            return false;
        }
    }

    /** The file's display name, as its provider gives it, or the last part of its path. */
    private static String name(ContentResolver resolver, Uri uri) {
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
            } catch (RuntimeException e) {
                // The provider names nothing.
            }
        }
        String last = uri.getLastPathSegment();
        return last == null || last.isEmpty() ? "file" : last;
    }
}
