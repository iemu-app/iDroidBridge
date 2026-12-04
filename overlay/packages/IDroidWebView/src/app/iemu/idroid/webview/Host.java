// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import app.iemu.idroid.pieces.Pieces;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's web views, through the host services application
 * (app.iemu.idroid.host), whose provider relays each call: an application cannot
 * reach the host itself.
 */
final class Host {
    static final String TAG = "IDroidWebView";
    private static final String AUTHORITY = "app.iemu.idroid.host.webview";

    // What the relay's Messenger delivers (Message.what).
    static final int STATE = 1;
    static final int PAGE = 2;
    static final int RESULT = 3;
    static final int ERROR = 4;
    static final int DECIDE = 5;
    static final int RECONNECTED = 6;
    static final int INVOKE = 7;
    static final int DOWNLOAD = 8;
    static final int REQUEST = 9;
    static final int CANCEL = 10;
    static final int MESSAGE = 11;
    static final int PORT_MESSAGE = 12;
    static final int CONSOLE = 13;
    static final int HTTP_ERROR = 14;
    static final int SCROLL = 15;
    static final int AUTH = 16;
    static final int SSL = 17;
    static final int CERTIFICATE = 18;
    static final int FOUND = 19;
    static final int PRINTED = 20;
    static final int WINDOW = 21;
    static final int CLOSE = 22;
    static final int LONG_PRESS = 23;
    /**
     * Any newer report about a view, as the host sent it: its type ("t"),
     * its header as JSON ("header") and its body ("body"). Only a host and a
     * relay that offer `webview.api` send them.
     */
    static final int FRAME = 24;
    static final int RESOURCE = 25;

    private Host() {}

    /**
     * The relay's answer; null when there is no host or the call failed. A
     * large value (a page's script, say) goes ahead in pieces.
     */
    static Bundle call(Context context, String method, Bundle extras) {
        try {
            ContentResolver resolver = context.getContentResolver();
            Bundle whole = extras == null ? null
                    : Pieces.split(extras, piece -> resolver.call(AUTHORITY, "piece", null, piece) != null);
            if (extras != null && whole == null) {
                Log.w(TAG, method + ": a piece did not reach the relay");
                return null;
            }
            return resolver.call(AUTHORITY, method, null, whole);
        } catch (RuntimeException e) {
            Log.w(TAG, method + ": " + e);
            return null;
        }
    }

    /** The piece of a large value in a message from the relay (Pieces.fetch); null when there is none. */
    static Bundle take(Context context, String token, int offset) {
        Bundle extras = new Bundle();
        extras.putString("token", token);
        extras.putInt("offset", offset);
        return call(context, "take", extras);
    }

    /** A call about view `id`. */
    static Bundle call(Context context, String method, int id, Bundle extras) {
        extras.putInt("id", id);
        return call(context, method, extras);
    }

    /**
     * A message of type `type` about view `id`, passed on as it is; false
     * when the host or the relay does not take such messages (`webview.api`),
     * so the caller falls back to what it did before.
     */
    static boolean frame(Context context, int id, String type, JSONObject header, byte[] body) {
        Bundle extras = new Bundle();
        extras.putString("t", type);
        if (header != null) extras.putString("header", header.toString());
        if (body != null) extras.putByteArray("body", body);
        return call(context, "frame", id, extras) != null;
    }

    /**
     * A message of type `type` about the application as a whole. With
     * `wait`, the header of the host's answer; null without a host that takes
     * it, without an answer in time, or without `wait`.
     */
    static JSONObject appFrame(Context context, String type, JSONObject header, boolean wait) {
        Bundle extras = new Bundle();
        extras.putString("t", type);
        if (header != null) extras.putString("header", header.toString());
        extras.putBoolean("wait", wait);
        Bundle answer = call(context, "appframe", extras);
        if (answer == null || !wait) return null;
        try {
            return new JSONObject(answer.getString("header", "{}"));
        } catch (JSONException e) {
            return null;
        }
    }

    /** A JSON object of fields, for a message's header. */
    static JSONObject fields(Object... pairs) {
        JSONObject header = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) header.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return header;
    }
}
