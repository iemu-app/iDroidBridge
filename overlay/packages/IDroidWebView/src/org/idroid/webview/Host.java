// SPDX-License-Identifier: Apache-2.0
package org.idroid.webview;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

/**
 * The device's web views, through the host services application
 * (org.idroid.host), whose provider relays each call: an application cannot
 * reach the host itself.
 */
final class Host {
    static final String TAG = "IDroidWebView";
    private static final String AUTHORITY = "org.idroid.host.webview";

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

    private Host() {}

    /** The relay's answer; null when there is no host or the call failed. */
    static Bundle call(Context context, String method, Bundle extras) {
        try {
            return context.getContentResolver().call(AUTHORITY, method, null, extras);
        } catch (RuntimeException e) {
            Log.w(TAG, method + ": " + e);
            return null;
        }
    }

    /** A call about view `id`. */
    static void call(Context context, String method, int id, Bundle extras) {
        extras.putInt("id", id);
        call(context, method, extras);
    }
}
