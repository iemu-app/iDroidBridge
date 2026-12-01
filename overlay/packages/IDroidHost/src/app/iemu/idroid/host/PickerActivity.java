// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Photos and videos an application asks for (the photo picker's
 * ACTION_PICK_IMAGES, and ACTION_PICK or ACTION_GET_CONTENT for images or
 * videos) are picked in the device's own picker (`photos.pick`) and returned
 * as files of IncomingProvider, readable by the caller. A host without that
 * picker leaves the request to Android's own, which answers the caller
 * directly.
 */
public final class PickerActivity extends Activity {
    private static final long TIMEOUT_MS = 30 * 60_000;
    private static final int PIECE = 1 << 20;

    private volatile JSONObject mRequest;
    private volatile boolean mAnswered;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        Intent request = getIntent();
        HostLink link = HostLink.get(this);
        if (!link.offers("photos.pick")) {
            forward(request);
            return;
        }
        int maximum = maximum(request);
        String filter = filter(request);
        new Thread(() -> {
            int result = RESULT_CANCELED;
            Intent data = null;
            try {
                JSONObject header = Frame.header("photos.pick").put("max", maximum).put("filter", filter);
                mRequest = header;
                Frame reply = link.request(header, null, TIMEOUT_MS);
                List<Uri> uris = receive(link, reply.header.optJSONArray("picked"));
                if (!uris.isEmpty()) {
                    data = new Intent().setData(uris.get(0));
                    ClipData clip = ClipData.newRawUri(null, uris.get(0));
                    for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
                    data.setClipData(clip);
                    data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    result = RESULT_OK;
                }
            } catch (IOException | JSONException e) {
                Log.w(HostLink.TAG, "photos.pick: " + e);
            }
            int code = result;
            Intent answer = data;
            mAnswered = true;
            runOnUiThread(() -> {
                setResult(code, answer);
                finish();
            });
        }, "idroid-host-picker").start();
    }

    /** How many the caller takes: 0 for any number. */
    private static int maximum(Intent request) {
        if (MediaStore.ACTION_PICK_IMAGES.equals(request.getAction())) {
            int maximum = request.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 1);
            return maximum > 1 ? maximum : 1;
        }
        return request.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) ? 0 : 1;
    }

    /** "images", "videos" or "any", from the caller's type or its MediaStore collection. */
    private static String filter(Intent request) {
        String type = request.getType();
        Uri data = request.getData();
        if (type == null && data != null) {
            String path = data.toString();
            if (path.startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())) return "images";
            if (path.startsWith(MediaStore.Video.Media.EXTERNAL_CONTENT_URI.toString())) return "videos";
        }
        if (type == null) return "any";
        if (type.startsWith("image/") || type.endsWith("/image")) return "images";
        if (type.startsWith("video/") || type.endsWith("/video")) return "videos";
        return "any";
    }

    /** The picked files, pulled a piece at a time into a folder of IncomingProvider. */
    private List<Uri> receive(HostLink link, JSONArray picked) throws IOException, JSONException {
        List<Uri> uris = new ArrayList<>();
        if (picked == null || picked.length() == 0) return uris;
        File root = ShareReceiver.root(this);
        root.mkdirs();
        int id;
        File directory;
        do {
            id = 1_000_000_000 + (int) (Math.random() * 1_000_000_000);
            directory = new File(root, Integer.toString(id));
        } while (!directory.mkdir());
        for (int i = 0; i < picked.length(); i++) {
            JSONObject file = picked.getJSONObject(i);
            int handle = file.getInt("handle");
            long size = file.optLong("size");
            String name = IncomingProvider.safeName(file.optString("name", "file"));
            try (OutputStream out = new FileOutputStream(new File(directory, name))) {
                for (long offset = 0; offset < size; ) {
                    Frame piece = link.request(Frame.header("photos.read").put("handle", handle)
                            .put("offset", offset).put("length", (int) Math.min(PIECE, size - offset)),
                            null, 120_000);
                    if (piece.body.length == 0) throw new IOException("short read at " + offset);
                    out.write(piece.body);
                    offset += piece.body.length;
                }
            } finally {
                link.send(Frame.header("photos.close").put("handle", handle), null);
            }
            uris.add(IncomingProvider.uri(id, name));
        }
        return uris;
    }

    /** Android's own picker for this request, which answers the caller itself. */
    private void forward(Intent request) {
        Intent forward = new Intent(request).setComponent(null).setPackage(null);
        for (ResolveInfo info : getPackageManager().queryIntentActivities(forward,
                PackageManager.MATCH_DEFAULT_ONLY | PackageManager.MATCH_SYSTEM_ONLY)) {
            if (getPackageName().equals(info.activityInfo.packageName)) continue;
            forward.setComponent(new ComponentName(info.activityInfo.packageName, info.activityInfo.name));
            forward.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT);
            try {
                startActivity(forward);
            } catch (RuntimeException e) {
                Log.w(HostLink.TAG, "picker: " + e);
                setResult(RESULT_CANCELED);
            }
            finish();
            return;
        }
        setResult(RESULT_CANCELED);
        finish();
    }

    /** Leaving before the person picked closes the device's picker. */
    @Override
    protected void onDestroy() {
        JSONObject request = mRequest;
        if (isFinishing() && !mAnswered && request != null && request.has("req")) {
            try {
                HostLink.get(this).send(
                        Frame.header("photos.dismiss").put("req", request.optInt("req")), null);
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "photos.dismiss: " + e);
            }
        }
        super.onDestroy();
    }
}
