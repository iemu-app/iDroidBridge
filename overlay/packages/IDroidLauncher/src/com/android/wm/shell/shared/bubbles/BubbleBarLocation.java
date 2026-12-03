// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * The side of WM Shell's bubble bar (an enum of Shell's), as its parcel
 * carries it: the constant's name. DEFAULT is the layout direction's end.
 */
public final class BubbleBarLocation implements Parcelable {
    public static final BubbleBarLocation DEFAULT = new BubbleBarLocation("DEFAULT");
    public static final BubbleBarLocation LEFT = new BubbleBarLocation("LEFT");
    public static final BubbleBarLocation RIGHT = new BubbleBarLocation("RIGHT");

    private final String mName;

    private BubbleBarLocation(String name) {
        mName = name;
    }

    /** Whether the bar is at the left edge, in a layout direction right to left or not. */
    public boolean isOnLeft(boolean rtl) {
        if (LEFT.mName.equals(mName)) return true;
        if (RIGHT.mName.equals(mName)) return false;
        return rtl;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(mName);
    }

    @Override
    public String toString() {
        return mName;
    }

    public static final Creator<BubbleBarLocation> CREATOR = new Creator<>() {
        @Override
        public BubbleBarLocation createFromParcel(Parcel source) {
            String name = source.readString();
            return new BubbleBarLocation(name != null ? name : DEFAULT.mName);
        }

        @Override
        public BubbleBarLocation[] newArray(int size) {
            return new BubbleBarLocation[size];
        }
    };
}
