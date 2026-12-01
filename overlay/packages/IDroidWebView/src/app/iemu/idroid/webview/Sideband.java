// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.view.Surface;

/** Names, on a surface, the region of the guest's screen the host fills (libidroidwebview). */
final class Sideband {
    static {
        System.loadLibrary("idroidwebview");
    }

    private Sideband() {}

    /** 0, or the error native_window_set_sideband_stream returned. */
    static native int set(Surface surface, int id);
}
