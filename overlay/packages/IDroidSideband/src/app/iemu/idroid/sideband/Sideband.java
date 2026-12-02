// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.sideband;

import android.view.Surface;

/**
 * Names, on a surface, the region of the guest's screen the host fills
 * (libidroidsideband). The native half is linked into the JNI library of the
 * package that compiles this class in (libidroidwebview, libidroidlauncher),
 * which loads that library before its first call.
 */
public final class Sideband {
    private Sideband() {}

    /** 0, or the error native_window_set_sideband_stream returned. */
    public static native int set(Surface surface, int id);
}
