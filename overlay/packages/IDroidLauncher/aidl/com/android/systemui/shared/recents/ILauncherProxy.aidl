// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.shared.recents;

import android.os.Bundle;
import android.os.IRemoteCallback;

/**
 * The part of SystemUI's launcher proxy interface that the Recents button,
 * Alt+Tab and a large screen's navigation bar use
 * (frameworks/base/packages/SystemUI/shared/.../ILauncherProxy.aidl): the same
 * descriptor and transaction codes, so SystemUI binds this service as it
 * binds Launcher3's, in three-button and in gesture navigation. Calls this
 * file leaves out (the navigation bar's region and surface, the assistant)
 * go unanswered, as one-way calls may: the gestures are the host's, not an
 * input monitor's here.
 */
oneway interface ILauncherProxy {
    void onInitialize(in Bundle params) = 12;
    void onOverviewToggle() = 6;
    void onOverviewShown(boolean triggeredFromAltTab) = 7;
    void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) = 8;
    void onSystemUiStateChanged(long stateFlags, int displayId) = 16;
    void onNavButtonsDarkIntensityChanged(float darkIntensity) = 22;
    void onUnbind(IRemoteCallback reply) = 35;
}
