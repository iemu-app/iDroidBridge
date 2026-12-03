// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles;

import android.graphics.drawable.Icon;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * A conversation bubble's flyout (WM Shell's Parcelize class), read only to
 * get past it: the icon as a parcelable, then the title and the message.
 */
public final class ParcelableFlyoutMessage implements Parcelable {
    private final Icon mIcon;
    private final String mTitle;
    private final String mMessage;

    private ParcelableFlyoutMessage(Icon icon, String title, String message) {
        mIcon = icon;
        mTitle = title;
        mMessage = message;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeParcelable(mIcon, flags);
        dest.writeString(mTitle);
        dest.writeString(mMessage);
    }

    public static final Creator<ParcelableFlyoutMessage> CREATOR = new Creator<>() {
        @Override
        public ParcelableFlyoutMessage createFromParcel(Parcel source) {
            Icon icon = source.readParcelable(Icon.class.getClassLoader(), Icon.class);
            String title = source.readString();
            return new ParcelableFlyoutMessage(icon, title, source.readString());
        }

        @Override
        public ParcelableFlyoutMessage[] newArray(int size) {
            return new ParcelableFlyoutMessage[size];
        }
    };
}
