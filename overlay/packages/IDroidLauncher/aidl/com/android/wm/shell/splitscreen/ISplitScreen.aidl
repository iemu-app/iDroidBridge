// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.splitscreen;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.window.RemoteTransition;
import com.android.internal.logging.InstanceId;

import com.android.wm.shell.splitscreen.ISplitScreenListener;

/**
 * The part of WM Shell's split screen interface that the host's cards and
 * dock use (frameworks/base/libs/WindowManager/Shell/.../splitscreen/ISplitScreen.aidl):
 * the same descriptor and transaction codes. SystemUI hands its binder to
 * the recents component in ILauncherProxy.onInitialize, under the
 * descriptor. Shell checks MANAGE_ACTIVITY_TASKS on every call.
 */
interface ISplitScreen {
    oneway void registerSplitScreenListener(in ISplitScreenListener listener) = 1;
    oneway void unregisterSplitScreenListener(in ISplitScreenListener listener) = 2;
    oneway void startIntent(in PendingIntent intent, int userId, in Intent fillInIntent,
            int position, in Bundle options, in InstanceId instanceId) = 9;
    oneway void startTasks(int taskId1, in Bundle options1, int taskId2, in Bundle options2,
            int splitPosition, int snapPosition, in RemoteTransition remoteTransition,
            in InstanceId instanceId) = 10;
}
