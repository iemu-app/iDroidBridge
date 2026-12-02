// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.desktopmode;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * WM Shell's source of a desktop transition (an enum of Shell's), as its
 * parcel carries it: the constant's name.
 */
public final class DesktopModeTransitionSource implements Parcelable {
    public static final DesktopModeTransitionSource TASKBAR = new DesktopModeTransitionSource("TASKBAR");

    private final String mName;

    private DesktopModeTransitionSource(String name) {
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

    public static final Creator<DesktopModeTransitionSource> CREATOR = new Creator<>() {
        @Override
        public DesktopModeTransitionSource createFromParcel(Parcel source) {
            return new DesktopModeTransitionSource(source.readString());
        }

        @Override
        public DesktopModeTransitionSource[] newArray(int size) {
            return new DesktopModeTransitionSource[size];
        }
    };
}
