// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.debug.IAdbManager;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The host's window on /data/misc/adb/adb_keys, the authority over the
 * computers adbd trusts: the host lists the keys with when each expires, adds
 * keys and removes them. The framework's adb service owns the file and does
 * each change (`IAdbManager.getUserKeys`, `addUserKey`, `removeUserKey`), so
 * the keys someone allowed in "Allow USB debugging?" are the same list, and
 * Android expires them as before. Every request is answered with the list as
 * it is afterwards.
 */
final class AdbKeysBridge {
    /** The binder calls wait for the system server, never on the main thread. */
    private static final ExecutorService sWorker = Executors.newSingleThreadExecutor();

    private AdbKeysBridge() {
    }

    static void request(Context context, HostLink link, Frame frame) {
        sWorker.execute(() -> answer(context, link, frame));
    }

    private static void answer(Context context, HostLink link, Frame frame) {
        String type = frame.type();
        String key = frame.header.optString("key", "");
        try {
            JSONObject reply = Frame.header("adb.keys.reply").put("req", frame.header.optInt("req"));
            try {
                IAdbManager adb = IAdbManager.Stub.asInterface(
                        ServiceManager.getService(Context.ADB_SERVICE));
                if (adb == null) throw new RemoteException("no adb service");
                if (type.equals("adb.keys.add")) {
                    if (!adb.addUserKey(key)) reply.put("error", "invalid");
                } else if (type.equals("adb.keys.remove")) {
                    adb.removeUserKey(key);
                }
                list(context, adb, reply);
            } catch (RemoteException | RuntimeException e) {
                Log.w(HostLink.TAG, type + ": " + e);
                reply.put("error", "unavailable");
            }
            link.send(reply, null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, type + ": " + e);
        }
    }

    /**
     * The keys, each with the time it last connected and the time Android
     * stops trusting it (0 when keys never expire), how long a key stays
     * trusted after it last connected (0: always), and whether USB debugging,
     * without which adbd trusts none of them, is on.
     */
    private static void list(Context context, IAdbManager adb, JSONObject reply)
            throws RemoteException, JSONException {
        long window = Settings.Global.getLong(context.getContentResolver(),
                Settings.Global.ADB_ALLOWED_CONNECTION_TIME,
                Settings.Global.DEFAULT_ADB_ALLOWED_CONNECTION_TIME);
        Bundle times = adb.getUserKeys();
        JSONArray keys = new JSONArray();
        for (String line : times.keySet()) {
            long last = times.getLong(line);
            keys.put(new JSONObject()
                    .put("key", line)
                    .put("last", last)
                    .put("expires", window == 0 ? 0 : last + window));
        }
        reply.put("keys", keys)
                .put("window", window)
                .put("debugging", Settings.Global.getInt(context.getContentResolver(),
                        Settings.Global.ADB_ENABLED, 0) == 1);
    }
}
