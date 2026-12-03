// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles;

import android.graphics.Point;
import android.os.Parcel;
import android.os.Parcelable;

import java.util.ArrayList;
import java.util.List;

/**
 * A change of WM Shell's bubbles, as its bubble bar hears it in
 * IBubblesListener.onBubbleStateChange, under BUNDLE_KEY
 * (.../shared/bubbles/BubbleBarUpdate.java): the same fields in the same
 * order on the parcel. The first update a listener hears is the whole state
 * (initialState, currentBubbleList); every later one carries what changed.
 */
public final class BubbleBarUpdate implements Parcelable {
    public static final String BUNDLE_KEY = "update";
    /** ActivityTaskManager.INVALID_TASK_ID */
    public static final int INVALID_TASK_ID = -1;

    public final boolean initialState;
    public final boolean expandedChanged;
    public final boolean expanded;
    public final boolean shouldShowEducation;
    public final String selectedBubbleKey;
    public final BubbleInfo addedBubble;
    public final BubbleInfo updatedBubble;
    public final String suppressedBubbleKey;
    public final String unsupressedBubbleKey;
    public final List<RemovedBubble> removedBubbles;
    public final List<String> bubbleKeysInOrder = new ArrayList<>();
    public final List<BubbleInfo> currentBubbleList;
    public final BubbleBarLocation bubbleBarLocation;
    public final Point expandedViewDropTargetSize;
    public final boolean showOverflowChanged;
    public final boolean showOverflow;
    public final boolean suppressAnimation;
    /** The root task of the app bubbles' tasks; INVALID_TASK_ID where Shell made none. */
    public final int bubbleRootTaskId;

    private BubbleBarUpdate(Parcel parcel) {
        initialState = parcel.readBoolean();
        expandedChanged = parcel.readBoolean();
        expanded = parcel.readBoolean();
        shouldShowEducation = parcel.readBoolean();
        selectedBubbleKey = parcel.readString();
        addedBubble = parcel.readParcelable(BubbleInfo.class.getClassLoader(), BubbleInfo.class);
        updatedBubble = parcel.readParcelable(BubbleInfo.class.getClassLoader(), BubbleInfo.class);
        suppressedBubbleKey = parcel.readString();
        unsupressedBubbleKey = parcel.readString();
        removedBubbles = parcel.readParcelableList(new ArrayList<>(),
                RemovedBubble.class.getClassLoader(), RemovedBubble.class);
        parcel.readStringList(bubbleKeysInOrder);
        currentBubbleList = parcel.readParcelableList(new ArrayList<>(),
                BubbleInfo.class.getClassLoader(), BubbleInfo.class);
        bubbleBarLocation = parcel.readParcelable(BubbleBarLocation.class.getClassLoader(),
                BubbleBarLocation.class);
        expandedViewDropTargetSize = parcel.readParcelable(Point.class.getClassLoader(), Point.class);
        showOverflowChanged = parcel.readBoolean();
        showOverflow = parcel.readBoolean();
        suppressAnimation = parcel.readBoolean();
        bubbleRootTaskId = parcel.readInt();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel parcel, int flags) {
        parcel.writeBoolean(initialState);
        parcel.writeBoolean(expandedChanged);
        parcel.writeBoolean(expanded);
        parcel.writeBoolean(shouldShowEducation);
        parcel.writeString(selectedBubbleKey);
        parcel.writeParcelable(addedBubble, flags);
        parcel.writeParcelable(updatedBubble, flags);
        parcel.writeString(suppressedBubbleKey);
        parcel.writeString(unsupressedBubbleKey);
        parcel.writeParcelableList(removedBubbles, flags);
        parcel.writeStringList(bubbleKeysInOrder);
        parcel.writeParcelableList(currentBubbleList, flags);
        parcel.writeParcelable(bubbleBarLocation, flags);
        parcel.writeParcelable(expandedViewDropTargetSize, flags);
        parcel.writeBoolean(showOverflowChanged);
        parcel.writeBoolean(showOverflow);
        parcel.writeBoolean(suppressAnimation);
        parcel.writeInt(bubbleRootTaskId);
    }

    public static final Creator<BubbleBarUpdate> CREATOR = new Creator<>() {
        @Override
        public BubbleBarUpdate createFromParcel(Parcel source) {
            return new BubbleBarUpdate(source);
        }

        @Override
        public BubbleBarUpdate[] newArray(int size) {
            return new BubbleBarUpdate[size];
        }
    };
}
