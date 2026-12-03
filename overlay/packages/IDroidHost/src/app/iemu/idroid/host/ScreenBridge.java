// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;
import android.view.Display;

import org.json.JSONException;

/**
 * Whether something keeps Android's screen on ("screen.keep_on"): an app's
 * window that keeps the screen on, or a wake lock that does, as
 * PowerManager's screen timeout policy of the default display says. The
 * screen never times out by itself here, so the host keeps the device it
 * runs on awake only while this is true and otherwise lets it sleep on its
 * own schedule. The policy goes to the host on every change and to each host
 * that connects. Listening needs DEVICE_POWER, which this app holds.
 */
final class ScreenBridge {
    private static final String TAG = "IDroidScreen";

    private static ScreenBridge sInstance;

    private final Context mContext;
    /** The last policy PowerManager reported; nothing before it has. */
    private volatile Boolean mKeepOn;

    private ScreenBridge(Context context) {
        mContext = context;
    }

    /** A host that offers "screen" connected: listen once, and tell it the policy. */
    static synchronized void hostConnected(Context context) {
        if (sInstance == null) {
            ScreenBridge bridge = new ScreenBridge(context.getApplicationContext());
            if (!bridge.listen()) return;
            sInstance = bridge;
        }
        sInstance.report();
    }

    /** Registers with PowerManager, which reports the initial policy at once. */
    private boolean listen() {
        PowerManager power = mContext.getSystemService(PowerManager.class);
        try {
            power.addScreenTimeoutPolicyListener(Display.DEFAULT_DISPLAY, mContext.getMainExecutor(),
                    policy -> {
                        mKeepOn = policy == PowerManager.SCREEN_TIMEOUT_KEEP_DISPLAY_ON;
                        report();
                    });
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot follow the screen timeout policy: " + e);
            return false;
        }
    }

    private void report() {
        final Boolean keepOn = mKeepOn;
        final HostLink link = HostLink.get(mContext);
        if (keepOn == null || !link.offers("screen")) return;
        try {
            link.send(Frame.header("screen.keep_on").put("on", keepOn.booleanValue()), null);
        } catch (JSONException e) {
            Log.w(TAG, "screen.keep_on: " + e);
        }
    }
}
