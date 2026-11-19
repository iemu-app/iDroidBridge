// SPDX-License-Identifier: Apache-2.0
package org.idroid.host;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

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
 * "Share via iOS" in Android's share sheet: reads what was shared while the
 * grant to it lasts, sends it to the host, and finishes without a window.
 */
public final class ShareActivity extends Activity {
    private static final class TooLarge extends IOException {
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        HostLink link = HostLink.get(this);
        if (!link.connected()) {
            finishWith(R.string.share_unavailable);
            return;
        }
        Intent intent = getIntent();
        Thread worker = new Thread(() -> {
            int message = 0;
            try {
                Share share = collect(intent);
                if (!link.send(share.header, share.body)) message = R.string.share_unavailable;
            } catch (TooLarge e) {
                message = R.string.share_too_large;
            } catch (IOException | JSONException | SecurityException e) {
                Log.w(HostLink.TAG, "share: " + e);
                message = R.string.share_failed;
            }
            int result = message;
            runOnUiThread(() -> finishWith(result));
        }, "idroid-host-share");
        worker.start();
    }

    private void finishWith(int message) {
        if (message != 0) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        finish();
    }

    private static final class Share {
        final JSONObject header;
        final byte[] body;

        Share(JSONObject header, byte[] body) {
            this.header = header;
            this.body = body;
        }
    }

    private Share collect(Intent intent) throws IOException, JSONException {
        JSONObject header = Frame.header("share");
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text != null) header.put("text", text.toString());
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (subject != null) header.put("subject", subject);

        ContentResolver resolver = getContentResolver();
        JSONArray files = new JSONArray();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Uri uri : streams(intent)) {
            int before = body.size();
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException("no stream for " + uri);
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = in.read(buffer)) > 0) {
                    if (body.size() + count > Frame.MAX_BODY) throw new TooLarge();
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
        return new Share(header, body.toByteArray());
    }

    private static List<Uri> streams(Intent intent) {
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
