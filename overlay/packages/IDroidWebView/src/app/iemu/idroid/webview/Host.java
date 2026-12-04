// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import app.iemu.idroid.pieces.Pieces;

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
    static final int RESOURCE = 24;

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
    static void call(Context context, String method, int id, Bundle extras) {
        extras.putInt("id", id);
        call(context, method, extras);
    }
}
