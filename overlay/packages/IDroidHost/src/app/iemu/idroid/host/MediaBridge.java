// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Files the host changed in shared storage, which MediaProvider indexes
 * again. The scan waits out the darwinfs revalidation interval of the
 * shared storage mount, so it sees the change.
 */
final class MediaBridge {
    private static final long SETTLE_MS = 1500;
    private static final int MAX_PATHS = 4096;
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    private MediaBridge() {
    }

    static void scan(Context context, JSONArray paths) {
        if (paths == null) return;
        File root = Environment.getExternalStorageDirectory();
        List<String> files = new ArrayList<>();
        for (int i = 0; i < paths.length() && files.size() < MAX_PATHS; i++) {
            String path = paths.optString(i, "");
            if (path.isEmpty() || path.startsWith("/") || path.contains("..")) continue;
            files.add(new File(root, path).getPath());
        }
        if (files.isEmpty()) return;
        String[] array = files.toArray(new String[0]);
        sMain.postDelayed(() -> {
            MediaScannerConnection.scanFile(context, array, null, null);
            Log.i(HostLink.TAG, "scanning " + array.length + " shared storage paths");
        }, SETTLE_MS);
    }
}
