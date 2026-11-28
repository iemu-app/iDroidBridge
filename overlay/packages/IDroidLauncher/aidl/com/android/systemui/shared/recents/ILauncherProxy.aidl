// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.shared.recents;

import android.os.Bundle;
import android.os.IRemoteCallback;

/**
 * The part of SystemUI's launcher proxy interface that the Recents button
 * uses (frameworks/base/packages/SystemUI/shared/.../ILauncherProxy.aidl):
 * the same descriptor and transaction codes, so SystemUI binds this service
 * as it binds Launcher3's. Calls this file leaves out go unanswered, as
 * one-way calls may.
 */
oneway interface ILauncherProxy {
    void onInitialize(in Bundle params) = 12;
    void onOverviewToggle() = 6;
    void onOverviewShown(boolean triggeredFromAltTab) = 7;
    void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) = 8;
    void onUnbind(IRemoteCallback reply) = 35;
}
