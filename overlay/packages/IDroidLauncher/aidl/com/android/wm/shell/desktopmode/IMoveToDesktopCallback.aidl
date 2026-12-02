// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.desktopmode;

/** WM Shell's callback of moveToDesktop (.../desktopmode/IMoveToDesktopCallback.aidl), which PC mode passes none of. */
interface IMoveToDesktopCallback {
    void onTaskMovedToDesktop();
}
