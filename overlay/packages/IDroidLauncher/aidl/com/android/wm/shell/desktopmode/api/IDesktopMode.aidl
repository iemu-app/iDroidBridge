// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.desktopmode.api;

import android.app.PendingIntent;
import android.os.Bundle;
import android.window.RemoteTransition;
import com.android.wm.shell.desktopmode.IDesktopTaskListener;
import com.android.wm.shell.desktopmode.IMoveToDesktopCallback;
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource;
import com.android.wm.shell.shared.desktopmode.DesktopTaskToFrontReason;

/**
 * The part of WM Shell's desktop windowing interface that PC mode uses
 * (frameworks/base/libs/WindowManager/Shell/.../desktopmode/api/IDesktopMode.aidl):
 * the same descriptor and transaction codes. Its calls carry no ids there,
 * so each code here is the call's place in that file, from 0. SystemUI hands
 * its binder to the recents component in ILauncherProxy.onInitialize, under
 * the descriptor, where the device can enter desktop mode. Shell checks
 * MANAGE_ACTIVITY_TASKS on every call; the parcelables must not be null.
 */
interface IDesktopMode {
    oneway void showDesktopApp(int taskId, in @nullable RemoteTransition remoteTransition,
            in DesktopTaskToFrontReason toFrontReason) = 7;
    oneway void minimizeDesktopApp(int taskId) = 8;
    oneway void moveToFullscreen(int taskId, in DesktopModeTransitionSource transitionSource,
            in @nullable RemoteTransition remoteTransition) = 9;
    oneway void setTaskListener(IDesktopTaskListener listener) = 12;
    void moveToDesktop(int taskId, in DesktopModeTransitionSource transitionSource,
            in @nullable RemoteTransition remoteTransition,
            in @nullable IMoveToDesktopCallback callback) = 13;
    void startLaunchIntentTransition(in PendingIntent pendingIntent, in Bundle options,
            in int displayId) = 16;
}
