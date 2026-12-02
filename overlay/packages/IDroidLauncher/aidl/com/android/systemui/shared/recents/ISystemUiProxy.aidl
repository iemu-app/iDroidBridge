// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.shared.recents;

import android.view.KeyEvent;

/**
 * The part of SystemUI's proxy that the recents component's navigation bar
 * and taskbar use (frameworks/base/packages/SystemUI/shared/.../ISystemUiProxy.aidl):
 * the same descriptor and transaction codes. SystemUI hands its binder in
 * ILauncherProxy.onInitialize, under the descriptor.
 */
interface ISystemUiProxy {
    /** KEYCODE_BACK; with a null event SystemUI sends a press and a release. */
    oneway void onBackEvent(in KeyEvent keyEvent, int displayId) = 44;
    oneway void toggleNotificationPanel() = 50;
    oneway void toggleQuickSettingsPanel() = 56;
}
