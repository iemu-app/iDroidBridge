// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;

/**
 * The image's camera: a photo or a video an application asks for is taken
 * with the device's camera, then written where the application said, or
 * returned as a thumbnail when it named no place for a photo.
 */
public final class CameraActivity extends Activity {
    private static final long TIMEOUT_MS = 30 * 60_000;
    private static final int PIECE = 1 << 20;

    /** The capture request in flight, to withdraw if this activity ends first. */
    private volatile JSONObject mRequest;
    private volatile boolean mAnswered;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        HostLink link = HostLink.get(this);
        if (!link.offers("camera")) {
            Toast.makeText(this, R.string.camera_unavailable, Toast.LENGTH_SHORT).show();
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        Intent request = getIntent();
        boolean video = MediaStore.ACTION_VIDEO_CAPTURE.equals(request.getAction());
        int seconds = request.getIntExtra(MediaStore.EXTRA_DURATION_LIMIT, 0);
        Uri output = request.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri.class);
        new Thread(() -> {
            int result = RESULT_CANCELED;
            Intent data = null;
            try {
                JSONObject header = Frame.header("camera.capture")
                        .put("video", video).put("seconds", Math.max(0, seconds));
                mRequest = header;
                Frame reply = link.request(header, null, TIMEOUT_MS);
                if (reply.header.has("handle")) {
                    copy(link, reply, output);
                    data = new Intent().setData(output);
                } else if (output != null) {
                    try (OutputStream out = getContentResolver().openOutputStream(output, "wt")) {
                        if (out == null) throw new IOException("no stream for " + output);
                        out.write(reply.body);
                    }
                    data = new Intent().setData(output);
                } else {
                    Bitmap photo = BitmapFactory.decodeByteArray(reply.body, 0, reply.body.length);
                    if (photo == null) throw new IOException("not an image");
                    data = new Intent().putExtra("data", thumbnail(photo));
                }
                result = RESULT_OK;
            } catch (IOException | JSONException | SecurityException e) {
                Log.w(HostLink.TAG, "camera: " + e);
            }
            int code = result;
            Intent answer = data;
            mAnswered = true;
            runOnUiThread(() -> {
                setResult(code, answer);
                finish();
            });
        }, "idroid-host-camera").start();
    }

    /** A video the host holds, pulled a piece at a time into `output`. */
    private void copy(HostLink link, Frame opened, Uri output) throws IOException, JSONException {
        int handle = opened.header.getInt("handle");
        long size = opened.header.getLong("size");
        try {
            if (output == null) throw new IOException("a video needs EXTRA_OUTPUT");
            try (OutputStream out = getContentResolver().openOutputStream(output, "wt")) {
                if (out == null) throw new IOException("no stream for " + output);
                for (long offset = 0; offset < size; ) {
                    Frame piece = link.request(Frame.header("photos.read").put("handle", handle)
                            .put("offset", offset).put("length", (int) Math.min(PIECE, size - offset)),
                            null, 120_000);
                    if (piece.body.length == 0) throw new IOException("short read at " + offset);
                    out.write(piece.body);
                    offset += piece.body.length;
                }
            }
        } finally {
            link.send(Frame.header("photos.close").put("handle", handle), null);
        }
    }

    /** The size Android's own camera returns without EXTRA_OUTPUT. */
    private static Bitmap thumbnail(Bitmap photo) {
        int longest = Math.max(photo.getWidth(), photo.getHeight());
        if (longest <= 320) return photo;
        float scale = 320f / longest;
        return Bitmap.createScaledBitmap(photo, Math.round(photo.getWidth() * scale),
                Math.round(photo.getHeight() * scale), true);
    }

    /** Leaving before the host answered (Back, or the caller going away) closes the host's camera. */
    @Override
    protected void onDestroy() {
        JSONObject request = mRequest;
        if (isFinishing() && !mAnswered && request != null && request.has("req")) {
            try {
                HostLink.get(this).send(
                        Frame.header("camera.dismiss").put("req", request.optInt("req")), null);
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "camera.dismiss: " + e);
            }
        }
        super.onDestroy();
    }
}
