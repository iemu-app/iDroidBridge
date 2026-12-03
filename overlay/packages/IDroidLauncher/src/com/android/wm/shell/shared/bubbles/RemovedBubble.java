// SPDX-License-Identifier: Apache-2.0
package com.android.wm.shell.shared.bubbles;

import android.os.Parcel;
import android.os.Parcelable;

/** A bubble WM Shell removed, and why (its Parcelize data class: the key, then the reason). */
public final class RemovedBubble implements Parcelable {
    public final String key;
    public final int removalReason;

    public RemovedBubble(String key, int removalReason) {
        this.key = key;
        this.removalReason = removalReason;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeString(key);
        dest.writeInt(removalReason);
    }

    public static final Creator<RemovedBubble> CREATOR = new Creator<>() {
        @Override
        public RemovedBubble createFromParcel(Parcel source) {
            String key = source.readString();
            return new RemovedBubble(key, source.readInt());
        }

        @Override
        public RemovedBubble[] newArray(int size) {
            return new RemovedBubble[size];
        }
    };
}
