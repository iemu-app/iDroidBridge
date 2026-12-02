// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.desktopmode;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * WM Shell's reason for bringing a desktop window to the front (an enum of
 * Shell's), as its parcel carries it: the constant's name.
 */
public final class DesktopTaskToFrontReason implements Parcelable {
    public static final DesktopTaskToFrontReason TASKBAR_TAP = new DesktopTaskToFrontReason("TASKBAR_TAP");

    private final String mName;

    private DesktopTaskToFrontReason(String name) {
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

    public static final Creator<DesktopTaskToFrontReason> CREATOR = new Creator<>() {
        @Override
        public DesktopTaskToFrontReason createFromParcel(Parcel source) {
            return new DesktopTaskToFrontReason(source.readString());
        }

        @Override
        public DesktopTaskToFrontReason[] newArray(int size) {
            return new DesktopTaskToFrontReason[size];
        }
    };
}
