// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a SEND or SEND_MULTIPLE intent shares, as a host services message:
 * text and subject in the header, each stream's bytes in the body in order.
 * Reading the streams needs the grant the intent carries, so it runs while
 * the receiving activity lives, off its main thread.
 */
final class SharePayload {
    static final class TooLarge extends IOException {
    }

    final JSONObject header;
    final byte[] body;

    private SharePayload(JSONObject header, byte[] body) {
        this.header = header;
        this.body = body;
    }

    /** The intent's text and streams, at most `limit` bytes of them. */
    static SharePayload collect(Context context, Intent intent, String type, int limit)
            throws IOException, JSONException {
        JSONObject header = Frame.header(type);
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text != null) header.put("text", text.toString());
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject != null) header.put("subject", subject);

        ContentResolver resolver = context.getContentResolver();
        JSONArray files = new JSONArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Uri uri : streams(intent)) {
            int before = body.size();
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException("no stream for " + uri);
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = in.read(buffer)) > 0) {
                    if (body.size() + count > limit) throw new TooLarge();
                    body.write(buffer, 0, count);
                }
            }
            String mime = resolver.getType(uri);
            files.put(new JSONObject()
                    .put("name", displayName(resolver, uri))
                    .put("mime", mime == null ? "application/octet-stream" : mime)
                    .put("size", body.size() - before));
        }
        if (files.length() > 0) header.put("files", files);
        return new SharePayload(header, body.toByteArray());
    }

    /** The text alone, for when the streams do not fit. */
    static SharePayload textOnly(Intent intent, String type) throws JSONException {
        JSONObject header = Frame.header(type);
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text != null) header.put("text", text.toString());
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject != null) header.put("subject", subject);
        return new SharePayload(header, new byte[0]);
    }

    static List<Uri> streams(Intent intent) {
        Set<Uri> uris = new LinkedHashSet<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
            if (list != null) uris.addAll(list);
        } else {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (uri != null) uris.add(uri);
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        }
        return new ArrayList<>(uris);
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                String name = cursor.getString(0);
                if (!name.isEmpty()) return name;
            }
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "display name of " + uri + ": " + e);
        }
        String segment = uri.getLastPathSegment();
        return segment == null || segment.isEmpty() ? "shared" : segment;
    }
}
