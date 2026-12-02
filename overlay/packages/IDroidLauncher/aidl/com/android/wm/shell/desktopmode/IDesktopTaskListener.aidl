// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.desktopmode;

/**
 * WM Shell's listener of desktop windows (.../desktopmode/IDesktopTaskListener.aidl),
 * whose calls carry no ids there: each code here is the call's place in that
 * file, from 0. The calls left out (the first among them takes a parcelable
 * of Shell's) go unanswered, as one-way calls may.
 */
oneway interface IDesktopTaskListener {
    void onTasksVisibilityChanged(int displayId, int visibleTasksCount) = 1;
    void onActiveDeskChanged(int displayId, int newActiveDesk, int oldActiveDesk) = 9;
}
