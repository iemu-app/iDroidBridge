// SPDX-License-Identifier: Apache-2.0
package org.idroid.host;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The way between the WebView provider (org.idroid.webview), which runs in
 * each application's own process and cannot reach the host, and the device's
 * web views (host services capability `webview`). The provider calls this
 * provider (`call`); a view's id names both the device's web view and the
 * display-layer region it fills, and only the application that made a view
 * may use it. The host's reports reach the application through the Messenger
 * it gave when it made the view, on the application's main thread.
 */
public final class WebViewRelay extends ContentProvider {
    static final String AUTHORITY = "org.idroid.host.webview";

    // What a Messenger receives (Message.what), with its fields in the data.
    static final int STATE = 1;
    static final int PAGE = 2;
    static final int RESULT = 3;
    static final int ERROR = 4;
    static final int DECIDE = 5;
    /** The host came back without the views: the application makes its view again. */
    static final int RECONNECTED = 6;

    /** Region ids of WebViews, above those test applications use. */
    private static final AtomicInteger sNextId = new AtomicInteger(0x10000);
    private static final AtomicInteger sNextRequest = new AtomicInteger(1);

    private static final class View {
        final int uid;
        final Messenger messenger;
        final IBinder.DeathRecipient death;

        View(int uid, Messenger messenger, IBinder.DeathRecipient death) {
            this.uid = uid;
            this.messenger = messenger;
            this.death = death;
        }
    }

    private static final Map<Integer, View> sViews = new ConcurrentHashMap<>();
    /** The host's number of an `eval` request: its view and the application's number. */
    private static final Map<Integer, int[]> sRequests = new ConcurrentHashMap<>();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        HostLink link = HostLink.get(getContext());
        int uid = Binder.getCallingUid();
        Bundle in = extras == null ? new Bundle() : extras;
        Bundle out = new Bundle();
        try {
            switch (method) {
                case "available":
                    out.putBoolean("available", link.offers("webview"));
                    return out;
                case "create": {
                    Messenger messenger = in.getParcelable("messenger", Messenger.class);
                    if (messenger == null || !link.offers("webview")) return null;
                    int id = sNextId.getAndIncrement();
                    IBinder.DeathRecipient death = () -> forget(link, id);
                    messenger.getBinder().linkToDeath(death, 0);
                    sViews.put(id, new View(uid, messenger, death));
                    link.send(Frame.header("webview.create").put("id", id).put("uid", uid), null);
                    out.putInt("id", id);
                    return out;
                }
                default:
                    break;
            }
            int id = in.getInt("id", -1);
            View view = sViews.get(id);
            if (view == null || view.uid != uid) return null;
            switch (method) {
                case "destroy":
                    view.messenger.getBinder().unlinkToDeath(view.death, 0);
                    forget(link, id);
                    break;
                case "load": {
                    JSONObject headers = new JSONObject();
                    Bundle given = in.getBundle("headers");
                    if (given != null) for (String name : given.keySet()) headers.put(name, given.getString(name));
                    link.send(Frame.header("webview.load").put("id", id).put("url", in.getString("url", ""))
                            .put("headers", headers), null);
                    break;
                }
                case "html": {
                    JSONObject header = Frame.header("webview.html").put("id", id);
                    String base = in.getString("base");
                    if (base != null) header.put("base", base);
                    link.send(header, in.getString("html", "").getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "navigate":
                    link.send(Frame.header("webview.navigate").put("id", id)
                            .put("action", in.getString("action", "stop")), null);
                    break;
                case "eval": {
                    int request = sNextRequest.getAndIncrement();
                    sRequests.put(request, new int[] {id, in.getInt("req")});
                    link.send(Frame.header("webview.eval").put("id", id).put("req", request),
                            in.getString("script", "").getBytes(StandardCharsets.UTF_8));
                    break;
                }
                case "settings": {
                    JSONObject header = Frame.header("webview.settings").put("id", id)
                            .put("js", in.getBoolean("js", false));
                    String agent = in.getString("ua");
                    if (agent != null) header.put("ua", agent);
                    link.send(header, null);
                    break;
                }
                case "decided":
                    link.send(Frame.header("webview.decided").put("req", in.getInt("req"))
                            .put("override", in.getBoolean("override")), null);
                    break;
                default:
                    return null;
            }
        } catch (JSONException | RemoteException | RuntimeException e) {
            Log.w(HostLink.TAG, "webview " + method + ": " + e);
            return null;
        }
        return out;
    }

    /** The view or its application went away: so does the host's web view. */
    private static void forget(HostLink link, int id) {
        if (sViews.remove(id) == null) return;
        sRequests.values().removeIf(request -> request[0] == id);
        try {
            link.send(Frame.header("webview.destroy").put("id", id), null);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "webview.destroy: " + e);
        }
    }

    /** A report of the host, for the application whose view it names. */
    static void deliver(HostLink link, Frame frame) {
        JSONObject header = frame.header;
        Bundle data = new Bundle();
        int what;
        int id;
        switch (frame.type()) {
            case "webview.state":
                what = STATE;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putString("title", header.optString("title"));
                data.putInt("progress", header.optInt("progress"));
                data.putBoolean("back", header.optBoolean("back"));
                data.putBoolean("forward", header.optBoolean("forward"));
                data.putBoolean("loading", header.optBoolean("loading"));
                break;
            case "webview.page":
                what = PAGE;
                id = header.optInt("id", -1);
                data.putBoolean("finished", header.optBoolean("finished"));
                data.putString("url", header.optString("url"));
                break;
            case "webview.result": {
                what = RESULT;
                int[] request = sRequests.remove(header.optInt("req", -1));
                if (request == null) return;
                id = request[0];
                data.putInt("req", request[1]);
                if (!header.optBoolean("failed")) {
                    data.putString("value", new String(frame.body, StandardCharsets.UTF_8));
                }
                break;
            }
            case "webview.error":
                what = ERROR;
                id = header.optInt("id", -1);
                data.putString("url", header.optString("url"));
                data.putInt("code", header.optInt("code", -1));
                data.putString("description", header.optString("description"));
                break;
            case "webview.decide":
                what = DECIDE;
                id = header.optInt("id", -1);
                data.putInt("req", header.optInt("req"));
                data.putString("url", header.optString("url"));
                data.putBoolean("gesture", header.optBoolean("gesture"));
                data.putBoolean("redirect", header.optBoolean("redirect"));
                break;
            default:
                return;
        }
        View view = sViews.get(id);
        if (view == null) return;
        send(link, id, view, what, data);
    }

    /** A new host has none of the views: each application makes its view again. */
    static void hostConnected(HostLink link) {
        for (Map.Entry<Integer, View> entry : sViews.entrySet()) {
            View view = entry.getValue();
            try {
                link.send(Frame.header("webview.create").put("id", entry.getKey()).put("uid", view.uid), null);
            } catch (JSONException e) {
                continue;
            }
            send(link, entry.getKey(), view, RECONNECTED, new Bundle());
        }
    }

    private static void send(HostLink link, int id, View view, int what, Bundle data) {
        Message message = Message.obtain(null, what);
        message.setData(data);
        try {
            view.messenger.send(message);
        } catch (RemoteException e) {
            forget(link, id);
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
