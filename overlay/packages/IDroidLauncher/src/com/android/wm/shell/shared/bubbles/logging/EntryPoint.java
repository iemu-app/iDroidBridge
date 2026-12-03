// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles.logging;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Where a bubble was made (an enum of WM Shell's, for its logs), as its
 * parcel carries it: the constant's name.
 */
public final class EntryPoint implements Parcelable {
    public static final EntryPoint LAUNCHER_ICON_MENU = new EntryPoint("LAUNCHER_ICON_MENU");

    private final String mName;

    private EntryPoint(String name) {
        mName = name;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(mName);
    }

    public static final Creator<EntryPoint> CREATOR = new Creator<>() {
        @Override
        public EntryPoint createFromParcel(Parcel source) {
            return new EntryPoint(source.readString());
        }

        @Override
        public EntryPoint[] newArray(int size) {
            return new EntryPoint[size];
        }
    };
}
