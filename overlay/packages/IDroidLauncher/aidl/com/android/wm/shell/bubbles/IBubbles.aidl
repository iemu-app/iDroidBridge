// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.bubbles;

import android.content.Intent;
import android.graphics.Point;
import android.os.UserHandle;
import com.android.wm.shell.bubbles.IBubblesListener;
import com.android.wm.shell.shared.bubbles.BubbleBarLocation;
import com.android.wm.shell.shared.bubbles.logging.EntryPoint;

/**
 * The part of WM Shell's bubbles interface that Slide Over uses
 * (frameworks/base/libs/WindowManager/Shell/.../bubbles/IBubbles.aidl): the
 * same descriptor and transaction codes. SystemUI hands its binder to the
 * recents component in ILauncherProxy.onInitialize, under the descriptor.
 * Shell checks MANAGE_ACTIVITY_TASKS on every call.
 */
interface IBubbles {
    oneway void registerBubbleListener(in IBubblesListener listener) = 1;
    oneway void unregisterBubbleListener(in IBubblesListener listener) = 2;
    oneway void showBubble(String key, int bubbleBarTopToScreenBottom) = 3;
    oneway void dragBubbleToDismiss(String key, long timestamp) = 4;
    oneway void collapseBubbles() = 6;
    oneway void startBubbleDrag(String key) = 7;
    oneway void updateBubbleBarTopToScreenBottom(int bubbleBarTopToScreenBottom) = 10;
    oneway void stopBubbleDrag(in BubbleBarLocation location, int bubbleBarTopToScreenBottom) = 11;
    oneway void showAppBubble(in Intent intent, in UserHandle user, in EntryPoint entryPoint,
            in @nullable BubbleBarLocation location) = 13;
    oneway void showExpandedView() = 14;
    oneway void moveDraggedBubbleToFullscreen(String key, in Point dropLocation) = 15;
    oneway void setHasBubbleBar(boolean hasBubbleBar) = 16;
}
