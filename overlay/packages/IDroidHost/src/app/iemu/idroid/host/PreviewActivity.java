// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * "iOS Preview": a file an application views opens in the device's Quick
 * Look. A file in shared storage is the Files app's own, so the host opens it
 * in place by its path; any other file (an application's private one, a
 * stream) is sent to the host first. The activity lasts as long as the
 * preview: the host answers when the person closes it, and Back here closes
 * it.
 */
public final class PreviewActivity extends Activity {
    private static final long TIMEOUT_MS = 24 * 60 * 60_000L;
    private static final int PIECE = 1 << 20;
    /** Where shared storage shows in a descriptor's path, user 0's being the host's. */
    private static final String[] SHARED_STORAGE = {
        "/storage/emulated/0/", "/mnt/pass_through/0/emulated/0/", "/mnt/user/0/emulated/0/", "/data/media/0/",
    };
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

    /** The preview request in flight, to withdraw if this activity ends first. */
    private volatile JSONObject mRequest;
    private volatile boolean mAnswered;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        HostLink link = HostLink.get(this);
        Uri uri = getIntent().getData();
        if (uri == null || !link.offers("preview")) {
            Toast.makeText(this, R.string.preview_unavailable, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        String type = getIntent().getType() != null ? getIntent().getType() : getContentResolver().getType(uri);
        new Thread(() -> {
            int message = 0;
            try (ParcelFileDescriptor file = getContentResolver().openFileDescriptor(uri, "r")) {
                if (file == null) throw new IOException("no file for " + uri);
                JSONObject header = Frame.header("preview").put("name", name(uri))
                        .put("mime", type == null ? "" : type);
                String path = sharedPath(file);
                if (path != null) {
                    header.put("path", path);
                } else {
                    int id = NEXT_ID.getAndIncrement();
                    header.put("id", id).put("size", send(link, id, file));
                }
                mRequest = header;
                link.request(header, null, TIMEOUT_MS);
            } catch (IOException | JSONException | SecurityException e) {
                Log.w(HostLink.TAG, "preview: " + e);
                message = "unsupported".equals(e.getMessage())
                        ? R.string.preview_unsupported : R.string.preview_failed;
            }
            int shown = message;
            mAnswered = true;
            runOnUiThread(() -> {
                if (shown != 0) Toast.makeText(this, shown, Toast.LENGTH_SHORT).show();
                finish();
            });
        }, "idroid-host-preview").start();
    }

    /** The file's path relative to shared storage, or null when it lies elsewhere. */
    private static String sharedPath(ParcelFileDescriptor file) {
        String target;
        try {
            target = Os.readlink("/proc/self/fd/" + file.getFd());
        } catch (ErrnoException e) {
            return null;
        }
        for (String root : SHARED_STORAGE) {
            if (target.startsWith(root) && target.length() > root.length()) {
                String path = target.substring(root.length());
                return path.contains("/../") || path.startsWith("../") ? null : path;
            }
        }
        return null;
    }

    /** Sends the file in pieces, each written before the next is read; its size. */
    private static long send(HostLink link, int id, ParcelFileDescriptor file) throws IOException, JSONException {
        long offset = 0;
        try (FileInputStream in = new FileInputStream(file.getFileDescriptor())) {
            byte[] piece = new byte[PIECE];
            int read;
            while ((read = in.read(piece)) > 0) {
                byte[] body = read == piece.length ? piece.clone() : Arrays.copyOf(piece, read);
                if (!link.sendAndWait(Frame.header("preview.data").put("id", id).put("offset", offset), body)) {
                    throw new IOException("no host");
                }
                offset += read;
            }
        }
        return offset;
    }

    private String name(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        } catch (RuntimeException e) {
            // A provider without OpenableColumns: the URI names the file.
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) name = "file";
        return name.replace('/', '_');
    }

    /** Leaving before the host answered (Back, or the caller going away) closes the preview. */
    @Override
    protected void onDestroy() {
        JSONObject request = mRequest;
        if (isFinishing() && !mAnswered && request != null && request.has("req")) {
            try {
                HostLink.get(this).send(Frame.header("preview.dismiss").put("req", request.optInt("req")), null);
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "preview.dismiss: " + e);
            }
        }
        super.onDestroy();
    }
}
