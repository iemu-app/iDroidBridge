// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.splitscreen;

/**
 * WM Shell's split screen listener (.../splitscreen/ISplitScreenListener.aidl),
 * whose two calls carry no ids there: the first is code 0, the second 1.
 */
oneway interface ISplitScreenListener {
    void onStagePositionChanged(int stage, int position) = 0;
    void onTaskStageChanged(int taskId, int stage, boolean visible) = 1;
}
